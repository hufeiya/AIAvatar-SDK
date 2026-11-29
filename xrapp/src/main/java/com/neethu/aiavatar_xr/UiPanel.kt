package com.neethu.aiavatar_xr

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.neethu.avatarcompanion.ai.AiChatPrefs
import com.neethu.avatarcompanion.ai.loadAiPrefs
import com.neethu.avatarcompanion.liveness.MotionSettings
import com.neethu.avatarxr.OpenXrHost
import com.neethu.avatarxr.XrSubtitleQuadPose

/**
 * 分离视图的点击接线(POC §3-3 平台坑,UiPanel 页签/键盘与 UiPanelSettingsPage
 * 表单按钮共用)。⚠未 attach 的 View,`performClick` 内部的 View.post 落在
 * HandlerActionQueue,attach 前永不执行 → onClick 永不触发(2026-11-14 第三轮
 * 真机「按钮变色但无计数/▲▼ 无反应」根因;SeekBar 不经 post 所以能拖)。UP 时
 * 直接调 performClick()(公开 API)补上;返回 false 让原生按压态照常,原生
 * post 的那份永不执行,不会双击。
 */
internal fun View.clickWhenDetached(onClick: () -> Unit) {
    setOnClickListener { onClick() }
    setOnTouchListener { v, ev ->
        if (ev.actionMasked == MotionEvent.ACTION_UP) v.performClick()
        false
    }
}

/**
 * 每帧头部位姿快照(XrFrameSink 主线程逐帧覆写;面板打开时读一次做世界锁定
 * 布置)。copyOf 换手,消费方拿到的数组不再被改写。
 */
object XrHeadPoseCache {
    @Volatile private var pose: FloatArray? = null

    /** [x,y,z,qx,qy,qz,qw](左眼位姿近似头部;STAGE 米)。 */
    fun update(p: FloatArray) {
        pose = p.copyOf(7)
    }

    fun latest(): FloatArray? = pose?.copyOf(7)
}

/**
 * UI 面板(阶段2 页签骨架,docs/xr-app-feature-port-plan.md §5.2;渲染机制沿用
 * 阶段0 POC 定案,结论见 docs/xr-ui-panel-poc.md §2):Android View 树离屏渲染
 * 进 runtime Surface(经 [OpenXrHost.UiPanelListener] 装配缝 → xr_panel.cpp 第二
 * 个 XrCompositionLayerQuad),View 树 =「页签栏 + 页容器」,页签清单正本在
 * [PanelTab](对话/人物/动作表情/设置)。页内容:对话 = 会话状态摘要
 * ([chatSummaryLines] 回调取行文本,聊天展示仍由 SubtitlePanel 独立 quad 承担,
 * 不做聊天列表);人物 = [UiPanelCharacterPage](分片4:卡列表/开场白选择/
 * 人物切换事务/导入区,与 char 冒烟同一条执行面);动作表情 = [UiPanelMotionPage]
 * (阶段4:listAnimations 行列表 播一次|循环|设待机 / 顶部停止 / 表情词表
 * Set w=1.0 / 清除,与 motion/expr 冒烟同一条执行面,行文本正本 motionListRow);
 * 设置 = 子导航容器([SettingsSubTab] 四子页,分片1:AI 表单
 * [UiPanelSettingsPage] 逐位保留 + 上下文子页 [UiPanelContextPage] + 世界书子页
 * [UiPanelLorebookPage](分片5:总开关/生效书行/书列表/SAF 导入,与 lore 冒烟
 * 同一条执行面)+ 拟人感子页 [UiPanelPersonaPage](阶段4:呼吸/视线/眨眼开关 +
 * 四滑杆,§6.1 ①热应用类,不走共享状态机,页面轻状态物理隔离);AI 表单的分片3
 * 五字段草稿 + 分片4「保存并生效」接线不变:按钮经 [onSaveSettings] →
 * XrCompanionHost.apply,状态行随 [onApplyStatus] 直显四态(阶段3 遗留 #8 收口:
 * 人物事务在途时设置页 AI 四态行经 [XrStatusOwner] 隐藏,见 [onApplyStatus]),
 * Key 明文不出现在任何回显/日志/状态行)。
 * XR_CMD 冒烟入口(分片5:page/form/save/status/probe;
 * 分片1 增 ctx 族、分片3 增 char 族、阶段3 分片5 增 lore 族,解析与回显正本在
 * [PanelSmokeCmd]/[XrPanelCtxCmd]/[XrPanelCharCmd]/[XrPanelLoreCmd],form/save
 * 与手指编辑同一条草稿数据路径)见文末「冒烟入口」节。
 * POC 验证控件(按钮 A/▲▼/滑杆/测试开关/IME 实验编辑框)已删除,其结论固定
 * 在 poc 文档 §2。
 *
 * 纪律(与 SubtitlePanel 同源,差异处注明):
 * - View 创建/measure/layout/dispatchTouchEvent/draw 全在**主线程**(View 非线程
 *   安全;lockCanvas 与字幕一样线程无关);
 * - 变化驱动重排+绘制:输入/文本/滚动/焦点/hover(量化去抖)才重画,且每次重画
 *   前统一 measure/layout([drawOnce] 收口)——树永不 attach,visibility 翻转
 *   (切页签/设置子导航/键盘显隐/表单行显隐/状态行)与文本变化后的 requestLayout
 *   在未 attach 树上静默失效(POC §3-3 同族),不重排就会画出旧零边界(空白页);
 *   光标焦点期 500ms 心跳;关闭态(desired=false)停写,不向不显示的层继续写内容;
 * - [quiesceBeforeTeardown] 先于 teardown 停写(spec STOPPING 约束,OpenXrHost
 *   .stop() 主线程同步调用);
 * - 打开=世界锁定布置:读 [XrHeadPoseCache] 最新头部位姿,XrSubtitleQuadPose
 *   纯数学(yaw-only billboard)算 quad 位姿,一次性喂 native + 存 [placement]
 *   供 UiPanelInputBridge 射线求交(XR 线程读,@Volatile 换手)。
 *
 * 像素/物理配对:SURFACE 1024×640(宽高比 1.6)与 QUAD 0.72×0.45 m(1.6)同
 * 比例;1.0 m 处 1024px ≈ 1.42 px/mm,30px 字 ≈ 1.2° 视角,可读(佩戴实测复核)。
 */
class UiPanel(
    private val appContext: Context,
    private val host: OpenXrHost,
    /**
     * 对话页摘要行(构造注入;进入对话页时取快照)。MainActivity 侧从
     * XrBrainHost 读 phase/initError/lastError/lastNotice,面板不反依赖大脑层。
     */
    private val chatSummaryLines: () -> List<String>,
    /**
     * 设置页保存提交(分片4;MainActivity 注入 → XrCompanionHost.apply):
     * next = 草稿五字段 mergeInto(base) 的整份配置,previous = 草稿 base
     * (进设置页时的 loadAiPrefs 快照,音色写回检测基准/失败臂恢复源)。
     */
    private val onSaveSettings: (next: AiChatPrefs, previous: AiChatPrefs) -> Unit,
    /**
     * 上下文列表读缝(分片1;MainActivity 注入:IO 线程取,回调回主线程)。
     * 上下文子页手指路径与 ctx 冒烟共用一条缝。
     */
    private val ctxLoadRows: (onDone: (List<XrContextRows.CtxRow>) -> Unit) -> Unit,
    /** 上下文操作执行缝(MainActivity 注入;切换/新建/删除走认领+重建链)。 */
    private val ctxRunAction: (cmd: XrPanelCtxCmd, onDone: (String) -> Unit) -> Unit,
    /** 上下文历史读缝(MainActivity 注入;IO 线程取,回调回主线程)。 */
    private val ctxLoadHistory: (max: Int, onDone: (List<XrContextRows.HistoryItem>) -> Unit) -> Unit,
    /** 当前上下文 id(同步读 companion.contexts.contextId;行当前标记用)。 */
    private val ctxCurrentId: () -> String,
    /** 人物页卡列表读缝(分片4;MainActivity 注入,同步内存读)。 */
    private val charLoadRows: () -> List<XrCompanionHost.CharPageRow>,
    /** 人物页 char 族操作执行缝(MainActivity 注入;与 char 冒烟同一条执行面)。 */
    private val charRunAction: (cmd: XrPanelCharCmd, onDone: (String) -> Unit) -> Unit,
    /** 人物事务状态机快照缝(同步读;AWAIT 消费区与取消按钮渲染源)。 */
    private val charTxState: () -> XrCharacterTx.State,
    /** 人物事务状态行文案缝(正本 XrCharacterTx.describe)。 */
    private val charTxDescribe: () -> String,
    /** 开场白选择意图缝(同步读;非空 = 有备选开场白待选)。 */
    private val charGreetingChooserFile: () -> String?,
    /** 开场白候选缝(宏展开正本)。 */
    private val charGreetingChoices: (file: String) -> List<String>,
    /** 开场白选择区关闭缝(直连 SelectCharacter.dismissGreetingChooser)。 */
    private val charDismissGreeting: () -> Unit,
    /** 人物页收件箱清单读缝(MainActivity 注入;IO 线程扫描,回调回主线程)。 */
    private val charLoadInbox: (onDone: (XrImportInbox.Snapshot) -> Unit) -> Unit,
    /** 人物页收件箱逐文件导入缝(MainActivity 注入 → host 导入缝)。 */
    private val charImportInboxFile: (name: String, onDone: (String) -> Unit) -> Unit,
    /** 人物页 SAF 人物卡导入发起缝(MainActivity 注入 → XrDocumentImporter)。 */
    private val charPickDocument: (kind: XrImportKind) -> Unit,
    /** 世界书页列表读缝(分片5;MainActivity 注入,同步内存读)。 */
    private val loreLoadRows: () -> List<XrPanelLoreCmd.PageRow>,
    /** 世界书页 lore 族操作执行缝(MainActivity 注入;与 lore 冒烟同一条执行面)。 */
    private val loreRunAction: (cmd: XrPanelLoreCmd, onDone: (String) -> Unit) -> Unit,
    /** 世界书页生效书快照缝(同步读;总开关/生效书行渲染源)。 */
    private val loreActiveInfo: () -> XrPanelLoreCmd.ActiveInfo,
    /** 世界书页 SAF 世界书导入发起缝(MainActivity 注入 → XrDocumentImporter,kind=BOOK)。 */
    private val lorePickDocument: (kind: XrImportKind) -> Unit,
    /**
     * 动作页整页快照读缝(阶段4 分片「s4-panel-pages」;S5 接线 = listAnimations 行
     * 文本按 XrPanelPersonaCmd.motionListRow 正本构造 + 引擎动作状态行(describe
     * 正本)+ 当前手动表情)。默认空实现 = 未接线语义(空列表 + 隐藏状态行)。
     */
    private val motionLoadRows: () -> UiPanelMotionPage.MotionSnapshot =
        { UiPanelMotionPage.MotionSnapshot(emptyList(), "", null) },
    /** 动作族操作执行缝(S5 接线;命令对象=XrPanelPersonaCmd.Motion 直通。默认空实现 = 点击无效果)。 */
    private val motionRunAction: (XrPanelPersonaCmd.Motion, onDone: (String) -> Unit) -> Unit =
        { _, _ -> },
    /** 表情词表读缝(S5 接线,行文本=exprListRow 正本;默认空实现 = 空词表)。 */
    private val exprList: () -> List<UiPanelMotionPage.ExprRow> = { emptyList() },
    /** 表情族操作执行缝(S5 接线;命令对象=XrPanelPersonaCmd.Expr 直通。默认空实现 = 点击无效果)。 */
    private val exprRunAction: (XrPanelPersonaCmd.Expr, onDone: (String) -> Unit) -> Unit =
        { _, _ -> },
    /**
     * 拟人感七值快照读缝(S5 接线 = UpdateLiveness 快照;类型=avatar-companion
     * [MotionSettings] 正本)。默认空实现 = 正本默认值。
     */
    private val personaLoad: () -> MotionSettings = { MotionSettings() },
    /**
     * 拟人感七值提交缝(S5 接线 = saveMotionSettings 落盘 + applyLivenessSettings
     * 热应用;§6.1 ①热应用类,不认领共享状态机)。默认空实现 = 无效果。
     */
    private val personaApply: (MotionSettings) -> Unit = { _ -> },
    private val log: (String) -> Unit,
) : OpenXrHost.UiPanelListener {

    private val ui = Handler(Looper.getMainLooper())

    /**
     * View 树的 themed context:**密度钉死 160dpi + 字号缩放 1.0**。Surface 是
     * 1024×640 裸像素,若按系统密度(≈2.0)换算 sp/dp,全部尺寸翻倍——键盘四行
     * 就能吃光 640px,滚动区被压没(2026-11-14 佩戴实测第二轮「无法滚动/看不见
     * 按钮」的根因)。钉死后 1dp=1px,布局按像素设计值渲染。
     */
    private val themed: Context = ContextThemeWrapper(
        appContext.createConfigurationContext(Configuration(appContext.resources.configuration).apply {
            densityDpi = 160   // DENSITY_MEDIUM:1dp=1px
            fontScale = 1f
        }),
        android.R.style.Theme_Material_Light)

    @Volatile private var surface: Surface? = null
    @Volatile private var quiesced = false

    /** 面板是否打开(XR 线程 UiPanelInputBridge 读;主线程写,@Volatile 换手)。 */
    @Volatile var isOpen: Boolean = false
        private set

    /** 当前世界锁定位姿(打开时主线程写,XR 线程读;null=未布置)。 */
    @Volatile var placement: UiPanelMath.Placement? = null
        private set

    @Volatile private var surfaceSize: Pair<Int, Int> = Pair(SURFACE_WIDTH, SURFACE_HEIGHT)
    private var pendingDraw = false
    private var drawCount = 0
    private var lastDrawCostMs = 0f

    // ── 主线程 UI 状态 ─────────────────────────────────────────────────────────
    private var root: PanelRoot? = null

    /** 当前页(页签点击/导航切页;面板打开落在 [PanelTab.first])。 */
    private var currentTab: PanelTab = PanelTab.first()

    /** 各页滚动容器(visibility=当前页 VISIBLE,其余 GONE;摇杆滚动滚当前页)。 */
    private val pageScrolls = HashMap<PanelTab, PanelScroll>()

    /** 页签按钮(切页刷选中态;关闭时按压态复位)。 */
    private val tabButtons = HashMap<PanelTab, Button>()

    /** 内置键盘(系统 IME 不可达的唯一输入路径;按需显隐,见 [updateKeyboardVisibility])。 */
    private var keyboardBox: LinearLayout? = null

    /** 对话页摘要文本(进入该页时经 [chatSummaryLines] 刷新快照)。 */
    private var chatSummaryView: TextView? = null

    /** 设置页表单(分片3;进入该页时 [UiPanelSettingsPage.onEnter] 载入草稿)。 */
    private var settingsPage: UiPanelSettingsPage? = null

    /** 人物页(分片4;进入该页时 [UiPanelCharacterPage.onEnter] 刷列表/事务/导入)。 */
    private var characterPage: UiPanelCharacterPage? = null

    /**
     * 动作表情页(阶段4 分片「s4-panel-pages」;进入该页/冒烟操作完成时
     * [UiPanelMotionPage.onEnter] 刷行/状态行/表情回显)。
     */
    private var motionPage: UiPanelMotionPage? = null

    /**
     * 拟人感子页(阶段4 分片「s4-panel-pages」;进入子页/操作完成时
     * [UiPanelPersonaPage.onEnter] 读快照缝回显)。
     */
    private var personaPage: UiPanelPersonaPage? = null

    /** 上下文子页(分片1;进入子页/操作完成时 [UiPanelContextPage.onEnter] 刷新行)。 */
    private var contextPage: UiPanelContextPage? = null

    /** 世界书子页(分片5;进入子页/操作完成时 [UiPanelLorebookPage.onEnter] 刷新行)。 */
    private var lorebookPage: UiPanelLorebookPage? = null

    /** 设置子导航当前子页(进设置页恒落 [SettingsSubTab.first] = AI,与现状一致)。 */
    private var currentSettingsSub: SettingsSubTab = SettingsSubTab.first()

    /** 设置子导航按钮(切子页刷选中态;清单正本 [SettingsSubTab])。 */
    private val settingsSubButtons = HashMap<SettingsSubTab, Button>()

    /** 设置子页容器(visibility=当前子页 VISIBLE,其余 GONE;drawOnce 统一重排)。 */
    private val settingsSubPages = HashMap<SettingsSubTab, View>()

    /**
     * 最近一次应用状态(分片4;[onApplyStatus] 主线程更新,进设置页时与按钮
     * 禁用态/状态行对齐;XrBrainHost.applyStatus 的 StateFlow 由 MainActivity
     * 主线程采集后转发)。
     */
    private var lastApplyStatus: XrApplyStatus = XrApplyStatus()

    /** 当前页滚动容器(dispatchScroll 目标;切页时更新)。 */
    private var scroller: ScrollView? = null
    private val editors = ArrayList<EditText>()
    private var activeEditor: EditText? = null
    private var hoverX = -1f
    private var hoverY = -1f

    private val blinkTick = object : Runnable {
        override fun run() {
            if (activeEditor != null && isOpen && !quiesced) {
                markDirty()
                ui.postDelayed(this, BLINK_PERIOD_MS)
            }
        }
    }

    // ── OpenXrHost.UiPanelListener(装配缝;线程约定见接口 KDoc)────────────────

    override fun desiredSurfaceSize(): Pair<Int, Int> = Pair(SURFACE_WIDTH, SURFACE_HEIGHT)

    override fun desiredQuadMeters(): Pair<Float, Float> = Pair(QUAD_WIDTH_M, QUAD_HEIGHT_M)

    override fun onPanelSurface(s: Surface, width: Int, height: Int) {
        ui.post {
            if (quiesced) return@post
            surface = s
            surfaceSize = Pair(width, height)
            buildTreeIfNeeded()
            layoutTree()
            log("UI-PANEL: Surface 已接 ${width}x${height},View 树就绪(${drawCount} 次历史绘制)")
            // force:关闭态也预画一版内容,打开零延迟(desired=false 不显示,合法写入)
            drawOnce(force = true)
        }
    }

    override fun onPanelUnavailable(reason: String) {
        log("UI-PANEL: 面板层未就绪($reason);面板功能停用,渲染主链路照常")
    }

    override fun quiesceBeforeTeardown() {
        quiesced = true
        ui.removeCallbacksAndMessages(null)
    }

    // ── 打开/关闭(主线程;入口=握把长按/XR_CMD panel)────────────────────────

    /** 打开并布置在当前头部前方(已开时=重新定位)。头部无位姿时拒绝并打日志。 */
    fun open(replace: Boolean = false) {
        if (quiesced || surface == null) {
            log("UI-PANEL: 拒绝打开(quiesced=${quiesced} surface=${surface != null})")
            return
        }
        if (isOpen && !replace) return
        val hp = XrHeadPoseCache.latest()
        if (hp == null) {
            log("UI-PANEL: 尚无头部位姿(会话未出帧?),暂缓打开")
            return
        }
        val cfg = XrSubtitleQuadPose.Config(
            PLACE_DISTANCE_M, PLACE_OFFSET_Y_M, QUAD_WIDTH_M, QUAD_HEIGHT_M)
        val q = XrSubtitleQuadPose.fromHeadPose(
            hp[0], hp[1], hp[2], hp[3], hp[4], hp[5], hp[6], cfg)
        if (!q.valid) {
            log("UI-PANEL: 头部位姿非有限值,拒绝布置")
            return
        }
        placement = UiPanelMath.Placement(
            q.px, q.py, q.pz, q.qx, q.qy, q.qz, q.qw,
            QUAD_WIDTH_M, QUAD_HEIGHT_M, surfaceSize.first, surfaceSize.second)
        host.setUiPanelQuadPose(q.px, q.py, q.pz, q.qx, q.qy, q.qz, q.qw)
        isOpen = true
        host.setUiPanelDesired(true)
        when (currentTab) {
            PanelTab.CHAT -> refreshChatSummary()          // 打开即取最新快照
            PanelTab.SETTINGS -> enterSettingsPage()       // 打开即载入草稿+对齐状态行
            PanelTab.CHARACTER -> enterCharacterPage()     // 打开即刷列表/事务/导入(分片4)
            PanelTab.MOTION -> enterMotionPage()           // 打开即刷动作行/状态行/表情回显(阶段4)
            else -> Unit
        }
        layoutTree()
        markDirty()
        log("UI-PANEL: 已打开 @ (%.2f,%.2f,%.2f)m yaw-billboard %.0f°,世界锁定".format(
            q.px, q.py, q.pz, Math.toDegrees(XrSubtitleQuadPose.yawOf(q.qx, q.qy, q.qz, q.qw).toDouble())))
    }

    /** 关闭(层停挂,内容保留;再开=重新布置)。 */
    fun close() {
        if (!isOpen) return
        isOpen = false
        host.setUiPanelDesired(false)
        clearEditorFocus()          // 内含键盘随焦点隐藏
        root?.let { resetPressState(it) }  // 手势中途关闭 UP 不来:按压态整体复位
        hoverX = -1f                // 准星随面板收起,重开不留旧命中点
        hoverY = -1f
        log("UI-PANEL: 已关闭(desired=false,层停挂,资源保留)")
    }

    fun toggleOpen() {
        if (isOpen) close() else open()
    }

    /** state 快照一行(XR_CMD panel state;页签回显与页签栏/导航共用 [PanelTab])。 */
    fun describe(): String {
        val p = placement
        return "open=$isOpen tab=${currentTab.label}(id=${currentTab.name}) " +
            "surface=${surfaceSize.first}×${surfaceSize.second} " +
            "draws=$drawCostSummary placement=" + (p?.let {
                "(%.2f,%.2f,%.2f)m".format(it.px, it.py, it.pz)
            } ?: "未布置") +
            " editor=" + (activeEditor?.let { ed ->
                // Key 编辑框是密码遮罩:state/日志只报位数不回显内容(计划 §6.3)
                if (ed.transformationMethod is PasswordTransformationMethod)
                    "密码框(${ed.text?.length ?: 0} 字符)"
                else ed.text?.toString()?.take(12)
            } ?: "-") +
            if (quiesced) " quiesced" else ""
    }

    private val drawCostSummary: String
        get() = "$drawCount(${if (lastDrawCostMs > 0f) "%.1fms".format(lastDrawCostMs) else "-"})"

    // ── 输入入口(UiPanelInputBridge 经 main.post 调;主线程)──────────────────

    /** 射线 hover(命中像素;-1=未命中)。bridge 已做量化去抖,这里直接收。 */
    fun onHover(xPx: Float, yPx: Float) {
        if (quiesced || !isOpen) return
        hoverX = xPx
        hoverY = yPx
        markDirty()
    }

    /** 点击/拖动手势(像素坐标;action ∈ DOWN/MOVE/UP)。 */
    fun dispatchTouch(action: Int, xPx: Float, yPx: Float) {
        ui.post {
            val r = root ?: return@post
            if (quiesced || !isOpen) return@post
            val now = SystemClock.uptimeMillis()
            val ev = MotionEvent.obtain(now, now, action, xPx, yPx, 0)
            try {
                r.dispatchTouchEvent(ev)
            } catch (t: Throwable) {
                Log.w(TAG, "UI-PANEL: 触摸分发异常: ${t.message}")
            } finally {
                ev.recycle()
            }
            // 准星保持在命中点显示(2026-11-14 修正:点击瞬间消失会误读为未命中)
            markDirty()
        }
    }

    /** 摇杆滚动(像素/事件;正=内容上移;滚当前页)。 */
    fun dispatchScroll(dyPx: Float) {
        ui.post {
            if (quiesced || !isOpen) return@post
            scroller?.scrollBy(0, dyPx.toInt())
            markDirty()
        }
    }

    // ── 绘制(主线程)──────────────────────────────────────────────────────────

    private fun markDirty() {
        if (quiesced) return
        if (pendingDraw) return
        pendingDraw = true
        ui.post {
            pendingDraw = false
            drawOnce(force = false)
        }
    }

    private fun drawOnce(force: Boolean) {
        val s = surface ?: return
        if (quiesced) return
        if (!isOpen && !force) return  // 关闭态停写(§5.2)
        val canvas: Canvas? = try {
            s.lockCanvas(null)
        } catch (t: Throwable) {
            Log.w(TAG, "UI-PANEL: lockCanvas 失败(${t.message}),面板停更")
            surface = null
            null
        }
        if (canvas == null) return
        val t0 = System.nanoTime()
        try {
            val w = canvas.width
            val h = canvas.height
            if (w != surfaceSize.first || h != surfaceSize.second) {
                Log.i(TAG, "UI-PANEL: Surface 实际 ${w}x${h} 与请求 ${surfaceSize.first}x${surfaceSize.second} 不符,按实际重排")
                surfaceSize = Pair(w, h)
            }
            // 重画前统一重排(单一收口):View 树永不 attach,visibility 翻转
            // (切页签/键盘显隐/设置页表单行与状态行显隐)与文本变化后的
            // requestLayout 在未 attach 树上静默失效(POC §3-3 同族坑),GONE
            // 段被 measure/layout 跳过的零边界永远留在那里——只 markDirty 不重排
            // 的话,切页=空白页、聚焦编辑框键盘区域空白、保存状态行不可见。树小
            // (百量级 view、尺寸固定),measure/layout 亚毫秒,随变化驱动的重画
            // 频率可忽略。
            layoutTree()
            // lockCanvas 不清屏:半透明底色会逐帧叠加,必须先清透(字幕同款)
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            root?.draw(canvas)
        } catch (t: Throwable) {
            Log.w(TAG, "UI-PANEL: 绘制失败: ${t.message}")
        } finally {
            try {
                s.unlockCanvasAndPost(canvas)
            } catch (t: Throwable) {
                Log.w(TAG, "UI-PANEL: unlockCanvasAndPost 失败(${t.message})")
            }
        }
        drawCount++
        lastDrawCostMs = (System.nanoTime() - t0) / 1e6f
        if (drawCount % COST_LOG_EVERY == 0) {
            log("UI-PANEL: 绘制第 $drawCount 次耗时 %.1fms(主线程;性能口径见 §8)".format(lastDrawCostMs))
        }
    }

    // ── View 树(主线程):页签栏 + 页容器 ─────────────────────────────────────

    private fun buildTreeIfNeeded() {
        if (root != null) return
        val r = PanelRoot(themed)
        r.background = GradientDrawable().apply {
            setColor(PANEL_BG)
            cornerRadius = 28f
            setStroke(2, PANEL_STROKE)
        }
        val content = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 16, 20, 16)
        }
        r.addView(content, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        content.addView(text("AIAvatar 面板", 34f, COLOR_ACCENT, bold = true))

        // 页签栏:4 个 Button,清单/顺序/文案全取 [PanelTab] 正本。点击接线沿用
        // clickWhenDetached 同款 UP 直调(分离视图 View.post 永不执行,POC §3-3)
        val tabBar = LinearLayout(themed).apply { orientation = LinearLayout.HORIZONTAL }
        for (tab in PanelTab.ORDER) {
            val b = Button(themed).apply {
                text = tab.label
                textSize = 26f
                setPadding(0, 10, 0, 10)
                styleTab(selected = false)
                clickWhenDetached { switchTab(tab) }
            }
            tabButtons[tab] = b
            tabBar.addView(b, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(4, 0, 4, 0)
            })
        }
        content.addView(tabBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 页容器:每签一页(FrameLayout 叠放,visibility 切换);页内 ScrollView
        // 不拦截子控件拖动(POC 同款),滚动走摇杆 dispatchScroll
        val pages = FrameLayout(themed)
        for (tab in PanelTab.ORDER) {
            val sv = PanelScroll(themed)
            sv.addView(pageContent(tab), ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            sv.visibility = View.GONE
            pages.addView(sv, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            pageScrolls[tab] = sv
        }
        content.addView(pages, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // 内置键盘兜底(系统 IME 不达,POC §1 实证):改**按需显隐**——
        // activeEditor 非空才显示,释放 640px 高度(分片3 表单编辑框接入即生效)
        keyboardBox = buildKeyboard()
        keyboardBox?.visibility = View.GONE
        content.addView(keyboardBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root = r
        switchTab(currentTab)  // 初次进默认页(选中态/滚动/CHAT 摘要一并就位)
    }

    /** 各页内容(建树期调用一次;对话=状态摘要,人物=卡页,动作表情=动作/表情页,设置=子导航容器)。 */
    private fun pageContent(tab: PanelTab): View {
        val list = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(8, 8, 8, 8)
        }
        list.addView(text(tab.label, 32f, COLOR_ACCENT, bold = true))
        when (tab) {
            PanelTab.CHAT -> {
                chatSummaryView = text("", 28f, COLOR_TEXT)
                list.addView(chatSummaryView)
                list.addView(text(
                    "说明:聊天内容由独立字幕面板展示(本页不做聊天记录列表,阶段2 " +
                        "范围);上方为会话状态快照,进入本页时刷新。", 26f, COLOR_SUBTLE))
            }
            PanelTab.CHARACTER -> {
                // 人物页(分片4;替换阶段2 占位):卡列表/开场白选择/人物切换事务/
                // 导入区。布局唯一入口仍本方法(layoutTree+drawOnce 收口),不另起重排。
                val page = UiPanelCharacterPage(
                    themed, charLoadRows, charRunAction, charTxState, charTxDescribe,
                    charGreetingChooserFile, charGreetingChoices, charDismissGreeting,
                    charLoadInbox, charImportInboxFile, charPickDocument,
                    ::markDirty, log,
                )
                characterPage = page
                list.addView(page.build())
            }
            PanelTab.MOTION -> {
                // 动作表情页(阶段4 分片「s4-panel-pages」;替换阶段2 占位):
                // listAnimations 行列表(每行 播一次|循环|设待机)+ 顶部 停止 +
                // 引擎状态行 + 表情词表行(每行 Set w=1.0)+ 清除 + 当前表情回显。
                // 布局唯一入口仍本方法(layoutTree+drawOnce 收口),不另起重排。
                val page = UiPanelMotionPage(
                    themed, motionLoadRows, motionRunAction, exprList, exprRunAction,
                    ::markDirty, log,
                )
                motionPage = page
                list.addView(page.build())
            }
            PanelTab.SETTINGS -> {
                // 设置子导航(分片1;§5.2「设置内再分 AI、世界书、上下文、拟人感」):
                // 子导航按钮行 + 四子页容器(FrameLayout 叠放,visibility 切换,
                // drawOnce 统一重排)。AI 子页 = 既有表单逐位保留(分片3 草稿 +
                // 分片4 保存接线);上下文子页 = [UiPanelContextPage](分片1);
                // 世界书子页 = [UiPanelLorebookPage](分片5);拟人感子页 =
                // [UiPanelPersonaPage](阶段4 分片「s4-panel-pages」)。
                // 布局唯一入口仍本方法(layoutTree+drawOnce 收口),不另起重排。
                val subBar = LinearLayout(themed).apply { orientation = LinearLayout.HORIZONTAL }
                for (sub in SettingsSubTab.ORDER) {
                    val b = Button(themed).apply {
                        text = sub.label
                        textSize = 24f
                        setPadding(0, 8, 0, 8)
                        styleTab(selected = false)
                        clickWhenDetached { switchSettingsSub(sub) }
                    }
                    settingsSubButtons[sub] = b
                    subBar.addView(b, LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        setMargins(3, 0, 3, 0)
                    })
                }
                list.addView(subBar, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

                val subPages = FrameLayout(themed)
                for (sub in SettingsSubTab.ORDER) {
                    val box = LinearLayout(themed).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(4, 0, 4, 0)
                    }
                    when (sub) {
                        SettingsSubTab.AI -> {
                            // AI 设置表单(分片3/4 原样;进 AI 子页行为与子导航引入前逐位一致)
                            val page = UiPanelSettingsPage(
                                themed, ::loadSettingsDraft, onSaveSettings,
                                ::makeEditor, ::markDirty, log)
                            settingsPage = page
                            box.addView(page.build())
                        }
                        SettingsSubTab.LOREBOOK -> {
                            // 世界书页(分片5;替换分片1 占位):总开关/生效书行/书列表
                            // (行内 设为全局|绑定当前卡|解绑|删除)/SAF 导入发起。
                            // 布局唯一入口仍本方法(layoutTree+drawOnce 收口),不另起重排。
                            val page = UiPanelLorebookPage(
                                themed, loreLoadRows, loreRunAction, loreActiveInfo,
                                lorePickDocument, ::markDirty, log,
                            )
                            lorebookPage = page
                            box.addView(page.build())
                        }
                        SettingsSubTab.CONTEXT -> {
                            val page = UiPanelContextPage(
                                themed, ctxLoadRows, ctxRunAction, ctxLoadHistory,
                                ctxCurrentId, ::markDirty, log)
                            contextPage = page
                            box.addView(page.build())
                        }
                        SettingsSubTab.PERSONA -> {
                            // 拟人感子页(阶段4 分片「s4-panel-pages」;替换阶段2 占位):
                            // 呼吸/视线/眨眼三开关 + 幅度/频率/抖动/间隔四滑杆 +
                            // 七值回显行 + 「已生效(热应用)」瞬时状态行(页面轻状态,
                            // 不走共享 XrApplyStatusMachine)。
                            val page = UiPanelPersonaPage(
                                themed, personaLoad, personaApply, ::markDirty, log)
                            personaPage = page
                            box.addView(page.build())
                        }
                    }
                    box.visibility = View.GONE
                    subPages.addView(box, FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    settingsSubPages[sub] = box
                }
                list.addView(subPages, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            }
        }
        return list
    }

    /**
     * 页面切换语义(页签点击;后续 XR_CMD page 导航同款):清编辑框焦点
     * (activeEditor 复位+键盘收起)、滚动位置复位、切可见页、对话页刷新快照。
     */
    private fun switchTab(tab: PanelTab) {
        val r = root ?: return
        clearEditorFocus()
        for ((t, sv) in pageScrolls) sv.visibility = if (t == tab) View.VISIBLE else View.GONE
        currentTab = tab
        scroller = pageScrolls[tab]
        scroller?.scrollTo(0, 0)  // 切页不保留旧页读位
        tabButtons.forEach { (t, b) -> b.styleTab(selected = t == tab) }
        when (tab) {
            PanelTab.CHAT -> refreshChatSummary()
            PanelTab.SETTINGS -> enterSettingsPage()   // 进设置页:载入草稿+对齐状态行
            PanelTab.CHARACTER -> enterCharacterPage() // 进人物页:刷列表/事务/导入(分片4)
            PanelTab.MOTION -> enterMotionPage()       // 进动作表情页:刷行/状态/表情(阶段4)
            else -> Unit
        }
        updateKeyboardVisibility()
        markDirty()
    }

    /**
     * 进设置页(打开面板落在设置页 / 切到设置页):载入或保留草稿([UiPanelSettingsPage
     * .onEnter],分片4 定稿语义:切页/关板保留未保存编辑)后,把最近一次应用
     * 状态对齐进页面(状态行直显 + busy 期间保存按钮禁用,如保存后切页再回;
     * 阶段3 遗留 #8 收口:charTx 在途时四态行经 [XrStatusOwner] 隐藏);
     * 子导航恒复位到 AI 子页(进设置页行为与子导航引入前逐位一致)。
     */
    private fun enterSettingsPage() {
        settingsPage?.onEnter()
        settingsPage?.onApplyStatus(lastApplyStatus, charTxInFlight())
        switchSettingsSub(SettingsSubTab.first())
    }

    /**
     * 进人物页(打开面板落在人物页 / 切到人物页;分片4):刷卡列表/事务区/
     * 开场白选择区(同步内存读)+ 收件箱清单([UiPanelCharacterPage.onEnter]
     * 异步缝),并把最近一次应用状态对齐进页面(busy 期间激活类按钮禁用,
     * 与设置页 [enterSettingsPage] 同款)。
     */
    private fun enterCharacterPage() {
        characterPage?.onEnter()
        characterPage?.onApplyStatus(lastApplyStatus)
    }

    /**
     * 进动作表情页(打开面板落在动作页 / 切到动作页;阶段4 分片「s4-panel-pages」):
     * 刷动作行列表/引擎状态行/表情词表/当前表情回显(同步快照缝,
     * [UiPanelMotionPage.onEnter])。
     */
    private fun enterMotionPage() {
        motionPage?.onEnter()
    }

    /**
     * 进拟人感子页(打开面板落在该子页/切子导航;阶段4 分片「s4-panel-pages」):
     * 读 UpdateLiveness 七值快照缝整页回显,并隐藏页面瞬时状态行
     * ([UiPanelPersonaPage.onEnter];快照是唯一权威)。
     */
    private fun enterPersonaPage() {
        personaPage?.onEnter()
    }

    /**
     * 人物事务在途快照(阶段3 遗留 #8 收口的判别源,读既有 [charTxState] 缝):
     * Idle/Applied/Failed 之外即在途(Validated/AwaitModelChoice/Preparing/
     * Committing 与 [XrCharacterTx.busy] 同口径)。在途期间人物事务认领着共享
     * [XrApplyStatusMachine],其推进不得以 AI 四态文案渗到设置页
     * ([XrStatusOwner] 仲裁)。
     */
    private fun charTxInFlight(): Boolean = when (charTxState()) {
        is XrCharacterTx.State.Idle, is XrCharacterTx.State.Applied,
        is XrCharacterTx.State.Failed -> false
        else -> true
    }

    /**
     * 设置子导航切换(子导航按钮点击;语义对齐 [switchTab]:清编辑框焦点+键盘
     * 收起、滚动复位、切可见子页;进上下文子页刷新行快照)。可见性翻转由
     * [drawOnce] 的统一重排兜底(POC §3-3 同族坑)。
     */
    private fun switchSettingsSub(sub: SettingsSubTab) {
        if (settingsSubPages.isEmpty()) return
        clearEditorFocus()
        for ((s, v) in settingsSubPages) v.visibility = if (s == sub) View.VISIBLE else View.GONE
        currentSettingsSub = sub
        settingsSubButtons.forEach { (s, b) -> b.styleTab(selected = s == sub) }
        scroller?.scrollTo(0, 0)
        if (sub == SettingsSubTab.CONTEXT) contextPage?.onEnter()
        if (sub == SettingsSubTab.LOREBOOK) enterLorebookPage()  // 分片5:刷开关/生效书/书列表
        if (sub == SettingsSubTab.PERSONA) enterPersonaPage()    // 阶段4:读七值快照缝回显
        markDirty()
    }

    /**
     * ctx 冒烟操作完成后的上下文子页行刷新(分片1):面板开着且正落在上下文
     * 子页才刷(行快照跟随最新 Room 态);未开/不在子页 = 下次 [enterSettingsPage]
     * →[switchSettingsSub] 的 onEnter 自然刷新。主线程(MainActivity 异步缝回调)。
     */
    fun onCtxOpCompleted() {
        if (currentTab == PanelTab.SETTINGS && currentSettingsSub == SettingsSubTab.CONTEXT) {
            contextPage?.onEnter()
        }
    }

    /**
     * char 冒烟操作完成后的人物页刷新(分片4):面板开着且正落在人物页才刷
     * (卡列表/事务/开场白跟随最新库态与 tx 态);未开/不在页 = 下次
     * [enterCharacterPage] 的 onEnter 自然刷新。主线程(MainActivity 异步缝回调)。
     */
    fun onCharOpCompleted() {
        if (currentTab == PanelTab.CHARACTER) characterPage?.onEnter()
    }

    /**
     * 进世界书子页(打开面板落在该子页/切子导航/lore 冒烟操作完成;分片5):
     * 刷总开关、生效书行与书列表(同步内存读,[UiPanelLorebookPage.onEnter])。
     */
    private fun enterLorebookPage() {
        lorebookPage?.onEnter()
    }

    /**
     * lore 冒烟操作完成后的世界书子页刷新(分片5):面板开着且正落在世界书子页
     * 才刷(开关/生效书/书列表跟随最新库态);未开/不在子页 = 下次
     * [switchSettingsSub] 的 enterLorebookPage 自然刷新。主线程(MainActivity
     * 异步缝回调)。
     */
    fun onLoreOpCompleted() {
        if (currentTab == PanelTab.SETTINGS && currentSettingsSub == SettingsSubTab.LOREBOOK) {
            enterLorebookPage()
        }
    }

    /**
     * motion/expr 冒烟操作完成后的动作表情页刷新(阶段4 分片「s4-panel-pages」,
     * 对齐 [onLoreOpCompleted] 形态):面板开着且正落在动作表情页才刷(行列表/
     * 引擎状态行/表情回显跟随最新引擎态);未开/不在页 = 下次 [enterMotionPage]
     * 的 onEnter 自然刷新。主线程(MainActivity 异步缝回调)。
     */
    fun onMotionOpCompleted() {
        if (currentTab == PanelTab.MOTION) motionPage?.onEnter()
    }

    /**
     * 拟人感(liveness)冒烟操作完成后的拟人感子页刷新(阶段4 分片
     * 「s4-panel-pages」,对齐 [onLoreOpCompleted] 形态):面板开着且正落在拟人感
     * 子页才刷(七值回显跟随最新持久化+会话态);未开/不在子页 = 下次
     * [enterPersonaPage] 的 onEnter 自然刷新。主线程(MainActivity 异步缝回调)。
     */
    fun onPersonaOpCompleted() {
        if (currentTab == PanelTab.SETTINGS && currentSettingsSub == SettingsSubTab.PERSONA) {
            enterPersonaPage()
        }
    }

    /**
     * 应用状态回推(分片4;MainActivity 经 XrBrainHost.applyStatus 的 StateFlow
     * 主线程采集转发):设置页状态行四态直显 + busy 期间保存按钮禁用,APPLIED
     * 后草稿重载与落盘对齐;人物页同步对齐(busy = 人物事务认领在途,窗口期
     * 激活类按钮禁用);末尾 markDirty(变化驱动绘制)。
     *
     * 阶段3 遗留 #8 收口(状态行语义归属):转发设置页时**附带 charTxInFlight**
     * (读 [charTxState] 缝现判,[charTxInFlight])——人物事务认领共享状态机期间,
     * 机器上的四态描述的是人物事务推进,AI 四态文案不渗到设置页(仲裁正本
     * [XrStatusOwner],页面侧渲染在 [UiPanelSettingsPage.onApplyStatus]);人物页
     * 转发不带该旗(人物页本来就要看事务态)。已知残留如实声明:ctx 操作认领
     * 状态机期间的渗漏仍在(状态机无 owner 字段判不了,扩 owner 字段归后续)。
     */
    fun onApplyStatus(status: XrApplyStatus) {
        lastApplyStatus = status
        settingsPage?.onApplyStatus(status, charTxInFlight())
        characterPage?.onApplyStatus(status)
        markDirty()
    }

    /** 对话页快照刷新(进入该页/打开面板时取 [chatSummaryLines] 行文本)。 */
    private fun refreshChatSummary() {
        chatSummaryView?.text = chatSummaryLines().joinToString("\n")
    }

    // ── XR_CMD panel 冒烟入口(分片5;解析/回显正本 PanelSmokeCmd,回调经
    //    MainActivity 的 panelSmoke 缝进入;form/save 与手指编辑同一条草稿数据
    //    路径,Key 明文不进任何回显)────────────────────────────────────────────

    /**
     * page <0-3|对话|人物|动作|设置>:页导航(页签点击同一条 [switchTab] 路径;
     * 数字/中文归一在 PanelSmokeCmd.parse)。View 树未建(会话未出帧)时只记
     * 目标页——建树/打开落在该页([buildTreeIfNeeded] 以 [currentTab] 起页)。
     */
    fun smokePage(tab: PanelTab): String {
        if (root == null) currentTab = tab else switchTab(tab)
        return PanelSmokeCmd.pageEcho(tab, describe())
    }

    /** form get <字段>:读设置页草稿单字段(Key 字段恒经 maskSecret 遮罩)。 */
    fun smokeFormGet(field: PanelFormField): String {
        val draft = ensureSmokeDraft()
            ?: return PanelSmokeCmd.unavailableEcho("form", TREE_NOT_READY)
        return PanelSmokeCmd.formGetEcho(field, fieldValue(draft, field))
    }

    /**
     * form set <字段> <值>:写草稿(**不落 prefs**,落盘只经 save 触发的保存链);
     * provider/voice 走绝对值写入([SettingsFormState.setProvider]/[SettingsFormState
     * .setVoice],语义与循环按钮一致),写后刷新回显与编辑框(与手指编辑同一条路径)。
     */
    fun smokeFormSet(field: PanelFormField, value: String): String {
        val draft = ensureSmokeDraft()
            ?: return PanelSmokeCmd.unavailableEcho("form", TREE_NOT_READY)
        when (field) {
            PanelFormField.PROVIDER -> {
                val target = PanelSmokeCmd.parseProvider(value)
                    ?: return PanelSmokeCmd.formSetBadValueEcho(field, PanelSmokeCmd.providerChoices())
                if (draft.provider != target) draft.setProvider(target)  // 同商 no-op:不重载 Key 草稿
            }
            PanelFormField.MODEL -> draft.setLlmModel(value)
            PanelFormField.BASE_URL -> draft.setCustomBaseUrl(value)
            PanelFormField.KEY -> draft.setApiKey(value)
            PanelFormField.VOICE -> draft.setVoice(PanelSmokeCmd.normalizeVoiceValue(value))
        }
        settingsPage?.smokeAfterWrite()
        return PanelSmokeCmd.formSetEcho(field, draft.toLogSummary())
    }

    /** save:触发保存生效链(= 设置页「保存并生效」同一条提交:onSave(mergeInto(base), base))。 */
    fun smokeSave(): String {
        val draft = ensureSmokeDraft()
            ?: return PanelSmokeCmd.unavailableEcho("save", TREE_NOT_READY)
        val summary = draft.toLogSummary()
        log("UI-PANEL-SETTINGS: 冒烟提交保存 $summary")
        onSaveSettings(draft.mergeInto(draft.base), draft.base)
        return PanelSmokeCmd.saveEcho(summary)
    }

    /** status:页签+草稿摘要+applyStatus 单行(Key 遮罩;只读,不触发草稿载入)。 */
    fun smokeStatus(): String {
        val draft = settingsPage?.smokeDraft()?.toLogSummary()
            ?: "未载入(先 panel page 设置 载入草稿)"
        return PanelSmokeCmd.statusEcho(describe(), draft, lastApplyStatus.statusLine())
    }

    /** 冒烟 form/save 的草稿源(未进过设置页先经 onEnter 载一次;null=View 树未建)。 */
    private fun ensureSmokeDraft(): SettingsFormState? {
        val page = settingsPage ?: return null
        if (page.smokeDraft() == null) page.onEnter()
        return page.smokeDraft()
    }

    /** form get 单字段读回(Key 恒遮罩;其余取草稿显示/存储口径)。 */
    private fun fieldValue(draft: SettingsFormState, field: PanelFormField): String = when (field) {
        PanelFormField.PROVIDER -> "${draft.provider.name}(${draft.provider.label})"
        PanelFormField.MODEL -> draft.llmModelDisplay
        PanelFormField.BASE_URL -> draft.customBaseUrl.ifBlank { "(空)" }
        PanelFormField.KEY -> draft.maskSecret()
        PanelFormField.VOICE -> draft.voice.ifBlank { "留空(默认)" }
    }

    /**
     * 设置页草稿源(进设置页时取):共享编解码正本 loadAiPrefs(含旧键迁移
     * 兜底)读 XR 自己的 `demo_settings`——与 XrBrainHost.prefs(XrAiPrefs)
     * 和分片4 保存链同一 prefs 文件。XrCompanionHost 现已装配(分片4)但未
     * 暴露 currentPrefs 访问器,本处仍直读同一文件;如需统一入口再收敛
     * (方案原文「XrCompanionHost.currentPrefs」)。
     */
    private fun loadSettingsDraft(): AiChatPrefs =
        loadAiPrefs(appContext.getSharedPreferences(XrAiPrefs.PREFS_NAME, Context.MODE_PRIVATE))

    /**
     * 关闭时按压态整体复位(递归)。手势中途面板关闭(如 XR_CMD panel close/
     * 握把长按)后 UP 事件不会到达,被按的 Button 悬在 pressed 态;close() 调用
     * 本方法把全树按钮(页签/键盘/后续表单)压回未按。
     */
    private fun resetPressState(view: View) {
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) resetPressState(view.getChildAt(i))
        }
        if (view is Button) view.isPressed = false
    }

    /**
     * 键盘按需显隐(阶段2 行为变化:POC 常驻键盘 → activeEditor 非空才显示,
     * 释放 640px 高度给页面)。若佩戴实测显隐闪烁,退路=回退常驻(POC 已验形态)。
     */
    private fun updateKeyboardVisibility() {
        keyboardBox?.visibility = if (activeEditor != null) View.VISIBLE else View.GONE
    }

    /** 页签按钮选中态(亮底深字沿用 POC 配色;选中更亮+加粗标当前页)。 */
    private fun Button.styleTab(selected: Boolean) {
        background = GradientDrawable().apply {
            setColor(if (selected) TAB_SELECTED_BG else TAB_IDLE_BG)
            cornerRadius = 14f
        }
        setTextColor(0xFF161616.toInt())
        paint.isFakeBoldText = selected
    }

    /** 按钮显式亮底深字(佩戴反馈:主题默认按钮在深面板上蓝黑难分)。 */
    private fun Button.lightStyle() {
        background = GradientDrawable().apply {
            setColor(0xFFE6E6E6.toInt())
            cornerRadius = 14f
        }
        setTextColor(0xFF161616.toInt())
    }

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false): TextView =
        TextView(themed).apply {
            this.text = s
            textSize = size
            setTextColor(color)
            setPadding(0, 12, 0, 12)
            paint.isFakeBoldText = bold
        }

    /**
     * 编辑框工厂(阶段2 文本输入的唯一入口=内置键盘,系统 IME 不可达为 POC
     * §1 实证结论,不走 showSoftInput)。设置表单(分片3,UiPanelSettingsPage)
     * 经本工厂创建编辑框;[onTextChanged] = 文本变化回写钩子(表单回写草稿),
     * 焦点即 [activeEditor] + 键盘按需显隐 + 光标心跳。
     */
    private fun makeEditor(hint: String, onTextChanged: () -> Unit = {}): EditText =
        EditText(themed).apply {
            textSize = 28f
            setSingleLine(true)
            this.hint = hint
            // 显式亮底深字(POC §3-5:主题把 EditText 文字染成 accent 蓝,深面板难辨)
            setTextColor(0xFF161616.toInt())
            setHintTextColor(0xFF6B6B6B.toInt())
            background = GradientDrawable().apply {
                setColor(0xFFF2F2F2.toInt())
                cornerRadius = 12f
                setStroke(2, 0xFF9A9A9A.toInt())
            }
            setPadding(16, 12, 16, 12)
            editors.add(this)
            setOnTouchListener { v, ev ->
                if (ev.action == MotionEvent.ACTION_DOWN) {
                    activeEditor = v as EditText
                    v.requestFocus()
                }
                false  // 放行 EditText 自身触摸处理(光标定位)
            }
            setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) activeEditor = v as EditText
                if (!hasFocus && activeEditor === v) activeEditor = null
                if (hasFocus) ui.postDelayed(blinkTick, BLINK_PERIOD_MS)
                updateKeyboardVisibility()
                markDirty()
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    onTextChanged()
                    markDirty()
                }
            })
        }

    private fun clearEditorFocus() {
        activeEditor?.clearFocus()
        activeEditor = null
        updateKeyboardVisibility()
    }

    /** 内置键盘兜底:数字行 + 三行字母 + 功能键;写入当前焦点编辑器(无=第一个)。 */
    private fun buildKeyboard(): LinearLayout {
        val box = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 8, 12, 8)
        }
        fun newRow() {
            box.addView(LinearLayout(themed).apply { orientation = LinearLayout.HORIZONTAL })
        }
        fun key(label: String, weight: Float = 1f, onClick: () -> Unit = {}) {
            val b = Button(themed).apply {
                text = label
                textSize = 26f
                setPadding(0, 8, 0, 8)
                lightStyle()
                clickWhenDetached {
                    onClick()
                    markDirty()
                }
            }
            (box.getChildAt(box.childCount - 1) as LinearLayout).addView(
                b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(3, 3, 3, 3)
            })
        }
        newRow()
        "QWERTYUIOP".forEach { key(it.toString()) { keyboardAppend(it.toString()) } }
        newRow()
        "ASDFGHJKL".forEach { key(it.toString()) { keyboardAppend(it.toString()) } }
        key("⌫", 1.4f) { keyboardDelete() }
        newRow()
        "ZXCVBNM".forEach { key(it.toString()) { keyboardAppend(it.toString()) } }
        key("空格", 2.4f) { keyboardAppend(" ") }
        key("完成", 1.4f) {
            clearEditorFocus()
            log("UI-PANEL: 面板键盘「完成」→ 清焦点")
        }
        return box
    }

    private fun keyboardAppend(s: String) {
        val ed = activeEditor ?: editors.firstOrNull() ?: return
        val t = ed.editableText ?: return
        val pos = ed.selectionEnd.coerceIn(0, t.length)
        t.insert(pos, s)
        ed.setSelection((pos + s.length).coerceAtMost(t.length))
    }

    private fun keyboardDelete() {
        val ed = activeEditor ?: editors.firstOrNull() ?: return
        val t = ed.editableText ?: return
        val start = ed.selectionStart.coerceIn(0, t.length)
        val end = ed.selectionEnd.coerceIn(0, t.length)
        if (start == end && end > 0) t.delete(end - 1, end)
        else if (start != end) t.delete(minOf(start, end), maxOf(start, end))
    }

    private fun layoutTree() {
        val r = root ?: return
        val (w, h) = surfaceSize
        r.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        r.layout(0, 0, w, h)
    }

    /** 带准星覆盖的根容器(画在 **dispatchDraw=子 View 之上**:2026-11-14 佩戴
     *  实测修正——原画在 onDraw 位于子层之下,被键盘按钮盖住只剩缝隙可见,
     *  佩戴读作「准星闪烁且压在 12345 文字下方」。) */
    private inner class PanelRoot(context: Context) : FrameLayout(context) {
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            color = COLOR_CROSSHAIR
        }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_CROSSHAIR }

        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)  // 先画子 View,准星最后叠顶
            if (hoverX >= 0f) {
                canvas.drawCircle(hoverX, hoverY, 22f, ring)
                canvas.drawCircle(hoverX, hoverY, 5f, dot)
            }
        }
    }

    /** 不拦截子控件拖动的滚动容器(滚动走摇杆 dispatchScroll;滑杆拖动不被抢)。 */
    private inner class PanelScroll(context: Context) : ScrollView(context) {
        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = false
    }

    companion object {
        private const val TAG = "AvatarXR"

        /** 请求的 Surface 像素尺寸(宽高比 1.6,与 QUAD 0.72×0.45 同比例防拉伸)。 */
        const val SURFACE_WIDTH = 1024
        const val SURFACE_HEIGHT = 640

        /** quad 物理尺寸(米)。 */
        const val QUAD_WIDTH_M = 0.72f
        const val QUAD_HEIGHT_M = 0.45f

        /** 布置参数:头部前方 1.0 m、中心略低于眼高 0.05 m。 */
        const val PLACE_DISTANCE_M = 1.0f
        const val PLACE_OFFSET_Y_M = -0.05f

        private const val BLINK_PERIOD_MS = 500L
        private const val COST_LOG_EVERY = 50

        /** 冒烟 form/save 在 View 树未建时(会话未出帧)的统一不可用原因。 */
        private const val TREE_NOT_READY = "面板 View 树未就绪(会话未出帧,先等面板装配)"

        private val PANEL_BG = Color.argb(216, 16, 20, 26)
        private val PANEL_STROKE = Color.argb(90, 255, 255, 255)
        private val COLOR_ACCENT = Color.argb(255, 127, 219, 255)
        private val COLOR_TEXT = Color.argb(255, 232, 234, 240)
        private val COLOR_SUBTLE = Color.argb(255, 176, 182, 194)
        private val COLOR_CROSSHAIR = Color.argb(230, 102, 224, 255)

        /** 页签按钮底色(POC §3-5 亮底深字;选中更亮区分当前页)。 */
        private val TAB_IDLE_BG = Color.argb(255, 230, 230, 230)
        private val TAB_SELECTED_BG = Color.argb(255, 255, 255, 255)
    }
}
