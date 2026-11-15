package com.neethu.aiavatar_xr

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * AI 配置「保存→应用→生效」状态机(docs/xr-app-feature-port-plan.md §6.1:
 * UI 显示「已保存 / 正在应用 / 已生效 / 失败及原因」,不以写入 prefs 冒充生效;
 * 异步应用串行化并带 generation ID,旧结果不得覆盖新选择)。纯 JVM,无 Android
 * 依赖——状态面由 [XrApplyStatusTest] 锁定;宿主接线:[XrCompanionHost.apply]
 * 发起保存请求,[XrBrainHost.rebuildSession] 推进应用与结果。
 *
 * 代次语义:单调 [XrApplyStatus.generation],**每次被接受的推进都 +1**;
 * APPLYING(及尚未开应用的 SAVED)期间新保存请求 = 拒绝(busy);完成/失败
 * 结果必须携带发起时的代次,代次已对不上(期间又有推进)一律拒绝写入——
 * 旧代次的 APPLIED/FAILED 不得覆写新代次状态。
 */
enum class ApplyPhase {
    /** 初始态(未发起过保存;启动装配不经本状态机,直建会话)。 */
    IDLE,

    /** 保存请求已认领(配置即将/已落 prefs,应用未开始)。 */
    SAVED,

    /** 正在应用(旧会话交接 + 新会话重建中)。 */
    APPLYING,

    /** 已生效(新配置的会话已就绪)。 */
    APPLIED,

    /** 失败([XrApplyStatus.reason] 携带原因;可再按保存重新走链重试)。 */
    FAILED,
}

/**
 * 状态快照(不可变;[reason] 仅 FAILED 携带,其余阶段恒 null;
 * [contextRotated]/[contextId] 仅 APPLIED 携带,其余阶段取默认)。
 */
data class XrApplyStatus(
    val phase: ApplyPhase = ApplyPhase.IDLE,
    val generation: Long = 0L,
    val reason: String? = null,
    /**
     * 本次应用是否轮换了上下文(分片4:[UpdateAiSettings.Outcome.contextRotated]
     * 透传;身份签名变化才 true,语音/Key 变化不轮换=AiResolution 签名不含)。
     */
    val contextRotated: Boolean = false,
    /** 轮换后的新上下文 id([contextRotated]=true 时状态行「已生效」附新上下文)。 */
    val contextId: String? = null,
) {
    /** 是否有请求在途(此间新保存请求一律 busy 拒绝)。 */
    val busy: Boolean get() = phase == ApplyPhase.SAVED || phase == ApplyPhase.APPLYING

    /**
     * busy 拒绝回显文案([XrCompanionHost.apply] 的 requestSave 被拒时原样上屏
     * /进 lastNotice;文案正本收在本状态机,宿主不再各自硬编码,[XrApplyStatusTest]
     * 锁定)。
     */
    fun busyRejectMessage(): String = when (phase) {
        ApplyPhase.SAVED -> "AI 配置保存被拒:上一次配置已保存、正在排队应用,稍后再试"
        ApplyPhase.APPLYING -> "AI 配置保存被拒:正在应用上一次配置,稍后再试"
        else -> "AI 配置保存被拒:上一次应用仍在进行中,稍后再试"
    }

    /**
     * busy 拒绝回显文案的**中性认领版**(评审#2 第二半;非 AI 配置类入口——
     * 上下文切换/新建/删除等——共用同一状态机,拒绝文案不该再带「AI 配置保存」
     * 语境):[action] = 发起方动作名(如「上下文切换」),拒绝措辞只描述
     * 「上一次应用仍在进行」,不暗示本次是保存操作。[XrApplyStatusTest] 锁定。
     */
    fun busyRejectMessageNeutral(action: String): String = when (phase) {
        ApplyPhase.SAVED -> "${action}被拒:上一次应用已认领、正在排队执行,稍后再试"
        else -> "${action}被拒:上一次应用仍在进行中,稍后再试"
    }

    /**
     * 四态状态行直显文案(计划 §6.1「已保存 / 正在应用 / 已生效 / 失败及原因,
     * 不以写入 prefs 冒充生效」;UiPanel 设置页状态行渲染源,纯 JVM 锁定):
     * IDLE 空(页面隐藏该行);APPLIED 轮换时附新 contextId;FAILED 直显原因
     * (重试 = 再按保存,由页面提示行说明)。
     */
    fun statusLine(): String = when (phase) {
        ApplyPhase.IDLE -> ""
        ApplyPhase.SAVED -> "已保存"
        ApplyPhase.APPLYING -> "正在应用…"
        ApplyPhase.APPLIED ->
            if (contextRotated && contextId != null) "已生效(新上下文 $contextId)" else "已生效"
        ApplyPhase.FAILED -> "失败:$reason"
    }
}

/**
 * 状态机持有体(CAS 推进,线程安全;默认 IDLE gen=0):
 * - [requestSave]:IDLE/APPLIED/FAILED → SAVED(换代次);SAVED/APPLYING → false。
 *   FAILED 的重试 = 直接 [requestSave] 重新走链(「再按保存」,不经 IDLE——
 *   IDLE 仅初始态)。
 * - [beginApply]:SAVED → APPLYING。
 * - [markApplied]:仅当前态为 APPLYING 且代次与发起一致才接受(旧代次迟到
 *   结果拒绝,状态与代次原地不动)。
 * - [markFailed]:APPLYING 或 SAVED 且代次一致才接受(SAVED 臂 = 评审#2,
 *   认领后应用前的失败路径,防状态机楔死 SAVED)。
 */
class XrApplyStatusMachine(initial: XrApplyStatus = XrApplyStatus()) {

    private val _state = MutableStateFlow(initial)

    /** 当前状态流(UI/宿主可观察)。 */
    val state: StateFlow<XrApplyStatus> = _state.asStateFlow()

    /** 当前状态快照。 */
    val current: XrApplyStatus get() = _state.value

    /** 保存请求认领。接受(IDLE/APPLIED/FAILED)→ SAVED 并换代次;在途 → false(busy)。 */
    fun requestSave(): Boolean = cas { cur ->
        if (cur.busy) null else XrApplyStatus(ApplyPhase.SAVED, cur.generation + 1)
    }

    /** 进入应用(SAVED → APPLYING,换代次);其余状态(含重复 beginApply)返回 false。 */
    fun beginApply(): Boolean = cas { cur ->
        if (cur.phase != ApplyPhase.SAVED) null
        else XrApplyStatus(ApplyPhase.APPLYING, cur.generation + 1)
    }

    /**
     * 应用成功(APPLYING → APPLIED)。代次不符 = 旧代次迟到结果,拒绝。
     * [contextRotated]/[contextId] 由宿主自 UpdateAiSettings.Outcome 透传
     * (分片4),供状态行「已生效(新上下文 …)」回显。
     */
    fun markApplied(
        generation: Long,
        contextRotated: Boolean = false,
        contextId: String? = null,
    ): Boolean = cas { cur ->
        if (cur.phase != ApplyPhase.APPLYING || cur.generation != generation) null
        else XrApplyStatus(
            ApplyPhase.APPLIED, cur.generation + 1, null, contextRotated, contextId)
    }

    /**
     * 应用失败(APPLYING/SAVED → FAILED,携带 [reason])。代次不符 = 旧代次
     * 迟到结果,拒绝。
     *
     * SAVED 失败臂(评审#2):认领(SAVED)之后、beginApply(APPLYING)之前的
     * 失败路径——上下文删除的 DAO IO 抛错(SelectContext.deleteContext)、参数
     * 校验失败、分片3 pipeline 在应用前的失败回调——统一走本臂,否则状态机
     * 永久楔死 SAVED(busy 拒绝一切后续请求直到重启;同族坑已在阶段2 低危#3
     * 出现过一次)。reason 语义 = 已认领未应用(或应用中)时点失败。
     */
    fun markFailed(generation: Long, reason: String): Boolean = cas { cur ->
        if ((cur.phase == ApplyPhase.APPLYING || cur.phase == ApplyPhase.SAVED) &&
            cur.generation == generation
        ) {
            XrApplyStatus(ApplyPhase.FAILED, cur.generation + 1, reason)
        } else {
            null
        }
    }

    /** CAS 推进:[next] 返回 null = 拒绝(状态不动),否则换到 [next];竞争自旋重试。 */
    private inline fun cas(next: (XrApplyStatus) -> XrApplyStatus?): Boolean {
        while (true) {
            val cur = _state.value
            val nxt = next(cur) ?: return false
            if (_state.compareAndSet(cur, nxt)) return true
        }
    }
}
