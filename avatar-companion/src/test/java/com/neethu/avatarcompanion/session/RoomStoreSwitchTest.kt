package com.neethu.avatarcompanion.session

import com.neethu.avatarcompanion.ai.session.ContextHandover
import com.neethu.orchestrator.history.ConversationMessageDao
import com.neethu.orchestrator.history.ConversationSessionDao
import com.neethu.orchestrator.history.InMemoryConversationStore
import com.neethu.orchestrator.history.MessageEntity
import com.neethu.orchestrator.history.RoomConversationStore
import com.neethu.orchestrator.history.SessionEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch

/**
 * 上下文切换的存储交接(docs/xr-app-feature-port-plan.md §4.3 语义 ③④):
 * RoomConversationStore 的「内存镜像读正本 + 异步落库」在切换时的等待/停止
 * 顺序与进程中断窗口。[ContextHandover] 契约(flush → close → build)以真实
 * RoomConversationStore + 可门控 DAO 验证(ioScope = 单线程真实 IO 调度器,
 * 与生产同形;在途写用 CountDownLatch 门控)。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomStoreSwitchTest {

    // AvatarSession 构造/关闭的播放回调经 Dispatchers.Main.immediate(orchestrator 测试同款)
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** 可门控消息 DAO:insert 在 [gate] 放行前阻塞(模拟磁盘写慢/在途写)。 */
    private class GatedMessageDao : ConversationMessageDao {
        val rows = ArrayList<MessageEntity>()
        private var nextId = 1L

        @Volatile
        var gate: CountDownLatch? = null

        override fun insert(message: MessageEntity) {
            gate?.await()
            synchronized(rows) { rows += message.copy(id = nextId++) }
        }

        override fun messagesFor(sessionId: String): List<MessageEntity> =
            synchronized(rows) { rows.filter { it.sessionId == sessionId }.sortedBy { it.id } }

        override fun deleteFor(sessionId: String) {
            synchronized(rows) { rows.removeAll { it.sessionId == sessionId } }
        }

        override fun countFor(sessionId: String): Int = synchronized(rows) {
            rows.count { it.sessionId == sessionId }
        }
    }

    private class RecordingSessionDao : ConversationSessionDao {
        val rows = LinkedHashMap<String, SessionEntity>()
        override fun upsert(session: SessionEntity) {
            rows[session.id] = session
        }

        override fun sessions(): List<SessionEntity> = rows.values.sortedByDescending { it.updatedAt }
        override fun delete(id: String) {
            rows.remove(id)
        }
    }

    /** ioScope 与生产同形:真实 IO 单线程串行(写顺序保证),写阻塞在门上不占测试线程。 */
    private fun store(
        messages: ConversationMessageDao,
        sessions: ConversationSessionDao,
        sessionId: String,
    ): RoomConversationStore = RoomConversationStore(
        sessions, messages, sessionId = sessionId, characterId = null,
        ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1)),
    )

    private fun sessionScope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Test
    fun `append updates the mirror immediately, dao write lands after flush`() = runTest {
        val messages = GatedMessageDao()
        val s = store(messages, RecordingSessionDao(), "ctx-1")

        val gate = CountDownLatch(1)
        messages.gate = gate
        s.appendUser("在途的一笔")

        // 内存镜像是读正本:同步可见,与落库进度无关
        assertEquals(listOf("在途的一笔"), s.messages().map { it.content })
        // 落库异步:门未放行前磁盘还没有这行(毫秒级丢尾巴窗口的来源)
        assertTrue(messages.rows.isEmpty())

        gate.countDown()
        s.flush() // 挂起等待在途写完成

        assertEquals(1, messages.rows.size)
        assertEquals("ctx-1", messages.rows.first().sessionId)
    }

    @Test
    fun `process kill without flush loses only the pending tail, earlier rows survive`() = runTest {
        val messages = GatedMessageDao()
        val s = store(messages, RecordingSessionDao(), "ctx-1")

        s.appendUser("已落库的整轮")
        s.flush()
        assertEquals(1, messages.rows.size)

        // 进程被杀模拟:最后一笔仍在途(门闭),镜像已可见 —— 此窗口内进程死亡
        // 即丢最后一笔(契约保留);此前已 flush 的行必在
        val pendingGate = CountDownLatch(1)
        messages.gate = pendingGate
        s.appendUser("最后的半句")
        assertEquals(2, s.messages().size) // 进程内读始终一致
        assertEquals(1, messages.rows.size)

        // flush(切换前冲刷)把窗口收口为零
        pendingGate.countDown()
        s.flush()
        assertEquals(2, messages.rows.size)
    }

    @Test
    fun `clear empties the mirror and the context rows asynchronously`() = runTest {
        val messages = GatedMessageDao()
        val sessions = RecordingSessionDao()
        val s = store(messages, sessions, "ctx-1")
        messages.gate = null
        s.appendUser("a")
        s.appendUser("b")
        s.flush()

        s.clear()

        assertTrue(s.messages().isEmpty())
        s.flush()
        assertEquals(0, messages.countFor("ctx-1"))
    }

    @Test
    fun `two contexts keep isolated history on shared room tables and reload by sessionId`() = runTest {
        val messages = GatedMessageDao()
        val sessions = RecordingSessionDao()
        val a = store(messages, sessions, "ctx-a")
        val b = store(messages, sessions, "ctx-b")
        messages.gate = null

        a.appendUser("A1")
        a.appendUser("A2")
        b.appendUser("B1")
        a.flush(); b.flush()

        // 两条上下文互不可见(镜像层)
        assertEquals(listOf("A1", "A2"), a.messages().map { it.content })
        assertEquals(listOf("B1"), b.messages().map { it.content })
        // clear 只动本上下文的行(DAO 层按 sessionId 删除)
        a.clear()
        a.flush()
        assertTrue(a.messages().isEmpty())
        assertEquals(1, b.messages().size)

        // 进程重启恢复:新 store 实例按 sessionId 从库懒加载,历史各归各
        val aReloaded = store(messages, sessions, "ctx-a")
        val bReloaded = store(messages, sessions, "ctx-b")
        assertTrue(aReloaded.messages().isEmpty())
        assertEquals(listOf("B1"), bReloaded.messages().map { it.content })
    }

    @Test
    fun `handover flushes the old store before closing and building the new session`() = runTest {
        val messages = GatedMessageDao()
        val s = store(messages, RecordingSessionDao(), "ctx-old")

        val oldSession = headlessSession(sessionScope(), s)
        oldSession.injectUserMessage("待落库的最后一笔")
        val gate = CountDownLatch(1)
        messages.gate = gate
        val order = mutableListOf<String>()
        val newSession = headlessSession(sessionScope(), store(messages, RecordingSessionDao(), "ctx-new"))

        val job = launch {
            ContextHandover.handOver(oldSession) {
                order += "build"
                newSession
            }
        }

        // 门未放行:handover 停在 flush(旧镜像落库 await),未进入 close/build
        runCurrent()
        assertTrue(order.isEmpty())
        assertTrue(messages.rows.isEmpty())

        // 放行 → flush 完成(磁盘与镜像一致)→ 才轮到 close/build
        gate.countDown()
        job.join()

        assertEquals(listOf("build"), order)
        assertEquals(1, messages.rows.size)
        assertEquals("待落库的最后一笔", messages.rows.first().content)
        // 交接产物:新会话挂的是新 contextId 的 store
        assertEquals(
            "ctx-new",
            (newSession.conversationStore as RoomConversationStore).sessionId,
        )
    }

    @Test
    fun `handover without a room store closes and builds immediately`() = runTest {
        val oldSession = headlessSession(sessionScope(), InMemoryConversationStore())
        oldSession.injectUserMessage("内存历史")
        val order = mutableListOf<String>()

        val next = ContextHandover.handOver(oldSession) {
            order += "build"
            headlessSession(sessionScope(), InMemoryConversationStore())
        }

        assertEquals(listOf("build"), order)
        assertEquals(1, oldSession.historyMessages().size) // 旧会话对象的历史仍在(已 close,不再写)
        assertTrue(next.historyMessages().isEmpty())
    }
}
