package com.neethu.corelib.xr

/**
 * XR 立体渲染的单帧输入（docs/xr-openxr-feasibility.md §3.1/§3.2）。由 XR 宿主
 * （:avatar-xr 的 OpenXrHost）从 xrLocateViews/acquire 结果打包，经主线程投递给
 * [XrStereoRenderer.renderFrame]。corelib 不依赖 OpenXR：字段是纯 float/int。
 *
 * @param frameIndex       XR 循环累计帧号（仅用于日志/数值断言节流）
 * @param frameTimeNanos   帧时间基（主线程时钟，喂 tick 的 frameTimeNanos 槽）
 * @param leftPose         左眼位姿 [x,y,z,qx,qy,qz,qw]，world 空间米制（STAGE，
 *                         地面 y=0）
 * @param rightPose        右眼位姿，同上
 * @param fovs             两眼 FOV [L.aL, L.aR, L.aD, L.aU, R.aL, R.aR, R.aD, R.aU]（弧度，
 *                         OpenXR 约定左右角一负一正、上下角一正一负）
 * @param leftImageIndex   左眼本帧 acquire 到的 swapchain 图像索引
 * @param rightImageIndex  右眼本帧 acquire 到的 swapchain 图像索引
 */
class XrStereoFrame(
    val frameIndex: Long,
    val frameTimeNanos: Long,
    val leftPose: FloatArray,
    val rightPose: FloatArray,
    val fovs: FloatArray,
    val leftImageIndex: Int,
    val rightImageIndex: Int,
) {
    init {
        require(leftPose.size >= 7) { "leftPose 需 7 位 [x,y,z,qx,qy,qz,qw]" }
        require(rightPose.size >= 7) { "rightPose 需 7 位" }
        require(fovs.size >= 8) { "fovs 需 8 位 [L4|R4]" }
    }
}

/**
 * [XrStereoRenderer.renderFrame] 的分段耗时（ns）。段定义对齐 §7 G5：
 * - [tickNs]       帧模拟槽（S0.2 空槽；S0.3 接 SoulLinkRenderer.tick）
 * - [cameraNs]     两眼映射+投影+位姿写入
 * - [cpuNs]        Filament CPU：beginFrame → render(左) → render(右) → endFrame
 * - [gpuNs]        flushAndWait（GPU 完成等待，S0 同步等级 ①）
 */
class XrRenderTimings(
    val tickNs: Long,
    val cameraNs: Long,
    val cpuNs: Long,
    val gpuNs: Long,
    /** 双眼本帧内容已绘制且 GPU 已完成；false 时宿主不得提交投影层。 */
    val rendered: Boolean = false,
) {
    fun describe(): String =
        "tick=%.2f cam=%.2f cpu=%.2f gpu=%.2f ms".format(
            tickNs / 1e6, cameraNs / 1e6, cpuNs / 1e6, gpuNs / 1e6,
        )
}
