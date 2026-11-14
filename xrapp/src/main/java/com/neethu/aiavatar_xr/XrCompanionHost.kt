package com.neethu.aiavatar_xr

import android.content.Context
import com.neethu.avatarcompanion.ai.AiChatPrefs
import com.neethu.avatarcompanion.ai.llmIdentitySignature
import com.neethu.avatarcompanion.ai.loadAiPrefs
import com.neethu.avatarcompanion.ai.saveAiPrefs
import com.neethu.avatarcompanion.card.CardBindings
import com.neethu.avatarcompanion.usecase.SelectContext
import com.neethu.avatarcompanion.usecase.UpdateAiSettings
import com.neethu.orchestrator.history.ConversationDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * XR 侧 :avatar-companion 用例装配(docs/xr-app-feature-port-plan.md §4.3;
 * 计划纪律「xrapp 只装配不重复实现业务」):AI 配置 prefs(键名契约正本
 * :avatar-companion 的 AiPrefsCodec,`demo_settings`)、卡绑定表、对话上下文、
 * AI 设置保存用例,以及「保存→应用→生效」入口 [apply]。
 *
 * 初始化两步(顺序不能换,2026-11-14 评审意见2):
 * 1. **种 ai_context_id**:缺失时写 [XrBrainHost.SESSION_ID]("xr_default")——
 *    SelectContext 自身的缺省 id 是 UUID,放任其初始化会给老设备换一个新上下文
 *    id,Room 里 xr_default 名下的既有历史全部「失联」;
 * 2. **采纳初始身份** [SelectContext.adoptInitialIdentity](其 KDoc 明言宿主
 *    init 调一次):不采纳则 onIdentityChanged 在存档 null 时只记录不轮换,
 *    首次改服务商不新建 context,保存链的轮换→重建验收必然误判。
 *
 * 保存生效链(分片4:契约与 UI 接线均已落,docs/xr-app-feature-port-plan.md
 * §6.1):[apply] → busy 检查(异步应用串行化,SAVED/APPLYING 期间新请求拒绝)
 * → [UpdateAiSettings.apply](全量写回 prefs + 身份签名变化轮换上下文)→
 * [XrBrainHost.rebuildSession](ContextHandover 契约 flush → close → build;
 * 失败臂按 pre-apply 快照恢复旧配置)。状态面 [applyStatus]:已保存 / 正在应用 /
 * 已生效 / 失败及原因(UiPanel 设置页「保存并生效」按钮与状态行消费)。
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

    /** 卡绑定表(CardBindings 纯 prefs 轻依赖;阶段2 无人物卡,读侧空表)。 */
    val bindings = CardBindings(sp)

    /** 对话上下文用例(Room DAO 注入:删除上下文可清消息行/会话行)。 */
    val contexts = SelectContext(
        sp,
        messagesDao = ConversationDatabase.getInstance(appContext).messageDao(),
        sessionsDao = ConversationDatabase.getInstance(appContext).sessionDao(),
    )

    /** AI 设置保存用例(activeCardFile=null:阶段2 无人物卡,音色写回天然 no-op)。 */
    private val updateAiSettings = UpdateAiSettings(
        prefs = sp,
        activeCardFile = { null },
        bindings = bindings,
        contexts = contexts,
    )

    init {
        // ①种 ai_context_id(缺失时写 xr_default,保现有设备 Room 历史连续)
        if (sp.getString(CONTEXT_ID_KEY, null) == null) {
            sp.edit().putString(CONTEXT_ID_KEY, XrBrainHost.SESSION_ID).apply()
        }
        // ②采纳初始身份(存档缺省 = 当前配置的签名,不轮换;KDoc 契约:宿主 init 调一次)
        contexts.adoptInitialIdentity(llmIdentitySignature(loadAiPrefs(sp)))
        brain.attachCompanion(this)
        log("COMPANION: 用例装配完成 context=${contexts.contextId} " +
            "sig=${contexts.identitySig} prefs=${XrAiPrefs.load(appContext).describe()}")
    }

    /** 保存/应用状态流(已保存/正在应用/已生效/失败及原因;持有方 XrBrainHost)。 */
    val applyStatus: StateFlow<XrApplyStatus> get() = brain.applyStatus

    /**
     * 保存并应用一份新配置(§6.1 保存生效链入口;分片4:UiPanel 设置页「保存并
     * 生效」按钮接线,主线程调用,单飞):
     * 1. busy 检查——上一次应用在途(SAVED/APPLYING)整单拒绝,**不写 prefs**
     *    (半套状态比全套更难对账);拒绝回显文案正本 [XrApplyStatus
     *     .busyRejectMessage](随当前在途阶段措辞,纯 JVM 锁定);
     * 2. 捕获 pre-apply 配置快照(XrAiPrefs.load 现读 SP,非 [XrBrainHost.prefs]
     *    内存值——后者由 rebuildSession 自管换新/回指);随后
     *    [UpdateAiSettings.apply]:全量写回 demo_settings(saveAiPrefs 契约正本,
     *    工具开关等键按默认值全量落盘——XR 不读但属契约正本正常行为)+ 音色
     *    变化写回卡绑定(阶段2 无卡,no-op)+ 身份签名变化轮换上下文
     *    (UpdateAiSettings.kt:52-66;语音/Key 变化不轮换=AiResolution.kt:23-31
     *    签名不含;初始签名采纳已在 init 完成);
     * 3. [XrBrainHost.rebuildSession] 换配置重建会话(pre-apply 快照与 outcome
     *    的 contextRotated/contextId 一并穿透 apply→rebuild;身份未变也重建:
     *    Key/baseUrl/voice 进适配器与 TtsConfig;**APPLIED 时轮换标记/新上下文
     *    id 随状态机透传上屏**,失败臂=FAILED(reason) 并把 SP 一并回写保存前
     *    配置——§6.1「明确恢复旧配置」:内存快照 rebuildSession 已回指
     *    preApply,SP 跟上后重启也回到旧配置,不吃到失败配置)。
     *
     * @param next 新配置(UI 表单整份提交)。
     * @param previous 应用前的当前配置(音色写回检测基准;失败臂恢复源)。
     */
    fun apply(next: AiChatPrefs, previous: AiChatPrefs) {
        if (!brain.requestApplySave()) {
            brain.notice(brain.applyStatus.value.busyRejectMessage())
            return
        }
        // pre-apply 配置快照(XrAiPrefs.load 结果):save 前捕获,失败臂按它重建
        // /回写(评审意见3/风险④:快照穿透 apply→rebuild,签名 =
        // rebuildSession(preApply, contextRotated, newContextId))
        val preApply = XrAiPrefs.load(appContext)
        val outcome = updateAiSettings.apply(next, previous)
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
                    saveAiPrefs(sp, previous)
                    log("COMPANION: 已恢复保存前配置(失败臂;再按保存可重试)")
                }
            }
        }
    }

    companion object {
        /** 上下文 id 键(SelectContext.kt:14 键名契约;此处只做缺失种子写入)。 */
        private const val CONTEXT_ID_KEY = "ai_context_id"
    }
}
