package com.neethu.avatarcompanion.usecase

import com.neethu.avatarcompanion.card.CardBinding
import com.neethu.avatarcompanion.card.CardBindings
import com.neethu.avatarcompanion.card.CardLibrary
import com.neethu.avatarcompanion.card.LorebookLibrary
import com.neethu.orchestrator.card.CharacterCard
import com.neethu.orchestrator.card.CharacterCardStore
import com.neethu.orchestrator.card.expandCardMacros
import com.neethu.orchestrator.card.spokenGreeting
import com.neethu.orchestrator.session.AvatarSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 人物卡激活事务用例(计划 §4.3 `SelectCharacter`;自 :app DemoScreen 的
 * activateEntry/deactivateCard/deleteCard lambda + DemoUiState.setActiveCard/
 * pendingGreetingFile 状态机剥出)。「换卡 = 整体换人」:激活即按卡绑定恢复
 * 音色/模型,把卡人设(含语言化与人工覆盖)、世界书写入会话并**清当前历史**;
 * AI 未就绪时记下延迟激活意图,会话可用后补一次完整激活(含补清历史——
 * 原实现真机踩过:不补清会把上一角色的对话带进新卡的请求)。
 *
 * 用例只持有共享库状态与会话缝([sessionProvider] 返回的 AvatarSession 是
 * orchestrator 类型),不持有 Activity/Compose state/OpenXR 对象;宿主专有
 * 能力经构造端口注入(模型装载、speak 启动、卡本地化等)。
 *
 * 切卡清历史语义(手机正本,三处合一):
 * - 激活(有会话):applyCard → 世界书 → [AvatarSession.clearHistory] → 开场白;
 * - 激活(无会话):pendingGreeting 记意图,会话可用时补 clearHistory+开场白;
 * - 取消激活/删除激活卡:clearCharacterCard → clearHistory → 世界书回退全局。
 * 常规会话重建(配置微调/换音色)**不**清历史——只有 pendingGreeting 被消费
 * 才算切卡([onSessionAvailable])。
 */
class SelectCharacter(
    private val cards: CardLibrary,
    private val bindings: CardBindings,
    private val lorebooks: LorebookLibrary,
    /** 当前会话缝(null = AI 未就绪/无会话 → 延迟激活路径)。宿主接线。 */
    private val sessionProvider: () -> AvatarSession?,
    /** 绑定音色恢复 → AI 配置用例落库(语音变化不轮换上下文)。宿主接线。 */
    private val voiceRestore: (voice: String) -> Unit,
    /** 恢复音色前的当前全局音色(与原实现一致:绑定音色 == 当前音色时不重放)。 */
    private val currentVoice: () -> String,
    /** 绑定模型恢复 → 宿主模型装载(切 VRM 是渲染域,异步加载归宿主)。 */
    private val modelRestore: (modelFile: String) -> Unit,
    /** 宿主能力:已知模型文件集合(内置 ∪ 导入;绑定指向缺失模型时不恢复)。 */
    private val knownModels: () -> Collection<String>,
    /** 宿主能力:卡本地化(英文模式预置中文卡换英文人设);原样返回 = 不本地化。 */
    private val localize: (CharacterCardStore.Entry) -> CharacterCard,
    /** 宿主能力:提示词人工覆盖查询(设置页编辑,ai_card_prompt_overrides)。 */
    private val promptOverrideFor: (String) -> String?,
    /** 宿主能力:清提示词人工覆盖(删卡联动)。 */
    private val clearPromptOverride: (String) -> Unit,
    /** 宿主能力:异步朗读启动(suspend speak 的宿主执行缝:scope.launch+runCatching)。 */
    private val speak: (AvatarSession, String) -> Unit,
    /** 语言缝:开场白宏的用户代称(promptTextsOf(lang).userAlias)。 */
    private val userAlias: () -> String,
) {

    /** 当前激活卡片文件名的状态流(null = 未激活;持久化在 ai_active_card)。 */
    val activeFile: StateFlow<String?> get() = cards.activeFileFlow

    /** 当前激活卡片文件名;null = 未激活。 */
    val activeFileValue: String? get() = cards.activeFile

    private val _pendingGreeting = MutableStateFlow<String?>(null)

    /**
     * 延迟激活意图:激活时 AI 未就绪则记下文件名,会话就绪后由 [onSessionAvailable]
     * 补播一次开场白(并补上跳过的清历史);仅内存,不跨进程(原语义)。
     */
    val pendingGreeting: StateFlow<String?> = _pendingGreeting.asStateFlow()

    private val _greetingChooser = MutableStateFlow<String?>(null)

    /**
     * 开场白选择弹层意图:激活的卡有备选开场白且从未选过(P1-3)时置位为卡
     * 文件名;UI 观察后弹层,选择走 [chooseGreeting],关闭走 [dismissGreetingChooser]。
     */
    val greetingChooser: StateFlow<String?> = _greetingChooser.asStateFlow()

    /** 激活/取消激活(null)并持久化;取消激活同时作废延迟激活意图。 */
    fun setActive(fileName: String?) {
        cards.setActive(fileName)
        if (fileName == null) _pendingGreeting.value = null
    }

    /**
     * 激活一张卡(同卡重复激活 = no-op;取消激活走 [deactivate])。会话内副作用
     * (卡人设/世界书/清历史/开场白)与延迟激活意图见类 KDoc。
     */
    fun activate(entry: CharacterCardStore.Entry) {
        if (cards.activeFile == entry.fileName) return
        setActive(entry.fileName)
        val binding = bindings.forCard(entry.fileName)
        // 卡级绑定(P2-3):切卡即整体换人——音色按卡的档案恢复(经 AI 配置
        // 用例落库;音色不改模型能力面,不轮换上下文)
        binding?.voice?.takeIf { it.isNotBlank() && it != currentVoice() }?.let { voiceRestore(it) }
        binding?.modelFile?.takeIf { it in knownModels() }?.let { modelRestore(it) }
        val session = sessionProvider()
        when {
            session != null -> {
                applyCardTo(session, entry)
                // 卡人设重放重置书为内嵌书 → 库绑定覆盖(P1-1;卡绑定 > 全局)
                lorebooks.applyTo(session, entry.fileName)
                session.clearHistory()
                announceGreeting(session, entry, binding)
            }
            // AI 未就绪:记延迟激活意图,会话可用后 [onSessionAvailable] 补播
            else -> _pendingGreeting.value = entry.fileName
        }
    }

    /**
     * 取消激活(无卡态):清会话卡人设与当前历史,世界书回退全局书(若设了)。
     * 未激活卡时为 no-op(与原实现一致)。
     */
    fun deactivate() {
        if (cards.activeFile == null) return
        setActive(null)
        sessionProvider()?.let { session ->
            session.clearCharacterCard()
            session.clearHistory()
            lorebooks.applyTo(session, null)
        }
    }

    /**
     * 会话(重)建后的重放入口(宿主在会话装配成功时调用一次):
     * - 有激活卡:常规重建只重放卡人设+世界书(配置微调不清历史);若存在
     *   延迟激活意图(激活时无会话)则补一次 clearHistory 再播开场白——补播
     *   才是延迟激活的真正生效时刻。
     * - 无激活卡:全局书(若设了)仍然生效。
     */
    fun onSessionAvailable(session: AvatarSession) {
        val file = cards.activeFile
        val entry = file?.let { f -> cards.cards.firstOrNull { it.fileName == f } }
        if (entry != null) {
            val deferredActivation = _pendingGreeting.value == file
            if (deferredActivation) session.clearHistory()
            applyCardTo(session, entry)
            lorebooks.applyTo(session, file)
            if (deferredActivation) {
                _pendingGreeting.value = null
                val greeting = localize(entry).spokenGreeting(userAlias())
                if (greeting.isNotEmpty()) speak(session, greeting)
            }
        } else {
            session.lorebook = lorebooks.activeBookFor(null)
            session.lorebookEnabled = lorebooks.enabled
        }
    }

    /**
     * 删除卡:库删除(删激活卡自动取消激活)+ 绑定/提示词覆盖清理 + 世界书
     * 解绑(书本体保留,可另行绑定/删除);删的是激活卡则清会话(同 [deactivate]
     * 的会话侧语义)并作废延迟激活意图。
     */
    fun deleteCard(entry: CharacterCardStore.Entry) {
        val wasActive = cards.activeFile == entry.fileName
        cards.delete(entry.fileName)
        if (wasActive) _pendingGreeting.value = null
        bindings.remove(entry.fileName)
        clearPromptOverride(entry.fileName)
        lorebooks.bindCard(entry.fileName, null)
        if (wasActive) {
            sessionProvider()?.let { session ->
                session.clearCharacterCard()
                session.clearHistory()
                lorebooks.applyTo(session, null)
            }
        }
    }

    /**
     * 开场白弹层的选择动作:清弹层意图 → 宏展开朗读 → 选择记忆(P2-3,
     * 0=默认 1..n=备选下标写回卡绑定,下次激活不再弹层)。
     */
    fun chooseGreeting(raw: String) {
        val file = _greetingChooser.value
        _greetingChooser.value = null
        val session = sessionProvider() ?: return
        val card = file?.let { f -> cards.cards.firstOrNull { it.fileName == f } }?.let(localize)
        val greeting = expandCardMacros(raw, card?.name.orEmpty(), userAlias()).trim()
        if (greeting.isNotEmpty()) speak(session, greeting)
        if (file != null && card != null) {
            val greetings = listOf(card.firstMessage) + card.alternateGreetings
            val index = greetings.indexOfFirst {
                expandCardMacros(it, card.name, userAlias()).trim() == greeting
            }
            if (index >= 0) bindings.update(file, CardBinding(greetingIndex = index))
        }
    }

    /** 开场白弹层的关闭动作(选择之外的一切关闭路径:取消/点外部)。 */
    fun dismissGreetingChooser() {
        _greetingChooser.value = null
    }

    /** 卡片人设应用到会话:语言化卡 + 提示词人工覆盖(会话重建也必须重放)。 */
    private fun applyCardTo(session: AvatarSession, entry: CharacterCardStore.Entry) {
        session.setCharacterCard(localize(entry))
        promptOverrideFor(entry.fileName)?.takeIf { it.isNotEmpty() }?.let { session.systemPrompt = it }
    }

    /** 开场白三策略(P1-3/P2-3):无备选 → 默认口语朗读;有绑定选择 → 直接朗读;从未选过 → 弹层意图。 */
    private fun announceGreeting(
        session: AvatarSession,
        entry: CharacterCardStore.Entry,
        binding: CardBinding?,
    ) {
        val card = localize(entry)
        val greetings = listOf(card.firstMessage) + card.alternateGreetings
        val boundIndex = binding?.greetingIndex?.takeIf { it in greetings.indices }
        when {
            greetings.size == 1 -> {
                val greeting = card.spokenGreeting(userAlias())
                if (greeting.isNotEmpty()) speak(session, greeting)
            }
            boundIndex != null -> {
                val greeting = expandCardMacros(greetings[boundIndex], card.name, userAlias()).trim()
                if (greeting.isNotEmpty()) speak(session, greeting)
            }
            else -> _greetingChooser.value = entry.fileName
        }
    }
}
