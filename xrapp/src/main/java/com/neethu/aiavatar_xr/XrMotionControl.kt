package com.neethu.aiavatar_xr

import com.neethu.corelib.AvatarActor
import com.neethu.orchestrator.gesture.ActionEntry

/**
 * XR 动作/表情执行正本(阶段4 分片 s3-motion-executor;计划 §6.1 阶段4「动作
 * 表情」执行层):一次/循环/停止/待机四命令 + 手动表情 set/clear + 动作目录,
 * **motion 与 expr 两族共用同一前置闸**。全部依赖以 lambda 注入保证纯 JVM 可测
 * ([XrMotionControlTest] 直打本类);本类不持线程、不持 Handler——调用方主线程
 * 收口(XR_CMD onReceive / 面板触摸 / FaceDriver Choreographer 同线程纪律,
 * Filament 1.68.3 线程契约,stage3 §8.1 SIGABRT 前科)。
 *
 * 引擎合同(读码依据,全部只读既有引擎面,不改 orchestrator/corelib):
 * - 一次动作 = `loadVrmaAnimation` → `playVrmaAnimation(loop=false)`,宿主
 *   **不得手动补恢复**——引擎 [VrmaAnimationEngine.handleOneShotCompletion]
 *   (VrmaAnimationEngine.kt:564)播完自带 `stop(0.25s)` 淡入 idle;桥面
 *   XrAvatarMount.kt:719-739 三缝齐、XrBrainHost.kt:1647-1661 全转发。
 * - 循环动作 = `loop=true`(stop 或换片才停);会话 interrupt 会停手势槽
 *   (AvatarSession.kt:1179 gestureDriver.stop)——手动循环与 LLM 手势共用同一
 *   引擎槽,打断语义与手机同款,如实入档不重复实现。
 * - 停止 = `stopVrmaAnimation(fade 0.2f)` 淡出回待机/rest。
 * - 待机 = `setVrmaIdleAnimation(path)`:引擎立即起播/热切换且**不打断在播动作**
 *   (VrmaAnimationEngine.kt:276-298);现挂同路径时引擎短路零写动
 *   (SoulLinkRenderer.kt:2516 `idleSource==path return true`)。
 * - 「清待机」的产品语义 = 清持久键 + 立即重挂默认待机,**不落 rest pose**:
 *   引擎挂 null 停播回 rest pose(SoulLinkRenderer.kt:2548-2551 →
 *   VrmaAnimationEngine.kt:280-287,rest pose 读作双臂展开),而 XR 默认装配
 *   恒挂 [MainActivity.IDLE_ASSET](MainActivity.kt:386),跨模型重挂由
 *   pipeline idleAsset 承担(XrAvatarPipeline.kt:313)——故挂默认而非清空。
 *
 * 两族闸(评审修订):[busyGate] 接 S5 的 modelSwitchBusy 同源缝
 * (MainActivity.kt:542-544,初始加载窗口旗 + pipeline.busyReason)。
 * motion 族窗口内触碰 mount 动画 = 写写竞争(stage3 §4-1 教训),拒绝;
 * expr 族窗口内 `faceApply` 落 FaceDriver 会话态不触 mount,但其 morph 写出经
 * 桥被窗口闸吞(XrBrainHost.kt:1627-1640 setExpression 直接 return)而
 * FaceDriver sent 簿记照记(FaceDriver.kt:396-409),关窗后 dedup 抑制重写 =
 * 手动表情静默丢失——故窗口内一律拒绝,回显 [GATE_EXPR_ECHO],不落「接受但
 * 不生效」假象。describe/expressions/词表读缝不设闸(state 是窗口期观察通道,
 * XrCommands.kt:98-99 既有口径)。
 *
 * 表情仲裁(sharedContracts 唯一入口):set/clear 全部经 [faceApply]/[faceClear]
 * 闭包走 `session.faceDriver.applyManualExpression/clearManualExpression`
 * (FaceDriver.kt:221-224/243,EmotionBlender HOLD_NO_RESET,保持至替换/清除),
 * **本类不直写 controller.setExpression 绕过仲裁**(直写会被 FaceDriver 静音帧
 * erase);名字大小写归一交 FaceDriver.resolveExpression 语义,宿主不改写,回显
 * 里原始 token 经 PanelSmokeCmd.echoSafe 脱敏(粘贴滑手不落 logcat)。两闭包
 * 返回 Boolean=会话就绪事实:faceDriver 空或应用在途(重建 handOver 窗口,
 * session 字段仍指已 close 的旧会话)时 false,本类如实拒绝不落
 * 「接受但不生效」假象(评审修复:expr 族就绪拒绝臂,与 motion 族 mount() null
 * 臂同型)。AI 情绪在句子开播时刻经 EmotionChanged 发射(AvatarSession.kt:584-592),
 * 谁后到谁覆盖——仲裁核心零改动复用。引擎手动链不 emit 事件(FaceDriver.kt:221-224
 * 只调 blender.apply),故 set 成功时本类补两条观测正本日志:命令面
 * `EXPR: manual`(与引擎不回传的会话态对齐)+ 观测面 `EMOTION: manual`(冒烟
 * 判定「手动表情可见」的生产者)。手动 hold 是会话态:会话重建/失效由宿主经
 * [onSessionReplaced] 通知本类清簿记(新会话 FaceDriver 回中性)。
 *
 * prefs 缝([loadIdle]/[saveIdle]):键 = [KEY_IDLE_ANIMATION](= 手机端
 * app LlmActionCatalog.kt:7 的 `ai_idle_animation` 同名,常量本地声明,
 * **不 import :app**)。值口径差异如实声明:手机 assets 模式存**不带**
 * animations/ 前缀的 relativePath(LlmActionCatalog.kt:108-113 idlePrefValueFor
 * 实证),XR 侧存**带 animations/ 前缀**的 assets 相对路径——与 XR 装配挂载/
 * [exists] 探针/[listAnimations] 直通(XR 无 ext: 外置模式)。两端 sandbox
 * 独立且阶段4 无导入导出,不构成行为冲突;阶段5 导入导出若涉该键须按端内
 * 口径转换,防踩。
 *
 * 回显契约:每个执行命令返回一行 echo 文案(接受/拒绝都返回,调用方直传
 * onDone/notice,不二次拼装);同时经 [log] 打观测正本行(`MOTION:`/`EXPR:`/
 * `EMOTION:` 前缀,冒烟判定正本,sharedContracts「观测标记」条)。echo 与日志
 * 正文一致,仅前缀不同(`MOTION: X` ↔ `motion: X`)。
 *
 * 不触碰面:mount 走动/根变换/相机/呼吸(各自正本类所有);不设线程;不认领
 * XrApplyStatusMachine(动作/表情操作不进共享状态机,与 lore 热应用同款)。
 */
class XrMotionControl(
    /** assets 存在探针(主线程直读;S5 接 assets.open 试开闭包)。 */
    private val exists: (String) -> Boolean,
    /** assets animations/ 全集(带 animations/ 前缀的 assets 相对路径;S5 接 assets.list)。 */
    private val listAnimations: () -> List<String>,
    /** 当前渲染挂载(null=未佩戴/未就绪;XrAvatarMount 实现 AvatarActor,桥面见 XrAvatarMount.kt:705-739)。 */
    private val mount: () -> AvatarActor?,
    /**
     * 手动表情应用(唯一仲裁入口;S5 接 session.faceDriver.applyManualExpression)。
     * 返回值 = 会话就绪事实(评审修复:expr 族就绪拒绝臂):true=已写入活会话
     * FaceDriver;false=会话未就绪(faceDriver 空=会话未装配/重建双失败,或
     * 应用在途 busy 窗口——重建 handOver 期间 session 字段仍指已 close 的旧
     * 会话,写入随旧会话销毁)。执行侧据此如实拒绝,不落「接受但不生效」假象。
     */
    private val faceApply: (name: String, weight: Float) -> Boolean,
    /** 手动表情清除(S5 接 session.faceDriver.clearManualExpression;返回值语义同 [faceApply])。 */
    private val faceClear: () -> Boolean,
    /** 表情词表(faceList 合并缝;S5 接 availableExpressions + knownEmotionNames 并集)。 */
    private val faceList: () -> List<String>,
    /** 情绪词表(可选分来源缝;S5 接 faceDriver.knownEmotionNames,未接线时全徽标降级)。 */
    private val faceEmotions: () -> Set<String> = { emptySet() },
    /** 两族统一前置闸(null=放行;S5 接 MainActivity.modelSwitchBusy 同源缝)。 */
    private val busyGate: () -> String?,
    /** 默认待机 assets 路径(S5 接 MainActivity.IDLE_ASSET;清待机回默认用)。 */
    private val defaultIdleAsset: String,
    /** 待机持久键读(null=未持久化;S5 接 demo_settings 的 [KEY_IDLE_ANIMATION])。 */
    private val loadIdle: () -> String?,
    /** 待机持久键写(null=清键;S5 接同一键的 put/remove)。 */
    private val saveIdle: (String?) -> Unit,
    /** 观测日志(冒烟判定正本前缀行经此出;S5 接 Log.i 行)。 */
    private val log: (String) -> Unit,
) {

    // ── 簿记(宿主侧可观测面;引擎无查询缝,均为「最近一次派发」口径)────────

    /** 最近一次成功派发的动作 assets 路径(null=未派发;stop 后清空)。 */
    private var lastDispatched: String? = null

    /** 最近一次手动表情(null=无;簿记口径,不追踪 AI 情绪覆盖——引擎无查询缝)。 */
    private var lastManual: Pair<String, Float>? = null

    // ── motion 族 ─────────────────────────────────────────────────────────

    /**
     * 播一次([id] 唯一前缀解析 → exists 校验 → load → play 链,loop=false)。
     * 成功后**不补恢复**:引擎播完自动淡入待机(VrmaAnimationEngine.kt:564)。
     */
    fun playOneShot(id: String): String {
        gateEcho(GATE_MOTION_ECHO)?.let { return it }
        val m = mount() ?: return rejectNoMount("play_one_shot")
        val resolved = resolveId(id) ?: return motionReject(unknownIdEcho("play", id))
        return dispatchPlay(m, resolved, loop = false)
    }

    /**
     * 播循环([id] 解析同 [playOneShot];loop=true,stop 或换片才停)。手动循环
     * 与 LLM 手势共用同一引擎槽,会话 interrupt 会停掉它(AvatarSession.kt:1179)。
     */
    fun playLoop(id: String): String {
        gateEcho(GATE_MOTION_ECHO)?.let { return it }
        val m = mount() ?: return rejectNoMount("play_loop")
        val resolved = resolveId(id) ?: return motionReject(unknownIdEcho("loop", id))
        return dispatchPlay(m, resolved, loop = true)
    }

    /**
     * 按完整 assets 路径播一次(评审修订新增;S5 挥手入口消费:
     * XrInteraction.WAVE_ANIM_ASSET 等已知完整路径直接播)。与 [playOneShot]
     * 共用同一条私有链(闸 → exists → load → play loop=false),仅跳过 id 解析。
     */
    fun playOneShotByAsset(assetPath: String): String {
        gateEcho(GATE_MOTION_ECHO)?.let { return it }
        val m = mount() ?: return rejectNoMount("play_one_shot")
        return dispatchPlay(m, assetPath, loop = false)
    }

    /** 停止当前动作(0.2s 淡出回待机/rest;两族闸前置)。 */
    fun stop(): String {
        gateEcho(GATE_MOTION_ECHO)?.let { return it }
        val m = mount() ?: return rejectNoMount("stop")
        m.stopVrmaAnimation(fadeSeconds = STOP_FADE_SECONDS)
        lastDispatched = null
        val body = "stop(0.2s 淡出回待机/rest)"
        log("MOTION: $body")
        return motionEcho(body)
    }

    /**
     * 设待机。[id] = 动作 id(解析同 [playOneShot])或 null(评审修订:清持久键
     * + 立即回默认待机,不落 rest pose——依据见类 KDoc「清待机」段)。
     *
     * 写序:有 id 臂 = 引擎挂载成功后**才**写持久键(失败臂零 prefs 写);
     * null 臂 = 先清持久键(持久意图不受渲染面影响)再重挂默认(挂载失败只影响
     * 本帧画面,模型重载时 pipeline idleAsset 兜底)。挂载成功 = 引擎立即起播/
     * 热切换且不打断在播动作(VrmaAnimationEngine.kt:276-298);现挂同路径时
     * 引擎短路零写动(SoulLinkRenderer.kt:2516),回显如实。
     */
    fun setIdle(id: String?): String {
        if (id == null) {
            gateEcho(GATE_MOTION_ECHO)?.let { return it }
            saveIdle(null)
            val ok = mount()?.setVrmaIdleAnimation(defaultIdleAsset) == true
            return if (ok) {
                val body = "idle 已清自定义待机,回默认 '$defaultIdleAsset'" +
                    "(持久键已清;一次性动作在播时不打断,播完接管为默认)"
                log("MOTION: $body")
                motionEcho(body)
            } else {
                val body = "idle 持久键已清,但默认待机重挂未成功(渲染面未就绪或挂载失败;" +
                    "模型重载时经 pipeline idleAsset 重挂默认 '$defaultIdleAsset')"
                log("MOTION: $body")
                motionEcho(body)
            }
        }
        gateEcho(GATE_MOTION_ECHO)?.let { return it }
        val m = mount() ?: return rejectNoMount("set_idle")
        val resolved = resolveId(id) ?: return motionReject(unknownIdEcho("idle", id))
        if (!exists(resolved)) {
            return motionReject("assets 里没有 '$resolved'(待机未改;可用: ${animationListText()})")
        }
        if (!m.setVrmaIdleAnimation(resolved)) {
            return motionReject("'$resolved' 待机挂载失败(未改持久键;解析/加载错误见引擎日志)")
        }
        // XR 值口径:带 animations/ 前缀的 assets 相对路径(与手机端不带前缀口径
        // 差异如实声明,类 KDoc prefs 段);引擎挂载成功后才落盘
        saveIdle(resolved)
        val body = "idle '$resolved'(持久化;引擎立即起播/热切换,不打断在播动作)"
        log("MOTION: $body")
        return motionEcho(body)
    }

    // ── expr 族 ───────────────────────────────────────────────────────────

    /**
     * 应用手动表情(闸 → 会话就绪闸 → [faceApply] → 双日志行)。权重按
     * FaceDriver 同款域钳制 0~1(FaceDriver.kt:223 coerceIn,观测面记钳后值);
     * **非有限权重(NaN/Infinity)先行拒绝**(评审修复:Float.coerceIn 对 NaN
     * 两向比较皆 false 原样返回,不拒会把 NaN 直通 FaceDriver/EmotionBlender,
     * HOLD_NO_RESET 下该 morph 通道逐帧写 NaN——解析层
     * XrPanelPersonaCmd.parseExprSet 已拒,本臂兜非面板入口);名字原样透传
     * (大小写归一交 FaceDriver.resolveExpression,宿主不改写,回显经 echoSafe
     * 脱敏)。词表外名字也照常 apply(FaceDriver KDoc:per-morph gate 落 send
     * 时丢弃)。
     */
    fun setExpression(name: String, weight: Float): String {
        gateEcho(GATE_EXPR_ECHO)?.let { return it }
        val n = name.trim()
        if (n.isEmpty()) return exprEcho("缺表情名(expr 词表看可用名字)")
        if (!weight.isFinite()) {
            val body = "权重非有限数,已拒绝(合法域 ${WEIGHT_MIN}~${WEIGHT_MAX};未落会话态)"
            log("EXPR: $body")
            return exprEcho(body)
        }
        val w = weight.coerceIn(WEIGHT_MIN, WEIGHT_MAX)
        if (!faceApply(n, w)) {
            // 会话未就绪如实拒绝(评审修复:expr 族此前缺就绪拒绝臂,会话空档
            // [未装配/重建双失败/重建 handOver 窗口] 内回显成功+簿记置位,写入
            // 实际未发生或随旧会话销毁=「接受但不生效」假象)
            val body = "manual '${PanelSmokeCmd.echoSafe(n)}' 未生效:会话未就绪" +
                "(重建/装配空档;会话恢复后重发)"
            log("EXPR: $body")
            return exprEcho(body)
        }
        lastManual = n to w
        // 回显/观测行的名字经 echoSafe 脱敏(评审修复:expr 族错误/成功回显均
        // 直落 logcat,粘贴滑手的 token 原样泄漏);faceApply/lastManual 仍收
        // 原名(FaceDriver 解析与 UI 复显不受脱敏影响)
        val shown = PanelSmokeCmd.echoSafe(n)
        val cmdBody = "manual '$shown' w=${weightText(w)}(保持至替换/清除)"
        val obsBody = "manual '$shown' w=${weightText(w)}(手动;保持至替换/清除)"
        log("EXPR: $cmdBody")
        // 引擎手动链不 emit 事件(FaceDriver.kt:221-224 只调 blender.apply),
        // 观测正本由宿主日志补位(判据生产者,sharedContracts「观测标记」条)
        log("EMOTION: $obsBody")
        return exprEcho(cmdBody)
    }

    /** 清除手动表情(闸 → 会话就绪闸 → [faceClear];缓动回中性)。 */
    fun clear(): String {
        gateEcho(GATE_EXPR_ECHO)?.let { return it }
        if (!faceClear()) {
            val body = "clear 未执行:会话未就绪(重建/装配空档;会话恢复后重发)"
            log("EXPR: $body")
            return exprEcho(body)
        }
        lastManual = null
        val body = "clear(缓动回中性)"
        log("EXPR: $body")
        return exprEcho(body)
    }

    /**
     * 会话替换/失效通知(宿主在会话重建成功/重建双失败/全生命周期关闭时调用,
     * XrBrainHost.onSessionReplaced 缝):手动表情簿记清零。手动 hold 是
     * FaceDriver 会话态(EmotionBlender HOLD_NO_RESET 随会话实例存续),旧会话
     * 销毁即回中性,簿记不清则动作表情页「表情:」行与 XR-STATE face 行复显
     * 过期口径(「保持至替换/清除」实际已被重建静默终止)。有簿记时补一条观测
     * 行(评审修复:重建终止手动 hold 此前零观测);无簿记时静默(no-op 不刷屏)。
     * 仅簿记与日志,不触引擎/闸(旧会话已 close,对引擎零调用)。
     */
    fun onSessionReplaced() {
        val manual = lastManual ?: return
        lastManual = null
        log(
            "EXPR: 会话重建/失效,手动表情 '${PanelSmokeCmd.echoSafe(manual.first)}' " +
                "簿记清零(手动 hold 是会话态,随旧会话销毁;新会话回中性,需要时重发)",
        )
    }

    /**
     * 表情词表行清单(带来源徽标)。词表 = [faceList](S5 接 availableExpressions
     * + knownEmotionNames 并集);[faceEmotions] 已接线时逐名标来源(模型词表/
     * 情绪词表),未接线时统一「合并缝」徽标降级——两种装配形态都如实声明。
     * 纯读,不设闸(窗口期 state 仍是观察通道)。
     */
    fun expressions(): List<String> {
        val names = expressionNames()
        val modelSet = faceList().toSet()
        val emotions = faceEmotions()
        return if (emotions.isEmpty()) {
            listOf("expr: 词表 ${names.size} 名(faceList 合并缝,来源徽标未分)") +
                names.map { "expr: $it" }
        } else {
            listOf("expr: 词表 ${names.size} 名(模型词表+情绪词表)") + names.map { name ->
                val inModel = name in modelSet
                val inEmotion = name in emotions
                val badge = when {
                    inModel && inEmotion -> "(模型词表+情绪词表)"
                    inModel -> "(模型词表)"
                    else -> "(情绪词表)"
                }
                "expr: $name$badge"
            }
        }
    }

    /** 表情词表名字全集(faceList 序在前,情绪缝独有名垫后;面板 exprList 缝直用)。 */
    fun expressionNames(): List<String> {
        val base = faceList()
        val extra = faceEmotions().filterNot { it in base.toSet() }
        return base + extra
    }

    // ── 目录 ──────────────────────────────────────────────────────────────

    /**
     * 由 assets 路径全集生成 `<act:` 动作目录(评审口径:XR 打包小全集,非手机
     * 347 全量)。tag 转换 = [sanitizeActionTag] 本地实现,与手机正本
     * app LlmActionCatalog.kt:19-23 同规则(小写、&→and、非 a-z0-9 折下划线、
     * 去首尾下划线);转不出 tag 的(纯中文名等)跳过——XR 不复制手机的
     * CHINESE_NAME_TAGS 别名表,打包小集里出现纯中文名即如实缺席。同名 tag 去重
     * (先到先得);分类 = animations/ 下第一级子文件夹,根文件归「基础动作」
     * (对齐 LlmActionCatalog.kt:70)。产物接 AvatarSession.actionCatalog
     * (AvatarSession.kt:334-339,setter 直挂 GestureDriver),注入缝在 S5。
     * 纯函数:不触引擎、不设闸。
     */
    fun buildCatalog(paths: List<String>): List<ActionEntry> {
        val entries = ArrayList<ActionEntry>()
        val seen = HashSet<String>()
        for (path in paths) {
            val file = path.substringAfterLast('/')
            val base = file.removeSuffix(".vrma")
            val tag = sanitizeActionTag(base)
            if (tag.isEmpty() || !seen.add(tag)) continue
            val rel = path.removePrefix(ANIMATIONS_PREFIX)
            val category = if ('/' in rel) rel.substringBefore('/') else "基础动作"
            entries += ActionEntry(tag = tag, label = base, category = category, assetPath = path)
        }
        return entries
    }

    // ── 读缝(面板/S5 快照消费;纯读,不设闸)─────────────────────────────────

    /**
     * 动作状态行(XR-STATE motion 行正本;`panel motion state` 同源):
     * `anim=` = 最近派发的动作 assets(引擎无查询缝,one-shot 播完与否未知,
     * 故只报「最近派发」口径;stop 后清空);`idle=` = 持久待机(无持久键 =
     * 默认待机);`one-shot 进行中未知(引擎无查询缝,佩戴判定)` = 如实声明
     * 播放进度不可查询,渲染挂载是否就绪(佩戴)是唯一可判定项。
     */
    fun describe(): String {
        val idleShown = loadIdle()?.takeIf { it.isNotBlank() }?.let { "'$it'(持久)" }
            ?: "默认('$defaultIdleAsset')"
        val animShown = when {
            mount() == null -> "未佩戴(渲染面未就绪)"
            lastDispatched != null -> "'$lastDispatched'(最近派发)"
            else -> "无(未派发动作)"
        }
        return "motion: anim=$animShown idle=$idleShown " +
            "one-shot 进行中未知(引擎无查询缝,佩戴判定)"
    }

    /** 手动表情状态行(XR-STATE face 行正本;簿记口径,不追踪 AI 情绪覆盖)。 */
    fun describeFace(): String {
        val manual = lastManual
        val shown = if (manual != null) {
            "手动表情='${manual.first}' w=${weightText(manual.second)}(宿主簿记;保持至替换/清除)"
        } else {
            "无手动表情"
        }
        return "face: $shown 词表=${faceList().size} 名"
    }

    /** 当前手动表情(null=无;UiPanelMotionPage.MotionSnapshot.currentExpression 缝)。 */
    fun currentManualExpression(): String? = lastManual?.first

    /** 当前生效待机 assets(持久值优先,无 = 默认;MotionRow.idle 着色判定用)。 */
    fun currentIdleAsset(): String? =
        loadIdle()?.takeIf { it.isNotBlank() } ?: defaultIdleAsset

    /** assets animations/ 全集直读(面板动作行/S5 快照缝;本类不自持清单正本)。 */
    fun animationIds(): List<String> = listAnimations()

    // ── 私有链(闸与派发收口;全部主线程,调用方纪律)──────────────────────────

    /**
     * 派发链(闸/挂载/解析已由调用方收口):exists 校验 → load → play。exists
     * 失败/load 失败 = 拒绝回显、零播放;成功 = 恰两次引擎调用(load+play),
     * 宿主不补任何恢复调用(自然恢复归引擎,VrmaAnimationEngine.kt:564)。
     */
    private fun dispatchPlay(m: AvatarActor, assetPath: String, loop: Boolean): String {
        if (!exists(assetPath)) {
            return motionReject("assets 里没有 '$assetPath'(可用: ${animationListText()})")
        }
        if (!m.loadVrmaAnimation(assetPath)) {
            return motionReject("'$assetPath' 加载失败(未起播;解析/加载错误见引擎日志)")
        }
        m.playVrmaAnimation(loop = loop)
        lastDispatched = assetPath
        val body = if (loop) {
            "loop '$assetPath'(循环,stop 或换片才停)"
        } else {
            "one-shot '$assetPath'(非循环,引擎播完自动淡入待机;宿主不补恢复)"
        }
        log("MOTION: $body")
        return motionEcho(body)
    }

    /** 闸读:null=放行;非 null=返回对应族的固定拒绝 echo(如实回显,不落假象)。 */
    private fun gateEcho(blockedEcho: String): String? =
        if (busyGate() != null) {
            logPrefixOf(blockedEcho)?.let { log(it) }
            blockedEcho
        } else {
            null
        }

    /** 渲染挂载未就绪臂(零引擎调用/零 prefs 写;echo 与日志同源)。 */
    private fun rejectNoMount(op: String): String =
        motionReject("$op 未执行:渲染挂载未就绪")

    // ── id 解析(case-insensitive 唯一前缀,对齐 PanelSmokeCmd.parsePage 先例)──

    /**
     * id 解析:全路径精确(case-insensitive)> 文件名(去 .vrma)精确 > 文件名
     * 唯一前缀。歧义/不存在 = null(调用方回显可用清单);解析只读
     * [listAnimations],不改任何状态。
     */
    private fun resolveId(id: String): String? {
        val q = id.trim()
        if (q.isEmpty()) return null
        val assets = listAnimations()
        val ql = q.lowercase()
        assets.firstOrNull { it.lowercase() == ql }?.let { return it }
        val byKey = assets.filter { keyOf(it).equals(ql, ignoreCase = true) }
        if (byKey.isNotEmpty()) return if (byKey.size == 1) byKey[0] else null
        val prefixed = assets.filter { keyOf(it).lowercase().startsWith(ql) }
        return if (prefixed.size == 1) prefixed[0] else null
    }

    /** 匹配键 = 文件名去 .vrma(解析面用;存的是带前缀 assets 相对路径)。 */
    private fun keyOf(assetPath: String): String =
        assetPath.substringAfterLast('/').removeSuffix(".vrma")

    /**
     * id 解析失败的回显正文(评审修复:改走 S2 脱敏回显构造正本
     * [XrPanelPersonaCmd.motionIdAmbiguousEcho]/[motionIdNotFoundEcho]——用户
     * token 经 echoSafe 脱敏后落 logcat,粘贴滑手的整段不原样泄漏;歧义列命中
     * 清单,不存在列可用清单)。[op] = play/loop/idle(echo 前缀里的操作名)。
     */
    private fun unknownIdEcho(op: String, id: String): String {
        val q = id.trim()
        val ql = q.lowercase()
        val assets = listAnimations()
        val matches = assets.filter { keyOf(it).lowercase().startsWith(ql) }
        return if (matches.size > 1) {
            XrPanelPersonaCmd.motionIdAmbiguousEcho(op, q, matches)
        } else {
            XrPanelPersonaCmd.motionIdNotFoundEcho(op, q, assets)
        }
    }

    /** 可用清单文案(空集如实声明;空格文件名不动——assets 路径按原样回显)。 */
    private fun animationListText(): String =
        listAnimations().joinToString("、").ifBlank { "(assets animations/ 为空)" }

    // ── 文案(前缀纪律:MOTION:/EXPR:/EMOTION: = 日志;motion:/expr: = echo)──

    private fun motionEcho(body: String): String = "motion: $body"
    private fun motionReject(body: String): String {
        log("MOTION: $body")
        return motionEcho(body)
    }

    private fun exprEcho(body: String): String = "expr: $body"

    /** echo 前缀 → 日志前缀(motion:→MOTION:,expr:→EXPR:;echo 与日志同源)。 */
    private fun logPrefixOf(echo: String): String? = when {
        echo.startsWith("motion: ") -> "MOTION: " + echo.removePrefix("motion: ")
        echo.startsWith("expr: ") -> "EXPR: " + echo.removePrefix("expr: ")
        else -> null
    }

    /** 权重显示(钳后值;Float 默认格式,1.0f→"1.0")。 */
    private fun weightText(w: Float): String = w.toString()

    companion object {
        /**
         * 待机持久化键(手机端 app LlmActionCatalog.kt:7 同名同值;XR 本地声明,
         * **不 import :app**)。值口径 = 带 animations/ 前缀的 assets 相对路径
         * (XR 直通装配/探针/清单;与手机端不带前缀口径的差异见类 KDoc)。
         */
        const val KEY_IDLE_ANIMATION = "ai_idle_animation"

        /** assets 相对路径前缀([listAnimations]/[exists]/prefs 值的统一口径)。 */
        const val ANIMATIONS_PREFIX = "animations/"

        /** 停止淡出秒(任务合同固定值;引擎单槽动作冻结当前姿态淡入 idle)。 */
        const val STOP_FADE_SECONDS = 0.2f

        /** 手动表情权重域(FaceDriver.kt:223 coerceIn 同款;观测面记钳后值)。 */
        const val WEIGHT_MIN = 0f
        const val WEIGHT_MAX = 1f

        /** motion 族闸拒绝 echo 正本(两族闸拒绝如实回显;测试锁定)。 */
        const val GATE_MOTION_ECHO = "motion: 初始/切换加载中(动作通道暂停)"

        /** expr 族闸拒绝 echo 正本(评审修订:expr 同闸;测试锁定)。 */
        const val GATE_EXPR_ECHO = "expr: 初始/切换加载中(表情通道暂停)"

        /**
         * tag 转换本地正本(与 app LlmActionCatalog.sanitizeActionTag 同规则:
         * 小写、&→and、非 a-z0-9 折下划线、去首尾下划线;internal 供测试直打)。
         */
        internal fun sanitizeActionTag(name: String): String =
            name.lowercase()
                .replace("&", "and")
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
    }
}
