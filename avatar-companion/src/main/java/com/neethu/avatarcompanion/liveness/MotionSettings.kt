package com.neethu.avatarcompanion.liveness

import android.content.SharedPreferences

/**
 * 拟人感设置(呼吸/视线微动/眨眼的开关与参数;自 :app MotionSettings.kt 迁入,
 * docs/xr-app-feature-port-plan.md §4「拟人设置」):持久化键名与默认值不变
 * (demo_settings 的 `motion_breath_*` / `motion_saccade_*` / `motion_blink_*`)。
 * 变更经 AvatarSession.applyLivenessSettings 实时生效,不重建会话;会话(重)建
 * 后由调用方重放([UpdateLiveness.applyTo]),使设置跨会话存续。
 *
 * XR 侧现状没有这组键的持久化(阶段 4「接实时设置」时经 [UpdateLiveness]
 * 从共享层新接),app 端以同名 typealias/包装保持调用点不变。
 */
data class MotionSettings(
    /** 呼吸开关：胸肩起伏。 */
    val breathEnabled: Boolean = true,
    /** 呼吸幅度倍率（1 = 设计幅度，0~2）。 */
    val breathAmplitude: Float = 1.0f,
    /** 呼吸频率（次/分，8~30）。 */
    val breathRateBpm: Float = 15.0f,
    /** 视线微动（saccade）开关：注视点自然游移。 */
    val saccadeEnabled: Boolean = true,
    /** 视线抖动幅度（世界单位，0~0.25）。 */
    val saccadeJitter: Float = 0.08f,
    /** 眨眼开关。 */
    val blinkEnabled: Boolean = true,
    /** 眨眼平均间隔（秒，1~8）。 */
    val blinkIntervalS: Float = 3.5f,
)

private const val KEY_MOTION_BREATH_ENABLED = "motion_breath_enabled"
private const val KEY_MOTION_BREATH_AMPLITUDE = "motion_breath_amplitude"
private const val KEY_MOTION_BREATH_RATE = "motion_breath_rate_bpm"
private const val KEY_MOTION_SACCADE_ENABLED = "motion_saccade_enabled"
private const val KEY_MOTION_SACCADE_JITTER = "motion_saccade_jitter"
private const val KEY_MOTION_BLINK_ENABLED = "motion_blink_enabled"
private const val KEY_MOTION_BLINK_INTERVAL = "motion_blink_interval_s"

/** 读拟人感设置(键名/默认值正本;宿主保持扩展函数包装原名)。 */
fun loadMotionSettings(sp: SharedPreferences): MotionSettings = MotionSettings(
    breathEnabled = sp.getBoolean(KEY_MOTION_BREATH_ENABLED, true),
    breathAmplitude = sp.getFloat(KEY_MOTION_BREATH_AMPLITUDE, 1.0f),
    breathRateBpm = sp.getFloat(KEY_MOTION_BREATH_RATE, 15.0f),
    saccadeEnabled = sp.getBoolean(KEY_MOTION_SACCADE_ENABLED, true),
    saccadeJitter = sp.getFloat(KEY_MOTION_SACCADE_JITTER, 0.08f),
    blinkEnabled = sp.getBoolean(KEY_MOTION_BLINK_ENABLED, true),
    blinkIntervalS = sp.getFloat(KEY_MOTION_BLINK_INTERVAL, 3.5f),
)

/** 写拟人感设置(与 [loadMotionSettings] 同键集)。 */
fun saveMotionSettings(sp: SharedPreferences, m: MotionSettings) {
    sp.edit()
        .putBoolean(KEY_MOTION_BREATH_ENABLED, m.breathEnabled)
        .putFloat(KEY_MOTION_BREATH_AMPLITUDE, m.breathAmplitude)
        .putFloat(KEY_MOTION_BREATH_RATE, m.breathRateBpm)
        .putBoolean(KEY_MOTION_SACCADE_ENABLED, m.saccadeEnabled)
        .putFloat(KEY_MOTION_SACCADE_JITTER, m.saccadeJitter)
        .putBoolean(KEY_MOTION_BLINK_ENABLED, m.blinkEnabled)
        .putFloat(KEY_MOTION_BLINK_INTERVAL, m.blinkIntervalS)
        .apply()
}
