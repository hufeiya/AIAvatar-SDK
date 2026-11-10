package com.neethu.corelib.xr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.sqrt

/**
 * XrPoseMatrix 数值断言（docs/xr-openxr-feasibility.md §3.1）：位姿 → 列主序
 * world-from-eye 4×4。已知角/轴与手算矩阵锁值。
 */
class XrPoseMatrixTest {

    private fun pose(px: Float = 0f, py: Float = 0f, pz: Float = 0f,
                     qx: Float = 0f, qy: Float = 0f, qz: Float = 0f, qw: Float = 1f): DoubleArray {
        val out = DoubleArray(16)
        XrPoseMatrix.poseToColumnMajor(px, py, pz, qx, qy, qz, qw, out)
        return out
    }

    @Test
    fun `identity pose yields identity matrix`() {
        val m = pose()
        for (i in 0..15) {
            val expected = if (i == 0 || i == 5 || i == 10 || i == 15) 1.0 else 0.0
            assertEquals("out[$i]", expected, m[i], 1e-6)
        }
    }

    @Test
    fun `translation lands in last column`() {
        val m = pose(px = 1.5f, py = 0.75f, pz = -4f)
        assertEquals(1.5, m[12], 1e-6)
        assertEquals(0.75, m[13], 1e-6)
        assertEquals(-4.0, m[14], 1e-6)
        assertEquals(1.0, m[15], 1e-12)
        assertEquals(0.0, m[3], 1e-12)
        assertEquals(0.0, m[7], 1e-12)
        assertEquals(0.0, m[11], 1e-12)
    }

    @Test
    fun `yaw 90 degrees maps eye forward -Z to world -X`() {
        // 绕 Y 轴 +90°：四元数 (0, sin45°, 0, cos45°)
        val s = sqrt(0.5f)
        val m = pose(qy = s, qw = s)
        // R_y(90°) 第一列（列主序 out[0..2]）= (cos90, 0, -sin90) = (0,0,-1)
        assertEquals(0.0, m[0], 1e-5)
        assertEquals(0.0, m[1], 1e-5)
        assertEquals(-1.0, m[2], 1e-5)
        // 第三列（out[8..10]）= (sin90, 0, cos90) = (1,0,0)
        assertEquals(1.0, m[8], 1e-5)
        assertEquals(0.0, m[9], 1e-5)
        assertEquals(0.0, m[10], 1e-5)
        // 方向验证：R·(0,0,-1) 应为 (-1,0,0)（眼空间前方 → 世界 -X）
        val fz = -1.0
        val wx = m[0] * 0.0 + m[4] * 0.0 + m[8] * fz
        val wy = m[1] * 0.0 + m[5] * 0.0 + m[9] * fz
        val wz = m[2] * 0.0 + m[6] * 0.0 + m[10] * fz
        assertEquals(-1.0, wx, 1e-5)
        assertEquals(0.0, wy, 1e-5)
        assertEquals(0.0, wz, 1e-5)
    }

    @Test
    fun `pitch 90 degrees maps eye forward -Z to world +Y`() {
        // 绕 X 轴 +90°：四元数 (sin45°, 0, 0, cos45°)
        // R_x(θ) = [[1,0,0],[0,cosθ,-sinθ],[0,sinθ,cosθ]] → R_x(90°)·(0,0,-1) = (0, sin90°, -cos90°) = (0, +1, 0)
        val s = sqrt(0.5f)
        val m = pose(qx = s, qw = s)
        val wx = m[0] * 0.0 + m[4] * 0.0 + m[8] * (-1.0)
        val wy = m[1] * 0.0 + m[5] * 0.0 + m[9] * (-1.0)
        val wz = m[2] * 0.0 + m[6] * 0.0 + m[10] * (-1.0)
        assertEquals(0.0, wx, 1e-5)
        assertEquals(1.0, wy, 1e-5)  // R_x(+90°) 把 -Z 转到 +Y（抬头看向上方）
        assertEquals(0.0, wz, 1e-5)
    }

    @Test
    fun `non-normalized quaternion is normalized internally`() {
        val k = 3f  // 故意放大
        val m1 = pose(qy = sqrt(0.5f) * k, qw = sqrt(0.5f) * k)
        val s = sqrt(0.5f)
        val m2 = pose(qy = s, qw = s)
        assertArrayEquals(m2, m1, 1e-6)
    }

    @Test
    fun `yaw 180 degrees flips both forward and right`() {
        val m = pose(qy = 1f, qw = 0f)  // (0,1,0,0) 即绕 Y 180°
        // 前方 (0,0,-1) → (0,0,1)；右方 (1,0,0) → (-1,0,0)
        val fx = m[0] * 0.0 + m[4] * 0.0 + m[8] * (-1.0)
        val fz = m[2] * 0.0 + m[6] * 0.0 + m[10] * (-1.0)
        val rx = m[0] * 1.0 + m[4] * 0.0 + m[8] * 0.0
        assertEquals(0.0, fx, 1e-5)
        assertEquals(1.0, fz, 1e-5)
        assertEquals(-1.0, rx, 1e-5)
    }

    @Test
    fun `mapped pose translation equals XrWorldMapping mapPoint`() {
        // 集成断言（renderFrame 实际用法）：先 mapPoint 映射位置，再 poseToColumnMajor
        // 展开——平移列必须逐字直通映射结果，不得二次变换
        val mapping = XrWorldMapping(
            unitCubeScaleK = 2f / 1.58f,
            placementMetersX = 0.3f, placementMetersZ = -0.4f, placementYawRadians = 0.7f,
            worldOriginX = 1.0f, worldFloorY = 0.05f, worldOriginZ = -2.0f,
        )
        val mapped = FloatArray(3)
        mapping.mapPoint(0.4f, 1.62f, -1.1f, mapped)
        val out = DoubleArray(16)
        XrPoseMatrix.poseToColumnMajor(
            mapped[0], mapped[1], mapped[2], 0f, 0f, 0f, 1f, out,
        )
        assertEquals(mapped[0].toDouble(), out[12], 1e-5)
        assertEquals(mapped[1].toDouble(), out[13], 1e-5)
        assertEquals(mapped[2].toDouble(), out[14], 1e-5)
        // 反向一致性：平移列经 unmapPoint 应回到原始 STAGE 米制坐标
        val back = FloatArray(3)
        mapping.unmapPoint(out[12].toFloat(), out[13].toFloat(), out[14].toFloat(), back)
        assertArrayEquals(floatArrayOf(0.4f, 1.62f, -1.1f), back, 1e-4f)
    }

    @Test
    fun `normalizeQuaternion unit passthrough and zero guard`() {
        assertArrayEquals(floatArrayOf(0f, 0f, 0f, 1f),
            XrPoseMatrix.normalizeQuaternion(0f, 0f, 0f, 1f), 0f)
        // 零向量：不除零，原样返回
        assertArrayEquals(floatArrayOf(0f, 0f, 0f, 0f),
            XrPoseMatrix.normalizeQuaternion(0f, 0f, 0f, 0f), 0f)
        val n = XrPoseMatrix.normalizeQuaternion(1f, 1f, 1f, 1f)
        val len = sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2] + n[3] * n[3])
        assertEquals(1f, len, 1e-6f)
    }
}
