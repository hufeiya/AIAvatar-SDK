package com.neethu.aiavatar_xr

/**
 * UI 面板射线求交纯数学(阶段0 POC,docs/xr-app-feature-port-plan.md §5.1:
 * 「把手柄 aim pose 射线与面板平面求交,转换为面板像素坐标」)。纯 JVM,
 * 无 Android/OpenXR 依赖,单测覆盖(UiPanelMathTest)。
 *
 * 坐标系:STAGE 米制(与手柄 aim pose、quad 层位姿同空间)。
 *
 * 模型:quad 可见面 = 位姿 +Z 侧(XrCompositionLayerQuad 单面);位姿 +X =
 * 宽向、+Y = 向上;图像贴层时**图像顶行在 +Y 侧**(字幕面板文字正立可读的
 * 同一约定),故像素 y 与 quad +Y 反向。射线方向 = aim 四元数 q·(0,0,−1)
 * (OpenXR 约定,与 XrInteraction.intersectGroundPlane 同式)。
 */
object UiPanelMath {

    /**
     * quad 层的世界锁定放置(STAGE 米;面板打开时由 [UiPanel] 一次性算好:
     * 一份喂 native 挂层,一份留在本类供 XR 线程射线求交)。
     */
    data class Placement(
        val px: Float,
        val py: Float,
        val pz: Float,
        val qx: Float,
        val qy: Float,
        val qz: Float,
        val qw: Float,
        val widthMeters: Float,
        val heightMeters: Float,
        val surfaceWidthPx: Int,
        val surfaceHeightPx: Int,
    )

    /** 命中结果:像素坐标(y 向下,与 Canvas/View 一致)+ uv ∈ 0..1(诊断用)。 */
    data class PixelHit(val xPx: Float, val yPx: Float, val u: Float, val vUp: Float)

    /**
     * aim pose 射线与 quad 平面求交。平行/背面射向/交点在射线后方/出界/非有限
     * 输入一律 null(事件级调用,非帧热路径之外的分配可接受)。
     */
    fun rayQuad(
        ox: Float, oy: Float, oz: Float,
        qx: Float, qy: Float, qz: Float, qw: Float,
        placement: Placement,
    ): PixelHit? {
        // 射线方向 = q·(0,0,−1)(XrInteraction.intersectGroundPlane 同式,
        // 展开式自检见其 KDoc)
        val dx = -2f * qy * qw - 2f * qz * qx
        val dy = -2f * qz * qy + 2f * qx * qw
        val dz = -1f + 2f * (qx * qx + qy * qy)
        val p = placement
        // quad 旋转矩阵列向量:N = R·(0,0,1)(可见面法线,指向用户)
        val nx = 2f * (p.qx * p.qz + p.qw * p.qy)
        val ny = 2f * (p.qy * p.qz - p.qw * p.qx)
        val nz = 1f - 2f * (p.qx * p.qx + p.qy * p.qy)
        val denom = dx * nx + dy * ny + dz * nz
        if (denom >= -1e-6f) return null  // 平行,或从背面(+Z 背侧)射向可见面
        val t = ((p.px - ox) * nx + (p.py - oy) * ny + (p.pz - oz) * nz) / denom
        if (t <= 0f) return null          // 平面在射线后方
        val hx = ox + t * dx
        val hy = oy + t * dy
        val hz = oz + t * dz
        // U = R·(1,0,0),V = R·(0,1,0)
        val ux = 1f - 2f * (p.qy * p.qy + p.qz * p.qz)
        val uy = 2f * (p.qx * p.qy + p.qw * p.qz)
        val uz = 2f * (p.qx * p.qz - p.qw * p.qy)
        val vx = 2f * (p.qx * p.qy - p.qw * p.qz)
        val vy = 1f - 2f * (p.qx * p.qx + p.qz * p.qz)
        val vz = 2f * (p.qy * p.qz + p.qw * p.qx)
        val lx = hx - p.px
        val ly = hy - p.py
        val lz = hz - p.pz
        val u = (lx * ux + ly * uy + lz * uz) / p.widthMeters + 0.5f
        val vUp = (lx * vx + ly * vy + lz * vz) / p.heightMeters + 0.5f
        if (u < 0f || u > 1f || vUp < 0f || vUp > 1f) return null  // 出 quad 边界
        if (!listOf(hx, hy, hz, u, vUp).all { it.isFinite() }) return null
        // 图像顶行在 +Y 侧 → 像素 y = (1−vUp)·H
        return PixelHit(u * p.surfaceWidthPx, (1f - vUp) * p.surfaceHeightPx, u, vUp)
    }
}
