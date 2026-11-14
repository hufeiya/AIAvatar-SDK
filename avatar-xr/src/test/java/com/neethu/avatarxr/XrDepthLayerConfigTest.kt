package com.neethu.avatarxr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * XrDepthLayerConfig / XrEyeDepthLayout 纯 JVM 单测:P2「提交深度层做位置重投影」。
 * nearZ/farZ 契约:必须与渲染投影一致(corelib §3.4 n=0.05/s、f=100/s,STAGE 米制
 * s=1 → 0.05/100),否则 runtime 按错深度解释逐像素重投影。
 */
class XrDepthLayerConfigTest {

    // ── 缺省值 ────────────────────────────────────────────────────────────────

    @Test
    fun defaultIsEnabledWithCorelibNearFar() {
        val d = XrDepthLayerConfig.DEFAULT
        assertEquals(true, d.enabled)
        assertEquals(0.05f, d.nearZ)
        assertEquals(100.0f, d.farZ)
    }

    // ── validated() ───────────────────────────────────────────────────────────

    @Test
    fun validatedPassesThroughValidConfig() {
        val c = XrDepthLayerConfig(enabled = false, nearZ = 0.1f, farZ = 50.0f).validated()
        assertEquals(false, c.enabled)
        assertEquals(0.1f, c.nearZ)
        assertEquals(50.0f, c.farZ)
    }

    @Test
    fun validatedRejectsNonPositiveNear() {
        assertThrows(IllegalArgumentException::class.java) {
            XrDepthLayerConfig(nearZ = 0.0f).validated()
        }
        assertThrows(IllegalArgumentException::class.java) {
            XrDepthLayerConfig(nearZ = -1.0f).validated()
        }
    }

    @Test
    fun validatedRejectsFarNotGreaterThanNear() {
        assertThrows(IllegalArgumentException::class.java) {
            XrDepthLayerConfig(nearZ = 1.0f, farZ = 1.0f).validated()
        }
        assertThrows(IllegalArgumentException::class.java) {
            XrDepthLayerConfig(nearZ = 2.0f, farZ = 1.0f).validated()
        }
    }

    @Test
    fun validatedRejectsNonFinitePlanes() {
        assertThrows(IllegalArgumentException::class.java) {
            XrDepthLayerConfig(nearZ = Float.NaN).validated()
        }
        assertThrows(IllegalArgumentException::class.java) {
            XrDepthLayerConfig(farZ = Float.POSITIVE_INFINITY).validated()
        }
    }

    // ── XrEyeDepthLayout:[w,h,count,tex0..N-1,formatLow16],count==size-4 ──────

    @Test
    fun layoutParsesWellFormedArray() {
        // 3 张深度纹理 + 格式尾缀 0x81A6(GL_DEPTH_COMPONENT24)
        val info = XrEyeDepthLayout.parseOrNull(intArrayOf(1203, 1203, 3, 11, 22, 33, 0x81A6))!!
        assertEquals(1203, info.width)
        assertEquals(1203, info.height)
        assertEquals(intArrayOf(11, 22, 33).toList(), info.textureIds.toList())
        assertEquals(0x81A6, info.formatCode)
    }

    @Test
    fun layoutRejectsCountZeroArray() {
        // count=0(无深度图像)按畸形拒收:size=4,不足 [w,h,count,tex0,format] 的
        // 最小良构 size=5——runtime 给出的图像数恒 ≥1,实践中不可达
        assertNull(XrEyeDepthLayout.parseOrNull(intArrayOf(100, 200, 0, 0x8CAC)))
    }

    @Test
    fun layoutRejectsNullShortOrMismatchedArrays() {
        assertNull(XrEyeDepthLayout.parseOrNull(null))
        assertNull(XrEyeDepthLayout.parseOrNull(intArrayOf(1, 2, 3)))            // size<5
        assertNull(XrEyeDepthLayout.parseOrNull(intArrayOf(1, 2, 5, 3, 4, 5)))   // count≠size-4
        assertNull(XrEyeDepthLayout.parseOrNull(intArrayOf(1, 2, -1, 3, 4)))     // count<0
    }

    @Test
    fun layoutTextureCountMatchesCountField() {
        // 良构样本:tex 数恒等于 count 字段(count≥1)
        for (count in 1..4) {
            val raw = IntArray(4 + count) { it }
            raw[2] = count
            val info = XrEyeDepthLayout.parseOrNull(raw)!!
            assertEquals(count, info.textureIds.size)
            assertTrue(info.formatCode == raw[raw.size - 1])
        }
    }
}
