package com.neethu.corelib

/**
 * Public types for avatar locomotion (free walking), P0 of
 * docs/locomotion-feasibility.md.
 *
 * The movement model: the walk VRMA keeps playing in place while a
 * programmatic root layer translates/rotates the avatar each frame
 * (synthetic root motion). Targets are world-space XZ points; the room
 * geometry is described by the loaded scene's [ScenePlacement.bounds].
 */

/** Rectangular walkable area in world XZ (meters) — targets are clamped into it. */
data class WalkBounds(
    val minX: Float,
    val maxX: Float,
    val minZ: Float,
    val maxZ: Float,
)

/**
 * Placement of the loaded scene (environment GLB) relative to the avatar's
 * world: a rigid Y rotation + translation applied on top of the scene's own
 * root transform, plus the walkable bounds calibrated for the room.
 *
 * Values come from `assets/scene/<scene>.meta.json` (one-time calibration via
 * the `scene_offset` / `scene_rot` ai_cmd probes) or from SDK code.
 */
data class ScenePlacement(
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val offsetZ: Float = 0f,
    val yawDeg: Float = 0f,
    val bounds: WalkBounds? = null,
)

/**
 * 碰撞世界的纯数据快照（期 P1《楼梯+寻路》§7.1 的跨模块缝）：给纯 JVM 的
 * 寻路消费方（avatar-orchestrator 的 NavigationGrid/PathPlanner）描述「哪里
 * 能走」——collider 棱柱的 XZ 足迹 + 地面上下文 + 行走边界。collider 算法
 * 本体在 corelib internal（SceneCollisionWorld/SceneCollisionMath，Kotlin
 * internal 对 orchestrator 不可见），本类型是它的公开投影：数值全世界系
 * （已含场景 placement，与 [ScenePlacement] 同惯例）。data class 全值相等，
 * 消费方拿它作栅格缓存键——场景 attach/摘除后快照数据变了，等值检查落空
 * 即重建（照 occlusion AABB 缓存失效模式）。
 *
 * 读取缝：[AvatarController.getCollisionField]（照 getWalkState()→WalkSnapshot
 * 同款公开门面，internal SceneCollisionWorld 负责填充）；未挂 colliders
 * sidecar 的场景返回 null——寻路无场地，调用方回落两点直线走（bounds
 * clamp + P0 碰撞层兜底）。
 */
data class CollisionField(
    /** 行走边界（场景 meta bounds）；null = 场景未标定 bounds，栅格无处生根。 */
    val bounds: WalkBounds?,
    /** 场景地板世界 y（sidecar floorY 显式标定——坑 6：别从 offset 推算）。 */
    val floorY: Float,
    /** 登阶阈值（sidecar stepHeight，§4.1 一个参数管「台阶能上、床挡路」）。 */
    val stepHeightM: Float,
    /** 碰撞棱柱足迹（XZ 矩形 + 垂直区间）。 */
    val rects: List<Rect>,
) {
    /**
     * 一根碰撞棱柱的投影。[baseY]/[topY] 供消费方做垂直带过滤（顶面落在登阶
     * 抬升域内的低矮棱柱不挡路、baseY 抬过身体带的悬空棱柱不挡路——与运行时
     * verticalOverlap 同语义）；[climbable] = kind STEP 的楼梯棱柱：不进栅格
     * 阻挡，楼梯区按逐帧地面高度场（T1 groundHeightAt 的抬升域）可达放行，
     * 级差 ≤ stepHeight 的登阶由运行时消化，栅格只负责不把楼梯当墙绕。
     */
    data class Rect(
        val id: String,
        /** 足迹中心，世界系。 */
        val x: Float,
        val z: Float,
        /** XZ 半长/半宽（棱柱局部系，yaw 前）。 */
        val hx: Float,
        val hz: Float,
        /** 绕 Y 的朝向角（度）：局部 +Z 轴指向世界 (sin yaw, 0, cos yaw)。 */
        val yawDeg: Float = 0f,
        /** 垂直区间 [baseY, topY]（底面/顶面世界高）。 */
        val baseY: Float,
        val topY: Float,
        val climbable: Boolean = false,
    )
}

/** Locomotion state machine phase. */
enum class WalkPhase {
    /** No walk in progress (also the arrival/stop state). */
    IDLE,

    /** Rotating in place toward the target before advancing. */
    TURNING,

    /** Advancing while heading corrections keep tracking the target. */
    WALKING,
}

/** One-shot snapshot of the locomotion state (for UI / ai_cmd dumps). */
data class WalkSnapshot(
    val phase: WalkPhase,
    val x: Float,
    val z: Float,
    /**
     * 世界系脚底（root）高（米）——引擎最近一次 [com.neethu.corelib.internal.LocomotionEngine.update]
     * 收到的 rootY 读数（P1 楼梯地面吸附的观测口，walk_state 的 pos=(x, y, z)
     * 数值判据走这里；登阶/吸附验收以本值为准，截图为辅）。未 update 过 = 0。
     */
    val y: Float = 0f,
    /** World yaw of the facing direction in degrees (0 = +Z, toward the camera). */
    val headingDeg: Float,
    val targetX: Float,
    val targetZ: Float,
    /** Requested ground speed in m/s (the gait timeScale derives from it). */
    val speed: Float,
)

/** Result of [AvatarController.startWalk]. */
enum class WalkStartResult {
    /** Walk started (gait clip playing, locomotion state machine engaged). */
    STARTED,

    /** No view/renderer attached. */
    NO_RENDERER,

    /** No model loaded. */
    NO_MODEL,

    /**
     * No scene loaded — walking without a room means "walking on air" (坑 4:
     * 不加载 home.glb 就走 = 虚空行走). Load a scene first; its placement
     * also carries the walkable bounds.
     */
    NO_SCENE,

    /** [AvatarController.setWalkGait] was never called (or failed). */
    NO_GAIT,

    /** The mimic ("imitate me") engine owns the bones — stop it first. */
    MIMIC_ACTIVE,

    /**
     * A scene contact pose (sit/lie) is engaged — clear it first
     * ([AvatarController.clearContactPose]) so the root animation lanes
     * don't fight over the root matrix.
     */
    POSE_ACTIVE,

    /** The gait clip failed to load/parse. */
    LOAD_FAILED,
}

/**
 * A walk started from standstill — emitted on [AvatarController.walkStarted]
 * once per walk ([SoulLinkRenderer.startWalk] 的 wasIdle 分支；走动中 retarget
 * 不触发). [AvatarEvent.WalkStarted]（带锚点名）只覆盖 LLM `<move>` cue 路径，
 * 本类型补齐 ai_cmd/普通 walk_to 的起步信号——消费方：电影运镜导演层的
 * FOLLOW 跟拍规则（cinematic-camera-feasibility §5）。
 */
data class WalkStarted(
    val targetX: Float,
    val targetZ: Float,
    /** Requested ground speed in m/s（引擎 speedCap 钳制后的有效值）. */
    val speedMps: Float,
)

/**
 * A walk ended — emitted on [AvatarController.walkFinished] once per walk.
 * [arrived]=true means the state machine reached the target; false means the
 * walk was cancelled (user/LLM stop, interrupt). Coordinates are the final
 * root position (meters, world XZ).
 *
 * [avatarId]（多虚拟人 P3）：舞台路径（[com.neethu.corelib.stage.AvatarRuntime]）
 * 填演员 id（"A"/"B"），单人路径为空串——合流消费方（站位编排/调试通道）凭它
 * 归属事件，不靠「哪条流」猜。
 *
 * [blockerId]（防穿模 P0，docs/collision-feasibility.md §4.3 步骤 3，坑 8）：
 * 非 null = 渲染层 blocked 检测（N 帧实际位移/指令位移 < 0.1）判定的碰撞挡路
 * 强制停步，值为挡路 collider id——消费方（AvatarSession）据此把
 * arrived=false 升级成 WalkInterrupted(BLOCKED)；null = 用户/模型主动停步或
 * 看门狗强停，无碰撞归因。
 */
data class WalkFinished(
    val arrived: Boolean,
    val x: Float,
    val z: Float,
    val avatarId: String = "",
    val blockerId: String? = null,
)
