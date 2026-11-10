package com.neethu.corelib.xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * §3.4 坐标与尺度映射的纯数学锁（docs/xr-openxr-feasibility.md §8 单测项：
 * 往返映射、瞳距按 1/s 缩放、绕放置点旋转）。
 *
 * 基准样例取自 §3.4：1.58 m 角色 → k = 2/1.58，s ≈ 0.79。
 * 四元数序 [x,y,z,w]；测试内自备 Hamilton 乘法做独立交叉验证。
 */
class XrWorldMappingTest {

    // ── 基准映射：放置点 (1.2, 0, -0.8) 米，朝向 37°，出生点世界锚 (-0.5, 0.02, -3.1) ──

    private val k = 2f / 1.58f
    private val s = 1f / k

    private fun mapping(yawDeg: Float = 37f) = XrWorldMapping(
        unitCubeScaleK = k,
        placementMetersX = 1.2f,
        placementMetersZ = -0.8f,
        placementYawRadians = Math.toRadians(yawDeg.toDouble()).toFloat(),
        worldOriginX = -0.5f,
        worldFloorY = 0.02f,
        worldOriginZ = -3.1f,
    )

    private fun assertClose(expected: Float, actual: Float, eps: Float = 1e-4f) {
        if (abs(expected - actual) > eps) throw AssertionError("expected $expected got $actual")
    }

    private fun assertVecClose(
        expected: FloatArray, actual: FloatArray, eps: Float = 1e-4f,
    ) {
        for (i in expected.indices) assertClose(expected[i], actual[i], eps)
    }

    /** 绕 Y 的朝向四元数（度）。 */
    private fun yawQuatDeg(deg: Float): FloatArray {
        val half = Math.toRadians(deg.toDouble()) / 2.0
        return floatArrayOf(0f, sin(half).toFloat(), 0f, cos(half).toFloat())
    }

    /** 绕 X 的俯仰四元数（度）。 */
    private fun pitchQuatDeg(deg: Float): FloatArray {
        val half = Math.toRadians(deg.toDouble()) / 2.0
        return floatArrayOf(sin(half).toFloat(), 0f, 0f, cos(half).toFloat())
    }

    /** Hamilton 乘法 a⊗b（测试独立实现，交叉验证 XrWorldMapping.mapOrientation）。 */
    private fun quatMul(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
        a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
        a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
        a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
        a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2],
    )

    // ── 尺度 ─────────────────────────────────────────────────────────────

    @Test
    fun `scale is 1 over k and restores authored size`() {
        val m = mapping()
        assertClose(s, m.metersPerWorldUnit)
        // 1.58 m 的角色按 2 单位高归一，×1/s 后还原米制身高
        assertClose(2f, m.metersToWorldUnits(1.58f), 1e-3f)
        assertClose(1.58f, m.worldUnitsToMeters(2f), 1e-3f)
    }

    @Test
    fun `non positive k falls back to one meter per unit`() {
        val m = XrWorldMapping(0f, 0f, 0f, 0f, 0f, 0f, 0f)
        assertClose(1f, m.metersPerWorldUnit)
        assertClose(2f, m.metersToWorldUnits(2f))
        assertClose(XrWorldMapping.NEAR_PLANE_METERS, m.nearPlaneWorldUnits())
        assertClose(XrWorldMapping.FAR_PLANE_METERS, m.farPlaneWorldUnits())
    }

    // ── 位置 ─────────────────────────────────────────────────────────────

    @Test
    fun `placement point maps exactly to world origin`() {
        val m = mapping()
        val out = FloatArray(3)
        m.mapPoint(1.2f, 0f, -0.8f, out)
        assertVecClose(floatArrayOf(-0.5f, 0.02f, -3.1f), out)
    }

    @Test
    fun `point round trip through map and unmap`() {
        val m = mapping()
        val world = FloatArray(3)
        val stage = FloatArray(3)
        val samples = listOf(
            floatArrayOf(0f, 0f, 0f),
            floatArrayOf(1.2f, 0f, -0.8f),
            floatArrayOf(-3.4f, 1.63f, 2.2f),   // 头部高度 + 偏离放置点
            floatArrayOf(0.31f, 0.05f, -4.9f),  // 出生点附近
        )
        for (p in samples) {
            m.mapPoint(p[0], p[1], p[2], world)
            m.unmapPoint(world[0], world[1], world[2], stage)
            assertVecClose(p, stage, 1e-3f)
        }
    }

    @Test
    fun `rotation about placement point sends +X to +Z and keeps distance`() {
        // θ=90°：放置点正东 1 m → 世界 +Z 方向、长度 1/s（等距旋转）
        val m = mapping(yawDeg = 90f)
        val out = FloatArray(3)
        m.mapPoint(1.2f + 1f, 0f, -0.8f, out)
        assertVecClose(floatArrayOf(-0.5f, 0.02f, -3.1f + 1f / s), out)
        val dx = out[0] - m.worldOriginX
        val dz = out[2] - m.worldOriginZ
        assertClose(1f / s, kotlin.math.sqrt(dx * dx + dz * dz))
    }

    @Test
    fun `ipd scales by 1 over s regardless of placement yaw`() {
        val ipd = 0.063f // 米
        val leftEye = FloatArray(3)
        val rightEye = FloatArray(3)
        for (yawDeg in listOf(0f, 37f, 153f)) {
            val m = mapping(yawDeg)
            m.mapPoint(0f, 1.6f, 0f, leftEye)
            m.mapPoint(ipd, 1.6f, 0f, rightEye)
            val dx = rightEye[0] - leftEye[0]
            val dy = rightEye[1] - leftEye[1]
            val dz = rightEye[2] - leftEye[2]
            // 两眼各自套同一映射 → 瞳距自动按 1/s 缩放，旋转不改变间距
            assertClose(ipd / s, kotlin.math.sqrt(dx * dx + dy * dy + dz * dz), 1e-3f)
        }
    }

    // ── 朝向 ─────────────────────────────────────────────────────────────

    @Test
    fun `orientation cancels placement yaw`() {
        val m = mapping(yawDeg = 37f)
        val out = FloatArray(4)

        // 面向放置朝向的身体 → 世界系无旋转
        val facingPlacement = yawQuatDeg(37f)
        m.mapOrientation(facingPlacement[0], facingPlacement[1], facingPlacement[2], facingPlacement[3], out)
        assertVecClose(floatArrayOf(0f, 0f, 0f, 1f), out, 1e-5f)

        // 放置朝向再左转 30° → 世界系净转 30°
        val turned = yawQuatDeg(67f)
        m.mapOrientation(turned[0], turned[1], turned[2], turned[3], out)
        assertVecClose(yawQuatDeg(30f), out, 1e-5f)
    }

    @Test
    fun `orientation round trip through map and unmap`() {
        val m = mapping()
        val world = FloatArray(4)
        val stage = FloatArray(4)
        val samples = listOf(
            yawQuatDeg(0f),
            yawQuatDeg(37f),
            quatMul(yawQuatDeg(20f), pitchQuatDeg(25f)), // 偏航+俯仰
            pitchQuatDeg(-15f),
        )
        for (q in samples) {
            m.mapOrientation(q[0], q[1], q[2], q[3], world)
            m.unmapOrientation(world[0], world[1], world[2], world[3], stage)
            // 双覆盖：±q 同一旋转，符号翻转也算通过
            val same = (0..3).all { abs(stage[it] - q[it]) < 1e-5f } ||
                (0..3).all { abs(stage[it] + q[it]) < 1e-5f }
            assertTrue("round trip failed for $q -> $stage", same)
        }
    }

    @Test
    fun `orientation matches independent hamilton premultiply`() {
        // 交叉验证：q_w = R_y(−θ)⊗q_t，r = (0, −sin(θ/2), 0, cos(θ/2))
        val m = mapping(yawDeg = 37f)
        val r = yawQuatDeg(-37f)
        val q = quatMul(yawQuatDeg(20f), pitchQuatDeg(25f))
        val expected = quatMul(r, q)
        val out = FloatArray(4)
        m.mapOrientation(q[0], q[1], q[2], q[3], out)
        assertVecClose(expected, out, 1e-5f)
    }

    // ── 近远平面与速度 ───────────────────────────────────────────────────

    @Test
    fun `near and far planes scale by 1 over s`() {
        val m = mapping()
        assertClose(0.05f / s, m.nearPlaneWorldUnits())
        assertClose(100f / s, m.farPlaneWorldUnits())
    }

    @Test
    fun `speed conversions match doc example`() {
        val m = mapping()
        // §3.4：标定 1.22 世界单位/秒 × s ≈ 0.96 m/s
        assertClose(1.22f * s, m.worldSpeedToMetersPerSecond(1.22f), 1e-3f)
        assertClose(0.96f, m.worldSpeedToMetersPerSecond(1.22f), 1e-2f)
        assertClose(1.22f, m.metersPerSecondToWorldSpeed(m.worldSpeedToMetersPerSecond(1.22f)), 1e-4f)
    }

    @Test
    fun `length conversions round trip`() {
        val m = mapping()
        for (meters in listOf(0.05f, 0.79f, 1.58f, 100f)) {
            assertClose(meters, m.worldUnitsToMeters(m.metersToWorldUnits(meters)), 1e-3f)
        }
    }

    @Test
    fun `identity placement is a pure unit scale`() {
        // θ=0、a=0、w₀=0：映射退化为 ÷s，公式逐项对得上
        val m = XrWorldMapping(k, 0f, 0f, 0f, 0f, 0f, 0f)
        val out = FloatArray(3)
        m.mapPoint(1f, 2f, 3f, out)
        assertVecClose(floatArrayOf(1f / s, 2f / s, 3f / s), out)
        assertEquals(1f, out[0] * s, 1e-5f)
    }
}
