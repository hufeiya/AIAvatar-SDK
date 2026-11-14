package com.neethu.avatarcompanion.ai

import com.neethu.orchestrator.facade.TtsEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AiChatPrefs 派生规则的共享层语义锚（从 :app AiProvidersTest/EdgeTtsCatalogTest/
 * LlmIdentitySignatureTest 的关键用例迁来——模型迁共享后这些规则要在共享层继续
 * 有测试钉住）：TTS 服务商/引擎解析、双 Key 路由、就绪与完整性判定、身份签名。
 */
class AiChatPrefsSemanticsTest {

    // ── TTS 服务商/引擎解析 ───────────────────────────────────────────────
    @Test
    fun `tts provider follows llm provider unless set independent`() {
        val same = AiChatPrefs(provider = AiProvider.VOLCANO)
        assertEquals(AiProvider.VOLCANO, same.ttsProviderResolved)
        val independent = same.copy(ttsSameProvider = false, ttsProvider = AiProvider.SILICONFLOW)
        assertEquals(AiProvider.SILICONFLOW, independent.ttsProviderResolved)
    }

    @Test
    fun `deepseek openai-compatible engine resolves to edge`() {
        val prefs = AiChatPrefs(provider = AiProvider.DEEPSEEK, apiKeyDeepseek = "sk-ds")
        assertEquals(TtsEngine.OPENAI_COMPATIBLE, prefs.ttsEngine)
        assertEquals(TtsEngine.EDGE, prefs.ttsEngineResolved)
        assertTrue("Edge 免费无 Key 也算 TTS 就绪", prefs.ttsReady)
        assertTrue(prefs.isConfigured)

        // 显式独立 TTS 指到 DeepSeek 也被改道
        val independent = prefs.copy(ttsSameProvider = false, ttsProvider = AiProvider.DEEPSEEK)
        assertEquals(TtsEngine.EDGE, independent.ttsEngineResolved)
        // 非 DeepSeek 路径不受影响
        assertEquals(
            TtsEngine.OPENAI_COMPATIBLE,
            prefs.copy(provider = AiProvider.SILICONFLOW).ttsEngineResolved,
        )
        // 显式 EDGE 原样保持
        assertEquals(TtsEngine.EDGE, prefs.copy(ttsEngine = TtsEngine.EDGE).ttsEngineResolved)
    }

    @Test
    fun `custom endpoint with same-provider and blank tts model resolves to edge`() {
        val custom = AiChatPrefs(
            provider = AiProvider.CUSTOM,
            customBaseUrl = "https://relay/v1",
            apiKeyCustom = "k",
        )
        assertEquals(TtsEngine.EDGE, custom.ttsEngineResolved)
        // 显式填了 TTS 模型名就照打同端点
        assertEquals(
            TtsEngine.OPENAI_COMPATIBLE,
            custom.copy(ttsModel = "tts-1").ttsEngineResolved,
        )
    }

    // ── 双 Key 路由（火山语音与大模型互不通用）────────────────────────────
    @Test
    fun `key routing separates volcano ark and volcano tts`() {
        val prefs = AiChatPrefs(
            provider = AiProvider.VOLCANO,
            apiKeySiliconflow = "sk-1",
            apiKeyVolcano = "ark-1",
            apiKeyVolcanoTts = "volc-tts-1",
        )
        assertEquals(AiProvider.VOLCANO, prefs.ttsProviderResolved)
        assertEquals("ark-1", prefs.apiKeyFor(AiProvider.VOLCANO))
        assertEquals("volc-tts-1", prefs.apiKeyForTts())

        val sfTts = prefs.copy(ttsSameProvider = false, ttsProvider = AiProvider.SILICONFLOW)
        assertEquals("sk-1", sfTts.apiKeyForTts())
    }

    @Test
    fun `every provider routes its own key`() {
        val prefs = AiChatPrefs(
            provider = AiProvider.SILICONFLOW,
            apiKeySiliconflow = "sk-sf",
            apiKeyVolcano = "ark",
            apiKeyVolcanoTts = "volc",
            apiKeyOpenrouter = "sk-or",
            apiKeyDeepseek = "sk-ds",
            apiKeyBailian = "sk-bl",
            apiKeyCustom = "sk-custom",
        )
        assertEquals("sk-sf", prefs.apiKeyFor(AiProvider.SILICONFLOW))
        assertEquals("ark", prefs.apiKeyFor(AiProvider.VOLCANO))
        assertEquals("sk-or", prefs.apiKeyFor(AiProvider.OPENROUTER))
        assertEquals("sk-ds", prefs.apiKeyFor(AiProvider.DEEPSEEK))
        assertEquals("sk-bl", prefs.apiKeyFor(AiProvider.BAILIAN))
        assertEquals("sk-custom", prefs.apiKeyFor(AiProvider.CUSTOM))
        // 硅基流动/百炼/自定义一把 key 通吃 TTS；OpenRouter 同理
        assertEquals("sk-sf", prefs.copy(ttsSameProvider = false, ttsProvider = AiProvider.SILICONFLOW).apiKeyForTts())
        assertEquals("sk-bl", prefs.copy(ttsSameProvider = false, ttsProvider = AiProvider.BAILIAN).apiKeyForTts())
        assertEquals("sk-or", prefs.copy(ttsSameProvider = false, ttsProvider = AiProvider.OPENROUTER).apiKeyForTts())
        assertEquals("sk-custom", prefs.copy(ttsSameProvider = false, ttsProvider = AiProvider.CUSTOM).apiKeyForTts())
    }

    // ── 就绪/完整性 ────────────────────────────────────────────────────────
    @Test
    fun `isConfigured requires llm key tts readiness and resolvable model`() {
        val base = AiChatPrefs(provider = AiProvider.SILICONFLOW, apiKeySiliconflow = "sk-1")
        assertTrue(base.isConfigured) // 模型/音色留空 = 默认值，仍算配置完成

        // TTS 独立到火山但豆包语音 key 缺失 → 不算配置完成
        val independentNoTtsKey = base.copy(ttsSameProvider = false, ttsProvider = AiProvider.VOLCANO)
        assertFalse(independentNoTtsKey.isConfigured)
        assertTrue(independentNoTtsKey.copy(apiKeyVolcanoTts = "volc-1").isConfigured)

        // 大模型切火山缺方舟 key 同理
        val volcanoLlm = base.copy(provider = AiProvider.VOLCANO)
        assertFalse(volcanoLlm.isConfigured)
        assertTrue(volcanoLlm.copy(apiKeyVolcano = "ark-1", apiKeyVolcanoTts = "volc-1").isConfigured)

        // Edge 引擎不需要任何 TTS Key
        assertTrue(base.copy(ttsEngine = TtsEngine.EDGE).isConfigured)

        // 自定义端点模型名留空：解析结果为空 → 不算配置完成
        val customBlankModel = AiChatPrefs(
            provider = AiProvider.CUSTOM,
            customBaseUrl = "https://relay/v1",
            apiKeyCustom = "k",
        )
        assertFalse(customBlankModel.isConfigured)
        assertTrue(customBlankModel.copy(llmModel = "my-model").isConfigured)
    }

    // ── 模型解析（CUSTOM 透传 + 目录校验落默认）────────────────────────────
    @Test
    fun `resolveLlmModel passes custom through and validates catalog otherwise`() {
        assertEquals("my-model", resolveLlmModel(AiProvider.CUSTOM, " my-model "))
        assertEquals("", resolveLlmModel(AiProvider.CUSTOM, "  "))
        assertEquals("Qwen/Qwen3-VL-32B-Instruct", resolveLlmModel(AiProvider.SILICONFLOW, ""))
        assertEquals("deepseek-ai/DeepSeek-V3", resolveLlmModel(AiProvider.SILICONFLOW, "deepseek-ai/DeepSeek-V3"))
        assertEquals("doubao-seed-2-0-mini-260428", resolveLlmModel(AiProvider.VOLCANO, "  "))
        // 跨服务商残留值归位到新服务商默认（防泄漏）
        assertEquals(
            "doubao-seed-2-0-mini-260428",
            resolveLlmModel(AiProvider.VOLCANO, "deepseek-ai/DeepSeek-V3"),
        )
        assertEquals(
            "Qwen/Qwen3-VL-32B-Instruct",
            resolveLlmModel(AiProvider.SILICONFLOW, "doubao-seed-2-1-pro-260915"),
        )
    }

    // ── 大模型身份签名（换模型轮换上下文的判定依据）────────────────────────
    @Test
    fun `identity signature ignores voice key and toggles`() {
        val base = AiChatPrefs(
            provider = AiProvider.SILICONFLOW,
            llmModel = "deepseek-ai/DeepSeek-V3",
            apiKeySiliconflow = "sk-1",
        )
        val toggled = base.copy(
            agentTools = !base.agentTools,
            observeCamera = !base.observeCamera,
            readClipboard = !base.readClipboard,
            llmCamera = !base.llmCamera,
            llmMove = !base.llmMove,
            memory = !base.memory,
            memoryAutoExtract = !base.memoryAutoExtract,
            accessoryTools = !base.accessoryTools,
            fxTools = !base.fxTools,
            activityTools = !base.activityTools,
            autonomy = !base.autonomy,
            greetings = !base.greetings,
            thoughtBubble = !base.thoughtBubble,
            historySummary = !base.historySummary,
            ttsSameProvider = false,
            ttsProvider = AiProvider.VOLCANO,
            ttsModel = "seed-tts-2.0",
            voice = "zh_female_vv_uranus_bigtts",
            apiKeyVolcanoTts = "tts-key",
        )
        assertEquals(llmIdentitySignature(base), llmIdentitySignature(toggled))
        // 模型变化仍然轮换（回归锚）
        assertNotEquals(
            llmIdentitySignature(base),
            llmIdentitySignature(base.copy(llmModel = "Qwen/Qwen3.8-27B")),
        )
        // Key 变化不轮换（历史延续）
        assertEquals(llmIdentitySignature(base), llmIdentitySignature(base.copy(apiKeySiliconflow = "sk-2")))
    }

    @Test
    fun `identity signature includes custom base url`() {
        val custom = AiChatPrefs(provider = AiProvider.CUSTOM, customBaseUrl = "https://relay/v1", apiKeyCustom = "k", llmModel = "m")
        assertEquals("CUSTOM|https://relay/v1|m", llmIdentitySignature(custom))
        assertEquals(
            llmIdentitySignature(custom),
            llmIdentitySignature(custom.copy(customBaseUrl = " https://relay/v1 ")),
        )
        assertNotEquals(
            llmIdentitySignature(custom),
            llmIdentitySignature(custom.copy(customBaseUrl = "https://other/v1")),
        )
        // 非自定义端点：签名前缀=枚举名（与 XR ChatProvider.valueOf 读法对齐）
        assertEquals("SILICONFLOW|Qwen/Qwen3-VL-32B-Instruct", llmIdentitySignature(AiChatPrefs()))
    }

    @Test
    fun `out-of-catalog residue equals blank model signature`() {
        val base = AiChatPrefs(provider = AiProvider.SILICONFLOW, llmModel = "deepseek-ai/DeepSeek-V3")
        // 切服务商后残留的旧清单值会被 resolveLlmModel 归位成默认：签名与「留空」一致
        val stale = base.copy(llmModel = "doubao-seed-2-0-mini-260428")
        assertEquals(llmIdentitySignature(base.copy(llmModel = "")), llmIdentitySignature(stale))
    }

    @Test
    fun `blank provider key for deepseek tts arm is the provider key itself`() {
        // DeepSeek 无 TTS 实际不读（引擎已改道 Edge），穷尽占位返回本商 key
        val prefs = AiChatPrefs(provider = AiProvider.DEEPSEEK, apiKeyDeepseek = "sk-ds")
        assertEquals("sk-ds", prefs.apiKeyForTts())
        assertTrue(prefs.isConfigured)
    }
}
