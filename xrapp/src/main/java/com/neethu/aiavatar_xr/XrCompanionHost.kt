package com.neethu.aiavatar_xr

import android.content.Context
import com.neethu.avatarcompanion.ai.AiChatPrefs
import com.neethu.avatarcompanion.ai.llmIdentitySignature
import com.neethu.avatarcompanion.ai.loadAiPrefs
import com.neethu.avatarcompanion.ai.saveAiPrefs
import com.neethu.avatarcompanion.card.CardBindings
import com.neethu.avatarcompanion.card.CardLibrary
import com.neethu.avatarcompanion.card.LorebookLibrary
import com.neethu.avatarcompanion.usecase.SelectCharacter
import com.neethu.avatarcompanion.usecase.SelectContext
import com.neethu.avatarcompanion.usecase.UpdateAiSettings
import com.neethu.orchestrator.history.ConversationDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * XR 侧 :avatar-companion 用例装配(docs/xr-app-feature-port-plan.md §4.3;
 * 计划纪律「xrapp 只装配不重复实现业务」):AI 配置 prefs(键名契约正本
 * :avatar-companion 的 AiPrefsCodec,`demo_settings`)、卡绑定表、卡库/世界书库
 * (secondary 构造落 XR 自己的 demo_settings+filesDir,与 [XrAiPrefs.PREFS_NAME]
 * 同文件不同键,键名契约 ai_cards/ai_active_card/ai_card_bindings/lorebook_*
 * 不变)、对话上下文、AI 设置保存用例、人物卡激活事务用例([SelectCharacter],
 * 分片1 装配;卡激活/人物切换的 tx 面归分片3/4 消费),以及「保存→应用→生效」
 * 入口 [apply] 与「上下文切换/新建/删除」入口 [switchContext] 族(分片1)。
 *
 * 初始化两步(声明序硬约束,2026-11-14 评审意见2 + 2026-11-15 复审修正):
 * 1. **种 ai_context_id**:缺失时写 [XrBrainHost.SESSION_ID]("xr_default")——
 *    SelectContext 自身的缺省 id 是 UUID,放任其初始化会给老设备换一个新上下文
 *    id,Room 里 xr_default 名下的既有历史全部「失联」。种键 init 块必须排在
 *    [contexts] 声明**之前**(Kotlin 按声明序初始化;曾排在 init 尾部,SelectContext
 *    构造期读不到种子已先取了 UUID,首个进程的对话/日志全落 UUID 名下,重启才
 *    回到 xr_default,那一段历史成为孤儿行);
 * 2. **采纳初始身份** [SelectContext.adoptInitialIdentity](其 KDoc 明言宿主
 *    init 调一次):不采纳则 onIdentityChanged 在存档 null 时只记录不轮换,
 *    首次改服务商不新建 context,保存链的轮换→重建验收必然误判。
 *
 * 保存生效链(分片4:契约与 UI 接线均已落,docs/xr-app-feature-port-plan.md
 * §6.1):[apply] → busy 检查(异步应用串行化,SAVED/APPLYING 期间新请求拒绝)
 * → [UpdateAiSettings.apply](全量写回 prefs + 音色写回激活卡绑定 + 身份签名
 * 变化轮换上下文)→ [XrBrainHost.rebuildSession](ContextHandover 契约
 * flush → close → build;失败臂按 pre-apply 快照恢复旧配置)。状态面
 * [applyStatus]:已保存 / 正在应用 / 已生效 / 失败及原因(UiPanel 设置页
 * 「保存并生效」按钮与状态行消费)。
 *
 * 上下文操作(分片1,评审#2 第二半「无会话不认领」):[switchContext]/
 * [newContext]/[deleteContext] 与保存链共用同一状态机串行化——有会话时
 * requestApplySave 认领 → pre-apply 快照 → 落库 → rebuildSession(kind=上下文
 * 切换);**无会话时不认领状态机**(没有 rebuild 可推进,认领必楔死 SAVED),
 * 直接落 Room/翻转上下文态,重建延迟到下次装配。
 */
class XrCompanionHost(
    appContext: Context,
    private val brain: XrBrainHost,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit,
) {

    private val appContext: Context = appContext.applicationContext

    /** AI 配置 prefs(键名契约正本 AiPrefsCodec;XR sandbox 自己的 demo_settings)。 */
    private val sp = appContext.getSharedPreferences(XrAiPrefs.PREFS_NAME, Context.MODE_PRIVATE)

    /** 卡绑定表(CardBindings 纯 prefs 轻依赖;分片1 装配,写回见 [updateAiSettings])。 */
    val bindings = CardBindings(sp)

    /** 人物卡库(secondary 构造:`demo_settings` 同文件 + filesDir/cards;键名契约不变)。 */
    val cards = CardLibrary(appContext)

    /** 世界书库(secondary 构造:`demo_settings` 同文件 + filesDir/lorebooks;键名契约不变)。 */
    val lorebooks = LorebookLibrary(appContext)

    init {
        // ①种 ai_context_id(缺失时写 xr_default,保现有设备 Room 历史连续)。
        // 声明序硬约束:此块排在 [contexts] 之前——SelectContext 构造期即读该键,
        // 缺省时取 UUID,种子晚一步整个进程的活 id 就是 UUID(见类 KDoc 初始化两步)
        if (sp.getString(CONTEXT_ID_KEY, null) == null) {
            sp.edit().putString(CONTEXT_ID_KEY, XrBrainHost.SESSION_ID).apply()
        }
    }

    /** Room DAO(上下文操作与读缝共用;删除 = 消息行+会话行,SelectContext 注入同实例)。 */
    private val messagesDao = ConversationDatabase.getInstance(appContext).messageDao()
    private val sessionsDao = ConversationDatabase.getInstance(appContext).sessionDao()

    /** 对话上下文用例(Room DAO 注入:删除上下文可清消息行/会话行)。 */
    val contexts = SelectContext(
        sp,
        messagesDao = messagesDao,
        sessionsDao = sessionsDao,
    )

    /** AI 设置保存用例(activeCardFile 接激活卡缝,评审#4:设置页改音色+保存时
     *  「音色变化写回激活卡绑定」在 XR 侧接通——卡激活期间改音色记到该卡档案,
     *  「换卡=换人」语义不断裂;未激活卡 = null,写回天然 no-op)。 */
    private val updateAiSettings = UpdateAiSettings(
        prefs = sp,
        activeCardFile = { cards.activeFile },
        bindings = bindings,
        contexts = contexts,
    )

    /**
     * 人物卡激活事务用例(共享正本装配,分片1;端口如实直通):
     * - sessionProvider/voiceRestore/currentVoice/speak 按宿主现实接线;音色恢复
     *   **不走** [apply]、不触发重建(音色不在身份签名 = 不轮换,直接落盘);
     * - modelRestore **终态钉死恒 no-op+日志**:模型切换由分片3 tx 独占(单
     *   mount 受控卸载/加载),分片1 无卡激活路径该端口不被触发;
     * - localize 直通(entry.card;XR 无预置英文卡)、promptOverrideFor/clear
     *   空实现(XR 无提示词编辑 UI,sandbox 独立)、userAlias = Lang.ZH 默认「你」
     *   (PromptTexts ZH 正本同值)。
     */
    val selectCharacter = SelectCharacter(
        cards = cards,
        bindings = bindings,
        lorebooks = lorebooks,
        sessionProvider = { brain.session },
        voiceRestore = { voice ->
            saveAiPrefs(sp, loadAiPrefs(sp).copy(voice = voice))
            log("COMPANION: 卡绑定音色已落盘 voice=$voice(不走重建,音色不轮换上下文)")
        },
        currentVoice = { loadAiPrefs(sp).voice },
        modelRestore = { file ->
            log("COMPANION: 卡绑定模型恢复 no-op(模型切换由分片3 tx 独占)model=$file")
        },
        knownModels = {
            appContext.assets.list("vrms")?.toList() ?: emptyList()
        },
        localize = { entry -> entry.card },
        promptOverrideFor = { null },
        clearPromptOverride = { },
        speak = { s, t -> scope.launch { runCatching { s.speak(t) } } },
        userAlias = { "你" },
    )

    init {
        // ②采纳初始身份(存档缺省 = 当前配置的签名,不轮换;KDoc 契约:宿主 init 调一次)
        contexts.adoptInitialIdentity(llmIdentitySignature(loadAiPrefs(sp)))
        brain.attachCompanion(this)
        log("COMPANION: 用例装配完成 context=${contexts.contextId} " +
            "sig=${contexts.identitySig} prefs=${XrAiPrefs.load(appContext).describe()} " +
            "cards=${cards.cards.size} lorebooks=${lorebooks.entries.size}")
    }

    /** 保存/应用状态流(已保存/正在应用/已生效/失败及原因;持有方 XrBrainHost)。 */
    val applyStatus: StateFlow<XrApplyStatus> get() = brain.applyStatus

    /**
     * 保存并应用一份新配置(§6.1 保存生效链入口;分片4:UiPanel 设置页「保存并
     * 生效」按钮接线,主线程调用,单飞):
     * 1. busy 检查——上一次应用在途(SAVED/APPLYING)整单拒绝,**不写 prefs**
     *    (半套状态比全套更难对账);拒绝回显文案正本 [XrApplyStatus
     *     .busyRejectMessage](随当前在途阶段措辞,纯 JVM 锁定);
     * 2. 捕获 pre-apply 快照(AI 配置 = XrAiPrefs.load 现读 SP,非 [XrBrainHost.prefs]
     *    内存值——后者由 rebuildSession 自管换新/回指;上下文身份 = 当时的
     *    contexts.contextId/identitySig——轮换在 [UpdateAiSettings.apply] 内就会
     *    把 ai_context_id/ai_context_llm_sig 换新落盘,失败臂还原要用保存前值);
     *    随后 [UpdateAiSettings.apply]:全量写回 demo_settings(saveAiPrefs 契约正本,
     *    工具开关等键按默认值全量落盘——XR 不读但属契约正本正常行为)+ 音色
     *    变化写回激活卡绑定(评审#4 接线:activeCardFile={cards.activeFile},
     *    卡激活期间改音色记到该卡「换人」档案)+ 身份签名变化轮换上下文
     *    (UpdateAiSettings.kt:52-66;语音/Key 变化不轮换=AiResolution.kt:23-31
     *    签名不含;初始签名采纳已在 init 完成)。**认领后、重建前的这段也包
     *    异常兜底**(评审#2 SAVED 失败臂,与上下文操作同族):apply 抛错 = 状态机
     *    回 FAILED + 已落盘的新配置/轮换身份按快照还原,不留楔死 SAVED 的窗口;
     * 3. [XrBrainHost.rebuildSession] 换配置重建会话(pre-apply 快照与 outcome
     *    的 contextRotated/contextId 一并穿透 apply→rebuild;身份未变也重建:
     *    Key/baseUrl/voice 进适配器与 TtsConfig;**APPLIED 时轮换标记/新上下文
     *    id 随状态机透传上屏**,失败臂=FAILED(reason):rebuildSession 已把上下文
     *    身份还原到保存前值(恢复会话因此落回旧上下文,旧历史可达)并回指内存
     *    快照,本臂再把 SP 的 AI 配置键回写保存前值(saveAiPrefs)——同一次保存
     *    写动的 AI 配置 + 上下文身份三组键至此全部还原,§6.1「失败时……明确恢复
     *    旧配置」,重启也回到旧配置不吃失败配置)。
     *
     * @param next 新配置(UI 表单整份提交)。
     * @param previous 应用前的当前配置(音色写回检测基准;失败臂恢复源)。
     */
    fun apply(next: AiChatPrefs, previous: AiChatPrefs) {
        if (!brain.requestApplySave()) {
            brain.notice(brain.applyStatus.value.busyRejectMessage())
            return
        }
        val gen = brain.applyStatus.value.generation
        // pre-apply 快照(AI 配置 + 上下文身份):save 前捕获,失败臂按它恢复
        // (评审意见3/风险④:快照穿透 apply→rebuild;身份两键随轮换即时换新落盘,
        // 失败臂在 rebuildSession 内经 [restoreContextIdentity] 还原——必须在
        // 恢复重建之前,buildSession 按 currentContextId() 取 store)
        val preApply = XrPreApplySnapshot(
            prefs = XrAiPrefs.load(appContext),
            contextId = contexts.contextId,
            identitySig = contexts.identitySig,
        )
        val outcome = try {
            updateAiSettings.apply(next, previous)
        } catch (t: Throwable) {
            // SAVED 失败臂(评审#2):认领后、重建前的失败路径不楔死状态机;
            // apply 可能已部分落盘(全量写回在前、轮换在后),按保存前快照整份还原
            brain.markApplyFailed(gen, "配置保存预步骤失败: ${t.message ?: t::class.java.simpleName}")
            saveAiPrefs(sp, previous)
            contexts.restoreIdentity(preApply.contextId, preApply.identitySig)
            brain.notice("配置保存失败已还原保存前配置: ${t.message}(再按保存可重试)")
            return
        }
        log("COMPANION: 配置已保存 provider=${next.provider.name} " +
            "llmModel=${next.llmModel} context=${outcome.contextId} " +
            "rotated=${outcome.contextRotated}")
        scope.launch {
            when (brain.rebuildSession(
                preApply, outcome.contextRotated, outcome.contextId)) {
                XrRebuildOutcome.APPLIED -> Unit
                XrRebuildOutcome.RESTORED_TO_PREVIOUS,
                XrRebuildOutcome.FAILED_NO_SESSION,
                -> {
                    // 上下文身份已在 rebuildSession 失败臂还原;这里补 AI 配置键,
                    // 同一次保存写动的三组键全部回到保存前值
                    saveAiPrefs(sp, previous)
                    log("COMPANION: 已恢复保存前配置与上下文身份(失败臂;再按保存可重试)")
                }
            }
        }
    }

    // ── 上下文操作(分片1:通用重建入口 + 评审#2「无会话不认领」)──────────────

    /**
     * 切换上下文(上下文子页/`panel ctx switch` 共用):
     * - 有会话:认领状态机(与保存链同一串行化)→ pre-apply 快照 → contexts
     *   .switchTo → rebuildSession(kind=上下文切换;ContextHandover flush→close→
     *   build,失败臂复用:身份还原原上下文+原配置,重试方式随 kind);
     * - 无会话:**不认领状态机**(没有 rebuild 可推进,认领必楔死 SAVED)——
     *   直接翻转上下文态 + 清字幕显示面,重建延迟到下次装配。
     *
     * @return 完成 echo(调用方上屏/进 lastNotice)。
     */
    suspend fun switchContext(id: String): String {
        if (brain.session == null) {
            contexts.switchTo(id)
            brain.resetSubtitlePanel()
            log("COMPANION: 上下文已切到 ${XrContextRows.idPrefix(id)}(无会话,重建延迟)")
            return "已切到上下文 ${XrContextRows.idPrefix(id)}(无会话,重建延迟到下次装配)"
        }
        if (!brain.requestApplySave()) {
            return brain.applyStatus.value.busyRejectMessageNeutral("上下文切换")
        }
        val gen = brain.applyStatus.value.generation
        val preApply = XrPreApplySnapshot(
            prefs = XrAiPrefs.load(appContext),
            contextId = contexts.contextId,
            identitySig = contexts.identitySig,
        )
        try {
            contexts.switchTo(id)
        } catch (t: Throwable) {
            brain.markApplyFailed(gen, "上下文切换预步骤失败: ${t.message ?: t::class.java.simpleName}")
            return "上下文切换失败: ${t.message}(认领已释放,原上下文保留)"
        }
        val outcome = brain.rebuildSession(preApply, contextRotated = false, newContextId = id,
            kind = XrRebuildKind.CONTEXT_SWITCH)
        if (outcome == XrRebuildOutcome.APPLIED) brain.resetSubtitlePanel()
        log("COMPANION: 上下文切换 ${XrContextRows.idPrefix(id)} → $outcome")
        return when (outcome) {
            XrRebuildOutcome.APPLIED ->
                "已切到上下文 ${XrContextRows.idPrefix(id)},会话重建生效"
            XrRebuildOutcome.RESTORED_TO_PREVIOUS ->
                "上下文切换失败(已还原原上下文):原因见 logcat/state,重新切换可重试"
            XrRebuildOutcome.FAILED_NO_SESSION ->
                "上下文切换失败(会话已停止):原因见 logcat,稍后重试"
        }
    }

    /**
     * 新建上下文([switchContext] 同款分支;新 id 由 SelectContext 生成并持久化)。
     * @return 完成 echo(含新上下文 id 前缀)。
     */
    suspend fun newContext(): String {
        if (brain.session == null) {
            val id = contexts.newContext()
            brain.resetSubtitlePanel()
            log("COMPANION: 已新建上下文 ${XrContextRows.idPrefix(id)}(无会话,重建延迟)")
            return "已新建上下文 ${XrContextRows.idPrefix(id)}(无会话,重建延迟到下次装配)"
        }
        if (!brain.requestApplySave()) {
            return brain.applyStatus.value.busyRejectMessageNeutral("新建上下文")
        }
        val gen = brain.applyStatus.value.generation
        val preApply = XrPreApplySnapshot(
            prefs = XrAiPrefs.load(appContext),
            contextId = contexts.contextId,
            identitySig = contexts.identitySig,
        )
        val newId = try {
            contexts.newContext()
        } catch (t: Throwable) {
            brain.markApplyFailed(gen, "新建上下文预步骤失败: ${t.message ?: t::class.java.simpleName}")
            return "新建上下文失败: ${t.message}(认领已释放,原上下文保留)"
        }
        val outcome = brain.rebuildSession(preApply, contextRotated = false, newContextId = newId,
            kind = XrRebuildKind.CONTEXT_SWITCH)
        if (outcome == XrRebuildOutcome.APPLIED) brain.resetSubtitlePanel()
        log("COMPANION: 新建上下文 ${XrContextRows.idPrefix(newId)} → $outcome")
        return when (outcome) {
            XrRebuildOutcome.APPLIED ->
                "已新建上下文 ${XrContextRows.idPrefix(newId)},会话重建生效(空历史起步)"
            XrRebuildOutcome.RESTORED_TO_PREVIOUS ->
                "新建上下文失败(已还原原上下文):原因见 logcat/state,重新新建可重试"
            XrRebuildOutcome.FAILED_NO_SESSION ->
                "新建上下文失败(会话已停止):原因见 logcat,稍后重试"
        }
    }

    /**
     * 删除上下文([switchContext] 同款分支;Room 消息行+会话行删除,不可逆;
     * 删的是当前上下文时 SelectContext 自动新建——新 id 穿透 rebuild)。DAO IO
     * 抛错 = 评审#2 SAVED 失败臂(markApplyFailed 释放认领),不楔死状态机。
     * @return 完成 echo。
     */
    suspend fun deleteContext(id: String): String {
        if (brain.session == null) {
            contexts.deleteContext(id)
            brain.resetSubtitlePanel()
            log("COMPANION: 已删除上下文 ${XrContextRows.idPrefix(id)}(Room 行清除;无会话,重建延迟)")
            return "已删除上下文 ${XrContextRows.idPrefix(id)}(Room 行清除,不可恢复;" +
                "无会话,重建延迟到下次装配)"
        }
        if (!brain.requestApplySave()) {
            return brain.applyStatus.value.busyRejectMessageNeutral("上下文删除")
        }
        val gen = brain.applyStatus.value.generation
        val preApply = XrPreApplySnapshot(
            prefs = XrAiPrefs.load(appContext),
            contextId = contexts.contextId,
            identitySig = contexts.identitySig,
        )
        try {
            contexts.deleteContext(id)
        } catch (t: Throwable) {
            brain.markApplyFailed(gen, "上下文删除预步骤失败: ${t.message ?: t::class.java.simpleName}")
            return "上下文删除失败: ${t.message}(认领已释放,原上下文保留)"
        }
        // 删的是当前上下文 = 自动新建(SelectContext 契约),重建落新 id
        val currentId = contexts.contextId
        val outcome = brain.rebuildSession(preApply, contextRotated = false, newContextId = currentId,
            kind = XrRebuildKind.CONTEXT_SWITCH)
        if (outcome == XrRebuildOutcome.APPLIED) brain.resetSubtitlePanel()
        log("COMPANION: 删除上下文 ${XrContextRows.idPrefix(id)} → $outcome")
        return when (outcome) {
            XrRebuildOutcome.APPLIED ->
                "已删除上下文 ${XrContextRows.idPrefix(id)}(Room 行清除,不可恢复),会话重建生效"
            XrRebuildOutcome.RESTORED_TO_PREVIOUS ->
                "上下文删除后的重建失败(已还原原上下文):原因见 logcat/state,可重试"
            XrRebuildOutcome.FAILED_NO_SESSION ->
                "上下文删除后的重建失败(会话已停止):原因见 logcat,稍后重试"
        }
    }

    // ── 上下文读缝(IO 线程取;上下文子页与 ctx 冒烟共用)──────────────────────

    /**
     * 上下文列表读(Room sessions()+逐会话消息数快照,IO 线程;顺序 = Room
     * updatedAt 降序)。宿主在其协程域调用,行文本构造正本 [XrContextRows]。
     */
    suspend fun contextRows(): List<XrContextRows.CtxRow> = withContext(Dispatchers.IO) {
        sessionsDao.sessions().map { XrContextRows.CtxRow(it.id, messagesDao.countFor(it.id)) }
    }

    /**
     * 当前上下文最近 [max] 条历史读(IO 线程;按写入顺序升序,role/content 以
     * 基本形态交 [XrContextRows.historyLine],DAO 实体不出本类)。
     */
    suspend fun recentHistory(max: Int): List<XrContextRows.HistoryItem> =
        withContext(Dispatchers.IO) {
            messagesDao.messagesFor(contexts.contextId).takeLast(max)
                .map { XrContextRows.HistoryItem(it.role, it.content) }
        }

    /**
     * 保存链失败臂的上下文身份还原(XrBrainHost.rebuildSession 恢复臂在重建前
     * 调用):[SelectContext.restoreIdentity] 把轮换已落盘的 ai_context_id /
     * ai_context_llm_sig 按保存前快照回写(内存 + SP)——恢复出的会话因此落在
     * 旧上下文上(旧历史可达),重试保存旧配置也不再因签名失配多轮换一次。
     */
    fun restoreContextIdentity(id: String, sig: String?) =
        contexts.restoreIdentity(id, sig)

    companion object {
        /** 上下文 id 键(SelectContext.kt:14 键名契约;此处只做缺失种子写入)。 */
        private const val CONTEXT_ID_KEY = "ai_context_id"
    }
}
