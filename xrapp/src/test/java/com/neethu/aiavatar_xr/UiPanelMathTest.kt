package com.neethu.aiavatar_xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * UI 面板射线求交纯数学锁(阶段0 POC;docs/xr-app-feature-port-plan.md §5.1
 * 「把手柄 aim pose 射线与面板平面求交,转换为面板像素坐标」)。覆盖:正面中心
 * 命中、上下半区分(图像顶行在 quad +Y 侧,像素 y 反向)、yaw 旋转、出界/
 * 背面/平行/后方拒绝、非有限输入拒绝。
 */
class UiPanelMathTest {

    /** 标定放置:yaw=0 quad 中心 (0,1.5,-1.0),1024×640,0.72×0.45 m。 */
    private fun place(
        px: Float = 0f, py: Float = 1.5f, pz: Float = -1f,
        qx: Float = 0f, qy: Float = 0f, qz: Float = 0f, qw: Float = 1f,
    ) = UiPanelMath.Placement(
        px, py, pz, qx, qy, qz, qw,
        widthMeters = 0.72f, heightMeters = 0.45f,
        surfaceWidthPx = 1024, surfaceHeightPx = 640)

    /** 原点出发、方向 -Z 的单位 aim 四元数(不偏转)。 */
    private val AIM_FORWARD = floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 1f)

    @Test
    fun `正面直视命中中心`() {
        val hit = UiPanelMath.rayQuad(0f, 1.5f, 0f, 0f, 0f, 0f, 1f, place())
        assertNotNull(hit)
        assertEquals(512f, hit!!.xPx, 1e-3f)
        assertEquals(320f, hit.yPx, 1e-3f)
        assertEquals(0.5f, hit.u, 1e-5f)
        assertEquals(0.5f, hit.vUp, 1e-5f)
    }

    @Test
    fun `射向上半区像素y小于中心_图像顶行在quad加Y侧`() {
        // 抬高射线原点 0.2m(quad 平面竖直,原点抬高=命中点在 quad 上半):
        // vUp = 0.2/0.45 + 0.5 ≈ 0.944(界内),像素 y 与 +Y 反向 → 35.6px
        val hit = UiPanelMath.rayQuad(0f, 1.7f, 0f, 0f, 0f, 0f, 1f, place())
        assertNotNull(hit)
        assertEquals(0.9444f, hit!!.vUp, 1e-3f)
        assertEquals(35.56f, hit.yPx, 1e-1f)
    }

    @Test
    fun `射向右半区像素x大于中心`() {
        val hit = UiPanelMath.rayQuad(0.3f, 1.5f, 0f, 0f, 0f, 0f, 1f, place())
        assertNotNull(hit)
        assertEquals((0.5f + 0.3f / 0.72f) * 1024f, hit!!.xPx, 1e-2f)
    }

    @Test
    fun `yaw90度quad_偏轴射线仍正确命中中心`() {
        // quad 朝向 yaw=90°(绕 Y 转 π/2):中心在 (-1, 1.5, 0),法线指向 +X
        val half = (Math.PI / 2).toFloat() / 2f
        val place = place(
            px = -1f, pz = 0f,
            qy = Math.sin(half.toDouble()).toFloat(),
            qw = Math.cos(half.toDouble()).toFloat(),
        )
        // 站在原点向 -X 直视:aim 四元数 = yaw 90°(与 quad 同朝向,方向 = -X)
        val hit = UiPanelMath.rayQuad(0f, 1.5f, 0f, 0f, place.qy, 0f, place.qw, place)
        assertNotNull(hit)
        assertEquals(512f, hit!!.xPx, 1e-2f)
        assertEquals(320f, hit.yPx, 1e-2f)
    }

    @Test
    fun `出quad边界拒绝`() {
        // 原点横向偏 0.5m(>半宽 0.36m)→ u 出界
        assertNull(UiPanelMath.rayQuad(0.5f, 1.5f, 0f, 0f, 0f, 0f, 1f, place()))
        // 原点纵向抬 0.3m(>半高 0.225m)→ vUp 出界
        assertNull(UiPanelMath.rayQuad(0f, 1.85f, 0f, 0f, 0f, 0f, 1f, place()))
    }

    @Test
    fun `背面射向拒绝`() {
        // 从 quad 背侧朝 +Z 射(方向 (0,0,+1),pitch 180° aim):打到不可见的
        // −Z 背面,dot(D,N)>0 → 拒绝
        assertNull(UiPanelMath.rayQuad(0f, 1.5f, -2f, 1f, 0f, 0f, 0f, place()))
    }

    @Test
    fun `平面在射线后方拒绝`() {
        // quad 在 +Z 侧(身后),射线朝 -Z
        assertNull(UiPanelMath.rayQuad(0f, 1.5f, 0f, 0f, 0f, 0f, 1f, place(pz = 1f)))
    }

    @Test
    fun `平行射线拒绝`() {
        // 射线方向 +X(aim yaw=-90°),与 quad 平面平行
        val half = -(Math.PI / 2).toFloat() / 2f
        assertNull(UiPanelMath.rayQuad(
            0f, 1.5f, 0f, 0f, Math.sin(half.toDouble()).toFloat(), 0f,
            Math.cos(half.toDouble()).toFloat(), place()))
    }

    @Test
    fun `非有限输入拒绝`() {
        assertNull(UiPanelMath.rayQuad(Float.NaN, 1.5f, 0f, 0f, 0f, 0f, 1f, place()))
        assertNull(UiPanelMath.rayQuad(0f, 1.5f, 0f, 0f, 0f, 0f, 1f, place(qw = Float.NaN)))
    }

    @Test
    fun `俯仰命中落在上半区_像素y与vUp严格互补`() {
        // 俯仰向上 10°:交点高度 = tan(10°) ≈ 0.1763m(半高 0.225 内,界内命中)
        val a = Math.toRadians(10.0).toFloat()
        val half = a / 2f
        val qx = Math.sin(half.toDouble()).toFloat()
        val qw = Math.cos(half.toDouble()).toFloat()
        val hit = UiPanelMath.rayQuad(0f, 1.5f, 0f, qx, 0f, 0f, qw, place())
        assertNotNull(hit)
        val vUpExpect = 0.5f + Math.tan(a.toDouble()).toFloat() / 0.45f
        assertEquals(vUpExpect, hit!!.vUp, 1e-2f)
        assertEquals((1f - vUpExpect) * 640f, hit.yPx, 1e-1f)
    }
}
