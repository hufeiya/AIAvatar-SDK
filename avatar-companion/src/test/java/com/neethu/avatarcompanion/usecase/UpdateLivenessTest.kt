package com.neethu.avatarcompanion.usecase

import com.neethu.avatarcompanion.ai.InMemorySharedPreferences
import com.neethu.avatarcompanion.liveness.MotionSettings
import com.neethu.avatarcompanion.liveness.loadMotionSettings
import com.neethu.avatarcompanion.session.NoopTts
import com.neethu.avatarcompanion.session.headlessSession
import com.neethu.corelib.AvatarActor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * UpdateLiveness 用例(docs/xr-app-feature-port-plan.md §4.3):持久化键名/默认值
 * 与会话实时应用(applyLivenessSettings)的映射正本。控制器用动态代理录制
 * 呼吸三参数(眨眼/视线走 FaceDriver,headless 会话不装配,由 orchestrator
 * 会话测试覆盖)。
 */
class UpdateLivenessTest {

    /** AvatarActor 录制代理:记录方法名+首个参数;其余全部 no-op。 */
    private fun recordingActor(log: MutableList<Pair<String, Any?>>): AvatarActor =
        Proxy.newProxyInstance(
            AvatarActor::class.java.classLoader,
            arrayOf(AvatarActor::class.java),
        ) { _, method, args ->
            log += method.name to (args?.firstOrNull() ?: Unit)
            when (method.returnType) {
                Boolean::class.java -> false
                Int::class.java -> 0
                Long::class.java -> 0L
                Float::class.java -> 0f
                else -> null
            }
        } as AvatarActor

    @Test
    fun `update persists with the contract keys and defaults`() {
        val prefs = InMemorySharedPreferences()
        val useCase = UpdateLiveness(prefs)

        // 默认值(与原 :app MotionSettings 逐位一致)
        assertEquals(MotionSettings(), useCase.settings)

        useCase.update(
            MotionSettings(
                breathEnabled = false,
                breathAmplitude = 1.5f,
                breathRateBpm = 12f,
                saccadeEnabled = false,
                saccadeJitter = 0.2f,
                blinkEnabled = false,
                blinkIntervalS = 5f,
            ),
        )

        // 键名契约:round-trip 后逐字段一致
        val reloaded = UpdateLiveness(prefs)
        assertEquals(useCase.settings, reloaded.settings)
        assertEquals(false, prefs.map["motion_breath_enabled"])
        assertEquals(1.5f, prefs.map["motion_breath_amplitude"])
        assertEquals(12f, prefs.map["motion_breath_rate_bpm"])
        assertEquals(false, prefs.map["motion_saccade_enabled"])
        assertEquals(0.2f, prefs.map["motion_saccade_jitter"])
        assertEquals(false, prefs.map["motion_blink_enabled"])
        assertEquals(5f, prefs.map["motion_blink_interval_s"])
    }

    @Test
    fun `applyTo forwards all seven parameters to the session`() {
        val prefs = InMemorySharedPreferences()
        prefs.map["motion_breath_enabled"] = false
        prefs.map["motion_breath_amplitude"] = 1.25f
        prefs.map["motion_breath_rate_bpm"] = 10f
        val log = mutableListOf<Pair<String, Any?>>()
        val session = headlessSessionWithController(
            CoroutineScope(UnconfinedTestDispatcher()),
            recordingActor(log),
        )

        UpdateLiveness(prefs).applyTo(session)

        // 会话侧落点 = AvatarSession.applyLivenessSettings(正本):呼吸三参数直达控制器
        assertEquals(false, log.first { it.first == "setBreathEnabled" }.second)
        assertEquals(1.25f, log.first { it.first == "setBreathAmplitudeScale" }.second)
        assertEquals(10f, log.first { it.first == "setBreathRateBpm" }.second)
    }

    @Test
    fun `applyTo without a session is a safe no-op`() {
        val prefs = InMemorySharedPreferences()
        val useCase = UpdateLiveness(prefs)
        useCase.update(MotionSettings(breathRateBpm = 22f))

        useCase.applyTo(null) // 无会话(未配置/装配中)不崩

        assertTrue(loadMotionSettings(prefs).breathRateBpm == 22f)
    }

    private fun headlessSessionWithController(scope: CoroutineScope, controller: AvatarActor) =
        com.neethu.orchestrator.session.AvatarSession(
            scope = scope,
            llm = null,
            tts = NoopTts(),
            controller = controller,
            lipSyncProcessor = null,
        )
}
