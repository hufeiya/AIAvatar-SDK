package com.neethu.avatarcompanion.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 语音输入配置编解码（键 ai_asr_model/ai_asr_engine/ai_voice_auto_send/
 * ai_voice_free_talk）：默认值与往返锁定；ASR 引擎在当前设备的可用性由
 * [AsrCapability] 宿主实现裁决，编码层只存偏好。
 */
class VoicePrefsCodecTest {

    @Test
    fun `fresh prefs default to cloud engine auto send and push-to-talk`() {
        val p = loadVoicePrefs(InMemorySharedPreferences())
        assertEquals("", p.asrModel)
        assertEquals(AsrEngine.CLOUD, p.asrEngine)
        assertTrue(p.autoSend)
        assertFalse(p.freeTalk)
    }

    @Test
    fun `save then load round-trips`() {
        val sp = InMemorySharedPreferences()
        val p = VoicePrefs(
            asrModel = " FunAudioLLM/SenseVoiceSmall ",
            asrEngine = AsrEngine.SYSTEM,
            autoSend = false,
            freeTalk = true,
        )
        saveVoicePrefs(sp, p)
        assertEquals("FunAudioLLM/SenseVoiceSmall", sp.map["ai_asr_model"])
        assertEquals("SYSTEM", sp.map["ai_asr_engine"])
        assertEquals(false, sp.map["ai_voice_auto_send"])
        assertEquals(true, sp.map["ai_voice_free_talk"])
        assertEquals(p.copy(asrModel = "FunAudioLLM/SenseVoiceSmall"), loadVoicePrefs(sp))
    }

    @Test
    fun `invalid engine name falls back to cloud`() {
        val sp = InMemorySharedPreferences().apply { map["ai_asr_engine"] = "NOPE" }
        assertEquals(AsrEngine.CLOUD, loadVoicePrefs(sp).asrEngine)
    }

    @Test
    fun `stored engine name is observable for hosts that force cloud`() {
        // XR 宿主无视偏好强制云端链路，但观测存储原值（XrAiPrefs.storedAsrEngineName）
        val sp = InMemorySharedPreferences()
        saveVoicePrefs(sp, VoicePrefs(asrEngine = AsrEngine.SYSTEM))
        assertEquals("SYSTEM", sp.map["ai_asr_engine"])
    }
}
