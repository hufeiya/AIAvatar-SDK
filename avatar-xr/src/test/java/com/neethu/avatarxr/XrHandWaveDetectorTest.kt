package com.neethu.avatarxr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * XrHandWaveDetector 纯 JVM 单测:挥手 = 抬手 + 掌心摆动判定的正反例、
 * 防抖(滑窗时长/摆幅/反转迟滞/冷却)、手丢失与无效样本清窗、双手独立、
 * 监听者异常隔离、经 XrInputDispatcher 的接线与数据契约拒收。
 */
class XrHandWaveDetectorTest {

    companion object {
        /** 72Hz 假 XR 帧间隔(Pico 4 真机刷新率同源)。 */
        private const val FRAME_NS = 1_000_000_000L / 72

        /** 只有 PALM/WRIST 两关节有效(状态机只读这两位)。 */
        private val WRIST_PALM_FLAGS =
            (1 shl XrInputDispatcher.HAND_JOINT_PALM) or (1 shl XrInputDispatcher.HAND_JOINT_WRIST)

        private const val HEAD_Y = 1.6f
        /** 抬手判定线 = 头高 − 0.15 = 1.45;1.55=抬起 1.30=放下。 */
        private const val RAISED_WRIST_Y = 1.55f
        private const val LOW_WRIST_Y = 1.30f
        /** 挥手节奏(Hz)与掌心方位角摆幅(rad,±0.5 → 峰峰 1.0 ≥ 阈值 0.6)。 */
        private const val WAVE_HZ = 2.5
        private const val SWING_A = 0.5

        private fun setJoint(
            d: FloatArray, joint: Int,
            px: Float, py: Float, pz: Float,
            qx: Float, qy: Float, qz: Float, qw: Float,
        ) {
            val b = XrInputDispatcher.HAND_HEAD_FLOATS + joint * XrInputDispatcher.HAND_JOINT_FLOATS
            d[b] = px; d[b + 1] = py; d[b + 2] = pz
            d[b + 3] = qx; d[b + 4] = qy; d[b + 5] = qz; d[b + 6] = qw
            d[b + 7] = 0.02f
        }

        /**
         * 帧数据:掌心法线绕竖直轴(Y)偏 [phiRad](q=(0,sin(φ/2),0,cos(φ/2)),
         * 旋转 (0,0,-1) 得法线方位角随 φ 摆动);布局契约见 XrInputDispatcher。
         */
        private fun frame(
            phiRad: Double,
            wristY: Float = RAISED_WRIST_Y,
            headY: Float = HEAD_Y,
        ): FloatArray {
            val d = FloatArray(XrInputDispatcher.HAND_DATA_FLOATS)
            d[0] = 0f; d[1] = headY; d[2] = 0f
            val half = (phiRad / 2).toFloat()
            setJoint(d, XrInputDispatcher.HAND_JOINT_PALM, 0.35f, wristY, -0.5f, 0f, half, 0f, sqrt(1f - half * half))
            setJoint(d, XrInputDispatcher.HAND_JOINT_WRIST, 0.35f, wristY, -0.45f, 0f, 0f, 0f, 1f)
            return d
        }
    }

    /** 合成驱动:72Hz 假时钟 + 2.5Hz 正弦掌心摆动;记录手势事件与错误。 */
    private class Driver(private val gestureHook: (Int, XrHandGesture) -> Unit = { _, _ -> }) {
        var nowNs = 0L
            private set
        var t = 0.0
            private set
        val events = mutableListOf<Pair<Int, Long>>()  // (hand, 触发时刻 ns)
        val errors = mutableListOf<String>()
        val detector = XrHandWaveDetector(
            clock = { nowNs },
            onGesture = { h, g -> events += h to nowNs; gestureHook(h, g) },
            onError = { errors += it },
        )

        /** 喂一帧(时间自动推进 1/72 s)。 */
        fun feed(
            hand: Int,
            data: FloatArray,
            tracking: Boolean = true,
            headValid: Boolean = true,
            jointFlags: Int = WRIST_PALM_FLAGS,
        ) {
            detector.onHandJoints(hand, tracking, headValid, jointFlags, data)
            nowNs += FRAME_NS
            t += FRAME_NS / 1e9
        }

        /** 喂 [seconds] 秒的 2.5Hz 正弦挥手;[amplitude]=0 即掌心静止。 */
        fun wave(hand: Int, seconds: Double, amplitude: Double = SWING_A, wristY: Float = RAISED_WRIST_Y) {
            repeat((seconds * 72).toInt()) {
                feed(hand, frame(amplitude * sin(2 * PI * WAVE_HZ * t), wristY = wristY))
            }
        }

        /** 喂一帧「手丢失」(tracking=false,C++ 定位失败时的投递形态)。 */
        fun lost(hand: Int) {
            feed(hand, frame(0.0), tracking = false, jointFlags = 0)
        }

        /** 仅推进一帧时间(经 XrInputDispatcher 接线喂帧时用)。 */
        fun advanceFrame() {
            nowNs += FRAME_NS
            t += FRAME_NS / 1e9
        }
    }

    // ── 正例:抬手 + 掌心摆动 ─────────────────────────────────────────────────

    /** 连续挥手:滑窗满足(时长/摆幅/反转)即触发一次;冷却期内不再连发。 */
    @Test
    fun continuousWaveFiresThenRespectsCooldown() {
        val drv = Driver()
        drv.wave(XrInputDispatcher.HAND_RIGHT, 6.0)
        assertEquals(2, drv.events.size)
        assertEquals(XrInputDispatcher.HAND_RIGHT, drv.events[0].first)
        val gapNs = drv.events[1].second - drv.events[0].second
        assertTrue("第二次触发距首次应 ≥ 冷却 $gapNs", gapNs >= XrHandWaveDetector.Config().cooldownNanos)
    }

    /** 抬手 + 摆动时长刚过最小窗(0.4s)后触发:0.35s 不触发,续 0.15s 触发一次。 */
    @Test
    fun firesOnceMinimumSwingDurationIsReached() {
        val drv = Driver()
        drv.wave(XrInputDispatcher.HAND_RIGHT, 0.35)
        assertEquals(0, drv.events.size)  // 时长不足,防抖不触发
        drv.wave(XrInputDispatcher.HAND_RIGHT, 0.15)
        assertEquals(1, drv.events.size)
    }

    // ── 反例:不满足「抬手」或「掌心摆动」 ────────────────────────────────────

    /** 手在判定线以下(放下)摆动:不触发。 */
    @Test
    fun lowHandDoesNotFire() {
        val drv = Driver()
        drv.wave(XrInputDispatcher.HAND_RIGHT, 2.0, wristY = LOW_WRIST_Y)
        assertEquals(0, drv.events.size)
    }

    /** 抬手但掌心静止:不触发。 */
    @Test
    fun staticRaisedPalmDoesNotFire() {
        val drv = Driver()
        drv.wave(XrInputDispatcher.HAND_RIGHT, 2.0, amplitude = 0.0)
        assertEquals(0, drv.events.size)
    }

    /** 单次缓慢扫动(摆幅够但无方向反转,像指物/转头):不触发。 */
    @Test
    fun slowSingleSweepDoesNotFire() {
        val drv = Driver()
        // φ 从 0 匀速爬到 0.8 rad(> 摆幅阈值)后保持;每帧位移 ≈0.009 rad << 迟滞步长
        repeat(144) { i ->  // 2.0 s
            val phi = 0.8 * minOf(drv.t / 1.2, 1.0)
            drv.feed(XrInputDispatcher.HAND_RIGHT, frame(phi))
        }
        assertEquals(0, drv.events.size)
    }

    /** 亚步长抖动(±0.03 rad ≈ 1.7°,常见手抖量级):不触发。 */
    @Test
    fun subStepJitterDoesNotFire() {
        val drv = Driver()
        drv.wave(XrInputDispatcher.HAND_RIGHT, 2.0, amplitude = 0.03)
        assertEquals(0, drv.events.size)
    }

    // ── 无效样本/手丢失:清窗重来,不带旧摆幅假触发 ───────────────────────────

    /** 挥手 0.3s → 手丢失 1 帧 → 再挥 0.3s:两段都不足最小窗,不触发;续挥 0.6s 后触发。 */
    @Test
    fun trackingLossResetsWindow() {
        val drv = Driver()
        drv.wave(XrInputDispatcher.HAND_RIGHT, 0.3)
        drv.lost(XrInputDispatcher.HAND_RIGHT)
        drv.wave(XrInputDispatcher.HAND_RIGHT, 0.3)
        assertEquals(0, drv.events.size)  // 丢失清窗,旧摆幅不带过来
        drv.wave(XrInputDispatcher.HAND_RIGHT, 0.6)
        assertEquals(1, drv.events.size)
    }

    /** 关节无效位(flags 缺 PALM/WRIST)等效手丢失:清窗不触发。 */
    @Test
    fun invalidJointsResetWindow() {
        val drv = Driver()
        drv.wave(XrInputDispatcher.HAND_RIGHT, 0.3)
        drv.feed(XrInputDispatcher.HAND_RIGHT, frame(0.0), jointFlags = 0)
        drv.wave(XrInputDispatcher.HAND_RIGHT, 0.3)
        assertEquals(0, drv.events.size)
    }

    /** 头部参照无效(headValid=false)同清窗(抬手判定没有参照不硬判)。 */
    @Test
    fun headInvalidResetsWindow() {
        val drv = Driver()
        drv.wave(XrInputDispatcher.HAND_RIGHT, 0.3)
        drv.feed(XrInputDispatcher.HAND_RIGHT, frame(0.0), headValid = false)
        drv.wave(XrInputDispatcher.HAND_RIGHT, 0.3)
        assertEquals(0, drv.events.size)
    }

    // ── 双手独立 / 异常隔离 / 接线 ────────────────────────────────────────────

    /** 双手状态互相独立:左手放下摆动、右手正常挥手,只右手触发。 */
    @Test
    fun perHandStatesAreIndependent() {
        val drv = Driver()
        drv.wave(XrInputDispatcher.HAND_LEFT, 1.5, wristY = LOW_WRIST_Y)
        drv.wave(XrInputDispatcher.HAND_RIGHT, 1.5)
        assertEquals(1, drv.events.size)
        assertEquals(XrInputDispatcher.HAND_RIGHT, drv.events[0].first)
    }

    /** 监听者第一次回调抛异常:被吞且上报,状态机照常推进,冷却后二次触发可达。 */
    @Test
    fun gestureListenerExceptionDoesNotStallStateMachine() {
        var failFirst = true
        val drv = Driver(gestureHook = { _, _ ->
            if (failFirst) {
                failFirst = false
                throw RuntimeException("first fire fails")
            }
        })
        drv.wave(XrInputDispatcher.HAND_RIGHT, 1.0)
        assertEquals(1, drv.errors.size)
        assertTrue(drv.errors[0].contains("RuntimeException"))
        drv.wave(XrInputDispatcher.HAND_RIGHT, 4.0)  // 越过冷却,第二次触发
        assertTrue(drv.detector.waveDetections >= 2)  // 状态机未卡死
        assertEquals(1, drv.errors.size)  // 后续回调不再抛
    }

    /**
     * 经 XrInputDispatcher 接线:dispatchHandJoints 转发到状态机;数据长度不足
     * 契约拒收(记 onError,不投半份);越界 hand 忽略。
     */
    @Test
    fun dispatcherWiringRejectsShortDataAndUnknownHand() {
        val errors = mutableListOf<String>()
        val drv = Driver()
        val d = XrInputDispatcher { errors += it }
        d.handJointsListener = drv.detector

        d.dispatchHandJoints(XrInputDispatcher.HAND_RIGHT, true, true, WRIST_PALM_FLAGS,
            FloatArray(XrInputDispatcher.HAND_DATA_FLOATS - 1))
        d.dispatchHandJoints(7, true, true, WRIST_PALM_FLAGS,
            FloatArray(XrInputDispatcher.HAND_DATA_FLOATS))
        assertEquals(1, errors.size)  // 只拒短数据;越界 hand 静默忽略
        assertTrue(errors[0].contains("长度"))

        // 正常喂 1.5 s:事件经分发器到达状态机并触发
        repeat((1.5 * 72).toInt()) {
            d.dispatchHandJoints(XrInputDispatcher.HAND_RIGHT, true, true, WRIST_PALM_FLAGS,
                frame(SWING_A * sin(2 * PI * WAVE_HZ * drv.t)))
            drv.advanceFrame()
        }
        assertEquals(1, drv.events.size)
        assertEquals(XrInputDispatcher.HAND_RIGHT, drv.events[0].first)
    }

    /** 未接 handJointsListener 时样本直接丢弃(手势链路未装配,零开销零报错)。 */
    @Test
    fun dispatcherWithoutHandListenerDropsSamples() {
        val errors = mutableListOf<String>()
        val d = XrInputDispatcher { errors += it }
        d.dispatchHandJoints(XrInputDispatcher.HAND_RIGHT, true, true, WRIST_PALM_FLAGS,
            FloatArray(XrInputDispatcher.HAND_DATA_FLOATS))
        assertEquals(0, errors.size)
    }
}
