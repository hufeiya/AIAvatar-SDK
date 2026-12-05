package com.neethu.corelib.internal

import kotlin.math.pow

/** Time factors for a variable-length Verlet substep. */
internal class SpringBoneStep(
    private val seconds: Float,
    previousSeconds: Float?,
    targetHz: Float,
) {
    private val referenceSteps = seconds * targetHz

    // Verlet stores the previous displacement. Convert it to the new step duration.
    val inertiaTimeScale = seconds / (previousSeconds ?: seconds)

    /** [drag] is the fraction of velocity lost in one nominal substep. */
    fun retention(drag: Float): Float = (1f - drag).pow(referenceSteps)

    /** Keep the same steady velocity under a constant force at different step sizes. */
    fun forceSeconds(drag: Float, retention: Float): Float {
        if (drag < 1e-5f) return seconds * referenceSteps
        return seconds * (1f - retention) / drag
    }
}
