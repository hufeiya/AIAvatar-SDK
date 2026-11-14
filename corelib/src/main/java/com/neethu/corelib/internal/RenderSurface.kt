package com.neethu.corelib.internal

import android.view.SurfaceView
import android.view.View

/**
 * C3 RenderSurface 接缝（docs/xr-openxr-feasibility.md §4.2 C3、§2.3
 * 「`surfaceView` 24 处引用，耦合很浅」行）：渲染面抽象——[SoulLinkRenderer]
 * 对宿主 View 的三类依赖全部收口到本接口：
 *
 * - **尺寸/宽高比**：[widthPx]/[heightPx]（手机=SurfaceView.width/height，
 *   XR=眼 RT/swapchain 图像尺寸）；
 * - **触摸**：[setTouchListener]（手机=原样转发 SurfaceView；
 *   XR 实现为 no-op——头显无触摸屏，交互语义归手柄输入，方案 §5）；
 * - **销毁守卫**：[isAlive]（手机=SurfaceView.isAttachedToWindow——view 已
 *   拆窗 ⇒ ModelViewer 内建 detach listener（上游 1.68.3 ModelViewer.kt:392）
 *   必已销毁引擎，任何引擎调用都会 PreconditionPanic SIGABRT；XR=渲染会话
 *   存活，引擎销毁归 XR 宿主销毁序，见 [SoulLinkRenderer.destroyForXr]）。
 *
 * 24 处 `surfaceView` 引用中，10 处「只取 `context.assets`」的资产读取**不走
 * 本接口**——改走 SoulLinkRenderer 构造参数 `context`（方案 C3 行原话
 * 「10 处 assets 改用构造参数里的 context」）；其余 12 处（触摸 1、销毁守卫 1、
 * 尺寸/宽高比 10）全部经 [SoulLinkRenderer.renderSurface] 读写。收口后
 * SoulLinkRenderer 里剩余的 `surfaceView` 引用仅两处：构造参数本体与手机端
 * ModelViewer 三参构造（C1，本就不在接缝范围）。
 *
 * internal（corelib 私有）：XR 宿主经 [com.neethu.corelib.xr.XrAvatarMount]
 * 装配，不直接触碰渲染面。
 */
internal interface RenderSurface {

    /** 渲染目标当前像素宽（手机=SurfaceView.width；XR=单眼 RT 宽）。 */
    val widthPx: Int

    /** 渲染目标当前像素高（手机=SurfaceView.height；XR=单眼 RT 高）。 */
    val heightPx: Int

    /**
     * 销毁守卫（[SoulLinkRenderer.onDestroy] 开头判断）：渲染面是否仍可用。
     *
     * 手机端语义 = `SurfaceView.isAttachedToWindow`：view 仍挂窗 ⇒ 本类拥有
     * 引擎销毁权；已拆窗 ⇒ 内建 detach listener 必已把引擎销毁，teardown 里
     * 的任何引擎调用（ResourceLoader.flushAndWait 等）都会 native abort。
     *
     * XR 端语义 = XR 渲染会话存活（眼 RT 不随 Android View 生命周期）。
     */
    val isAlive: Boolean

    /**
     * 注册触摸监听（手机端=`SurfaceView.setOnTouchListener` 原样转发，
     * 监听器实例同一身份、分发顺序不变；传 null=清除，与 View 语义一致）。
     * XR 实现为 no-op（不提供触摸；手柄输入见方案 §5、契约 B）。
     */
    fun setTouchListener(listener: View.OnTouchListener?)
}

/**
 * 手机端默认实现：**逐位转发**既有 [SurfaceView] 读取面——每个成员都是单条
 * 委托表达式（view.width / view.height / view.isAttachedToWindow /
 * view.setOnTouchListener），不存在任何换算、缓存或时序改写，手机路径
 * （xrMode=false）行为零变化。XR 模式不使用本实现（SoulLinkRenderer 构造时
 * 传 renderSurfaceOverride=XrEyeRenderSurface）。
 */
internal class SurfaceViewRenderSurface(private val view: SurfaceView) : RenderSurface {

    override val widthPx: Int
        get() = view.width

    override val heightPx: Int
        get() = view.height

    override val isAlive: Boolean
        get() = view.isAttachedToWindow

    override fun setTouchListener(listener: View.OnTouchListener?) {
        view.setOnTouchListener(listener)
    }
}
