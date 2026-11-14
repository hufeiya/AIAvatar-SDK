package com.neethu.avatarcompanion.usecase

import android.content.SharedPreferences
import com.neethu.avatarcompanion.liveness.MotionSettings
import com.neethu.avatarcompanion.liveness.loadMotionSettings
import com.neethu.avatarcompanion.liveness.saveMotionSettings
import com.neethu.orchestrator.session.AvatarSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 改拟人感设置用例(计划 §4.3 `UpdateLiveness`;自 :app DemoUiState
 * .updateMotionSettings 状态机剥出):持久化(demo_settings 的 motion_* 七键,
 * 键名/默认值不变)+ 状态流 + 会话实时应用。UI 只发意图([update])并观察
 * [settingsFlow];被 XR 相机/注视驱动覆盖的参数(视线等)由宿主标注不支持
 * 或修复,不在本用例层(计划 §3 拟人感行)。
 *
 * 会话侧落点是 [AvatarSession.applyLivenessSettings](正本 avatar-orchestrator
 * session):全部实时生效、不重建会话;会话(重)建后由宿主重放([applyTo]),
 * 使设置跨会话存续。
 */
class UpdateLiveness(
    private val prefs: SharedPreferences,
) {

    private val _settings = MutableStateFlow(loadMotionSettings(prefs))

    /** 当前拟人感设置的状态流(持久化初值;UI 观察重组)。 */
    val settingsFlow: StateFlow<MotionSettings> = _settings.asStateFlow()

    /** 当前拟人感设置快照。 */
    val settings: MotionSettings get() = _settings.value

    /** 更新拟人感设置并持久化(实时生效由宿主跟进 [applyTo])。 */
    fun update(m: MotionSettings) {
        _settings.value = m
        saveMotionSettings(prefs, m)
    }

    /** 把当前设置应用到会话(设置变化与会话重建后各调一次)。 */
    fun applyTo(session: AvatarSession?) {
        val m = _settings.value
        session?.applyLivenessSettings(
            breathEnabled = m.breathEnabled,
            breathAmplitude = m.breathAmplitude,
            breathRateBpm = m.breathRateBpm,
            saccadeEnabled = m.saccadeEnabled,
            saccadeJitter = m.saccadeJitter,
            blinkEnabled = m.blinkEnabled,
            blinkIntervalS = m.blinkIntervalS,
        )
    }
}
