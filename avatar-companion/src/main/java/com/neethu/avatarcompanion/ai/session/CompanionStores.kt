package com.neethu.avatarcompanion.ai.session

import android.content.Context
import com.neethu.aiadapter.api.EmbeddingConfig
import com.neethu.aiadapter.openai.OpenAiCompatibleEmbeddingAdapter
import com.neethu.orchestrator.facade.ChatProvider
import com.neethu.orchestrator.history.ConversationDatabase
import com.neethu.orchestrator.history.RoomConversationStore
import com.neethu.orchestrator.memory.RoomMemoryStore
import com.neethu.orchestrator.memory.RoomRelationshipStore

/**
 * 共享会话存储束(docs/xr-app-feature-port-plan.md §2「会话」行差距的注入面):
 * AvatarSession 的四个存储/检索参数——持久化历史 store、长期记忆库、关系库、
 * 向量化适配器——的单份装配正本,收拢此前散在宿主里的同构接线:
 * - 手机端:AiChatController 构造段(RoomMemoryStore.from + OpenAiCompatible
 *   EmbeddingAdapter)与 AIAvatarSdk.configure 默认 store 段(ConversationDatabase
 *   单例 + 新 contextId 新 store 实例);
 * - XR 端:XrBrainHost.buildSession 原先不注入任何 store(纯内存历史),现经本束
 *   注入同样的持久化面——XR 是独立 sandbox,Room 库落在 com.neethu.aiavatar_xr
 *   自己的 databases 目录,与手机库互不可见也不共享文件(计划 §6.3 一期各自
 *   数据;XrAiPrefs/prefs 键照旧归 XR 自己,本束只管 Room,不碰 SharedPreferences)。
 *
 * 实例即宿主级单例(与手机 AiChatController 构造段同惯例):构造不触盘(Room 库
 * 惰性打开;RoomMemoryStore 首次使用前异步加载,失败降级内存态),首次会话读写
 * 才打开库。会话**切换**的冲刷/停止顺序不归本束——按 [ContextHandover] 契约
 * (flush → close 旧 → build 新)在宿主执行。
 *
 * 记忆/关系的运行时开关(手机 prefs 的 ai_agent_memory/ai_memory_auto_extract)
 * 是宿主装配能力,不在本束:宿主注入后按自身开关调 AvatarSession.
 * setMemoryEnabled/setMemoryAutoExtract/setRelationshipEnabled。
 */
class CompanionStores(context: Context) {

    private val appContext: Context = context.applicationContext

    /**
     * 长期记忆库(RoomMemoryStore + PendingWindowStore 同类):与手机端同库形态
     * (MemoryDatabase v3),XR sandbox 独立一份。注入 AvatarSession.memoryStore
     * 后记忆跨上下文全局共享;纯 TTS 会话(llm=null)里三记忆工具仍可本地读写。
     */
    val memoryStore: RoomMemoryStore = RoomMemoryStore.from(appContext)

    /**
     * 关系状态库(酒馆 P3-1;与记忆同库)。分片键 = 会话的
     * [com.neethu.orchestrator.session.AvatarSession.relationshipSubjectId]
     * (卡级分片;无卡阶段保持空串 = 默认分片,阶段 3 接卡时赋值换片)。
     */
    val relationshipStore: RoomRelationshipStore = RoomRelationshipStore.from(appContext)

    /**
     * 向量化适配器(记忆检索主路):无状态,配置经 [embeddingConfig] 每次现取
     * (换 Key 不重建会话);配置为 null 时检索自动走关键词降级。
     */
    val embeddingAdapter: OpenAiCompatibleEmbeddingAdapter = OpenAiCompatibleEmbeddingAdapter()

    /**
     * 持久化会话 store:RoomConversationStore.from(ConversationDatabase 单例,
     * sessionId, characterId)——与 AIAvatarSdk.configure 的默认 store 段同构
     * (新 contextId → 新 store 实例,两段历史互不串写)。
     *
     * @param sessionId 上下文 id(集成方持久化;XR 首版无上下文管理,用固定
     *   常量,阶段 3 换真上下文)。
     * @param characterId 信息性字段,随会话行落库(上下文列表展示用);XR 尚无
     *   人物卡,保持 null。
     */
    fun conversationStore(sessionId: String, characterId: String? = null): RoomConversationStore =
        RoomConversationStore.from(
            ConversationDatabase.getInstance(appContext),
            sessionId = sessionId,
            characterId = characterId,
        )

    companion object {

        /**
         * 记忆检索嵌入模型(硅基流动托管,BAAI/bge-m3 1024 维)。v1 锁定模型:
         * 换模型会使存量向量全部失配(混合维度库),见 docs/memory-feasibility.md
         * §8 风险 8——所以是常量而不是参数。
         */
        const val EMBEDDING_MODEL = "BAAI/bge-m3"

        /**
         * 向量化配置(共享规则正本,与手机端 MainActivity 的注入 lambda 同构):
         * 硅基流动端点 + 该服务商 Key + 锁定模型。Key 空 = null(检索自动走
         * 关键词降级路,AvatarSession 契约)。Key 由调用方每次现取——换 Key 立即
         * 生效,无需重建会话。
         */
        fun embeddingConfig(siliconflowKey: String): EmbeddingConfig? {
            val key = siliconflowKey.trim()
            if (key.isEmpty()) return null
            return EmbeddingConfig(
                baseUrl = ChatProvider.SILICONFLOW.baseUrl,
                apiKey = key,
                model = EMBEDDING_MODEL,
            )
        }
    }
}
