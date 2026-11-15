package com.neethu.aiavatar_xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `panel char` 人物冒烟族解析与回显锁(分片3,XrPanelCharCmd.kt):list/activate/
 * deactivate/delete/greeting/model/cancel 解析与序号校验、白名单外与缺参 Usage
 * 回显、echoSafe 脱敏(自由文本片段不落明文)、listRow 徽标行、回显构造器形态。
 * 纯 JVM 零 Android 依赖;与 PanelSmokeCmd 的委托路由对拍归 PanelSmokeCmdTest。
 */
class XrPanelCharCmdTest {

    // ── 子命令解析 ───────────────────────────────────────────────────────────

    @Test
    fun `parse routes all seven char subs`() {
        assertEquals(XrPanelCharCmd.List, XrPanelCharCmd.parse("list"))
        assertEquals(XrPanelCharCmd.Activate(2), XrPanelCharCmd.parse("activate 2"))
        assertEquals(XrPanelCharCmd.Deactivate, XrPanelCharCmd.parse("deactivate"))
        assertEquals(XrPanelCharCmd.Delete(3), XrPanelCharCmd.parse("delete 3"))
        assertEquals(XrPanelCharCmd.Greeting(1), XrPanelCharCmd.parse("greeting 1"))
        assertEquals(XrPanelCharCmd.Model(2), XrPanelCharCmd.parse("model 2"))
        assertEquals(XrPanelCharCmd.Cancel, XrPanelCharCmd.parse("cancel"))
    }

    @Test
    fun `parse is case insensitive and greeting model default to re-list`() {
        assertEquals(XrPanelCharCmd.List, XrPanelCharCmd.parse("LIST"))
        assertEquals(XrPanelCharCmd.Activate(1), XrPanelCharCmd.parse("Activate 1"))
        assertEquals("greeting 不带参 = 重列待选(null 序号)", XrPanelCharCmd.Greeting(null),
            XrPanelCharCmd.parse("greeting"))
        assertEquals("model 不带参 = 重列候选(null 序号)", XrPanelCharCmd.Model(null),
            XrPanelCharCmd.parse("model"))
        assertEquals(XrPanelCharCmd.Cancel, XrPanelCharCmd.parse("CANCEL"))
    }

    @Test
    fun `parse strips wrapping quotes around index`() {
        assertEquals(XrPanelCharCmd.Activate(2), XrPanelCharCmd.parse("activate '2'"))
        assertEquals(XrPanelCharCmd.Delete(3), XrPanelCharCmd.parse("delete \"3\""))
    }

    @Test
    fun `parse rejects blank unknown subs and bad indexes`() {
        assertIsUsage(XrPanelCharCmd.parse(""))
        assertIsUsage(XrPanelCharCmd.parse("   "))
        assertIsUsage(XrPanelCharCmd.parse("bogus"))
        assertIsUsage("list 不带余段", XrPanelCharCmd.parse("list extra"))
        assertIsUsage("deactivate 不带余段", XrPanelCharCmd.parse("deactivate x"))
        assertIsUsage("cancel 不带余段", XrPanelCharCmd.parse("cancel x"))
        assertIsUsage("activate 缺序号", XrPanelCharCmd.parse("activate"))
        assertIsUsage("delete 缺序号", XrPanelCharCmd.parse("delete"))
        assertIsUsage("序号非数字", XrPanelCharCmd.parse("activate abc"))
        assertIsUsage("序号零", XrPanelCharCmd.parse("activate 0"))
        assertIsUsage("序号负数", XrPanelCharCmd.parse("delete -1"))
        assertIsUsage("greeting 序号非数字", XrPanelCharCmd.parse("greeting x"))
        assertIsUsage("model 序号非数字", XrPanelCharCmd.parse("model 0"))
    }

    @Test
    fun `usage messages never carry raw tails that may hold pasted secrets`() {
        val secretLike = "sk-abc123def456ghi789jkl"
        for (arg in listOf("bogus $secretLike", "activate $secretLike", "model $secretLike")) {
            val cmd = XrPanelCharCmd.parse(arg)
            assertTrue("期望 Usage,实得 $cmd", cmd is XrPanelCharCmd.Usage)
            val message = (cmd as XrPanelCharCmd.Usage).message
            assertTrue("用法错误回显不得携带余段明文,实得: $message", !message.contains(secretLike))
        }
    }

    @Test
    fun `op names match the grammar tokens`() {
        assertEquals("list", XrPanelCharCmd.List.op)
        assertEquals("activate", XrPanelCharCmd.Activate(1).op)
        assertEquals("deactivate", XrPanelCharCmd.Deactivate.op)
        assertEquals("delete", XrPanelCharCmd.Delete(1).op)
        assertEquals("greeting", XrPanelCharCmd.Greeting(null).op)
        assertEquals("model", XrPanelCharCmd.Model(2).op)
        assertEquals("cancel", XrPanelCharCmd.Cancel.op)
        assertEquals("", XrPanelCharCmd.Usage("x").op)
    }

    // ── 列表行(listRow 正本;分片4 人物页共用)───────────────────────────────

    @Test
    fun `list row shows active badge and binding dimensions`() {
        val row = XrPanelCharCmd.listRow(
            index = 1, name = "小美", active = true,
            voice = "zh-CN-XiaoxiaoNeural", model = "A.vrm", book = "book1.json",
        )
        assertEquals("1. [激活] 小美 | 音色=zh-CN-XiaoxiaoNeural | 模型=A.vrm | 书=book1.json", row)
        val inactive = XrPanelCharCmd.listRow(
            index = 2, name = "小美", active = false,
            voice = null, model = null, book = null,
        )
        assertEquals(
            "绑定缺席按生效口径回填:音色/书=全局,模型=无(沿用当前装载)",
            "2. [ ] 小美 | 音色=全局 | 模型=无 | 书=全局",
            inactive,
        )
    }

    @Test
    fun `list row truncates overlong card names`() {
        val longName = "这是一个非常非常非常非常非常非常非常非常长的卡名(超上限)"
        val row = XrPanelCharCmd.listRow(1, longName, false, null, null, null)
        val expect = longName.take(XrPanelCharCmd.ROW_NAME_MAX_CHARS) + "…"
        assertTrue(row.contains(expect))
        assertFalse("不回显超长原名全文", row.contains(longName))
    }

    // ── 回显构造 ─────────────────────────────────────────────────────────────

    @Test
    fun `accepted echo announces async execution per sub`() {
        val echo = XrPanelCharCmd.acceptedEcho(XrPanelCharCmd.Activate(2).op)
        assertTrue(echo.contains("char activate"))
        assertTrue(echo.contains("已接受"))
        assertTrue(echo.contains("异步执行"))
        assertEquals("char list: 已接受(异步执行,结果随下一条 XR_CMD 日志/state lastNotice 回显)",
            XrPanelCharCmd.acceptedEcho("list"))
    }

    @Test
    fun `list echo joins rows and covers the empty case`() {
        val echo = XrPanelCharCmd.listEcho(listOf("1. [激活] 小美 | 音色=全局 | 模型=A.vrm | 书=全局"))
        assertTrue(echo.contains("char list: 共 1 张"))
        assertTrue(echo.contains("1. [激活] 小美"))
        val empty = XrPanelCharCmd.listEcho(emptyList())
        assertTrue(empty.contains("卡库为空"))
        assertFalse(empty.contains("\n"))
    }

    @Test
    fun `await model echo lists indexed candidates and cancel path`() {
        val echo = XrPanelCharCmd.awaitModelEcho("小美", "缺失.vrm", listOf("A.vrm", "B.vrm"))
        assertTrue(echo.contains("绑定模型 '缺失.vrm' 不在可用清单"))
        assertTrue(echo.contains("1.A.vrm 2.B.vrm"))
        assertTrue(echo.contains("char model <n>"))
        assertTrue(echo.contains("不回写绑定"))
        assertTrue(echo.contains("char cancel"))
        val emptyEcho = XrPanelCharCmd.awaitModelEcho("小美", "缺失.vrm", emptyList())
        assertTrue("候选为空时明示只能取消", emptyEcho.contains("无可用模型"))
    }

    @Test
    fun `activated echo carries model dimension and chooser hint`() {
        val echo = XrPanelCharCmd.activatedEcho("小美", "A.vrm", "开场白待选:char greeting [n]")
        assertTrue(echo.contains("已激活「小美」"))
        assertTrue(echo.contains("(模型=A.vrm)"))
        assertTrue(echo.contains("会话重建生效"))
        assertTrue(echo.contains("开场白待选"))
        val noModel = XrPanelCharCmd.activatedEcho("小美", null, null)
        assertFalse("无模型维度不附模型段", noModel.contains("模型="))
        assertFalse(noModel.contains("待选"))
    }

    @Test
    fun `failed echo prefixes op and reason`() {
        assertEquals("char activate 失败: 目标未装载", XrPanelCharCmd.failedEcho("activate", "目标未装载"))
    }

    @Test
    fun `greeting echoes list candidates and confirm the choice binding`() {
        val list = XrPanelCharCmd.greetingListEcho("card_a.json", listOf("你好呀,{{user}}!", "第二备选开场白"))
        assertTrue(list.contains("开场白候选 2 条"))
        assertTrue(list.contains("1. 你好呀,{{user}}!"))
        assertTrue(list.contains("char greeting <n> 选择"))
        val emptyList = XrPanelCharCmd.greetingListEcho("card_a.json", emptyList())
        assertTrue(emptyList.contains("开场白清单为空"))
        assertTrue("选择已记入卡绑定(P2-3 口径)",
            XrPanelCharCmd.greetingChosenEcho(2).contains("已记入卡绑定"))
    }

    @Test
    fun `target not found echo states the range without raw tokens`() {
        assertEquals(
            "char activate: 序号 5 越界(可用 1..2;先 char list 对序)",
            XrPanelCharCmd.targetNotFoundEcho("activate", 5, 2),
        )
    }

    @Test
    fun `replacement accepted echo promises no binding writeback`() {
        val echo = XrPanelCharCmd.replacementAcceptedEcho("B.vrm")
        assertTrue(echo.contains("B.vrm"))
        assertTrue(echo.contains("仅本次生效"))
        assertTrue(echo.contains("不回写绑定"))
    }

    // ── 与 PanelSmokeCmd 委托/正本的同源对拍 ──────────────────────────────────

    @Test
    fun `usage text is referenced by PanelSmokeCmd usage verbatim`() {
        assertTrue("PanelSmokeCmd.USAGE 末段原样引用本类正本",
            PanelSmokeCmd.USAGE.contains(XrPanelCharCmd.USAGE))
        for (sub in XrPanelCharCmd.SUBS) {
            assertTrue("用法文案覆盖 char 子命令 $sub", XrPanelCharCmd.USAGE.contains(sub))
        }
    }

    private fun assertIsUsage(cmd: XrPanelCharCmd) =
        assertTrue("期望 Usage,实得 $cmd", cmd is XrPanelCharCmd.Usage)

    private fun assertIsUsage(msg: String, cmd: XrPanelCharCmd) =
        assertTrue(msg + "(期望 Usage,实得 $cmd)", cmd is XrPanelCharCmd.Usage)
}
