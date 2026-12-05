package com.neethu.orchestrator.locomotion

import android.util.Log
import com.neethu.corelib.AvatarActor
import com.neethu.corelib.CollisionField
import com.neethu.corelib.WalkFinished
import com.neethu.corelib.WalkPhase
import com.neethu.corelib.WalkSnapshot
import com.neethu.corelib.WalkStartResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2

/**
 * LLM 请求的行走驱动（`<move:锚点>` 标签与 `move_to` 工具共用，与
 * [com.neethu.orchestrator.gesture.GestureDriver] 完全对称，
 * docs/locomotion-feasibility.md §7.3）：锚点目录由集成方注入（app 读
 * `assets/scene/<场景>.anchors.json` 后赋给 [AvatarSession.locomotionAnchors]，
 * 同 LlmActionCatalog 注入 ActCatalog 的模式），决策层只发指令不逐帧参与。
 *
 * P2 waypoint 图（§7.2 V2）：锚点表带 links 时 [walkTo] 经
 * [WaypointRouter] BFS 求途经锚点序列，逐段起步——到达一段由
 * [onWalkFinished]（AvatarSession 从 controller.walkFinished 转交）接着走
 * 下一段，中断/停步清空队列。**大转角腿间过渡先原地 [AvatarActor.turnTo]
 * 对齐下一腿航向再起步**（[INTER_LEG_TURN_GATE_RAD]：提取步态无对齐门，
 * 转角起步扫弧撞家具——期 P1 验收场景 3 实测）。图保留为语义层：**有图走
 * 图、无图走栅格**（§7.1）——无图拓扑且 [collisionField] 注入时改走占据
 * 栅格寻路（[PathPlanner]，A*+视线拉直）；栅格也不可用（未注入/不可达）
 * 才退两点直线（V1 行为，bounds clamp 兜底）。
 *
 * P1 坐标入口（《楼梯+寻路》坐标通道）：[walkToCoords] 吃自由目标点
 * （ai_cmd `walk_to ai_x ai_z` 落点），内部「当前位姿 → [PathPlanner] 规划
 * → pendingLegs 逐段」，[Outcome] 复用锚点通道的同一组值，续腿/中断语义与
 * 锚点通道完全同构。
 *
 * 防抖（坑 9）：走动中收到新指令一律忽略（不排队不替换目标）——"边走边改
 * 目标"的语义不进 V1，提示词与协议块同步约束模型不要连发。结果枚举
 * [Outcome] 让标签通道与工具通道各自决定「要不要说出去」（工具要回灌文案，
 * 标签通道只发事件+日志）。[open] 供测试 fakes。
 */
open class LocomotionDriver(private val controller: AvatarActor) {

    enum class Outcome {
        /** 已起步（步态播放中，状态机接管）。 */
        STARTED,

        /** 锚点表里没有这个名字。 */
        UNKNOWN_ANCHOR,

        /** 走动中忽略新指令（防抖，坑 9）。 */
        ALREADY_WALKING,

        /** 没加载 3D 模型。 */
        NO_MODEL,

        /** 没加载场景（虚空行走守卫，坑 4）。 */
        NO_SCENE,

        /** 步态未配置 / 步态剪辑加载失败。 */
        NO_GAIT,

        /** 「模仿我」引擎占用骨骼，走动被拒。 */
        MIMIC_ACTIVE,

    /** 渲染层缺失（无视图挂载）。 */
    NO_RENDERER,

    /** 步态剪辑加载失败（同名后果不同归因的缝：NO_GAIT=没配置）。 */
    LOAD_FAILED,

    /** 场景交互定姿（坐/躺）占用 root 动画车道——先起身再走。 */
    POSE_ACTIVE,
}

    /** 起步归因与本次完整路线的完成结果。 */
    data class RouteStart(val outcome: Outcome, val completion: Deferred<WalkFinished>?)

    private class ActiveRoute(var lastX: Float, var lastZ: Float) {
        val completion = CompletableDeferred<WalkFinished>()

        fun interruptAt(state: WalkSnapshot?) {
            completion.complete(WalkFinished(arrived = false, x = state?.x ?: lastX, z = state?.z ?: lastZ))
        }
    }

    /** 当前锚点表（协议块词表与解析共用同一份，会话内不变）。 */
    var anchors: List<MoveAnchor> = emptyList()

    /**
     * 碰撞场纯数据快照（期 P1《楼梯+寻路》，[com.neethu.corelib.CollisionField]）：
     * 集成方经 `AvatarController.getCollisionField()` 取快照注入（ai_cmd 坐标
     * 通道每笔刷新；场景 attach/摘除后数据变，data class 等值检查落空即重建
     * 栅格——照 occlusion AABB 缓存失效模式）。null = 未注入/场景未挂
     * colliders sidecar：寻路不可用，[walkTo]/[walkToCoords] 回落两点直线
     * （V1 行为，P0 语义不变）。
     */
    var collisionField: CollisionField? = null

    /** 行走速度（m/s），`move_to` 的可选 speed 参数与标签通道共用。 */
    var speed: Float = 1.0f

    /** waypoint 路由的剩余途经锚点（含最终目标；空 = 单段直线走动中）。 */
    private val pendingLegs = ArrayDeque<MoveAnchor>()

    /**
     * 腿间原地转向进行中（[onWalkFinished] 大转角过渡先
     * [AvatarActor.turnTo]，转到位的 walkFinished 到达后再起步队头腿）。
     * 新路由/停步/中断一律复位——转向完成事件丢了也不能污染下一条路由。
     */
    private var interLegTurn = false

    private var activeRoute: ActiveRoute? = null
    private var stopRequested = false

    /** 栅格缓存（坑 7：寻路不进渲染线程，调用方算；栅格随场景 attach 重建）。 */
    private var cachedGridField: CollisionField? = null
    private var cachedGrid: NavigationGrid? = null

    /** 名字解析对大小写不敏感（extractor 已归一小写；锚点表手写大小写兜底）。 */
    open fun find(name: String): MoveAnchor? =
        anchors.firstOrNull { it.name.equals(name, ignoreCase = true) }

    /** 解析名字并起步；防抖与失败归因全在 [walkTo]。 */
    open fun walkTo(name: String): Outcome {
        val anchor = find(name) ?: return Outcome.UNKNOWN_ANCHOR
        return walkTo(anchor)
    }

    open fun walkTo(anchor: MoveAnchor): Outcome = walkToWithCompletion(anchor).outcome

    @Synchronized
    open fun walkToWithCompletion(anchor: MoveAnchor): RouteStart {
        val state = controller.getWalkState()
        if (state != null && state.phase != WalkPhase.IDLE) {
            Log.i(TAG, "move cue ignored (already walking): target=${anchor.name}")
            return RouteStart(Outcome.ALREADY_WALKING, null)
        }
        // waypoint 路由（P2 §7.2 V2）：图拓扑（任一锚点带 links）时起点取
        // **全局最近锚点**（不设半径——保证从图节点出发走verified连线，比
        // 直线穿越未知几何安全）；无图走栅格（P1 §7.1，注入碰撞场时）——
        // 语义锚点当自由目标规划，绕开直线会穿墙/穿家具的锚点对；栅格也不
        // 可用 = 直线（V1 行为，bounds clamp 兜底）。
        val graphed = anchors.any { it.links.isNotEmpty() }
        val route: List<MoveAnchor> = when {
            graphed -> {
                val from = if (state != null) {
                    WaypointRouter.nearestAnchor(anchors, state.x, state.z, maxDistMeters = Float.MAX_VALUE)
                } else {
                    null
                }
                skipNearFirstLeg(WaypointRouter.route(anchors, from, anchor), state)
            }
            collisionField != null && state != null -> gridRoute(state.x, state.z, anchor.x, anchor.z, anchor)
            else -> listOf(anchor)
        }
        val start = startRoute(route, state)
        if (pendingLegs.isNotEmpty()) {
            Log.i(TAG, "waypoint route to '${anchor.name}': ${route.joinToString("→") { it.name }}")
        }
        return start
    }

    /**
     * 坐标入口（期 P1《楼梯+寻路》坐标通道，ai_cmd `walk_to ai_x ai_z` 落点）：
     * 自由目标点 → [PathPlanner] 栅格规划 → pendingLegs 逐段（续腿/中断与
     * 锚点通道同构）。[speed] 非 null 时更新共用速度。[collisionField] 未
     * 注入/规划不可达 → 单段直线兜底——运行时 bounds clamp + P0 碰撞层推离
     * → blocked 归因链（WalkInterrupted(BLOCKED)）接住，不新增 Outcome 值。
     */
    @Synchronized
    open fun walkToCoords(x: Float, z: Float, speed: Float? = null): Outcome {
        val state = controller.getWalkState()
        if (state != null && state.phase != WalkPhase.IDLE) {
            Log.i(TAG, "walkToCoords ignored (already walking): target=($x, $z)")
            return Outcome.ALREADY_WALKING
        }
        speed?.let { this.speed = it }
        val final = MoveAnchor(
            String.format(Locale.US, "target(%.2f, %.2f)", x, z),
            x,
            z,
        )
        val route = if (state != null) gridRoute(state.x, state.z, x, z, final) else listOf(final)
        val start = startRoute(route, state)
        if (route.size > 1) {
            Log.i(TAG, "grid route to ($x, $z): ${route.size} legs")
        }
        return start.outcome
    }

    /** 首段立即起步，剩余逐段续。 */
    private fun startRoute(route: List<MoveAnchor>, state: WalkSnapshot?): RouteStart {
        val previous = activeRoute
        val current = ActiveRoute(state?.x ?: 0f, state?.z ?: 0f)
        activeRoute = current
        stopRequested = false
        interLegTurn = false
        pendingLegs.clear()
        pendingLegs.addAll(route.drop(1))
        val outcome = startLeg(route.first())
        if (outcome != Outcome.STARTED) {
            pendingLegs.clear()
            activeRoute = null
        }
        // 模型重置等操作可以直接清空引擎动作而无 walkFinished 回调。
        previous?.interruptAt(state)
        return RouteStart(outcome, current.completion.takeIf { outcome == Outcome.STARTED })
    }

    /**
     * 栅格路由：当前位置 → (toX, toZ) 的拉直折线 → [MoveAnchor] 腿序列（末
     * 段恒为 [final]，保留语义名）。规划不可用/不可达 = 单段 [final] 直线
     * 兜底。规划在调用方线程现算（坑 7：毫秒级，渲染线程只读 startWalk 指令
     * 结果）；栅格随快照数据变化重建（data class 等值作键）。
     */
    private fun gridRoute(fromX: Float, fromZ: Float, toX: Float, toZ: Float, final: MoveAnchor): List<MoveAnchor> {
        val field = collisionField ?: return listOf(final)
        if (field.bounds == null) return listOf(final)
        val grid = if (cachedGrid != null && cachedGridField == field) {
            cachedGrid!!
        } else {
            NavigationGrid(field).also {
                cachedGrid = it
                cachedGridField = field
            }
        }
        val plan = PathPlanner.plan(grid, fromX, fromZ, toX, toZ) ?: return listOf(final)
        return plan.waypoints.mapIndexed { i, wp ->
            if (i == plan.waypoints.lastIndex) {
                final
            } else {
                MoveAnchor(
                    String.format(Locale.US, "wp%d(%.2f, %.2f)", i + 1, wp.x, wp.z),
                    wp.x,
                    wp.z,
                )
            }
        }.ifEmpty { listOf(final) }
    }

    open fun startLeg(anchor: MoveAnchor): Outcome {
        val result = controller.startWalk(anchor.x, anchor.z, speed)
        val outcome = when (result) {
            WalkStartResult.STARTED -> Outcome.STARTED
            WalkStartResult.NO_MODEL -> Outcome.NO_MODEL
            WalkStartResult.NO_SCENE -> Outcome.NO_SCENE
            WalkStartResult.NO_GAIT -> Outcome.NO_GAIT
            WalkStartResult.MIMIC_ACTIVE -> Outcome.MIMIC_ACTIVE
            WalkStartResult.LOAD_FAILED -> Outcome.LOAD_FAILED
            WalkStartResult.NO_RENDERER -> Outcome.NO_RENDERER
            WalkStartResult.POSE_ACTIVE -> Outcome.POSE_ACTIVE
        }
        if (outcome != Outcome.STARTED) {
            Log.w(TAG, "walk to '${anchor.name}' rejected: $result")
        }
        return outcome
    }

    /**
     * 走动结束转交（AvatarSession 从 controller.walkFinished 收集后调用）。
     * 中途续走或转身时返回 null，整条路线结束时返回到达或中断结果。
     * 下一腿航向与当前朝向夹角超过
     * [INTER_LEG_TURN_GATE_RAD] 时先原地 [AvatarActor.turnTo] 对齐再起步
     * （期 P1《楼梯+寻路》验收场景 3 根因：提取步态的引擎位移沿当前朝向+
     * 逐帧转向、没有对齐门，~90° 转角的续腿起走即沿旧航向扫出 R≈v/ω 的
     * 转弯弧，2.5 m/s RUN 下扫 1.3-2.5m 撞进拐点旁家具被 BLOCKED）。
     */
    @Synchronized
    fun onWalkFinished(finished: WalkFinished): WalkFinished? {
        val route = activeRoute ?: return finished
        val state = controller.getWalkState()
        // 新路段已起步时，缓冲中可能还有上一个动作结束的回调。
        if (state != null && state.phase != WalkPhase.IDLE) return null
        route.lastX = finished.x
        route.lastZ = finished.z
        if (!finished.arrived || stopRequested) {
            if (pendingLegs.isNotEmpty()) Log.i(TAG, "walk interrupted — ${pendingLegs.size} legs dropped")
            return finishRoute(finished.copy(arrived = false))
        }
        val next = pendingLegs.firstOrNull() ?: return finishRoute(finished)
        if (!interLegTurn) {
            val err = interLegTurnErrorRad(next, state)
            if (err != null && err > INTER_LEG_TURN_GATE_RAD && controller.turnTo(next.x, next.z)) {
                Log.i(
                    TAG,
                    "arrival → in-place turn ${Math.toDegrees(err.toDouble()).toInt()}° before '${next.name}'",
                )
                interLegTurn = true
                return null
            }
        }
        interLegTurn = false
        pendingLegs.removeFirst()
        Log.i(TAG, "waypoint complete → next leg '${next.name}'")
        return if (startLeg(next) == Outcome.STARTED) null else finishRoute(finished.copy(arrived = false))
    }

    open fun onWalkFinished(arrived: Boolean) {
        val state = controller.getWalkState()
        onWalkFinished(WalkFinished(arrived, state?.x ?: 0f, state?.z ?: 0f))
    }

    private fun finishRoute(finished: WalkFinished): WalkFinished {
        pendingLegs.clear()
        interLegTurn = false
        stopRequested = false
        val route = activeRoute
        activeRoute = null
        route?.completion?.complete(finished)
        return finished
    }

    /**
     * 下一腿的腿间航向误差（弧度，[onWalkFinished] 的过渡判定输入）：
     * 无 walk 快照（无渲染层/无场景，V1 直线兜底态）或下一腿就在脚下
     * （方向未定义，交给引擎到达判定秒收）= null——都不转向，直接起步。
     */
    private fun interLegTurnErrorRad(leg: MoveAnchor, state: WalkSnapshot?): Float? {
        state ?: return null
        val dx = leg.x - state.x
        val dz = leg.z - state.z
        if (dx * dx + dz * dz <= ARRIVE_EPS_M2) return null
        val desired = atan2(dx, dz)
        val current = Math.toRadians(state.headingDeg.toDouble()).toFloat()
        return abs(wrapAngle(desired - current))
    }

    /** Wrap [x] into (−π, π].（照 LocomotionEngine.wrapAngle 同式。） */
    private fun wrapAngle(x: Float): Float {
        val piF = Math.PI.toFloat()
        val twoPi = 2f * piF
        return ((x + piF) % twoPi + twoPi) % twoPi - piF
    }

    /** 剩余途经锚点名（诊断/ai_cmd；空 = 无多段腿在排队）。 */
    @Synchronized
    fun pendingLegsSnapshot(): List<String> = pendingLegs.map { it.name }

    /** 停步并回到 idle（`stop_moving` 工具 / 中断语义）。 */
    @Synchronized
    open fun stopWalking() {
        val route = activeRoute
        val position = controller.getWalkState()
        pendingLegs.clear()
        interLegTurn = false
        stopRequested = route != null
        controller.stopWalk()
        route?.interruptAt(position)
    }

    companion object {
        private const val TAG = "LocomotionDriver"

        /** 到达容差（米）平方——与引擎 ARRIVE_EPS 同值：下一腿贴脚=方向未定义，不判转向。 */
        private const val ARRIVE_EPS_M2 = 0.06f * 0.06f
    }
}

/** 距首途经点小于此值（米）且有后续腿时跳过该腿（U 型腿温床）。 */
internal const val NEAR_FIRST_LEG_SKIP_M = 0.6

/**
 * 腿间转角门（弧度，~34°；期 P1《楼梯+寻路》验收场景 3 修复）：续腿的航向
 * 误差超过它就先原地 [AvatarActor.turnTo] 对齐再起步。提取步态（方案 C）在
 * 引擎里没有对齐门（转身体同时走出弧线），起走位移沿当前朝向扫弧，半径
 * R ≈ v/ω（ω=引擎转向率 2.6 rad/s）：横向扫出量 R(1−cosθ) 在引擎钳速上限
 * 3.0 m/s 下 34° ≈ 0.20m，恰好压在栅格规划净空
 * （[NavigationGrid.AVATAR_RADIUS_M] 0.22m）内；45° 已 0.34m——验收实测
 * ~90° 转角续腿扫出 1.3-2.5m，先后撞 chair_desk/side_table 双双 BLOCKED。
 */
internal const val INTER_LEG_TURN_GATE_RAD = 0.6f

/**
 * 起点就近跳过（P0 道具验收②r2 卡死现场,纯函数单测锁行为）：图路由的 from
 * 是「全局最近锚点」,人常站在途经点旁边——0.5m/90° 的 U 型首腿在提取步速下
 * 转弯半径与距离同量级,围目标振荡不收敛（12min 卡死实测）。距首途经点
 * <[NEAR_FIRST_LEG_SKIP_M] 且有后续腿时直接从下一腿起步（引擎另有转弯半径
 * 封顶兜底,见 LocomotionEngine.TURN_RADIUS_K）。null 快照/单段路原样返回。
 */
internal fun skipNearFirstLeg(
    route: List<MoveAnchor>,
    state: com.neethu.corelib.WalkSnapshot?,
): List<MoveAnchor> {
    if (route.size <= 1 || state == null) return route
    val first = route.first()
    val near = kotlin.math.hypot((first.x - state.x).toDouble(), (first.z - state.z).toDouble())
    return if (near < NEAR_FIRST_LEG_SKIP_M) route.drop(1) else route
}
