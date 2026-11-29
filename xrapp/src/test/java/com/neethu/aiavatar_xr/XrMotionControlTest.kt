package com.neethu.aiavatar_xr

import com.neethu.corelib.AvatarActor
import com.neethu.corelib.CameraShot
import com.neethu.corelib.WalkFinished
import com.neethu.corelib.WalkSnapshot
import com.neethu.corelib.WalkStartResult
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * XrMotionControl 行为锁(阶段4 分片 s3-motion-executor,纯 JVM 零 Android 依赖):
 * fake AvatarActor 经 trace 录调用序列(engine:/prefs: 前缀同流保序,锁「恰两次
 * 引擎调用」「宿主零恢复」「失败臂零 prefs 写」)、fake prefs/asset 缝可变、
 * faceApply/faceClear(返回 Boolean=会话就绪事实)/日志/回显全捕获。
 *
 * 锁定项(任务书 tests 条逐条):playOneShot=load+play(loop=false) 恰两次且零恢复;
 * playOneShotByAsset 直入同链不参与 id 解析;playLoop=loop=true;stop=0.2f;
 * setIdle(id)=引擎挂载成功才落 prefs(XR 值口径带 animations/ 前缀,与手机端
 * 不带前缀口径差异如实保留)、setIdle(null)=saveIdle(null)+重挂默认待机
 * (不再断 clearVrmaIdleAnimation——清待机产品语义=回默认不落 rest pose);
 * busyGate 非零=motion play/loop/stop/idle 与 expr set/clear 全零调用零
 * faceApply(expr 同闸);id 唯一前缀解析/歧义/不存在回显(回显构造走
 * XrPanelPersonaCmd 脱敏正本,长 token 不落 logcat);buildCatalog tag 转换
 * (大小写/符号折下划线/纯中文跳过);expr set 双日志行与权重 clamp 与非有限
 * 权重拒绝;名字不改写;expr 族会话未就绪(faceApply/faceClear=false)如实拒绝
 * 不落簿记;onSessionReplaced 清手动表情簿记带观测行。
 */
class XrMotionControlTest {

    // ── 样例资产(XR 打包口径:带 animations/ 前缀的 assets 相对路径)──────────

    private val ANIM_GREETING = "animations/Greeting While Standing.vrma"
    private val ANIM_WALK = "animations/Female Normal Walk.vrma"
    private val ANIM_X = "animations/x.vrma"
    private val DEFAULT_IDLE = "animations/Neutral Idle.vrma"

    // ── fake 缝 ──────────────────────────────────────────────────────────────

    /**
     * fake AvatarActor:引擎调用写进共享 [trace](engine: 前缀),其余成员安全空档。
     * [trace] 由 Harness 持有,saveIdle 闭包同流写 prefs: 前缀行——「引擎先挂载、
     * prefs 后落盘」的写序直接按列表序断言。
     */
    private class FakeAvatarActor(
        var loadResult: Boolean = true,
        var idleResult: Boolean = true,
        private val trace: MutableList<String>,
    ) : AvatarActor {

        override fun loadVrmaAnimation(assetPath: String): Boolean {
            trace += "engine:load:$assetPath"
            return loadResult
        }

        override fun loadVrmaAnimationFromFile(path: String): Boolean = false

        override fun playVrmaAnimation(loop: Boolean, speed: Float, fadeSeconds: Float) {
            trace += "engine:play:loop=$loop,speed=$speed,fade=$fadeSeconds"
        }

        override fun stopVrmaAnimation(fadeSeconds: Float) {
            trace += "engine:stop:$fadeSeconds"
        }

        override fun setVrmaIdleAnimation(assetPath: String): Boolean {
            trace += "engine:idle:$assetPath"
            return idleResult
        }

        override fun setVrmaIdleAnimationFromFile(path: String): Boolean = false

        override fun clearVrmaIdleAnimation() {
            trace += "engine:clearIdle"
        }

        /** 执行器不得直写 mount 表情(仲裁唯一入口在 faceApply 闭包);落 trace 备查。 */
        override fun setExpression(name: String, weight: Float) {
            trace += "engine:setExpression:$name=$weight"
        }

        override fun clearAllExpressions() {
            trace += "engine:clearAllExpressions"
        }

        override fun getAvailableExpressions(): List<String> = emptyList()

        override fun setExpressionTransitionDuration(durationMs: Long) = Unit

        override fun setLookAtTarget(x: Float, y: Float, z: Float) = Unit

        override fun clearLookAtTarget() = Unit

        override fun getCameraLookAt(): Triple<FloatArray, FloatArray, FloatArray>? = null

        override fun setBreathEnabled(enabled: Boolean) = Unit

        override fun setBreathAmplitudeScale(scale: Float) = Unit

        override fun setBreathRateBpm(bpm: Float) = Unit

        override fun setBreathSpeaking(speaking: Boolean) = Unit

        override fun startWalk(
            targetX: Float,
            targetZ: Float,
            speed: Float,
        ): WalkStartResult = WalkStartResult.NO_RENDERER

        override fun stopWalk() = Unit

        override fun turnTo(targetX: Float, targetZ: Float): Boolean = false

        override fun getWalkState(): WalkSnapshot? = null

        override val walkFinished = MutableSharedFlow<WalkFinished>()

        override fun getActiveCameraShot(): CameraShot? = null

        override fun setCameraShot(shot: CameraShot) = Unit
    }

    /** 全缝 Harness:字段可变(闸/资产/探针/引擎结果/会话就绪逐相切换),产物全捕获。 */
    private class Harness(
        var busy: String? = null,
        var assets: List<String> = emptyList(),
        /** null = 存在探针按 assets 派生(清单真);非 null = 显式存在集(可造「清单有/探针无」)。 */
        var existsPaths: Set<String>? = null,
        var defaultIdle: String = "animations/Neutral Idle.vrma",
        /**
         * 待机持久存储(fake prefs 后备):loadIdle/saveIdle 共用同一变量——对齐
         * 真实 SharedPreferences 同键读回语义(执行器 setIdle 落盘后 currentIdleAsset
         * 读回新值,清键后回落默认)。
         */
        var idleStore: String? = null,
        var loadResult: Boolean = true,
        var idleResult: Boolean = true,
        var mountNull: Boolean = false,
        var emotions: Set<String> = emptySet(),
        var faceWords: List<String>? = null,
        /** 会话就绪事实(false = faceApply/faceClear 返回 false,造「会话未就绪」相)。 */
        var sessionReady: Boolean = true,
    ) {
        val trace = mutableListOf<String>()
        val faceApplied = mutableListOf<Pair<String, Float>>()
        var faceClearCount = 0
        val logs = mutableListOf<String>()
        val savedIdle = mutableListOf<String?>()
        val actor = FakeAvatarActor(loadResult, idleResult, trace)

        val control = XrMotionControl(
            exists = { p -> existsPaths?.contains(p) ?: assets.contains(p) },
            listAnimations = { assets },
            mount = { if (mountNull) null else actor },
            faceApply = { n, w ->
                if (sessionReady) {
                    faceApplied += n to w
                    true
                } else {
                    false
                }
            },
            faceClear = {
                if (sessionReady) {
                    faceClearCount++
                    true
                } else {
                    false
                }
            },
            faceList = { faceWords ?: assets.map { it.substringAfterLast('/').removeSuffix(".vrma") } },
            faceEmotions = { emotions },
            busyGate = { busy },
            defaultIdleAsset = defaultIdle,
            loadIdle = { idleStore },
            saveIdle = { v ->
                trace += "prefs:idle:${v ?: "<null>"}"
                savedIdle += v
                idleStore = v
            },
            log = { line -> logs += line },
        )

        /** 引擎调用行(过滤 prefs: 前缀;「恰两次调用」类断言用)。 */
        val engineCalls: List<String> get() = trace.filterNot { it.startsWith("prefs:") }

        fun motionLines() = logs.filter { it.startsWith("MOTION: ") }
        fun exprLines() = logs.filter { it.startsWith("EXPR: ") }
        fun emotionLines() = logs.filter { it.startsWith("EMOTION: ") }
        fun prefsWrites() = trace.filter { it.startsWith("prefs:") }
    }

    // ── ① playOneShot:恰两次引擎调用 + loop=false + 宿主零恢复 ────────────────

    @Test
    fun `playOneShot loads and plays exactly once loop=false with no host recovery`() {
        val h = Harness(assets = listOf(ANIM_GREETING, ANIM_WALK))
        val echo = h.control.playOneShot("greet")
        assertEquals(
            "成功链=loadVrmaAnimation+playVrmaAnimation 恰两次调用",
            listOf(
                "engine:load:$ANIM_GREETING",
                "engine:play:loop=false,speed=1.0,fade=0.0",
            ),
            h.engineCalls,
        )
        assertFalse("loop 必须 false(引擎接管自然恢复)",
            h.engineCalls[1].contains("loop=true"))
        // 宿主零恢复调用:stop/待机重挂/清待机一概不出现(自然恢复归引擎,
        // VrmaAnimationEngine.kt:564 handleOneShotCompletion 自带淡入 idle)
        assertTrue("不得出现宿主补恢复调用: ${h.engineCalls}",
            h.engineCalls.none {
                it.startsWith("engine:stop") || it.startsWith("engine:idle") ||
                    it.startsWith("engine:clearIdle")
            })
        // 观测正本行与 echo 同源
        assertEquals(
            listOf("MOTION: one-shot '$ANIM_GREETING'(非循环,引擎播完自动淡入待机;宿主不补恢复)"),
            h.motionLines(),
        )
        assertEquals("motion: one-shot '$ANIM_GREETING'(非循环,引擎播完自动淡入待机;宿主不补恢复)", echo)
        // 播动作不写 idle prefs
        assertTrue("playOneShot 不写 idle prefs: ${h.prefsWrites()}", h.prefsWrites().isEmpty())
    }

    @Test
    fun `playOneShot resolves case-insensitively by unique prefix and exact path`() {
        val h = Harness(assets = listOf(ANIM_GREETING, ANIM_WALK))
        assertEquals("motion: one-shot '$ANIM_GREETING'(非循环,引擎播完自动淡入待机;宿主不补恢复)",
            h.control.playOneShot("GREET"))
        val h2 = Harness(assets = listOf(ANIM_GREETING, ANIM_WALK))
        // 完整 assets 路径精确命中(带 .vrma)
        h2.control.playOneShot(ANIM_GREETING)
        assertEquals(listOf("engine:load:$ANIM_GREETING", "engine:play:loop=false,speed=1.0,fade=0.0"),
            h2.engineCalls)
    }

    @Test
    fun `playOneShot ambiguous prefix rejected with match list and zero engine calls`() {
        val h = Harness(
            assets = listOf(ANIM_GREETING, "animations/Greeting Deep Bow.vrma", ANIM_WALK),
        )
        val echo = h.control.playOneShot("greeting")
        // 回显走 S2 脱敏构造正本(XrPanelPersonaCmd.motionIdAmbiguousEcho):
        // 前缀歧义措辞+候选清单原样(候选=目录全路径,motion list 可 copy 对名)
        assertTrue("歧义拒绝回显命中清单: $echo", echo.contains("有歧义") &&
            echo.contains("Greeting While Standing") && echo.contains("Greeting Deep Bow"))
        assertTrue("歧义拒绝带操作名前缀: $echo", echo.contains("motion play:"))
        assertTrue("歧义拒绝零引擎调用: ${h.engineCalls}", h.engineCalls.isEmpty())
    }

    @Test
    fun `playOneShot unknown id rejected with available list and zero engine calls`() {
        val h = Harness(assets = listOf(ANIM_GREETING, ANIM_WALK))
        val echo = h.control.playOneShot("nope")
        assertTrue("不存在回显带可用清单: $echo",
            echo.contains("没有匹配 'nope' 的动作") && echo.contains("Female Normal Walk"))
        assertTrue(h.engineCalls.isEmpty())
    }

    @Test
    fun `unknown id echoes mask long tokens so pasted secrets never hit logcat`() {
        val h = Harness(assets = listOf(ANIM_GREETING, ANIM_WALK))
        // 长 token(≥USAGE_ECHO_MASK_LEN)经 echoSafe 遮罩——`panel motion play
        // <粘贴串>` 的原文不再落 MOTION: 观测行与回显(评审修复:旧回显嵌原始 id)
        val longId = "averylongpasteidtoken"
        val echo = h.control.playOneShot(longId)
        assertTrue("回显遮罩形态: $echo", echo.contains("长21字符不回显"))
        assertFalse("长 token 不落明文: $echo", echo.contains(longId))
        assertTrue("观测行同样遮罩: ${h.motionLines()}",
            h.motionLines().single().contains("长21字符不回显"))
        // 歧义臂同样遮罩:单词长前缀(≥12 字符)全遮;多词长 token 按 echoSafe
        // 规则保留首词遮余段(两个断言各锁一形)
        val h2 = Harness(
            assets = listOf(
                "animations/Supercalifragilistic_one.vrma",
                "animations/Supercalifragilistic_two.vrma",
            ),
        )
        val longAmb = "supercalifragilistic"
        val echo2 = h2.control.playOneShot(longAmb)
        assertTrue("歧义回显遮罩形态: $echo2", echo2.contains("长20字符不回显"))
        assertFalse("歧义回显不落明文: $echo2", echo2.contains(longAmb))
        val h3 = Harness(assets = listOf(ANIM_GREETING, "animations/Greeting While Sitting.vrma"))
        val multi = "Greeting While S"
        val echo3 = h3.control.playOneShot(multi)
        assertTrue("歧义命中双候选: $echo3", echo3.contains("有歧义"))
        assertTrue("多词 token 保留首词遮余段: $echo3",
            echo3.contains("Greeting …(共3词,余段不回显)"))
        // 候选清单里的资产名含该子串属合法(目录原样);用户 token 的引用形态
        // ('…')不再出现 = token 本体已遮
        assertFalse("token 引用形态不落明文: $echo3", echo3.contains("'$multi'"))
    }

    @Test
    fun `playOneShot exists failure rejected without engine calls`() {
        // 清单有/探针无(assets.open 失败路径):拒绝且零调用
        val h = Harness(
            assets = listOf(ANIM_GREETING, ANIM_WALK),
            existsPaths = setOf(ANIM_WALK),
        )
        val echo = h.control.playOneShot("greet")
        assertTrue(echo.contains("assets 里没有 '$ANIM_GREETING'"))
        assertTrue(h.engineCalls.isEmpty())
        assertTrue(h.prefsWrites().isEmpty())
    }

    @Test
    fun `playOneShot load failure rejected with load call only`() {
        val h = Harness(assets = listOf(ANIM_GREETING), loadResult = false)
        val echo = h.control.playOneShot("greet")
        assertTrue(echo.contains("加载失败") && echo.contains("未起播"))
        assertEquals(listOf("engine:load:$ANIM_GREETING"), h.engineCalls)
    }

    // ── ② playLoop ───────────────────────────────────────────────────────────

    @Test
    fun `playLoop plays with loop=true`() {
        val h = Harness(assets = listOf(ANIM_WALK, ANIM_GREETING))
        // 唯一前缀匹配:「female」是「Female Normal Walk」的前缀(id 是名字前缀,
        // 非子串;生产面板传完整 assets 路径走精确命中臂)
        val echo = h.control.playLoop("female")
        assertEquals(
            listOf(
                "engine:load:$ANIM_WALK",
                "engine:play:loop=true,speed=1.0,fade=0.0",
            ),
            h.engineCalls,
        )
        assertEquals("MOTION: loop '$ANIM_WALK'(循环,stop 或换片才停)", h.motionLines().single())
        assertEquals("motion: loop '$ANIM_WALK'(循环,stop 或换片才停)", echo)
    }

    // ── ⑧ playOneShotByAsset:完整路径直入同链,不参与 id 解析 ──────────────────

    @Test
    fun `playOneShotByAsset plays full asset path bypassing id resolution`() {
        // 路径不在 listAnimations 全集里照样播 = 证明解析未参与
        val h = Harness(
            assets = listOf(ANIM_WALK),
            existsPaths = setOf(ANIM_WALK, ANIM_GREETING),
        )
        val echo = h.control.playOneShotByAsset(ANIM_GREETING)
        assertEquals(
            listOf("engine:load:$ANIM_GREETING", "engine:play:loop=false,speed=1.0,fade=0.0"),
            h.engineCalls,
        )
        assertEquals("MOTION: one-shot '$ANIM_GREETING'(非循环,引擎播完自动淡入待机;宿主不补恢复)",
            h.motionLines().single())
        assertEquals("motion: one-shot '$ANIM_GREETING'(非循环,引擎播完自动淡入待机;宿主不补恢复)", echo)
    }

    @Test
    fun `playOneShotByAsset gate reject means zero calls`() {
        val h = Harness(busy = "初始模型加载中", existsPaths = setOf(ANIM_GREETING))
        val echo = h.control.playOneShotByAsset(ANIM_GREETING)
        assertEquals(XrMotionControl.GATE_MOTION_ECHO, echo)
        assertTrue(h.engineCalls.isEmpty())
    }

    @Test
    fun `playOneShotByAsset exists failure rejected without engine calls`() {
        val h = Harness(assets = listOf(ANIM_WALK), existsPaths = emptySet())
        val echo = h.control.playOneShotByAsset(ANIM_GREETING)
        assertTrue(echo.contains("assets 里没有 '$ANIM_GREETING'"))
        assertTrue(h.engineCalls.isEmpty())
    }

    // ── ③ stop ───────────────────────────────────────────────────────────────

    @Test
    fun `stop calls stopVrmaAnimation with 0_2s fade and clears dispatch bookkeeping`() {
        val h = Harness(assets = listOf(ANIM_GREETING))
        h.control.playOneShot("greet")
        val echo = h.control.stop()
        assertEquals("engine:stop:0.2", h.engineCalls.last())
        assertEquals("MOTION: stop(0.2s 淡出回待机/rest)", h.motionLines().last())
        assertEquals("motion: stop(0.2s 淡出回待机/rest)", echo)
        // 簿记归位:describe 不再报「最近派发」
        assertTrue("stop 后 anim 应报无派发: ${h.control.describe()}",
            h.control.describe().contains("anim=无(未派发动作)"))
    }

    @Test
    fun `stop with no mount rejected without engine calls`() {
        val h = Harness(mountNull = true)
        val echo = h.control.stop()
        assertTrue(echo.contains("渲染挂载未就绪"))
        assertTrue(h.engineCalls.isEmpty())
    }

    // ── ④ setIdle:引擎挂载成功才落 prefs;null 臂=清持久+重挂默认 ───────────────

    @Test
    fun `setIdle mounts engine then persists animations-prefixed path in that order`() {
        val h = Harness(assets = listOf(ANIM_X, ANIM_GREETING), defaultIdle = DEFAULT_IDLE, idleStore = null)
        val echo = h.control.setIdle("x")
        assertEquals(
            "写序断言:引擎 setVrmaIdleAnimation 先,prefs saveIdle 后",
            listOf("engine:idle:$ANIM_X", "prefs:idle:$ANIM_X"),
            h.trace,
        )
        assertEquals("MOTION: idle '$ANIM_X'(持久化;引擎立即起播/热切换,不打断在播动作)",
            h.motionLines().single())
        assertEquals("motion: idle '$ANIM_X'(持久化;引擎立即起播/热切换,不打断在播动作)", echo)
        assertEquals("XR 值口径=带 animations/ 前缀的 assets 相对路径(与手机端不带前缀口径差异,类 KDoc)",
            ANIM_X, h.control.currentIdleAsset())
    }

    @Test
    fun `setIdle failure arms never write prefs`() {
        // 引擎挂载失败:零 prefs 写
        val h1 = Harness(assets = listOf(ANIM_X), idleResult = false)
        assertTrue(h1.control.setIdle("x").contains("待机挂载失败"))
        assertTrue("引擎失败臂零 prefs 写: ${h1.prefsWrites()}", h1.prefsWrites().isEmpty())
        // 探针失败(清单有/探针无):零 prefs 写
        val h2 = Harness(assets = listOf(ANIM_X), existsPaths = emptySet())
        h2.control.setIdle("x")
        assertTrue(h2.prefsWrites().isEmpty())
        // 渲染面未就绪:零 prefs 写
        val h3 = Harness(assets = listOf(ANIM_X), mountNull = true)
        h3.control.setIdle("x")
        assertTrue(h3.prefsWrites().isEmpty())
        // 闸拒绝:零 prefs 写
        val h4 = Harness(assets = listOf(ANIM_X), busy = "busy")
        h4.control.setIdle("x")
        assertTrue(h4.prefsWrites().isEmpty())
    }

    @Test
    fun `setIdle null clears persistence and remounts default idle, never clearVrmaIdleAnimation`() {
        val h = Harness(
            assets = listOf(ANIM_X),
            idleStore = ANIM_X,
            defaultIdle = DEFAULT_IDLE,
        )
        val echo = h.control.setIdle(null)
        assertEquals(
            "评审修订两调用断言:saveIdle(null)+setVrmaIdleAnimation(默认),写序=先清持久再重挂",
            listOf("prefs:idle:<null>", "engine:idle:$DEFAULT_IDLE"),
            h.trace,
        )
        assertTrue("不得出现 clearVrmaIdleAnimation(清待机产品语义=回默认,不落 rest pose)",
            h.engineCalls.none { it.startsWith("engine:clearIdle") })
        assertEquals(
            "MOTION: idle 已清自定义待机,回默认 '$DEFAULT_IDLE'" +
                "(持久键已清;一次性动作在播时不打断,播完接管为默认)",
            h.motionLines().single(),
        )
        assertEquals(
            "motion: idle 已清自定义待机,回默认 '$DEFAULT_IDLE'" +
                "(持久键已清;一次性动作在播时不打断,播完接管为默认)",
            echo,
        )
        assertEquals(DEFAULT_IDLE, h.control.currentIdleAsset())
    }

    @Test
    fun `setIdle null gate reject writes nothing`() {
        val h = Harness(busy = "busy", idleStore = ANIM_X)
        val echo = h.control.setIdle(null)
        assertEquals(XrMotionControl.GATE_MOTION_ECHO, echo)
        assertTrue(h.trace.isEmpty())
    }

    @Test
    fun `setIdle null with no mount still clears persistence and reports honestly`() {
        val h = Harness(mountNull = true, idleStore = ANIM_X, defaultIdle = DEFAULT_IDLE)
        val echo = h.control.setIdle(null)
        // 持久意图先落(键已清);重挂失败如实声明,不假装回默认已生效
        assertEquals(listOf("prefs:idle:<null>"), h.trace)
        assertTrue("挂载失败臂回显如实: $echo", echo.contains("持久键已清") && echo.contains("重挂未成功"))
    }

    // ── 统一前置闸:motion 全族零调用零 prefs 写 ──────────────────────────────

    @Test
    fun `busy gate blocks play loop stop idle with echo zero calls and zero prefs`() {
        val h = Harness(
            busy = "初始模型加载中(加载窗口人物暂隐+透视保节拍),稍后再试",
            assets = listOf(ANIM_X, ANIM_GREETING),
            existsPaths = setOf(ANIM_X, ANIM_GREETING),
        )
        assertEquals(XrMotionControl.GATE_MOTION_ECHO, h.control.playOneShot("greet"))
        assertEquals(XrMotionControl.GATE_MOTION_ECHO, h.control.playLoop("greet"))
        assertEquals(XrMotionControl.GATE_MOTION_ECHO, h.control.playOneShotByAsset(ANIM_GREETING))
        assertEquals(XrMotionControl.GATE_MOTION_ECHO, h.control.stop())
        assertEquals(XrMotionControl.GATE_MOTION_ECHO, h.control.setIdle("x"))
        assertEquals(XrMotionControl.GATE_MOTION_ECHO, h.control.setIdle(null))
        assertTrue("闸拒绝零引擎调用: ${h.engineCalls}", h.engineCalls.isEmpty())
        assertTrue("闸拒绝零 prefs 写: ${h.prefsWrites()}", h.prefsWrites().isEmpty())
        // 拒绝也进观测日志(MOTION: 前缀),冒烟可判
        assertEquals(6, h.motionLines().size)
    }

    // ── ⑥ expr 族:闸/set 双日志行/clamp/名字不改写/clear ──────────────────────

    @Test
    fun `busy gate blocks expr set and clear with zero face calls`() {
        val h = Harness(busy = "切换加载中")
        assertEquals(XrMotionControl.GATE_EXPR_ECHO, h.control.setExpression("happy", 1f))
        assertEquals(XrMotionControl.GATE_EXPR_ECHO, h.control.clear())
        assertTrue("expr 闸拒绝零 faceApply: ${h.faceApplied}", h.faceApplied.isEmpty())
        assertEquals("expr 闸拒绝零 faceClear", 0, h.faceClearCount)
        assertTrue("闸拒绝零引擎调用(不直写 mount): ${h.engineCalls}", h.engineCalls.isEmpty())
        // set 与 clear 两次拒绝各落一条闸观测行(正文一致)
        assertEquals(
            listOf(
                "EXPR: 初始/切换加载中(表情通道暂停)",
                "EXPR: 初始/切换加载中(表情通道暂停)",
            ),
            h.exprLines(),
        )
    }

    @Test
    fun `expr set emits exactly one EXPR and one EMOTION manual log line with clamped weight`() {
        val h = Harness(faceWords = listOf("happy"))
        val echo = h.control.setExpression("happy", 5f)
        // 权重 clamp 到 FaceDriver 同款域 0~1,观测面记钳后值
        assertEquals(listOf("happy" to 1.0f), h.faceApplied)
        assertEquals("EXPR: manual 'happy' w=1.0(保持至替换/清除)", h.exprLines().single())
        assertEquals("EMOTION: manual 'happy' w=1.0(手动;保持至替换/清除)", h.emotionLines().single())
        assertEquals("expr: manual 'happy' w=1.0(保持至替换/清除)", echo)
        assertEquals("happy", h.control.currentManualExpression())
    }

    @Test
    fun `expr set clamps negative weight to zero`() {
        val h = Harness(faceWords = listOf("sad"))
        h.control.setExpression("sad", -0.5f)
        assertEquals(listOf("sad" to 0.0f), h.faceApplied)
        assertEquals("EXPR: manual 'sad' w=0.0(保持至替换/清除)", h.exprLines().single())
        assertEquals("EMOTION: manual 'sad' w=0.0(手动;保持至替换/清除)", h.emotionLines().single())
    }

    @Test
    fun `expr set passes name untouched for FaceDriver casing resolution`() {
        val h = Harness(faceWords = listOf("blinkLeft"))
        h.control.setExpression("BlinkLEFT", 1f)
        // 大小写归一交 FaceDriver.resolveExpression 语义,宿主不改写
        assertEquals(listOf("BlinkLEFT" to 1.0f), h.faceApplied)
    }

    @Test
    fun `expr set never writes the mount expression channel directly`() {
        val h = Harness(faceWords = listOf("happy"))
        h.control.setExpression("happy", 1f)
        h.control.clear()
        // 仲裁唯一入口=faceApply/faceClear 闭包;mount 表情通道(engine:setExpression/
        // clearAllExpressions)零出现(直写会被 FaceDriver 静音帧 erase)
        assertTrue(h.engineCalls.none {
            it.startsWith("engine:setExpression") || it.startsWith("engine:clearAllExpressions")
        })
    }

    @Test
    fun `expr clear calls faceClear logs and resets manual bookkeeping`() {
        val h = Harness(faceWords = listOf("happy"))
        h.control.setExpression("happy", 1f)
        val echo = h.control.clear()
        assertEquals(1, h.faceClearCount)
        assertEquals("EXPR: clear(缓动回中性)", h.exprLines().last())
        assertEquals("expr: clear(缓动回中性)", echo)
        assertNull("清除后簿记归无", h.control.currentManualExpression())
    }

    @Test
    fun `expr set with blank name rejected without face calls`() {
        val h = Harness(faceWords = listOf("happy"))
        val echo = h.control.setExpression("   ", 1f)
        assertTrue(echo.contains("缺表情名"))
        assertTrue(h.faceApplied.isEmpty())
    }

    @Test
    fun `expr set rejects non finite weight before face apply with zero bookkeeping`() {
        val h = Harness(faceWords = listOf("happy"))
        // Float.coerceIn 对 NaN 两向比较皆 false 原样返回——不拒会把 NaN 直通
        // FaceDriver/EmotionBlender,HOLD_NO_RESET 下逐帧写 NaN(解析层
        // XrPanelPersonaCmd.parseExprSet 已拒,本臂兜非面板入口)
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val echo = h.control.setExpression("happy", bad)
            assertTrue("非有限权重拒绝: $echo", echo.contains("非有限数,已拒绝"))
            assertTrue(echo.contains("未落会话态"))
        }
        assertTrue("非有限权重零 faceApply: ${h.faceApplied}", h.faceApplied.isEmpty())
        assertTrue("非有限权重零簿记: ${h.control.currentManualExpression()}",
            h.control.currentManualExpression() == null)
        assertTrue("非有限权重零 EMOTION 行: ${h.emotionLines()}", h.emotionLines().isEmpty())
    }

    @Test
    fun `expr set rejected honestly when session not ready without manual bookkeeping`() {
        // 会话未就绪(faceDriver 空/重建 handOver 窗口/重建双失败 = 宿主闭包
        // 返回 false):如实拒绝,零 faceApply、零簿记、零 EMOTION 行——不落
        // 「接受但不生效」假象(评审修复:expr 族就绪拒绝臂)
        val h = Harness(faceWords = listOf("happy"), sessionReady = false)
        val echo = h.control.setExpression("happy", 1f)
        assertTrue("回显如实拒绝: $echo", echo.contains("未生效") && echo.contains("会话未就绪"))
        assertTrue("回显含重发指引: $echo", echo.contains("会话恢复后重发"))
        assertTrue("零 faceApply: ${h.faceApplied}", h.faceApplied.isEmpty())
        assertNull("零簿记", h.control.currentManualExpression())
        assertTrue("零 EMOTION 行: ${h.emotionLines()}", h.emotionLines().isEmpty())
        assertTrue("拒绝进观测日志: ${h.exprLines()}", h.exprLines().single().contains("会话未就绪"))
        // 会话名超长时回显脱敏(粘贴滑手 token 不落 logcat)
        val h2 = Harness(sessionReady = false)
        val longName = "averylongpastedname"
        val echo2 = h2.control.setExpression(longName, 1f)
        assertFalse("长名不落明文: $echo2", echo2.contains(longName))
        assertTrue(echo2.contains("长19字符不回显"))
    }

    @Test
    fun `expr clear rejected honestly when session not ready keeps bookkeeping`() {
        val h = Harness(faceWords = listOf("happy"))
        h.control.setExpression("happy", 1f)
        h.sessionReady = false
        val echo = h.control.clear()
        assertTrue("回显如实拒绝: $echo", echo.contains("clear 未执行") && echo.contains("会话未就绪"))
        assertEquals("零 faceClear", 0, h.faceClearCount)
        // 簿记保留(清除未发生,如实回中性需等会话恢复后重发)
        assertEquals("happy", h.control.currentManualExpression())
    }

    @Test
    fun `onSessionReplaced clears manual bookkeeping with observation line`() {
        // 有簿记:清零 + 观测行(重建静默终止手动 hold 不再零观测;评审修复)
        val h = Harness(faceWords = listOf("happy"))
        h.control.setExpression("happy", 1f)
        h.control.onSessionReplaced()
        assertNull("重建后簿记归无(新会话 FaceDriver 回中性)", h.control.currentManualExpression())
        assertTrue("describeFace 不再宣称保持中: ${h.control.describeFace()}",
            h.control.describeFace().contains("无手动表情"))
        val obs = h.exprLines().filter { it.contains("会话重建/失效") }
        assertEquals("清簿记带观测行", 1, obs.size)
        assertTrue("观测行点名被清表情: ${obs.single()}", obs.single().contains("'happy'"))
        // 无簿记:静默 no-op(不刷屏)
        val h2 = Harness()
        h2.control.onSessionReplaced()
        assertEquals("无簿记零观测行", 0, h2.exprLines().size)
    }

    @Test
    fun `expr set success echo masks long names but keeps short ones verbatim`() {
        // F3:success echo/EMOTION 行的名字经 echoSafe;短名(<12 字符)逐位不变
        // (既有冒烟形态不破,由上方 exact-string 断言锁),长名遮罩
        val h2 = Harness(faceWords = listOf("happy"))
        val longName = "averylongexpression"
        val echo = h2.control.setExpression(longName, 1f)
        assertFalse("长名不落 echo: $echo", echo.contains(longName))
        assertTrue("echo 遮罩形态: $echo", echo.contains("长19字符不回显"))
        assertTrue("EMOTION 行遮罩形态: ${h2.emotionLines()}",
            h2.emotionLines().all { it.contains("长19字符不回显") })
        assertEquals("faceApply 仍收原名(FaceDriver 解析不受脱敏影响)",
            listOf(longName to 1.0f), h2.faceApplied)
        assertEquals("簿记收原名(页面复显不受脱敏影响)",
            longName, h2.control.currentManualExpression())
    }

    // ── 词表读缝(不设闸;双来源徽标)────────────────────────────────────────────

    @Test
    fun `expressions lists vocabulary with dual source badges when emotion seam wired`() {
        val h = Harness(
            faceWords = listOf("happy", "blinkLeft", "relaxed"),
            emotions = setOf("happy", "relaxed", "neutral"),
        )
        val lines = h.control.expressions()
        assertEquals(
            listOf(
                "expr: 词表 4 名(模型词表+情绪词表)",
                "expr: happy(模型词表+情绪词表)",
                "expr: blinkLeft(模型词表)",
                "expr: relaxed(模型词表+情绪词表)",
                "expr: neutral(情绪词表)",
            ),
            lines,
        )
        assertEquals(listOf("happy", "blinkLeft", "relaxed", "neutral"), h.control.expressionNames())
    }

    @Test
    fun `expressions degrades to merged seam badge when emotion seam unwired`() {
        val h = Harness(faceWords = listOf("happy", "blinkLeft"))
        assertEquals(
            listOf(
                "expr: 词表 2 名(faceList 合并缝,来源徽标未分)",
                "expr: happy",
                "expr: blinkLeft",
            ),
            h.control.expressions(),
        )
    }

    @Test
    fun `describe and describeFace read without gate and declare unknowns honestly`() {
        val h = Harness(
            assets = listOf(ANIM_GREETING),
            idleStore = ANIM_X,
            defaultIdle = DEFAULT_IDLE,
            busy = "busy",
        )
        // 读缝不设闸:闸挂起时 describe 照常可观测(窗口期 state 是观察通道)
        val d0 = h.control.describe()
        assertTrue(d0.contains("anim=无(未派发动作)"))
        assertTrue("持久待机回显: $d0", d0.contains("idle='$ANIM_X'(持久)"))
        assertTrue("如实声明 one-shot 进度不可查询: $d0",
            d0.contains("one-shot 进行中未知(引擎无查询缝,佩戴判定)"))
        h.busy = null
        h.control.playOneShot("greet")
        assertTrue(h.control.describe().contains("anim='$ANIM_GREETING'(最近派发)"))
        h.mountNull = true
        assertTrue(h.control.describe().contains("anim=未佩戴(渲染面未就绪)"))
        // face 行
        assertTrue(h.control.describeFace().contains("face: 无手动表情"))
        h.mountNull = false
        h.control.setExpression("happy", 1f)
        assertTrue(h.control.describeFace().contains("手动表情='happy' w=1.0"))
        assertTrue(h.control.describeFace().contains("词表=1 名"))
    }

    @Test
    fun `describe falls back to default idle when nothing persisted`() {
        val h = Harness(defaultIdle = DEFAULT_IDLE)
        assertTrue(h.control.describe().contains("idle=默认('$DEFAULT_IDLE')"))
        assertEquals(DEFAULT_IDLE, h.control.currentIdleAsset())
    }

    // ── ⑦ buildCatalog:tag 转换与手机正本同规则 ──────────────────────────────

    @Test
    fun `buildCatalog folds case and symbols to underscores and skips pure chinese names`() {
        val h = Harness()
        val catalog = h.control.buildCatalog(
            listOf(
                "animations/My Cool Action.vrma",
                "animations/A&B.vrma",
                "animations/纯中文.vrma",
                "animations/my_cool_action.vrma", // tag 去重(先到先得)
                "animations/03_打招呼/Wave.vrma", // 子文件夹 → 分类
            ),
        )
        assertEquals(
            // "&"→and 先于符号折叠(app LlmActionCatalog.kt:19-23 规则),故 A&B→aandb
            listOf("my_cool_action", "aandb", "wave"),
            catalog.map { it.tag },
        )
        val wave = catalog.last()
        assertEquals("Wave", wave.label)
        assertEquals("03_打招呼", wave.category)
        assertEquals("animations/03_打招呼/Wave.vrma", wave.assetPath)
        // 根文件分类归「基础动作」;assetPath 原样直通(含空格)
        assertEquals("基础动作", catalog[0].category)
        assertEquals("animations/My Cool Action.vrma", catalog[0].assetPath)
        assertEquals("My Cool Action", catalog[0].label)
    }

    @Test
    fun `sanitizeActionTag matches the phone canonical rule bit for bit`() {
        // 与 app LlmActionCatalog.kt:19-23 同规则:小写、&→and(**先于**符号折叠,
        // 故 A&B→aandb)、非 a-z0-9 折下划线、去首尾下划线;纯中文转出空串(目录跳过)
        assertEquals("my_cool_action", XrMotionControl.sanitizeActionTag("My Cool Action"))
        assertEquals("aandb", XrMotionControl.sanitizeActionTag("A&B"))
        assertEquals("idle_stand", XrMotionControl.sanitizeActionTag("Idle--Stand.."))
        assertEquals("", XrMotionControl.sanitizeActionTag("纯中文"))
        assertEquals("", XrMotionControl.sanitizeActionTag("---"))
        assertEquals("wave_2", XrMotionControl.sanitizeActionTag("Wave 2"))
    }

    // ── 链路连贯性:一次播 → stop → 清待机(闸关闭全链)────────────────────────

    @Test
    fun `full chain one shot stop clear idle keeps engine calls minimal`() {
        val h = Harness(assets = listOf(ANIM_GREETING, ANIM_X), defaultIdle = DEFAULT_IDLE)
        h.control.playOneShot("greet")
        h.control.stop()
        h.control.setIdle("x")
        h.control.setIdle(null)
        assertEquals(
            listOf(
                "engine:load:$ANIM_GREETING",
                "engine:play:loop=false,speed=1.0,fade=0.0",
                "engine:stop:0.2",
                "engine:idle:$ANIM_X",
                "prefs:idle:$ANIM_X",
                "prefs:idle:<null>",
                "engine:idle:$DEFAULT_IDLE",
            ),
            h.trace,
        )
    }
}
