package com.neethu.aiavatar_xr

import android.util.Log
import com.neethu.avatarcompanion.liveness.MotionSettings
import com.neethu.avatarxr.OpenXrHost
import com.neethu.corelib.xr.XrAvatarMount
import com.neethu.corelib.xr.XrStereoRenderer
import com.neethu.corelib.xr.XrWorldMapping

/**
 * 模型切换执行体(分片2;决策在 [XrModelSwitcher],执行在这里):把「切换窗口
 * 帧/桥双闸 → 后台加载 → 装配 → 关闸」的时序合同从装配代码里收拢成一个对象。
 *
 * **加载窗口的闸(评审#3,三层)**:
 * - 主闸:主线程置 [OpenXrHost.frameSink]=null(avatar-xr OpenXrHost.kt:109
 *   @Volatile;XR 线程每帧读 sink==null → handoff.cancelIfQueued,帧在进
 *   sink.onXrFrame 前取消 → nativeEndXRFrame(false) 只交透视空帧——人物暂隐、
 *   透视恒在、状态行可见,不黑屏不空转);
 * - 辅闸:[XrStereoRenderer.tickHandler]=null(纵深,防其它 renderFrame 入口
 *   的 tick 触碰加载线程独占的 SoulLink/Filament 状态);
 * - 桥闸:XrBrainHost.pauseAvatarBridgeForLoad(FaceDriver/actor 消费面全部落
 *   「未接线安全空档」,FaceDriver tick 照常跑但全部 no-op)。
 * 恢复顺序(settle 内):桥闸 → tickHandler → frameSink(新 sink 先建后换引用,
 * 主闸原子恢复);装配全部发生在关闸之前(此刻 XR 循环帧被取消、FaceDriver
 * 落空档、加载线程已在回调前收口,主线程是 SoulLink/Filament 的唯一拥有者,
 * 满足 XrAvatarMount.loadAvatarFromAssetsAsync 的线程边界合同)。
 *
 * **switchTo 时序**(方案 §6.2 分片2 任务行):状态机认领(gen)→ 开闸 →
 * mount.loadAvatarFromAssetsAsync(loadGate 互斥天然拒并发)→ 成功回调:remap
 * +重绑+setWalkGait/setVirtualFloor/idle/breath 重挂(loadModelBytes 置
 * activeGait=null/清 idleSource/breathEngine,不重挂=walkToStage 永远 NO_GAIT
 * /idle 不播)→ brain.onModelReloaded()(FaceDriver 重捕新模型表情词表)→
 * 关闸;失败回调 → 恢复臂(gen 不变重载切换前模型,映射/旧 sink 均未动,直接
 * 还原);恢复再失败 → 兜底臂(默认 VRM);兜底也失败 → 关闸透传+lastError。
 * 迟到回调(gen 失配)由状态机裁决丢弃,丢弃臂要求先关闸防永久失画。
 *
 * **映射重算**(k 变化):新建 [XrWorldMapping](继承旧 placement/world 原点,
 * k=新 hipsRenderScaleK)→ stereo.remap(只换引用,不重建 View/RT 池)→
 * mount.bindStereoRenderer 重绑(头部位姿源持旧 mapping 引用,必须重建)→
 * 新 [XrFrameSink] 按新 s 重建换引用(瘦对象;新 sink 首帧会按既有行为重锚
 * 「用户前方 1.5m」——新模型恒在用户面前出生,与初始装配观感一致;恢复臂
 * 还原旧 sink,无重锚,人物位零扰动)。
 *
 * 线程:全部方法与回调都在主线程(广播 onReceive / mount 的 mainHandler 回调);
 * [shutdown] 后全部回调静默丢弃(onDestroy 竞态防御)。两个 provider 闭包
 * ([breathSettings]/[idleAssetProvider],阶段4 分片1 呼吸/idle 重挂参数化)
 * 同为主线程闭包(装配回调主线程调用),不得触碰 XR/加载线程。
 */
class XrAvatarPipeline(
    private val host: OpenXrHost,
    private val stereo: XrStereoRenderer,
    private val mount: XrAvatarMount,
    private val brain: XrBrainHost,
    private val log: (String) -> Unit,
    /** 映射重算后的宿主字段回写(MainActivity.mapping,XR_CMD anchor 的逆映射源)。 */
    private val onMappingReplaced: (XrWorldMapping) -> Unit,
    /** 兜底臂的默认 VRM assets 路径(MainActivity.VRM_ASSET 正本)。 */
    private val defaultVrmAsset: String,
    /** idle 重挂路径(null = 装配旋钮 idleOn=false,不重挂,与初始装配一致)。 */
    private val idleAsset: String?,
    /** 呼吸重挂值(与初始装配 setBreathEnabled 同值)。 */
    private val breathEnabled: Boolean,
    /** 走动步态重挂(loadModelBytes 置 activeGait=null,不重挂 = walkToStage NO_GAIT)。 */
    private val gaitAsset: String,
    private val gaitBaseSpeed: Float,
    /**
     * 新 sink 工厂(宿主闭包捕获 renderer/mount/probeFrames;签名 = XrFrameSink
     * 构造只差每次切换会变的两个值:mapping/s)。
     */
    private val makeSink: (mapping: XrWorldMapping, metersPerWorldUnit: Float) -> XrFrameSink,
    /** tickHandler 恢复值(与初始装配同一条 lambda:mount::tick)。 */
    private val tickRestore: (Long) -> Unit,
    /**
     * 呼吸重挂 provider(阶段4 分片1;默认 null = 逐位旧行为,MainActivity 未改
     * 前编译不受影响):非空时装配收尾按 [MotionSettings] 三连挂
     * setBreathEnabled/setBreathAmplitudeScale/setBreathRateBpm——loadModelBytes
     * 清 breathEngine,只挂单开关会把幅度/频率打回引擎默认(模型重载后呼吸参数
     * 不存续);provider 回 null 时回落旧行为(构造参数 [breathEnabled] 单开关)。
     * **主线程闭包**(装配回调主线程),不得触碰 XR/加载线程。
     */
    private val breathSettings: (() -> MotionSettings?)? = null,
    /**
     * idle 重挂 provider(阶段4 分片1;默认 null = 逐位旧行为,MainActivity 未改
     * 前编译不受影响):非空时装配收尾取 `provider?.invoke() ?: [idleAsset]`——
     * 待机选择跨模型切换保留(S5 接持久化读取);provider 回 null = 回落构造参
     * 数 [idleAsset](默认 IDLE_ASSET)。**主线程闭包**(装配回调主线程),不得
     * 触碰 XR/加载线程。
     */
    private val idleAssetProvider: (() -> String?)? = null,
) {

    /** 尝试内加载程(回调闭包携带,装配路径按程分流)。 */
    private enum class Leg { SWITCH, RECOVER_PREV, RECOVER_DEFAULT }

    private val switcher = XrModelSwitcher(defaultAsset = defaultVrmAsset)

    /** 当前已装载模型 assets 路径(null = 兜底加载也失败,场景无模型)。 */
    var currentAsset: String? = null
        private set

    /** 切换窗口期保存的旧 sink/tickHandler(恢复臂原样还原,成功臂换新)。 */
    private var savedSink: OpenXrHost.XrFrameSink? = null
    private var savedTick: ((Long) -> Unit)? = null

    /** onDestroy 竞态防御:置位后全部回调静默丢弃,不再触碰已拆除的渲染对象。 */
    @Volatile private var shutDown = false

    // ── 观测面(XR_CMD state / 命令闸)────────────────────────────────────────

    /** 当前模型名(state avatar 行 model=;无模型=兜底也失败的现场)。 */
    fun describeCurrentModel(): String =
        currentAsset?.substringAfterLast('/') ?: "无(兜底加载失败,透传态)"

    /** 切换在途拒绝原因(交互层/XR_CMD 走动类命令窗口期闸;null = 不忙)。 */
    fun busyReason(): String? = if (switcher.busy) switcher.busyRejectMessage() else null

    /** 状态机一行(XR-STATE 调试对拍用)。 */
    fun describeSwitchState(): String = when (val st = switcher.state) {
        is XrModelSwitcher.XrModelSwitchState.Idle -> "idle gen=${st.generation}"
        is XrModelSwitcher.XrModelSwitchState.Switching ->
            "switching→${st.target.substringAfterLast('/')} gen=${st.generation}"
        is XrModelSwitcher.XrModelSwitchState.Recovering ->
            (if (st.toDefault) "recovering→默认VRM" else "recovering→${st.prev.substringAfterLast('/')}") +
                " gen=${st.generation}"
        is XrModelSwitcher.XrModelSwitchState.FellBack -> "fellback gen=${st.generation}"
    }

    // ── 入口:同步回显只报受理/拒绝,完成结果异步回显(brain.notice,ctx 同款口径)──

    /**
     * switchTo 的结构化回执(评审修复:人物事务要消费「受理/拒绝」——拒绝 =
     * 装载未发生,事务应即时失败释放认领,而不是进 awaitPipelineSettled 白等
     * 别人的装载收口;此前只回文案,消费方只能解析字符串)。文案与 [switchTo]
     * 同正本,拒绝与否由类型承载,不靠 echo 前缀匹配。
     */
    sealed class SwitchOutcome {
        abstract val echo: String

        /** 装载已受理(加载窗口已开,完成/失败异步回显;等待收口)。 */
        data class Accepted(override val echo: String) : SwitchOutcome()

        /** 目标已是当前模型(无加载发生;收口判据立即成立)。 */
        data class AlreadyCurrent(override val echo: String) : SwitchOutcome()

        /** 装载未发生(同步拒绝;[echo] = 拒绝原因文案)。 */
        data class Rejected(override val echo: String) : SwitchOutcome()
    }

    /**
     * 切换到 [assetPath](assets 相对路径,XrCommands 已做全集校验)。返回同步
     * echo(受理/拒绝);加载完成/失败的异步 echo 经 brain.notice 上屏。
     * currentAsset=null(兜底加载失败的透传态)也允许发起:恢复臂按默认 VRM 兜底。
     */
    fun switchTo(assetPath: String): String = switchToOutcome(assetPath).echo

    /**
     * [switchTo] 的结构化版(人物事务装载缝消费;决策/闸序/回调链与 [switchTo]
     * 完全同一条,只把「受理/拒绝」从文案提升为类型)。
     */
    fun switchToOutcome(assetPath: String): SwitchOutcome {
        if (shutDown) return SwitchOutcome.Rejected("load_model 被拒:宿主已拆除")
        if (assetPath == currentAsset) {
            return SwitchOutcome.AlreadyCurrent("load_model: '$assetPath' 已是当前模型,忽略")
        }
        return when (val action =
            switcher.switchTo(target = assetPath, prev = currentAsset ?: defaultVrmAsset)) {
            is XrModelSwitcher.Action.None -> SwitchOutcome.Rejected(switcher.busyRejectMessage())
            is XrModelSwitcher.Action.OpenGatesAndLoad -> {
                val attemptGen = switcher.state.generation
                openLoadWindow()
                if (!startLoad(action.asset, attemptGen, Leg.SWITCH)) {
                    // 闸已开但加载被拒(loadGate 互斥占用;正常接线被上方前置闸挡住,
                    // 防御臂)——立即回滚关闸,不留「闸开无加载」的永久失画现场
                    switcher.abort(attemptGen)
                    closeLoadWindow(restoreSavedSink = true)
                    Log.w(TAG, "load_model: loadAvatarFromAssetsAsync 拒绝(已有加载在进行),已回滚")
                    return SwitchOutcome.Rejected("load_model 被拒:已有加载在进行($assetPath)")
                }
                log("MODEL-SWITCH: 受理 '$assetPath'(gen=$attemptGen;" +
                    "加载窗口=透视空帧+人物暂隐,完成/失败异步回显)")
                SwitchOutcome.Accepted(
                    "load_model: '$assetPath' 已受理(加载窗口人物暂隐+透视保节拍;完成/失败异步回显)")
            }
            else -> SwitchOutcome.Rejected(
                "load_model 被拒:状态机未给出加载动作(${describeSwitchState()})")
        }
    }

    // ── 窗口闸 ────────────────────────────────────────────────────────────────

    private fun openLoadWindow() {
        savedSink = host.frameSink
        savedTick = stereo.tickHandler
        // 主闸先行(XR 线程下一帧起取消渲染帧,交透视空帧),辅闸/桥闸随后
        host.frameSink = null
        stereo.tickHandler = null
        brain.pauseAvatarBridgeForLoad()
        log("MODEL-SWITCH: 加载窗口开启(frameSink=null 透视空帧;tickHandler=null;" +
            "actor 桥落空档)")
    }

    /**
     * 关加载窗口。[restoreSavedSink]=true = 还原窗口前旧 sink(恢复臂/回滚臂,
     * 映射未动);false = 用 [pendingSink](成功臂:先建新再换引用,主闸原子恢复)。
     */
    private fun closeLoadWindow(restoreSavedSink: Boolean, pendingSink: OpenXrHost.XrFrameSink? = null) {
        brain.resumeAvatarBridgeAfterLoad()
        stereo.tickHandler = savedTick ?: tickRestore
        host.frameSink = if (restoreSavedSink) savedSink else pendingSink
        savedSink = null
        savedTick = null
        log("MODEL-SWITCH: 加载窗口关闭(tickHandler/sink 已恢复,桥已复接)")
    }

    // ── 加载发起与回调 ────────────────────────────────────────────────────────

    /** 发起后台加载;false = loadGate 拒绝(调用方回滚)。 */
    private fun startLoad(asset: String, gen: Long, leg: Leg): Boolean =
        mount.loadAvatarFromAssetsAsync(asset) { info, error ->
            if (shutDown) {
                Log.w(TAG, "MODEL-SWITCH: 回调到达时宿主已拆除,丢弃(gen=$gen asset=$asset)")
                return@loadAvatarFromAssetsAsync
            }
            if (error != null) {
                onLoadFailed(asset, gen, leg, error)
            } else {
                onLoadSucceeded(asset, gen, leg, requireNotNull(info))
            }
        }

    private fun onLoadSucceeded(asset: String, gen: Long, leg: Leg, info: XrAvatarMount.MountInfo) {
        when (val action = switcher.onLoaded(gen)) {
            XrModelSwitcher.Action.SettleSuccess ->
                if (leg == Leg.SWITCH) {
                    assembleAndSettle(asset, info, fellBack = false)
                } else {
                    // 恢复臂成功:映射/旧 sink 均未动(remap 只发生在成功臂),
                    // 原样还原窗口前现场,人物位零扰动,无需 remap
                    closeLoadWindow(restoreSavedSink = true)
                    currentAsset = asset
                    log("MODEL-SWITCH: 已恢复切换前模型 '$asset'(gen=$gen)")
                    brain.notice("模型已恢复: ${asset.substringAfterLast('/')}(切换失败,现场未受影响)")
                }
            XrModelSwitcher.Action.SettleFellBack ->
                if (leg == Leg.RECOVER_DEFAULT) {
                    assembleAndSettle(asset, info, fellBack = true)
                } else {
                    // 不可达(只有兜底程成功才发 SettleFellBack);防御收口关闸
                    Log.e(TAG, "MODEL-SWITCH: SettleFellBack 于 $leg(状态机意外),按恢复收口")
                    closeLoadWindow(restoreSavedSink = true)
                }
            is XrModelSwitcher.Action.DiscardStale ->
                discardStale(asset, gen, closeGates = action.closeGates)
            else -> {
                Log.e(TAG, "MODEL-SWITCH: onLoaded 未预期动作 gen=$gen leg=$leg(状态=${describeSwitchState()})")
                closeLoadWindow(restoreSavedSink = true)
            }
        }
    }

    private fun onLoadFailed(asset: String, gen: Long, leg: Leg, error: Throwable) {
        Log.e(TAG, "MODEL-SWITCH: 加载失败 '$asset' gen=$gen leg=$leg", error)
        when (val action = switcher.onLoadFailed(gen)) {
            is XrModelSwitcher.Action.LoadWhileGated -> {
                // 恢复臂/兜底臂:闸保持关闭,gen 不变,继续下一程
                val nextLeg = if (leg == Leg.SWITCH) Leg.RECOVER_PREV else Leg.RECOVER_DEFAULT
                if (!startLoad(action.asset, gen, nextLeg)) {
                    // 恢复程加载被拒(防御臂):按该程失败再走一步状态机(深度≤2,
                    // Recovering(false)→Recovering(true)→SettleFellBack),不留闸开现场
                    Log.e(TAG, "MODEL-SWITCH: 恢复程加载被拒,按失败推进状态机")
                    onLoadFailed(action.asset, gen, nextLeg, error)
                } else {
                    log("MODEL-SWITCH: '$asset' 加载失败,恢复程启动 '${action.asset}'(gen=$gen 闸保持关闭)")
                }
            }
            XrModelSwitcher.Action.SettleFellBack ->
                // 兜底程也失败:关闸透传(场景无模型)+ lastError 明示
                settleFellBackWithoutModel(firstReason = error.message ?: error::class.java.simpleName)
            is XrModelSwitcher.Action.DiscardStale ->
                discardStale(asset, gen, closeGates = action.closeGates)
            else -> {
                Log.e(TAG, "MODEL-SWITCH: onLoadFailed 未预期动作 gen=$gen leg=$leg(状态=${describeSwitchState()})")
                closeLoadWindow(restoreSavedSink = true)
            }
        }
    }

    /** 兜底也失败(或恢复程被拒)的终态:关闸透传,场景无模型,lastError 明示。 */
    private fun settleFellBackWithoutModel(firstReason: String) {
        closeLoadWindow(restoreSavedSink = true)
        currentAsset = null
        val msg = "模型切换失败且默认 VRM 恢复也失败: $firstReason(人物暂隐透传,重启或重试 load_model)"
        brain.reportModelError(msg)
        log("MODEL-SWITCH: 兜底失败收口(透传态)")
    }

    /** 迟到/重复回调丢弃臂(gen 失配;closeGates=true 时先关闸防永久失画)。 */
    private fun discardStale(asset: String, gen: Long, closeGates: Boolean) {
        Log.w(TAG, "MODEL-SWITCH: 迟到回调丢弃 asset=$asset gen=$gen 状态=${describeSwitchState()}")
        if (closeGates) {
            closeLoadWindow(restoreSavedSink = true)
        }
        log("MODEL-SWITCH: 迟到回调已丢弃(asset=$asset gen=$gen)")
    }

    /**
     * 成功装配收尾(切换成功臂/兜底成功臂共用;闸仍开,装配后关闸):remap →
     * 重绑 → gait/floor/idle/breath 重挂 → 关闸(桥→tick→新 sink)→
     * onModelReloaded(必须在桥复接后,FaceDriver 才捕得到新词表)。
     */
    private fun assembleAndSettle(asset: String, info: XrAvatarMount.MountInfo, fellBack: Boolean) {
        // 映射重算:继承旧 placement/world 原点,k=新实测值(切换前后相机观感
        // 连续;新 sink 首帧按既有行为重锚「用户前方 1.5m」)
        val old = stereo.mapping
        val newMapping = XrWorldMapping(
            unitCubeScaleK = info.hipsRenderScaleK,
            placementMetersX = old.placementMetersX,
            placementMetersZ = old.placementMetersZ,
            placementYawRadians = old.placementYawRadians,
            worldOriginX = old.worldOriginX, worldFloorY = old.worldFloorY,
            worldOriginZ = old.worldOriginZ,
        )
        stereo.remap(newMapping)
        onMappingReplaced(newMapping)
        // 头部位姿源持旧 mapping 引用 → 重绑重建(对视/走动/重锚数据源)
        mount.bindStereoRenderer(stereo)
        // loadModelBytes 置 activeGait=null / 清 idleSource / breathEngine=null:
        // 三者不重挂 = walkToStage 永远 NO_GAIT、idle 不播、呼吸停摆
        val gaitOk = mount.setWalkGait(gaitAsset, gaitBaseSpeed)
        if (!gaitOk) Log.w(TAG, "MODEL-SWITCH: 步态重挂失败(walkToStage 将 NO_GAIT 拒绝)")
        remountVirtualFloor()
        // idle 重挂(阶段4 分片1):provider 优先(S5 接持久化读取,待机选择跨
        // 模型切换保留),provider 回 null 或未装配 = 构造参数 idleAsset(旧行为)
        val idlePath = idleAssetProvider?.invoke() ?: idleAsset
        if (idlePath != null) {
            val idleOk = mount.setIdleAnimationFromAssets(idlePath)
            if (!idleOk) Log.w(TAG, "MODEL-SWITCH: idle 重挂失败($idlePath)")
        }
        // 呼吸重挂(阶段4 分片1):provider 非空 = 按 MotionSettings 三连挂
        // (开关+幅度+频率,loadModelBytes 清 breathEngine 后不回引擎默认);
        // null = 逐位旧行为(固定 breathEnabled 单开关)
        val breath = breathSettings?.invoke()
        if (breath != null) {
            mount.setBreathEnabled(breath.breathEnabled)
            mount.setBreathAmplitudeScale(breath.breathAmplitude)
            mount.setBreathRateBpm(breath.breathRateBpm)
        } else {
            mount.setBreathEnabled(breathEnabled)
        }
        // 新 sink 先建后换(瘦对象,按新 s 重建;关闸时原子换引用)
        val newSink = makeSink(newMapping, info.metersPerWorldUnit)
        closeLoadWindow(restoreSavedSink = false, pendingSink = newSink)
        currentAsset = asset
        log("MODEL-SWITCH: 已装载 '$asset' k=${info.hipsRenderScaleK} " +
            "s=${info.metersPerWorldUnit} mtoon=${info.mtoonActive} fellBack=$fellBack")
        brain.onModelReloaded()
        if (fellBack) {
            brain.reportModelError("模型切换失败,已回退默认 VRM(${asset.substringAfterLast('/')});" +
                "原目标可重试 load_model")
        } else {
            brain.notice("模型已切换: ${asset.substringAfterLast('/')}(人物回到面前,透视节拍无中断)")
        }
    }

    /**
     * 虚拟地面重挂:先按 0 重挂重置 armed 缓存,再经 applyFloorOffsetCm 把重载
     * 前读到的偏移补上(该缝同时挪模型根;重载后根已回地面 0,差值恰=完整偏移
     * )——XR_CMD floor 的用户偏移跨切换保留,不因重载丢失。floor 读数为 null
     * (地面未开)时只按无偏移重挂。
     */
    private fun remountVirtualFloor() {
        val preserved = mount.virtualFloorYStage() ?: 0f
        mount.setVirtualFloor(enabled = true, boundsStageMeters = null, floorOffsetStageMeters = 0f)
        if (preserved != 0f) {
            val reapplied = mount.applyFloorOffsetCm(preserved * 100f)
            if (!reapplied) Log.w(TAG, "MODEL-SWITCH: 地面偏移 %.2fm 重挂失败".format(preserved))
        }
    }

    /**
     * teardown 前应挂回的帧 sink(切换窗口开着时 onDestroy 的 §10 #9 防御):
     * 窗口期主闸把 frameSink 摘下,OpenXrHost.stop() 的 Filament 半场
     * (frameSink?.let { sink.destroy() })会因此整段跳过——宿主在 stop() 前
     * 用本值把 sink 挂回。窗口未开(或已关)= null,宿主不动 frameSink。
     * 初始装配加载窗口不存在该问题:窗口内渲染器尚未创建,无 sink 可挂。
     */
    fun sinkForTeardown(): OpenXrHost.XrFrameSink? = savedSink

    /** onDestroy 收口( MainActivity 调;置位后全部回调丢弃,不再触碰渲染对象)。 */
    fun shutdown() {
        shutDown = true
    }

    companion object {
        private const val TAG = "AvatarXR"
    }
}
