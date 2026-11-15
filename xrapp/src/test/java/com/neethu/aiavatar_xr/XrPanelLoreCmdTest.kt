package com.neethu.aiavatar_xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `panel lore` 世界书冒烟族解析与回显锁(阶段3 分片5,XrPanelLoreCmd.kt):
 * list/global/bind/unbind/enable/delete/import/active 解析、`global null` 解绑
 * 写法、白名单外与缺参 Usage 回显、echoSafe 脱敏(自由文本片段不落明文)、
 * listRow 徽标/标记行、生效书面(activeLine/activeEcho)与写操作完成回显形态。
 * 纯 JVM 零 Android 依赖;与 PanelSmokeCmd 的委托路由对拍归 PanelSmokeCmdTest。
 * 库语义(优先级/开关/删除清引用/重启恢复)由既有 LorebookLibraryTest 覆盖,
 * 本测试不重造。
 */
class XrPanelLoreCmdTest {

    // ── 子命令解析 ───────────────────────────────────────────────────────────

    @Test
    fun `parse routes all seven lore subs`() {
        assertEquals(XrPanelLoreCmd.List, XrPanelLoreCmd.parse("list"))
        assertEquals(XrPanelLoreCmd.Global(2), XrPanelLoreCmd.parse("global 2"))
        assertEquals("不带卡名 = 当前激活卡(null 卡名)", XrPanelLoreCmd.Bind(1, null),
            XrPanelLoreCmd.parse("bind 1"))
        assertEquals("卡名 = 首个空白后的整段余行(可含空格)", XrPanelLoreCmd.Bind(1, "长卡名 两段"),
            XrPanelLoreCmd.parse("bind 1 长卡名 两段"))
        assertEquals(XrPanelLoreCmd.Enable(true), XrPanelLoreCmd.parse("enable on"))
        assertEquals(XrPanelLoreCmd.Enable(false), XrPanelLoreCmd.parse("enable off"))
        assertEquals(XrPanelLoreCmd.Delete(3), XrPanelLoreCmd.parse("delete 3"))
        assertEquals("文件名 = 整段余行原样透传", XrPanelLoreCmd.Import("世界 书.json"),
            XrPanelLoreCmd.parse("import 世界 书.json"))
        assertEquals(XrPanelLoreCmd.Active, XrPanelLoreCmd.parse("active"))
    }

    @Test
    fun `parse null literal clears global binding`() {
        assertEquals("null 解绑写法(清全局书)", XrPanelLoreCmd.Global(null),
            XrPanelLoreCmd.parse("global null"))
        assertEquals("null 字面量大小写不敏感", XrPanelLoreCmd.Global(null),
            XrPanelLoreCmd.parse("global NULL"))
        assertEquals("null 剥引号容错", XrPanelLoreCmd.Global(null),
            XrPanelLoreCmd.parse("global 'null'"))
        assertIsUsage("数字 0 不是 null 写法", XrPanelLoreCmd.parse("global 0"))
        assertIsUsage("负数不是 null 写法", XrPanelLoreCmd.parse("global -1"))
        assertIsUsage("非 null 自由文本拒绝", XrPanelLoreCmd.parse("global 不存在的写法"))
    }

    @Test
    fun `parse is case insensitive and strips wrapping quotes`() {
        assertEquals(XrPanelLoreCmd.List, XrPanelLoreCmd.parse("LIST"))
        assertEquals(XrPanelLoreCmd.Enable(false), XrPanelLoreCmd.parse("Enable OFF"))
        assertEquals(XrPanelLoreCmd.Active, XrPanelLoreCmd.parse("Active"))
        assertEquals(XrPanelLoreCmd.Global(2), XrPanelLoreCmd.parse("global '2'"))
        assertEquals(XrPanelLoreCmd.Delete(3), XrPanelLoreCmd.parse("delete \"3\""))
        assertEquals("卡名剥引号", XrPanelLoreCmd.Bind(1, "小美"),
            XrPanelLoreCmd.parse("bind 1 '小美'"))
        assertEquals("导入名剥引号", XrPanelLoreCmd.Import("a b.json"),
            XrPanelLoreCmd.parse("import \"a b.json\""))
    }

    @Test
    fun `parse rejects blank unknown subs and bad indexes`() {
        assertIsUsage(XrPanelLoreCmd.parse(""))
        assertIsUsage(XrPanelLoreCmd.parse("   "))
        assertIsUsage(XrPanelLoreCmd.parse("bogus"))
        assertIsUsage("list 不带余段", XrPanelLoreCmd.parse("list extra"))
        assertIsUsage("active 不带余段", XrPanelLoreCmd.parse("active x"))
        assertIsUsage("global 缺参", XrPanelLoreCmd.parse("global"))
        assertIsUsage("bind 缺序号", XrPanelLoreCmd.parse("bind"))
        assertIsUsage("序号非数字", XrPanelLoreCmd.parse("bind abc"))
        assertIsUsage("序号零", XrPanelLoreCmd.parse("delete 0"))
        assertIsUsage("序号负数", XrPanelLoreCmd.parse("delete -1"))
        assertIsUsage("enable 二值外拒绝", XrPanelLoreCmd.parse("enable 1"))
        assertIsUsage("enable 空值拒绝", XrPanelLoreCmd.parse("enable"))
        assertIsUsage("import 缺名", XrPanelLoreCmd.parse("import"))
        assertIsUsage("import 引号内空仍算缺名", XrPanelLoreCmd.parse("import ''"))
    }

    @Test
    fun `usage messages never carry raw tails that may hold pasted secrets`() {
        val secretLike = "sk-abc123def456ghi789jkl"
        for (arg in listOf("bogus $secretLike", "global $secretLike", "bind $secretLike",
                "enable $secretLike", "delete $secretLike")) {
            val cmd = XrPanelLoreCmd.parse(arg)
            assertTrue("期望 Usage,实得 $cmd", cmd is XrPanelLoreCmd.Usage)
            val message = (cmd as XrPanelLoreCmd.Usage).message
            assertTrue("用法错误回显不得携带余段明文,实得: $message", !message.contains(secretLike))
        }
    }

    @Test
    fun `op names match the grammar tokens`() {
        assertEquals("list", XrPanelLoreCmd.List.op)
        assertEquals("global", XrPanelLoreCmd.Global(1).op)
        assertEquals("global 清全局同 op", "global", XrPanelLoreCmd.Global(null).op)
        assertEquals("bind", XrPanelLoreCmd.Bind(1, null).op)
        assertEquals("unbind(页面专用命令对象)", "unbind", XrPanelLoreCmd.Unbind(null).op)
        assertEquals("enable", XrPanelLoreCmd.Enable(true).op)
        assertEquals("delete", XrPanelLoreCmd.Delete(1).op)
        assertEquals("import", XrPanelLoreCmd.Import("x.json").op)
        assertEquals("active", XrPanelLoreCmd.Active.op)
        assertEquals("", XrPanelLoreCmd.Usage("x").op)
    }

    @Test
    fun `unbind is a page only command outside the smoke whitelist`() {
        assertFalse("页面「解绑」按钮不经冒烟 parse(解绑写法=global null/换绑)",
            XrPanelLoreCmd.SUBS.contains("unbind"))
        assertIsUsage(XrPanelLoreCmd.parse("unbind"))
    }

    // ── 列表行(listRow 正本;世界书页共用)────────────────────────────────────

    @Test
    fun `list row shows entry count source badge and binding markers`() {
        val row = XrPanelLoreCmd.listRow(1, "worldbook_a.json", 12, "imported", true, false)
        assertEquals("1. worldbook_a.json(12 条,imported) ←全局", row)
        val bound = XrPanelLoreCmd.listRow(2, "卡内嵌书.json", 3, "embedded", false, true)
        assertEquals("2. 卡内嵌书.json(3 条,embedded) ←当前卡绑定", bound)
        val plain = XrPanelLoreCmd.listRow(3, "书C.json", 1, "imported", false, false)
        assertFalse("双标记缺席时不落任何标记", plain.contains("←"))
        assertEquals("3. 书C.json(1 条,imported)", plain)
    }

    @Test
    fun `list row truncates overlong file names`() {
        val longName = "这是一个非常非常非常非常非常非常非常非常长的书文件名(超上限).json"
        val row = XrPanelLoreCmd.listRow(1, longName, 1, "imported", false, false)
        val expect = longName.take(XrPanelLoreCmd.ROW_NAME_MAX_CHARS) + "…"
        assertTrue(row.contains(expect))
        assertFalse("不回显超长原名全文", row.contains(longName))
    }

    // ── 生效书面(injectionFor 口径;lore active 与世界书页共用)────────────────

    @Test
    fun `active line states the master switch gate first`() {
        val off = XrPanelLoreCmd.activeLine(
            XrPanelLoreCmd.ActiveInfo(false, "card_a.json", "书A.json", "书B.json", "书A.json", 3))
        assertTrue("总开关关闭 = 不注入,即便绑定/全局都在", off.contains("总开关关"))
        assertTrue(off.contains("不注入"))
    }

    @Test
    fun `active line reports card binding over global`() {
        val byCard = XrPanelLoreCmd.activeLine(
            XrPanelLoreCmd.ActiveInfo(true, "card_a.json", "书A.json", "书B.json", "书A.json", 3))
        assertTrue("生效书=卡绑定书(卡绑定>全局)", byCard.contains("生效书=书A.json"))
        assertTrue(byCard.contains("3 条"))
        assertTrue(byCard.contains("卡绑定>全局"))
        val byGlobal = XrPanelLoreCmd.activeLine(
            XrPanelLoreCmd.ActiveInfo(true, "card_a.json", null, "书B.json", "书B.json", 5))
        assertTrue("无卡绑定落全局书", byGlobal.contains("生效书=书B.json"))
        assertTrue(byGlobal.contains("来源=全局"))
    }

    @Test
    fun `active line covers the empty library case`() {
        val empty = XrPanelLoreCmd.activeLine(
            XrPanelLoreCmd.ActiveInfo(true, "card_a.json", null, null, null, 0))
        assertTrue(empty.contains("无生效书"))
    }

    @Test
    fun `active echo carries full context for cross checking`() {
        val echo = XrPanelLoreCmd.activeEcho(
            XrPanelLoreCmd.ActiveInfo(true, "card_a.json", "书A.json", "书B.json", "书A.json", 3))
        assertTrue(echo.contains("lore active: "))
        assertTrue(echo.contains("总开关=on"))
        assertTrue(echo.contains("卡绑定=书A.json"))
        assertTrue(echo.contains("全局=书B.json"))
        assertTrue(echo.contains("激活卡=card_a.json"))
    }

    @Test
    fun `active info derives source from bound file identity`() {
        val fromCard = XrPanelLoreCmd.ActiveInfo(true, "card_a.json", "书A.json", "书A.json", "书A.json", 2)
        assertTrue("绑定与全局同书时按 activeBookFor 取卡绑定臂", fromCard.effectiveFromCard)
        val fromGlobal = XrPanelLoreCmd.ActiveInfo(true, "card_a.json", "书A.json", "书B.json", "书B.json", 2)
        assertFalse(fromGlobal.effectiveFromCard)
    }

    // ── 回显构造 ─────────────────────────────────────────────────────────────

    @Test
    fun `accepted echo announces async execution per sub`() {
        val echo = XrPanelLoreCmd.acceptedEcho(XrPanelLoreCmd.Enable(false).op)
        assertTrue(echo.contains("lore enable"))
        assertTrue(echo.contains("已接受"))
        assertTrue(echo.contains("异步执行"))
        assertEquals("lore list: 已接受(异步执行,结果随下一条 XR_CMD 日志/state lastNotice 回显)",
            XrPanelLoreCmd.acceptedEcho("list"))
    }

    @Test
    fun `list echo joins rows and covers the empty case`() {
        val echo = XrPanelLoreCmd.listEcho(listOf("1. 书A.json(12 条,imported) ←全局"))
        assertTrue(echo.contains("lore list: 共 1 本"))
        assertTrue(echo.contains("1. 书A.json"))
        val empty = XrPanelLoreCmd.listEcho(emptyList())
        assertTrue(empty.contains("书库为空"))
        assertTrue("空态明示导入入口", empty.contains("lore import"))
        assertFalse(empty.contains("\n"))
    }

    @Test
    fun `target not found echo states the range without raw tokens`() {
        assertEquals(
            "lore global: 序号 5 越界(可用 1..2;先 lore list 对序)",
            XrPanelLoreCmd.targetNotFoundEcho("global", 5, 2),
        )
    }

    @Test
    fun `card not found echo masks the free text token`() {
        val echo = XrPanelLoreCmd.cardNotFoundEcho("sk-abc123def456ghi789jkl")
        assertFalse("卡名是自由文本,错误回显不落明文", echo.contains("sk-abc"))
        assertTrue(echo.contains("不在卡库"))
        assertTrue(echo.contains("char list"))
    }

    @Test
    fun `card required echo states both remedies`() {
        val echo = XrPanelLoreCmd.cardRequiredEcho()
        assertTrue(echo.contains("无激活卡"))
        assertTrue(echo.contains("char activate"))
        assertTrue(echo.contains("lore bind <n> <卡名>"))
    }

    // ── 写操作完成回显(hot apply 后缀与各写入口一一对应)───────────────────────

    @Test
    fun `hot apply suffix distinguishes live session from persist only`() {
        val applied = XrPanelLoreCmd.hotApplySuffix(true)
        val persisted = XrPanelLoreCmd.hotApplySuffix(false)
        assertTrue("有会话 = applyTo 直写", applied.contains("会话已热应用"))
        assertTrue("无会话 = 仅持久,重启/下次装配恢复(库 prefs+filesDir 正本)",
            persisted.contains("无会话"))
        assertTrue(persisted.contains("持久化"))
        assertFalse(persisted.contains("热应用"))
    }

    @Test
    fun `enable and global echoes carry operation and apply outcome`() {
        assertTrue(XrPanelLoreCmd.enabledEcho(true, true).contains("总开关已开启"))
        assertTrue(XrPanelLoreCmd.enabledEcho(false, false).contains("总开关已关闭"))
        assertTrue(XrPanelLoreCmd.enabledEcho(false, false).contains("无会话"))
        assertEquals("已清除全局书(会话已热应用)", XrPanelLoreCmd.globalEcho(null, true))
        val set = XrPanelLoreCmd.globalEcho("书B.json", false)
        assertTrue(set.contains("已设全局书「书B.json」"))
        assertTrue(set.contains("无会话"))
    }

    @Test
    fun `bind and unbind echoes state the card side`() {
        val bound = XrPanelLoreCmd.boundEcho("书A.json", "card_a.json", true)
        assertTrue(bound.contains("已绑定「书A.json」→ 卡「card_a.json」"))
        assertTrue(bound.contains("会话已热应用"))
        assertTrue("本无绑定 = 零写动如实回显",
            XrPanelLoreCmd.unboundEcho("card_a.json", null, false).contains("本无书绑定"))
        val unbound = XrPanelLoreCmd.unboundEcho("card_a.json", "书A.json", true)
        assertTrue(unbound.contains("已解绑卡「card_a.json」"))
        assertTrue("解绑回显明示原绑定", unbound.contains("原绑定「书A.json」"))
    }

    @Test
    fun `delete echo reports reference cleanup and disk outcome`() {
        val removed = XrPanelLoreCmd.deletedEcho("书A.json", true, true)
        assertTrue(removed.contains("已删除书「书A.json」"))
        assertTrue("删除正本语义:卡绑定/全局位引用一并清理", removed.contains("引用一并清理"))
        assertFalse("磁盘文件在时不附注意事项", removed.contains("仅清理索引"))
        val indexOnly = XrPanelLoreCmd.deletedEcho("书A.json", false, false)
        assertTrue("磁盘文件已不在 = 只清索引引用的注意事项", indexOnly.contains("仅清理索引引用"))
    }

    // ── 与 PanelSmokeCmd 委托/正本的同源对拍 ──────────────────────────────────

    @Test
    fun `usage text is referenced by PanelSmokeCmd usage verbatim`() {
        assertTrue("PanelSmokeCmd.USAGE 末段原样引用本类正本",
            PanelSmokeCmd.USAGE.contains(XrPanelLoreCmd.USAGE))
        for (sub in XrPanelLoreCmd.SUBS) {
            assertTrue("用法文案覆盖 lore 子命令 $sub", XrPanelLoreCmd.USAGE.contains(sub))
        }
    }

    private fun assertIsUsage(cmd: XrPanelLoreCmd) =
        assertTrue("期望 Usage,实得 $cmd", cmd is XrPanelLoreCmd.Usage)

    private fun assertIsUsage(msg: String, cmd: XrPanelLoreCmd) =
        assertTrue(msg + "(期望 Usage,实得 $cmd)", cmd is XrPanelLoreCmd.Usage)
}
