package com.neethu.avatarxr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨上下文同步档位判定锁(docs/xr-openxr-feasibility.md §10 风险 2 三级退路、
 * §11 待定 #4 默认第①级):配置位 → 档位 + 未知值如实降级。纯 JVM。
 */
class FrameSyncLevelTest {

    @Test fun defaultIsLevelOneMainFlush() {
        assertSame(FrameSyncLevel.MAIN_FLUSH_AND_WAIT, FrameSyncLevel.DEFAULT)
        assertEquals(1, FrameSyncLevel.DEFAULT.level)
    }

    @Test fun levelOneConfigMapsToMainFlushWithoutDowngrade() {
        val d = FrameSyncLevel.fromConfig(FrameSyncLevel.LEVEL_MAIN_FLUSH_AND_WAIT)
        assertSame(FrameSyncLevel.MAIN_FLUSH_AND_WAIT, d.level)
        assertFalse(d.downgraded)
        assertNull(d.reason)
    }

    @Test fun levelTwoConfigMapsToXrFenceWaitWithoutDowngrade() {
        val d = FrameSyncLevel.fromConfig(FrameSyncLevel.LEVEL_XR_FENCE_WAIT)
        assertSame(FrameSyncLevel.XR_FENCE_WAIT, d.level)
        assertFalse(d.downgraded)
        assertNull(d.reason)
        assertEquals(2, d.level.level)
    }

    @Test fun unknownConfigValuesFallBackToLevelOneWithReason() {
        for (bad in intArrayOf(0, 3, -1, 99)) {
            val d = FrameSyncLevel.fromConfig(bad)
            assertSame("配置 $bad 应回落第①级", FrameSyncLevel.MAIN_FLUSH_AND_WAIT, d.level)
            assertTrue("配置 $bad 必须标记 downgraded", d.downgraded)
            assertNotNull("配置 $bad 必须给出降级原因(不静默)", d.reason)
            assertTrue(d.reason!!.contains("$bad"))
        }
    }

    @Test fun levelLabelsDistinguishTwoModes() {
        assertTrue(FrameSyncLevel.MAIN_FLUSH_AND_WAIT.label.contains("flushAndWait"))
        assertTrue(FrameSyncLevel.XR_FENCE_WAIT.label.contains("XR 线程等栅栏"))
    }
}
