package com.neethu.aiavatar_xr

import com.neethu.avatarcompanion.ai.AiChatPrefs
import com.neethu.avatarcompanion.ai.AiProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * panel 冒烟子命令解析与回显锁(阶段2 分片5,PanelSmokeCmd.kt):子命令解析与
 * 白名单外拒绝、form 字段白名单、page 中文/数字双写法归一、回显不含 Key 明文
 * (遮罩对拍)、probe 解析与分片2 实现同口径(分片2 的 XrFilePickerProbe 实现
 * 不变,解析并入同一 Probe 命令对象;真机执行路径归 MainActivity)、ctx 族首词
 * 委托 XrPanelCtxCmd(分片1)、以及 XrCommands 白名单/help 三方同口径(评审意见6)。
 * 纯 JVM,零 Android 依赖。
 */
class PanelSmokeCmdTest {

    // ── 子命令解析与白名单外拒绝 ────────────────────────────────────────────────

    @Test
    fun `parse routes all five smoke subs`() {
        assertSame(PanelSmokeCmd.Save, PanelSmokeCmd.parse("save"))
        assertSame(PanelSmokeCmd.Status, PanelSmokeCmd.parse("status"))
        assertSame(PanelSmokeCmd.Probe, PanelSmokeCmd.parse("probe"))
        assertEquals(PanelSmokeCmd.Page(PanelTab.CHAT), PanelSmokeCmd.parse("page 0"))
        assertEquals(PanelSmokeCmd.FormGet(PanelFormField.KEY), PanelSmokeCmd.parse("form get key"))
        assertEquals(
            PanelSmokeCmd.FormSet(PanelFormField.KEY, "sk-x"),
            PanelSmokeCmd.parse("form set key sk-x"))
    }

    // ── ctx 委托路由(分片1):首词 ctx 整段余行委托 XrPanelCtxCmd ────────────────

    @Test
    fun `parse delegates ctx family to XrPanelCtxCmd`() {
        assertEquals(
            PanelSmokeCmd.Ctx(XrPanelCtxCmd.List),
            PanelSmokeCmd.parse("ctx list"))
        assertEquals(
            PanelSmokeCmd.Ctx(XrPanelCtxCmd.New),
            PanelSmokeCmd.parse("ctx new"))
        assertEquals(
            "目标 token 原样透传(数字/完整 id 双写法,解析正本 XrPanelCtxCmd)",
            PanelSmokeCmd.Ctx(XrPanelCtxCmd.Switch("3")),
            PanelSmokeCmd.parse("ctx switch 3"))
        assertEquals(
            PanelSmokeCmd.Ctx(XrPanelCtxCmd.Delete("2")),
            PanelSmokeCmd.parse("ctx delete 2"))
        assertEquals(
            PanelSmokeCmd.Ctx(XrPanelCtxCmd.View(9)),
            PanelSmokeCmd.parse("ctx view 9"))
        // ctx 段内的用法错误映射成本类 Usage(回显统一走 usageEcho)
        assertIsUsage("ctx 段内缺参映射 Usage", PanelSmokeCmd.parse("ctx switch"))
        assertIsUsage("ctx 段内白名单外映射 Usage", PanelSmokeCmd.parse("ctx bogus"))
        // 子命令大小写不敏感
        assertEquals(PanelSmokeCmd.Ctx(XrPanelCtxCmd.List), PanelSmokeCmd.parse("CTX list"))
    }

    // ── char 委托路由(分片3):首词 char 整段余行委托 XrPanelCharCmd ─────────────

    @Test
    fun `parse delegates char family to XrPanelCharCmd`() {
        assertEquals(PanelSmokeCmd.Char(XrPanelCharCmd.List), PanelSmokeCmd.parse("char list"))
        assertEquals(
            "序号原样进命令对象(执行侧按最新列表序号解析,不缓存)",
            PanelSmokeCmd.Char(XrPanelCharCmd.Activate(2)),
            PanelSmokeCmd.parse("char activate 2"))
        assertEquals(PanelSmokeCmd.Char(XrPanelCharCmd.Deactivate), PanelSmokeCmd.parse("char deactivate"))
        assertEquals(PanelSmokeCmd.Char(XrPanelCharCmd.Delete(3)), PanelSmokeCmd.parse("char delete 3"))
        assertEquals(
            "不带参 greeting/model = 重列(null 序号,解析正本 XrPanelCharCmd)",
            PanelSmokeCmd.Char(XrPanelCharCmd.Greeting(null)),
            PanelSmokeCmd.parse("char greeting"))
        assertEquals(PanelSmokeCmd.Char(XrPanelCharCmd.Model(1)), PanelSmokeCmd.parse("char model 1"))
        assertEquals(PanelSmokeCmd.Char(XrPanelCharCmd.Cancel), PanelSmokeCmd.parse("char cancel"))
        // char 段内的用法错误映射成本类 Usage(回显统一走 usageEcho)
        assertIsUsage("char 段内缺参映射 Usage", PanelSmokeCmd.parse("char activate"))
        assertIsUsage("char 段内白名单外映射 Usage", PanelSmokeCmd.parse("char bogus"))
        // 子命令大小写不敏感
        assertEquals(PanelSmokeCmd.Char(XrPanelCharCmd.List), PanelSmokeCmd.parse("CHAR list"))
    }

    // ── persona 三族委托路由(阶段4 分片2):首词 liveness/motion/expr 委托 XrPanelPersonaCmd ──

    @Test
    fun `parse delegates persona families to XrPanelPersonaCmd`() {
        assertEquals(
            "liveness get 委托产物(字段=XrLivenessLine 七字段正本)",
            PanelSmokeCmd.Liveness(XrPanelPersonaCmd.Liveness.Get(XrLivenessLine.Field.BREATH)),
            PanelSmokeCmd.parse("liveness get breath"))
        assertEquals(
            "motion play 委托产物(id 原样进命令对象)",
            PanelSmokeCmd.Motion(XrPanelPersonaCmd.Motion.Play("x")),
            PanelSmokeCmd.parse("motion play x"))
        assertEquals(
            "expr clear 委托产物",
            PanelSmokeCmd.Expr(XrPanelPersonaCmd.Expr.Clear),
            PanelSmokeCmd.parse("expr clear"))
        assertEquals(
            PanelSmokeCmd.Motion(XrPanelPersonaCmd.Motion.List),
            PanelSmokeCmd.parse("motion list"))
        assertEquals(
            "idle null 清待机写法原样进命令对象(解析正本 XrPanelPersonaCmd)",
            PanelSmokeCmd.Motion(XrPanelPersonaCmd.Motion.SetIdle(null)),
            PanelSmokeCmd.parse("motion idle null"))
        assertEquals(
            "expr set 缺省权重 1.0(解析层 clamp 正本 XrPanelPersonaCmd)",
            PanelSmokeCmd.Expr(XrPanelPersonaCmd.Expr.Set("happy", 0.5f)),
            PanelSmokeCmd.parse("expr set happy 0.5"))
        // persona 段内的用法错误映射成本类 Usage(回显统一走 usageEcho)
        assertIsUsage("liveness 段内缺参映射 Usage", PanelSmokeCmd.parse("liveness get"))
        assertIsUsage("motion 段内白名单外映射 Usage", PanelSmokeCmd.parse("motion bogus"))
        assertIsUsage("expr 段内缺参映射 Usage", PanelSmokeCmd.parse("expr set"))
        // 子命令大小写不敏感
        assertEquals(PanelSmokeCmd.Expr(XrPanelPersonaCmd.Expr.List), PanelSmokeCmd.parse("EXPR list"))
    }

    // ── lore 委托路由(阶段3 分片5):首词 lore 整段余行委托 XrPanelLoreCmd ───────

    @Test
    fun `parse delegates lore family to XrPanelLoreCmd`() {
        assertEquals(PanelSmokeCmd.Lore(XrPanelLoreCmd.List), PanelSmokeCmd.parse("lore list"))
        assertEquals(
            "null 解绑写法原样进命令对象(清全局,解析正本 XrPanelLoreCmd)",
            PanelSmokeCmd.Lore(XrPanelLoreCmd.Global(null)),
            PanelSmokeCmd.parse("lore global null"))
        assertEquals(
            PanelSmokeCmd.Lore(XrPanelLoreCmd.Global(2)),
            PanelSmokeCmd.parse("lore global 2"))
        assertEquals(
            "卡名原样透传(不带卡名=当前激活卡,解析正本 XrPanelLoreCmd)",
            PanelSmokeCmd.Lore(XrPanelLoreCmd.Bind(1, "小美")),
            PanelSmokeCmd.parse("lore bind 1 小美"))
        assertEquals(
            PanelSmokeCmd.Lore(XrPanelLoreCmd.Enable(false)),
            PanelSmokeCmd.parse("lore enable off"))
        assertEquals(PanelSmokeCmd.Lore(XrPanelLoreCmd.Delete(3)), PanelSmokeCmd.parse("lore delete 3"))
        assertEquals(
            PanelSmokeCmd.Lore(XrPanelLoreCmd.Import("book.json")),
            PanelSmokeCmd.parse("lore import book.json"))
        assertEquals(PanelSmokeCmd.Lore(XrPanelLoreCmd.Active), PanelSmokeCmd.parse("lore active"))
        // lore 段内的用法错误映射成本类 Usage(回显统一走 usageEcho)
        assertIsUsage("lore 段内缺参映射 Usage", PanelSmokeCmd.parse("lore global"))
        assertIsUsage("lore 段内白名单外映射 Usage", PanelSmokeCmd.parse("lore bogus"))
        // 子命令大小写不敏感
        assertEquals(PanelSmokeCmd.Lore(XrPanelLoreCmd.List), PanelSmokeCmd.parse("LORE list"))
    }

    @Test
    fun `parse rejects blank unknown subs and extra args`() {
        assertIsUsage(PanelSmokeCmd.parse(""))
        assertIsUsage(PanelSmokeCmd.parse("   "))
        assertIsUsage(PanelSmokeCmd.parse("bogus"))
        assertIsUsage("阶段0 子命令不走冒烟解析(由 XrCommands 路由)", PanelSmokeCmd.parse("open"))
        assertIsUsage(PanelSmokeCmd.parse("toggle"))
        assertIsUsage("无参命令不接受余段", PanelSmokeCmd.parse("save extra"))
        assertIsUsage(PanelSmokeCmd.parse("status 1"))
        assertIsUsage(PanelSmokeCmd.parse("probe x"))
        assertIsUsage(PanelSmokeCmd.parse("page"))
        assertIsUsage(PanelSmokeCmd.parse("page 不存在的页"))
        assertIsUsage(PanelSmokeCmd.parse("form"))
        assertIsUsage(PanelSmokeCmd.parse("form bogus key"))
    }

    @Test
    fun `parse is case insensitive on sub and form op`() {
        assertEquals(PanelSmokeCmd.Page(PanelTab.CHAT), PanelSmokeCmd.parse("PAGE 0"))
        assertEquals(PanelSmokeCmd.FormGet(PanelFormField.VOICE), PanelSmokeCmd.parse("FORM GET voice"))
        assertSame(PanelSmokeCmd.Save, PanelSmokeCmd.parse("Save"))
    }

    // ── form 字段白名单 ────────────────────────────────────────────────────────

    @Test
    fun `form field whitelist matches all five keys case insensitively`() {
        for (f in PanelFormField.entries) {
            assertEquals(f, PanelFormField.parse(f.key))
            assertEquals(f, PanelFormField.parse(f.key.uppercase()))
            assertEquals(f, PanelFormField.parse(" ${f.key} "))
        }
        assertEquals(PanelFormField.BASE_URL, PanelFormField.parse("baseurl"))
        assertEquals(PanelFormField.BASE_URL, PanelFormField.parse("BaseUrl"))
    }

    @Test
    fun `form field parse rejects whitelist external names`() {
        assertNull(PanelFormField.parse("apiKey"))
        assertNull(PanelFormField.parse("ttsProvider"))
        assertNull(PanelFormField.parse("ttsEngine"))
        assertNull(PanelFormField.parse(""))
        assertIsUsage(PanelSmokeCmd.parse("form get apiKey"))
        assertIsUsage(PanelSmokeCmd.parse("form set ttsProvider edge"))
        assertIsUsage("get 缺字段名", PanelSmokeCmd.parse("form get"))
        assertIsUsage("set 缺字段名", PanelSmokeCmd.parse("form set"))
        assertIsUsage("set 缺值", PanelSmokeCmd.parse("form set key"))
        assertIsUsage("值剥引号后为空仍算缺值", PanelSmokeCmd.parse("form set key ''"))
    }

    @Test
    fun `form set preserves value case and strips wrapping quotes`() {
        assertEquals(
            "Key/模型名大小写敏感,不折小写",
            PanelSmokeCmd.FormSet(PanelFormField.KEY, "sk-AbC-XYZ"),
            PanelSmokeCmd.parse("form set key sk-AbC-XYZ"))
        assertEquals(
            PanelSmokeCmd.FormSet(PanelFormField.MODEL, "google/gemini-x"),
            PanelSmokeCmd.parse("form set model 'google/gemini-x'"))
        assertEquals(
            PanelSmokeCmd.FormSet(PanelFormField.BASE_URL, "https://a.example/v1"),
            PanelSmokeCmd.parse("form set baseUrl \"https://a.example/v1\""))
        assertEquals(
            "值=首个空白后的整段余行(可含空格)",
            PanelSmokeCmd.FormSet(PanelFormField.MODEL, "meta llama 3"),
            PanelSmokeCmd.parse("form set model meta llama 3"))
    }

    // ── page 中文/数字双写法归一 ────────────────────────────────────────────────

    @Test
    fun `page normalizes digit and chinese notations to the same tab`() {
        assertEquals(PanelSmokeCmd.Page(PanelTab.CHAT), PanelSmokeCmd.parse("page 0"))
        assertEquals(PanelSmokeCmd.Page(PanelTab.CHARACTER), PanelSmokeCmd.parse("page 1"))
        assertEquals(PanelSmokeCmd.Page(PanelTab.MOTION), PanelSmokeCmd.parse("page 2"))
        assertEquals(PanelSmokeCmd.Page(PanelTab.SETTINGS), PanelSmokeCmd.parse("page 3"))
        assertEquals(PanelSmokeCmd.Page(PanelTab.CHAT), PanelSmokeCmd.parse("page 对话"))
        assertEquals(PanelSmokeCmd.Page(PanelTab.CHARACTER), PanelSmokeCmd.parse("page 人物"))
        assertEquals(
            "用法口径的「动作」=「动作表情」页签的唯一前缀",
            PanelSmokeCmd.Page(PanelTab.MOTION), PanelSmokeCmd.parse("page 动作"))
        assertEquals(PanelSmokeCmd.Page(PanelTab.MOTION), PanelSmokeCmd.parse("page 动作表情"))
        assertEquals(PanelSmokeCmd.Page(PanelTab.SETTINGS), PanelSmokeCmd.parse("page 设置"))
        assertEquals(
            "双写法归一到同一页签",
            PanelSmokeCmd.parse("page 2"), PanelSmokeCmd.parse("page 动作"))
    }

    @Test
    fun `page clamps out of range indexes and rejects garbage`() {
        assertEquals("负数→首签(byIndexClamped 容错口径)", PanelSmokeCmd.Page(PanelTab.CHAT),
            PanelSmokeCmd.parse("page -1"))
        assertEquals("超尾→末签", PanelSmokeCmd.Page(PanelTab.SETTINGS), PanelSmokeCmd.parse("page 9"))
        assertIsUsage(PanelSmokeCmd.parse("page abc"))
    }

    // ── 回显构造:Key 明文全程不出现(遮罩对拍,计划 §6.3)──────────────────────

    /** 六商各配一把可辨识 Key 的 base(遮罩对拍用;与 SettingsFormStateTest 同款)。 */
    private fun keyedBase(): AiChatPrefs = AiChatPrefs(
        provider = AiProvider.VOLCANO,
        apiKeySiliconflow = "sk-siliconflow-key-000",
        apiKeyVolcano = "ark-volcano-key-000000",
        apiKeyVolcanoTts = "volcano-tts-key-00",
        apiKeyOpenrouter = "sk-or-openrouter-000000",
        apiKeyDeepseek = "sk-deepseek-key-0000",
        apiKeyBailian = "sk-bailian-key-00000",
        apiKeyCustom = "sk-custom-key-00000",
    )

    @Test
    fun `form get key echo never contains plaintext`() {
        val secret = "ark-volcano-key-000000"
        val draft = SettingsFormState.from(keyedBase())
        val echo = PanelSmokeCmd.formGetEcho(PanelFormField.KEY, draft.maskSecret())
        assertTrue(echo.contains("form get key"))
        assertFalse("整串明文不得出现", echo.contains(secret))
        assertFalse("去尾 2 位的主体也不得出现", echo.contains(secret.dropLast(2)))
        assertTrue("遮罩形态(长度+尾 2 位)在案", echo.contains(SettingsFormState.maskSecret(secret)))
    }

    @Test
    fun `form set save and status echoes never contain plaintext key`() {
        val secret = "sk-or-openrouter-000000"
        val draft = SettingsFormState.from(keyedBase())
        draft.setApiKey(secret)
        val summary = draft.toLogSummary()
        val setEcho = PanelSmokeCmd.formSetEcho(PanelFormField.KEY, summary)
        val saveEcho = PanelSmokeCmd.saveEcho(summary)
        val statusEcho = PanelSmokeCmd.statusEcho(
            describe = "open=true tab=设置(SETTINGS)", draft = summary, apply = "已生效")
        for (echo in listOf(setEcho, saveEcho, statusEcho)) {
            assertFalse("回显不得出现 Key 明文:$echo", echo.contains(secret))
            assertFalse("其余五商 Key 也不得出现", echo.contains("sk-siliconflow-key-000"))
            assertTrue("遮罩摘要口径(key=已配置)在案", echo.contains("key=已配置"))
        }
        assertTrue("set 回显不回显写入值本身", !setEcho.contains(secret))
    }

    @Test
    fun `status echo joins tab draft and apply line`() {
        val echo = PanelSmokeCmd.statusEcho(
            describe = "open=false tab=对话(CHAT)",
            draft = "provider=SILICONFLOW key=未配置",
            apply = "")
        assertTrue(echo.startsWith("status: "))
        assertTrue(echo.contains("tab=对话(CHAT)"))
        assertTrue(echo.contains("provider=SILICONFLOW"))
        assertTrue("IDLE 的 applyStatus 空行显式落「-」", echo.contains("apply -"))
    }

    @Test
    fun `page and unavailable echoes carry tab and reason`() {
        val echo = PanelSmokeCmd.pageEcho(PanelTab.SETTINGS, "open=false tab=设置(SETTINGS)")
        assertTrue(echo.contains("page: 已切到「设置」"))
        assertTrue(echo.contains("id=SETTINGS"))
        assertEquals("save: View 树未就绪", PanelSmokeCmd.unavailableEcho("save", "View 树未就绪"))
        assertEquals("面板未装配(XR_UI_PANEL 关?)", PanelSmokeCmd.notReadyEcho("面板"))
    }

    @Test
    fun `usage echo carries reason and full usage text`() {
        val echo = PanelSmokeCmd.usageEcho("未知子命令 'bogus'")
        assertTrue(echo.contains("未知子命令 'bogus'"))
        assertTrue(echo.contains(PanelSmokeCmd.USAGE))
    }

    // ── 用法错误回显脱敏(echoSafe;拼错子命令携带的 Key 不落 logcat)──────────

    @Test
    fun `echoSafe keeps head word and drops value tail`() {
        assertEquals("frm …(共4词,余段不回显)", PanelSmokeCmd.echoSafe("frm set key sk-abc"))
        assertEquals("(空)", PanelSmokeCmd.echoSafe("   "))
        assertEquals("page", PanelSmokeCmd.echoSafe("page"))
        assertEquals("set …(共4词,余段不回显)", PanelSmokeCmd.echoSafe("set key sk-abc def"))
        assertEquals("key …(共2词,余段不回显)", PanelSmokeCmd.echoSafe("key sk-abc"))
    }

    @Test
    fun `echoSafe masks a single secret-like token`() {
        val masked = PanelSmokeCmd.echoSafe("sk-12345678901234567")
        assertTrue("长 token 不回显内容,实得: $masked", !masked.contains("sk-123"))
        assertTrue(masked.contains("长20字符不回显"))
    }

    @Test
    fun `usage errors never echo raw value tails that may carry keys`() {
        val key = "sk-abc123def456ghi789jkl"
        val cases = listOf(
            "page set key $key",       // page 校验错(此前整段回显 $key)
            "form get key $key",       // form get 字段白名单外(此前整段回显)
            "frm set key $key",        // 未知子命令(XrCommands 预过滤,parse 仍要防)
        )
        for (arg in cases) {
            val cmd = PanelSmokeCmd.parse(arg)
            assertIsUsage("期望 Usage,实得 $cmd", cmd)
            val message = (cmd as PanelSmokeCmd.Usage).message
            assertTrue("用法错误回显不得携带 Key 明文,实得: $message", !message.contains(key))
        }
    }

    // ── 写入值归一(provider/voice)────────────────────────────────────────────

    @Test
    fun `provider value parses by id or chinese label`() {
        assertEquals(AiProvider.VOLCANO, PanelSmokeCmd.parseProvider("VOLCANO"))
        assertEquals(AiProvider.VOLCANO, PanelSmokeCmd.parseProvider("volcano"))
        assertEquals(AiProvider.VOLCANO, PanelSmokeCmd.parseProvider("火山引擎"))
        assertEquals(AiProvider.CUSTOM, PanelSmokeCmd.parseProvider("custom"))
        assertNull("不完整标签不猜", PanelSmokeCmd.parseProvider("火山"))
        assertNull("目录外商拒绝", PanelSmokeCmd.parseProvider("azure"))
        assertNull(PanelSmokeCmd.parseProvider(""))
        // 可选值文案覆盖全部枚举(白名单外拒绝回显用)
        val choices = PanelSmokeCmd.providerChoices()
        for (p in AiProvider.entries) assertTrue("缺 ${p.name}", choices.contains(p.name))
    }

    @Test
    fun `voice value normalizes leave empty aliases and keeps raw refs`() {
        assertEquals("", PanelSmokeCmd.normalizeVoiceValue(""))
        assertEquals("", PanelSmokeCmd.normalizeVoiceValue("留空"))
        assertEquals("", PanelSmokeCmd.normalizeVoiceValue("默认"))
        assertEquals("", PanelSmokeCmd.normalizeVoiceValue("Default"))
        assertEquals(
            "完整存储引用原样",
            "FunAudioLLM/CosyVoice2-0.5B:alex",
            PanelSmokeCmd.normalizeVoiceValue("FunAudioLLM/CosyVoice2-0.5B:alex"))
        assertEquals("服务商短名也是合法存储口径(AiChatPrefs.voice 正本)", "alex",
            PanelSmokeCmd.normalizeVoiceValue("alex"))
    }

    // ── probe:解析与分片2 实现同口径 ───────────────────────────────────────────

    @Test
    fun `probe parses to the same command object shard2 wiring executes`() {
        assertSame("分片2 探针实现不变,解析并入同一 Probe 命令对象",
            PanelSmokeCmd.Probe, PanelSmokeCmd.parse("probe"))
        assertSame(PanelSmokeCmd.Probe, PanelSmokeCmd.parse("  probe  "))
    }

    @Test
    fun `probe echo keeps shard2 wording and carries state snapshot`() {
        val echo = PanelSmokeCmd.probeEcho("picker probes=1 last=probe#1 已发起,等待返回…")
        assertTrue(echo.contains("probe: 探针已发起"))
        assertTrue(echo.contains("ACTION_OPEN_DOCUMENT"))
        assertTrue(echo.contains("logcat PANEL-PICKER 与 panel state"))
        assertTrue("探针 describeState 快照原样携带", echo.contains("picker probes=1"))
    }

    // ── 三方同口径:XrCommands 白名单 ↔ 本类 ↔ help 文案 ─────────────────────────

    @Test
    fun `sub whitelist matches XrCommands panel whitelist and help text`() {
        val stage0 = setOf("open", "close", "toggle", "place", "state")
        assertEquals("XrCommands.PANEL_SUBS = 阶段0 面板面 + 冒烟段",
            stage0 + PanelSmokeCmd.SUBS, XrCommands.PANEL_SUBS)
        val helpSubs = PanelSmokeCmd.PANEL_SUBS_TEXT.split("/")
        assertEquals("help 一段文案与白名单一一对应(任一正本漂移即红)",
            stage0 + PanelSmokeCmd.SUBS, helpSubs.toSet())
        assertEquals("十六个子命令不重不漏(阶段2 十个 + 分片1 ctx + 分片3 char + 阶段3 分片5 lore + 阶段4 三族 liveness/motion/expr)",
            16, helpSubs.size)
        for (sub in PanelSmokeCmd.SUBS) {
            assertTrue("用法文案覆盖冒烟子命令 $sub", PanelSmokeCmd.USAGE.contains(sub))
        }
    }

    @Test
    fun `persona family subs are listed and usage covers their ops`() {
        assertTrue(
            "SUBS 三成员在列(liveness/motion/expr)",
            PanelSmokeCmd.SUBS.containsAll(setOf("liveness", "motion", "expr")))
        assertTrue("help 一段文案含三族成员", PanelSmokeCmd.PANEL_SUBS_TEXT.contains("liveness/motion/expr"))
        for (frag in listOf("liveness get", "liveness set", "motion play", "motion loop",
                "motion stop", "motion idle", "motion state", "expr set", "expr clear")) {
            assertTrue("USAGE 覆盖三族子命令 $frag", PanelSmokeCmd.USAGE.contains(frag))
        }
        assertTrue(
            "三族 USAGE 总拼同源(PanelSmokeCmd.USAGE 末段=XrPanelPersonaCmd.USAGE)",
            PanelSmokeCmd.USAGE.endsWith(XrPanelPersonaCmd.USAGE))
    }

    @Test
    fun `echoSafe keeps head word for long motion file name arguments`() {
        assertEquals(
            "长文件名只在余段,回显只留首词",
            "motion …(共3词,余段不回显)",
            PanelSmokeCmd.echoSafe("motion play a_very_long_animation_file_name_xyz"))
        // 白名单外 motion 子命令路径(usage errors never echo raw value tails 同口径)
        val cmd = PanelSmokeCmd.parse("motion bogusx a_very_long_animation_file_name_xyz")
        assertIsUsage("未知 motion 子命令", cmd)
        val message = (cmd as PanelSmokeCmd.Usage).message
        assertTrue("保留首词结构词", message.contains("bogusx"))
        assertFalse(
            "长文件名参数不得落回显,实得: $message",
            message.contains("a_very_long_animation_file_name_xyz"))
    }

    private fun assertIsUsage(cmd: PanelSmokeCmd) = assertTrue("期望 Usage,实得 $cmd", cmd is PanelSmokeCmd.Usage)

    private fun assertIsUsage(msg: String, cmd: PanelSmokeCmd) =
        assertTrue(msg + "(期望 Usage,实得 $cmd)", cmd is PanelSmokeCmd.Usage)
}
