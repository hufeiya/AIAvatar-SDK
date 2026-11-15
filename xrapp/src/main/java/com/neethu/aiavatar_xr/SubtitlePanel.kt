package com.neethu.aiavatar_xr

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.HandlerThread
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.view.Surface

/**
 * 字幕/聊天面板渲染(docs/xr-openxr-feasibility.md §6 P2 表;XR_KHR_android_surface_
 * swapchain):把会话文本用 Canvas 画进 **runtime 创建**的 Android Surface
 * (经 OpenXrHost.SubtitleListener 主线程回调到达),C++(avatar-xr
 * xr_subtitle.cpp)把它作为 XrCompositionLayerQuad 提交合成。
 *
 * 职责与纪律:
 * - Surface 到达前文本先进纯 JVM 模型 [SubtitleTranscript](单测覆盖),到达即
 *   整版补画——装配时序(大脑先于 XR 会话)不丢第一句;
 * - 绘制在专用 HandlerThread 串行执行,**只在文本变化(version)时 lockCanvas
 *   重画**:写入频率压到最低,规避 spec「会话非 VISIBLE/FOCUSED 写 Surface 未
 *   定义」的连续帧风险(单次低频写入的运行时行为 PICO 侧待真机核,followUps);
 * - [quiesce] 供 OpenXrHost.stop() teardown 前同步调用(spec:STOPPING 前必须停
 *   写 Surface)——返回后不再有任何 lockCanvas 写入;
 * - lockCanvas 失败/Surface 已废弃:loudly 落日志并降级(面板停更,渲染主链路
 *   照常,与 avatar-xr 侧 [XR-SUBTITLE] 纪律一致)。
 *
 * 像素/物理配对:DEFAULT_SURFACE 1024×320(宽高比 3.2)与 avatar-xr
 * XrSubtitleQuadPose.Config.DEFAULT 0.8×0.25 m(宽高比 3.2)同比例,防层拉伸。
 * lockCanvas 实际尺寸与请求不符时按实际尺寸自适应布局并打日志(PICO 尺寸/DPI
 * 行为待真机核,见 wave followUps)。
 */
class SubtitlePanel(private val log: (String) -> Unit) {

    private val transcript = SubtitleTranscript()

    @Volatile private var surface: Surface? = null

    /** Surface 实际像素尺寸(lockCanvas 返回值;请求尺寸不同时记录差异)。 */
    @Volatile private var surfaceSize: Pair<Int, Int> =
        Pair(DEFAULT_SURFACE_WIDTH, DEFAULT_SURFACE_HEIGHT)

    @Volatile private var quiesced = false
    private var lastDrawnVersion = -1L

    private val drawThread = HandlerThread("AvatarXR-Subtitle").apply { start() }
    private val drawHandler = Handler(drawThread.looper)

    // ── 绘制资源(仅 draw 线程触达,无同步需求)────────────────────────────────
    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = PANEL_BG
        style = Paint.Style.FILL
    }
    private val panelStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = PANEL_STROKE
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val statusPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.ITALIC)
        color = STATUS_COLOR
    }
    private val panelRect = RectF()

    // ── 内容入口(XrBrainHost 会话钩子调;任意线程安全)────────────────────────

    /** 用户侧文本(ASR 识别成功 / XR_CMD send_chat)。 */
    fun onUserUtterance(text: String) {
        transcript.addUser(text)
        postDraw()
    }

    /** 虚拟人侧文本(TTS 句开始播,AvatarEvent.SentenceStarted)。 */
    fun onAssistantSentence(text: String) {
        transcript.addAssistant(text)
        postDraw()
    }

    /** 系统提示(回合失败等;不入会话历史语义,面板内以 SYSTEM 色显示)。 */
    fun onSystem(text: String) {
        transcript.addSystem(text)
        postDraw()
    }

    /** 瞬时状态行(聆听中/识别中/…),null 隐藏;不滚走会话历史。 */
    fun setStatus(text: String?) {
        transcript.setStatus(text)
        postDraw()
    }

    /**
     * 清空显示面(评审#9,新增公开方法——原公开面无 reset):委托
     * [SubtitleTranscript.clear](清历史行与状态行,version++ 单调递增)并触发
     * 重画。上下文切换/删除成功后由 XrBrainHost 调用:历史都在各自 Room 行里,
     * 显示面不清会把旧上下文的对话串写进新上下文的显示面。
     */
    fun reset() {
        transcript.clear()
        postDraw()
    }

    // ── Surface 生命周期(OpenXrHost.SubtitleListener 主线程回调)────────────────

    fun onSubtitleSurface(surface: Surface, width: Int, height: Int) {
        this.surface = surface
        surfaceSize = Pair(width, height)
        log("SUBTITLE-PANEL: Surface 已接 ${width}x$height,补画当前文本 " +
            "(${transcript.lines().size} 行,status=${transcript.status() ?: "无"})")
        // 强制整版:装配时序晚于首批文本,补画不丢第一句
        postDraw(force = true)
    }

    /**
     * teardown 前停写(OpenXrHost.stop() 主线程同步调用):清队列 + 退绘线并
     * 有界 join——返回后不再有 lockCanvas 写入(spec STOPPING 约束)。
     */
    fun quiesce() {
        if (quiesced) return
        quiesced = true
        drawHandler.removeCallbacksAndMessages(null)
        drawThread.quitSafely()
        try {
            drawThread.join(500)
            if (drawThread.isAlive) {
                Log.w(TAG, "SUBTITLE-PANEL: 绘制线程 500ms 未退出(写入窗口收窄,继续 teardown)")
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** 彻底释放(quiesce 之后调;Surface 引用清空,模型保留供重启复用)。 */
    fun release() {
        quiesce()
        surface = null
    }

    /** state 快照一行(XR_CMD state;主线程调用)。 */
    fun describe(): String {
        val s = surfaceSize
        return "on surface=${s.first}×${s.second} " +
            "lines=${transcript.lines().size}/${SubtitleTranscript.Config.DEFAULT.maxLines} " +
            "status=${transcript.status() ?: "无"}" +
            if (quiesced) " quiesced" else ""
    }

    // ── 绘制(仅 draw 线程)──────────────────────────────────────────────────────

    private fun postDraw(force: Boolean = false) {
        if (quiesced) return
        drawHandler.post {
            try {
                drawOnce(force)
            } catch (t: Throwable) {
                Log.w(TAG, "SUBTITLE-PANEL: 绘制失败: ${t.message}")
            }
        }
    }

    private fun drawOnce(force: Boolean) {
        val s = surface ?: return
        val version = transcript.version()
        if (!force && version == lastDrawnVersion) return
        val canvas: Canvas? = try {
            s.lockCanvas(null)
        } catch (t: Throwable) {
            Log.w(TAG, "SUBTITLE-PANEL: lockCanvas 失败(${t.message}),面板停更")
            surface = null
            null
        }
        if (canvas == null) return
        try {
            render(canvas)
            lastDrawnVersion = version
        } finally {
            try {
                s.unlockCanvasAndPost(canvas)
            } catch (t: Throwable) {
                Log.w(TAG, "SUBTITLE-PANEL: unlockCanvasAndPost 失败(${t.message})")
            }
        }
    }

    private fun render(canvas: Canvas) {
        val w = canvas.width
        val h = canvas.height
        if (w != surfaceSize.first || h != surfaceSize.second) {
            Log.i(TAG, "SUBTITLE-PANEL: Surface 实际尺寸 ${w}x$h 与请求 " +
                "${surfaceSize.first}x${surfaceSize.second} 不符,按实际尺寸自适应布局" +
                "(PICO 尺寸/DPI 行为待真机核)")
            surfaceSize = Pair(w, h)
        }
        val margin = 8f
        panelRect.set(margin, margin, w - margin, h - margin)
        // lockCanvas 不清屏:半透明底色会与上一帧叠加迅速变回不透明,必须先清透
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        canvas.drawRoundRect(panelRect, 24f, 24f, panelPaint)
        canvas.drawRoundRect(panelRect, 24f, 24f, panelStroke)

        val pad = 20f
        val innerW = (w - pad * 2).toInt()
        val status = transcript.status()
        val lines = transcript.lines()

        // 字号按内容行数自适应:基线 9 行档,超行缩号(下限 22px),省行不缩
        val statusRows = if (status != null) 1 else 0
        val fontSize = (h / 9f).coerceIn(22f, 46f)
        val lineH = fontSize * 1.3f
        val statusFont = fontSize * 0.8f
        val statusH = if (statusRows > 0) statusFont * 1.2f else 0f
        val usableTop = margin + pad
        val usableH = h - (margin + pad) * 2 - statusH
        val rowsBudget = (usableH / lineH).toInt().coerceAtLeast(1)

        // 从最新行向前收直到预算耗尽(整条消息丢弃,不画半截)
        val wrapped = ArrayList<Row>()
        var used = 0
        for (i in lines.indices.reversed()) {
            val rows = wrapLine(lines[i], textPaint.apply { textSize = fontSize }, innerW)
            if (used + rows.size > rowsBudget && wrapped.isNotEmpty()) break
            wrapped.add(0, Row(lines[i].speaker, rows))
            used += rows.size
        }

        // 画:状态行置顶,消息行顺序在余下区域
        var y = usableTop
        if (status != null) {
            statusPaint.textSize = statusFont
            val ellipsized = TextUtils.ellipsize(status, statusPaint, innerW.toFloat(),
                TextUtils.TruncateAt.END).toString()
            canvas.drawText(ellipsized, pad, y + statusFont, statusPaint)
            y += statusH
        }
        for (r in wrapped) {
            textPaint.color = colorFor(r.speaker)
            textPaint.textSize = fontSize
            for (rowText in r.rows) {
                canvas.drawText(rowText, pad, y + fontSize, textPaint)
                y += lineH
            }
        }
    }

    /** 一条消息 → 最多 2 个可视行(首行带说话人前缀;超宽按字数中点折行,次行仍超宽 ellipsize)。 */
    private fun wrapLine(line: SubtitleTranscript.Line, paint: TextPaint, innerW: Int): List<String> {
        val prefix = prefixFor(line.speaker)
        val full = prefix + line.text
        if (paint.measureText(full) <= innerW) return listOf(full)
        // 逐字累计宽度找 ≤innerW 的最大前缀(软件 Canvas measureText 稳定可用)
        val breakAt = maxPrefix(full, paint, innerW)
        if (breakAt >= full.length) return listOf(full)
        val row1 = full.substring(0, breakAt)
        val row2 = full.substring(breakAt)
        val e2 = TextUtils.ellipsize(row2, paint, innerW.toFloat(),
            TextUtils.TruncateAt.END).toString()
        return listOf(row1, e2)
    }

    private fun maxPrefix(s: String, paint: TextPaint, maxWidth: Int): Int {
        var lo = 0
        var hi = s.length
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (paint.measureText(s, 0, mid) <= maxWidth) lo = mid else hi = mid - 1
        }
        return lo
    }

    private data class Row(val speaker: SubtitleTranscript.Speaker, val rows: List<String>)

    private fun colorFor(s: SubtitleTranscript.Speaker): Int = when (s) {
        SubtitleTranscript.Speaker.USER -> USER_COLOR
        SubtitleTranscript.Speaker.ASSISTANT -> ASSISTANT_COLOR
        SubtitleTranscript.Speaker.SYSTEM -> SYSTEM_COLOR
    }

    private fun prefixFor(s: SubtitleTranscript.Speaker): String = when (s) {
        SubtitleTranscript.Speaker.USER -> "我:"
        SubtitleTranscript.Speaker.ASSISTANT -> "AI:"
        SubtitleTranscript.Speaker.SYSTEM -> "·"
    }

    companion object {
        private const val TAG = "AvatarXR"

        /**
         * 请求的 Surface 像素尺寸(desiredSurfaceSize 装配缝返回值;宽高比 3.2 与
         * avatar-xr XrSubtitleQuadPose.Config.DEFAULT 0.8×0.25 m 同比例防拉伸)。
         * 1024px 宽 @0.8m ≈ 3.2 px/mm,0.8m 处字号 35px ≈ 0.8° 视角,可读。
         */
        const val DEFAULT_SURFACE_WIDTH = 1024
        const val DEFAULT_SURFACE_HEIGHT = 320

        private val PANEL_BG = Color.argb(96, 16, 20, 24)      // ~38% 半透明深蓝黑(用户反馈 85% 挡人物,2026-11-12)
        private val PANEL_STROKE = Color.argb(64, 255, 255, 255)
        private val USER_COLOR = Color.argb(255, 127, 219, 255)     // 浅青
        private val ASSISTANT_COLOR = Color.argb(255, 242, 242, 242) // 近白
        private val SYSTEM_COLOR = Color.argb(255, 255, 200, 87)     // 琥珀
        private val STATUS_COLOR = Color.argb(255, 255, 209, 102)    // 琥珀亮
    }
}
