package com.neethu.aiavatar_xr

import java.util.concurrent.atomic.AtomicReference

/**
 * 模型切换状态机(分片2,决策/执行分离同 [XrFreeDialogFsm]/[XrApplyStatusMachine]
 * 模式:**纯 JVM**,只裁决「下一次该做什么」,不触碰 mount/host/stereo——宿主
 * 执行体 [XrAvatarPipeline] 按返回的 [Action] 开/关加载窗口闸并调用
 * mount.loadAvatarFromAssetsAsync,XrModelSwitcherTest 锁定转移表。
 *
 * 状态(代次单调;**每次尝试一个代次**,认领时 +1,恢复程按方案原样**不改代次**
 * ——失败回调→恢复臂「gen 不变重载切换前模型」,同一尝试的全部回调按同一
 * gen 匹配;收口时再 +1,旧尝试的重复回调即因 gen 失配落迟到丢弃臂):
 * - [XrModelSwitchState.Idle]:稳态,无切换在途;
 * - [XrModelSwitchState.Switching](target,prev,gen):首程加载中,**闸已开**;
 * - [XrModelSwitchState.Recovering](prev,toDefault,gen):恢复程加载中,闸保持
 *   关闭;toDefault=false=重载切换前模型,true=兜底重载默认 VRM;
 * - [XrModelSwitchState.FellBack]:稳态,已落默认 VRM(或兜底也失败,宿主
 *   lastError 明示;本状态可再次 switchTo 重试)。
 *
 * 失败不黑屏的闸合同(方案「切换窗口」节):闸只在 [Action.OpenGatesAndLoad]
 * 时打开,其余任何收口动作([Action.SettleSuccess]/[Action.SettleFellBack]/
 * [Action.Rollback]/[Action.DiscardStale])都含或伴随关闸语义——宿主执行体
 * 保证每个打开过闸的尝试最终必然收到一次关闸,加载窗口不存在「永久失画」
 * 出口;迟到的加载回调(gen 失配)一律丢弃,且若此刻闸仍开(防御臂,正常接线
 * 下单尝试串行+loadGate 互斥使其不可达)必须先关闸防永久失画。
 *
 * CAS 推进线程安全(生产路径全部主线程串行,CAS 仅为单测/误用兜底)。
 *
 * @param defaultAsset 兜底臂的默认 VRM assets 路径(执行体以 MainActivity.VRM_ASSET
 *   注入;状态机只做路径搬运不感知宿主常量,单测自传占位值)。
 */
class XrModelSwitcher(private val defaultAsset: String) {

    /** 状态快照(不可变;[generation] 单调,尝试认领时 +1)。 */
    sealed class XrModelSwitchState {
        abstract val generation: Long

        /** 稳态:无切换在途(初始态 gen=0)。 */
        data class Idle(override val generation: Long) : XrModelSwitchState()

        /** 首程加载中(闸已开):target=本次目标,prev=切换前模型(恢复臂用)。 */
        data class Switching(
            val target: String,
            val prev: String,
            override val generation: Long,
        ) : XrModelSwitchState()

        /**
         * 恢复程加载中(闸保持关闭):toDefault=false=重载切换前模型
         * [prev](失败恢复臂),true=重载默认 VRM(兜底臂;此刻 [prev] 仅留档)。
         */
        data class Recovering(
            val prev: String,
            val toDefault: Boolean,
            override val generation: Long,
        ) : XrModelSwitchState()

        /** 稳态:已落默认 VRM(或兜底也失败);可再次 switchTo 重试。 */
        data class FellBack(override val generation: Long) : XrModelSwitchState()
    }

    /**
     * 宿主执行动作(决策/执行分离;宿主按此开/关闸与发起加载,不自行决策)。
     */
    sealed class Action {
        /** 无动作(被拒:busy/无处落的重复回调)。宿主只回 busy 文案,不改闸。 */
        object None : Action()

        /**
         * 开加载窗口闸(帧闸 host.frameSink=null + 辅闸 tickHandler=null + 桥闸
         * pauseForLoad)并加载 [asset]。仅 switchTo 认领时发出。
         */
        data class OpenGatesAndLoad(val asset: String) : Action()

        /**
         * 闸保持关闭,继续加载 [asset](恢复臂/兜底臂;上一程失败后的下一程)。
         */
        data class LoadWhileGated(val asset: String) : Action()

        /**
         * 装配完成关闸:宿主按成功装配序收尾(切换成功=remap+重绑+重挂+新 sink
         * 原子换;恢复成功=还原旧 sink)后恢复 frameSink/tickHandler/桥。稳定态
         * (Idle/FellBack 由状态给出)。
         */
        object SettleSuccess : Action()

        /**
         * 关闸落兜底:FELLBACK 终态。宿主关闸(兜底程成功=新 sink,兜底程也失败
         * =旧 sink+空场景透传)+ lastError 明示错误文案。
         */
        object SettleFellBack : Action()

        /** 回滚:加载未被受理(闸若已开则关),回到尝试前稳态,无任何加载发生。 */
        object Rollback : Action()

        /**
         * 迟到/重复回调丢弃。[closeGates]=true 表示丢弃时闸仍开(防御臂,正常
         * 接线下不可达)——宿主必须先关闸防永久失画再丢弃。
         */
        data class DiscardStale(val closeGates: Boolean) : Action()
    }

    private val stateRef = AtomicReference<XrModelSwitchState>(XrModelSwitchState.Idle(0L))

    /** 当前状态快照(观测/回显用)。 */
    val state: XrModelSwitchState get() = stateRef.get()

    /** 是否有切换尝试在途(此间 switchTo 一律 busy 拒绝)。 */
    val busy: Boolean
        get() = state is XrModelSwitchState.Switching || state is XrModelSwitchState.Recovering

    /** 加载窗口是否应处于开启态(闸开 = 状态机处于任一加载程)。 */
    val gatesOpen: Boolean get() = busy

    /** busy 拒绝回显文案(状态机正本,宿主不自行拼;[XrModelSwitcherTest] 锁定)。 */
    fun busyRejectMessage(): String = when (val cur = state) {
        is XrModelSwitchState.Switching ->
            "load_model 被拒:正在切换到「${cur.target}」(加载窗口中),稍后再试"
        is XrModelSwitchState.Recovering ->
            "load_model 被拒:上一次切换失败、正在恢复「${cur.prev}」,稍后再试"
        else -> "load_model 被拒:上一次切换仍在进行中,稍后再试"
    }

    /**
     * 发起切换(认领):Idle/FellBack → Switching(代次 +1)+ [Action
     * .OpenGatesAndLoad];Switching/Recovering 在途 = busy 拒绝([Action.None],
     * 状态与代次原地不动)。
     */
    fun switchTo(target: String, prev: String): Action = cas { cur ->
        when (cur) {
            is XrModelSwitchState.Idle ->
                settle(XrModelSwitchState.Switching(target, prev, cur.generation + 1),
                    Action.OpenGatesAndLoad(target))
            is XrModelSwitchState.FellBack ->
                settle(XrModelSwitchState.Switching(target, prev, cur.generation + 1),
                    Action.OpenGatesAndLoad(target))
            else -> null
        }
    }

    /**
     * 加载成功回调(宿主在主线程回调内代为上报;[generation] = 发起该次加载的
     * 尝试代次)。Switching 命中 → 装配收尾([Action.SettleSuccess],关闸,新模
     * 型生效);Recovering 命中 → toDefault=false=恢复成功(Idle+SettleSuccess,
     * 还原旧 sink 不 remap),true=兜底成功(FellBack+SettleFellBack)。代次失配
     * = 迟到回调:[Action.DiscardStale](闸开则附关闸,见类 KDoc)。
     */
    fun onLoaded(generation: Long): Action = cas { cur ->
        when {
            cur is XrModelSwitchState.Switching && cur.generation == generation ->
                settle(XrModelSwitchState.Idle(cur.generation + 1), Action.SettleSuccess)
            cur is XrModelSwitchState.Recovering && cur.generation == generation ->
                if (cur.toDefault) {
                    settle(XrModelSwitchState.FellBack(cur.generation + 1), Action.SettleFellBack)
                } else {
                    settle(XrModelSwitchState.Idle(cur.generation + 1), Action.SettleSuccess)
                }
            else -> stale(cur)
        }
    }

    /**
     * 加载失败回调。Switching 命中 → 保持闸关、**gen 不变**重载切换前模型
     * ([Action.LoadWhileGated(prev)]);Recovering(false) 命中 → 兜底程重载
     * 默认 VRM;Recovering(true) 命中(兜底也失败)→ 关闸落 FellBack,宿主
     * lastError 明示。代次失配 = 迟到回调(同 [onLoaded] 丢弃臂)。
     */
    fun onLoadFailed(generation: Long): Action = cas { cur ->
        when {
            cur is XrModelSwitchState.Switching && cur.generation == generation ->
                settle(
                    XrModelSwitchState.Recovering(cur.prev, toDefault = false, cur.generation),
                    Action.LoadWhileGated(cur.prev),
                )
            cur is XrModelSwitchState.Recovering && cur.generation == generation ->
                if (cur.toDefault) {
                    settle(XrModelSwitchState.FellBack(cur.generation + 1), Action.SettleFellBack)
                } else {
                    settle(
                        XrModelSwitchState.Recovering(cur.prev, toDefault = true, cur.generation),
                        Action.LoadWhileGated(defaultAsset),
                    )
                }
            else -> stale(cur)
        }
    }

    /**
     * 尝试回滚:switchTo 认领后、加载未被受理(loadAvatarFromAssetsAsync 返回
     * false,如 loadGate 互斥占用;正常接线被执行体的前置闸挡住,防御臂)——
     * 回 Idle 稳态 + [Action.Rollback](闸若已开则关;无任何加载发生,宿主不需
     * remap,模型与映射零改动,当前模型名由执行体自行对账)。
     */
    fun abort(generation: Long): Action = cas { cur ->
        if (cur is XrModelSwitchState.Switching && cur.generation == generation) {
            settle(XrModelSwitchState.Idle(cur.generation + 1), Action.Rollback)
        } else {
            null
        }
    }

    /** 迟到/重复回调臂:闸开(防御臂)附关闸;闸关纯丢弃。 */
    private fun stale(cur: XrModelSwitchState): Pair<XrModelSwitchState, Action> =
        if (cur is XrModelSwitchState.Switching || cur is XrModelSwitchState.Recovering) {
            // 闸开时的 gen 失配回调:正常接线下不可达(单尝试串行+loadGate 互斥),
            // 防御合同=先关闸防永久失画,回 Idle(模型实际状态由宿主 reconcile)
            settle(XrModelSwitchState.Idle(cur.generation + 1), Action.DiscardStale(closeGates = true))
        } else {
            settle(cur, Action.DiscardStale(closeGates = false))
        }

    /** CAS 推进:[next] 返回 null = 拒绝(状态不动,Action.None)。 */
    private inline fun cas(
        next: (XrModelSwitchState) -> Pair<XrModelSwitchState, Action>?,
    ): Action {
        while (true) {
            val cur = stateRef.get()
            val (nxt, act) = next(cur) ?: return Action.None
            if (stateRef.compareAndSet(cur, nxt)) return act
        }
    }

    private fun settle(
        next: XrModelSwitchState,
        action: Action,
    ): Pair<XrModelSwitchState, Action> = next to action
}
