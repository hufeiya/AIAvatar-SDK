package com.neethu.avatarcompanion.usecase

import com.neethu.avatarcompanion.ai.AiChatPrefs
import com.neethu.avatarcompanion.ai.InMemorySharedPreferences
import com.neethu.avatarcompanion.ai.loadAiPrefs
import com.neethu.avatarcompanion.card.CardBindings
import com.neethu.avatarcompanion.card.CardLibrary
import com.neethu.avatarcompanion.card.getOrNull
import com.neethu.orchestrator.card.CharacterCardStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * UpdateAiSettings 用例(docs/xr-app-feature-port-plan.md §4.3)语义 ②:
 * LLM 服务商/模型身份变化 → 轮换上下文;语音或 Key 变化 → 不轮换;
 * 音色变化写回激活卡绑定(P2-3)。
 */
class UpdateAiSettingsTest {

    private fun cardLibraryWithActiveCard(prefs: InMemorySharedPreferences): Pair<CardLibrary, CharacterCardStore.Entry> {
        val dir = File.createTempFile("cards", "").let { it.delete(); File(it.absolutePath) }
        val library = CardLibrary(prefs, dir)
        val cardJson = """
            {"spec":"chara_card_v2","data":{"name":"Alice","first_mes":"Hi!"}}
        """.trimIndent()
        val entry = library.importBytes(cardJson.toByteArray()).getOrNull()!!
        library.setActive(entry.fileName)
        return library to entry
    }

    private fun newSettings(
        prefs: InMemorySharedPreferences = InMemorySharedPreferences(),
        contexts: SelectContext,
        bindings: CardBindings,
        activeFile: () -> String?,
    ): UpdateAiSettings = UpdateAiSettings(prefs, activeCardFile = activeFile, bindings = bindings, contexts = contexts)

    private fun basePrefs(): AiChatPrefs = AiChatPrefs(apiKeySiliconflow = "sk-test")

    @Test
    fun `llm provider or model change rotates the context`() {
        val prefs = InMemorySharedPreferences()
        val contexts = SelectContext(prefs, newId = { "ctx-${System.nanoTime()}" })
        contexts.adoptInitialIdentity(com.neethu.avatarcompanion.ai.llmIdentitySignature(basePrefs()))
        val before = contexts.contextId

        val settings = newSettings(prefs, contexts, CardBindings(prefs), activeFile = { null })

        // 换服务商 → 轮换
        val r1 = settings.apply(basePrefs().copy(provider = com.neethu.avatarcompanion.ai.AiProvider.DEEPSEEK), previous = basePrefs())
        assertTrue(r1.contextRotated)
        assertFalse(r1.contextId == before)

        // 换模型 → 轮换(签名 = 服务商|解析后模型名)
        val after1 = contexts.contextId
        val r2 = settings.apply(
            basePrefs().copy(provider = com.neethu.avatarcompanion.ai.AiProvider.DEEPSEEK, llmModel = "deepseek-v4-pro"),
            previous = basePrefs().copy(provider = com.neethu.avatarcompanion.ai.AiProvider.DEEPSEEK),
        )
        assertTrue(r2.contextRotated)
        assertFalse(r2.contextId == after1)
    }

    @Test
    fun `voice or key change does not rotate the context`() {
        val prefs = InMemorySharedPreferences()
        val contexts = SelectContext(prefs, newId = { "ctx-keep" })
        val base = basePrefs()
        contexts.adoptInitialIdentity(com.neethu.avatarcompanion.ai.llmIdentitySignature(base))
        val settings = newSettings(prefs, contexts, CardBindings(prefs), activeFile = { null })

        // 语音变化:不轮换,对话延续
        val r1 = settings.apply(base.copy(voice = "anna"), previous = base)
        assertFalse(r1.contextRotated)
        assertEquals("ctx-keep", r1.contextId)

        // Key 变化(同服务商同模型):不轮换
        val r2 = settings.apply(base.copy(apiKeySiliconflow = "sk-another"), previous = base)
        assertFalse(r2.contextRotated)
        assertEquals("ctx-keep", r2.contextId)

        // TTS 引擎/服务面变化:不轮换
        val r3 = settings.apply(base.copy(ttsSameProvider = false, ttsProvider = com.neethu.avatarcompanion.ai.AiProvider.OPENROUTER), previous = base)
        assertFalse(r3.contextRotated)
    }

    @Test
    fun `voice change writes back to the active card binding, blank voice keeps old binding`() {
        val prefs = InMemorySharedPreferences()
        val contexts = SelectContext(prefs, newId = { "ctx-keep" })
        val (library, entry) = cardLibraryWithActiveCard(prefs)
        val bindings = CardBindings(prefs)
        val base = basePrefs().copy(voice = "anna")
        library.setActive(entry.fileName)
        contexts.adoptInitialIdentity(com.neethu.avatarcompanion.ai.llmIdentitySignature(base))
        val settings = newSettings(prefs, contexts, bindings, activeFile = { library.activeFile })

        val r = settings.apply(base.copy(voice = "luna"), previous = base)

        assertFalse(r.contextRotated)
        // 卡激活期间改音色 = 记到该卡的「换人」档案
        assertEquals("luna", bindings.forCard(entry.fileName)?.voice)
        assertEquals("luna", loadAiPrefs(prefs).voice)

        // 与原实现一致:置回空音色走字段级合并,绑定维度保留(不清卡绑定)
        settings.apply(base.copy(voice = ""), previous = base.copy(voice = "luna"))
        assertEquals("luna", bindings.forCard(entry.fileName)?.voice)
    }

    @Test
    fun `voice change without an active card writes no binding`() {
        val prefs = InMemorySharedPreferences()
        val contexts = SelectContext(prefs, newId = { "ctx-keep" })
        val bindings = CardBindings(prefs)
        val base = basePrefs()
        contexts.adoptInitialIdentity(com.neethu.avatarcompanion.ai.llmIdentitySignature(base))
        val settings = newSettings(prefs, contexts, bindings, activeFile = { null })

        settings.apply(base.copy(voice = "anna"), previous = base)

        assertTrue(bindings.bindings.isEmpty())
        assertNotNull(contexts.identitySig)
        assertEquals("ctx-keep", contexts.contextId)
    }
}
