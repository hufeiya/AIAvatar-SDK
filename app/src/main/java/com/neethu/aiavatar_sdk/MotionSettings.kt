package com.neethu.aiavatar_sdk

import android.content.SharedPreferences

/**
 * 拟人感设置正本已迁 :avatar-companion(docs/xr-app-feature-port-plan.md §4.3,
 * com.neethu.avatarcompanion.liveness.MotionSettings;UpdateLiveness 用例同在
 * 共享层):demo_settings 的 motion_* 七键名与默认值不变,变更经
 * [com.neethu.orchestrator.session.AvatarSession.applyLivenessSettings] 实时
 * 生效,不重建会话;会话(重)建后重放(共享层 UpdateLiveness.applyTo)。
 */
typealias MotionSettings = com.neethu.avatarcompanion.liveness.MotionSettings

fun SharedPreferences.loadMotionSettings(): MotionSettings =
    com.neethu.avatarcompanion.liveness.loadMotionSettings(this)

fun SharedPreferences.saveMotionSettings(m: MotionSettings) {
    com.neethu.avatarcompanion.liveness.saveMotionSettings(this, m)
}
