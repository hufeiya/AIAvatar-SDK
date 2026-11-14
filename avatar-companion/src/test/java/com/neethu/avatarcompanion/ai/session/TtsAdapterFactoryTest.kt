package com.neethu.avatarcompanion.ai.session

import com.neethu.aiadapter.bailian.BailianTtsAdapter
import com.neethu.aiadapter.edge.EdgeTtsAdapter
import com.neethu.aiadapter.openai.OpenAiCompatibleTtsAdapter
import com.neethu.aiadapter.volcengine.VolcanoEngineTtsAdapter
import com.neethu.corelib.Lang
import com.neethu.orchestrator.facade.ChatProvider
import com.neethu.orchestrator.facade.TtsEngine
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 共享 TTS 适配器工厂的分支表（与 orchestrator facade AIAvatarSdk.configure 的
 * 工厂同源，XrBrainHost.buildTtsAdapter 已改委托本工厂）：逐服务商锁定适配器
 * 类型，防止两端分支漂移。
 */
class TtsAdapterFactoryTest {

    @Test
    fun `edge engine ignores provider endpoint and key`() {
        for (provider in ChatProvider.entries) {
            val adapter = createTtsAdapter(
                engine = TtsEngine.EDGE,
                provider = provider,
                baseUrl = "https://ignored/v1",
                apiKey = "",
                lang = Lang.ZH,
            )
            assertTrue("EDGE 引擎一律 EdgeTtsAdapter($provider)", adapter is EdgeTtsAdapter)
        }
    }

    @Test
    fun `openai compatible engine routes each provider to its adapter`() {
        fun adapter(provider: ChatProvider) = createTtsAdapter(
            engine = TtsEngine.OPENAI_COMPATIBLE,
            provider = provider,
            baseUrl = "https://resolved-endpoint/v1",
            apiKey = "resolved-key",
            lang = Lang.ZH,
        )
        assertTrue(adapter(ChatProvider.SILICONFLOW) is OpenAiCompatibleTtsAdapter)
        assertTrue(adapter(ChatProvider.VOLCANO) is VolcanoEngineTtsAdapter)
        assertTrue(adapter(ChatProvider.OPENROUTER) is OpenAiCompatibleTtsAdapter)
        assertTrue(adapter(ChatProvider.BAILIAN) is BailianTtsAdapter)
        // ttsEngineResolved 已把 DeepSeek 归入 EDGE 分支，此臂编译期兜底不可达
        assertTrue(adapter(ChatProvider.DEEPSEEK) is EdgeTtsAdapter)
        assertTrue(adapter(ChatProvider.CUSTOM) is OpenAiCompatibleTtsAdapter)
    }

    @Test
    fun `adapter text language follows the lang parameter`() {
        // 仅验证两种语言都能装配（文案目录映射在 facade edgeTtsTexts/volcanoTtsTexts）
        for (lang in listOf(Lang.ZH, Lang.EN)) {
            assertTrue(
                createTtsAdapter(TtsEngine.EDGE, ChatProvider.SILICONFLOW, "https://x/v1", "", lang) is EdgeTtsAdapter,
            )
            assertTrue(
                createTtsAdapter(TtsEngine.OPENAI_COMPATIBLE, ChatProvider.VOLCANO, "https://x/v1", "k", lang)
                    is VolcanoEngineTtsAdapter,
            )
        }
    }
}
