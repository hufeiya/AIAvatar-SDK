package com.neethu.avatarxr

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class FrameRenderHandoffTest {
    @Test fun cancelledQueuedFrameCannotRender() {
        val handoff = FrameRenderHandoff<Int>()
        assertTrue(handoff.cancelIfQueued())
        assertTrue(handoff.await(100))
        assertFalse(handoff.tryStart())
        assertNull(handoff.result)
    }

    @Test fun startedFrameCannotBeCancelledBeforeCompletion() {
        val handoff = FrameRenderHandoff<Int>()
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val renderThread = thread {
            assertTrue(handoff.tryStart())
            started.countDown()
            assertTrue(finish.await(1, TimeUnit.SECONDS))
            handoff.complete(42)
        }
        assertTrue(started.await(1, TimeUnit.SECONDS))
        assertFalse(handoff.cancelIfQueued())
        assertFalse(handoff.await(20))
        finish.countDown()
        assertTrue(handoff.await(1000))
        renderThread.join()
        assertEquals(42, handoff.result)
    }
}
