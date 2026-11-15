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
 * | load_model | `<vrm名>` | 切换人物模型(分片2 真机冒烟观察通道):assets vrms/ 全集校验,受理后异步加载(加载窗口人物暂隐+透视保节拍),完成/失败经 lastNotice 异步回显;失败自动恢复切换前模型、再失败落默认 VRM |

 * | floor | `<±cm>` | 地面高度偏移**真生效**(XrAvatarMount.applyFloorOffsetCm:碰撞地面重挂+虚拟人根位随移;绝对值口径,重复发送不叠加) |
 * | scale | `<f>` | 等身缩放**真生效**(XrAvatarMount.applyAvatarScale;f=相对标定等身的目标系数,1.0=回到标定;走动中被拒) |
 * | play_anim | `<id>` | VRMA 动画(实现为挂成 idle 循环,见 applyPlayAnim) |
 * | panel | `open/close/toggle/place/state` + 冒烟 `page/form/save/status/probe/ctx/char/lore` | UI 面板开关/重新放置/状态;冒烟=页导航/表单读写草稿/保存生效链/状态回显/文件选择器探针/上下文族/人物族/世界书族(解析与回显正本 PanelSmokeCmd,阶段2 分片5/分片1/分片3/阶段3 分片5) |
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
        // 模型加载窗口闸(分片2):走动/放置类命令直接触碰 mount(根变换/走动链/
        // 动画状态),窗口内会踩到加载线程独占的 SoulLink 状态——统一前置拒绝;
        // state/send_chat/speak/panel/help/load_model 自身不触碰 mount,照常放行
        // (state 正是窗口期的观察通道)
        if (name in MOUNT_GATE_CMDS) {
            mountBusy?.invoke()?.let { reason ->
                logErr("${name}: $reason")
                return
            }
        }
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
            "load_model" -> applyLoadModel(arg)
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

    // ── load_model(分片2:真机冒烟机制的模型切换观察通道)────────────────────

    /**
     * load_model `<vrm名>`:切换人物模型。`<vrm名>` 接受 assets vrms/ 目录下
     * 的文件名(带/不带 .vrm 后缀均可)或 vrms/ 相对路径,**assets.list("vrms")
     * 全集校验**,不存在即拒绝并列出全集(缺失资源回退冒烟的负例入口)。受理
     * 后同步 echo 只报受理/拒绝,加载完成/失败经 [XrBrainHost.notice]/lastError
     * 异步回显(与 ctx/save 的异步提交同款口径);执行正本在 [XrAvatarPipeline]
     * (XrModelSwitcher 状态机裁决),本层只做全集校验与转发。
     */
    private fun applyLoadModel(arg: String) {
        val f = modelSwitch
        if (f == null) {
            logErr("load_model: 模型切换链未装配(渲染挂载未就绪)")
            return
        }
        if (arg.isEmpty()) {
            logErr("load_model: 缺参数,可用: ${listVrmIds().joinToString(", ").ifBlank { "(assets vrms/ 为空)" }}")
            return
        }
        val fileName = arg.substringAfterLast('/').trim()
        val target = if (fileName.endsWith(".vrm")) fileName else "$fileName.vrm"
        val known = try {
            appAssets.list("vrms")?.contains(target) == true
        } catch (_: Throwable) {
            false
        }
        if (!known) {
            logErr("load_model: assets vrms/ 里没有 '$arg',可用: " +
                listVrmIds().joinToString(", ").ifBlank { "(assets vrms/ 为空)" })
            return
        }
        logOk("load_model: ${f("vrms/$target")}")
    }

    /** assets vrms/ 全集(状态/用法回显用;加载失败时也是排障入口)。 */
    private fun listVrmIds(): List<String> = try {
        appAssets.list("vrms")?.sorted() ?: emptyList()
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
            " virtualFloorArmed=$virtualFloorArmed" +
            " model=" + (describeModel() ?: "未装配") +
            " switch=" + (describeSwitchState() ?: "-"))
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
        add("panel: " + describePanel())
        add("xrCmd: executed=$commandsExecuted | ${describeInteraction()}")
        add("controls: PTT=右手 A/B(左手 X/Y 同效)按住,响一声=开录、两声=已收录、低音=没录上 | 指地走=右手握把+扳机 | 重新放置=左手握把+扳机 | " +
            "面板开关=握把单独长按600ms(命中面板时扳机=点击/拖动,摇杆=滚动) | " +
            "命令=place/opaque/state/send_chat/speak/walk_to/come/floor/scale/anchor/play_anim/load_model/panel/help")
    }

    /** 交互层计数(state 行用;MainActivity 装配后注入)。 */
    var describeInteraction: () -> String = { "interaction 未装配" }

    /** panel 状态行(state 快照用;MainActivity 装配后注入,= panel state 同源)。 */
    var describePanel: () -> String = { "panel 未装配(XR_UI_PANEL 关?)" }

    /**
     * load_model 执行缝(分片2;MainActivity 装配后注入,执行正本 XrAvatarPipeline
     * .switchTo):参数为已校验的 assets 相对路径(`vrms/<名>.vrm`),返回同步
     * echo(受理/拒绝);完成/失败异步回显走 lastNotice/lastError。
     */
    var modelSwitch: ((String) -> String)? = null

    /** 当前模型名缝(state avatar 行 model=;MainActivity 装配后注入,null=未装配)。 */
    var describeModel: () -> String? = { null }

    /** 切换状态机一行(state avatar 行 switch=;窗口期观察通道,null=未装配)。 */
    var describeSwitchState: () -> String? = { null }

    /**
     * 模型加载窗口闸缝(分片2;MainActivity 装配后注入):返回 null = 不忙,
     * 非 null = 窗口期拒绝原因。走动/放置类命令([MOUNT_GATE_CMDS])执行前统一
     * 检查——窗口内触碰 mount 会踩到加载线程独占的 SoulLink 状态。
     */
    var mountBusy: (() -> String?)? = null

    /**
     * 阶段0 UI 面板子命令(MainActivity 装配后注入;XR_UI_PANEL 关时为 null):
     * `panel open|close|toggle|place|state`,返回回显文本。佩戴态入口=握把
     * 单独长按 600ms;本命令是调试兜底(不依赖手势,便于隔着佩戴问题排查)。
     * 分片5 起 page/form/save/status/probe 五个冒烟子命令改走 [panelSmoke]
     * (解析正本 PanelSmokeCmd),本缝只留面板开关/放置/状态。
     */
    var panelControl: ((String) -> String)? = null

    /**
     * panel 冒烟子命令缝(分片5,评审意见6「入口统一挂既有 panel 子命令」;
     * MainActivity 装配后注入;XR_UI_PANEL 关时为 null):`panel page|form|save|
     * status|probe|ctx|char|lore <参数>` 的**整段参数原样**传入(大小写不折——
     * form set 的 Key/模型名大小写敏感),返回回显文本。解析与回显构造正本在
     * [PanelSmokeCmd](纯 JVM,PanelSmokeCmdTest 锁定;ctx/char/lore 三族各自
     * 委托 XrPanelCtxCmd/XrPanelCharCmd/XrPanelLoreCmd),执行在 UiPanel 冒烟
     * 入口与探针/上下文/人物/世界书操作缝。
     */
    var panelSmoke: ((String) -> String)? = null

    private fun applyPanel(arg: String) {
        // 空参数沿用阶段0 语义=toggle(仅面板面);首词折小写做路由,余段原样透传
        val trimmed = arg.trim()
        if (trimmed.isEmpty()) {
            routePanel("toggle", "toggle")
            return
        }
        val head = trimmed.substringBefore(' ').trim().lowercase()
        routePanel(head, trimmed)
    }

    /**
     * panel 子命令路由(分片5 起):open/close/toggle/place/state 走原 UiPanel 面
     * ([panelControl]);page/form/save/status/probe/ctx/char/lore 走冒烟回调([panelSmoke],
     * 参数整段原样);白名单外拒绝。两条缝均为「未装配→错误、装配→logOk 回显」。
     * 错误回显的「收到」段一律经 [PanelSmokeCmd.echoSafe] 脱敏:拼错子命令的
     * 余段可能携带 Key(如 `panel frm set key sk-…`),§6.3「Key 不写日志」在
     * 错误路径同样成立。
     */
    private fun routePanel(head: String, arg: String) {
        when {
            head in PANEL_SMOKE_SUBS -> {
                val f = panelSmoke
                if (f == null) logErr("panel: 冒烟子命令未装配(XR_UI_PANEL 关或 POC 未接)")
                else logOk("panel: ${f(arg)}")
            }
            head in PANEL_PANEL_SUBS -> {
                // 阶段0 五子命令不带参,沿用旧行为「整段须恰为子命令」
                // (大小写不敏感;"panel open foo" 一律报用法错,不静默忽略余段)
                if (arg.lowercase() != head) {
                    logErr("panel: ${PANEL_PANEL_SUBS.joinToString("/")} 不带参数" +
                        "(收到 '${PanelSmokeCmd.echoSafe(arg)}')")
                } else {
                    val f = panelControl
                    if (f == null) logErr("panel: 未装配(XR_UI_PANEL 关或 POC 未接)")
                    else logOk("panel: ${f(head)}")
                }
            }
            else -> logErr("panel: 用法 panel ${PanelSmokeCmd.PANEL_SUBS_TEXT}" +
                "(收到 '${PanelSmokeCmd.echoSafe(arg)}')")
        }
    }

    private fun printHelp() {
        log(
            "XR_CMD 命令表: state | send_chat <text> | speak <text> | walk_to <x> <z> | " +
                "come | place | floor <±cm> | scale <f> | anchor save/list/goto/remove <名> | " +
                "play_anim <id> | load_model <vrm名> | panel ${PanelSmokeCmd.PANEL_SUBS_TEXT} | " +
                "opaque | help " +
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

        /** 走原 UiPanel 面([panelControl])的子命令(阶段0 行为不变)。 */
        private val PANEL_PANEL_SUBS = setOf("open", "close", "toggle", "place", "state")

        /**
         * 直接触碰 mount 的命令集合(分片2 模型加载窗口闸):窗口内执行会踩到
         * 加载线程独占的 SoulLink/Filament 状态(根变换/走动链/VRMA 动画),
         * 统一前置拒绝(anchor 整族闸——save/goto 读虚拟人位姿,list/remove
         * 虽不触碰但窗口秒级,整族拒绝换取不添特判)。
         */
        private val MOUNT_GATE_CMDS =
            setOf("walk_to", "come", "place", "floor", "scale", "play_anim", "anchor")

        /** 走 [panelSmoke] 冒烟回调的子命令(分片5;解析正本 PanelSmokeCmd)。 */
        private val PANEL_SMOKE_SUBS = PanelSmokeCmd.SUBS

        /**
         * panel 子命令全量白名单(阶段0 面板面 + 分片5 冒烟;help 文案/冒烟矩阵
         * 三方同口径,internal 供 PanelSmokeCmdTest 对拍)。冒烟段正本=
         * [PanelSmokeCmd.SUBS],help 一段文案正本=[PanelSmokeCmd.PANEL_SUBS_TEXT]。
         */
        internal val PANEL_SUBS = PANEL_PANEL_SUBS + PANEL_SMOKE_SUBS
    }
}
