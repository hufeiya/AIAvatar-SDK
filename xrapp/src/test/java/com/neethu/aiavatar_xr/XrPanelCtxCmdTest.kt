package com.neethu.aiavatar_xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `panel ctx` 上下文冒烟族解析与回显锁(分片1,XrPanelCtxCmd.kt):list/new/
 * switch/delete/view 解析与数字-id 双写法、白名单外与缺参 Usage 回显、echoSafe
 * 脱敏(目标 token 不落明文)、回显构造器形态。纯 JVM 零 Android 依赖;与
 * PanelSmokeCmd 的委托路由对拍归 PanelSmokeCmdTest。
 */
class XrPanelCtxCmdTest {

    // ── 子命令解析 ───────────────────────────────────────────────────────────

    @Test
    fun `parse routes all five ctx subs`() {
        assertEquals(XrPanelCtxCmd.List, XrPanelCtxCmd.parse("list"))
        assertEquals(XrPanelCtxCmd.New, XrPanelCtxCmd.parse("new"))
        assertEquals(XrPanelCtxCmd.Switch("3"), XrPanelCtxCmd.parse("switch 3"))
        assertEquals(XrPanelCtxCmd.Delete("2"), XrPanelCtxCmd.parse("delete 2"))
        assertEquals(XrPanelCtxCmd.View(12), XrPanelCtxCmd.parse("view 12"))
    }

    @Test
    fun `parse accepts full ids with wrapping quotes and keeps case`() {
        val id = "0192fb0e-AbCd-4def-8abc-1234567890ab"
        assertEquals(XrPanelCtxCmd.Switch(id), XrPanelCtxCmd.parse("switch $id"))
        assertEquals("首尾成对引号剥离", XrPanelCtxCmd.Switch(id), XrPanelCtxCmd.parse("switch '$id'"))
        assertEquals(XrPanelCtxCmd.Delete(id), XrPanelCtxCmd.parse("delete \"$id\""))
        assertEquals("id 大小写敏感,不折小写", XrPanelCtxCmd.Switch("XrAbC"), XrPanelCtxCmd.parse("switch XrAbC"))
    }

    @Test
    fun `parse is case insensitive on sub and defaults view count`() {
        assertEquals(XrPanelCtxCmd.List, XrPanelCtxCmd.parse("LIST"))
        assertEquals(XrPanelCtxCmd.New, XrPanelCtxCmd.parse("New"))
        assertEquals(
            "不带参 view = 默认条数",
            XrPanelCtxCmd.View(XrContextRows.DEFAULT_VIEW_COUNT),
            XrPanelCtxCmd.parse("view"))
    }

    @Test
    fun `parse rejects blank unknown subs and missing args`() {
        assertIsUsage(XrPanelCtxCmd.parse(""))
        assertIsUsage(XrPanelCtxCmd.parse("   "))
        assertIsUsage(XrPanelCtxCmd.parse("bogus"))
        assertIsUsage(XrPanelCtxCmd.parse("list extra"))
        assertIsUsage(XrPanelCtxCmd.parse("new x"))
        assertIsUsage("switch 缺 <n|id>", XrPanelCtxCmd.parse("switch"))
        assertIsUsage("delete 缺 <n|id>", XrPanelCtxCmd.parse("delete"))
        assertIsUsage("剥引号后为空仍算缺参", XrPanelCtxCmd.parse("switch ''"))
        assertIsUsage("view 非数字", XrPanelCtxCmd.parse("view abc"))
        assertIsUsage("view 条数下界", XrPanelCtxCmd.parse("view 0"))
        assertIsUsage("view 条数上界", XrPanelCtxCmd.parse("view ${XrContextRows.MAX_VIEW_COUNT + 1}"))
    }

    @Test
    fun `usage echoes never carry raw token tails that may hold pasted secrets`() {
        val secretLike = "sk-abc123def456ghi789jkl"
        val cases = listOf(
            "bogus $secretLike",   // 未知子命令携带余段
            "view $secretLike",    // view 非数字
        )
        for (arg in cases) {
            val cmd = XrPanelCtxCmd.parse(arg)
            assertTrue("期望 Usage,实得 $cmd", cmd is XrPanelCtxCmd.Usage)
            val message = (cmd as XrPanelCtxCmd.Usage).message
            assertTrue("用法错误回显不得携带余段明文,实得: $message", !message.contains(secretLike))
        }
    }

    @Test
    fun `op names match the grammar tokens`() {
        assertEquals("list", XrPanelCtxCmd.List.op)
        assertEquals("new", XrPanelCtxCmd.New.op)
        assertEquals("switch", XrPanelCtxCmd.Switch("1").op)
        assertEquals("delete", XrPanelCtxCmd.Delete("1").op)
        assertEquals("view", XrPanelCtxCmd.View(1).op)
        assertEquals("", XrPanelCtxCmd.Usage("x").op)
    }

    // ── 回显构造 ─────────────────────────────────────────────────────────────

    @Test
    fun `accepted echo announces async execution per sub`() {
        val echo = XrPanelCtxCmd.acceptedEcho(XrPanelCtxCmd.Switch("2").op)
        assertTrue(echo.contains("ctx switch"))
        assertTrue(echo.contains("已接受"))
        assertTrue(echo.contains("异步执行"))
        assertEquals("ctx list: 已接受(异步执行,结果随下一条 XR_CMD 日志/state lastNotice 回显)",
            XrPanelCtxCmd.acceptedEcho("list"))
    }

    @Test
    fun `list echo joins rows and covers the empty case`() {
        val echo = XrPanelCtxCmd.listEcho(listOf("1. xr_default(3 条) ←当前", "2. abcdef01…(0 条)"))
        assertTrue(echo.contains("ctx list: 共 2 个"))
        assertTrue(echo.contains("1. xr_default(3 条) ←当前"))
        assertTrue(echo.contains("2. abcdef01…(0 条)"))
        val empty = XrPanelCtxCmd.listEcho(emptyList())
        assertTrue(empty.contains("暂无上下文"))
        assertFalse(empty.contains("\n"))
    }

    @Test
    fun `view echo carries context prefix and joined lines`() {
        val echo = XrPanelCtxCmd.viewEcho(listOf("用户: 你好", "AI: 你好呀"), "xr_default")
        assertTrue(echo.contains("当前上下文 xr_defau… 最近 2 条"))
        assertTrue(echo.contains("用户: 你好"))
        assertTrue(echo.contains("AI: 你好呀"))
        val empty = XrPanelCtxCmd.viewEcho(emptyList(), "0192fb0e-abcd-4def-8abc-1234567890ab")
        assertTrue("空历史带 id 前缀", empty.contains("0192fb0e…"))
        assertTrue(empty.contains("暂无历史消息"))
    }

    @Test
    fun `target not found echo masks the token and states the grammar`() {
        val echo = XrPanelCtxCmd.targetNotFoundEcho("switch", "sk-abc123def456ghi789jkl", 3)
        assertTrue("形似密钥的 token 只报长度不回显,实得: $echo", !echo.contains("sk-abc"))
        assertTrue(echo.contains("1..3"))
        val plain = XrPanelCtxCmd.targetNotFoundEcho("delete", "no-such-id", 2)
        assertTrue("短 token 原样回显(非密钥形态,排障保留)", plain.contains("no-such-id"))
        assertTrue(plain.contains("完整上下文 id"))
    }

    // ── 与 PanelSmokeCmd 委托/正本的同源对拍 ──────────────────────────────────

    @Test
    fun `usage text is referenced by PanelSmokeCmd usage verbatim`() {
        assertTrue("PanelSmokeCmd.USAGE 末段原样引用本类正本", PanelSmokeCmd.USAGE.contains(XrPanelCtxCmd.USAGE))
        for (sub in XrPanelCtxCmd.SUBS) {
            assertTrue("用法文案覆盖 ctx 子命令 $sub", XrPanelCtxCmd.USAGE.contains(sub))
        }
    }

    private fun assertIsUsage(cmd: XrPanelCtxCmd) =
        assertTrue("期望 Usage,实得 $cmd", cmd is XrPanelCtxCmd.Usage)

    private fun assertIsUsage(msg: String, cmd: XrPanelCtxCmd) =
        assertTrue(msg + "(期望 Usage,实得 $cmd)", cmd is XrPanelCtxCmd.Usage)
}
