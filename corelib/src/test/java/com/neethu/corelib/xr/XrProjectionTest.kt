package com.neethu.corelib.xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.tan

/**
 * §3.1 投影换算的纯数学锁（docs/xr-openxr-feasibility.md §8 单测项：
 * FOV 角 → l/r/b/t，含非对称、边界）。
 *
 * 换算即 glFrustum 语义：l/r/b/t = tan(angle)·near。
 */
class XrProjectionTest {

    private fun assertClose(expected: Float, actual: Float, eps: Float = 1e-5f) {
        if (abs(expected - actual) > eps) throw AssertionError("expected $expected got $actual")
    }

    private fun deg(deg: Double): Float = Math.toRadians(deg).toFloat()

    private fun fov(
        leftDeg: Double, rightDeg: Double, upDeg: Double, downDeg: Double,
    ) = XrFov(
        angleLeftRadians = deg(leftDeg),
        angleRightRadians = deg(rightDeg),
        angleUpRadians = deg(upDeg),
        angleDownRadians = deg(downDeg),
    )

    @Test
    fun `symmetric fov yields centered frustum`() {
        val near = 0.05f
        val f = XrProjection.frustumAtNear(fov(-45.0, 45.0, 35.0, -35.0), near)
        assertClose(-tan(deg(45.0)) * near, f.left)
        assertClose(tan(deg(45.0)) * near, f.right)
        assertClose(tan(deg(35.0)) * near, f.top)
        assertClose(-f.top, f.bottom)
        assertClose(-f.left, f.right)
    }

    @Test
    fun `asymmetric fov maps each corner independently`() {
        val near = 0.05f
        val f = XrProjection.frustumAtNear(fov(-40.0, 25.0, 30.0, -15.0), near)
        assertClose(tan(deg(-40.0)) * near, f.left)
        assertClose(tan(deg(25.0)) * near, f.right)
        assertClose(tan(deg(30.0)) * near, f.top)
        assertClose(tan(deg(-15.0)) * near, f.bottom)
        // 非对称性：中心不居中，四界各自独立
        assertTrue(abs(f.right - -f.left) > 1e-3f)
        assertTrue(abs(f.top - -f.bottom) > 1e-3f)
    }

    @Test
    fun `extents scale linearly with near`() {
        val fov = fov(-40.0, 25.0, 30.0, -15.0)
        val n1 = XrProjection.frustumAtNear(fov, 0.05f)
        val n2 = XrProjection.frustumAtNear(fov, 0.1f)
        assertClose(2f * n1.left, n2.left)
        assertClose(2f * n1.right, n2.right)
        assertClose(2f * n1.bottom, n2.bottom)
        assertClose(2f * n1.top, n2.top)
    }

    @Test
    fun `fov angles recover from frustum extents`() {
        // 往返：atan(tan(angle)·n / n) == angle（tan 在 (−π/2, π/2) 单调）
        val near = 0.07f
        val fov = fov(-52.5, 52.5, 46.0, -44.0)
        val f = XrProjection.frustumAtNear(fov, near)
        assertClose(fov.angleLeftRadians, atan(f.left / near))
        assertClose(fov.angleRightRadians, atan(f.right / near))
        assertClose(fov.angleUpRadians, atan(f.top / near))
        assertClose(fov.angleDownRadians, atan(f.bottom / near))
    }

    @Test
    fun `ordering holds for asymmetric corners`() {
        val f = XrProjection.frustumAtNear(fov(-40.0, 25.0, 30.0, -15.0), 0.05f)
        assertTrue(f.left < 0f && f.right > 0f && f.left < f.right)
        assertTrue(f.bottom < 0f && f.top > 0f && f.bottom < f.top)
    }

    @Test
    fun `near 90 degree corner stays finite and ordered`() {
        // 边界：±89° 仍有限（tan 发散前的可用域），且不破坏四界次序
        val f = XrProjection.frustumAtNear(fov(-89.0, 89.0, 89.0, -89.0), 0.05f)
        val bound = tan(deg(89.0)) * 0.05f
        assertClose(-bound, f.left, 1e-4f)
        assertClose(bound, f.right, 1e-4f)
        assertTrue(f.left < f.right && f.bottom < f.top)
    }

    @Test
    fun `zero corner maps to zero extent`() {
        // 边界：上角贴视线 → top 塌到 0，其余三界不受影响
        val near = 0.05f
        val f = XrProjection.frustumAtNear(fov(-30.0, 30.0, 0.0, -20.0), near)
        assertClose(0f, f.top)
        assertClose(tan(deg(-20.0)) * near, f.bottom)
        assertTrue(f.bottom < f.top)
    }

    @Test
    fun `pico like wide fov covers full width`() {
        // Pico 4 量级（~105° 水平）：视锥在 near 平面的宽度与 tan(半角) 对上
        val near = 0.05f
        val f = XrProjection.frustumAtNear(fov(-52.5, 52.5, 46.0, -44.0), near)
        assertClose(2f * tan(deg(52.5)) * near, f.right - f.left)
        assertTrue(f.top - f.bottom < f.right - f.left)
    }
}
