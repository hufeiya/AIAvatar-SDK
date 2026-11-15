package com.neethu.aiavatar_xr

/**
 * 上下文页 / ctx 冒烟族的行文本构造正本(分片1,纯 JVM 零 Android 依赖,
 * [XrContextRowsTest] 锁定):数据以**基本形态**进(id/消息数/role/content),
 * Room DAO 实体 → 基本形态的映射在宿主侧(XrCompanionHost,IO 线程读),本类
 * 不触碰 Room/Android——单测直打。列表行、历史行与 `<n|id>` 目标解析三件事
 * 收口于此,UiPanelContextPage(手指操作)与 XrPanelCtxCmd 冒烟(adb 驱动)
 * 共用一份口径。
 */
object XrContextRows {

    /** 上下文 id 显示前缀长度(UUID 全串太长,行内只示前 8 位+省略号)。 */
    const val ID_PREFIX_CHARS = 8

    /** ctx view 历史行内容截断上限(像素级折行归绘制侧,这里是行文本长度防线)。 */
    const val HISTORY_MAX_CHARS = 60

    /** ctx view 的默认条数(`ctx view` 不带参 / 页面「查看历史」按钮)。 */
    const val DEFAULT_VIEW_COUNT = 6

    /** ctx view 条数上限(防一次性把长历史整段刷进面板/日志)。 */
    const val MAX_VIEW_COUNT = 20

    /** 上下文列表行数据(宿主读 DAO 映射;[messages] = 该上下文消息行数)。 */
    data class CtxRow(val id: String, val messages: Int)

    /** 历史查看行数据(宿主读 DAO 映射;[role] = ChatRole.name(),损坏值如实透传)。 */
    data class HistoryItem(val role: String, val content: String)

    /** id 显示形态(超过 [ID_PREFIX_CHARS] 截前缀加省略号;短 id 原样)。 */
    fun idPrefix(id: String): String =
        if (id.length <= ID_PREFIX_CHARS) id else id.take(ID_PREFIX_CHARS) + "…"

    /**
     * 上下文列表行文本:`<序号>. <id 前缀>(N 条)` + 当前标记。
     * [index] = 1 起的列表序号(与 [resolveTarget] 的数字口径一致)。
     */
    fun listRow(index: Int, id: String, messages: Int, current: Boolean): String =
        "$index. ${idPrefix(id)}($messages 条)" + if (current) " ←当前" else ""

    /**
     * 历史查看行文本:`角色: 内容(截断)`。role 标签按 ChatRole.name() 惯例
     * 中文化(USER/AI/SYSTEM,其余原样);内容压平空白后按 [maxChars] 截断加
     * 省略号(消息内容可能带换行,面板行内不折行)。
     */
    fun historyLine(role: String, content: String, maxChars: Int = HISTORY_MAX_CHARS): String {
        val label = when (role.trim().uppercase()) {
            "USER" -> "用户"
            "ASSISTANT" -> "AI"
            "SYSTEM" -> "系统"
            else -> role.trim().ifBlank { "未知" }
        }
        val flat = content.replace(WHITESPACE, " ").trim()
        val body = if (flat.length > maxChars) flat.take(maxChars) + "…" else flat
        return "$label: ${body.ifBlank { "(空)" }}"
    }

    /**
     * `<n|id>` 目标解析(纯函数,ctx 冒烟 switch/delete 与页面共用):
     * 纯数字 = 列表序号(**1 起**,0/越界/空列表 = null);其余 = 完整 id 精确
     * 匹配(不做前缀猜测——显示用前缀,输入必须可精确对账)。null = 解析失败,
     * 调用方回错误 echo(token 不回显原文,经 echoSafe 脱敏)。
     */
    fun resolveTarget(token: String, idsInOrder: List<String>): String? {
        val t = token.trim()
        if (t.isEmpty()) return null
        val n = t.toIntOrNull()
        if (n != null) return idsInOrder.getOrNull(n - 1)
        return idsInOrder.firstOrNull { it == t }
    }

    private val WHITESPACE = Regex("\\s+")
}
