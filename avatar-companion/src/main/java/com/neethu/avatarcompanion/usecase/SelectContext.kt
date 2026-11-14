package com.neethu.avatarcompanion.usecase

import android.content.SharedPreferences
import com.neethu.orchestrator.history.ConversationMessageDao
import com.neethu.orchestrator.history.ConversationSessionDao
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.UUID

private const val KEY_AI_CONTEXT_ID = "ai_context_id"
private const val KEY_AI_CONTEXT_LLM_SIG = "ai_context_llm_sig"

/**
 * 对话上下文用例(计划 §4.3 `SelectContext`;自 :app DemoUiState 的
 * contextId/contextLlmSig/switchContext/newContext 状态机剥出):当前上下文 id
 * 与其大模型身份签名的持有、切换、新建、删除。UI 只发意图([switchTo]/
 * [newContext]/[deleteContext])并观察 [contextIdFlow]/[identitySigFlow];会话
 * 重建由宿主依 contextId 变化驱动(手机 produceState / XR 装配),本用例不持有
 * 会话对象之外的任何 Activity/Compose state/OpenXR 对象。
 *
 * 键名契约(demo_settings):`ai_context_id` / `ai_context_llm_sig` — 与原
 * :app MainActivity.kt 完全同名同语义,升级设备原数据原位续用。
 *
 * 手机语义保留(计划 §3「对话上下文」行):
 * - 新建/切换上下文 ≠ 清当前历史(历史在各自 Room 行里,切换即换 store);
 * - LLM 服务商/模型身份变化([onIdentityChanged])→ 新建 context;语音/Key
 *   变化不轮换(签名不含,见 [com.neethu.avatarcompanion.ai.llmIdentitySignature]);
 * - 删除当前上下文 → 自动新建(id 悬空的历史不可再进)。
 */
class SelectContext(
    private val prefs: SharedPreferences,
    /** 新上下文 id 生成器(默认 UUID;原 :app newContextId() 同款)。 */
    private val newId: () -> String = { UUID.randomUUID().toString() },
    /**
     * Room 行删除缝(删除上下文 = 清其消息行 + 会话行;schema 不变)。null =
     * 无存储后端(XR 现状会话历史在进程内存)——删除只剩当前态轮换语义。
     */
    private val messagesDao: ConversationMessageDao? = null,
    private val sessionsDao: ConversationSessionDao? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    private val _contextId = MutableStateFlow(prefs.getString(KEY_AI_CONTEXT_ID, null) ?: newId())

    /** 当前上下文 id 的状态流(持久化在 ai_context_id,重启续用)。 */
    val contextIdFlow: StateFlow<String> = _contextId.asStateFlow()

    /** 当前上下文 id。 */
    val contextId: String get() = _contextId.value

    private val _identitySig = MutableStateFlow(prefs.getString(KEY_AI_CONTEXT_LLM_SIG, null))

    /**
     * 当前上下文对应的大模型身份签名([com.neethu.avatarcompanion.ai.llmIdentitySignature])
     * 的状态流;null = 尚未采纳([adoptInitialIdentity])。
     */
    val identitySigFlow: StateFlow<String?> = _identitySig.asStateFlow()

    /** 当前上下文的大模型身份签名;null = 未采纳。 */
    val identitySig: String? get() = _identitySig.value

    /**
     * 启动采纳(宿主 init 调一次):id 未持久化过 → 补写当前 id;签名无存档
     * (升级首启,无从判断上次用的什么模型)→ 采纳 [currentSig] 且**不轮换**。
     * 有存档则原样保留。原 :app DemoUiState init 块的逐位等价物。
     */
    fun adoptInitialIdentity(currentSig: String) {
        if (prefs.getString(KEY_AI_CONTEXT_ID, null) == null) {
            prefs.edit().putString(KEY_AI_CONTEXT_ID, contextId).apply()
        }
        val sig = prefs.getString(KEY_AI_CONTEXT_LLM_SIG, null) ?: currentSig
        _identitySig.value = sig
        prefs.edit().putString(KEY_AI_CONTEXT_LLM_SIG, sig).apply()
    }

    /** 切换到已有上下文并持久化;会话由宿主依 contextId 变化重建。 */
    fun switchTo(id: String) {
        _contextId.value = id
        prefs.edit().putString(KEY_AI_CONTEXT_ID, id).apply()
    }

    /**
     * 身份整体还原(内存 + SP;宿主保存链失败臂用):[onIdentityChanged]/[newContext]
     * 在保存链应用期已把 id/签名同时换新落盘,新配置的会话重建失败时宿主按保存前
     * 快照调用本方法,把同一次保存写动的两键一并还原——只回滚 AI 配置键不还原
     * 身份的话,恢复出的会话仍落在轮换后的新空上下文(旧历史留旧 id 名下,无
     * 切换 UI 时不可达),且重试保存旧配置会因签名失配再轮换一次。
     *
     * @param id 还原的上下文 id(内存与 `ai_context_id` 一并回写)。
     * @param sig 还原的身份签名(null = 签名保持现状,只还原 id)。
     */
    fun restoreIdentity(id: String, sig: String?) {
        _contextId.value = id
        prefs.edit().putString(KEY_AI_CONTEXT_ID, id).apply()
        if (sig != null) {
            _identitySig.value = sig
            prefs.edit().putString(KEY_AI_CONTEXT_LLM_SIG, sig).apply()
        }
    }

    /**
     * 新建上下文(随机 id):空历史起步,旧上下文的 Room 行不动(可随时切回)。
     * @return 新 contextId。
     */
    fun newContext(): String {
        val id = newId()
        switchTo(id)
        return id
    }

    /**
     * LLM 身份签名更新(UpdateAiSettings 在每次保存配置后调用):签名与存档
     * 不同 → 同步新建上下文(协议目录按所配模型钉住,旧历史里的行内标签对新
     * 模型不再可靠);语音/Key 等不影响模型能力的字段不会改变签名,自然不轮换。
     * 存档为 null(未采纳)时只记录不轮换。
     *
     * @return 是否轮换了上下文。
     */
    fun onIdentityChanged(newSig: String): Boolean {
        val old = _identitySig.value
        _identitySig.value = newSig
        prefs.edit().putString(KEY_AI_CONTEXT_LLM_SIG, newSig).apply()
        return if (old != null && newSig != old) {
            newContext()
            true
        } else {
            false
        }
    }

    /**
     * 删除上下文:Room 消息行 + 会话行删除(注入了 DAO 时);删的是当前上下文
     * 则自动新建(当前态不可悬空)。suspend — DAO 落 [ioDispatcher],宿主在其
     * 协程域里调用。
     */
    suspend fun deleteContext(id: String) {
        val messages = messagesDao
        val sessions = sessionsDao
        if (messages != null && sessions != null) {
            withContext(ioDispatcher) {
                messages.deleteFor(id)
                sessions.delete(id)
            }
        }
        if (id == contextId) newContext()
    }
}
