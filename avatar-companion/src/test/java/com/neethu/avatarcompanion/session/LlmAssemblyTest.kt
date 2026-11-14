package com.neethu.avatarcompanion.ai.session

import com.neethu.orchestrator.facade.ChatProvider
import com.neethu.orchestrator.facade.TtsEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话装配共享工厂(docs/xr-app-feature-port-plan.md §4.3):LLM 装配
 * (buildLlmAssembly)/TTS 引擎解析(resolveTtsEngineResolved)/音色解析
 * (resolveSessionVoice)——此前 AIAvatarSdk.ChatConfig、AiChatPrefs、
 * XrAiPrefs 三份同构规则收拢后的单份正本。
 */
class LlmAssemblyTest {

    // ── TTS 引擎解析(兼容基线⑥:两端逐位相同的核对对象)─────────────────────

    @Test
    fun `tts engine falls back to edge for deepseek and for custom endpoint without tts model`() {
        // DeepSeek 官方无 /audio/speech:OpenAI 兼容引擎改道 Edge
        assertEquals(
            TtsEngine.EDGE,
            resolveTtsEngineResolved(
                engine = TtsEngine.OPENAI_COMPATIBLE,
                ttsProviderResolved = ChatProvider.DEEPSEEK,
                customEndpointSameProvider = false,
                ttsModelBlank = false,
            ),
        )
        // 自定义端点同商跟随且未填 TTS 模型名:改道 Edge
        assertEquals(
            TtsEngine.EDGE,
            resolveTtsEngineResolved(
                engine = TtsEngine.OPENAI_COMPATIBLE,
                ttsProviderResolved = ChatProvider.CUSTOM,
                customEndpointSameProvider = true,
                ttsModelBlank = true,
            ),
        )
        // 自定义端点但填了 TTS 模型名(或显式 TTS 服务商):按所选引擎走
        assertEquals(
            TtsEngine.OPENAI_COMPATIBLE,
            resolveTtsEngineResolved(
                engine = TtsEngine.OPENAI_COMPATIBLE,
                ttsProviderResolved = ChatProvider.CUSTOM,
                customEndpointSameProvider = true,
                ttsModelBlank = false,
            ),
        )
        // 显式 Edge 恒 Edge;其他服务商 OpenAI 兼容不变
        assertEquals(
            TtsEngine.EDGE,
            resolveTtsEngineResolved(TtsEngine.EDGE, ChatProvider.SILICONFLOW, false, false),
        )
        assertEquals(
            TtsEngine.OPENAI_COMPATIBLE,
            resolveTtsEngineResolved(TtsEngine.OPENAI_COMPATIBLE, ChatProvider.VOLCANO, false, true),
        )
    }

    // ── LLM 装配 ─────────────────────────────────────────────────────────

    @Test
    fun `llm assembly resolves catalog model and disables deep thinking for known providers`() {
        val a = buildLlmAssembly(
            provider = ChatProvider.SILICONFLOW,
            customBaseUrl = "",
            apiKey = "sk-1",
            llmModel = "Qwen/Qwen3.8-27B",
        )!!
        // 模型走目录解析(清单内原样) + 关深度思考(首句延迟治理,与手机
        // AIAvatarSdk.configure 同源);清单外落服务商默认
        assertEquals("Qwen/Qwen3.8-27B", a.config.model)
        assertTrue(a.config.extraBody.toString().contains("enable_thinking"))
        assertEquals("https://api.siliconflow.cn/v1", a.config.baseUrl)
        assertEquals(0.6f, a.config.temperature)
        assertEquals(
            // 清单外/留空 = 服务商默认(视觉优先)
            ChatProvider.SILICONFLOW.defaultLlmModel,
            buildLlmAssembly(ChatProvider.SILICONFLOW, "", "sk-1", "")!!.config.model,
        )
    }

    @Test
    fun `custom endpoint passes model and skips provider extraBody`() {
        val a = buildLlmAssembly(
            provider = ChatProvider.CUSTOM,
            customBaseUrl = "http://localhost:11434/v1/",
            apiKey = "k",
            llmModel = " my-local-model ",
        )!!
        assertEquals("my-local-model", a.config.model)
        // baseUrl 语义与两端原实现一致:只 trim 空白,不动尾斜杠
        assertEquals("http://localhost:11434/v1/", a.config.baseUrl)
        assertNull(a.config.extraBody) // 自定义端点不做服务商假设
    }

    @Test
    fun `custom endpoint blank model uses fallback placeholder or fails assembly`() {
        // XR 语义:llmConfigured 不校验模型名,空名用占位值装配(保持原行为)
        val a = buildLlmAssembly(
            provider = ChatProvider.CUSTOM,
            customBaseUrl = "http://x/v1",
            apiKey = "k",
            llmModel = "",
            blankModelFallback = "default",
        )!!
        assertEquals("default", a.config.model)
        // 手机语义:isConfigured 挡住空模型名,不给 fallback 即装配失败
        assertNull(
            buildLlmAssembly(
                provider = ChatProvider.CUSTOM,
                customBaseUrl = "http://x/v1",
                apiKey = "k",
                llmModel = "  ",
            ),
        )
    }

    // ── 音色解析 ─────────────────────────────────────────────────────────

    @Test
    fun `voice resolution passes custom through and applies catalog defaults`() {
        assertEquals("my-voice", resolveSessionVoice(ChatProvider.CUSTOM, " my-voice "))
        assertEquals(
            // 目录音色带服务商引用前缀(与 ChatConfig.resolvedVoice 同源)
            "FunAudioLLM/CosyVoice2-0.5B:anna",
            resolveSessionVoice(ChatProvider.SILICONFLOW, "anna"),
        )
        // 留空 = 服务商默认音色(facade 正本)
        assertTrue(resolveSessionVoice(ChatProvider.SILICONFLOW, "").isNotBlank())
    }
}
