package com.neethu.aiavatar_xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 上下文行文本构造正本锁(分片1,XrContextRows.kt):列表行(序号/id 前缀/
 * 消息数/当前标记)、历史查看行(role 中文化+内容截断)与 `<n|id>` 目标解析。
 * 纯 JVM 零 Android 依赖——UiPanelContextPage(手指)与 ctx 冒烟(adb)共用
 * 这份口径,口径漂移这里先红。
 */
class XrContextRowsTest {

    // ── 列表行 ───────────────────────────────────────────────────────────────

    @Test
    fun `list row renders index prefix count and current marker`() {
        assertEquals(
            "1. xr_defau…(12 条) ←当前",
            XrContextRows.listRow(1, "xr_default", 12, current = true))
        assertEquals(
            "2. 0192fb0e…(0 条)",
            XrContextRows.listRow(2, "0192fb0e-abcd-4def-8abc-1234567890ab", 0, current = false))
    }

    @Test
    fun `id prefix keeps short ids and truncates long ones`() {
        assertEquals("ab", XrContextRows.idPrefix("ab"))
        assertEquals(
            "恰 8 位原样",
            "12345678",
            XrContextRows.idPrefix("12345678"))
        assertEquals("12345678…", XrContextRows.idPrefix("123456789"))
        assertEquals(
            "uuid 前缀长度恒定",
            XrContextRows.ID_PREFIX_CHARS + 1,
            XrContextRows.idPrefix("0192fb0e-abcd-4def-8abc-1234567890ab").length)
    }

    // ── 历史查看行 ───────────────────────────────────────────────────────────

    @Test
    fun `history line maps chat roles to chinese labels`() {
        assertEquals("用户: 你好", XrContextRows.historyLine("USER", "你好"))
        assertEquals("AI: 我好", XrContextRows.historyLine("ASSISTANT", "我好"))
        assertEquals("系统: 重置", XrContextRows.historyLine("SYSTEM", "重置"))
        assertEquals("tool: x", XrContextRows.historyLine("tool", "x"))
        assertEquals("未知: (空)", XrContextRows.historyLine("", "  "))
    }

    @Test
    fun `history line flattens whitespace and truncates with ellipsis`() {
        // 换行/连续空白压平(面板行内不折行)
        assertEquals(
            "用户: a b c",
            XrContextRows.historyLine("USER", "a\n  b\tc"))
        // 截断 = maxChars + 省略号
        val long = "x".repeat(100)
        val line = XrContextRows.historyLine("USER", long, maxChars = 10)
        assertEquals("用户: " + "x".repeat(10) + "…", line)
        // 恰在限内不截断
        assertEquals(
            "恰等长原样",
            "用户: " + "x".repeat(10),
            XrContextRows.historyLine("USER", "x".repeat(10), maxChars = 10))
    }

    // ── `<n|id>` 目标解析 ────────────────────────────────────────────────────

    @Test
    fun `resolve target maps digits to one based ordinal and ids exactly`() {
        val ids = listOf("a", "b", "c")
        assertEquals("数字 = 1 起序号", "a", XrContextRows.resolveTarget("1", ids))
        assertEquals("c", XrContextRows.resolveTarget("3", ids))
        assertEquals("非数字 = 完整 id 精确匹配", "b", XrContextRows.resolveTarget("b", ids))
        // 容错:token 两侧空白被剥
        assertEquals("空白容错后仍按序号取行", "b", XrContextRows.resolveTarget(" 2 ", ids))
    }

    @Test
    fun `resolve target rejects zero out of range unknown and blank`() {
        val ids = listOf("a", "b")
        assertNull("0 无对应序号(1 起)", XrContextRows.resolveTarget("0", ids))
        assertNull("负数同样无对应", XrContextRows.resolveTarget("-1", ids))
        assertNull("越界", XrContextRows.resolveTarget("3", ids))
        assertNull("未知 id 不猜前缀", XrContextRows.resolveTarget("zz", ids))
        assertNull("id 只做精确匹配,前缀不算", XrContextRows.resolveTarget("0192fb0e", ids))
        assertNull("空 token", XrContextRows.resolveTarget("", ids))
        assertNull("空列表", XrContextRows.resolveTarget("1", emptyList()))
    }

    @Test
    fun `constants stay in sync with the smoke grammar`() {
        // view 默认/上限在 1..MAX 区间内自洽
        assertTrue(XrContextRows.DEFAULT_VIEW_COUNT in 1..XrContextRows.MAX_VIEW_COUNT)
        assertTrue(XrContextRows.MAX_VIEW_COUNT >= 1)
        assertTrue(XrContextRows.ID_PREFIX_CHARS >= 1)
        assertTrue(XrContextRows.HISTORY_MAX_CHARS >= 1)
    }
}
