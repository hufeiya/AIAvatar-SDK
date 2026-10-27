package com.neethu.corelib.camera

import com.neethu.corelib.CameraShot
import com.neethu.corelib.internal.OcclusionMath
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * 相机监督 tick 的三查纯函数层（cinematic-camera-feasibility §5 事件表
 * 「相机监督 tick(0.5s)」行，P1）：①主体出画/裁切（head/feet 世界点投视锥，
 * GroupFrameMath/ShotSolver.visibleFraction 同约定相机平面数学）；②眼→head
 * 视线遮断（Solver 同一套遮挡集+0.06 余量）；③距离越档（> 档位 ×1.6）。
 *
 * 「连续 2 tick 失效才动」的 hysteresis 由 [SupervisionHysteresis] 承担——
 * 判定（本文件，纯几何）与节奏（导播层 0.5s tick + 2-tick 确认）分离，前者
 * 纯 JVM 可测。采样帧 [SupervisionSample] 由渲染层现场收集（骨骼锚/相机
 * lookAt/Solver 遮挡集），本层不碰任何引擎状态。
 *
 * 构图语义注（§5「head+feet 世界点」的落地口径）：CU/MACRO 本来就是裁切构图
 * （脚出画是设计），逐景别查该景别承诺在画的锚点——CU/MACRO/OS 查头/胸带、
 * MS 查头+胸、全身景别（FS/LS/GROUP）查头+脚；FOLLOW 跟拍主体在动、机位
 * 语义是动态收框，只查 SIGHT/DISTANCE 不查出画。
 */
object ShotSupervision {

    /**
     * 0.9m approach guard（原 SoulLinkRenderer cameraApproachGuardMeters 原值
     * 收编，§5 配套小改）：走动中主体逼近静态机位 → 切 FOLLOW。判据/动作归
     * 导播 tick，常数单点在本层。
     */
    const val APPROACH_GUARD_M = 0.9f

    /** 距离越档倍率（§5「> 档位 ×1.6」，与降级拉远同倍率）。 */
    internal const val DISTANCE_FAR_SCALE = 1.6f

    /** 竖直 FOV（与渲染层相机 MANIP_FOV_DEGREES / Solver 可见面积项同值）。 */
    internal const val VFOV_DEGREES = ShotSolver.VISIBLE_VFOV_DEGREES

    /** 视线遮断余量（§4.3，与剖切/Solver 同量）。 */
    internal const val SIGHT_MARGIN_M = ShotSolver.SIGHT_MARGIN_M

    /** 眼位入盒余量（镜像 Solver eyeLegal 的 EYE_BOX_MARGIN_M）。 */
    internal const val EYE_MARGIN_M = 0.15f

    /** 深度 ≤ 此值的采样点视为在背后/贴眼（不可见）。 */
    internal const val MIN_DEPTH_M = 0.05f

    /** 监督采样帧（渲染层现场收集的纯数据快照；世界系，米）。 */
    class SupervisionSample(
        val shot: CameraShot,
        val head: FloatArray,
        val chest: FloatArray,
        /** 脚部世界点（根矩阵平移，站姿即地面点；躺姿作代理点用）。 */
        val feet: FloatArray,
        val eye: FloatArray,
        /** 单位视线向量 eye→target（渲染层 getLookAt 归一）。 */
        val gaze: FloatArray,
        /** 视图宽高比（>1 横屏；≤0.01 按 1 处理）。 */
        val aspect: Float,
        /** 当前档位距离（preset span × span；FOLLOW = 速度档 span × span）。 */
        val tierDistanceMeters: Float,
        /** 主体在动（走动/定姿过渡中）——approach 近距规则的门。 */
        val bodyMoving: Boolean,
        val occluders: List<Aabb> = emptyList(),
        /**
         * 脸锚点（双眼骨中点；无眼骨 null 退化用 head）。CU/MACRO 的出画
         * 判定锚（P1-R1 验收官建议 a：头心不代表「见脸」）。
         */
        val face: FloatArray? = null,
    )

    /** 三查的失效种类（一 tick 可同时命中多类）。 */
    enum class Failure { FRAMING, SIGHT, DISTANCE, EYE_BOXED }

    /**
     * 三查主体：返回本 tick 的失效集合（空集 = 全过）。
     * P1-R1 新增 EYE_BOXED（含 FOLLOW——FOLLOW 不查出画但眼位合法性照查，
     * 堵「相机停在床品 AABB 内、视线从盒内出发穿透判定失明」的盲区）。
     */
    fun evaluate(sample: SupervisionSample): Set<Failure> {
        val failures = LinkedHashSet<Failure>()
        if (sample.shot != CameraShot.FOLLOW) {
            val required = framingPoints(sample)
            if (required.any { !pointInFrustum(it, sample) }) failures.add(Failure.FRAMING)
        }
        if (eyeBoxed(sample)) failures.add(Failure.EYE_BOXED)
        if (sightBlocked(sample)) failures.add(Failure.SIGHT)
        if (dist3(sample.eye, sample.head) > sample.tierDistanceMeters * DISTANCE_FAR_SCALE) {
            failures.add(Failure.DISTANCE)
        }
        return failures
    }

    /**
     * 该景别承诺在画的锚点集（类注构图语义）。CU/MACRO 有脸锚点时升级为
     * 「脸在画」（头心不代表见脸）；返回空表 = 不查出画（FOLLOW）。
     */
    fun framingPoints(sample: SupervisionSample): List<FloatArray> = when (sample.shot) {
        CameraShot.CLOSE_UP, CameraShot.MACRO ->
            listOf(sample.head) + listOfNotNull(sample.face)
        CameraShot.OVER_SHOULDER, CameraShot.MEDIUM_SHOT ->
            listOf(sample.head, sample.chest)
        CameraShot.FULL_SHOT, CameraShot.LONG_SHOT, CameraShot.GROUP_SHOT ->
            listOf(sample.head, sample.feet)
        CameraShot.FOLLOW -> emptyList()
    }

    /** 眼位是否落入遮挡体膨胀盒（0.15，Solver eyeLegal 同余量）——EYE_BOXED。 */
    private fun eyeBoxed(sample: SupervisionSample): Boolean {
        for (box in sample.occluders) {
            val (min, max) = OcclusionMath.expand(box.min, box.max, EYE_MARGIN_M)
            var inside = true
            for (axis in 0..2) {
                if (sample.eye[axis] < min[axis] || sample.eye[axis] > max[axis]) {
                    inside = false
                    break
                }
            }
            if (inside) return true
        }
        return false
    }

    /**
     * 点是否在当前视锥内（相机平面数学与 GroupFrameMath/visibleFraction 同
     * 约定：right = gaze × 世界up 归一，up = right × gaze；|u| ≤ tan(hHalf)·depth
     * 且 |v| ≤ tan(vHalf)·depth）。深度 ≤0（点在相机背后）= 不在。
     */
    fun pointInFrustum(point: FloatArray, sample: SupervisionSample): Boolean {
        val safeAspect = if (sample.aspect > 0.01f) sample.aspect else 1f
        val vHalf = Math.toRadians((VFOV_DEGREES / 2f).toDouble()).toFloat()
        val tanV = tan(vHalf)
        val tanH = tanV * safeAspect
        val gaze = ShotSolver.normalize(sample.gaze)
        val right = ShotSolver.normalize(
            floatArrayOf(-gaze[2], 0f, gaze[0]),
        )
        val up = floatArrayOf(
            right[1] * gaze[2] - right[2] * gaze[1],
            right[2] * gaze[0] - right[0] * gaze[2],
            right[0] * gaze[1] - right[1] * gaze[0],
        )
        val rel = floatArrayOf(
            point[0] - sample.eye[0],
            point[1] - sample.eye[1],
            point[2] - sample.eye[2],
        )
        val depth = rel[0] * gaze[0] + rel[1] * gaze[1] + rel[2] * gaze[2]
        if (depth <= MIN_DEPTH_M) return false
        val u = rel[0] * right[0] + rel[1] * right[1] + rel[2] * right[2]
        val v = rel[0] * up[0] + rel[1] * up[1] + rel[2] * up[2]
        return abs(u) <= tanH * depth && abs(v) <= tanV * depth
    }

    /** ②眼→head 视线遮断：Solver 同一套遮挡集 + 0.06 膨胀，任一命中即遮断。 */
    private fun sightBlocked(sample: SupervisionSample): Boolean {
        for (box in sample.occluders) {
            val (min, max) = OcclusionMath.expand(box.min, box.max, SIGHT_MARGIN_M)
            if (OcclusionMath.segmentAabbEntryT(sample.eye, sample.head, min, max) != null) {
                return true
            }
        }
        return false
    }

    /** 欧氏距离（app 侧导演也要用，public；corelib 内部测试/判定共用）。 */
    fun dist3(a: FloatArray, b: FloatArray): Float = sqrt(
        (a[0] - b[0]) * (a[0] - b[0]) +
            (a[1] - b[1]) * (a[1] - b[1]) +
            (a[2] - b[2]) * (a[2] - b[2]),
    )
}

/**
 * 监督 hysteresis 状态机（§5「连续 2 tick 失效才动」）：连续失效计数达到
 * [threshold] 才放行一次重取景动作；任一 tick 全过即清零（不是滑动窗口，
 * 是「连续」语义）。纯状态机，JVM 可测。
 */
class SupervisionHysteresis(private val threshold: Int = DEFAULT_THRESHOLD_TICKS) {

    companion object {
        /** §5 原值：连续 2 tick。 */
        const val DEFAULT_THRESHOLD_TICKS = 2
    }

    private var consecutiveFailures = 0

    /** 当前是否处于连续失效中（诊断用）。 */
    val failing: Boolean get() = consecutiveFailures > 0

    /** 当前连续失效 tick 数（诊断/日志用）。 */
    val failureStreak: Int get() = consecutiveFailures

    /**
     * 记一个失效 tick。返回 true = 已连续 [threshold] 次失效，放行动作
     * （调用方动作后应 [onPass] 归零重新计窗）。
     */
    fun onFailure(): Boolean {
        consecutiveFailures++
        return consecutiveFailures >= threshold
    }

    /** 记一个全过 tick：清零。 */
    fun onPass() {
        consecutiveFailures = 0
    }

    /** 显式清零（手动接管/动作执行后/采样不可用期）。 */
    fun reset() {
        consecutiveFailures = 0
    }
}
