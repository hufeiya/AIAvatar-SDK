package com.neethu.orchestrator.audio

import kotlin.math.cos
import kotlin.math.sin

/**
 * 空间音频 v1 的纯数学核（docs/xr-openxr-feasibility.md §5「空间音频 v1」行、
 * §8 SpatialPanTest）：
 *
 * - **等功率声像**：方位角 → 左右增益（L=cos θ、R=sin θ，θ=(p+1)·π/4），
 *   声像扫动时总功率 L²+R² 恒为 1——居中 −3 dB/声道，±90° 硬左/右；
 * - **距离衰减**：最小距离 [MIN_DISTANCE_METERS]（§5「最小距离 0.5 m」），
 *   d > 0.5 m 按 0.5/d 反比衰减，d ≤ 0.5 m（含 ≤0/非有限，近场退化）不衰减。
 *
 * 方位角约定（[Pose.azimuthDegrees]）：**用户头系**水平方位，0 = 正前方、
 * 正值 = 用户右侧、负值 = 用户左侧、±180° = 正后方，单位度。后向方位经
 * sin 折回（|az|>90° 后声像往回收）——立体声对只有前半平面是真声道，
 * 正后方折回居中（±180° → p=0 → 与正前同声像），这是 v1 立体声对的
 * 定义性近似（HRTF 在 P2，方案 §6 P2 表）。
 *
 * 姿态快照 [Pose] 不可变：主线程 tick 每次构造新实例经 `@Volatile` 引用
 * 发布（见 [AudioTrackPlaybackQueue.spatialPose]），播放写线程整读整用，
 * 无撕裂字段的可能。
 *
 * 纯 JVM：不依赖任何 Android 类；[gains] 写调用方数组，写循环内零分配。
 */
object SpatialPan {

    /** 距离衰减最小距离（米，§5 原文「最小距离 0.5 m」）：之内不衰减。 */
    const val MIN_DISTANCE_METERS = 0.5f

    /**
     * 「虚拟人头相对用户头」的方位/距离快照（主线程 tick 产，写线程每块读）。
     *
     * @param azimuthDegrees 用户头系水平方位角（度）：0=正前，+右 −左，±180=正后。
     * @param distanceMeters 用户头 ↔ 虚拟人头的水平距离（米）。
     */
    data class Pose(
        val azimuthDegrees: Float,
        val distanceMeters: Float,
    ) {
        companion object {
            /** 居中不衰减（未喂方位前的安全缺省；与「正前方 1.5 m」出生位同构）。 */
            val CENTER = Pose(0f, 1.5f)
        }
    }

    /**
     * 由 [pose] 算左右声道增益写入 [out]（至少 2 位：out[0]=L、out[1]=R）。
     *
     * 增益保证 ∈ [0, 1]（等功率分量 ≤1 × 距离衰减 ≤1），写循环里直接乘
     * 16-bit PCM 不会溢出（−32768×1.0 仍是 Short.MIN）。
     */
    fun gains(pose: Pose, out: FloatArray) {
        gains(pose.azimuthDegrees, pose.distanceMeters, out)
    }

    /** [gains(Pose, FloatArray)] 的展开形（测试直呼方便）。 */
    fun gains(azimuthDegrees: Float, distanceMeters: Float, out: FloatArray) {
        // ── 方位 → 等功率声像 ──────────────────────────────────────────────
        // p = sin(方位角)：±90° → ±1（硬左/右），0/±180° → 0（居中）。
        // sin 在 ±180° 的浮点残差 ~1e-16，肉眼/听感均为居中，不另做钳制。
        val az = if (azimuthDegrees.isFinite()) azimuthDegrees else 0f
        val p = sin(Math.toRadians(az.toDouble())).toFloat()
        val theta = (p + 1.0) * (Math.PI / 4.0)
        val panL = cos(theta).toFloat()
        val panR = sin(theta).toFloat()

        // ── 距离衰减：min(1, MIN_DISTANCE/d)；d ≤ MIN（含 ≤0/非有限）= 1 ──
        val att = if (distanceMeters.isFinite() && distanceMeters > MIN_DISTANCE_METERS) {
            MIN_DISTANCE_METERS / distanceMeters
        } else {
            1f
        }

        out[0] = panL * att
        out[1] = panR * att
    }
}
