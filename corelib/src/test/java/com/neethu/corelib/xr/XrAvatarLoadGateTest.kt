package com.neethu.corelib.xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * 加载互斥门锁(XrAvatarMount.loadAvatarFromAssetsAsync 的状态基座,S0 遗留
 * 13/19 加载后台化):同一挂载同一时刻只允许一个加载任务,赢家唯一、收尾
 * 恰一次、失败路径也重开门。纯 JVM。
 */
class XrAvatarLoadGateTest {

    @Test fun beginsFromIdleAndRefusesSecondBegin() {
        val gate = XrAvatarLoadGate()
        assertTrue(gate.tryBegin())
        assertEquals(XrAvatarLoadGate.State.LOADING, gate.currentState)
        assertFalse("并发第二次 begin 必须被拒(不排队)", gate.tryBegin())
        assertTrue(gate.isLoading)
    }

    @Test fun finishReopensGateForNextLoad() {
        val gate = XrAvatarLoadGate()
        assertTrue(gate.tryBegin())
        assertTrue(gate.markFinished())
        assertEquals(XrAvatarLoadGate.State.IDLE, gate.currentState)
        assertTrue("收尾后下一单可起", gate.tryBegin())
    }

    @Test fun finishWithoutBeginIsRefused() {
        val gate = XrAvatarLoadGate()
        assertFalse(gate.markFinished())
        assertEquals(XrAvatarLoadGate.State.IDLE, gate.currentState)
    }

    @Test fun doubleFinishIsRefused() {
        val gate = XrAvatarLoadGate()
        assertTrue(gate.tryBegin())
        assertTrue(gate.markFinished())
        assertFalse("重复 mark 必须被拒(赢家恰一次收尾)", gate.markFinished())
    }

    @Test fun concurrentBeginsHaveExactlyOneWinner() {
        val gate = XrAvatarLoadGate()
        val winners = AtomicInteger(0)
        val ready = CountDownLatch(8)
        val begin = CountDownLatch(1)
        val threads = (1..8).map {
            thread {
                ready.countDown()
                assertTrue(begin.await(2, TimeUnit.SECONDS))
                if (gate.tryBegin()) winners.incrementAndGet()
            }
        }
        ready.await(2, TimeUnit.SECONDS)
        begin.countDown()
        threads.forEach { it.join(2000) }
        assertEquals("8 线程并发 begin 只有 1 个赢家", 1, winners.get())
        assertTrue(gate.isLoading)
        assertTrue(gate.markFinished())
    }

    @Test fun failurePathStillReopensGate() {
        // 加载线程抛异常也必须 markFinished(门不会永久卡死)
        val gate = XrAvatarLoadGate()
        assertTrue(gate.tryBegin())
        try {
            throw IllegalStateException("加载失败")
        } catch (t: IllegalStateException) {
            assertTrue(gate.markFinished())
        }
        assertEquals(XrAvatarLoadGate.State.IDLE, gate.currentState)
    }
}
