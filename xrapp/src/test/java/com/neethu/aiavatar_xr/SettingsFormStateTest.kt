package com.neethu.aiavatar_xr

import com.neethu.avatarcompanion.ai.AiChatPrefs
import com.neethu.avatarcompanion.ai.AiProvider
import com.neethu.orchestrator.facade.TtsEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置页 AI 表单草稿状态锁(阶段2 分片3,SettingsFormState.kt):遮罩不泄
 * 明文、循环越界回绕、mergeInto 对 AiChatPrefs 全字段对拍(五字段取草稿、
 * 其余逐位等于 base)、CUSTOM 才显示 customBaseUrl。纯 JVM,零 Android 依赖。
 */
class SettingsFormStateTest {

    /** 六商各配一把可辨识的 Key 的 base(路由对拍用)。 */
    private fun keyedBase(
        provider: AiProvider = AiProvider.SILICONFLOW,
        voice: String = "",
    ): AiChatPrefs = AiChatPrefs(
        provider = provider,
        apiKeySiliconflow = "sk-siliconflow-key-000",
        apiKeyVolcano = "ark-volcano-key-000000",
        apiKeyVolcanoTts = "volcano-tts-key-00",
        apiKeyOpenrouter = "sk-or-openrouter-000000",
        apiKeyDeepseek = "sk-deepseek-key-0000",
        apiKeyBailian = "sk-bailian-key-00000",
        customBaseUrl = "https://old.example/v1",
        apiKeyCustom = "sk-custom-key-00000",
        voice = voice,
    )

    // ── maskSecret:空值/短串/长串均不泄露明文(计划 §6.3)──────────────────────

    @Test
    fun `maskSecret on blank shows unconfigured`() {
        assertEquals("未配置", SettingsFormState.maskSecret(""))
        assertEquals("未配置", SettingsFormState.maskSecret("   "))
    }

    @Test
    fun `maskSecret on short secret reports length only`() {
        // 短串(<8)只报长度:若示尾 2 位等于回显大半明文
        val masked = SettingsFormState.maskSecret("abc")
        assertEquals("已配置(长度 3)", masked)
        assertFalse(masked.contains("abc"))
    }

    @Test
    fun `maskSecret on long secret shows length and last two chars only`() {
        val secret = "sk-abcdef-wxyz-1234567890ab"
        val masked = SettingsFormState.maskSecret(secret)
        assertEquals("已配置(长度 27,尾 2 位:…ab)", masked)
        assertFalse("整串明文不得出现", masked.contains(secret))
        assertFalse("去掉尾 2 位的主体也不得出现", masked.contains(secret.dropLast(2)))
    }

    @Test
    fun `maskSecret via instance reads current provider key draft`() {
        val state = SettingsFormState.from(keyedBase())
        assertEquals("已配置(长度 22,尾 2 位:…00)", state.maskSecret())
        state.setApiKey("")
        assertEquals("未配置", state.maskSecret())
    }

    // ── provider 循环:越界回绕 + Key 按新商重载快照值 ──────────────────────────

    @Test
    fun `provider cycle wraps around both directions`() {
        val state = SettingsFormState.from(keyedBase(provider = AiProvider.SILICONFLOW))
        assertEquals(AiProvider.SILICONFLOW, state.provider)
        // 正向走到尾再回绕一圈
        repeat(AiProvider.entries.size) { state.cycleProvider(1) }
        assertEquals("正向一整圈回到起点", AiProvider.SILICONFLOW, state.provider)
        // 反向越界回绕:首项 ‹ = 末项
        state.cycleProvider(-1)
        assertEquals(AiProvider.CUSTOM, state.provider)
        state.cycleProvider(1)
        assertEquals(AiProvider.SILICONFLOW, state.provider)
    }

    @Test
    fun `provider switch re-routes key draft from loaded snapshot`() {
        val state = SettingsFormState.from(keyedBase())
        assertEquals("sk-siliconflow-key-000", state.apiKey)
        state.setApiKey("unsaved-edit")
        state.cycleProvider(1)  // → VOLCANO:Key 重载为快照的方舟 Key(未保存输入不跟随)
        assertEquals(AiProvider.VOLCANO, state.provider)
        assertEquals("ark-volcano-key-000000", state.apiKey)
        state.cycleProvider(-1)  // 回 SILICONFLOW:同样是快照值,编辑不保留
        assertEquals("sk-siliconflow-key-000", state.apiKey)
    }

    @Test
    fun `provider label and key label follow catalog`() {
        val state = SettingsFormState.from(keyedBase(provider = AiProvider.VOLCANO))
        assertEquals("火山引擎", state.providerDisplay)
        assertEquals("火山方舟 API Key（大模型用）", state.keyLabel)
        assertEquals("ark-...", state.keyHint)
    }

    // ── 模型循环:留空默认项 + 越界回绕 + CUSTOM 键盘自由输入 ────────────────────

    @Test
    fun `llm model cycle includes leave-empty default and wraps`() {
        val state = SettingsFormState.from(keyedBase(provider = AiProvider.SILICONFLOW))
        val options = state.llmModelOptions
        assertEquals("首项=留空默认", "", options.first())
        assertEquals("其余=目录清单", AiProvider.SILICONFLOW.llmModels, options.drop(1))
        assertTrue(options.size >= 2)
        // 留空 › 首个清单模型;首个 ‹ 回到留空;末项 › 回绕到留空
        state.cycleLlmModel(1)
        assertEquals(AiProvider.SILICONFLOW.llmModels.first(), state.llmModel)
        state.cycleLlmModel(-1)
        assertEquals("", state.llmModel)
        state.setLlmModel(AiProvider.SILICONFLOW.llmModels.last())
        state.cycleLlmModel(1)
        assertEquals("", state.llmModel)
    }

    @Test
    fun `llm model echo resolves stale or blank to provider default`() {
        val state = SettingsFormState.from(keyedBase(provider = AiProvider.SILICONFLOW))
        assertEquals("留空=默认", state.llmModelDisplay)
        // 跨商残留:显示解析后模型(resolveLlmModel 落服务商默认,与手机下拉一致)
        state.setLlmModel("doubao-leftover-from-volcano")
        assertEquals(AiProvider.SILICONFLOW.defaultLlmModel, state.llmModelDisplay)
    }

    @Test
    fun `custom provider uses keyboard input instead of cycle`() {
        val state = SettingsFormState.from(keyedBase(provider = AiProvider.CUSTOM))
        assertTrue(state.llmModelKeyboardInput)
        assertFalse("CUSTOM 不走循环,模型名键盘自由输入", state.cycleLlmModel(1))
        state.setLlmModel("my-relay-model")
        assertEquals("my-relay-model", state.llmModel)
        assertEquals("CUSTOM 透传显示原值", "my-relay-model", state.llmModelDisplay)
    }

    // ── customBaseUrl:仅 CUSTOM 显示 ───────────────────────────────────────────

    @Test
    fun `custom base url visible only for CUSTOM`() {
        for (p in AiProvider.entries) {
            val state = SettingsFormState.from(keyedBase(provider = p))
            assertEquals("provider=$p", p == AiProvider.CUSTOM, state.customBaseUrlVisible)
        }
    }

    // ── 音色循环:留空默认项 + 存储引用带前缀 + 越界回绕 ─────────────────────────

    @Test
    fun `voice cycle includes leave-empty default and stores composed refs`() {
        val state = SettingsFormState.from(keyedBase(provider = AiProvider.SILICONFLOW))
        val options = state.voiceOptions
        assertEquals("首项=留空默认", "", options.first())
        assertEquals(
            "其余=目录音色按 composeVoiceRef 拼完整引用",
            AiProvider.SILICONFLOW.voices.map {
                com.neethu.orchestrator.facade.composeVoiceRef(AiProvider.SILICONFLOW.sdk, it)
            },
            options.drop(1),
        )
        assertEquals("留空=默认", state.voiceDisplay)
        state.cycleVoice(1)
        assertEquals("FunAudioLLM/CosyVoice2-0.5B:alex", state.voice)
        state.cycleVoice(-1)
        assertEquals("", state.voice)
        // 反向越界回绕:留空 ‹ = 末项(目录最后一音色)
        state.cycleVoice(-1)
        assertEquals(
            "FunAudioLLM/CosyVoice2-0.5B:" + AiProvider.SILICONFLOW.voices.last(),
            state.voice,
        )
    }

    @Test
    fun `voice list follows resolved TTS provider not form LLM provider`() {
        // 用户场景锁定(2026-11-28):LLM=DeepSeek(目录音色为空)+TTS=火山
        // (ttsSameProvider=false)——旧实现按 LLM 服务商出清单,只剩「留空」
        // 一项;现按解析后 TTS 服务商出清单,火山官方 2.0 全量音色可循环
        val base = keyedBase(provider = AiProvider.DEEPSEEK).copy(
            ttsSameProvider = false,
            ttsProvider = AiProvider.VOLCANO,
        )
        val state = SettingsFormState.from(base)
        val options = state.voiceOptions
        assertEquals("留空 + 火山 2.0 全量 91 音色", 92, options.size)
        assertEquals("火山无引用前缀,存储值=短 id", "zh_female_vv_uranus_bigtts", options[1])
        state.cycleVoice(1)
        assertEquals("zh_female_vv_uranus_bigtts", state.voice)
        assertEquals("显示名出官方名称表", "Vivi 2.0", state.voiceDisplay)
        assertTrue("提示行标注清单来源", state.voiceHint.contains("火山引擎"))
        // 一整圈回绕回「留空」(现处 idx 1,再走 91 步回 idx 0)
        repeat(91) { state.cycleVoice(1) }
        assertEquals("", state.voice)
    }

    @Test
    fun `voice list falls back to Edge catalog when engine resolves to Edge`() {
        // LLM=DeepSeek 同商跟随:resolveTtsEngineResolved 整体回落 Edge
        // (免 Key),音色清单照 Edge 免费目录出——与手机端同款分支
        val base = keyedBase(provider = AiProvider.DEEPSEEK)
        val state = SettingsFormState.from(base)
        val options = state.voiceOptions
        assertEquals(
            listOf("") + com.neethu.orchestrator.facade.EdgeTtsCatalog.voices.map { it.first },
            options,
        )
        state.cycleVoice(1)
        assertEquals(com.neethu.orchestrator.facade.EdgeTtsCatalog.DEFAULT_VOICE, state.voice)
        assertEquals(
            "Edge 音色回显目录显示名",
            com.neethu.orchestrator.facade.EdgeTtsCatalog.voices.first { it.first == state.voice }.second,
            state.voiceDisplay,
        )
        assertTrue(state.voiceHint.contains("Edge-TTS"))
    }

    // ── mergeInto:五字段覆盖,其余全字段逐位等于 base ───────────────────────────

    @Test
    fun `mergeInto overrides five fields and preserves every other field`() {
        val base = AiChatPrefs(
            provider = AiProvider.VOLCANO,
            llmModel = "doubao-old",
            apiKeySiliconflow = "sk-siliconflow-key-000",
            apiKeyVolcano = "ark-volcano-key-000000",
            apiKeyVolcanoTts = "volcano-tts-key-00",
            apiKeyOpenrouter = "sk-or-openrouter-000000",
            apiKeyDeepseek = "sk-deepseek-key-0000",
            apiKeyBailian = "sk-bailian-key-00000",
            customBaseUrl = "https://old.example/v1",
            apiKeyCustom = "sk-custom-key-00000",
            ttsSameProvider = false,
            ttsProvider = AiProvider.OPENROUTER,
            ttsModel = "seed-tts-2.0",
            ttsEngine = TtsEngine.EDGE,
            voice = "old-voice",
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
        val draft = SettingsFormState.from(base)
        draft.cycleProvider(1)                    // VOLCANO → OPENROUTER,Key 重载快照值
        draft.setApiKey("or-new-key-0000000")
        draft.setLlmModel("google/gemini-x")
        draft.setCustomBaseUrl("https://new.example/v1")  // 非 CUSTOM 行隐藏,值仍随草稿走
        draft.cycleVoice(1)

        val merged = draft.mergeInto(base)

        // 五字段取草稿值
        assertEquals(AiProvider.OPENROUTER, merged.provider)
        assertEquals("google/gemini-x", merged.llmModel)
        assertEquals("https://new.example/v1", merged.customBaseUrl)
        assertEquals("or-new-key-0000000", merged.apiKeyFor(AiProvider.OPENROUTER))
        assertEquals("Key 按当前商路由进对应槽位", "or-new-key-0000000", merged.apiKeyOpenrouter)
        assertEquals(draft.voice, merged.voice)
        // 其余字段(其余 Key 槽 + TTS 配置 + 全部工具开关)逐位等于 base
        assertEquals("sk-siliconflow-key-000", merged.apiKeySiliconflow)
        assertEquals("ark-volcano-key-000000", merged.apiKeyVolcano)
        assertEquals("volcano-tts-key-00", merged.apiKeyVolcanoTts)
        assertEquals("sk-deepseek-key-0000", merged.apiKeyDeepseek)
        assertEquals("sk-bailian-key-00000", merged.apiKeyBailian)
        assertEquals("sk-custom-key-00000", merged.apiKeyCustom)
        assertEquals(false, merged.ttsSameProvider)
        assertEquals(AiProvider.OPENROUTER, merged.ttsProvider)
        assertEquals("seed-tts-2.0", merged.ttsModel)
        assertEquals(TtsEngine.EDGE, merged.ttsEngine)
        assertEquals(false, merged.llmCamera)
        assertEquals(false, merged.agentTools)
        assertEquals(true, merged.observeCamera)
        assertEquals(true, merged.readClipboard)
        assertEquals(false, merged.llmMove)
        assertEquals(false, merged.memory)
        assertEquals(false, merged.memoryAutoExtract)
        assertEquals(false, merged.accessoryTools)
        assertEquals(true, merged.fxTools)
        assertEquals(false, merged.activityTools)
        assertEquals(false, merged.autonomy)
        assertEquals(false, merged.greetings)
        assertEquals(false, merged.thoughtBubble)
        assertEquals(false, merged.historySummary)
    }

    @Test
    fun `mergeInto without edits round-trips to the base snapshot`() {
        // 无编辑直接提交 = 原配置整份往返(工具开关等不被表单误改)
        val base = keyedBase(provider = AiProvider.DEEPSEEK).copy(
            ttsSameProvider = false,
            ttsProvider = AiProvider.BAILIAN,
            memory = false,
            fxTools = true,
        )
        val merged = SettingsFormState.from(base).mergeInto(base)
        assertEquals(base, merged)
    }

    // ── toLogSummary:无 Key 明文 ───────────────────────────────────────────────

    @Test
    fun `toLogSummary never contains plaintext key`() {
        val state = SettingsFormState.from(keyedBase(provider = AiProvider.BAILIAN))
        val summary = state.toLogSummary()
        assertTrue(summary.contains("provider=BAILIAN"))
        assertTrue(summary.contains("key=已配置"))
        for (secret in listOf(
            "sk-bailian-key-00000",
            "sk-siliconflow-key-000",
            "ark-volcano-key-000000",
            "sk-or-openrouter-000000",
            "sk-deepseek-key-0000",
            "sk-custom-key-00000",
        )) {
            assertFalse("日志不得出现 Key 明文:$secret", summary.contains(secret))
        }
        // customBaseUrl 只报有无,不落具体值
        assertFalse(summary.contains("https://"))
    }

    @Test
    fun `toLogSummary marks blank values explicitly`() {
        val state = SettingsFormState.from(AiChatPrefs(provider = AiProvider.CUSTOM))
        val summary = state.toLogSummary()
        assertTrue(summary.contains("llmModel=留空"))
        assertTrue(summary.contains("customBaseUrl=空"))
        assertTrue(summary.contains("key=未配置"))
        assertTrue(summary.contains("voice=留空"))
    }
}
