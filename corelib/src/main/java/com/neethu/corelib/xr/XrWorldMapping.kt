package com.neethu.corelib.xr

import kotlin.math.cos
import kotlin.math.sin

/**
 * STAGE（米制，地面 y=0）→ Filament 世界坐标（模型单位）的映射
 * （docs/xr-openxr-feasibility.md §3.4，纯数学，可单测）。
 *
 * OpenXR 与 Filament 都是右手系、Y 朝上、−Z 朝前，差别只在单位和原点：
 * - **尺度**：s = 米/世界单位 = 1/k，k 是 `transformToUnitCube` 的缩放系数
 *   （SoulLinkRenderer.hipsRenderScale() 在运行帧可读到；VRM 原始单位即米，
 *   不管 maxExtent 取的是身高还是 T-pose 臂展，1/k 都能还原作者设定的尺寸，
 *   例：1.58 m 角色 k = 2/1.58，s ≈ 0.79）。
 * - **位置**：p_w = R_y(−θ)·(p_t − a)/s + w₀。p_t 为 STAGE 米制坐标；
 *   a、θ 是放置点（地面点，y=0）与放置朝向；w₀ = (出生点 x, floorY_w, 出生点 z)。
 * - **朝向**：q_w = R_y(−θ)·q_t（四元数序 [x,y,z,w]，Hamilton 前乘）。
 * - **双眼**：两只眼各自套同一个映射，瞳距自动按 1/s 缩放，立体深度和
 *   等身尺寸保持一致。
 * - **近远平面**：n = 0.05 m/s，f = 100 m/s（换算成世界单位）。
 * - **速度**：走动标定值的单位是「世界单位/秒」，真实速度 = 标定值 × s
 *   （例：1.22 × 0.79 ≈ 0.96 m/s）。
 *
 * 纯 JVM：不依赖 OpenXR 符号与 Android 图形 API；输出写入调用方提供的
 * FloatArray，帧循环内零分配。输入四元数假定已归一（OpenXR 位姿保证）。
 */
class XrWorldMapping(
    /** transformToUnitCube 缩放系数 k（世界单位/米）；<=0 视为未标定，s 回落 1。 */
    val unitCubeScaleK: Float,
    /** 放置点 a 的 x（STAGE 米制，地面点 y=0）。 */
    var placementMetersX: Float,
    /** 放置点 a 的 z（STAGE 米制）。 */
    var placementMetersZ: Float,
    /** 放置朝向 θ（绕 Y 轴，弧度）。 */
    var placementYawRadians: Float,
    /** w₀ 的 x（出生点，世界单位）。 */
    val worldOriginX: Float,
    /** w₀ 的 y（地面高度 floorY_w，世界单位）。 */
    val worldFloorY: Float,
    /** w₀ 的 z（出生点，世界单位）。 */
    val worldOriginZ: Float,
) {

    /** 米/世界单位 s = 1/k；k 非正（未标定）时回落 1（1 单位 = 1 米）。 */
    val metersPerWorldUnit: Float =
        if (unitCubeScaleK > MIN_VALID_UNIT_CUBE_SCALE_K) 1f / unitCubeScaleK else 1f

    /** 米 → 世界单位（÷s；瞳距、步长、安全区矩形都走这里）。 */
    fun metersToWorldUnits(meters: Float): Float = meters / metersPerWorldUnit

    /**
     * 以头部实测位姿重锚放置点(2026-11-09):首帧把 a 挪到「头部正前方 [1.5 m]、
     * 面向用户」,θ 取头部 yaw。动机:STAGE 原点是 guardian 中心而非用户所在位,
     * 固定 a=(0,0,−1.5) 会把虚拟人生在桌后/家具里。数学性质:重锚后 head−a =
     * 1.5·(sinψ,cosψ),相机世界位 = R_y(−ψ)·(head−a)/s ≡ (0,·,1.5/s) —— 相机
     * 恒在世界 +Z 侧,虚拟人恒面向用户;世界原点 w₀ 不动(虚拟人世界位不变)。
     * ψ=STAGE 系 yaw(yaw=0 面 −Z):forward=(−sinψ,−cosψ)。
     */
    fun reanchorFromHead(headStageX: Float, headStageZ: Float, headYawRadians: Float) {
        val sn = sin(headYawRadians)
        val c = cos(headYawRadians)
        placementMetersX = headStageX - SPAWN_DISTANCE_METERS * sn
        placementMetersZ = headStageZ - SPAWN_DISTANCE_METERS * c
        placementYawRadians = headYawRadians
    }

    /** 世界单位 → 米（×s）。 */
    fun worldUnitsToMeters(worldUnits: Float): Float = worldUnits * metersPerWorldUnit

    /** 近平面 n = 0.05 m / s（世界单位，§3.4）。 */
    fun nearPlaneWorldUnits(): Float = NEAR_PLANE_METERS / metersPerWorldUnit

    /** 远平面 f = 100 m / s（世界单位，§3.4）。 */
    fun farPlaneWorldUnits(): Float = FAR_PLANE_METERS / metersPerWorldUnit

    /** 速度：标定值（世界单位/秒）→ 真实速度（米/秒，×s）。 */
    fun worldSpeedToMetersPerSecond(worldUnitsPerSecond: Float): Float =
        worldUnitsPerSecond * metersPerWorldUnit

    /** 速度：真实速度（米/秒）→ 标定值（世界单位/秒，÷s）。 */
    fun metersPerSecondToWorldSpeed(metersPerSecond: Float): Float =
        metersPerSecond / metersPerWorldUnit

    /**
     * 位置映射 p_w = R_y(−θ)·(p_t − a)/s + w₀。结果写入 [out]（至少 3 位：
     * [x, y, z]，世界单位）。放置点本身映到 w₀。
     */
    fun mapPoint(xMeters: Float, yMeters: Float, zMeters: Float, out: FloatArray) {
        val dx = metersToWorldUnits(xMeters - placementMetersX)
        val dy = metersToWorldUnits(yMeters) // a 是地面点（y=0）
        val dz = metersToWorldUnits(zMeters - placementMetersZ)
        // R_y(−θ)：x' = cosθ·x − sinθ·z，z' = sinθ·x + cosθ·z
        val c = cos(placementYawRadians)
        val sn = sin(placementYawRadians)
        out[0] = c * dx - sn * dz + worldOriginX
        out[1] = dy + worldFloorY
        out[2] = sn * dx + c * dz + worldOriginZ
    }

    /**
     * [mapPoint] 的逆映射（世界 → STAGE 米制）：p_t = s·R_y(θ)·(p_w − w₀) + a。
     * 结果写入 [out]（至少 3 位：[x, y, z]，米）。
     */
    fun unmapPoint(xWorld: Float, yWorld: Float, zWorld: Float, out: FloatArray) {
        val dx = xWorld - worldOriginX
        val dy = yWorld - worldFloorY
        val dz = zWorld - worldOriginZ
        // R_y(+θ)：x' = cosθ·x + sinθ·z，z' = −sinθ·x + cosθ·z
        val c = cos(placementYawRadians)
        val sn = sin(placementYawRadians)
        out[0] = worldUnitsToMeters(c * dx + sn * dz) + placementMetersX
        out[1] = worldUnitsToMeters(dy)
        out[2] = worldUnitsToMeters(-sn * dx + c * dz) + placementMetersZ
    }

    /**
     * 朝向映射 q_w = R_y(−θ)·q_t（四元数序 [x,y,z,w]；Hamilton 前乘，
     * r = (0, −sin(θ/2), 0, cos(θ/2))）。结果写入 [out]（至少 4 位）。
     */
    fun mapOrientation(
        qx: Float, qy: Float, qz: Float, qw: Float,
        out: FloatArray,
    ) {
        val half = -placementYawRadians * 0.5f
        val ry = sin(half)
        val rw = cos(half)
        out[0] = rw * qx + ry * qz
        out[1] = rw * qy + ry * qw
        out[2] = rw * qz - ry * qx
        out[3] = rw * qw - ry * qy
    }

    /**
     * [mapOrientation] 的逆映射：q_t = R_y(+θ)·q_w。结果写入 [out]（至少 4 位）。
     */
    fun unmapOrientation(
        qx: Float, qy: Float, qz: Float, qw: Float,
        out: FloatArray,
    ) {
        val half = placementYawRadians * 0.5f
        val ry = sin(half)
        val rw = cos(half)
        out[0] = rw * qx + ry * qz
        out[1] = rw * qy + ry * qw
        out[2] = rw * qz - ry * qx
        out[3] = rw * qw - ry * qy
    }

    companion object {
        /** §3.4 近平面（米）。 */
        const val NEAR_PLANE_METERS = 0.05f

        /** §3.4 远平面（米）。 */
        const val FAR_PLANE_METERS = 100f

        /** 出生距离（米，§5 放置：用户前方 1.5 m，reanchorFromHead 用）。 */
        const val SPAWN_DISTANCE_METERS = 1.5f

        /** k 的合法下限：低于它按未标定处理（s 回落 1）。 */
        private const val MIN_VALID_UNIT_CUBE_SCALE_K = 1e-6f
    }
}
