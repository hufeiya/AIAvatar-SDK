package com.neethu.corelib.xr

import android.view.View
import com.neethu.corelib.internal.RenderSurface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C3 RenderSurface 的 XR 薄适配锁（docs/xr-openxr-feasibility.md §4.2 C3
 * 「XR 实现返回眼 RT 尺寸，不提供触摸」）。纯 JVM：[XrEyeRenderSurface] 与
 * Android View 零绑定，尺寸/守卫都是字面量转发——锁三个契约面：
 * 眼 RT 尺寸逐字返回、销毁守卫随 [XrEyeRenderSurface.sessionAlive] 翻转、
 * 触摸注册吞掉不分发。手机端 SurfaceViewRenderSurface 逐位委托
 * SurfaceView（width/height/isAttachedToWindow/setOnTouchListener 各为单条
 * 委托表达式），View 依赖无法纯 JVM 实例化，等价性由实现代码逐行锁死
 * （见 RenderSurface.kt），不在本测覆盖。
 */
class XrEyeRenderSurfaceTest {

    /** 非平凡眼 RT 尺寸（≠ 0/1/2 的幂等哨兵，防实现写死）。 */
    private val surface = XrEyeRenderSurface(1232, 1592)

    // ── 眼 RT 尺寸：构造参数逐字返回 ─────────────────────────────────────

    @Test
    fun `returns eye rt width verbatim`() {
        assertEquals(1232, surface.widthPx)
    }

    @Test
    fun `returns eye rt height verbatim`() {
        assertEquals(1592, surface.heightPx)
    }

    @Test
    fun `zero size is preserved as-is`() {
        // 未接线/宿主未注入前的回落值必须原样透传（调用方 w<=0||h<=0 守卫
        // 依赖 0 值语义，不能被实现改成默认尺寸）。
        val s = XrEyeRenderSurface(0, 0)
        assertEquals(0, s.widthPx)
        assertEquals(0, s.heightPx)
    }

    // ── 销毁守卫：sessionAlive 翻转（接线约定：停止帧循环后、engine.destroy
    //    前置 false，见 XrEyeRenderSurface KDoc）─────────────────────────

    @Test
    fun `isAlive defaults to true`() {
        assertTrue(surface.isAlive)
        assertTrue(surface.sessionAlive)
    }

    @Test
    fun `sessionAlive false flips destroy guard`() {
        surface.sessionAlive = false
        assertFalse(surface.isAlive)
        surface.sessionAlive = true
        assertTrue(surface.isAlive)
    }

    // ── 触摸：不提供触摸（吞掉监听器、不分发、不崩）─────────────────────

    @Test
    fun `touch listener is swallowed as no-op`() {
        val dispatched = booleanArrayOf(false)
        surface.setTouchListener(View.OnTouchListener { _, _ ->
            dispatched[0] = true
            true
        })
        // 吞掉：不注册、也不回调——XR 交互语义归手柄输入（方案 §5）。
        assertFalse(dispatched[0])
        surface.setTouchListener(null)
        assertFalse(dispatched[0])
    }

    @Test
    fun `touch no-op leaves surface state untouched`() {
        surface.setTouchListener(null)
        assertEquals(1232, surface.widthPx)
        assertEquals(1592, surface.heightPx)
        assertTrue(surface.isAlive)
    }

    // ── 接口契约：以 RenderSurface 类型持有（SoulLinkRenderer 只认接口）──

    @Test
    fun `is usable through the RenderSurface interface`() {
        val s: RenderSurface = XrEyeRenderSurface(640, 720)
        assertEquals(640, s.widthPx)
        assertEquals(720, s.heightPx)
        assertTrue(s.isAlive)
        s.setTouchListener(null)
    }
}
