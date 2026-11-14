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
import android.text.InputType
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import com.neethu.avatarxr.OpenXrHost
import com.neethu.avatarxr.XrSubtitleQuadPose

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
 * UI 面板 POC(阶段0,docs/xr-app-feature-port-plan.md §5.1):Android View 树
 * 离屏渲染进 runtime Surface(经 [OpenXrHost.UiPanelListener] 装配缝 →
 * xr_panel.cpp 第二个 XrCompositionLayerQuad),验证「quad + Android Surface」
 * 路线能否承载可交互设置页。POC 过关标准对应(§5.1):按钮/滚动/滑杆/文本框/
 * 中文/焦点全在这一页上;系统输入法可达性做成显式实验(面板 View 不在窗口上,
 * showSoftInput 预期失败——结果如实打日志,系统键盘不弹=预期内,内置键盘兜底)。
 *
 * 纪律(与 SubtitlePanel 同源,差异处注明):
 * - View 创建/measure/layout/dispatchTouchEvent/draw 全在**主线程**(View 非线程
 *   安全;lockCanvas 与字幕一样线程无关);
 * - 变化驱动绘制:输入/文本/滑杆/滚动/焦点/hover(量化去抖)才重画,光标焦点
 *   期 500ms 心跳;关闭态(desired=false)停写,不向不显示的层继续写内容;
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
    private var scroller: ScrollView? = null
    private val editors = ArrayList<EditText>()
    private var activeEditor: EditText? = null
    private var hoverX = -1f
    private var hoverY = -1f
    private var buttonClicks = 0
    private var imeAttempts = 0
    private var imeLastResult: String = "-"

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
        clearEditorFocus()
        log("UI-PANEL: 已关闭(desired=false,层停挂,资源保留)")
    }

    fun toggleOpen() {
        if (isOpen) close() else open()
    }

    /** state 快照一行(XR_CMD panel state)。 */
    fun describe(): String {
        val p = placement
        return "open=$isOpen surface=${surfaceSize.first}×${surfaceSize.second} " +
            "draws=$drawCostSummary placement=" + (p?.let {
                "(%.2f,%.2f,%.2f)m".format(it.px, it.py, it.pz)
            } ?: "未布置") +
            " clicks=$buttonClicks ime[$imeLastResult] " +
            "editor=" + (activeEditor?.text?.toString()?.take(12) ?: "-") +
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

    /** 摇杆滚动(像素/事件;正=内容上移)。 */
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
                layoutTree()
            }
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

    // ── View 树(主线程)───────────────────────────────────────────────────────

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

        // 头部:标题 + 状态
        content.addView(text("面板 POC — 触控/输入法/焦点验证", 34f, COLOR_ACCENT, bold = true))
        val status = TextView(themed)
        content.addView(status)

        // 滚动区(内容超高,强制验证滚动;不拦截子控件拖动——滑杆/编辑框拖动
        // 不被抢,滚动走摇杆 dispatchScroll)
        val sv = PanelScroll(themed)
        val list = LinearLayout(themed).apply { orientation = LinearLayout.VERTICAL }
        sv.addView(list, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(sv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        scroller = sv

        list.addView(row { btn, echo ->
            btn.text = "按钮 A(点我)"
            btn.clickWhenDetached {
                buttonClicks++
                echo.text = "已点 $buttonClicks 次"
                markDirty()
            }
            echo.text = "已点 0 次"
        })

        // 滚动兜底按钮(摇杆链路未通时,扳机点击即可验证滚动与全面板可达)
        val scrollLine = LinearLayout(themed).apply { orientation = LinearLayout.HORIZONTAL }
        fun scrollBtn(label: String, dy: Int) {
            scrollLine.addView(Button(themed).apply {
                text = label
                textSize = 26f
                lightStyle()
                clickWhenDetached {
                    scroller?.scrollBy(0, dy)
                    markDirty()
                }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        scrollBtn("▲ 上滚", -220)
        scrollBtn("▼ 下滚", 220)
        list.addView(scrollLine, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val seekEcho = text("", 28f, COLOR_TEXT)
        list.addView(seekEcho)
        val seek = SeekBar(themed)
        seek.max = 100
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, value: Int, fromUser: Boolean) {
                seekEcho.text = "滑杆: $value / 100${if (fromUser) "(射线)" else ""}"
                markDirty()
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
        seekEcho.text = "滑杆: 0 / 100"
        list.addView(seek, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(0, 16, 0, 8)
        })

        val switchEcho = text("开关: 关", 28f, COLOR_TEXT)
        list.addView(switchEcho)
        val sw = Switch(themed)
        sw.text = "测试开关"
        sw.textSize = 28f
        sw.setOnCheckedChangeListener { _, checked ->
            switchEcho.text = "开关: ${if (checked) "开" else "关"}"
            markDirty()
        }
        // Switch 的勾选也走 performClick(分离视图 post 队列永不跑)→ 同款补直调
        sw.clickWhenDetached { }
        list.addView(sw)

        // 文本框 ×2:普通(IME 实验)+ 密码(遮罩验证)
        val name = makeEditor("点我 → 系统输入法实验(不弹=预期内,用下方键盘)")
        val pass = makeEditor("密码框(遮罩)").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            transformationMethod = PasswordTransformationMethod.getInstance()
        }
        list.addView(name)
        list.addView(pass)

        // 中文内容(可读性)+ 超高 filler(强制滚动)
        list.addView(text(
            "中文可读性检验:虚拟人站在你面前,呼吸与眨眼仍在继续。这一段用于佩戴态" +
                "检验字号、行距与对比度;滑杆与开关的回显在上方。继续摇杆下滚。",
            28f, COLOR_TEXT))
        list.addView(View(themed), LinearLayout.LayoutParams(1, 360))

        // 内置键盘兜底(系统 IME 不弹时的输入路径;§5.1 备用方案)
        content.addView(buildKeyboard(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root = r
    }

    /**
     * 分离视图的点击接线。⚠未 attach 的 View,`performClick` 内部的 View.post
     * 落在 HandlerActionQueue,attach 前永不执行 → onClick 永不触发(2026-11-14
     * 第三轮真机「按钮变色但无计数/▲▼ 无反应」根因;SeekBar 不经 post 所以能拖)。
     * UP 时直接调 performClick()(公开 API)补上;返回 false 让原生按压态照常,
     * 原生 post 的那份永不执行,不会双击。
     */
    private fun View.clickWhenDetached(onClick: () -> Unit) {
        setOnClickListener { onClick() }
        setOnTouchListener { v, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_UP) v.performClick()
            false
        }
    }

    /** 按钮显式亮底深字(佩戴反馈:主题默认按钮在深面板上蓝黑难分)。 */
    private fun Button.lightStyle() {
        background = GradientDrawable().apply {
            setColor(0xFFE6E6E6.toInt())
            cornerRadius = 14f
        }
        setTextColor(0xFF161616.toInt())
    }

    private fun row(configure: (Button, TextView) -> Unit): View {
        val line = LinearLayout(themed).apply { orientation = LinearLayout.HORIZONTAL }
        val btn = Button(themed).apply { textSize = 28f; lightStyle() }
        val echo = text("", 28f, COLOR_TEXT).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 0, 0, 0)
        }
        line.addView(btn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        line.addView(echo, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        configure(btn, echo)
        return line
    }

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false): TextView =
        TextView(themed).apply {
            this.text = s
            textSize = size
            setTextColor(color)
            setPadding(0, 12, 0, 12)
            paint.isFakeBoldText = bold
        }

    private fun makeEditor(hint: String): EditText =
        EditText(themed).apply {
            textSize = 28f
            setSingleLine(true)
            this.hint = hint
            // 佩戴反馈(第七轮):主题把 EditText 文字染成 accent 蓝,深面板上难辨
            // → 显式亮底深字,与按钮同一套配色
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
                    imeAttempts++
                    // §5.1 核心实验:面板 View 不在窗口上,showSoftInput 预期失败;
                    // 系统键盘弹不弹以佩戴实测为准,这里如实记录调用结果
                    val imm = appContext.getSystemService(Context.INPUT_METHOD_SERVICE)
                        as InputMethodManager
                    val ok = try {
                        imm.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
                    } catch (t: Throwable) {
                        false
                    }
                    imeLastResult = "attempt#$imeAttempts ok=$ok attached=${v.isAttachedToWindow}"
                    log("POC-IME: $imeLastResult(系统键盘未弹=预期内,用面板键盘兜底)")
                }
                false  // 放行 EditText 自身触摸处理(光标定位)
            }
            setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) activeEditor = v as EditText
                if (!hasFocus && activeEditor === v) activeEditor = null
                if (hasFocus) ui.postDelayed(blinkTick, BLINK_PERIOD_MS)
                markDirty()
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    markDirty()
                }
            })
        }

    private fun clearEditorFocus() {
        activeEditor?.clearFocus()
        activeEditor = null
    }

    /** 内置键盘兜底:数字行 + 三行字母 + 功能键;写入当前焦点编辑器(无=第一个)。 */
    private fun buildKeyboard(): View {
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
            log("POC-IME: 面板键盘「完成」→ 清焦点")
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

        private val PANEL_BG = Color.argb(216, 16, 20, 26)
        private val PANEL_STROKE = Color.argb(90, 255, 255, 255)
        private val COLOR_ACCENT = Color.argb(255, 127, 219, 255)
        private val COLOR_TEXT = Color.argb(255, 232, 234, 240)
        private val COLOR_CROSSHAIR = Color.argb(230, 102, 224, 255)
    }
}
