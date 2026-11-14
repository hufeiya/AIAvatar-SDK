package com.neethu.avatarcompanion.usecase

import com.neethu.avatarcompanion.ai.InMemorySharedPreferences
import com.neethu.avatarcompanion.card.CardBinding
import com.neethu.avatarcompanion.card.CardBindings
import com.neethu.avatarcompanion.card.CardLibrary
import com.neethu.avatarcompanion.card.LorebookLibrary
import com.neethu.avatarcompanion.card.getOrNull
import com.neethu.avatarcompanion.session.headlessSession
import com.neethu.orchestrator.history.InMemoryConversationStore
import com.neethu.orchestrator.session.AvatarSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * SelectCharacter 用例(docs/xr-app-feature-port-plan.md §4.3)语义 ①:
 * 切卡或取消激活清当前历史(无会话时延迟清理)、绑定恢复、开场白三策略与
 * 延迟激活补播。会话用真实 AvatarSession(headless,no-LLM),历史断言走
 * 真实 store —— 不 mock 会话语义。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SelectCharacterTest {

    // AvatarSession 的播放回调经 Dispatchers.Main.immediate(orchestrator 测试同款)
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** 一个用例 + 库 + 会话的完整装配(host 端口的录制版)。 */
    class Harness(
        val scope: CoroutineScope,
        prefs: InMemorySharedPreferences = InMemorySharedPreferences(),
    ) {
        val cards = CardLibrary(prefs, tempDir("cards"))
        val bindings = CardBindings(prefs)
        val lorebooks = LorebookLibrary(prefs, tempDir("lorebooks"))

        val voiceRestores = mutableListOf<String>()
        val modelRestores = mutableListOf<String>()
        val spoken = mutableListOf<String>()
        val clearedPromptOverrides = mutableListOf<String>()
        var knownModels: Collection<String> = listOf("m1.vrm")

        /** 会话缝指向的当前会话(null = 模拟 AI 未就绪)。 */
        var session: AvatarSession? = null

        val selectCharacter = SelectCharacter(
            cards = cards,
            bindings = bindings,
            lorebooks = lorebooks,
            sessionProvider = { session },
            voiceRestore = { voiceRestores += it },
            currentVoice = { "" },
            modelRestore = { modelRestores += it },
            knownModels = { knownModels },
            localize = { it.card },
            promptOverrideFor = { null },
            clearPromptOverride = { clearedPromptOverrides += it },
            speak = { _, text -> spoken += text },
            userAlias = { "你" },
        )

        fun importCard(name: String, greetings: List<String> = listOf("Hi!")) =
            cards.importBytes(
                """
                {"spec":"chara_card_v2","data":{"name":"$name","description":"A friendly guide.","first_mes":"${greetings.first()}","alternate_greetings":${greetings.drop(1).joinToString(",", "[", "]") { "\"$it\"" }}}}
                """.trimIndent().toByteArray(),
            ).getOrNull()!!

        fun newSession(): AvatarSession {
            val s = headlessSession(scope, InMemoryConversationStore())
            session = s
            return s
        }
    }

    private fun runHarness(test: suspend (Harness) -> Unit) = runTest {
        test(Harness(CoroutineScope(UnconfinedTestDispatcher(testScheduler))))
    }

    companion object {
        private fun tempDir(name: String): File = Files.createTempDirectory(name).toFile()
    }

    @Test
    fun `activate clears current history and applies card persona and lorebook`() = runHarness { h ->
        val s = h.newSession()
        s.injectUserMessage("上一段对话")
        assertEquals(1, s.historyMessages().size)
        val entry = h.importCard("Alice", listOf("你好，我是爱丽丝。"))

        h.selectCharacter.activate(entry)

        // ① 切卡清当前历史
        assertTrue(s.historyMessages().isEmpty())
        // 卡人设进会话(装配器拼装卡 description 等人设字段)
        assertTrue(s.systemPrompt.contains("A friendly guide."))
        // 无绑定开场白(仅默认) → 直接朗读
        assertEquals(listOf("你好，我是爱丽丝。"), h.spoken)
    }

    @Test
    fun `deactivate clears card persona, history and falls back to global lorebook`() = runHarness { h ->
        val s = h.newSession()
        val bookJson = """{"name":"g","entries":[{"keys":["a"],"content":"global note","constant":true}]}"""
        h.lorebooks.import(bookJson.toByteArray(), "global-book")
        h.lorebooks.setGlobal("global-book.json")
        val entry = h.importCard("Alice")
        h.selectCharacter.activate(entry)
        assertTrue(h.lorebooks.boundFile(entry.fileName) == null)
        s.injectUserMessage("激活后的对话")
        assertEquals(1, s.historyMessages().size)

        h.selectCharacter.deactivate()

        // 取消激活:清人设 + 清历史 + 世界书回退全局
        assertEquals("", s.systemPrompt)
        assertTrue(s.historyMessages().isEmpty())
        assertEquals("global note", s.lorebook?.entries?.firstOrNull()?.content)
        assertNull(h.selectCharacter.activeFileValue)
    }

    @Test
    fun `activate without a session defers, replay clears history then speaks`() = runHarness { h ->
        // AI 未就绪(无会话)时切卡
        val entry = h.importCard("Alice", listOf("你好，我是爱丽丝。"))
        h.selectCharacter.activate(entry)

        // 只记延迟激活意图,不动会话(会话也还不存在)
        assertEquals(entry.fileName, h.selectCharacter.pendingGreeting.value)

        // 会话就绪:补播 = 延迟激活的真正生效时刻,此刻补上跳过的清历史
        val store = InMemoryConversationStore()
        store.appendUser("上一角色的旧历史")
        val s = headlessSession(h.scope, store)
        h.session = s

        h.selectCharacter.onSessionAvailable(s)

        assertTrue(s.historyMessages().isEmpty()) // 补清历史:旧上下文历史不泄漏进新角色
        assertTrue(s.systemPrompt.contains("A friendly guide."))
        assertEquals(listOf("你好，我是爱丽丝。"), h.spoken)
        assertNull(h.selectCharacter.pendingGreeting.value)
    }

    @Test
    fun `regular session rebuild replays persona without clearing history`() = runHarness { h ->
        val entry = h.importCard("Alice", listOf("你好。"))
        h.selectCharacter.activate(entry) // 无会话 → 延迟
        val store = InMemoryConversationStore()
        store.appendUser("配置微调前的对话")
        val s = headlessSession(h.scope, store)
        h.session = s
        h.selectCharacter.onSessionAvailable(s) // 消费延迟意图
        store.appendUser("新角色下的对话")
        assertEquals(1, s.historyMessages().size)

        // 常规重建(配置微调/换音色):重放卡人设但不清历史
        val rebuilt = headlessSession(h.scope, store)
        h.session = rebuilt
        h.selectCharacter.onSessionAvailable(rebuilt)

        assertTrue(rebuilt.systemPrompt.contains("A friendly guide."))
        assertEquals(1, rebuilt.historyMessages().size)
    }

    @Test
    fun `activate is a no-op for the already active card`() = runHarness { h ->
        val s = h.newSession()
        val entry = h.importCard("Alice")
        h.selectCharacter.activate(entry)
        s.injectUserMessage("对话中")
        h.spoken.clear()

        h.selectCharacter.activate(entry)

        // 同卡重复激活不动会话(不清历史、不重播开场白)
        assertEquals(1, s.historyMessages().size)
        assertTrue(h.spoken.isEmpty())
    }

    @Test
    fun `activate restores bound voice and model from the card archive`() = runHarness { h ->
        h.newSession()
        val entry = h.importCard("Alice")
        h.bindings.update(entry.fileName, CardBinding(voice = "anna", modelFile = "m1.vrm"))

        h.selectCharacter.activate(entry)

        assertEquals(listOf("anna"), h.voiceRestores)
        assertEquals(listOf("m1.vrm"), h.modelRestores)
    }

    @Test
    fun `bound model missing from host files is not restored`() = runHarness { h ->
        h.newSession()
        val entry = h.importCard("Alice")
        h.bindings.update(entry.fileName, CardBinding(modelFile = "deleted.vrm"))
        h.knownModels = listOf("m1.vrm")

        h.selectCharacter.activate(entry)

        assertTrue(h.modelRestores.isEmpty())
    }

    @Test
    fun `multiple greetings with no choice opens the chooser, choosing speaks and remembers`() = runHarness { h ->
        val s = h.newSession()
        val entry = h.importCard("Alice", listOf("默认开场白", "备选甲", "备选乙"))

        h.selectCharacter.activate(entry)

        // 备选 >1 且从未选过 → 弹层意图,不擅自朗读
        assertEquals(entry.fileName, h.selectCharacter.greetingChooser.value)
        assertTrue(h.spoken.isEmpty())

        h.selectCharacter.chooseGreeting("备选甲")

        // 朗读 + 选择记忆(P2-3:1..n=备选下标写回卡绑定)
        assertEquals(listOf("备选甲"), h.spoken)
        assertEquals(1, h.bindings.forCard(entry.fileName)?.greetingIndex)
        assertNull(h.selectCharacter.greetingChooser.value)
    }

    @Test
    fun `deleting the active card clears session state and unbinds lorebook`() = runHarness { h ->
        val s = h.newSession()
        val entry = h.importCard("Alice")
        h.selectCharacter.activate(entry)
        h.lorebooks.import(
            """{"name":"b","entries":[{"keys":["x"],"content":"book","constant":true}]}""".toByteArray(),
            "alice-book",
        )
        h.lorebooks.bindCard(entry.fileName, "alice-book.json")
        s.injectUserMessage("对话")

        h.selectCharacter.deleteCard(h.cards.cards.first { it.fileName == entry.fileName })

        // 卡库删除(激活态随库清空)+ 绑定/覆盖清理 + 世界书解绑(书本体保留)
        assertTrue(h.cards.cards.isEmpty())
        assertNull(h.bindings.forCard(entry.fileName))
        assertTrue(h.clearedPromptOverrides.contains(entry.fileName))
        assertNull(h.lorebooks.boundFile(entry.fileName))
        assertTrue(h.lorebooks.entries.isNotEmpty())
        // 会话侧:清人设 + 清历史 + 回退全局
        assertEquals("", s.systemPrompt)
        assertTrue(s.historyMessages().isEmpty())
    }
}
