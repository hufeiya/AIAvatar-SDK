package com.neethu.corelib.xr

import android.view.View
import com.neethu.corelib.internal.RenderSurface

/**
 * C3 RenderSurface 的 XR 侧薄适配（docs/xr-openxr-feasibility.md §4.2 C3
 * 「XR 实现返回眼 RT 尺寸，不提供触摸」）：与 Android View 生命周期**零绑定**
 * ——尺寸 = 单眼渲染目标（swapchain 图像）像素尺寸，销毁守卫 = XR 渲染会话
 * 存活，触摸恒 no-op（头显无触摸屏；交互语义归手柄输入，方案 §5、契约 B）。
 *
 * 本波（批次二 C3）本类是**独立薄适配**，尚未与 XrStereoRenderer 接线（该
 * 文件不在本工位授权内）——眼 RT 尺寸由装配方经构造参数注入；接线点 =
 * XrStereoRenderer 建 swapchain 后把图像 w/h 传入本类并把它作为
 * SoulLinkRenderer 的 renderSurfaceOverride 传入 XrAvatarMount 的装配（本波
 * 两处装配文件都未改，见工位 followUps）。未接线时 SoulLinkRenderer 回落
 * SurfaceViewRenderSurface（未挂窗占位 SurfaceView：尺寸 0、isAlive=false），
 * 与批次一 XR 行为逐位一致。
 *
 * [sessionAlive] 翻转约定（接线时生效）：XR 宿主在**停止帧循环之后、
 * engine.destroy() 之前**置 false——此后即使有残余 lifecycle onDestroy 命中
 * SoulLinkRenderer 销毁守卫，也会被 isAlive=false 挡住，不会触碰已销毁的
 * 引擎（与手机端 detach-listener 守卫同一防线）。
 */
internal class XrEyeRenderSurface(
    /** 单眼渲染目标像素宽（swapchain 图像 width × renderScale）。 */
    private val eyeWidthPx: Int,
    /** 单眼渲染目标像素高（swapchain 图像 height × renderScale）。 */
    private val eyeHeightPx: Int,
) : RenderSurface {

    /** XR 渲染会话存活标志（主线程与 XR 线程都可能读写，@Volatile 可见性）。 */
    @Volatile
    var sessionAlive: Boolean = true

    override val widthPx: Int
        get() = eyeWidthPx

    override val heightPx: Int
        get() = eyeHeightPx

    override val isAlive: Boolean
        get() = sessionAlive

    /** XR 不提供触摸：任何监听器（含 null）一律吞掉，不注册、不分发。 */
    override fun setTouchListener(listener: View.OnTouchListener?) = Unit
}
