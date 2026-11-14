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

/** 状态快照(不可变;[reason] 仅 FAILED 携带,其余阶段恒 null)。 */
data class XrApplyStatus(
    val phase: ApplyPhase = ApplyPhase.IDLE,
    val generation: Long = 0L,
    val reason: String? = null,
) {
    /** 是否有请求在途(此间新保存请求一律 busy 拒绝)。 */
    val busy: Boolean get() = phase == ApplyPhase.SAVED || phase == ApplyPhase.APPLYING
}

/**
 * 状态机持有体(CAS 推进,线程安全;默认 IDLE gen=0):
 * - [requestSave]:IDLE/APPLIED/FAILED → SAVED(换代次);SAVED/APPLYING → false。
 *   FAILED 的重试 = 直接 [requestSave] 重新走链(「再按保存」,不经 IDLE——
 *   IDLE 仅初始态)。
 * - [beginApply]:SAVED → APPLYING。
 * - [markApplied]/[markFailed]:仅当前态为 APPLYING 且代次与发起一致才接受
 *   (旧代次迟到结果拒绝,状态与代次原地不动)。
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

    /** 应用成功(APPLYING → APPLIED)。代次不符 = 旧代次迟到结果,拒绝。 */
    fun markApplied(generation: Long): Boolean = cas { cur ->
        if (cur.phase != ApplyPhase.APPLYING || cur.generation != generation) null
        else XrApplyStatus(ApplyPhase.APPLIED, cur.generation + 1)
    }

    /** 应用失败(APPLYING → FAILED,携带 [reason])。代次不符 = 旧代次迟到结果,拒绝。 */
    fun markFailed(generation: Long, reason: String): Boolean = cas { cur ->
        if (cur.phase != ApplyPhase.APPLYING || cur.generation != generation) null
        else XrApplyStatus(ApplyPhase.FAILED, cur.generation + 1, reason)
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
