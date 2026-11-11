package com.neethu.aiavatar_xr

import android.content.res.AssetManager
import android.util.Log
import com.neethu.corelib.xr.XrAvatarMount
import com.neethu.corelib.xr.XrWorldMapping

/**
 * XR_CMD 广播调试通道(docs/xr-openxr-feasibility.md §4.4;am start 会闪断沉浸
 * 会话,调试一律走广播)。在 S0 的 place/opaque 基础上扩展:
 *
 * ```
 * adb shell am broadcast -a com.neethu.aiavatar_xr.XR_CMD --es cmd "state"
 * adb shell am broadcast -a com.neethu.aiavatar_xr.XR_CMD --es cmd "speak '你好 世界'"
 * ```
 *
 * | 命令 | 参数 | 说明 |
 * |---|---|---|
 * | state | 无 | 全量状态快照(会话/放置点/地面/走动/大脑/控件说明),logcat 行前缀 `XR-STATE|` |
 * | send_chat | `<text>` | 文本进 LLM 会话 |
 * | speak | `<text>` | 不经 LLM 直接 TTS |
 * | walk_to | `<x> <z>` | STAGE 米制坐标走过去,到达后转身面向用户 |
 * | come | 无 | 走到用户前约 1 m |
 * | place | 无 | 重新放置到当前头部前方 1.5 m(契约 A reanchorToHead 收口) |
 * | floor | `<±cm>` | 地面高度偏移(待应用,契约缺口见 applyFloor) |
 * | scale | `<f>` | 等身缩放系数(待应用,契约缺口见 applyScale) |
 * | play_anim | `<id>` | VRMA 动画(实现为挂成 idle 循环,见 applyPlayAnim) |
 * | opaque | 无 | 诊断 A/B:不透明投影层 ↔ 透视 |
 * | help | 无 | 命令表 |
 *
 * 多词参数防 adb 分词(方案 §10 #15,手机端前科):参数取**首个空白后的整段
 * 余行**(speak/send_chat/play_anim 的多词文本不被二次切分),并对首尾成对
 * 单/双引号做剥离——外层 adb 引号 + `--es cmd "speak '多词 文本'"` 的内外
 * 两层写法可直接用。
 */
class XrCommands(
    private val appAssets: AssetManager,
    private val log: (String) -> Unit,
    private val brain: () -> XrBrainHost?,
    private val mount: () -> XrAvatarMount?,
    private val mapping: () -> XrWorldMapping?,
    /** opaque 切换(MainActivity 持有诊断旋钮状态)。 */
    private val toggleOpaque: () -> Unit,
    /** 2D 兜底状态行(会话起不来时可见)。 */
    private val statusLine: (String) -> Unit,
) {

    /** 装配期已调 setVirtualFloor(true, null)(任务 3),state 里给核对点。 */
    var virtualFloorArmed: Boolean = false

    /** floor ±cm 待应用值(契约缺口,未应用——见 applyFloor)。 */
    var floorOffsetCmRequested: Float? = null
        private set

    /** scale <f> 待应用值(契约缺口,未应用)。 */
    var scaleRequested: Float? = null
        private set

    /** play_anim 当前挂载的 assets 路径。 */
    var activeAnimAsset: String? = null
        private set

    var commandsExecuted: Int = 0
        private set

    /** 广播入口(主线程,onReceive 调)。 */
    fun execute(raw: String?) {
        commandsExecuted++
        val cmd = raw?.trim().orEmpty()
        if (cmd.isEmpty()) {
            logErr("空命令(help 查命令表)")
            return
        }
        val name = cmd.substringBefore(' ').trim().lowercase()
        val arg = stripWrappingQuotes(cmd.substringAfter(' ', "").trim())
        when (name) {
            "place" -> {
                val m = mount()
                if (m == null) {
                    logErr("place: 渲染挂载未就绪")
                } else {
                    m.reanchorToHead()
                    logOk("place: reanchorToHead 已调(头部前方 1.5 m 面向用户)")
                }
            }
            "opaque" -> {
                toggleOpaque()
                logOk("opaque: 切换完成(见上文日志)")
            }
            "state" -> printState()
            "send_chat" -> {
                if (arg.isEmpty()) {
                    logErr("send_chat: 缺参数,例: --es cmd \"send_chat '今天天气怎么样'\"")
                } else {
                    val b = brain()
                    if (b == null) logErr("send_chat: 大脑未就绪") else b.sendChat(arg)
                }
            }
            "speak" -> {
                if (arg.isEmpty()) {
                    logErr("speak: 缺参数,例: --es cmd \"speak '你好 世界'\"")
                } else {
                    val b = brain()
                    if (b == null) logErr("speak: 大脑未就绪") else b.speak(arg)
                }
            }
            "walk_to" -> {
                val parts = arg.split(WHITESPACE)
                val x = parts.getOrNull(0)?.toFloatOrNull()
                val z = parts.getOrNull(1)?.toFloatOrNull()
                if (x == null || z == null) {
                    logErr("walk_to: 需两个浮点参数(STAGE 米),例: --es cmd \"walk_to 0.5 -1.0\"")
                    return
                }
                val m = mount()
                if (m == null) {
                    logErr("walk_to: 渲染挂载未就绪")
                } else {
                    val ok = m.walkToStage(x, z, true)
                    if (ok) {
                        logOk("walk_to: ($x, $z) m 已接受,到达后转身面向用户")
                    } else {
                        logErr("walk_to: 暂不可走(未就绪/已在走),目标=($x, $z) m")
                    }
                }
            }
            "come" -> {
                val m = mount()
                if (m == null) {
                    logErr("come: 渲染挂载未就绪")
                } else {
                    val ok = m.comeToUser()
                    if (ok) {
                        logOk("come: 走向用户前约 1 m(到达后面向用户)")
                    } else {
                        logErr("come: 暂不可走(未就绪/已在走)")
                    }
                }
            }
            "floor" -> applyFloor(arg)
            "scale" -> applyScale(arg)
            "play_anim" -> applyPlayAnim(arg)
            "help" -> printHelp()
            else -> logErr("未知命令 '$name'(help 查命令表)")
        }
    }

    /** floor ±cm:虚拟人地面高度偏移(±cm)。 */
    private fun applyFloor(arg: String) {
        val cm = arg.toFloatOrNull()
        if (cm == null) {
            logErr("floor: 需一个数值参数(±cm),例: --es cmd \"floor -5\"")
            return
        }
        floorOffsetCmRequested = cm
        // 契约缺口如实说明:契约 A 只有 setVirtualFloor(enabled,bounds) 与
        // virtualFloorYStage() 读取,没有「虚拟人世界地面偏移」的写入缝;且该
        // 偏移必须只挪虚拟人(不能改 XrWorldMapping.worldFloorY——它同时映射
        // 相机位姿,改它=整体平移,视觉无效)。这里仅记录待应用值,等 corelib
        // 缝落地再接(ImplReport.contractDelta)。
        logErr("floor: 待应用 ${cm}cm 已记录;当前 corelib 无虚拟人地面偏移写入缝" +
            "(契约 A 缺口,未生效——见 ImplReport.contractDelta)")
        printState()
    }

    /** scale <f>:等身缩放系数(1.0=标定等身)。 */
    private fun applyScale(arg: String) {
        val f = arg.toFloatOrNull()
        if (f == null || f <= 0f) {
            logErr("scale: 需一个正浮点参数,例: --es cmd \"scale 1.05\"")
            return
        }
        scaleRequested = f
        // 同 floor:模型根变换缩放无公共缝(XrAvatarMount 未暴露),记录待应用。
        logErr("scale: 待应用 x$f 已记录;当前 corelib 无模型缩放公共缝" +
            "(契约缺口,未生效——见 ImplReport.contractDelta)")
        printState()
    }

    /**
     * play_anim <id>:VRMA 动画播放。当前实现=挂成 **idle 循环**
     * ([XrAvatarMount.setIdleAnimationFromAssets],与手机端 ai_cmd set_idle 同
     * 一条链);「播一遍归位」的 one-shot 语义需要 corelib 播放缝(契约缺口)。
     * `<id>` 支持带 .vrma 的 assets 相对路径或 animations/ 目录下的短 id。
     */
    private fun applyPlayAnim(arg: String) {
        val m = mount()
        if (m == null) {
            logErr("play_anim: 渲染挂载未就绪")
            return
        }
        if (arg.isEmpty()) {
            logErr("play_anim: 缺参数,可用: ${listAnimIds().joinToString(", ").ifBlank { "(assets animations/ 为空)" }}")
            return
        }
        val path = if (arg.endsWith(".vrma")) arg else "animations/$arg.vrma"
        val exists = try {
            appAssets.open(path).use { true }
        } catch (_: Throwable) {
            false
        }
        if (!exists) {
            logErr("play_anim: assets 里没有 '$path',可用: " +
                listAnimIds().joinToString(", ").ifBlank { "(assets animations/ 为空)" })
            return
        }
        val applied = m.setIdleAnimationFromAssets(path)
        if (applied) {
            activeAnimAsset = path
            logOk("play_anim: '$path' 已挂为 idle 循环(one-shot 归位语义待 corelib 播放缝,契约缺口)")
        } else {
            logErr("play_anim: '$path' 挂载失败(解析/加载错误,见上文日志)")
        }
    }

    private fun listAnimIds(): List<String> = try {
        appAssets.list("animations")?.filter { it.endsWith(".vrma") }
            ?.map { it.removeSuffix(".vrma") } ?: emptyList()
    } catch (_: Throwable) {
        emptyList()
    }

    // ── state 快照 ───────────────────────────────────────────────────────────

    /** 全量状态快照:logcat `XR-STATE|` 行前缀 + 2D 兜底首行。 */
    private fun printState() {
        val lines = buildStateLines()
        for (line in lines) Log.i(TAG, "XR-STATE| $line")
        statusLine(lines.firstOrNull() ?: "XR-STATE 无内容")
    }

    fun buildStateLines(): List<String> = buildList {
        val m = mount()
        val mp = mapping()
        add("XR宿主 s1 | ${XRFeatureFlags.describe()}")
        add("brain: " + (brain()?.describeState()?.replace("\n", " ") ?: "未装配"))
        add("avatar: placement=" + (mp?.let {
            "(%.2f,%.2f)m yaw=%.0f°".format(
                it.placementMetersX, it.placementMetersZ,
                Math.toDegrees(it.placementYawRadians.toDouble()))
        } ?: "未标定") +
            " walking=" + (m?.isWalking() ?: "N/A") +
            " floorYStage=" + (m?.virtualFloorYStage()?.let { "%.2fm".format(it) } ?: "未开") +
            " virtualFloorArmed=$virtualFloorArmed")
        add("pending(契约缺口,未生效): floor=${floorOffsetCmRequested ?: "-"}cm " +
            "scale=${scaleRequested ?: "-"} anim=${activeAnimAsset ?: "-"}")
        add("xrCmd: executed=$commandsExecuted | ${describeInteraction()}")
        add("controls: PTT=右手 A/B(左手 X/Y 同效)按住,响一声=开录、两声=已收录、低音=没录上 | 指地走=右手握把+扳机 | 重新放置=左手握把+扳机 | " +
            "命令=place/opaque/state/send_chat/speak/walk_to/come/floor/scale/play_anim/help")
    }

    /** 交互层计数(state 行用;MainActivity 装配后注入)。 */
    var describeInteraction: () -> String = { "interaction 未装配" }

    private fun printHelp() {
        log(
            "XR_CMD 命令表: state | send_chat <text> | speak <text> | walk_to <x> <z> | " +
                "come | place | floor <±cm> | scale <f> | play_anim <id> | opaque | help " +
                "(多词参数: adb shell am broadcast -a com.neethu.aiavatar_xr.XR_CMD " +
                "--es cmd \"speak '你好 世界'\")"
        )
    }

    // ── 解析工具 ─────────────────────────────────────────────────────────────

    /** 剥离首尾成对引号(adb 内外双引号写法的容错)。 */
    private fun stripWrappingQuotes(s: String): String {
        if (s.length >= 2) {
            val first = s.first()
            val last = s.last()
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return s.substring(1, s.length - 1)
            }
        }
        return s
    }

    private fun logOk(msg: String) {
        Log.i(TAG, "XR_CMD: $msg")
        log("XR_CMD: $msg")
    }

    private fun logErr(msg: String) {
        Log.e(TAG, "XR_CMD: $msg")
        log("XR_CMD[ERR]: $msg")
        brain()?.notice("XR_CMD: $msg")
    }

    companion object {
        private const val TAG = "AvatarXR"
        private val WHITESPACE = Regex("\\s+")
    }
}
