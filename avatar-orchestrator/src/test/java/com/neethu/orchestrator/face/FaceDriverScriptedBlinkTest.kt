package com.neethu.orchestrator.face

import com.neethu.aiadapter.api.EmotionCue
import com.neethu.corelib.AvatarActor
import com.neethu.corelib.AvatarController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FaceDriverScriptedBlinkTest {
    @Test
    fun `scripted eye steps suppress previous emotion and restore both eyelids`() {
        val dispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            val actor = RecordingActor()
            val face = FaceDriver(actor, CoroutineScope(dispatcher)) {
                listOf("blink", "blinkLeft", "blinkRight", "eyeblinkleft", "eyeblinkright", "eyesquintleft")
            }
            face.refreshExpressions()
            face.setGazeMode(GazeMode.NONE)
            face.applyEmotion(EmotionCue("think", 1f), EmotionBlender.HOLD_NO_RESET)
            face.tick(0.5f)
            assertTrue(actor.weights.getValue("eyesquintleft") > 0f)

            assertTrue(face.setScriptedBlink(left = 0f, right = 1f))
            face.tick(0.5f)
            assertEquals(0f, actor.weights.getValue("eyesquintleft"))
            assertEquals(1f, actor.weights.getValue("eyeblinkright"))
            assertFalse(actor.weights.containsKey("blinkRight"))

            assertTrue(face.setScriptedBlink(left = 1f, right = 0f))
            face.tick(0.5f)
            assertEquals(1f, actor.weights.getValue("eyeblinkleft"))
            assertEquals(0f, actor.weights.getValue("eyeblinkright"))

            face.clearScriptedBlink()
            assertEquals(0f, actor.weights.getValue("eyeblinkleft"))
            face.tick(0.1f)
            assertTrue(actor.weights.getValue("eyesquintleft") > 0f)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `legacy models fall back to side presets or a symmetric blink`() {
        val actor = RecordingActor()
        var available = listOf("blink", "blinkLeft", "blinkRight")
        val face = FaceDriver(actor, CoroutineScope(UnconfinedTestDispatcher())) { available }
        face.refreshExpressions()

        assertTrue(face.setScriptedBlink(left = 0f, right = 0.65f))
        assertEquals(mapOf("blinkRight" to 0.65f), actor.weights)
        available = listOf("blink")
        face.refreshExpressions()
        assertFalse(face.setScriptedBlink(left = 0f, right = 1f))
        assertFalse(actor.weights.containsKey("blink"))

        assertTrue(face.setScriptedBlink(left = 1f, right = 1f))
        assertEquals(1f, actor.weights.getValue("blink"))
        face.clearScriptedBlink()
        assertEquals(0f, actor.weights.getValue("blink"))
    }

    private class RecordingActor : AvatarActor by AvatarController() {
        val weights = mutableMapOf<String, Float>()

        override fun setExpression(name: String, weight: Float) {
            weights[name] = weight
        }
    }
}
