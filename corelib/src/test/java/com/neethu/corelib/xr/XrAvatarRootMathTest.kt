package com.neethu.corelib.xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * XR 模型根变换数学锁(XR_CMD scale <f> 写入缝的纯数学;列主序 4×4,与
 * XrAvatarMount.loadAvatarFromAssets 落地段同一口径)。核心不变量:**脚底
 * 世界 y 与水平锚点在缩放前后不动**。
 */
class XrAvatarRootMathTest {

    /** 非平凡包围盒(米制模型,center 带负值,halfExtent 不对称)。 */
    private val center = floatArrayOf(0.03f, 0.82f, -0.01f)
    private val halfExtent = floatArrayOf(0.21f, 0.87f, 0.19f)

    /** k=2/1.58 等身例(§3.4)+ Y-180 翻转(VRM0 口径,旋转不改列长)。 */
    private fun rootMatrix(k: Float, tx: Float, ty: Float, tz: Float, flipY180: Boolean = true): FloatArray {
        // R_y(180°)·scale:列长均为 k;flipY180=false 时为恒等旋转
        val flip = if (flipY180) -1f else 1f
        return floatArrayOf(
            flip * k, 0f, 0f, 0f,
            0f, k, 0f, 0f,
            0f, 0f, flip * k, 0f,
            tx, ty, tz, 1f,
        )
    }

    private fun feetY(mat: FloatArray): Float =
        mat[13] + XrAvatarRootMath.columnScale(mat) * (center[1] - halfExtent[1])

    private fun anchor(mat: FloatArray, axis: Int): Float =
        mat[if (axis == 0) 12 else 14] + XrAvatarRootMath.columnScale(mat) * center[axis]

    private fun assertNear(a: Float, b: Float, eps: Float = 1e-4f) {
        assertTrue("期望 |$a − $b| < $eps", abs(a - b) < eps)
    }

    @Test fun columnScaleReadsUniformScaleFromColumnLength() {
        val mat = rootMatrix(k = 2f / 1.58f, tx = 1f, ty = 2f, tz = 3f)
        assertNear(2f / 1.58f, XrAvatarRootMath.columnScale(mat))
    }

    @Test fun columnScaleFallbackForNonScaledMatrix() {
        // 全零 3×3(病态)按 1 处理,不产生 0 缩放
        val mat = FloatArray(16)
        assertEquals(1f, XrAvatarRootMath.columnScale(mat), 0f)
    }

    @Test fun scaleKeepsFeetAndAnchorFixed() {
        val mat = rootMatrix(k = 2f / 1.58f, tx = -0.4f, ty = 0.07f, tz = 2.3f)
        val feetBefore = feetY(mat)
        val anchorXBefore = anchor(mat, 0)
        val anchorZBefore = anchor(mat, 2)

        val scaled = XrAvatarRootMath.scaleKeepingFeetAndAnchor(mat, center, halfExtent, 1.05f)

        assertNear(feetBefore, feetY(scaled), 1e-3f)
        assertNear(anchorXBefore, anchor(scaled, 0), 1e-3f)
        assertNear(anchorZBefore, anchor(scaled, 2), 1e-3f)
        assertNear(2f / 1.58f * 1.05f, XrAvatarRootMath.columnScale(scaled), 1e-3f)
    }

    @Test fun scaleShrinksAndGrowsSymmetrically() {
        val mat = rootMatrix(k = 1.2658f, tx = 0f, ty = 0f, tz = 0f)
        val up = XrAvatarRootMath.scaleKeepingFeetAndAnchor(mat, center, halfExtent, 2f)
        val down = XrAvatarRootMath.scaleKeepingFeetAndAnchor(up, center, halfExtent, 0.5f)
        // ×2 再 ×0.5 回到原 k 与原平移列
        assertNear(XrAvatarRootMath.columnScale(mat), XrAvatarRootMath.columnScale(down), 1e-3f)
        for (i in intArrayOf(12, 13, 14)) assertNear(mat[i], down[i], 1e-3f)
    }

    @Test fun scaleInputMatrixNotMutated() {
        val mat = rootMatrix(k = 1.2658f, tx = 1f, ty = 1f, tz = 1f)
        val copy = mat.copyOf()
        XrAvatarRootMath.scaleKeepingFeetAndAnchor(mat, center, halfExtent, 0.9f)
        for (i in mat.indices) assertEquals("输入矩阵不得被修改", copy[i], mat[i], 0f)
    }

    @Test fun scaleReturnsNewArray() {
        val mat = rootMatrix(k = 1.2658f, tx = 0f, ty = 0f, tz = 0f)
        val scaled = XrAvatarRootMath.scaleKeepingFeetAndAnchor(mat, center, halfExtent, 1.1f)
        assertNotSame(mat, scaled)
    }

    @Test fun zeroFactorRejected() {
        val mat = rootMatrix(k = 1.2658f, tx = 0f, ty = 0f, tz = 0f)
        assertThrows(IllegalArgumentException::class.java) {
            XrAvatarRootMath.scaleKeepingFeetAndAnchor(mat, center, halfExtent, 0f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            XrAvatarRootMath.scaleKeepingFeetAndAnchor(mat, center, halfExtent, Float.NaN)
        }
    }

    /** 旋转列口径:45° 非 Y-180 旋转下列长仍 = k,锚点/脚底不变量成立。 */
    @Test fun rotatedRootKeepsInvariants() {
        val k = 1.2658f
        val a = (PI.toFloat() / 4f)
        val c = cos(a); val s = sin(a)
        val mat = floatArrayOf(
            k * c, 0f, -k * s, 0f,
            0f, k, 0f, 0f,
            k * s, 0f, k * c, 0f,
            0.5f, 0.03f, -1.2f, 1f,
        )
        assertNear(k, XrAvatarRootMath.columnScale(mat), 1e-5f)
        val feetBefore = feetY(mat)
        val anchorXBefore = anchor(mat, 0)
        val scaled = XrAvatarRootMath.scaleKeepingFeetAndAnchor(mat, center, halfExtent, 1.2f)
        assertNear(feetBefore, feetY(scaled), 1e-3f)
        assertNear(anchorXBefore, anchor(scaled, 0), 1e-3f)
    }
}
