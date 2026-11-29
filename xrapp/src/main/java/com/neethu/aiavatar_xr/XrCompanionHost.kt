package com.neethu.aiavatar_xr

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import com.neethu.avatarcompanion.ai.AiChatPrefs
import com.neethu.avatarcompanion.ai.llmIdentitySignature
import com.neethu.avatarcompanion.ai.loadAiPrefs
import com.neethu.avatarcompanion.ai.saveAiPrefs
import com.neethu.avatarcompanion.card.CardBinding
import com.neethu.avatarcompanion.card.CardBindings
import com.neethu.avatarcompanion.card.CardLibrary
import com.neethu.avatarcompanion.card.LibraryResult
import com.neethu.avatarcompanion.card.LorebookLibrary
import com.neethu.avatarcompanion.liveness.MotionSettings
import com.neethu.avatarcompanion.usecase.SelectCharacter
import com.neethu.avatarcompanion.usecase.SelectContext
import com.neethu.avatarcompanion.usecase.UpdateAiSettings
import com.neethu.avatarcompanion.usecase.UpdateLiveness
import com.neethu.orchestrator.card.CharacterCardParser
import com.neethu.orchestrator.card.CharacterCardStore
import com.neethu.orchestrator.card.LorebookParser
import com.neethu.orchestrator.card.expandCardMacros
import com.neethu.orchestrator.history.ConversationDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
 *
 * 人物切换事务(分片3,评审#1 修订版):[activateCharacter] 走「认领先行 →
 * pre-tx 快照 → 纯机器校验([XrCharacterTx])→ 缺失模型 AWAIT_CHOICE →
 * pipeline 装载(PREPARING,成功回调后 voice 才持久)→ rebuildSession
 * (kind=人物切换)→ activate」全链;任一失败臂按 pre-tx 快照统一还原,
 * 详见该节各方法 KDoc。取消激活/删除卡 = [deactivateCharacter]/[deleteCharacter]
 * 直连(不走事务/认领)。
 *
 * 导入缝(分片4,评审#7 职责边界定案):[importInbox] 收件箱只管**文件面**
 * (目录/扫描/上限/防穿越),内容分流(卡 vs 书)统一收口在 [routeImport]
 * 一个函数——SAF 回传带发起方 kind([XrImportKind])直入(4002 只试卡/4003
 * 只试书,失败不跨类静默兜底),inbox 无 kind 走字节仲裁(先卡后书,唯一修正
 * =JSON 双解析都成功判书,见 [routeImport] KDoc);[importInboxFile]/
 * [importSafDocument] 两条入口共用这一个分流函数。卡成功后内嵌书提取绑定
 * (OMate 同款);独立书成功后按手机正本 importLorebookBytes 语义定生效落点
 * (有激活卡即绑卡、无卡设全局,[routeImport] 内落库+落生效位一体)并由两条
 * 入口在主线程段热应用活会话([hotApplyLorebook])——导入即生效,不留「躺在
 * 库里不进会话」的零生效窗口。
 *
 * 世界书操作(分片5,页手指路径与 `panel lore` 冒烟同一条执行面):[setLorebookEnabled]/
 * [setLorebookGlobal]/[bindLorebook]/[unbindLorebook]/[deleteLorebook] 只动库键
 * (prefs+filesDir 正本)+ 有活会话时 [LorebookLibrary.applyTo] 热应用直写
 * session.lorebook/lorebookEnabled;无会话 = 仅持久,重启/下次装配由库正本经
 * SelectCharacter.onSessionAvailable 重放恢复。不设 busy 闸(与导入同款:不触碰
 * 历史/重建链;重建窗口内写入也以库为准,新会话重放即得)。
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

    /**
     * 拟人感设置用例(阶段4 分片1 装配;共享正本 [UpdateLiveness],计划 §6.1
     * ①热应用类):sp = 本类既有的 `demo_settings` 同一实例——七键
     * `motion_breath_enabled/amplitude/rate_bpm/saccade_enabled/jitter/
     * blink_enabled/blink_interval_s` 与 :avatar-companion MotionSettings.kt
     * :32-49 同键同默认,**零改写不发明新键**。写入口 [applyLiveness](持久 +
     * 活会话热应用,不认领共享状态机);会话(重)建后的重放在 XrBrainHost
     * ([XrBrainHost] 的 start/adoptRebuiltSession 对 onSessionAvailable 同位
     * 调 [UpdateLiveness.applyTo],MotionSettings KDoc 明文要求)。XR-STATE
     * liveness 行经 [describeLiveness](文案正本 [XrLivenessLine])。
     */
    val liveness = UpdateLiveness(sp)

    /**
     * 导入收件箱文件面(分片4;目录 getExternalFilesDir(null)/import + done/
     * 子目录。头显无预置卡——preset_*.png 是手机 demo 便利件不进 XR 范围——
     * 导入走收件箱与 SAF 选择器([XrDocumentImporter])两道正门;内容分流不在此,
     * 见 [routeImport])。
     */
    val importInbox = XrImportInbox(appContext)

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
     * - modelRestore **终态钉死恒 no-op+日志**(评审#6,分片3 起恒定):模型
     *   切换由人物事务执行体([activateCharacter])独占并先行完成——本端口被
     *   [SelectCharacter.activate] 内部触发(SelectCharacter.kt:100「绑定模型
     *   ∈knownModels 就恢复」)时,loadGate 此时空闲、真调会二次装载 1-10s+gen
     *   空转,故恒 no-op:装载成功臂只发生一次(事务 PREPARING 段),activate
     *   到达时模型已就位;
     * - localize 直通(entry.card;XR 无预置英文卡)、promptOverrideFor/clear
     *   空实现(XR 无提示词编辑 UI,sandbox 独立)、userAlias = Lang.ZH 默认「你」
     *   (PromptTexts ZH 正本同值,[USER_ALIAS] 同源)。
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
            log("COMPANION: 卡绑定模型恢复 no-op(模型切换由人物事务 PREPARING 段独占," +
                "到达此端口时模型已就位;二次装载防再入)model=$file")
        },
        knownModels = { knownModelFiles() },
        localize = { entry -> entry.card },
        promptOverrideFor = { null },
        clearPromptOverride = { },
        speak = { s, t -> scope.launch { runCatching { s.speak(t) } } },
        userAlias = { USER_ALIAS },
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
        // 阶段3 遗留#7 收口(§7 点名「保存失败臂不还原卡绑定音色」):apply 前
        // 捕获激活卡绑定音色——updateAiSettings.apply 在 next.voice 变化时已把
        // 新音色写进激活卡绑定(UpdateAiSettings.kt:54-58),两个失败臂经
        // [restoreCardVoiceOnFailure] 把该写动还原
        val preVoice = bindings.forCard(cards.activeFile)?.voice
        val outcome = try {
            updateAiSettings.apply(next, previous)
        } catch (t: Throwable) {
            // SAVED 失败臂(评审#2):认领后、重建前的失败路径不楔死状态机;
            // apply 可能已部分落盘(全量写回在前、轮换在后),按保存前快照整份还原
            brain.markApplyFailed(gen, "配置保存预步骤失败: ${t.message ?: t::class.java.simpleName}")
            saveAiPrefs(sp, previous)
            contexts.restoreIdentity(preApply.contextId, preApply.identitySig)
            restoreCardVoiceOnFailure(next, previous, preVoice)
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
                    // 阶段3 遗留#7:rebuild 失败臂同补激活卡绑定音色还原
                    restoreCardVoiceOnFailure(next, previous, preVoice)
                    log("COMPANION: 已恢复保存前配置与上下文身份(失败臂;再按保存可重试)")
                }
            }
        }
    }

    /**
     * 保存失败臂的激活卡绑定音色还原(阶段3 遗留#7 收口,SAVED 臂与 rebuild
     * 失败臂共用):条件与 [UpdateAiSettings.apply] 的写回条件镜像——
     * `next.voice != previous.voice` 且有激活卡,才会发生「保存把新音色写进
     * 激活卡绑定」;还原 = `bindings.update(file, CardBinding(voice = preVoice))`。
     *
     * 已知边界(如实登记,§7 收口范围):保存前本无绑定(preVoice=null)时,
     * [CardBindings.update] 的字段级合并语义(null 字段=保留原值)无法表达
     * 「清回未绑定」——此时绑定里已有音色不会被清掉,只覆盖「已有绑定音色被
     * 静默覆盖」这一主害。与手机正本同语义(UpdateAiSettings 的写回也只有
     * 同一条 update 入口),不扩 CardBindings API。
     */
    private fun restoreCardVoiceOnFailure(next: AiChatPrefs, previous: AiChatPrefs, preVoice: String?) {
        if (next.voice == previous.voice) return // apply 未写过绑定,零写动
        val file = cards.activeFile ?: return // 无激活卡 = 写回天然 no-op,对称无还原
        bindings.update(file, CardBinding(voice = preVoice))
        log("COMPANION: 失败臂已还原激活卡绑定音色 card=$file voice=${preVoice ?: "(保存前未绑定;受合并语义保留现值,见本方法 KDoc 边界)"}")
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

    // ── 导入缝(分片4;评审#7 职责边界定案:inbox 文件面 + host 内容分流统一收口)──

    /** 收件箱清单快照(UI 导入区/冒烟读;IO 线程扫描)。 */
    suspend fun inboxSnapshot(): XrImportInbox.Snapshot = withContext(Dispatchers.IO) {
        importInbox.snapshot()
    }

    /**
     * inbox 逐文件导入(人物页导入区「导入」按钮;主线程调):读文件(防穿越+
     * 25MB 上限,失败留置+lastError)→ [routeImport](kindHint=null 字节仲裁)
     * → 成功移 done/ 归档(归档失败不算导入失败,echo 附注)。导入只动卡/书
     * 库键,不写 AI 配置键,与重建链无互斥面,不设 busy 闸(与 deactivate/
     * delete 的「会话触碰与重建互斥」闸语义区分);独立书导入后活会话热应用
     * (手机正本 applyLorebookToSession 口径——绑定/全局落点已由 [routeImport]
     * 定好,主线程段直写 session.lorebook,见 [hotApplyLorebook];无会话 = 仅
     * 持久,重启/下次装配由库正本重放恢复)。
     *
     * @return 完成 echo(含「卡/书/内嵌书提取绑定/生效落点」事实;调用方上屏)。
     */
    suspend fun importInboxFile(fileName: String): String {
        val (route, echo) = withContext(Dispatchers.IO) {
            val bytes = importInbox.read(fileName)
            if (bytes == null) {
                val reason = importInbox.lastError ?: "文件不可读"
                log("IMPORT: inbox '$fileName' 拒绝: $reason(文件留置)")
                return@withContext null to "导入失败: $reason(文件留置收件箱)"
            }
            val routed = routeImport(bytes, fileName, kindHint = null, cards, lorebooks)
            if (routed is ImportRoute.Failed) {
                log("IMPORT: inbox '$fileName' ${routed.echo}(文件留置)")
                return@withContext null to routed.echo + "(文件留置收件箱)"
            }
            val archiveNote =
                if (importInbox.moveToDone(fileName)) ""
                else ";注意: ${importInbox.lastError ?: "归档 done/ 失败"}(文件留置,重导入会重放)"
            log("IMPORT: inbox '$fileName' → ${routed.echo}$archiveNote")
            routed to routed.echo + archiveNote
        }
        // 独立书导入的会话热应用(主线程段,与 lore 操作入口同一缝;卡导入不动
        // ——内嵌书绑的是新卡,激活卡生效面不变,与手机正本 extractEmbedded
        // Lorebook 不 applyTo 同口径)
        if (route is ImportRoute.BookImported) hotApplyLorebook()
        return echo
    }

    /**
     * SAF 回传导入([XrDocumentImporter] 双码回传 → MainActivity → 本缝;主线程
     * 调):bytes 读取在本缝的 IO 段(回传回调不碰 IO,计划 §5.2),分流走
     * [routeImport](kindHint=发起方 kind 直入,失败不跨类静默兜底);独立书
     * 导入后活会话热应用([importInboxFile] 同款手机正本口径,主线程段)。
     *
     * @return 完成 echo(调用方上屏)。
     */
    suspend fun importSafDocument(kind: XrImportKind, uri: Uri): String {
        val (route, echo) = withContext(Dispatchers.IO) {
            val bytes = runCatching {
                appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull()
            if (bytes == null) {
                val failure = "导入失败: 文档流不可读(scheme=${uri.scheme})"
                log("IMPORT: SAF ${kind.label} $failure")
                return@withContext null to failure
            }
            // 建议名取尾段(书落盘名经 LorebookLibrary.save 消毒;卡名来自卡本体不受此影响)
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: "saf_import"
            val routed = routeImport(bytes, name, kindHint = kind, cards, lorebooks)
            log("IMPORT: SAF ${kind.label} → ${routed.echo}")
            routed to routed.echo
        }
        if (route is ImportRoute.BookImported) hotApplyLorebook()
        return echo
    }

    /** host 导入缝的分流产物([echo] = 上屏文案,含「卡/书/内嵌书提取绑定」事实)。 */
    sealed class ImportRoute {
        abstract val echo: String

        /** 卡导入成功([embeddedBookFile] 非空 = 内嵌书已提取并绑定该卡)。 */
        data class CardImported(
            val entry: CharacterCardStore.Entry,
            val embeddedBookFile: String?,
        ) : ImportRoute() {
            override val echo: String
                get() = "已导入卡「${entry.card.name}」(文件=${entry.fileName})" +
                    (embeddedBookFile?.let { ";内嵌世界书已提取并绑定($it)" } ?: "")
        }

        /**
         * 书导入成功([LorebookLibrary.Entry.source] = imported/embedded;
         * [boundCardFile] = 生效落点——非空 = 已绑该激活卡,空 = 无激活卡已设
         * 全局书,手机正本 importLorebookBytes 同款语义;echo 声明落点事实)。
         */
        data class BookImported(
            val entry: LorebookLibrary.Entry,
            val boundCardFile: String?,
        ) : ImportRoute() {
            override val echo: String
                get() = "已导入世界书「${entry.fileName}」(来源=${entry.source})" +
                    (boundCardFile?.let { ";已绑定激活卡($it)" } ?: ";无激活卡,已设全局书")
        }

        /** 分流失败(reason 如实;SAF 臂不跨类兜底,inbox 臂文件留置)。 */
        data class Failed(val reason: String) : ImportRoute() {
            override val echo: String get() = "导入失败: $reason"
        }
    }

    // ── 世界书操作(分片5;页手指路径与 lore 冒烟同一条执行面)────────────────

    /**
     * 书操作后的会话热应用([LorebookLibrary.applyTo] 正本口径:书与开关一起
     * 直写 session.lorebook/lorebookEnabled,AvatarSession.kt:646/650 两个
     * @Volatile 字段;请求时生效,不重建会话)。无会话 = 仅持久(库 prefs+
     * filesDir 正本保证,重启/下次装配经 SelectCharacter.onSessionAvailable
     * 重放恢复)。
     *
     * @return 是否热应用(true=有活会话且已直写;false=无会话)。
     */
    private fun hotApplyLorebook(): Boolean {
        val session = brain.session ?: return false
        lorebooks.applyTo(session, cards.activeFile)
        log("LORE: 已热应用会话(lorebook=${session.lorebook != null} " +
            "enabled=${session.lorebookEnabled} activeCard=${cards.activeFile ?: "无"})")
        return true
    }

    /** 世界书页行快照(文本 = [XrPanelLoreCmd.listRow] 正本;lore 冒烟 list 面同源)。 */
    fun lorePageRows(): List<XrPanelLoreCmd.PageRow> {
        val globalFile = lorebooks.globalFile
        val boundFile = lorebooks.boundFile(cards.activeFile)
        return lorebooks.entries.mapIndexed { i, e ->
            XrPanelLoreCmd.PageRow(
                index1 = i + 1,
                text = XrPanelLoreCmd.listRow(
                    index = i + 1,
                    fileName = e.fileName,
                    entryCount = e.book.entries.size,
                    source = e.source,
                    global = e.fileName == globalFile,
                    boundActive = e.fileName == boundFile,
                ),
                global = e.fileName == globalFile,
                boundActive = e.fileName == boundFile,
            )
        }
    }

    /** 书列表行文本(lore 冒烟 list 面 = [lorePageRows] 的文本面)。 */
    fun loreRows(): List<String> = lorePageRows().map { it.text }

    /**
     * 生效书快照(lore active/页「生效书」行/state lore 行共用):绑定/全局文件
     * 均经书库存留校验(镜像 LorebookLibrary.activeBookFor 口径——绑定书已删时
     * 落全局,全局也失 = 无生效书),生效书 = 卡绑定 > 全局。
     */
    fun loreActiveInfo(): XrPanelLoreCmd.ActiveInfo {
        val entries = lorebooks.entries
        val cardFile = cards.activeFile
        val bound = lorebooks.boundFile(cardFile)?.takeIf { f -> entries.any { it.fileName == f } }
        val global = lorebooks.globalFile?.takeIf { f -> entries.any { it.fileName == f } }
        val effective = bound ?: global
        val count = effective
            ?.let { f -> entries.first { it.fileName == f } }?.book?.entries?.size ?: 0
        return XrPanelLoreCmd.ActiveInfo(
            enabled = lorebooks.enabled,
            activeCardFile = cardFile,
            boundFile = bound,
            globalFile = global,
            effectiveFile = effective,
            effectiveEntries = count,
        )
    }

    /** state lore 行(总开关/生效书/条目数/绑定上下文/库册数;describeState 消费)。 */
    fun describeLore(): String {
        val info = loreActiveInfo()
        return "enabled=${if (info.enabled) "on" else "off"} " +
            "生效书=${info.effectiveFile ?: "无"}" +
            (if (info.effectiveFile != null) {
                "(${info.effectiveEntries} 条,${if (info.effectiveFromCard) "卡绑定" else "全局"})"
            } else {
                ""
            }) +
            " 卡绑定=${info.boundFile ?: "无"} 全局=${info.globalFile ?: "无"} " +
            "册数=${lorebooks.entries.size}"
    }

    /**
     * 总开关(持久+热应用):库 setEnabled 落 demo_settings,活会话 applyTo 直写
     * lorebookEnabled(关 = 会话侧不扫描不注入,书字段保留)。
     */
    fun setLorebookEnabled(on: Boolean): String {
        lorebooks.setEnabled(on)
        return XrPanelLoreCmd.enabledEcho(on, hotApplyLorebook())
    }

    /**
     * 设全局书([bookFile] null = 清除,`lore global null` 写法);文件须在书库
     * (防把已删文件名写进全局位)。写后热应用。
     */
    fun setLorebookGlobal(bookFile: String?): String {
        if (bookFile != null && lorebooks.entries.none { it.fileName == bookFile }) {
            return "lore: 书 '$bookFile' 不在书库(先 lore list 对序)"
        }
        lorebooks.setGlobal(bookFile)
        return XrPanelLoreCmd.globalEcho(bookFile, hotApplyLorebook())
    }

    /**
     * 绑定书到卡([cardFile] null = 当前激活卡;卡/书都须在库)。卡导入自动提取
     * 的内嵌书绑定同键,重绑即覆盖;写后热应用(激活卡绑定书变化即刻生效)。
     */
    fun bindLorebook(bookFile: String, cardFile: String?): String {
        val target = cardFile ?: cards.activeFile
            ?: return XrPanelLoreCmd.cardRequiredEcho()
        if (cards.cards.none { it.fileName == target }) {
            return "lore: 卡 '$target' 不在卡库(char list 对名)"
        }
        if (lorebooks.entries.none { it.fileName == bookFile }) {
            return "lore: 书 '$bookFile' 不在书库(先 lore list 对序)"
        }
        lorebooks.bindCard(target, bookFile)
        return XrPanelLoreCmd.boundEcho(bookFile, target, hotApplyLorebook())
    }

    /**
     * 解绑卡的书绑定([cardFile] null = 当前激活卡;世界书页「解绑」按钮面)。
     * 本就无绑定 = 零写动如实回显;写后热应用(解绑激活卡 = 会话书回退全局,
     * applyTo 正本口径)。
     */
    fun unbindLorebook(cardFile: String?): String {
        val target = cardFile ?: cards.activeFile
            ?: return XrPanelLoreCmd.cardRequiredEcho()
        if (cards.cards.none { it.fileName == target }) {
            return "lore: 卡 '$target' 不在卡库(char list 对名)"
        }
        val prev = lorebooks.boundFile(target)
        if (prev == null) return XrPanelLoreCmd.unboundEcho(target, null, hotApplyLorebook())
        lorebooks.bindCard(target, null)
        return XrPanelLoreCmd.unboundEcho(target, prev, hotApplyLorebook())
    }

    /**
     * 删除书(LorebookLibrary.delete 正本语义:磁盘文件+索引+卡绑定+全局位引用
     * 一并清理,不另造删除链);删的是生效书时热应用即把会话书回退到次优
     * (全局)/无。文件不在书库 = 拒绝(防对已删书重放空操作)。
     */
    fun deleteLorebook(bookFile: String): String {
        if (lorebooks.entries.none { it.fileName == bookFile }) {
            return "lore: 书 '$bookFile' 不在书库(先 lore list 对序)"
        }
        val diskRemoved = lorebooks.delete(bookFile)
        return XrPanelLoreCmd.deletedEcho(bookFile, diskRemoved, hotApplyLorebook())
    }

    // ── 拟人感操作(阶段4 分片1;§6.1 ①热应用类,与 lore 操作同款纪律)────────

    /**
     * 应用一份拟人感设置(阶段4 分片1;S2 `panel liveness set` 与拟人感 UI 共用
     * 这一个入口):[UpdateLiveness.update] 持久化(demo_settings 的 motion_* 七
     * 键)+ [UpdateLiveness.applyTo] 活会话实时热应用([AvatarSession
     * .applyLivenessSettings] 正本口径:呼吸走 controller、视线/眨眼走 faceDriver,
     * 全部即时生效、**不重建会话**)。
     *
     * 纪律(计划 §6.1 ①热应用类,与 lore 操作同款):**不认领共享状态机、不设
     * busy 闸**——本操作只写 motion_* 键与 FaceDriver/breathEngine 会话态,不触
     * 碰历史/重建链,与保存/上下文/人物事务无互斥面;模型重载(加载窗口)窗口内
     * 调用也安全:applyLivenessSettings 经 actor 桥落「未接线安全空档」,窗口后由
     * XrAvatarPipeline.breathSettings 重挂 + 会话重放链兜住。
     *
     * 无会话 = 仅持久(与 lore 同款:重启/下次装配由 XrBrainHost 会话重放链的
     * [UpdateLiveness.applyTo] 恢复)。
     *
     * @param m 新设置(七字段整份提交;字段级修改由调用方先经 [XrLivenessLine]
     *   .parseValue 对当前值 copy 产出——取值域 clamp 正本在那边)。
     * @return 回显([XrLivenessLine.APPLIED_ECHO] 正本;调用方上屏)。
     */
    fun applyLiveness(m: MotionSettings): String {
        liveness.update(m)
        liveness.applyTo(brain.session)
        log("LIVENESS: 已应用 ${XrLivenessLine.valuesLine(m)}" +
            "(${XrLivenessLine.APPLIED_ECHO};会话(重)建后自动重放," +
            (if (brain.session != null) "活会话已热应用" else "无会话仅持久") + ")")
        return XrLivenessLine.APPLIED_ECHO
    }

    /**
     * 拟人感当前取值一行(XR-STATE liveness 行 = [XrBrainHost.describeState] 消
     * 费;文案正本 [XrLivenessLine.stateLine]):`liveness: breath=on amp=1.00
     * rate=15.0 saccade=on jitter=0.080 blink=on ivl=3.5`。
     */
    fun describeLiveness(): String = XrLivenessLine.stateLine(liveness.settings)

    // ── 人物切换事务(分片3;评审#1 认领先行/voice 后置持久/失败臂统一)────────

    /**
     * 人物切换事务状态机(纯 JVM [XrCharacterTx];执行体在本类,校验输入现读
     * 各库装配)。与共享状态机的配对不变量:本机在途 ⇒ 共享机 busy——执行体
     * 每笔事务都先 requestApplySave 认领,故共享机空闲时本机必不在途(接线错误
     * 的防御臂见 [activateCharacter] 内)。
     */
    private val charTx = XrCharacterTx()

    /**
     * 在途事务的执行面上下文(认领后建立;AWAIT_MODEL_CHOICE 挂起与 PREPARING
     * 轮询期间保留,任一终态清空)。状态机只载决策面(卡名/候选/目标),快照/
     * 代次/激活实体在此。
     */
    private var charTxContext: CharTxContext? = null

    /** [charTxContext] 的载体(private;执行面字段不出本类)。 */
    private class CharTxContext(
        /** 共享状态机认领代次(markApplyFailed / rebuildSession 时序用)。 */
        val applyGen: Long,
        /** pre-tx 快照(rebuildSession 穿透用;失败臂的身份还原/内存回指源)。 */
        val preApply: XrPreApplySnapshot,
        /** pre-tx 的 AI 配置全量快照(AiChatPrefs 形态,saveAiPrefs 契约口径;
         *  评审#1 失败臂统一还原源——rebuild 失败臂用它整份回写 SP,voice 写动
         *  随之还原。与 [preApply].prefs(XrAiPrefs 读模型)同读一份 SP)。 */
        val preTxPrefs: AiChatPrefs,
        /** 目标卡(激活实体;activate 的入参)。 */
        val entry: CharacterCardStore.Entry,
        /** 激活前的当前卡文件名(null=无激活卡;activate 失败臂还原源——
         *  setActive 是 activate 唯一的持久写动,还原后重试=完整激活,不被
         *  「同卡 no-op」吞掉)。 */
        val preActiveCardFile: String?,
        /** 解析后绑定音色(null=空绑定沿用全局,不写音色维度)。 */
        val boundVoice: String?,
        /** 本事务要切的模型文件名(绑定模型或替代选择;null=无模型维度)。 */
        var modelFile: String?,
    )

    /**
     * 模型切换执行缝(人物事务消费 [XrAvatarPipeline] 的最小面;MainActivity
     * armModelPipeline 装配后注入,null = 渲染面未就绪/切换链未装配):发起切换
     * 与读收口状态各一缝,pipeline 的闸序/装配序/回调链不经此改动(分片2 合同
     * 原样)。收口判据 = [busyReason] 清零(pipeline 状态机 Idle/FellBack),
     * 成败按 [currentModelFile] 是否已为目标名裁决——pipeline 自身的失败恢复臂
     * (重载旧模型/兜底默认 VRM)保持分片2 原样,事务只认「目标是否已装载」。
     * 发起切换返回 [XrAvatarPipeline.SwitchOutcome](结构化受理/拒绝,评审修复:
     * 拒绝 = 装载未发生,执行体即时失败释放认领,不白等别人的装载收口)。
     */
    class XrModelSwitchSeam(
        /** 发起切换(=XrAvatarPipeline.switchToOutcome;结构化受理/拒绝)。 */
        private val switchTo: (assetPath: String) -> XrAvatarPipeline.SwitchOutcome,
        /** 切换在途拒绝原因(null=收口;pipeline.busyReason)。 */
        val busyReason: () -> String?,
        /** 当前装载模型名(=XrAvatarPipeline.describeCurrentModel;透传态为描述文案)。 */
        val currentModelFile: () -> String,
    ) {
        /** 发起切换(转发;调用方在主线程)。 */
        fun switch(assetPath: String): XrAvatarPipeline.SwitchOutcome = switchTo(assetPath)
    }

    /** 模型切换执行缝(见 [XrModelSwitchSeam];未装配 = 渲染面未就绪)。 */
    var modelSwitchSeam: XrModelSwitchSeam? = null

    /**
     * 激活一张卡 = 人物切换事务入口(`panel char activate <n>` 与分片4 人物页
     * 共用;方案「评审#1 顺序修正」):
     * 1. **认领先行**:[XrBrainHost.requestApplySave] 先于一切写动——busy 拒绝
     *    (SAVED/APPLYING 在途)发生在任何 prefs 写动之前,连发激活的被拒者
     *    零 prefs 写动;
     * 2. pre-tx 快照(XrPreApplySnapshot = XrAiPrefs.load+contexts.contextId/
     *    identitySig,供 rebuildSession 穿透;loadAiPrefs(sp) 的 AiChatPrefs 全量
     *    快照供失败臂 saveAiPrefs 正本口径回写):全部失败臂的统一还原源;
     * 3. 校验(纯机器 [XrCharacterTx.validate] 四臂):卡可解析(序号解析天然
     *    成立)/绑定书∈书库/绑定模型∈knownModels(assets vrms);音色空绑定 =
     *    沿用全局([XrCharacterTx.resolveBoundVoice]),不算失败。失败臂 =
     *    共享机 SAVED 阶段 markFailed,零 prefs 写动;
     * 4. AWAIT_MODEL_CHOICE(绑定模型缺失):挂起事务,候选 = knownModels,
     *    `char model <n>` 选替代(**仅本次生效,不回写绑定**)/`char cancel`
     *    取消(同 SAVED 臂);
     * 5. PREPARING:[XrAvatarPipeline.switchTo] 装载「vrms/绑定模型」,等收口
     *    (pipeline 状态机 busy 清零)按「当前装载名 == 目标名」判成败。失败
     *    回调发生在 beginApply 之前 = SAVED 态 → SAVED 失败臂(voice 尚未写,
     *    零还原;旧模型恢复臂由分片2 pipeline 承担);
     * 6. **成功回调后 voice 持久**(评审#1 顺序):loadAiPrefs.copy(voice=绑定
     *    音色非空时)→saveAiPrefs;rebuild 的 buildSession 现读 prefs 即拿到
     *    (满足时序),SelectCharacter.activate 内的 voiceRestore 因现值已同
     *    不再重复写;
     * 7. COMMITTING:rebuildSession(preApply, rotated=false, currentId,
     *    kind=人物切换)——失败臂 = 阶段2 机制(rebuildSession 内 restoreContextIdentity
     *    +内存回指 preApply),本侧再补 SP 的 AI 配置键还原(saveAiPrefs(preTxPrefs),
     *    覆盖第 6 步的 voice 写动);active card 未变(activate 未调);
     * 8. APPLIED:selectCharacter.activate(entry)(setActive 持久 + 卡人设 +
     *    lorebooks.applyTo + session.clearHistory 清当前历史 = 手机正本语义,
     *    非新建 context + 开场白三策略/chooser 意图),字幕显示面与已清历史对齐。
     *
     * 无会话不设特殊分支:rebuildSession 对 session=null 的形状 = 直接 build
     * 新会话(ContextHandover.handOver(null)),失败臂照常回落,事务出口完整。
     *
     * @return 完成 echo(调用方上屏/进 lastNotice;同步「已接受」由命令层先回)。
     */
    suspend fun activateCharacter(index1: Int): String {
        // 目标解析(纯读,不触状态):序号越界不认领、不写任何东西
        val entries = cards.cards
        val entry = entries.getOrNull(index1 - 1)
            ?: return XrPanelCharCmd.targetNotFoundEcho("activate", index1, entries.size)
        // ①认领先行:busy 拒绝先于一切写动
        if (!brain.requestApplySave()) {
            return brain.applyStatus.value.busyRejectMessageNeutral("人物切换")
        }
        val applyGen = brain.applyStatus.value.generation
        // ②pre-tx 快照(评审#1 失败臂统一还原源):XrPreApplySnapshot 供 rebuildSession
        //   穿透(身份还原/内存回指),AiChatPrefs 全量快照供失败臂 saveAiPrefs 正本口径回写
        val preApply = XrPreApplySnapshot(
            prefs = XrAiPrefs.load(appContext),
            contextId = contexts.contextId,
            identitySig = contexts.identitySig,
        )
        val preTxPrefs = loadAiPrefs(sp)
        // ③校验(纯机器四臂;书缺失/卡不可解析在此臂终结,零 prefs 写动)
        val binding = bindings.forCard(entry.fileName)
        val boundVoice = charTx.resolveBoundVoice(binding?.voice)
        val boundModel = binding?.modelFile?.takeIf { it.isNotBlank() }
        val validation = charTx.validate(
            entryResolved = true,
            boundModel = boundModel,
            knownModels = knownModelFiles(),
            boundBook = lorebooks.boundFile(entry.fileName)?.takeIf { it.isNotBlank() },
            knownBooks = lorebooks.entries.map { it.fileName },
        )
        val started = charTx.begin(entry.fileName, validation)
        if (started == null) {
            // tx 机 busy 而共享机已认领 = 配对不变量被破坏(防御臂):释放认领,
            // 如实回显 tx 机现场(正常接线不可达,XrCharacterTxTest 锁 busy 拒绝)
            val reason = charTx.busyRejectMessage()
            brain.markApplyFailed(applyGen, "$reason;共享认领已释放")
            return reason
        }
        if (started is XrCharacterTx.State.Failed) {
            // 校验失败臂(卡不可解析/书缺失):SAVED 阶段 markFailed,零 prefs 写动
            brain.markApplyFailed(applyGen, started.reason)
            return XrPanelCharCmd.failedEcho("activate", started.reason)
        }
        charTxContext = CharTxContext(
            applyGen = applyGen,
            preApply = preApply,
            preTxPrefs = preTxPrefs,
            entry = entry,
            preActiveCardFile = cards.activeFile,
            boundVoice = boundVoice,
            modelFile = if (started is XrCharacterTx.State.AwaitModelChoice) null else boundModel,
        )
        return when (started) {
            is XrCharacterTx.State.AwaitModelChoice ->
                // 挂起:候选清单回显,等 char model <n> / char cancel 续行
                XrPanelCharCmd.awaitModelEcho(
                    entry.card.name, started.missingModel, started.alternatives)
            is XrCharacterTx.State.Validated -> prepareAndCommit()
            else -> {
                // 不可达(begin 只落三态);防御收口释放认领
                val reason = "事务发起未落预期态(${charTx.describe()})"
                brain.markApplyFailed(applyGen, reason)
                XrPanelCharCmd.failedEcho("activate", reason)
            }
        }
    }

    /**
     * 缺失模型的替代选择(`panel char model <n>`;AWAIT_MODEL_CHOICE 续行):
     * [index1] = 候选清单序号(**仅本次生效不回写绑定**——绑定正本语义 = 隐式
     * 记忆,只在用户真改配置时写);null(不带参)= 重列待选候选;选择后从事务
     * 的 PREPARING 段继续(装载→voice→rebuild→activate,同 [activateCharacter]
     * 第 5-8 步)。
     */
    suspend fun chooseAlternativeModel(index1: Int?): String {
        val st = charTx.state
        val ctx = charTxContext
        if (st !is XrCharacterTx.State.AwaitModelChoice || ctx == null) {
            return "char model: 无待选模型事务(绑定模型缺失的 activate 才进入候选选择)"
        }
        if (index1 == null) {
            return XrPanelCharCmd.awaitModelEcho(
                ctx.entry.card.name, st.missingModel, st.alternatives)
        }
        val chosen = st.alternatives.getOrNull(index1 - 1)
            ?: return XrPanelCharCmd.targetNotFoundEcho("model", index1, st.alternatives.size)
        if (!charTx.chooseReplacement(chosen)) {
            return "char model: 选择被拒(事务状态已变化: ${charTx.describe()})"
        }
        ctx.modelFile = chosen
        return prepareAndCommit()
    }

    /**
     * 取消进行中的人物切换事务(`panel char cancel`):仅校验/选择阶段可达
     * (纯机器裁决,PREPARING 起装载窗口不可中断=既有 loadGate 语义);取消 =
     * SAVED 阶段失败臂(零 prefs 写动,认领释放),重试 = 重新 activate。
     */
    fun cancelCharacterTx(): String {
        if (!charTx.cancel()) {
            return when (charTx.state) {
                is XrCharacterTx.State.Idle,
                is XrCharacterTx.State.Applied,
                is XrCharacterTx.State.Failed,
                -> "char cancel: 无进行中的人物切换事务"
                else ->
                    "char cancel: 当前阶段不可取消(${charTx.describe()};" +
                        "装载窗口期不可中断,等收口后再试)"
            }
        }
        val ctx = charTxContext
        if (ctx != null) brain.markApplyFailed(ctx.applyGen, XrCharacterTx.CANCEL_REASON)
        charTxContext = null
        return XrCharacterTx.CANCEL_REASON + ";认领已释放,可重新发起"
    }

    /**
     * 事务的 PREPARING→COMMITTING→APPLIED 段([activateCharacter]/
     * [chooseAlternativeModel] 共用续行;失败臂与各步时序见 [activateCharacter]):
     * 装载收口等待 → voice 持久 → rebuild(kind=人物切换)→ activate。
     * 入口两形态:Validated(直接激活,先推进 PREPARING)/ Preparing(替代选择
     * 续行,[chooseReplacement] 已推进)。
     */
    private suspend fun prepareAndCommit(): String {
        val ctx = requireNotNull(charTxContext) { "prepareAndCommit 需在途事务上下文" }
        val targetModel = ctx.modelFile
        if (charTx.state is XrCharacterTx.State.Validated) {
            check(charTx.proceed(targetModel)) { "PREPARING 推进被拒: ${charTx.describe()}" }
        } else {
            check(charTx.state is XrCharacterTx.State.Preparing) {
                "续行入口态异常: ${charTx.describe()}"
            }
        }
        if (targetModel != null) {
            val seam = modelSwitchSeam
            if (seam == null) {
                // 切换链未装配(渲染面未就绪):SAVED 臂释放,零 prefs 写动
                val reason = "模型切换链未装配(渲染面未就绪;稍后再试)"
                charTx.fail(reason)
                brain.markApplyFailed(ctx.applyGen, reason)
                charTxContext = null
                return XrPanelCharCmd.failedEcho("activate", reason)
            }
            // 发起装载(主线程;窗口期 XR 循环交透视空帧,人物暂隐状态行可见)
            val asset = "vrms/$targetModel"
            val receipt = seam.switch(asset)
            log("CHAR-TX: pipeline.switchTo($asset) → ${receipt.echo}")
            if (receipt is XrAvatarPipeline.SwitchOutcome.Rejected) {
                // 受理/拒绝回显消费(评审修复:pipeline.busy 等同步拒绝此前只进
                // 日志,事务照旧 awaitPipelineSettled 白等别人的装载收口——至多
                // 60s,期间共享认领被拉长,设置页/ctx 操作全被 busy 拒)。拒绝 =
                // 装载未发生,即时按 SAVED 臂失败释放(结构同下方收口失败臂);
                // voice 尚未写,零还原。重试 = 等在途装载收口后重新 activate
                //(目标已在装即 AlreadyCurrent,收口判据立即成立)。
                charTx.pipelineSettled(mounted = false, reason = receipt.echo)
                brain.markApplyFailed(ctx.applyGen, receipt.echo)
                charTxContext = null
                return XrPanelCharCmd.failedEcho("activate", receipt.echo)
            }
            val settle = awaitPipelineSettled(seam, targetModel)
            if (!settle.first) {
                // pipeline 失败回调发生在 beginApply 之前 = SAVED 态(评审#2 收口):
                // SAVED 失败臂释放;voice 尚未写,零还原;旧模型恢复臂归分片2 pipeline
                charTx.pipelineSettled(mounted = false, reason = settle.second)
                brain.markApplyFailed(ctx.applyGen, settle.second)
                charTxContext = null
                return XrPanelCharCmd.failedEcho("activate", settle.second)
            }
        }
        check(charTx.pipelineSettled(mounted = true)) { "COMMITTING 推进被拒: ${charTx.describe()}" }
        // 成功回调后 voice 持久(评审#1 顺序;rebuild 的 buildSession 现读 prefs 即拿到)
        if (ctx.boundVoice != null) {
            try {
                saveAiPrefs(sp, loadAiPrefs(sp).copy(voice = ctx.boundVoice))
                log("CHAR-TX: 卡绑定音色已落盘 voice=${ctx.boundVoice}(装载成功后、rebuild 前)")
            } catch (t: Throwable) {
                // SAVED 臂(rebuild 尚未 beginApply):写动可能已部分落盘,按
                // pre-tx 全量快照回写还原(评审#1 失败臂统一;装载不改 prefs)
                val reason = "卡绑定音色落盘失败: ${t.message ?: t::class.java.simpleName}"
                runCatching { saveAiPrefs(sp, ctx.preTxPrefs) }
                charTx.commitFailed(reason)
                brain.markApplyFailed(ctx.applyGen, reason)
                charTxContext = null
                return XrPanelCharCmd.failedEcho("activate", reason)
            }
        }
        // COMMITTING:rebuild(失败臂 = 阶段2 机制:身份还原+内存回指 preApply)
        val currentId = contexts.contextId
        val outcome = brain.rebuildSession(
            ctx.preApply,
            contextRotated = false,
            newContextId = currentId,
            kind = XrRebuildKind.CHARACTER_SWITCH,
        )
        if (outcome != XrRebuildOutcome.APPLIED) {
            // 评审#1 失败臂统一:voice 写动按 pre-tx 快照还原(镜像 apply 失败臂的
            // saveAiPrefs(sp, previous) 写法;active card 未变,activate 未调;
            // 模型无恢复臂——装载已成功,rebuild 失败不卸模型)
            saveAiPrefs(sp, ctx.preTxPrefs)
            val reason = brain.applyStatus.value.reason ?: outcome.name
            charTx.commitFailed("会话重建失败($outcome): $reason")
            charTxContext = null
            return XrPanelCharCmd.failedEcho(
                "activate",
                "$reason(人物/音色/上下文已按切换前还原" +
                    (targetModel?.let { ";绑定模型已切换至 $it" } ?: "") +
                    ",重新激活可重试)",
            )
        }
        // APPLIED:activate 全链(setActive 持久+卡人设+书+清当前历史+开场白三策略)
        try {
            selectCharacter.activate(ctx.entry)
        } catch (t: Throwable) {
            // activate 失败臂(评审修复:事务全链最后一个无出口的推进步——上游
            // voice/rebuild/校验全有失败臂,唯 activate 裸奔:抛错未捕获 = 协程
            // 异常崩进程;进程若存活则 tx 机楔死 Committing,后续激活全被拒到
            // 重启,违背 XrCharacterTx「全链任何认领后的失败都有推进出口」不变量)。
            // 收口三件事:①激活卡按激活前值还原——setActive 是 activate 唯一的
            // 持久写动(异常必发生在其之后),还原后重试=完整激活,不被 activate
            // 的「同卡 no-op」吞掉;②commitFailed 给 tx 机出口(共享机已随
            // rebuild APPLIED 终态,markApplyFailed 代次不再接受,跳过);③echo
            // 如实声明残留(会话已重建,人物面可能只写入了一部分,重新激活收敛)。
            val reason = "卡激活执行失败: ${t.message ?: t::class.java.simpleName}"
            log("CHAR-TX: activate 异常收口: $reason(激活卡还原为 ${ctx.preActiveCardFile ?: "无"})")
            runCatching { selectCharacter.setActive(ctx.preActiveCardFile) }
                .onFailure { log("CHAR-TX: 激活卡还原失败: ${it.message ?: it::class.java.simpleName}") }
            charTx.commitFailed(reason)
            charTxContext = null
            return XrPanelCharCmd.failedEcho(
                "activate",
                reason + "(激活卡已还原切换前值;会话已按人物切换重建,人物面可能只完成一部分" +
                    "——重新激活可重试)",
            )
        }
        check(charTx.committed()) { "APPLIED 推进被拒: ${charTx.describe()}" }
        charTxContext = null
        brain.resetSubtitlePanel()
        return XrPanelCharCmd.activatedEcho(
            ctx.entry.card.name,
            targetModel,
            chooserHintOrNull(),
        )
    }

    /**
     * 等模型装载收口(pipeline 状态机 busy 清零即收口,主线程轮询——轮询只读
     * pipeline 观测面,不触碰渲染状态;收口成败按「当前装载名 == 目标名」裁决,
     * 途中 pipeline 自身的失败恢复臂照分片2 原样执行,事务不干预)。
     *
     * 超时 = 事务失败(SAVED 臂释放认领):装载链(1-10s 量级×恢复臂至多两程)
     * 取 60s 上限防楔死;超时后 pipeline 继续自转,结果经 state avatar 行可见。
     *
     * @return (mounted, 失败原因)——成功时 second 为空串。
     */
    private suspend fun awaitPipelineSettled(
        seam: XrModelSwitchSeam,
        targetModel: String,
    ): Pair<Boolean, String> {
        val deadline = SystemClock.elapsedRealtime() + CHAR_TX_SWITCH_TIMEOUT_MS
        while (true) {
            val busy = seam.busyReason()
            if (busy == null) {
                val current = seam.currentModelFile()
                return if (current == targetModel) {
                    Pair(true, "")
                } else {
                    Pair(
                        false,
                        "绑定模型 '$targetModel' 未装载(当前=$current;切换链失败恢复臂已执行," +
                            "详见 state avatar 行)",
                    )
                }
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                return Pair(
                    false,
                    "等待模型装载收口超时(${CHAR_TX_SWITCH_TIMEOUT_MS / 1000}s;" +
                        "切换链仍在途,结果见 state avatar 行;事务已释放可重试)",
                )
            }
            delay(CHAR_TX_SWITCH_POLL_MS)
        }
    }

    /** 开场白待选提示(activate 后 chooser 意图挂起时随成功 echo 附;null=无)。 */
    private fun chooserHintOrNull(): String? =
        if (selectCharacter.greetingChooser.value != null) {
            "开场白待选:char greeting [n] 查看候选并选择"
        } else {
            null
        }

    /**
     * 取消激活(`panel char deactivate`;直连不走事务):session 存在即
     * clearCharacterCard+clearHistory+书回退全局;无会话 = 仅状态翻转,后续
     * 会话不再重放卡(onSessionAvailable else 分支)。busy(保存/重建在途)拒绝
     * ——clearHistory 类会话触碰与重建链互斥(防御;正常操作窗口不重叠)。
     */
    fun deactivateCharacter(): String {
        if (brain.applyStatus.value.busy) {
            return brain.applyStatus.value.busyRejectMessageNeutral("取消激活")
        }
        if (cards.activeFile == null) {
            return "char deactivate: 当前无激活卡"
        }
        selectCharacter.deactivate()
        brain.resetSubtitlePanel()
        return "已取消激活(卡人设清空、当前历史清空、世界书回退全局" +
            if (brain.session == null) ";无会话,重建延迟到下次装配)" else ")"
    }

    /**
     * 删除卡(`panel char delete <n>`;直连不走事务):库删除+绑定/提示词覆盖/
     * 书绑定引用清理(LorebookLibrary.delete 已清绑定与全局位);删的是激活卡
     * = 同 [deactivateCharacter] 的会话侧语义。busy 拒绝同上;删非激活卡不动
     * 字幕显示面。
     */
    fun deleteCharacter(index1: Int): String {
        if (brain.applyStatus.value.busy) {
            return brain.applyStatus.value.busyRejectMessageNeutral("删除卡")
        }
        val entries = cards.cards
        val entry = entries.getOrNull(index1 - 1)
            ?: return XrPanelCharCmd.targetNotFoundEcho("delete", index1, entries.size)
        val wasActive = cards.activeFile == entry.fileName
        selectCharacter.deleteCard(entry)
        if (wasActive) brain.resetSubtitlePanel()
        return "已删除卡「${entry.card.name}」(绑定/书绑定引用一并清理" +
            if (wasActive) ";删的是激活卡,会话卡人设与当前历史已清空)" else ")"
    }

    /**
     * 开场白 chooser 操作(`panel char greeting [n]`):不带参 = 列待选候选
     * (宏展开后预览);带参 = 按序号选择(展开文本交 [SelectCharacter.chooseGreeting],
     * 选择记入卡绑定 greetingIndex,P2-3 口径)。无待选意图 = 明示。
     */
    fun chooseGreeting(index1: Int?): String {
        val chooserFile = selectCharacter.greetingChooser.value
        if (chooserFile == null) {
            return "char greeting: 无待选开场白(带备选开场白的卡激活时才进入选择)"
        }
        val choices = greetingChoices(chooserFile)
        if (index1 == null) {
            return XrPanelCharCmd.greetingListEcho(chooserFile, choices)
        }
        val chosen = choices.getOrNull(index1 - 1)
            ?: return XrPanelCharCmd.targetNotFoundEcho("greeting", index1, choices.size)
        selectCharacter.chooseGreeting(chosen)
        return XrPanelCharCmd.greetingChosenEcho(index1)
    }

    /** 开场白候选(宏展开正本 = SelectCharacter.announceGreeting 同口径;1 起;
     *  internal = 人物页手指路径(分片4)与 char 冒烟共用,不出模块)。 */
    internal fun greetingChoices(file: String): List<String> {
        val entry = cards.cards.firstOrNull { it.fileName == file } ?: return emptyList()
        val card = entry.card
        return (listOf(card.firstMessage) + card.alternateGreetings)
            .map { expandCardMacros(it, card.name, USER_ALIAS).trim() }
    }

    /** tx 状态机当前快照(人物页结构消费:AWAIT 提示行/取消/禁用裁决;
     *  [describeCharTx] 是文本面)。 */
    val charTxState: XrCharacterTx.State
        get() = charTx.state

    /** 人物页卡行快照(文本 = [XrPanelCharCmd.listRow] 正本;[active] 供行着色)。 */
    data class CharPageRow(val index1: Int, val text: String, val active: Boolean)

    /** 卡列表行结构缝(人物页;文本正本与 char 冒烟 [characterRows] 同一份)。 */
    fun characterPageRows(): List<CharPageRow> {
        val active = cards.activeFile
        return cards.cards.mapIndexed { i, entry ->
            val b = bindings.forCard(entry.fileName)
            CharPageRow(
                index1 = i + 1,
                text = XrPanelCharCmd.listRow(
                    index = i + 1,
                    name = entry.card.name,
                    active = entry.fileName == active,
                    voice = charTx.resolveBoundVoice(b?.voice),
                    model = b?.modelFile?.takeIf { it.isNotBlank() },
                    book = lorebooks.boundFile(entry.fileName)?.takeIf { it.isNotBlank() },
                ),
                active = entry.fileName == active,
            )
        }
    }

    /** 卡列表行(名称/激活态/绑定 voice·model·book 徽标;[XrPanelCharCmd.listRow] 正本;
     *  char 冒烟 list 面 = [characterPageRows] 的文本面)。 */
    fun characterRows(): List<String> = characterPageRows().map { it.text }

    /** tx 状态机一行(XrBrainHost.describeState 的 tx 行;phase/gen/target)。 */
    fun describeCharTx(): String = charTx.describe()

    /** knownModels 全集(assets vrms;校验门与 SelectCharacter 端口共用一份口径)。 */
    private fun knownModelFiles(): List<String> =
        appContext.assets.list("vrms")?.filter { it.isNotBlank() }?.sorted() ?: emptyList()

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

        /**
         * host 导入缝的内容分流**唯一正本**(SAF 回传与 inbox 逐文件共用,不另
         * 设第二套分流逻辑;纯 JVM,[XrImportInboxTest] 锁定分流事实):
         * - [kindHint] 非空(SAF,发起方意图)= 直入臂:[XrImportKind.CARD] 只试
         *   卡、[XrImportKind.BOOK] 只试书,失败如实报错,禁止跨类静默兜底;
         * - [kindHint] 空(inbox,无意图可依)= 仲裁臂:先卡后书,**唯一修正** =
         *   JSON 双解析都成功时判书。依据(评审吸收会话实读):真实卡 V1/V2/V3/
         *   PNG 顶层均无 `entries`,LorebookParser 对卡字节恒 null,反向不成立;
         *   而带顶层 `name` 的 ST 世界书正本(LorebookLibraryTest.stBytes 形态)
         *   恰被 CharacterCardParser.fromFlatObject(只看顶层 name)判成卡——不
         *   修正会把标准书 JSON 吞成空壳卡。探针只解析不落库,零副作用。
         *
         * 卡成功后内嵌书提取绑定([LorebookLibrary.importFromCard],OMate 同款;
         * 空书不算失败不落库)。独立书成功后按手机正本 importLorebookBytes 同款
         * 语义定生效落点([bookImported]):有激活卡即 bindCard,无卡 setGlobal
         * ——落库不落生效位会让书躺在库里不进会话(与手机正本分歧已修)。
         */
        fun routeImport(
            bytes: ByteArray,
            suggestedName: String,
            kindHint: XrImportKind?,
            cards: CardLibrary,
            lorebooks: LorebookLibrary,
        ): ImportRoute {
            when (kindHint) {
                XrImportKind.CARD -> return when (val r = cards.importBytes(bytes)) {
                    is LibraryResult.Success -> cardImported(r.value, lorebooks)
                    else -> ImportRoute.Failed("不是可解析的角色卡(按发起方「人物卡」直入,不跨类兜底)")
                }
                XrImportKind.BOOK -> return when (val r = lorebooks.import(bytes, suggestedName)) {
                    is LibraryResult.Success -> bookImported(r.value, cards, lorebooks)
                    else -> ImportRoute.Failed("不是可解析的世界书(按发起方「世界书」直入,不跨类兜底)")
                }
                null -> Unit // inbox:字节仲裁臂,见下
            }
            // JSON 形探针:首个非空白字节为 '{'(Byte 无 isWhitespace,以 >0x20 跳
            // 过空白/控制符;UTF-8 引导字节按符号位为负也被跳过,BOM 前缀文件同款容忍)
            val jsonShaped = bytes.firstOrNull { it > ' '.code.toByte() } == '{'.code.toByte()
            val cardProbe = runCatching { CharacterCardParser.parse(bytes) }.getOrNull()
            val bookProbe = if (jsonShaped) runCatching {
                LorebookParser.parse(String(bytes, Charsets.UTF_8))
            }.getOrNull() else null
            return when {
                cardProbe != null && bookProbe != null ->
                    when (val r = lorebooks.import(bytes, suggestedName)) {
                        is LibraryResult.Success -> bookImported(r.value, cards, lorebooks)
                        else -> ImportRoute.Failed("世界书落库失败(双解析重叠判书后落库异常)")
                    }
                cardProbe != null ->
                    when (val r = cards.importBytes(bytes)) {
                        is LibraryResult.Success -> cardImported(r.value, lorebooks)
                        else -> ImportRoute.Failed("角色卡落库失败(卡解析通过但写盘异常)")
                    }
                bookProbe != null ->
                    when (val r = lorebooks.import(bytes, suggestedName)) {
                        is LibraryResult.Success -> bookImported(r.value, cards, lorebooks)
                        else -> ImportRoute.Failed("世界书落库失败")
                    }
                else -> ImportRoute.Failed("不是可解析的角色卡或世界书(卡/书解析均失败)")
            }
        }

        /**
         * 独立书导入成功产物(手机正本 MainActivity.importLorebookBytes 同款生效
         * 语义:落库后 `if (card != null) bindCard(card, fileName) else setGlobal
         * (fileName)`——导入即生效,不留「躺在库里不进会话」的零生效窗口);
         * 落点随 [ImportRoute.BookImported.boundCardFile] 交回显声明。
         */
        private fun bookImported(
            entry: LorebookLibrary.Entry,
            cards: CardLibrary,
            lorebooks: LorebookLibrary,
        ): ImportRoute {
            val card = cards.activeFile
            if (card != null) lorebooks.bindCard(card, entry.fileName) else lorebooks.setGlobal(entry.fileName)
            return ImportRoute.BookImported(entry, card)
        }

        /** 卡导入成功产物:内嵌书提取绑定(空书不落库 = importFromCard 契约,echo 不附书事实)。 */
        private fun cardImported(
            entry: CharacterCardStore.Entry,
            lorebooks: LorebookLibrary,
        ): ImportRoute {
            val embedded = entry.card.characterBook?.let { lorebooks.importFromCard(entry.fileName, it) }
            return ImportRoute.CardImported(entry, embedded?.fileName)
        }

        /** 开场白宏展开的用户代称(Lang.ZH 默认;PromptTexts ZH 正本同值)。 */
        private const val USER_ALIAS = "你"

        /**
         * 人物事务等模型装载收口的超时上限(装载 1-10s 量级 × 恢复臂至多两程,
         * 取 60s 防事务楔死;超时后 pipeline 继续自转,结果经 state 可见)。
         */
        private const val CHAR_TX_SWITCH_TIMEOUT_MS = 60_000L

        /** 装载收口轮询周期(主线程只读 pipeline 观测面,不触碰渲染状态)。 */
        private const val CHAR_TX_SWITCH_POLL_MS = 150L
    }
}
