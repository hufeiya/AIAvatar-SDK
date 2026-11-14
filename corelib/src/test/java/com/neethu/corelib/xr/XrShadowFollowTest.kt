package com.neethu.corelib.xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * C7 接影/灯随纯数学锁（docs/xr-openxr-feasibility.md §3.6、§8 单测惯例）。
 *
 * 基准样例：手机端三盏 SPOT 灯 rig 围绕 MODEL_CENTER (0,0,−4)（= 手机端
 * bbox 中心）排布；XR 端虚拟人脚底在世界 y=0、bbox 中心 y = k·halfY。
 * 刚性平移后「灯高于脚底」必须与手机端逐位相等（任意模型/任意 k）。
 */
class XrShadowFollowTest {

    /** SoulLinkRenderer.KEY_POSITION（正本锚定：手机端 key 灯 authored 位）。 */
    private val keyPosition = floatArrayOf(2.0f, 5.0f, -2.0f)

    /** SoulLinkRenderer.KEY_TARGET（正本锚定）。 */
    private val keyTarget = floatArrayOf(0.0f, 0.9f, -4.0f)

    /** SoulLinkRenderer.MODEL_CENTER（手机端 rig 参考点 = bbox 中心）。 */
    private val modelCenter = floatArrayOf(0f, 0f, -4f)

    private fun assertVecClose(
        expected: FloatArray, actual: FloatArray, eps: Float = 1e-5f,
    ) {
        for (i in expected.indices) {
            if (abs(expected[i] - actual[i]) > eps) {
                throw AssertionError("axis[$i] expected ${expected[i]} got ${actual[i]}")
            }
        }
    }

    // ── rigOffset：刚性平移 = 虚拟人中心 − rig 参考点 ────────────────────────

    @Test
    fun `rigOffset 平移 = 虚拟人中心减参考点`() {
        val out = FloatArray(3)
        XrShadowFollow.rigOffset(2.5f, 1.1f, 3.0f, modelCenter, out)
        assertVecClose(floatArrayOf(2.5f, 1.1f, 7.0f), out)
    }

    @Test
    fun `出生点 rigOffset 抬升到世界原点(bbox 中心 y=k_halfY)`() {
        // 典型 1.58m 模型:k=2/1.58≈1.2657,halfY=1 → bbox 中心 y≈1.2657,z=0
        val k = 2f / 1.58f
        val out = FloatArray(3)
        XrShadowFollow.rigOffset(0f, k, 0f, modelCenter, out)
        assertVecClose(floatArrayOf(0f, k, 4f), out)
    }

    @Test
    fun `灯高于脚底与手机端逐位相等(任意模型)`() {
        // 手机端:脚底 y=−k·halfY,灯高 = authored.y − 脚底 = 5 + k·halfY
        // XR 端:脚底 y=0,灯高 = authored.y + offset.y − 0 = 5 + (k·halfY − 0)
        // 两者恒等 ⇒ 平移口径正确。
        for (kHalfY in listOf(0.6f, 1f, 1.2657f, 1.4f)) {
            val out = FloatArray(3)
            XrShadowFollow.rigOffset(0f, kHalfY, 0f, modelCenter, out)
            val phoneHeightAboveFeet = keyPosition[1] - (-kHalfY)
            val xrHeightAboveFeet = keyPosition[1] + out[1] - 0f
            assertEquals("k·halfY=$kHalfY", phoneHeightAboveFeet, xrHeightAboveFeet, 1e-5f)
        }
    }

    @Test
    fun `lightTranslation 平移后各灯相对偏移逐位不变`() {
        val offset = floatArrayOf(0.37f, 1.2657f, 4.0f)
        val moved = FloatArray(3)
        XrShadowFollow.lightTranslation(keyPosition, offset, moved)
        // position−target 的相对向量（刚性平移不变量）:
        val movedTarget = FloatArray(3)
        XrShadowFollow.lightTranslation(keyTarget, offset, movedTarget)
        val relBefore = FloatArray(3)
        val relAfter = FloatArray(3)
        for (i in 0..2) {
            relBefore[i] = keyPosition[i] - keyTarget[i]
            relAfter[i] = moved[i] - movedTarget[i]
        }
        assertVecClose(relBefore, relAfter)
    }

    // ── 死区：root 微动不触发 TransformManager 写入 ─────────────────────────

    @Test
    fun `死区内位移判否`() {
        val eps = XrShadowFollow.MOVE_EPSILON_WORLD_UNITS
        assertFalse(
            XrShadowFollow.movedBeyondEpsilon(
                1f, 1.2657f, 4f, 1f, 1.2657f, 4f, eps))
        assertFalse(
            XrShadowFollow.movedBeyondEpsilon(
                1f, 1.2657f, 4f,
                1f + eps * 0.5f, 1.2657f, 4f, eps))
        assertFalse(
            XrShadowFollow.movedBeyondEpsilon(
                1f, 1.2657f, 4f,
                1f, 1.2657f, 4f - eps * 0.5f, eps))
    }

    @Test
    fun `死区外位移判真(任一轴)`() {
        val eps = XrShadowFollow.MOVE_EPSILON_WORLD_UNITS
        assertTrue(
            XrShadowFollow.movedBeyondEpsilon(0f, 0f, 0f, eps * 2f, 0f, 0f, eps))
        assertTrue(
            XrShadowFollow.movedBeyondEpsilon(0f, 0f, 0f, 0f, eps * 2f, 0f, eps))
        assertTrue(
            XrShadowFollow.movedBeyondEpsilon(0f, 0f, 0f, 0f, 0f, -eps * 2f, eps))
    }

    // ── 影灯方向：key 灯同款行进方向 + 退化兜底 ─────────────────────────────

    @Test
    fun `影灯方向 = normalize(target - position)`() {
        val out = FloatArray(3)
        assertTrue(
            XrShadowFollow.sunDirection(
                keyPosition[0], keyPosition[1], keyPosition[2],
                keyTarget[0], keyTarget[1], keyTarget[2], out))
        val dx = keyTarget[0] - keyPosition[0]
        val dy = keyTarget[1] - keyPosition[1]
        val dz = keyTarget[2] - keyPosition[2]
        val len = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
        assertVecClose(floatArrayOf(dx / len, dy / len, dz / len), out)
        assertEquals(1f, kotlin.math.sqrt(out[0] * out[0] + out[1] * out[1] + out[2] * out[2]), 1e-5f)
        // 行进方向朝下（影子在脚下的前提）
        assertTrue("影灯必须朝下", out[1] < 0f)
    }

    @Test
    fun `影灯方向退化兜底竖直向下`() {
        val out = FloatArray(3)
        assertFalse(
            XrShadowFollow.sunDirection(1f, 2f, 3f, 1f, 2f, 3f, out))
        assertVecClose(floatArrayOf(0f, -1f, 0f), out)
    }

    // ── root 矩阵取点：含旋转的 bbox 中心（VRM0 翻转/转身） ──────────────────

    @Test
    fun `transformPoint 单位阵直通平移`() {
        val m = FloatArray(16).apply {
            this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f
            this[12] = 3f; this[13] = 4f; this[14] = 5f
        }
        val out = FloatArray(3)
        XrShadowFollow.transformPoint(m, 0.1f, 0.2f, 0.3f, out)
        assertVecClose(floatArrayOf(3.1f, 4.2f, 5.3f), out)
    }

    @Test
    fun `transformPoint Y180 翻转正确(VRM0 root)`() {
        // SoulLinkRenderer 加载 VRM0 的 root 翻转矩阵（绕 Y 转 180°）+ 平移
        val m = FloatArray(16).apply {
            this[0] = -1f; this[5] = 1f; this[10] = -1f; this[15] = 1f
            this[12] = 10f; this[13] = 0f; this[14] = 20f
        }
        val out = FloatArray(3)
        // bbox 中心局部 (0.3, 1.0, 0.1) → 世界 (10−0.3, 1.0, 20−0.1)
        XrShadowFollow.transformPoint(m, 0.3f, 1.0f, 0.1f, out)
        assertVecClose(floatArrayOf(9.7f, 1.0f, 19.9f), out)
    }

    @Test
    fun `transformPoint 含缩放(rootK)`() {
        // root 变换带 k 缩放（transformToUnitCube）：p_world = T + k·R·p
        val k = 2f / 1.58f
        val m = FloatArray(16).apply {
            this[0] = k; this[5] = k; this[10] = k; this[15] = 1f
        }
        val out = FloatArray(3)
        XrShadowFollow.transformPoint(m, 0.5f, 0.25f, -0.75f, out)
        assertVecClose(floatArrayOf(0.5f * k, 0.25f * k, -0.75f * k), out)
    }

    // ── 常量口径 ────────────────────────────────────────────────────────────

    @Test
    fun `面片下沉量为毫米级且为正`() {
        assertTrue(XrShadowFollow.PLANE_DROP_METERS > 0f)
        assertTrue(XrShadowFollow.PLANE_DROP_METERS < 0.01f)
    }

    @Test
    fun `死区为亚毫米级`() {
        assertTrue(XrShadowFollow.MOVE_EPSILON_WORLD_UNITS > 0f)
        assertTrue(XrShadowFollow.MOVE_EPSILON_WORLD_UNITS < 1e-3f)
    }
}
