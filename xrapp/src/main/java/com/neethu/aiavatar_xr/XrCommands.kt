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
 * | anchor | `<save|list|goto|remove> <名>` | 用户命名空间锚点(§6 P2):存虚拟人当前位置为名字/列出/走过去/删除;持久化 `demo_settings/xr_anchor_book_v1`,随存/删刷新 move_to 工具枚举 |
 * | floor | `<±cm>` | 地面高度偏移**真生效**(XrAvatarMount.applyFloorOffsetCm:碰撞地面重挂+虚拟人根位随移;绝对值口径,重复发送不叠加) |
 * | scale | `<f>` | 等身缩放**真生效**(XrAvatarMount.applyAvatarScale;f=相对标定等身的目标系数,1.0=回到标定;走动中被拒) |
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

    /**
     * floor ±cm 最后一条**未生效**的请求(挂载未就绪/corelib 拒绝时记录,重发
     * 即重试;成功后清空)。生效值看 [floorOffsetCmApplied]。
     */
    var floorOffsetCmRequested: Float? = null
        private set

    /** floor ±cm 最后一次实际生效值(STAGE 米制绝对偏移,cm 口径)。 */
    var floorOffsetCmApplied: Float? = null
        private set

    /** scale <f> 最后一条**未生效**的请求(同上;生效值看 [scaleApplied])。 */
    var scaleRequested: Float? = null
        private set

    /**
     * scale 累计生效系数(相对标定等身;1.0=标定)。`scale <f>` 按「目标系数」
     * 口径折算成增量乘子发给 corelib 缝(见 applyScale),重复发送不叠加。
     * 注意:XR 会话重建(模型重载)后 corelib 根矩阵回到标定值,本字段不复位,
     * 届时以 `scale 1.0` 重置一次即可。
     */
    var scaleApplied: Float = 1f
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
            "anchor" -> applyAnchor(arg)
            "play_anim" -> applyPlayAnim(arg)
            "panel" -> applyPanel(arg)
            "help" -> printHelp()
            else -> logErr("未知命令 '$name'(help 查命令表)")
        }
    }

    // ── 锚点(§6 P2「用户命名空间锚点」;存取正本在 XrBrainHost.anchorBook)──────

    /**
     * anchor 子命令(锚点=虚拟人当前位置,STAGE 米;存/删随发随刷新 move_to
     * 枚举,走过去与 walk_to 同一条契约 A 链):
     * ```
     * anchor save <名>    存虚拟人当前位置为名字(先指地走把人挪到位再存)
     * anchor list         列出全部锚点
     * anchor goto <名>    走到该锚点(到达后转身面向用户)
     * anchor remove <名>  删除
     * ```
     */
    private fun applyAnchor(arg: String) {
        val book = brain()?.anchorBook
        if (book == null) {
            logErr("anchor: 命令层未就绪(大脑未装配)")
            return
        }
        val sub = arg.substringBefore(' ', "").trim().lowercase()
        val rest = stripWrappingQuotes(arg.substringAfter(' ', "").trim())
        when (sub) {
            "save" -> anchorSave(book, rest)
            "list" -> anchorList(book)
            "goto" -> anchorGoto(book, rest)
            "remove" -> anchorRemove(book, rest)
            else -> logErr(
                "anchor: 用法 anchor save <名> | anchor list | anchor goto <名> | " +
                    "anchor remove <名>",
            )
        }
    }

    /** anchor save:读虚拟人当前位姿(世界单位)→ 逆映射回 STAGE 米 → 存书。 */
    private fun anchorSave(book: XrAnchorBook, rawName: String) {
        val name = stripWrappingQuotes(rawName)
        if (name.isBlank()) {
            logErr("anchor save: 缺名字,例: anchor save 沙发")
            return
        }
        val m = mount()
        if (m == null) {
            logErr("anchor save: 渲染挂载未就绪")
            return
        }
        val mp = mapping()
        if (mp == null) {
            logErr("anchor save: 世界映射未标定")
            return
        }
        val snap = m.getWalkState()
        if (snap == null) {
            logErr("anchor save: 尚无虚拟人位姿(模型/首帧未就绪)")
            return
        }
        val stage = FloatArray(3)
        mp.unmapPoint(snap.x, snap.y, snap.z, stage)
        when (val r = book.save(name, stage[0], stage[2])) {
            is XrAnchorBook.SaveResult.Saved -> {
                logOk(
                    "anchor: 已${if (r.replaced) "覆盖" else "保存"}「${r.anchor.name}」= " +
                        "STAGE (%.2f, %.2f) m(虚拟人当前位置)".format(
                            r.anchor.xStageMeters, r.anchor.zStageMeters),
                )
                brain()?.refreshMoveToTool()
            }
            XrAnchorBook.SaveResult.InvalidName ->
                logErr("anchor save: 名字无效(空白或超 ${XrAnchorBook.MAX_NAME_CHARS} 字)")
            XrAnchorBook.SaveResult.ReservedName ->
                logErr("anchor save: 「${XrAnchorBook.RESERVED_NAME}」是保留名(=走到用户面前),换个名字")
            XrAnchorBook.SaveResult.BookFull ->
                logErr("anchor save: 锚点已满(${XrAnchorBook.MAX_ANCHORS} 个),先 anchor remove 删一个")
            XrAnchorBook.SaveResult.InvalidCoords ->
                logErr("anchor save: 位姿非法(非有限值)")
        }
    }

    private fun anchorList(book: XrAnchorBook) {
        if (book.size == 0) {
            logOk("anchor list: 无锚点(先指地走把人挪到位,再 anchor save <名>)")
            return
        }
        logOk(
            "anchor list: ${book.size} 个 → " + book.entries.joinToString(" | ") {
                "「${it.name}」(%.2f,%.2f)m".format(it.xStageMeters, it.zStageMeters)
            },
        )
    }

    private fun anchorGoto(book: XrAnchorBook, rawName: String) {
        val name = stripWrappingQuotes(rawName)
        if (name.isBlank()) {
            logErr("anchor goto: 缺名字,例: anchor goto 沙发")
            return
        }
        val anchor = book.resolve(name)
        if (anchor == null) {
            logErr("anchor goto: 没有「$name」;可用: ${anchorChoicesText(book)}")
            return
        }
        val m = mount()
        if (m == null) {
            logErr("anchor goto: 渲染挂载未就绪")
            return
        }
        if (m.walkToStage(anchor.xStageMeters, anchor.zStageMeters, true)) {
            logOk("anchor goto: 走向「${anchor.name}」(${("%.2f,%.2f".format(anchor.xStageMeters, anchor.zStageMeters))} m),到达后转身面向用户")
        } else {
            logErr("anchor goto: 暂不可走(未就绪/已在走)")
        }
    }

    private fun anchorRemove(book: XrAnchorBook, rawName: String) {
        val name = stripWrappingQuotes(rawName)
        if (name.isBlank()) {
            logErr("anchor remove: 缺名字,例: anchor remove 沙发")
            return
        }
        if (book.remove(name)) {
            logOk("anchor remove: 已删「$name」(move_to 枚举已刷新)")
            brain()?.refreshMoveToTool()
        } else {
            logErr("anchor remove: 没有「$name」;可用: ${anchorChoicesText(book)}")
        }
    }

    private fun anchorChoicesText(book: XrAnchorBook): String =
        (listOf(XrBrainHost.PSEUDO_ANCHOR_USER) + book.enumChoices())
            .joinToString("、")
            .ifBlank { XrBrainHost.PSEUDO_ANCHOR_USER }

    // ── floor/scale(批次二:corelib 写入缝已开,XrAvatarMount.applyFloorOffsetCm
    //    /applyAvatarScale;批次一遗留 #3 的「只记录 pending」收口)────────────────

    /** floor ±cm:虚拟人地面高度偏移(±cm,绝对值口径;挂载未就绪时记录重发)。 */
    private fun applyFloor(arg: String) {
        val cm = arg.toFloatOrNull()
        if (cm == null) {
            logErr("floor: 需一个数值参数(±cm),例: --es cmd \"floor -5\"")
            return
        }
        val m = mount()
        if (m == null) {
            floorOffsetCmRequested = cm
            logErr("floor: 渲染挂载未就绪,待应用 ${cm}cm 已记录(挂载后重发即重试)")
            printState()
            return
        }
        if (m.applyFloorOffsetCm(cm)) {
            floorOffsetCmRequested = null
            floorOffsetCmApplied = cm
            logOk("floor: ${cm}cm 已生效(碰撞地面重挂+虚拟人根位随移;绝对值口径,重复发送不叠加)")
        } else {
            floorOffsetCmRequested = cm
            logErr("floor: corelib 拒绝(无映射/虚拟地面未开),待应用 ${cm}cm 已记录;原因见 logcat")
        }
        printState()
    }

    /**
     * scale <f>:等身缩放,f = 相对标定等身的**目标系数**(1.0=回到标定;help
     * 口径)。corelib 缝是「当前根矩阵 × 增量乘子」——按 [scaleApplied] 折算
     * 成增量发下去,重复发送不叠加。
     */
    private fun applyScale(arg: String) {
        val f = arg.toFloatOrNull()
        if (f == null || f <= 0f) {
            logErr("scale: 需一个正浮点参数,例: --es cmd \"scale 1.05\"")
            return
        }
        val m = mount()
        if (m == null) {
            scaleRequested = f
            logErr("scale: 渲染挂载未就绪,待应用 x$f 已记录(挂载后重发即重试)")
            printState()
            return
        }
        val current = scaleApplied
        val incremental = f / current
        if (m.applyAvatarScale(incremental)) {
            scaleRequested = null
            scaleApplied = f
            logOk("scale: x$f 已生效(相对当前 x$current 发增量 x$incremental;走动步态标定不复算,视觉步速随缩放)")
        } else {
            scaleRequested = f
            logErr("scale: corelib 拒绝(走动中/模型未加载),待应用 x$f 已记录;原因见 logcat")
        }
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
        val book = brain()?.anchorBook
        add("XR宿主 s1 | ${XRFeatureFlags.describe()} freeDialog=${XrBrainHost.XR_FREE_DIALOG}")
        add("brain: " + (brain()?.describeState()?.replace("\n", " ") ?: "未装配"))
        add("avatar: placement=" + (mp?.let {
            "(%.2f,%.2f)m yaw=%.0f°".format(
                it.placementMetersX, it.placementMetersZ,
                Math.toDegrees(it.placementYawRadians.toDouble()))
        } ?: "未标定") +
            " walking=" + (m?.isWalking() ?: "N/A") +
            " floorYStage=" + (m?.virtualFloorYStage()?.let { "%.2fm".format(it) } ?: "未开") +
            " virtualFloorArmed=$virtualFloorArmed")
        add("floor/scale 生效: floor=" + (floorOffsetCmApplied?.let { "${it}cm" } ?: "-") +
            " scale=x$scaleApplied | pending(未生效): " +
            "floor=" + (floorOffsetCmRequested?.let { "${it}cm" } ?: "-") +
            " scale=" + (scaleRequested?.let { "x$it" } ?: "-") +
            " anim=${activeAnimAsset ?: "-"}")
        add("anchors: " + (book?.let { b ->
            if (b.size == 0) {
                "无(anchor save <名> 存虚拟人当前位置)"
            } else {
                "${b.size} 个 → " + b.entries.take(STATE_ANCHOR_PREVIEW).map {
                    "${it.name}(%.1f,%.1f)".format(it.xStageMeters, it.zStageMeters)
                }.joinToString(" ") + (if (b.size > STATE_ANCHOR_PREVIEW) " +${b.size - STATE_ANCHOR_PREVIEW}" else "")
            }
        } ?: "命令层未就绪"))
        add("xrCmd: executed=$commandsExecuted | ${describeInteraction()}")
        add("controls: PTT=右手 A/B(左手 X/Y 同效)按住,响一声=开录、两声=已收录、低音=没录上 | 指地走=右手握把+扳机 | 重新放置=左手握把+扳机 | " +
            "面板开关=握把单独长按600ms(命中面板时扳机=点击/拖动,摇杆=滚动) | " +
            "命令=place/opaque/state/send_chat/speak/walk_to/come/floor/scale/anchor/play_anim/panel/help")
    }

    /** 交互层计数(state 行用;MainActivity 装配后注入)。 */
    var describeInteraction: () -> String = { "interaction 未装配" }

    /**
     * 阶段0 UI 面板子命令(MainActivity 装配后注入;XR_UI_PANEL 关时为 null):
     * `panel open|close|toggle|place|state|probe`,返回回显文本。佩戴态入口=握把
     * 单独长按 600ms;本命令是调试兜底(不依赖手势,便于隔着佩戴问题排查)。
     * probe=文件选择器可达性探针(阶段2 首日补测,评审意见8),其余冒烟子命令
     * 归分片5 统一收口。
     */
    var panelControl: ((String) -> String)? = null

    private fun applyPanel(arg: String) {
        val f = panelControl
        if (f == null) {
            logErr("panel: 未装配(XR_UI_PANEL 关或 POC 未接)")
            return
        }
        val sub = arg.trim().lowercase().ifEmpty { "toggle" }
        if (sub !in PANEL_SUBS) {
            logErr("panel: 用法 panel open|close|toggle|place|state|probe(收到 '$sub')")
            return
        }
        logOk("panel: ${f(sub)}")
    }

    private fun printHelp() {
        log(
            "XR_CMD 命令表: state | send_chat <text> | speak <text> | walk_to <x> <z> | " +
                "come | place | floor <±cm> | scale <f> | anchor save/list/goto/remove <名> | " +
                "play_anim <id> | panel open/close/toggle/place/state/probe | opaque | help " +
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

        /** state 锚点行预览条数(超出打 +N)。 */
        private const val STATE_ANCHOR_PREVIEW = 6

        /** panel 子命令白名单(probe=文件选择器可达性探针,阶段2 首日补测)。 */
        private val PANEL_SUBS = setOf("open", "close", "toggle", "place", "state", "probe")
    }
}
