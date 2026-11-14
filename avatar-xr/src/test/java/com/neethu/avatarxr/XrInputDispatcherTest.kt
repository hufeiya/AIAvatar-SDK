package com.neethu.avatarxr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * XrInputDispatcher 纯 JVM 单测:事件分发与状态沿(按下→松开)、
 * 卡住按下的 isActive=false 清理、监听者异常隔离。
 */
class XrInputDispatcherTest {

    /** 记录全部回调事件的监听者;可指定在某个回调上抛异常(测隔离)。 */
    private class RecordingListener(private val throwOn: String? = null) : XrInputListener {
        val events = mutableListOf<String>()
        var callCount = 0

        private fun record(name: String, body: () -> String) {
            callCount++
            if (throwOn == name) throw IllegalStateException("boom in $name")
            events += body()
        }

        override fun onPrimaryButton(hand: Int, pressed: Boolean) =
            record("primary") { "primary($hand,$pressed)" }

        override fun onTrigger(hand: Int, pressed: Boolean) =
            record("trigger") { "trigger($hand,$pressed)" }

        override fun onGrip(hand: Int, pressed: Boolean) =
            record("grip") { "grip($hand,$pressed)" }

        override fun onJoystick(hand: Int, x: Float, y: Float) =
            record("joy") { "joy($hand,$x,$y)" }

        override fun onControllerPose(
            hand: Int, px: Float, py: Float, pz: Float,
            qx: Float, qy: Float, qz: Float, qw: Float,
        ) = record("pose") { "pose($hand,$px,$py,$pz)" }
    }

    // ── 状态沿:按下→松开 ─────────────────────────────────────────────────────

    @Test
    fun pressThenReleaseEmitsDownThenUp() {
        val d = XrInputDispatcher()
        val l = RecordingListener()
        d.listener = l
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, XrInputDispatcher.HAND_RIGHT, active = true, state = true)
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, XrInputDispatcher.HAND_RIGHT, active = true, state = true)
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, XrInputDispatcher.HAND_RIGHT, active = true, state = false)
        assertEquals(listOf("primary(${XrInputDispatcher.HAND_RIGHT},true)", "primary(${XrInputDispatcher.HAND_RIGHT},false)"), l.events)
    }

    @Test
    fun heldButtonEmitsSinglePress() {
        val d = XrInputDispatcher()
        val l = RecordingListener()
        d.listener = l
        repeat(5) { d.dispatchButton(XrInputDispatcher.ACTION_TRIGGER, XrInputDispatcher.HAND_LEFT, active = true, state = true) }
        assertEquals(listOf("trigger(${XrInputDispatcher.HAND_LEFT},true)"), l.events)
    }

    @Test
    fun firstIdleObservationEmitsNothing() {
        val d = XrInputDispatcher()
        val l = RecordingListener()
        d.listener = l
        d.dispatchButton(XrInputDispatcher.ACTION_GRIP, XrInputDispatcher.HAND_LEFT, active = true, state = false)
        assertTrue(l.events.isEmpty())
    }

    @Test
    fun firstObservationAlreadyPressedEmitsPress() {
        val d = XrInputDispatcher()
        val l = RecordingListener()
        d.listener = l
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, XrInputDispatcher.HAND_RIGHT, active = true, state = true)
        assertEquals(listOf("primary(${XrInputDispatcher.HAND_RIGHT},true)"), l.events)
    }

    /** 手柄休眠/断连:isActive=false 必须把按下态清成松开事件,不能卡住 PTT。 */
    @Test
    fun inactiveCleansUpStuckPress() {
        val d = XrInputDispatcher()
        val l = RecordingListener()
        d.listener = l
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, XrInputDispatcher.HAND_RIGHT, active = true, state = true)
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, XrInputDispatcher.HAND_RIGHT, active = false, state = false)
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, XrInputDispatcher.HAND_RIGHT, active = false, state = true)
        assertEquals(
            listOf("primary(${XrInputDispatcher.HAND_RIGHT},true)", "primary(${XrInputDispatcher.HAND_RIGHT},false)"),
            l.events,
        )
    }

    /** 监听者挂上前的事件被忽略;挂上后从当前状态起步,下一次按下不丢。 */
    @Test
    fun eventsBeforeListenerAttachAreIgnored() {
        val d = XrInputDispatcher()
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, XrInputDispatcher.HAND_RIGHT, active = true, state = true)
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, XrInputDispatcher.HAND_RIGHT, active = false, state = false)
        val l = RecordingListener()
        d.listener = l
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, XrInputDispatcher.HAND_RIGHT, active = false, state = false)
        assertTrue(l.events.isEmpty())  // 挂上后首观察=松开,无事件
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, XrInputDispatcher.HAND_RIGHT, active = true, state = true)
        assertEquals(listOf("primary(${XrInputDispatcher.HAND_RIGHT},true)"), l.events)
    }

    /** 双手沿互相独立:右手按下不影响左手的建档与事件。 */
    @Test
    fun perHandEdgesAreIndependent() {
        val d = XrInputDispatcher()
        val l = RecordingListener()
        d.listener = l
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, XrInputDispatcher.HAND_RIGHT, active = true, state = true)
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, XrInputDispatcher.HAND_LEFT, active = true, state = true)
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, XrInputDispatcher.HAND_RIGHT, active = true, state = false)
        assertEquals(
            listOf(
                "primary(${XrInputDispatcher.HAND_RIGHT},true)",
                "primary(${XrInputDispatcher.HAND_LEFT},true)",
                "primary(${XrInputDispatcher.HAND_RIGHT},false)",
            ),
            l.events,
        )
    }

    /** 越界的 action/hand 索引被防御性忽略,不崩。 */
    @Test
    fun unknownActionOrHandIgnored() {
        val d = XrInputDispatcher()
        val l = RecordingListener()
        d.listener = l
        d.dispatchButton(7, XrInputDispatcher.HAND_RIGHT, active = true, state = true)
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, 9, active = true, state = true)
        d.dispatchJoystick(9, active = true, x = 1f, y = 1f)
        d.dispatchPose(9, valid = true, 1f, 2f, 3f, 0f, 0f, 0f, 1f)
        assertTrue(l.events.isEmpty())
        assertEquals(0, l.callCount)
    }

    // ── 摇杆/位姿每帧采样 ─────────────────────────────────────────────────────

    @Test
    fun joystickForwardedEveryFrameIncludingInactiveButNonzero() {
        val d = XrInputDispatcher()
        val l = RecordingListener()
        d.listener = l
        d.dispatchJoystick(XrInputDispatcher.HAND_LEFT, active = true, x = 0.5f, y = -1f)
        d.dispatchJoystick(XrInputDispatcher.HAND_LEFT, active = true, x = 0f, y = 0f)  // 回中也要投
        // isActive=false 但值非零照投(投递决策在 C++ 轮询侧;PICO isActive 怪癖,
        // 2026-11-14 joy=0 排查——active 仅为元数据,不再是丢弃条件)
        d.dispatchJoystick(XrInputDispatcher.HAND_LEFT, active = false, x = 9f, y = 9f)
        assertEquals(
            listOf("joy(${XrInputDispatcher.HAND_LEFT},0.5,-1.0)", "joy(${XrInputDispatcher.HAND_LEFT},0.0,0.0)",
                   "joy(${XrInputDispatcher.HAND_LEFT},9.0,9.0)"),
            l.events,
        )
    }

    @Test
    fun poseForwardedOnlyWhenValid() {
        val d = XrInputDispatcher()
        val l = RecordingListener()
        d.listener = l
        d.dispatchPose(XrInputDispatcher.HAND_RIGHT, valid = false, 1f, 2f, 3f, 0f, 0f, 0f, 1f)
        assertTrue(l.events.isEmpty())
        d.dispatchPose(XrInputDispatcher.HAND_RIGHT, valid = true, 1f, 2f, 3f, 0f, 0f, 0f, 1f)
        assertEquals(listOf("pose(${XrInputDispatcher.HAND_RIGHT},1.0,2.0,3.0)"), l.events)
    }

    // ── 异常隔离 ──────────────────────────────────────────────────────────────

    /** 监听者回调抛异常:被吞、onError 收到记录,后续事件照常送达。 */
    @Test
    fun listenerExceptionIsSwallowedAndDoesNotKillDispatch() {
        val errors = mutableListOf<String>()
        val d = XrInputDispatcher { e -> errors += e }
        val l = RecordingListener(throwOn = "primary")
        d.listener = l
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, XrInputDispatcher.HAND_RIGHT, active = true, state = true)
        // 2026-11-13 起 dispatchButton 附加 isActive 首观察诊断打点,这里只断言异常上报本身
        assertEquals(1, errors.count { it.contains("IllegalStateException") })   // 异常被吞且上报
        d.dispatchButton(XrInputDispatcher.ACTION_TRIGGER, XrInputDispatcher.HAND_RIGHT, active = true, state = true)
        assertEquals(listOf("trigger(${XrInputDispatcher.HAND_RIGHT},true)"), l.events)  // 分发链路存活
    }

    /** 沿状态在异常后仍推进:下次状态翻转照常出事件(不会被坏监听卡死)。 */
    @Test
    fun edgeStateAdvancesAfterListenerException() {
        var failFirst = true
        val d = XrInputDispatcher { _ -> }
        val l = RecordingListener().apply {
            // 第一次 primary 抛,之后不抛
        }
        val wrapped = object : XrInputListener by l {
            override fun onPrimaryButton(hand: Int, pressed: Boolean) {
                if (failFirst) {
                    failFirst = false
                    throw RuntimeException("first call fails")
                }
                l.onPrimaryButton(hand, pressed)
            }
        }
        d.listener = wrapped
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, XrInputDispatcher.HAND_RIGHT, active = true, state = true)
        d.dispatchButton(XrInputDispatcher.ACTION_PRIMARY, XrInputDispatcher.HAND_RIGHT, active = true, state = false)
        assertEquals(listOf("primary(${XrInputDispatcher.HAND_RIGHT},false)"), l.events)
    }
}
