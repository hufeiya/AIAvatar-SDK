package com.neethu.corelib.internal

import com.neethu.corelib.xr.XrWorldMapping
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * STAGE 安全区矩形 → 碰撞体合成（docs/xr-openxr-feasibility.md §3.6「地面、
 * 边界与落地感」、§8 BoundsWallsTest）。XR 虚拟地面模式（C6）的纯数学半边：
 * 把 xrGetReferenceSpaceBoundsRect(STAGE) 的米制矩形（Pico 实测常为
 * XR_SPACE_BOUNDS_UNAVAILABLE → bounds=null 无界，是常态路径）变成
 * [SceneCollider] 世界系棱柱——合成地板（可踩顶面 = 地面）+ 四面边界墙
 * （WALL，挡住虚拟人不出安全区 = 不穿真家具，§10 风险 #12）。喂入点在
 * SoulLinkRenderer 的 sceneCollision.attach，走动的地面吸附/推离/墙滑全部
 * 复用现有机器。
 *
 * 几何：墙 = 细长竖直棱柱，长轴沿映射后的 STAGE X/Z 轴向（放置朝向 θ ≠ 0 时
 * 矩形整体旋转，墙随之斜放——yaw 由映射后的轴向反解，长轴约定取局部 +Z，
 * 即 hz = 半长、hx = 半厚，SceneCollider yaw 约定「局部 +Z → 世界
 * (sin yaw, cos yaw)」）。四墙在矩形四角各延长半厚，闭角无缝。地板 = 薄板
 * 棱柱，顶面落在地面高（可踩域），厚度沉到地面之下。
 *
 * 全部输出为**世界单位**（米 ↔ 世界单位换算 s=1/k 走 [XrWorldMapping]），
 * JVM 可对拍（无 Android/Filament 依赖，与 SceneCollisionMath 同惯例）。
 */
internal object BoundsWalls {

    /** 边界墙高（米，自地面起）：覆盖碰撞可动带上沿（SceneCollisionFilter
     *  DEFAULT_BODY_HEIGHT_M=1.5）——与场景侧标定墙 h=2.6 同值。 */
    const val WALL_HEIGHT_M = 2.6f

    /** 边界墙厚（米，全厚；hx = 此值/2）。薄墙推离法线稳定（圆-OBB 最近面）。 */
    const val WALL_THICKNESS_M = 0.10f

    /** 合成地板板厚（米，全厚；顶面 = 地面高，板体沉入地面之下不参与阻挡）。 */
    const val FLOOR_THICKNESS_M = 0.05f

    /** 无界（bounds=null）地板的覆盖半径（米，单侧）：地面高度场只做吸附，
     *  大板不参与水平阻挡（顶面=地面在抬升域内，verticalOverlap 恒 false）。 */
    const val UNBOUNDED_FLOOR_HALF_M = 100f

    /** 地板对矩形的外扩余量（米，单侧）：盖住旋转矩形的对角越界。 */
    const val FLOOR_MARGIN_M = 0.5f

    /** collider id 前缀（调试/归因可见，与 sidecar 标定 id 区分）。 */
    const val FLOOR_ID = "xr_floor"
    const val WALL_ID_PREFIX = "xr_wall_"

    /**
     * 坑 4「虚空行走」守卫的放行判定（C6 虚拟地面）：场景已载或虚拟地面
     * 开启 → 放行。SoulLinkRenderer.startWalk/startStrafe 的 NO_SCENE 守卫
     * 收口到这里（手机路径 sceneLoaded=true 恒真短路，行为逐位不变）。
     */
    fun walkSceneGuardPassed(sceneLoaded: Boolean, virtualFloorEnabled: Boolean): Boolean =
        sceneLoaded || virtualFloorEnabled

    /**
     * 虚拟地面的完整碰撞体集（sceneCollision.attach 的喂入）：合成地板 +
     * 安全区四面墙（bounds=null 无界 → 只有地板，Pico 常态路径）。
     * [floorStageYMeters] = STAGE 地面高（STAGE 参考系地面 y=0）；墙体底面
     * 落在地面高上。
     */
    fun virtualFloorColliders(
        boundsStageMeters: FloatArray?,
        mapping: XrWorldMapping,
        floorStageYMeters: Float = 0f,
    ): List<SceneCollider> {
        val out = ArrayList<SceneCollider>(5)
        out.add(floorSlab(boundsStageMeters, mapping, floorStageYMeters))
        if (boundsStageMeters != null) {
            out.addAll(walls(boundsStageMeters, mapping, floorStageYMeters))
        }
        return out
    }

    /**
     * 合成地板（世界系薄板棱柱）：顶面 = 地面高（groundHeightAt 的可踩面），
     * footprint 覆盖安全区矩形（含 [FLOOR_MARGIN_M] 外扩、θ 旋转取外接），
     * bounds=null 时 [UNBOUNDED_FLOOR_HALF_M] 大板。
     */
    fun floorSlab(
        boundsStageMeters: FloatArray?,
        mapping: XrWorldMapping,
        floorStageYMeters: Float = 0f,
    ): SceneCollider {
        val halfMetersX: Float
        val halfMetersZ: Float
        val centerX: Float
        val centerZ: Float
        if (boundsStageMeters != null && isUsableRect(boundsStageMeters)) {
            centerX = (boundsStageMeters[0] + boundsStageMeters[2]) * 0.5f
            centerZ = (boundsStageMeters[1] + boundsStageMeters[3]) * 0.5f
            halfMetersX = (boundsStageMeters[2] - boundsStageMeters[0]) * 0.5f + FLOOR_MARGIN_M
            halfMetersZ = (boundsStageMeters[3] - boundsStageMeters[1]) * 0.5f + FLOOR_MARGIN_M
        } else {
            centerX = 0f
            centerZ = 0f
            halfMetersX = UNBOUNDED_FLOOR_HALF_M
            halfMetersZ = UNBOUNDED_FLOOR_HALF_M
        }
        val center = FloatArray(3)
        mapping.mapPoint(centerX, floorStageYMeters, centerZ, center)
        val floorWorldY = center[1]
        val thickness = mapping.metersToWorldUnits(FLOOR_THICKNESS_M)
        // 旋转矩形的外接半宽（PlacementYaw θ 旋转后 X/Z 半宽按 |cos|/|sin| 混合,
        // 与 SceneCollisionMath.prepare 的 broad-phase 同式）
        val rad = mapping.placementYawRadians
        val c = abs(cos(rad))
        val s = abs(sin(rad))
        val hxM = mapping.metersToWorldUnits(halfMetersX)
        val hzM = mapping.metersToWorldUnits(halfMetersZ)
        val worldHalfX = c * hxM + s * hzM
        val worldHalfZ = s * hxM + c * hzM
        return SceneCollider(
            id = FLOOR_ID,
            kind = ColliderKind.STEP,
            x = center[0],
            y = floorWorldY - thickness,
            z = center[2],
            hx = worldHalfX,
            hz = worldHalfZ,
            h = thickness,
            yawDeg = 0f,
        )
    }

    /**
     * STAGE 安全区矩形 [minX, minZ, maxX, maxZ]（米）→ 四面墙（世界系棱柱）。
     * 矩形非法（null/位数不足/非有限/min≥max）返回空列表（无界常态路径的
     * 防御面——调用方拿空列表照常 attach 纯地板）。
     */
    fun walls(
        boundsStageMeters: FloatArray,
        mapping: XrWorldMapping,
        floorStageYMeters: Float = 0f,
    ): List<SceneCollider> {
        if (boundsStageMeters.size < 4 || !isUsableRect(boundsStageMeters)) return emptyList()
        val minX = boundsStageMeters[0]
        val minZ = boundsStageMeters[1]
        val maxX = boundsStageMeters[2]
        val maxZ = boundsStageMeters[3]
        val halfThick = mapping.metersToWorldUnits(WALL_THICKNESS_M) * 0.5f
        val height = mapping.metersToWorldUnits(WALL_HEIGHT_M)
        val floorWorldY = mapping.metersToWorldUnits(floorStageYMeters) + mapping.worldFloorY

        // 映射后的 STAGE 轴向（世界单位方向,mapPoint 的旋转列,长度不变）:
        //   STAGE X → (cosθ, sinθ)、STAGE Z → (−sinθ, cosθ)
        val rad = mapping.placementYawRadians
        val c = cos(rad)
        val s = sin(rad)
        // 墙体长轴约定取局部 +Z（hz = 半长、hx = 半厚）→ yaw 反解:
        //   沿 STAGE X 的墙:(sin yaw, cos yaw) = (c, s)  → yaw = 90° − θ
        //   沿 STAGE Z 的墙:(sin yaw, cos yaw) = (−s, c) → yaw = −θ
        val yawAlongXDeg = Math.toDegrees(Math.atan2(c.toDouble(), s.toDouble())).toFloat()
        val yawAlongZDeg = Math.toDegrees(Math.atan2(-s.toDouble(), c.toDouble())).toFloat()

        val halfLenX = mapping.metersToWorldUnits((maxX - minX) * 0.5f + WALL_THICKNESS_M * 0.5f)
        val halfLenZ = mapping.metersToWorldUnits((maxZ - minZ) * 0.5f + WALL_THICKNESS_M * 0.5f)

        val center = FloatArray(3)
        fun wall(id: String, cxStage: Float, czStage: Float, yawDeg: Float, halfLen: Float): SceneCollider {
            mapping.mapPoint(cxStage, floorStageYMeters, czStage, center)
            return SceneCollider(
                id = id,
                kind = ColliderKind.WALL,
                x = center[0],
                y = floorWorldY,
                z = center[2],
                hx = halfThick,
                hz = halfLen,
                h = height,
                yawDeg = yawDeg,
            )
        }
        return listOf(
            wall("${WALL_ID_PREFIX}zmin", (minX + maxX) * 0.5f, minZ, yawAlongXDeg, halfLenX),
            wall("${WALL_ID_PREFIX}zmax", (minX + maxX) * 0.5f, maxZ, yawAlongXDeg, halfLenX),
            wall("${WALL_ID_PREFIX}xmin", minX, (minZ + maxZ) * 0.5f, yawAlongZDeg, halfLenZ),
            wall("${WALL_ID_PREFIX}xmax", maxX, (minZ + maxZ) * 0.5f, yawAlongZDeg, halfLenZ),
        )
    }

    /** 矩形可用性:4 位全有限且 min < max(退化矩形不出墙,防负半宽棱柱)。 */
    private fun isUsableRect(b: FloatArray): Boolean =
        b.size >= 4 &&
            b[0].isFinite() && b[1].isFinite() && b[2].isFinite() && b[3].isFinite() &&
            b[2] > b[0] && b[3] > b[1]
}
