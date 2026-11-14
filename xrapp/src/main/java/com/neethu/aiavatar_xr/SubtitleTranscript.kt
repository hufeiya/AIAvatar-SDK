package com.neethu.aiavatar_xr

/**
 * 字幕/聊天面板的纯 JVM 文本模型(无 Android 依赖,单测覆盖):
 * 会话事件(用户 ASR 文本 / TTS 句 / 系统提示)→ 带说话人标识的行序列,旧行按
 * [Config.maxLines] 滚出;[version] 单调递增,Canvas 绘制侧据此跳过无变化重画
 * ——XR_KHR_android_surface_swapchain 的 Surface 只在文本变化时写入(spec:会话
 * 非 VISIBLE/FOCUSED 写入行为未定义,写入频率压到最低)。
 *
 * 线程:全部方法 synchronized(事件源在主线程,绘制侧在专线程读,防撕裂)。
 * 空白文本忽略、连续同说话人同文本去重(事件重放不产生重复行)、超长文本截断
 * (内存上限;像素级省略号由绘制侧 TextUtils.ellipsize 处理)。
 */
class SubtitleTranscript(private val cfg: Config = Config()) {

    enum class Speaker { USER, ASSISTANT, SYSTEM }

    data class Line(val speaker: Speaker, val text: String)

    /**
     * @property maxLines 面板保留的最大行数(旧行滚出)
     * @property maxTextChars 单行文本字符上限(超长截断加省略号;内存防线,
     *   视觉截断归绘制侧)
     */
    data class Config(val maxLines: Int = 4, val maxTextChars: Int = 600) {
        init {
            require(maxLines in 1..12) { "maxLines 越界: $maxLines" }
            require(maxTextChars in 20..4000) { "maxTextChars 越界: $maxTextChars" }
        }

        companion object {
            val DEFAULT = Config()
        }
    }

    private val lines = ArrayDeque<Line>()
    private var status: String? = null
    private var versionCounter = 0L

    fun addUser(text: String) = add(Speaker.USER, text)

    fun addAssistant(text: String) = add(Speaker.ASSISTANT, text)

    fun addSystem(text: String) = add(Speaker.SYSTEM, text)

    /**
     * 非历史性状态行(聆听中/识别中/…),绘制为面板顶部独立一行;null 隐藏。
     * 与 [lines] 分离:状态翻动不滚走会话历史。
     */
    fun setStatus(text: String?) {
        synchronized(this) {
            val t = text?.trim()?.takeIf { it.isNotEmpty() }
            if (t == status) return
            status = t
            versionCounter++
        }
    }

    fun lines(): List<Line> = synchronized(this) { lines.toList() }

    fun status(): String? = synchronized(this) { status }

    /** 单调递增;绘制侧 version 未变则跳过重画。 */
    fun version(): Long = synchronized(this) { versionCounter }

    /** 清空历史与状态(面板重建/会话重置)。 */
    fun clear() {
        synchronized(this) {
            lines.clear()
            status = null
            versionCounter++
        }
    }

    private fun add(speaker: Speaker, text: String) {
        synchronized(this) {
            val t = text.trim()
            if (t.isEmpty()) return
            if (t.length > cfg.maxTextChars) {
                addCapped(speaker, t.take(cfg.maxTextChars) + "…")
            } else {
                addCapped(speaker, t)
            }
        }
    }

    private fun addCapped(speaker: Speaker, capped: String) {
        val last = lines.lastOrNull()
        // 事件重放/重复推送:连续同说话人同文本去重(不滚走旧行、不重画)
        if (last?.speaker == speaker && last.text == capped) return
        lines.addLast(Line(speaker, capped))
        while (lines.size > cfg.maxLines) lines.removeFirst()
        versionCounter++
    }
}
