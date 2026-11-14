package com.neethu.avatarxr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * XrFoveationProfile 纯 JVM 单测:P2「固定注视点渲染」配置。
 * 关键契约:Level.code 与 C++ XrFoveationLevelFB(openxr.h 1.1.65,
 * XR_FOVEATION_LEVEL_*_FB)逐位对应——错一位 JNI 侧就是错误档位。
 */
class XrFoveationProfileTest {

    // ── JNI 数值契约 ──────────────────────────────────────────────────────────

    @Test
    fun levelCodesMatchXrFoveationLevelFB() {
        assertEquals(0, XrFoveationProfile.Level.NONE.code)
        assertEquals(1, XrFoveationProfile.Level.LOW.code)
        assertEquals(2, XrFoveationProfile.Level.MEDIUM.code)
        assertEquals(3, XrFoveationProfile.Level.HIGH.code)
    }

    @Test
    fun levelCodesAreContiguousFromZero() {
        val codes = XrFoveationProfile.Level.values().map { it.code }
        assertEquals((0..3).toList(), codes)
    }

    // ── 缺省值(固定口径:开/MEDIUM/0)─────────────────────────────────────────

    @Test
    fun defaultIsEnabledMediumZeroOffset() {
        val d = XrFoveationProfile.DEFAULT
        assertEquals(true, d.enabled)
        assertEquals(XrFoveationProfile.Level.MEDIUM, d.level)
        assertEquals(0.0f, d.verticalOffset)
        // data class 无参构造生成等值新实例(非同一对象),按结构相等断言
        assertEquals(d, XrFoveationProfile())
    }

    // ── validated() ───────────────────────────────────────────────────────────

    @Test
    fun validatedPassesThroughValidConfig() {
        val p = XrFoveationProfile(enabled = false, level = XrFoveationProfile.Level.HIGH,
            verticalOffset = -0.25f).validated()
        assertEquals(XrFoveationProfile.Level.HIGH, p.level)
        assertEquals(-0.25f, p.verticalOffset)
        assertEquals(false, p.enabled)
    }

    @Test
    fun validatedRejectsNaNOffset() {
        assertThrows(IllegalArgumentException::class.java) {
            XrFoveationProfile(verticalOffset = Float.NaN).validated()
        }
    }

    @Test
    fun validatedRejectsInfiniteOffset() {
        assertThrows(IllegalArgumentException::class.java) {
            XrFoveationProfile(verticalOffset = Float.POSITIVE_INFINITY).validated()
        }
    }
}
