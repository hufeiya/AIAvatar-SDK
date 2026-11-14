package com.neethu.avatarcompanion.session

import com.neethu.aiadapter.api.TtsAdapter
import com.neethu.aiadapter.model.TtsAudioFormat
import com.neethu.aiadapter.model.TtsConfig
import com.neethu.aiadapter.model.TtsResult
import com.neethu.orchestrator.history.ConversationMessageDao
import com.neethu.orchestrator.history.ConversationSessionDao
import com.neethu.orchestrator.history.MessageEntity
import com.neethu.orchestrator.history.SessionEntity
import com.neethu.orchestrator.session.AvatarSession
import kotlinx.coroutines.CoroutineScope

/**
 * 用例/会话切换单测的内存桩:Room @Dao 是普通接口,JVM 直接实现即可跑
 * RoomConversationStore 的镜像/落库/隔离路径,不依赖 Robolectric 或真库。
 * 表语义对齐 ConversationDatabase 的 sessions/messages 两张表。
 */

/** sessions 表桩(id 主键 upsert,updatedAt 倒序列举)。 */
class FakeSessionDao : ConversationSessionDao {
    val rows = LinkedHashMap<String, SessionEntity>()

    override fun upsert(session: SessionEntity) {
        rows[session.id] = session
    }

    override fun sessions(): List<SessionEntity> =
        rows.values.sortedByDescending { it.updatedAt }

    override fun delete(id: String) {
        rows.remove(id)
    }
}

/** messages 表桩(id 自增 = 写入顺序;按 sessionId 过滤/删除/计数)。 */
class FakeMessageDao : ConversationMessageDao {
    val rows = ArrayList<MessageEntity>()
    private var nextId = 1L

    override fun insert(message: MessageEntity) {
        rows += message.copy(id = nextId++)
    }

    override fun messagesFor(sessionId: String): List<MessageEntity> =
        rows.filter { it.sessionId == sessionId }.sortedBy { it.id }

    override fun deleteFor(sessionId: String) {
        rows.removeAll { it.sessionId == sessionId }
    }

    override fun countFor(sessionId: String): Int = rows.count { it.sessionId == sessionId }
}

/** 无副作用 TTS 桩(AvatarSession 必需项;本组测试不走真实合成)。 */
class NoopTts : TtsAdapter {
    override suspend fun synthesize(text: String, config: TtsConfig): TtsResult =
        TtsResult(ByteArray(64), TtsAudioFormat.RAW_PCM_16LE, 16_000)
}

/** 无 LLM 的 headless 会话(orchestrator 测试同款装配;store 由测试注入)。 */
fun headlessSession(
    scope: CoroutineScope,
    store: com.neethu.orchestrator.history.ConversationStore,
): AvatarSession = AvatarSession(
    scope = scope,
    llm = null,
    tts = NoopTts(),
    controller = null,
    lipSyncProcessor = null,
    store = store,
)
