package com.neethu.avatarxr

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Ownership of one acquired XR image set while its render callback crosses threads.
 * Cancellation is safe only before rendering starts. Once started, the XR thread must
 * wait for completion (including GPU work) before releasing the images.
 */
internal class FrameRenderHandoff<T> {
    private enum class State { QUEUED, RENDERING, COMPLETE, CANCELLED }

    private val state = AtomicReference(State.QUEUED)
    private val finished = CountDownLatch(1)
    @Volatile private var completedResult: T? = null

    fun tryStart(): Boolean = state.compareAndSet(State.QUEUED, State.RENDERING)

    fun complete(result: T) {
        check(state.get() == State.RENDERING) { "Only a running render can complete" }
        completedResult = result
        state.set(State.COMPLETE)
        finished.countDown()
    }

    fun cancelIfQueued(): Boolean {
        if (!state.compareAndSet(State.QUEUED, State.CANCELLED)) return false
        finished.countDown()
        return true
    }

    fun await(timeoutMs: Long): Boolean = finished.await(timeoutMs, TimeUnit.MILLISECONDS)

    val result: T?
        get() = if (state.get() == State.COMPLETE) completedResult else null
}
