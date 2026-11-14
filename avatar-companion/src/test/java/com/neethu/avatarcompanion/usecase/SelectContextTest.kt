package com.neethu.avatarcompanion.usecase

import com.neethu.avatarcompanion.ai.InMemorySharedPreferences
import com.neethu.avatarcompanion.session.FakeMessageDao
import com.neethu.avatarcompanion.session.FakeSessionDao
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SelectContext 用例(docs/xr-app-feature-port-plan.md §4.3):键名契约
 * (ai_context_id / ai_context_llm_sig)、启动采纳语义、身份轮换与删除语义。
 */
class SelectContextTest {

    private fun newUseCase(
        prefs: InMemorySharedPreferences = InMemorySharedPreferences(),
        messages: FakeMessageDao = FakeMessageDao(),
        sessions: FakeSessionDao = FakeSessionDao(),
        ids: MutableList<String> = mutableListOf(),
    ): Triple<SelectContext, InMemorySharedPreferences, MutableList<String>> {
        val provided = ArrayDeque(listOf("ctx-a", "ctx-b", "ctx-c", "ctx-d", "ctx-e"))
        val useCase = SelectContext(
            prefs,
            newId = {
                (provided.removeFirstOrNull() ?: "ctx-x").also { ids.add(it) }
            },
            messagesDao = messages,
            sessionsDao = sessions,
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        )
        return Triple(useCase, prefs, ids)
    }

    @Test
    fun `first launch persists a fresh context id without rotating`() {
        val (useCase, prefs, ids) = newUseCase()
        // 构造期即取一个随机 id(无存档路径)
        assertEquals(listOf("ctx-a"), ids)
        assertEquals("ctx-a", useCase.contextId)

        useCase.adoptInitialIdentity("SILICONFLOW|default")

        assertEquals("ctx-a", prefs.map["ai_context_id"])
        assertEquals("SILICONFLOW|default", prefs.map["ai_context_llm_sig"])
        assertEquals("SILICONFLOW|default", useCase.identitySig)
    }

    @Test
    fun `adopt keeps stored identity and never rotates on first launch`() {
        val prefs = InMemorySharedPreferences()
        prefs.map["ai_context_id"] = "stored-id"
        prefs.map["ai_context_llm_sig"] = "stored-sig"
        val (useCase, prefs2, ids) = newUseCase(prefs)

        useCase.adoptInitialIdentity("SILICONFLOW|default")

        // 有存档:沿用存档 id(不经生成器),签名只采纳不轮换(升级首启语义)
        assertTrue(ids.isEmpty())
        assertEquals("stored-id", useCase.contextId)
        assertEquals("stored-id", prefs2.map["ai_context_id"])
        assertEquals("stored-sig", useCase.identitySig)
    }

    @Test
    fun `switchTo persists and emits, newContext allocates a fresh id`() {
        val (useCase, prefs, ids) = newUseCase()

        useCase.switchTo("ctx-b")
        assertEquals("ctx-b", useCase.contextId)
        assertEquals("ctx-b", prefs.map["ai_context_id"])
        // switchTo 不新造 id(构造期已消费 ctx-a 一个)
        assertTrue(ids == listOf("ctx-a"))

        val fresh = useCase.newContext()
        assertEquals("ctx-b", fresh) // 构造期已消费 ctx-a
        assertEquals("ctx-b", useCase.contextId)
        assertEquals(listOf("ctx-a", "ctx-b"), ids)
        assertEquals("ctx-b", prefs.map["ai_context_id"])
    }

    @Test
    fun `identity change with stored signature rotates to a new context`() {
        val (useCase, prefs, ids) = newUseCase()
        useCase.adoptInitialIdentity("SILICONFLOW|A")

        val rotated = useCase.onIdentityChanged("DEEPSEEK|deepseek-chat")

        assertTrue(rotated)
        assertNotEquals("ctx-a", useCase.contextId)
        assertEquals("DEEPSEEK|deepseek-chat", useCase.identitySig)
        assertEquals("DEEPSEEK|deepseek-chat", prefs.map["ai_context_llm_sig"])
        // 构造期 ctx-a + 轮换 ctx-b
        assertEquals(listOf("ctx-a", "ctx-b"), ids)
    }

    @Test
    fun `same signature and missing signature never rotate`() {
        val (useCase, _, ids) = newUseCase()
        useCase.adoptInitialIdentity("SILICONFLOW|A")

        // 同签名重复保存(设置页微调语音/Key)不轮换
        assertTrue(!useCase.onIdentityChanged("SILICONFLOW|A"))
        assertEquals("ctx-a", useCase.contextId)
        assertTrue(ids == listOf("ctx-a"))

        // 未采纳(存档 null)只记录,不轮换
        val fresh = SelectContext(InMemorySharedPreferences(), newId = { "ctx-n" })
        assertTrue(!fresh.onIdentityChanged("SILICONFLOW|A"))
        assertEquals("ctx-n", fresh.contextId)
        assertEquals("SILICONFLOW|A", fresh.identitySig)
    }

    @Test
    fun `deleteContext removes room rows and rotates when current`() = runTest {
        val messages = FakeMessageDao()
        val sessions = FakeSessionDao()
        val (useCase, _, _) = newUseCase(messages = messages, sessions = sessions)
        useCase.adoptInitialIdentity("SIG")
        val current = useCase.contextId
        messages.rows += com.neethu.orchestrator.history.MessageEntity(
            sessionId = current, role = "USER", content = "hi", createdAt = 1L,
        )
        sessions.rows[current] = com.neethu.orchestrator.history.SessionEntity(id = current)

        useCase.deleteContext(current)

        assertTrue(messages.rows.none { it.sessionId == current })
        assertNull(sessions.rows[current])
        // 删当前上下文 → 自动新建(旧 id 不可再进)
        assertNotEquals(current, useCase.contextId)
    }

    @Test
    fun `deleteContext of another context keeps the current one`() = runTest {
        val messages = FakeMessageDao()
        val sessions = FakeSessionDao()
        val (useCase, _, _) = newUseCase(messages = messages, sessions = sessions)
        useCase.adoptInitialIdentity("SIG")
        val current = useCase.contextId
        val other = "ctx-other"
        messages.rows += com.neethu.orchestrator.history.MessageEntity(
            sessionId = other, role = "USER", content = "hi", createdAt = 1L,
        )

        useCase.deleteContext(other)

        assertTrue(messages.rows.none { it.sessionId == other })
        assertEquals(current, useCase.contextId)
    }

    @Test
    fun `restoreIdentity rolls back id and signature without rotating`() {
        val (useCase, prefs, ids) = newUseCase()
        useCase.adoptInitialIdentity("SILICONFLOW|A")
        val original = useCase.contextId

        // 模拟保存链应用期:签名变化 → 轮换落盘新 id/新签名
        assertTrue(useCase.onIdentityChanged("DEEPSEEK|deepseek-chat"))
        assertNotEquals(original, useCase.contextId)

        // 失败臂:按保存前快照还原(内存 + SP 两键一并,不触发轮换)
        useCase.restoreIdentity(original, "SILICONFLOW|A")

        assertEquals(original, useCase.contextId)
        assertEquals(original, prefs.map["ai_context_id"])
        assertEquals("SILICONFLOW|A", useCase.identitySig)
        assertEquals("SILICONFLOW|A", prefs.map["ai_context_llm_sig"])
        // 还原不新造 id(构造期 ctx-a + 轮换 ctx-b,无第三个)
        assertEquals(listOf("ctx-a", "ctx-b"), ids)
        // 还原后重试保存旧配置:签名与存档一致,不再轮换
        assertTrue(!useCase.onIdentityChanged("SILICONFLOW|A"))
        assertEquals(original, useCase.contextId)
    }

    @Test
    fun `restoreIdentity with null signature only rolls back the id`() {
        val (useCase, prefs, _) = newUseCase()
        useCase.adoptInitialIdentity("SIG")
        val original = useCase.contextId
        assertTrue(useCase.onIdentityChanged("OTHER|model"))

        useCase.restoreIdentity(original, null)

        assertEquals(original, useCase.contextId)
        assertEquals(original, prefs.map["ai_context_id"])
        // 签名保持现状(调用方决定不动签名时)
        assertEquals("OTHER|model", prefs.map["ai_context_llm_sig"])
    }
}
