package com.neethu.corelib.xr

import kotlin.math.tan

/**
 * xrLocateViews 单眼 FOV 四角（弧度）。OpenXR 右手系、−Z 朝前：左右角一负
 * 一正、上下角一正一负，四角彼此独立 → 天然支持非对称 FOV。纯数据类，
 * 不依赖 OpenXR 符号与 Android 图形 API。
 */
class XrFov(
    val angleLeftRadians: Float,
    val angleRightRadians: Float,
    val angleUpRadians: Float,
    val angleDownRadians: Float,
)

/**
 * FOV 四角 → Filament 投影参数的换算（docs/xr-openxr-feasibility.md §3.1，
 * 纯数学）：`camera.setProjection(Projection.PERSPECTIVE, l, r, b, t, n, f)`
 * 的 l/r/b/t 是 near 平面上的偏移 = tan(angle)·n，四角独立换算即支持非对称
 * FOV。setProjection 本体由调用方（XR 渲染层，每眼各自执行）负责——本类
 * 保持纯 JVM 可单测。
 */
object XrProjection {

    /** near 平面上的视锥四界（世界单位；恒有 left<right、bottom<top）。 */
    class Frustum(
        val left: Float,
        val right: Float,
        val bottom: Float,
        val top: Float,
    )

    /**
     * tan(angle)·n 四角换算（§3.1）。左/下角通常为负（OpenXR 约定），与
     * Filament glFrustum 语义一致，直接透传；角度须在 (−π/2, π/2) 内。
     */
    fun frustumAtNear(fov: XrFov, near: Float): Frustum = Frustum(
        left = tan(fov.angleLeftRadians) * near,
        right = tan(fov.angleRightRadians) * near,
        bottom = tan(fov.angleDownRadians) * near,
        top = tan(fov.angleUpRadians) * near,
    )
}
