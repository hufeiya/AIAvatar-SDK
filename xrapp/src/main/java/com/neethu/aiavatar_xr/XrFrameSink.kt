package com.neethu.aiavatar_xr

import android.util.Log
import com.neethu.avatarxr.OpenXrHost
import com.neethu.corelib.xr.XrAvatarMount
import com.neethu.corelib.xr.XrRenderTimings
import com.neethu.corelib.xr.XrStereoFrame
import com.neethu.corelib.xr.XrStereoRenderer
import com.neethu.corelib.xr.XrWorldMapping

/**
 * 主线程渲染面(§3.2):XrFrame → corelib XrStereoFrame → renderFrame。
 * renderFrame 内部已含 flushAndWait(返回即 GPU 完成),满足 S0 同步等级 ①。
 *
 * 首帧重锚(2026-11-09):STAGE 原点是 guardian 中心而非用户所在位,固定出生点
 * 会落到桌后/家具里。以头部实测位姿把虚拟人生在「用户前方 1.5 m、面向用户」
 * (mapping.reanchorFromHead)。sink 接上时 XR 循环已跑过若干帧(模型加载期
 * frameSink 未接),故用标志位而非 frameIndex 判首帧。
 *
 * 后续「重新放置」改走契约 A 的 [XrAvatarMount.reanchorToHead]
 * (XR_CMD place / 左手握把+扳机组合),本类不再消费 place 标志。
 */
class XrFrameSink(
    private val renderer: XrStereoRenderer,
    private val avatarMount: XrAvatarMount,
    private val mapping: XrWorldMapping,
    /** FRAME-PROBE 采样帧数(0=关,装配期 A/B 旋钮沿用)。 */
    private val probeFrames: Int,
    private val metersPerWorldUnit: Float,
) : OpenXrHost.XrFrameSink {

    private var reanchored = false
    private var renderedOnce = false
    private var probeFrameCount = 0
    private var probeStartNanos = 0L
    private val probeHipsStart = FloatArray(3)
    private var probeTickNs = 0L
    private var probeCpuNs = 0L
    private var probeGpuNs = 0L

    /** 首帧重锚是否已执行(装配日志核对点)。 */
    var firstFrameReanchored: Boolean = false
        private set

    override fun onXrFrame(frame: com.neethu.avatarxr.XrFrame): OpenXrHost.SinkResult {
        // 阶段0 UI 面板 POC:头部位姿快照(左眼位姿近似头部;UiPanel.open 布置用)
        XrHeadPoseCache.update(frame.leftPoses)
        if (!reanchored) {
            reanchored = true
            firstFrameReanchored = true
            reanchorNow(frame.leftPoses)
        }
        val stereo = XrStereoFrame(
            frameIndex = frame.frameIndex,
            frameTimeNanos = System.nanoTime(),  // 主线程时钟基(tick 槽用)
            leftPose = frame.leftPoses,
            rightPose = frame.rightPoses,
            fovs = frame.fovs,
            leftImageIndex = frame.leftImageIndex,
            rightImageIndex = frame.rightImageIndex,
        )
        if (probeFrames > 0 && probeFrameCount == 0) {
            avatarMount.hipsWorldProbe(probeHipsStart)
            probeStartNanos = stereo.frameTimeNanos
        }
        val timings = renderer.renderFrame(stereo)
        if (timings.rendered && !renderedOnce) {
            renderedOnce = true
            Log.i("AvatarXR", "FIRST-FRAME: idlePlaying=${avatarMount.idlePlaying}")
        }
        recordFrameProbe(timings)
        return OpenXrHost.SinkResult(
            tickNs = timings.tickNs,
            cpuNs = timings.cameraNs + timings.cpuNs,
            gpuNs = timings.gpuNs,
            ok = timings.rendered,
            detail = if (timings.rendered) null else "双眼图像未完成渲染，不提交投影层",
        )
    }

    /** 只累计已 acquire、渲染并完成 GPU 同步的帧；不另行生成或写入眼图像。 */
    private fun recordFrameProbe(timings: XrRenderTimings) {
        if (!timings.rendered || probeFrameCount >= probeFrames) return
        probeFrameCount++
        probeTickNs += timings.tickNs
        probeCpuNs += timings.cameraNs + timings.cpuNs
        probeGpuNs += timings.gpuNs
        if (probeFrameCount != probeFrames) return
        val hips = FloatArray(3)
        avatarMount.hipsWorldProbe(hips)
        val dx = hips[0] - probeHipsStart[0]
        val dy = hips[1] - probeHipsStart[1]
        val dz = hips[2] - probeHipsStart[2]
        val distanceMeters = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz) * metersPerWorldUnit
        Log.i("AvatarXR", (
            "FRAME-PROBE: liveFrames=%d elapsed=%.2fs idlePlaying=%s " +
                "hipsΔ=(%.4f,%.4f,%.4f)u(=%.4fm) " +
                "avg tick=%.2fms cpu=%.2fms gpu=%.2fms"
            ).format(
                probeFrameCount, (System.nanoTime() - probeStartNanos) / 1e9,
                avatarMount.idlePlaying, dx, dy, dz, distanceMeters,
                probeTickNs / probeFrameCount / 1e6,
                probeCpuNs / probeFrameCount / 1e6,
                probeGpuNs / probeFrameCount / 1e6))
    }

    /** 用当前左眼位姿重锚(首帧自动一次;之后的放置走契约 A reanchorToHead)。 */
    private fun reanchorNow(lp: FloatArray) {
        val qx = lp[3]; val qy = lp[4]; val qz = lp[5]; val qw = lp[6]
        val yaw = Math.atan2(
            2.0 * (qw * qy + qx * qz), 1.0 - 2.0 * (qy * qy + qz * qz))
        mapping.reanchorFromHead(lp[0], lp[2], yaw.toFloat())
        Log.i("AvatarXR", String.format(
            "REANCHOR: head=(%.3f,%.3f)m yaw=%.1f° -> a=(%.3f,%.3f)m θ=%.1f°",
            lp[0], lp[2], Math.toDegrees(yaw),
            mapping.placementMetersX, mapping.placementMetersZ,
            Math.toDegrees(mapping.placementYawRadians.toDouble())))
    }

    override fun destroy() {
        // §10 #9 Filament 半场:RT/导入纹理/View 先于 XR 侧 xrDestroySwapchain
        renderer.destroy()
    }
}
