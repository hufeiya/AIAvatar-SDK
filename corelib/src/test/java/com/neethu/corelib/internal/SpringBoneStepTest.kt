package com.neethu.corelib.internal

import org.junit.Assert.assertEquals
import org.junit.Test

class SpringBoneStepTest {
    @Test
    fun nominalStepPreservesVrmCoefficients() {
        val seconds = 1f / 120f
        val step = SpringBoneStep(seconds, previousSeconds = null, targetHz = 120f)
        val drag = 0.4f
        val retention = step.retention(drag)

        assertEquals(1f, step.inertiaTimeScale, 1e-6f)
        assertEquals(0.6f, retention, 1e-6f)
        assertEquals(seconds, step.forceSeconds(drag, retention), 1e-6f)
    }

    @Test
    fun shorterStepsKeepTheSameVelocityAfterEqualElapsedTime() {
        val fullSeconds = 1f / 120f
        val drag = 0.4f
        val force = 0.75f

        fun integrate(vararg intervals: Float): Float {
            var previousSeconds = fullSeconds
            var displacement = -0.2f * previousSeconds
            for (seconds in intervals) {
                val step = SpringBoneStep(seconds, previousSeconds, targetHz = 120f)
                val retention = step.retention(drag)
                displacement = displacement * step.inertiaTimeScale * retention +
                    force * step.forceSeconds(drag, retention)
                previousSeconds = seconds
            }
            return displacement / previousSeconds
        }

        val beforeRefreshBoundary = integrate(fullSeconds)
        val afterRefreshBoundary = integrate(fullSeconds * 0.6f, fullSeconds * 0.4f)
        assertEquals(beforeRefreshBoundary, afterRefreshBoundary, 1e-6f)
    }

    @Test
    fun dragExtremesRemainFiniteAtHighRefreshRate() {
        val seconds = 1f / 240f
        val step = SpringBoneStep(seconds, previousSeconds = null, targetHz = 120f)

        assertEquals(1f, step.retention(0f), 0f)
        assertEquals(seconds / 2f, step.forceSeconds(0f, step.retention(0f)), 1e-6f)
        assertEquals(0f, step.retention(1f), 0f)
        assertEquals(seconds, step.forceSeconds(1f, step.retention(1f)), 1e-6f)
    }
}
