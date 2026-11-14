package com.neethu.avatarcompanion.ai

import com.neethu.orchestrator.facade.TtsEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AI 配置 prefs 编解码契约（docs/xr-app-feature-port-plan.md §4.1「对照
 * XrAiPrefs 同键同默认值做兼容测试」的手机侧半边；XR 侧同键同默认值对拍在
 * xrapp 的 XrAiPrefsCompatTest）：
 * - 键名与默认值是跨端契约（push-api-keys 脚本按包名+prefs 名向两端写同一套
 *   键），save→load 往返与落盘键名逐一锁定；
 * - 旧版迁移（单 Key/baseUrl/火山双 Key 拆分）逐位保留 :app 原语义；
 * - 编解码只动自己的键：同文件里的外来键（如 XR 锚点书 xr_anchor_book_v1）
 *   不被清写——共享层进 XR 沙箱共存的前提。
 */
class AiPrefsCodecTest {

    // ── 默认值基线（全新设备/空 prefs；与 XrAiPrefs 空读逐字段一致）────────
    @Test
    fun `fresh prefs load to the cross-end default baseline`() {
        val p = loadAiPrefs(InMemorySharedPreferences())
        assertEquals(AiProvider.SILICONFLOW, p.provider)
        assertEquals("", p.llmModel)
        assertEquals("", p.apiKeySiliconflow)
        assertEquals("", p.apiKeyVolcano)
        assertEquals("", p.apiKeyVolcanoTts)
        assertEquals("", p.apiKeyOpenrouter)
        assertEquals("", p.apiKeyDeepseek)
        assertEquals("", p.apiKeyBailian)
        assertEquals("", p.customBaseUrl)
        assertEquals("", p.apiKeyCustom)
        assertTrue(p.ttsSameProvider)
        assertEquals(AiProvider.SILICONFLOW, p.ttsProvider)
        assertEquals("", p.ttsModel)
        assertEquals(TtsEngine.OPENAI_COMPATIBLE, p.ttsEngine)
        assertEquals("", p.voice)
        // 能力开关默认值（AppPrefsTest 同款语义，迁移后不漂移）
        assertTrue(p.llmCamera)
        assertTrue(p.agentTools)
        assertFalse(p.observeCamera)
        assertFalse(p.readClipboard)
        assertTrue(p.llmMove)
        assertTrue(p.memory)
        assertTrue(p.memoryAutoExtract)
        assertTrue(p.accessoryTools)
        assertFalse(p.fxTools)
        assertTrue(p.activityTools)
        assertTrue(p.autonomy)
        assertTrue(p.greetings)
        assertTrue(p.thoughtBubble)
        assertTrue(p.historySummary)
    }

    @Test
    fun `load never writes to prefs`() {
        val sp = InMemorySharedPreferences()
        loadAiPrefs(sp)
        assertTrue("load 不得落盘", sp.map.isEmpty())
    }

    // ── save→load 往返 + 落盘键名逐一锁定（跨端契约本体）──────────────────
    @Test
    fun `save then load round-trips every field`() {
        val sp = InMemorySharedPreferences()
        // 落盘前各字符串会 trim（saveAiPrefs 语义，另测），构造时用 trim 后的值
        val p = AiChatPrefs(
            provider = AiProvider.BAILIAN,
            llmModel = "qwen-plus",
            apiKeySiliconflow = "sk-1",
            apiKeyVolcano = "ark-1",
            apiKeyVolcanoTts = "volc-tts-1",
            apiKeyOpenrouter = "sk-or-1",
            apiKeyDeepseek = "sk-ds-1",
            apiKeyBailian = "sk-bl-1",
            customBaseUrl = "https://relay.example/v1",
            apiKeyCustom = "custom-1",
            ttsSameProvider = false,
            ttsProvider = AiProvider.VOLCANO,
            ttsModel = "seed-tts-2.0",
            ttsEngine = TtsEngine.EDGE,
            voice = "zh_female_vv_uranus_bigtts",
            llmCamera = false,
            agentTools = false,
            observeCamera = true,
            readClipboard = true,
            llmMove = false,
            memory = false,
            memoryAutoExtract = false,
            accessoryTools = false,
            fxTools = true,
            activityTools = false,
            autonomy = false,
            greetings = false,
            thoughtBubble = false,
            historySummary = false,
        )
        saveAiPrefs(sp, p)
        assertEquals(p, loadAiPrefs(sp))
    }

    @Test
    fun `save writes the exact cross-end key names and enum names`() {
        val sp = InMemorySharedPreferences()
        saveAiPrefs(
            sp,
            AiChatPrefs(
                provider = AiProvider.VOLCANO,
                apiKeySiliconflow = "sk-1",
                ttsSameProvider = false,
                ttsProvider = AiProvider.DEEPSEEK,
                ttsEngine = TtsEngine.OPENAI_COMPATIBLE,
            ),
        )
        // 键名正本（push-api-keys 写同一套键；XR XrAiPrefs 按这些键读）
        assertEquals("VOLCANO", sp.map["ai_provider"])
        assertEquals("sk-1", sp.map["ai_api_key_siliconflow"])
        assertEquals("", sp.map["ai_api_key_volcano"])
        assertEquals("", sp.map["ai_api_key_volcano_tts"])
        assertEquals("", sp.map["ai_api_key_openrouter"])
        assertEquals("", sp.map["ai_api_key_deepseek"])
        assertEquals("", sp.map["ai_api_key_bailian"])
        assertEquals("", sp.map["ai_custom_base_url"])
        assertEquals("", sp.map["ai_api_key_custom"])
        assertEquals("", sp.map["ai_llmModel"])
        assertEquals(false, sp.map["ai_tts_same_provider"])
        assertEquals("DEEPSEEK", sp.map["ai_tts_provider"])
        assertEquals("", sp.map["ai_ttsModel"])
        assertEquals("OPENAI_COMPATIBLE", sp.map["ai_tts_engine"])
        assertEquals("", sp.map["ai_voice"])
        // 字符串落盘前 trim
        assertEquals("sk-1", sp.map["ai_api_key_siliconflow"])
    }

    @Test
    fun `save trims strings on disk`() {
        val sp = InMemorySharedPreferences()
        saveAiPrefs(sp, AiChatPrefs(llmModel = " Qwen/Qwen3.8-27B ", voice = " anna "))
        assertEquals("Qwen/Qwen3.8-27B", sp.map["ai_llmModel"])
        assertEquals("anna", sp.map["ai_voice"])
    }

    @Test
    fun `save never clears foreign keys sharing the prefs file`() {
        // XR 侧 xr_anchor_book_v1 与 AI 配置同文件共存（XrAiPrefs 锚点书）；
        // 共享编解码进 XR 沙箱的前提是不清写外来键
        val sp = InMemorySharedPreferences()
        sp.map["xr_anchor_book_v1"] = "{\"anchors\":[]}"
        sp.map["unrelated_future_key"] = "keep-me"
        saveAiPrefs(sp, AiChatPrefs())
        assertEquals("{\"anchors\":[]}", sp.map["xr_anchor_book_v1"])
        assertEquals("keep-me", sp.map["unrelated_future_key"])
    }

    // ── 旧版迁移（逐位保留 :app 原语义）──────────────────────────────────
    @Test
    fun `legacy single key falls back to siliconflow and baseUrl infers provider`() {
        val sp = InMemorySharedPreferences().apply {
            map["ai_apiKey"] = "sk-legacy"
            map["ai_baseUrl"] = "https://ark.cn-beijing.volces.com/api/v3"
        }
        val p = loadAiPrefs(sp)
        assertEquals("旧单 key=硅基流动 key 兜底", "sk-legacy", p.apiKeySiliconflow)
        assertEquals("旧 baseUrl volces.com→火山", AiProvider.VOLCANO, p.provider)

        assertEquals(AiProvider.SILICONFLOW, inferProviderFromBaseUrl(""))
        assertEquals(
            AiProvider.OPENROUTER,
            inferProviderFromBaseUrl("https://openrouter.ai/api/v1"),
        )
        assertEquals(AiProvider.DEEPSEEK, inferProviderFromBaseUrl("https://api.deepseek.com"))
        assertEquals(AiProvider.BAILIAN, inferProviderFromBaseUrl("https://dashscope.aliyuncs.com"))
    }

    @Test
    fun `stored provider wins over legacy baseUrl inference`() {
        val sp = InMemorySharedPreferences().apply {
            map["ai_provider"] = "DEEPSEEK"
            map["ai_baseUrl"] = "https://ark.cn-beijing.volces.com/api/v3"
        }
        assertEquals(AiProvider.DEEPSEEK, loadAiPrefs(sp).provider)
    }

    @Test
    fun `explicit siliconflow key wins over legacy single key`() {
        val sp = InMemorySharedPreferences().apply {
            map["ai_apiKey"] = "sk-legacy"
            map["ai_api_key_siliconflow"] = "sk-new"
        }
        assertEquals("sk-new", loadAiPrefs(sp).apiKeySiliconflow)
    }

    @Test
    fun `legacy volcano single key splits by shape`() {
        // ark- 前缀=方舟（大模型），UUID 形=豆包语音（合成）
        val ark = loadAiPrefs(InMemorySharedPreferences().apply { map["ai_api_key_volcano"] = "ark-abc" })
        assertEquals("ark-abc", ark.apiKeyVolcano)
        assertEquals("", ark.apiKeyVolcanoTts)

        val uuid = loadAiPrefs(
            InMemorySharedPreferences().apply { map["ai_api_key_volcano"] = "020b5acf-808a" },
        )
        assertEquals("", uuid.apiKeyVolcano)
        assertEquals("020b5acf-808a", uuid.apiKeyVolcanoTts)

        // 新豆包语音字段一旦存在就优先（旧单字段 UUID 形不进方舟位）
        val both = loadAiPrefs(
            InMemorySharedPreferences().apply {
                map["ai_api_key_volcano"] = "020b5acf-808a"
                map["ai_api_key_volcano_tts"] = "volc-new"
            },
        )
        assertEquals("", both.apiKeyVolcano)
        assertEquals("volc-new", both.apiKeyVolcanoTts)
    }

    @Test
    fun `invalid enum names fall back to defaults not crashes`() {
        val blank = loadAiPrefs(
            InMemorySharedPreferences().apply {
                map["ai_provider"] = "NOT_A_PROVIDER"
                map["ai_tts_provider"] = "GONE"
                map["ai_tts_engine"] = "NOPE"
            },
        )
        // provider 名失效 → 旧 baseUrl 推断（无遗留值落硅基流动），同 app 原语义
        assertEquals(AiProvider.SILICONFLOW, blank.provider)
        assertEquals(AiProvider.SILICONFLOW, blank.ttsProvider)
        assertEquals(TtsEngine.OPENAI_COMPATIBLE, blank.ttsEngine)

        val inferred = loadAiPrefs(
            InMemorySharedPreferences().apply {
                map["ai_provider"] = "NOT_A_PROVIDER"
                map["ai_baseUrl"] = "https://ark.cn-beijing.volces.com/api/v3"
            },
        )
        assertEquals(AiProvider.VOLCANO, inferred.provider)
    }

    @Test
    fun `save overwrites legacy migration inputs with the split fields`() {
        // 旧设备首次保存后：三把 key 各存各的（新键总是写入，迁移兜底自此失效）；
        // ai_apiKey/ai_baseUrl 两个遗留键不被清除也不再被写（save 不 remove），
        // 但新键已就位，后续读不再走迁移路径
        val sp = InMemorySharedPreferences().apply {
            map["ai_apiKey"] = "sk-legacy"
            map["ai_baseUrl"] = "https://api.siliconflow.cn/v1"
            map["ai_api_key_volcano"] = "020b5acf-808a"
        }
        val migrated = loadAiPrefs(sp)
        assertEquals("sk-legacy", migrated.apiKeySiliconflow)
        assertEquals("020b5acf-808a", migrated.apiKeyVolcanoTts)
        saveAiPrefs(sp, migrated)
        // 遗留键原样保留在盘上（save 不触碰不认识的键）
        assertEquals("sk-legacy", sp.map["ai_apiKey"])
        assertEquals("https://api.siliconflow.cn/v1", sp.map["ai_baseUrl"])
        // 新键就位，后续读不再走迁移路径
        assertEquals("sk-legacy", sp.map["ai_api_key_siliconflow"])
        assertEquals("", sp.map["ai_api_key_volcano"])
        assertEquals("020b5acf-808a", sp.map["ai_api_key_volcano_tts"])
        assertEquals("SILICONFLOW", sp.map["ai_provider"])
        val reread = loadAiPrefs(sp)
        assertEquals(migrated, reread)
    }

    // ── 派生规则的语义锚（同规则正本测试见 AiChatPrefsSemanticsTest）──────
    @Test
    fun `codec feeds the resolved engine rule`() {
        // DeepSeek 无 TTS 端点：存 OPENAI_COMPATIBLE 读出来仍解析为 EDGE（两端同规则）
        val p = loadAiPrefs(
            InMemorySharedPreferences().apply {
                map["ai_provider"] = "DEEPSEEK"
                map["ai_api_key_deepseek"] = "sk-ds"
            },
        )
        assertEquals(TtsEngine.OPENAI_COMPATIBLE, p.ttsEngine)
        assertEquals(TtsEngine.EDGE, p.ttsEngineResolved)
        assertTrue(p.isConfigured)
    }
}
