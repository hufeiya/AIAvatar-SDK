package com.neethu.orchestrator.history

import com.neethu.aiadapter.model.ChatMessage
import com.neethu.aiadapter.model.ChatRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [ConversationStore] 的 Room 实现（任务 3）——历史落库，进程重启可恢复。
 *
 * 设计取舍：
 * - [ConversationStore] 接口是同步的（AvatarSession 组装请求时同步读），写库
 *   却是异步的：内存镜像 [mirror] 是读路径的事实来源，追加/清空先动镜像，
 *   再经 [ioScope]（默认单线程串行）后台落库。进程存活期内读写顺序一致；
 *   仅进程被杀时最后一笔写库可能丢失（毫秒级窗口，demo 场景可接受）。
 * - 首次访问用 [runBlocking] 从库里懒加载一次（一次会话只发生一回，几十行
 *   的小查询，阻塞可忽略）；此后读路径不再碰库。
 * - 每次追加顺手 upsert 会话行（updatedAt/characterId），上下文列表由此按
 *   「最近使用」排序。
 *
 * @param ioScope 落库协程域；默认 `Dispatchers.IO` 限并发 1 以保证写入顺序。
 *   测试注入 `Dispatchers.Unconfined` 即可同步断言 DAO 状态。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomConversationStore(
    private val sessionDao: ConversationSessionDao,
    private val messageDao: ConversationMessageDao,
    /** 上下文 id（集成方持久化；demo 存 demo_settings 的 ai_context_id）。 */
    val sessionId: String,
    /** 信息性字段：最近使用该上下文时的卡片标识，随会话行落库。 */
    val characterId: String? = null,
    private val ioScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1)),
) : ConversationStore {

    private val lock = Any()
    private val mirror = ArrayDeque<ChatMessage>()
    private var loaded = false

    /**
     * 最近一笔入队的落库写(ioScope 串行,join 它即等价于等完全部在途写)。
     * [flush] 的 await 缝(docs/xr-app-feature-port-plan.md §4.3「切换需明确
     * 等待/停止顺序」)。
     */
    private var lastWrite: Job? = null

    override fun messages(): List<ChatMessage> = synchronized(lock) {
        ensureLoaded()
        mirror.toList()
    }

    override fun appendUser(text: String) = append(ChatMessage(ChatRole.USER, text))

    override fun appendAssistant(text: String) = append(ChatMessage(ChatRole.ASSISTANT, text))

    override fun clear() {
        val job: Job
        synchronized(lock) {
            ensureLoaded()
            mirror.clear()
            job = ioScope.launch { messageDao.deleteFor(sessionId) }
            lastWrite = job
        }
    }

    private fun append(message: ChatMessage) {
        val job: Job
        synchronized(lock) {
            ensureLoaded()
            mirror.addLast(message)
            val row = MessageEntity(
                sessionId = sessionId,
                role = message.role.name,
                content = message.content,
                createdAt = System.currentTimeMillis(),
            )
            job = ioScope.launch {
                messageDao.insert(row)
                sessionDao.upsert(
                    SessionEntity(
                        id = sessionId,
                        characterId = characterId,
                        updatedAt = System.currentTimeMillis(),
                    )
                )
            }
            lastWrite = job
        }
    }

    /**
     * 上下文切换/关闭前的落库冲刷缝:挂起等待全部在途写完成。内存镜像同步
     * 更新,写库异步 —— 切换到另一条会话前先 [flush],可把「进程被杀丢最后
     * 一笔」的毫秒级窗口收口为零(flush 返回后磁盘必已与镜像一致)。
     * ioScope 默认 `Dispatchers.IO.limitedParallelism(1)` 串行执行,join 最后
     * 一笔即等价于等完全部此前入队的写。
     */
    suspend fun flush() {
        val pending = synchronized(lock) { lastWrite }
        pending?.join()
    }

    /**
     * [flush] 的阻塞版(同步关闭路径用):[timeoutMs] 内未完成返回 false
     * (放弃等待 —— 保持「不等待、接受毫秒级丢尾巴」的原有契约,由调用方决定
     * 是继续切换还是重试)。不要在主线程长时间调用。
     */
    fun flushBlocking(timeoutMs: Long = 5_000L): Boolean =
        runBlocking { withTimeoutOrNull(timeoutMs) { flush() } != null }

    /** 必须在 [lock] 内调用。 */
    private fun ensureLoaded() {
        if (loaded) return
        val rows = runBlocking(Dispatchers.IO) { messageDao.messagesFor(sessionId) }
        for (row in rows) {
            val role = runCatching { ChatRole.valueOf(row.role) }.getOrNull() ?: continue
            mirror.addLast(ChatMessage(role, row.content))
        }
        loaded = true
    }

    companion object {
        /** demo 集成入口。 */
        fun from(
            db: ConversationDatabase,
            sessionId: String,
            characterId: String? = null,
            ioScope: CoroutineScope? = null,
        ): RoomConversationStore =
            RoomConversationStore(
                db.sessionDao(), db.messageDao(), sessionId, characterId,
                ioScope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1)),
            )
    }
}
