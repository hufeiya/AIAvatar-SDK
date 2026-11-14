package com.neethu.orchestrator.audio

import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * SpatialPan 纯数学锁（docs/xr-openxr-feasibility.md §8 SpatialPanTest：等功率
 * 声像、距离衰减边界；§5「空间音频 v1」行）。纯 JVM，无 Robolectric。
 *
 * 方位角约定（与 SpatialPan KDoc 一致）：0=正前、+右 −左、±180=正后（度）。
 * 等功率律 L=cos θ、R=sin θ，θ=(p+1)·π/4，p=sin(方位角)。
 */
class SpatialPanTest {

    private val out = FloatArray(2)

    private fun gains(azimuthDegrees: Float, distanceMeters: Float): FloatArray {
        SpatialPan.gains(azimuthDegrees, distanceMeters, out)
        return out
    }

    private fun assertClose(expected: Float, actual: Float, eps: Float = 1e-4f) {
        if (abs(expected - actual) > eps) throw AssertionError("expected $expected got $actual")
    }

    // ── 等功率声像 ─────────────────────────────────────────────────────────

    @Test
    fun `center azimuth splits power equally at -3dB per channel`() {
        val g = gains(0f, SpatialPan.MIN_DISTANCE_METERS)
        val half = sqrt(0.5f)
        assertClose(half, g[0])
        assertClose(half, g[1])
    }

    @Test
    fun `plus 90 degrees pans fully right, minus 90 fully left`() {
        val right = gains(90f, SpatialPan.MIN_DISTANCE_METERS)
        assertClose(0f, right[0], 1e-6f)
        assertClose(1f, right[1], 1e-6f)
        val left = gains(-90f, SpatialPan.MIN_DISTANCE_METERS)
        assertClose(1f, left[0], 1e-6f)
        assertClose(0f, left[1], 1e-6f)
    }

    @Test
    fun `panning conserves total power across the front arc`() {
        // 等功率的定义性性质：L²+R² = 1（距离不衰减段）
        var az = -90f
        while (az <= 90f) {
            val g = gains(az, SpatialPan.MIN_DISTANCE_METERS)
            val power = g[0] * g[0] + g[1] * g[1]
            if (abs(power - 1f) > 1e-5f) throw AssertionError("az=$az: L²+R²=$power != 1")
            az += 5f
        }
    }

    @Test
    fun `rear azimuths fold back to center (180 == 0, 120 == 60)`() {
        // 立体声对 v1 的定义性近似：正后方与正前同声像（SpatialPan KDoc）
        val front = gains(0f, SpatialPan.MIN_DISTANCE_METERS)
        val back = gains(180f, SpatialPan.MIN_DISTANCE_METERS)
        assertClose(front[0], back[0])
        assertClose(front[1], back[1])
        val a = gains(120f, SpatialPan.MIN_DISTANCE_METERS)
        val b = gains(60f, SpatialPan.MIN_DISTANCE_METERS)
        assertClose(a[0], b[0], 1e-3f)
        assertClose(a[1], b[1], 1e-3f)
    }

    @Test
    fun `rightward azimuth moves energy right monotonically`() {
        var az = -90f
        var prevL = 2f
        var prevR = -1f
        while (az <= 90f) {
            val g = gains(az, SpatialPan.MIN_DISTANCE_METERS)
            if (az < 0f) {
                if (g[0] <= g[1]) throw AssertionError("az=$az: left of center must be L>R")
            } else if (az > 0f) {
                if (g[1] < g[0]) throw AssertionError("az=$az: right of center must be R>=L")
            }
            if (g[0] > prevL + 1e-6f) throw AssertionError("az=$az: L not non-increasing")
            if (g[1] < prevR - 1e-6f) throw AssertionError("az=$az: R not non-decreasing")
            prevL = g[0]
            prevR = g[1]
            az += 10f
        }
    }

    @Test
    fun `30 degrees matches the equal-power law values`() {
        // p=sin30°=0.5 → θ=3π/8：L=cos67.5°、R=sin67.5°
        val g = gains(30f, SpatialPan.MIN_DISTANCE_METERS)
        assertClose(0.38268343f, g[0])
        assertClose(0.92387953f, g[1])
    }

    @Test
    fun `non-finite azimuth degrades to center instead of NaN gains`() {
        val g = gains(Float.NaN, SpatialPan.MIN_DISTANCE_METERS)
        val center = gains(0f, SpatialPan.MIN_DISTANCE_METERS)
        assertClose(center[0], g[0])
        assertClose(center[1], g[1])
    }

    // ── 距离衰减边界（§5「最小距离 0.5 m」）────────────────────────────────

    @Test
    fun `at or below min distance there is no attenuation`() {
        for (d in listOf(0f, 0.2f, SpatialPan.MIN_DISTANCE_METERS)) {
            val g = gains(0f, d)
            assertClose(sqrt(0.5f), g[0])
            assertClose(sqrt(0.5f), g[1])
        }
        // 近场退化值（≤0 / 非有限）同样不衰减
        for (d in listOf(-3f, Float.NEGATIVE_INFINITY, Float.NaN)) {
            val g = gains(0f, d)
            assertClose(sqrt(0.5f), g[0])
            assertClose(sqrt(0.5f), g[1])
        }
    }


    @Test
    fun `beyond min distance gain falls off as minOverD`() {
        // az=0 的声像分量 = 1/√2(等功率居中),衰减乘在其上
        assertClose(0.5f * sqrt(0.5f), gains(0f, 1f)[0])
        assertClose(0.25f * sqrt(0.5f), gains(0f, 2f)[0])
        assertClose((SpatialPan.MIN_DISTANCE_METERS / 4f) * sqrt(0.5f), gains(0f, 4f)[0])
    }

    @Test
    fun `distance attenuation applies to both channels equally`() {
        // 方位声像 × 距离衰减:az=+90、d=2 → (0, 0.25);az=0、d=2 → 0.25·(1/√2) 两声道
        val right = gains(90f, 2f)
        assertClose(0f, right[0], 1e-6f)
        assertClose(0.25f, right[1], 1e-6f)
        val center = gains(0f, 2f)
        assertClose(0.25f * sqrt(0.5f), center[0])
        assertClose(0.25f * sqrt(0.5f), center[1])
    }

    // ── 写循环护栏 ─────────────────────────────────────────────────────────

    @Test
    fun `gains never leave the 0-to-1 band across pose extremes`() {
        // AudioTrackPlaybackQueue.writeStereoBlock 直接用增益乘 16-bit PCM，
        // 不越界是「乘积不溢出」的前提（SpatialPan.gains KDoc 的承诺）。
        for (az in intArrayOf(-180, -120, -90, -30, 0, 30, 90, 120, 180)) {
            for (d in listOf(0f, 0.5f, 1.5f, 25f, Float.NaN)) {
                val g = gains(az.toFloat(), d)
                if (g[0] < 0f || g[0] > 1f || !g[0].isFinite()) {
                    throw AssertionError("az=$az d=$d: L=${g[0]}")
                }
                if (g[1] < 0f || g[1] > 1f || !g[1].isFinite()) {
                    throw AssertionError("az=$az d=$d: R=${g[1]}")
                }
            }
        }
    }
}
