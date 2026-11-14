package com.neethu.avatarcompanion.usecase

import android.content.SharedPreferences
import com.neethu.avatarcompanion.ai.AiChatPrefs
import com.neethu.avatarcompanion.ai.llmIdentitySignature
import com.neethu.avatarcompanion.ai.saveAiPrefs
import com.neethu.avatarcompanion.card.CardBinding
import com.neethu.avatarcompanion.card.CardBindings

/**
 * 改 AI 配置用例(计划 §4.3 `UpdateAiSettings`;自 :app DemoUiState.updateAiPrefs
 * 状态机剥出):持久化 + 卡级音色写回 + 大模型身份轮换上下文。UI 只发意图
 * ([apply])并观察宿主侧的 prefs 快照;本用例不持有会话。
 *
 * 语义保留(与原 :app updateAiPrefs 逐步对齐):
 * 1. 全量写回 demo_settings([saveAiPrefs],键名/默认值契约不变);
 * 2. 音色变化 → 写回激活卡的绑定(卡激活期间改音色记到该卡的「换人」档案,
 *    `ai_card_bindings`;置回空音色经 CardBindings.update 字段级合并保留旧
 *    绑定维度——与原实现逐位一致);
 * 3. 大模型身份签名变化 → [SelectContext.onIdentityChanged] 轮换上下文;
 *    **语音或 Key 变化不轮换**——签名只含服务商+解析后模型名(+自定义端点
 *    baseUrl),Key 与音色不影响模型能力面,对话延续。
 */
class UpdateAiSettings(
    private val prefs: SharedPreferences,
    /** 激活卡文件名缝(音色写回的目标卡;null = 未激活卡,无写回)。 */
    private val activeCardFile: () -> String?,
    private val bindings: CardBindings,
    /** 上下文轮换缝(身份签名变化 → 新 context)。 */
    private val contexts: SelectContext,
) {

    /** [apply] 的产物:宿主把它同步进自己的 UI 快照(contextId 变化触发会话重建)。 */
    data class Outcome(
        /** 已持久化的新配置(原样回传)。 */
        val saved: AiChatPrefs,
        /** 本次是否轮换了上下文(身份签名变化)。 */
        val contextRotated: Boolean,
        /** 应用后的当前 contextId(轮换时为新 id)。 */
        val contextId: String,
        /** 应用后的大模型身份签名(已持久化)。 */
        val identitySig: String,
    )

    /**
     * 应用一份新配置。执行顺序与原 :app 实现逐位一致:先落 prefs,再写回卡
     * 绑定,后算签名并按需轮换上下文。
     *
     * @param next 新配置(UI 表单整份提交)。
     * @param previous 应用前的当前配置(音色变化检测基准)。
     */
    fun apply(next: AiChatPrefs, previous: AiChatPrefs): Outcome {
        saveAiPrefs(prefs, next)
        if (next.voice != previous.voice) {
            activeCardFile()?.let { file ->
                bindings.update(file, CardBinding(voice = next.voice.ifBlank { null }))
            }
        }
        val rotated = contexts.onIdentityChanged(llmIdentitySignature(next))
        return Outcome(
            saved = next,
            contextRotated = rotated,
            contextId = contexts.contextId,
            identitySig = contexts.identitySig.orEmpty(),
        )
    }
}
