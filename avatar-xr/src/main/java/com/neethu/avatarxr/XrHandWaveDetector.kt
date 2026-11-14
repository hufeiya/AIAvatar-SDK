package com.neethu.avatarxr

import kotlin.math.PI
import kotlin.math.atan2

/**
 * 挥手手势状态机(P2「挥手回应」,docs/xr-openxr-feasibility.md §6 P2 表第一行;
 * 纯 JVM,无 Android 依赖,可单测——参照 XrInputDispatcher 先例)。
 *
 * 输入:C++ xr_input.cpp 每帧投递的手部关节数据(经 [XrInputDispatcher].
 * dispatchHandJoints → handJointsListener → 本类;worldSpace 米制,布局契约见
 * XrInputDispatcher companion 的 HAND_* 常量)。
 *
 * 判定 = docs 口径「抬手 + 掌心摆动」:
 * - **抬手**:腕关节高度 ≥ 头部高度 − [Config.raiseMarginM]。用头部相对高度而
 *   非绝对值,坐姿/站姿同一判据;头部无效或腕/掌关节无效一律视为无效样本清窗;
 * - **掌心摆动**:掌关节姿态的 −Z 方向(OpenXR 规定掌关节 +Z 从掌背穿出,−Z 即
 *   掌心法线)的水平方位角,在 [Config.windowNanos] 滑窗内峰-峰摆幅 ≥
 *   [Config.swingAmplitudeRad],且显著方向反转 ≥ [Config.reversalsRequired] 次
 *   (方位角差带 ±π 回绕与 [Config.minSwingStepRad] 迟滞——单次扫动、缓慢转腕、
 *   亚步长抖动都不算摆动);
 * - **防抖**:滑窗持续 ≥ [Config.minSwingNanos] 才允许触发;触发后
 *   [Config.cooldownNanos] 冷却并清窗(连续挥手按冷却节奏重复触发,不会每帧连发);
 *   tracking=false / headValid=false / 关节无效 / 手放低 → 立即清窗重来,
 *   不会带着旧摆幅假触发。
 *
 * 线程纪律:只在 XR 线程被调用(C++ 每帧投递),内部无锁;[onGesture] 回调先
 * 推进状态再触发(监听者抛异常不卡状态机),异常经 [onError] 上报,绝不影响
 * 渲染主链路(XrInputDispatcher 分发层另有兜底)。
 */
class XrHandWaveDetector(
    private val config: Config = Config(),
    private val clock: () -> Long = System::nanoTime,
    private val onError: (String) -> Unit = {},
    /** 手势回调放末位:支持 `XrHandWaveDetector { hand, gesture -> … }` 尾 lambda
     *  写法(Kotlin 尾 lambda 绑定最后一个参数)。 */
    private val onGesture: (hand: Int, gesture: XrHandGesture) -> Unit,
) : XrHandJointsListener {

    /** 判定与防抖参数(默认值即文档口径;测试用构造注入可调)。 */
    data class Config(
        /** 抬手裕量:腕高 ≥ 头高 − 裕量(m)。 */
        val raiseMarginM: Float = 0.15f,
        /** 摆动观测滑窗长度(ns)。 */
        val windowNanos: Long = 1_000_000_000L,
        /** 允许触发的最小滑窗持续时长(ns)——瞬时一扫不触发。 */
        val minSwingNanos: Long = 400_000_000L,
        /** 触发所需的方位角峰-峰摆幅下限(rad,0.6≈34°)。 */
        val swingAmplitudeRad: Float = 0.6f,
        /** 方向反转判定的迟滞步长(rad,≈2.9°;亚步长抖动不算反转。取值须低于
         *  慢速挥手的每帧位移——1.5Hz×摆幅0.5rad×72Hz ≈ 0.065 rad/帧——否则
         *  慢挥手方向永不登记、漏检;又须高于常见关节噪声(~1°/帧)。 */
        val minSwingStepRad: Float = 0.05f,
        /** 触发所需的最少显著方向反转次数(左右右左…≥2=至少摆了两个来回)。 */
        val reversalsRequired: Int = 2,
        /** 触发后冷却时长(ns)——防连续挥手期间每帧连发。 */
        val cooldownNanos: Long = 3_000_000_000L,
        /** 滑窗样本数上限(72Hz × 1.25s 兜底,防时钟异常撑爆内存)。 */
        val maxSamples: Int = 96,
    )

    private class Sample(val tNanos: Long, val relYaw: Float)

    private class HandState {
        var prevYaw: Float? = null      // 窗内上一样本方位角(算回绕差用)
        var relYaw = 0f                 // 相对窗首样本的累计方位角(免 unwrap 分支)
        var lastFireNanos = Long.MIN_VALUE
        val window = ArrayDeque<Sample>()

        fun reset() {
            prevYaw = null
            relYaw = 0f
            window.clear()
        }
    }

    private val states = arrayOf(HandState(), HandState())

    /** 累计识别到的挥手次数(两手合计;诊断打点用)。 */
    var waveDetections: Int = 0
        private set

    override fun onHandJoints(
        hand: Int,
        tracking: Boolean,
        headValid: Boolean,
        jointFlags: Int,
        data: FloatArray,
    ) {
        if (hand !in XrInputDispatcher.HAND_LEFT..XrInputDispatcher.HAND_RIGHT) return
        val st = states[hand]
        val now = clock()
        val wristOk = jointFlags and (1 shl XrInputDispatcher.HAND_JOINT_WRIST) != 0
        val palmOk = jointFlags and (1 shl XrInputDispatcher.HAND_JOINT_PALM) != 0
        // 无效样本=「手丢失」:清窗重来(与布尔沿 isActive=false 清卡住按下同款纪律)
        if (!tracking || !headValid || !wristOk || !palmOk ||
            data.size < XrInputDispatcher.HAND_DATA_FLOATS
        ) {
            st.reset()
            return
        }
        // 抬手:腕高相对头高(坐/站同一判据)
        val headY = data[1]
        val wristY = data[jointBase(XrInputDispatcher.HAND_JOINT_WRIST) + 1]
        if (wristY < headY - config.raiseMarginM) {
            st.reset()
            return
        }
        // 掌心法线 = 掌关节姿态旋转 (0,0,-1)(+Z 从掌背穿出 → −Z 即掌心方向)。
        // 四元数旋转展开式与 XrInteraction 射线求交同源(v+2·cross(q, cross(q,v)+qw·v)
        // 代入 v=(0,0,-1),单位四元数→(0,0,-1)、绕 X 俯仰 a→(0,sin a,−cos a) 已对拍)。
        val b = jointBase(XrInputDispatcher.HAND_JOINT_PALM)
        val qx = data[b + 3]; val qy = data[b + 4]; val qz = data[b + 5]; val qw = data[b + 6]
        val nx = -2f * qy * qw - 2f * qz * qx
        val nz = -1f + 2f * (qx * qx + qy * qy)
        if (nx.isNaN() || nz.isNaN()) {
            st.reset()
            return
        }
        push(st, now, atan2(nx, nz))
        if (swingSatisfied(st, now)) {
            st.lastFireNanos = now
            waveDetections++
            st.reset()  // 先推进状态再回调:监听者异常不卡状态机
            fire(hand)
        }
    }

    /** state 快照用摘要(XR_CMD state 链路)。 */
    fun describeState(): String = "waveDetected=$waveDetections"

    // ── 滑窗累积 ──────────────────────────────────────────────────────────────

    private fun push(st: HandState, now: Long, yaw: Float) {
        val prev = st.prevYaw
        if (prev == null) {
            st.relYaw = 0f
        } else {
            var d = yaw - prev
            if (d > PI.toFloat()) d -= 2f * PI.toFloat()
            if (d < -PI.toFloat()) d += 2f * PI.toFloat()
            st.relYaw += d
        }
        st.prevYaw = yaw
        st.window.addLast(Sample(now, st.relYaw))
        // 剪窗:只留 windowNanos 内样本(时钟回拨/异常时按 maxSamples 兜底)
        while (st.window.size > 1 && now - st.window.first().tNanos > config.windowNanos) {
            st.window.removeFirst()
        }
        while (st.window.size > config.maxSamples) {
            st.window.removeFirst()
        }
    }

    // ── 挥手判定 ──────────────────────────────────────────────────────────────

    private fun swingSatisfied(st: HandState, now: Long): Boolean {
        val w = st.window
        if (w.size < 2) return false
        val duration = w.last().tNanos - w.first().tNanos
        if (duration < config.minSwingNanos) return false
        var minRel = Float.MAX_VALUE
        var maxRel = -Float.MAX_VALUE
        for (s in w) {
            if (s.relYaw < minRel) minRel = s.relYaw
            if (s.relYaw > maxRel) maxRel = s.relYaw
        }
        if (maxRel - minRel < config.swingAmplitudeRad) return false
        // 方向反转(迟滞:只有 ≥ minSwingStepRad 的位移才认定方向,亚步长抖动不算)
        var reversals = 0
        var dir = 0
        for (i in 1 until w.size) {
            val d = w[i].relYaw - w[i - 1].relYaw
            if (d >= config.minSwingStepRad) {
                if (dir == -1) reversals++
                dir = 1
            } else if (d <= -config.minSwingStepRad) {
                if (dir == 1) reversals++
                dir = -1
            }
        }
        if (reversals < config.reversalsRequired) return false
        if (st.lastFireNanos != Long.MIN_VALUE &&
            now - st.lastFireNanos < config.cooldownNanos
        ) return false
        return true
    }

    private fun fire(hand: Int) {
        try {
            onGesture(hand, XrHandGesture.WAVE)
        } catch (t: Throwable) {
            onError("[XR-HAND] 手势回调异常(已吞,渲染不受影响): ${t.javaClass.name}: ${t.message}")
        }
    }

    private fun jointBase(joint: Int): Int =
        XrInputDispatcher.HAND_HEAD_FLOATS + joint * XrInputDispatcher.HAND_JOINT_FLOATS
}
