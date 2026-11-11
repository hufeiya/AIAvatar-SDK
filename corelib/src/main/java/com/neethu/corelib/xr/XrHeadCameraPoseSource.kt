package com.neethu.corelib.xr

import com.neethu.corelib.internal.CameraPoseSource
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * XR 模式的 [CameraPoseSource]（docs/xr-openxr-feasibility.md §4.2 C4、§5「对视」
 * 行）：从 [XrStereoFrame] 双眼位姿合成**头部位姿**（双眼中点 + 朝向 nlerp，
 * STAGE 米制），经 [XrWorldMapping] 映射到世界单位——对视链路
 * （cameraLookAt → FaceDriver `GazeMode.CAMERA` 取 eye）自然看向用户眼睛；
 * 手柄相对方向 = 头部朝向相对（方案 §5「摇杆」行）。
 *
 * 停用面（方案 §5「停用项」行，绝不崩）：
 * - [projectToScreen] 恒 null（调用方隐藏气泡——头显无 2D 屏幕投影）;
 * - [applyDepthOfFieldFocus] no-op（路线 A 关后处理，DOF 本就不生效）;
 * - [cinematicShotsEnabled] false（setCameraShot* 停用为 no-op）;
 * - [cameraExposure] 返回双眼相机的同一曝光常量（§3.4 曝光同步，
 *   XrStereoRenderer.EXPOSURE_*，与 ModelViewer 默认同值）。
 *
 * 「用户在哪」数据源（XrAvatarMount 契约 A 的 reanchorToHead/comeToUser/
 * walkToStage turnToUser 反解）：[headStagePose]（STAGE 米制原始值）与
 * [headWorldPosition]（映射后世界单位）。
 *
 * 线程语义：[updateFromFrame] 在 XrStereoRenderer.renderFrame 开头（主线程、
 * tick 槽之前）调用；全部读方（tick/lookAt 消费链/FaceDriver）同在主线程——
 * 状态为普通字段（无跨线程共享）。首帧之前 lookAt 回落确定性默认位姿
 * （放置点系用户侧 eye 高度、看向世界原点），FaceDriver 不会拿到野值。
 */
internal class XrHeadCameraPoseSource(
    /** STAGE 米制 → 世界单位映射（活引用：reanchor 后下一次读即用新放置点）。 */
    private val mapping: XrWorldMapping,
) : CameraPoseSource {

    // ── 最新头部位姿（STAGE 米制；主线程状态）───────────────────────────
    private var headX = 0f
    private var headY = DEFAULT_EYE_HEIGHT_METERS
    private var headZ = 0f
    private var headQx = 0f
    private var headQy = 0f
    private var headQz = 0f
    private var headQw = 1f
    private var hasPose = false

    // GAZE 状态打点(2026-11-11 PICO 冒烟 R1:对视 FAIL 且全日志无 gaze 行,按
    // 冒烟线索③先加每秒 1 条状态日志再判)——本行只回答「C4 帧槽是否活着、
    // 喂进来的头部位姿是什么」;对视链的消费者是 orchestrator FaceDriver
    // (GazeMode.CAMERA 取 lookAt 的 eye),其是否存在由 AvatarSession 的
    // controller 非 null 闸决定(XR 现状 controller=null → faceDriver=null →
    // 本源喂得再准也不会驱动视线),状态在宿主 XrBrainHost 装配日志可见。
    private var feedFrames = 0L
    private var lastGazeLogNanos = 0L

    /** lookAt 的注视前瞻（米，世界单位换算后加在眼位上）。 */
    private val lookAheadWorldUnits by lazy { mapping.metersToWorldUnits(LOOK_AHEAD_METERS) }

    // 复用缓冲（帧循环零分配）
    private val mappedPos = FloatArray(3)
    private val mappedQuat = FloatArray(4)

    /**
     * 每帧喂入（XrStereoRenderer.renderFrame 开头、tick 槽之前，主线程）：
     * 双眼位姿 → 头部位姿。位置取双眼中点（瞳距中点）；朝向取两眼四元数
     * nlerp（左右眼朝向仅差亚度级，半球对齐防 sign 翻转；退化回落左眼）。
     */
    fun updateFromFrame(frame: XrStereoFrame) {
        val l = frame.leftPose
        val r = frame.rightPose
        headX = (l[0] + r[0]) * 0.5f
        headY = (l[1] + r[1]) * 0.5f
        headZ = (l[2] + r[2]) * 0.5f
        val dot = l[3] * r[3] + l[4] * r[4] + l[5] * r[5] + l[6] * r[6]
        val sign = if (dot < 0f) -1f else 1f
        var qx = (l[3] + sign * r[3]) * 0.5f
        var qy = (l[4] + sign * r[4]) * 0.5f
        var qz = (l[5] + sign * r[5]) * 0.5f
        var qw = (l[6] + sign * r[6]) * 0.5f
        val len = sqrt(qx * qx + qy * qy + qz * qz + qw * qw)
        if (len > 1e-6f) {
            qx /= len; qy /= len; qz /= len; qw /= len
        } else {
            // 退化（两眼反向对消，正常位姿不会出现）：回落左眼
            qx = l[3]; qy = l[4]; qz = l[5]; qw = l[6]
        }
        headQx = qx; headQy = qy; headQz = qz; headQw = qw
        hasPose = true

        // 每秒 1 条(主线程,STAGE 米制):已喂帧数持续增长 = 帧槽活着;位姿随
        // 用户头部移动 = 数据是真的。对视无效时结合宿主 faceDriver 状态判层。
        feedFrames++
        val nowNanos = System.nanoTime()
        if (nowNanos - lastGazeLogNanos >= 1_000_000_000L) {
            lastGazeLogNanos = nowNanos
            android.util.Log.i(
                "AvatarXR",
                "GAZE: feedFrames=$feedFrames hasPose=$hasPose " +
                    "headStage=(%.2f,%.2f,%.2f)m q=(%.2f,%.2f,%.2f,%.2f)".format(
                        headX, headY, headZ, headQx, headQy, headQz, headQw),
            )
        }
    }

    /**
     * 最新头部位姿（STAGE 米制）写入 [out]（≥7 位 `[x,y,z,qx,qy,qz,qw]`）。
     * 首帧之前 = 确定性默认（放置点系原点、identity 朝向）。reanchorToHead 的
     * yaw 提取与 comeToUser 的视线方向都吃这里。
     */
    fun headStagePose(out: FloatArray) {
        out[0] = headX; out[1] = headY; out[2] = headZ
        out[3] = headQx; out[4] = headQy; out[5] = headQz; out[6] = headQw
    }

    /** 最新头部位置映射到世界单位写入 [out]（≥3 位）；首帧前 = 默认位姿映射。 */
    fun headWorldPosition(out: FloatArray) {
        mapping.mapPoint(headX, headY, headZ, out)
    }

    override fun lookAt(outEye: FloatArray, outTarget: FloatArray, outUp: FloatArray) {
        if (!hasPose) {
            // 首帧前的确定性默认：用户侧 eye 高度、看向世界原点（= 看向虚拟人，
            // FaceDriver 拿 eye 后虚拟人面向用户，与出生点语义一致）
            mapping.mapPoint(0f, DEFAULT_EYE_HEIGHT_METERS, 0f, mappedPos)
            outEye[0] = mappedPos[0]; outEye[1] = mappedPos[1]; outEye[2] = mappedPos[2]
            outTarget[0] = mapping.worldOriginX
            outTarget[1] = mapping.worldFloorY
            outTarget[2] = mapping.worldOriginZ
            outUp[0] = 0f; outUp[1] = 1f; outUp[2] = 0f
            return
        }
        mapping.mapPoint(headX, headY, headZ, mappedPos)
        mapping.mapOrientation(headQx, headQy, headQz, headQw, mappedQuat)
        outEye[0] = mappedPos[0]; outEye[1] = mappedPos[1]; outEye[2] = mappedPos[2]
        // forward = q·(0,0,−1)、up = q·(0,1,0)（世界单位下的头部朝向基向量）
        val qx = mappedQuat[0]; val qy = mappedQuat[1]
        val qz = mappedQuat[2]; val qw = mappedQuat[3]
        val fx = -2f * (qy * qw + qz * qx)
        val fy = 2f * (qx * qw - qy * qz)
        val fz = -1f + 2f * (qx * qx + qy * qy)
        val d = lookAheadWorldUnits
        outTarget[0] = mappedPos[0] + fx * d
        outTarget[1] = mappedPos[1] + fy * d
        outTarget[2] = mappedPos[2] + fz * d
        val ux = 2f * (qx * qy - qz * qw)
        val uy = 1f - 2f * (qz * qz + qx * qx)
        val uz = 2f * (qx * qw + qy * qz)
        outUp[0] = ux; outUp[1] = uy; outUp[2] = uz
    }

    /** XR 停用（方案 §5「停用项」）：头显无 2D 屏幕投影，调用方隐藏。 */
    override fun projectToScreen(x: Float, y: Float, z: Float): FloatArray? = null

    /** XR 停用：路线 A（§3.3）关后处理，DOF 不生效。 */
    override fun applyDepthOfFieldFocus() = Unit

    /** §3.4 曝光同步：与双眼相机同一常量（XrStereoRenderer.initialize 同源）。 */
    override fun cameraExposure(out: FloatArray) {
        out[0] = XrStereoRenderer.EXPOSURE_APERTURE
        out[1] = XrStereoRenderer.EXPOSURE_SHUTTER_SPEED_S
        out[2] = XrStereoRenderer.EXPOSURE_SENSITIVITY_ISO
    }

    /** XR 停用：setCameraShot* no-op（updateCameraShot 同闸不进闭环）。 */
    override val cinematicShotsEnabled: Boolean get() = false

    companion object {
        /** 首帧前默认 eye 高（米；≈ 站姿眼睛高度，仅过渡帧消费）。 */
        const val DEFAULT_EYE_HEIGHT_METERS = 1.6f

        /** 注视点前瞻（米）：target = eye + forward·此值（FaceDriver 只取 eye，
         *  距离只影响拿 target 的消费方的方向灵敏度）。 */
        const val LOOK_AHEAD_METERS = 2f
    }
}
