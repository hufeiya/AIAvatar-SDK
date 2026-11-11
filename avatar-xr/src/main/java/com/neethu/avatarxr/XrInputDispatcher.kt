package com.neethu.avatarxr

/**
 * C++→Kotlin 输入事件分发与状态沿提取(纯 JVM,可单测)。
 *
 * 职责拆分(契约 B 的实现分工):
 * - C++(xr_input.cpp 每帧轮询)只负责把 OpenXR 动作的**原始状态**
 *   (isActive + 当前值)经 JNI 投进本类;
 * - 本类维护每(动作,手)的按下状态沿,产出契约 B 的按下/松开事件,并转发
 *   摇杆/位姿的每帧采样;
 * - 监听回调整体 try-catch:任何异常只记 [onError],绝不拖垮渲染主链路
 *   (C++ 侧另有 ExceptionCheck/轮询 try-catch 双重兜底)。
 *
 * 线程纪律:dispatch* 只在 XR 线程被 C++ 调用;[listener] 由主线程写入
 * (@Volatile),XR 线程读。沿状态只在 XR 线程被读写,无需加锁。
 */
class XrInputDispatcher(private val onError: (String) -> Unit = {}) {

    companion object {
        /** 布尔动作语义索引(C++ xr_input.cpp 的 kAction* 一一对应)。 */
        const val ACTION_PRIMARY = 0
        const val ACTION_TRIGGER = 1
        const val ACTION_GRIP = 2

        /** hand 参数编码(契约 B)。 */
        const val HAND_LEFT = 0
        const val HAND_RIGHT = 1
    }

    /** 消费方监听(OpenXrHost.inputListener 写入时同步到这里);XR 线程读。 */
    @Volatile var listener: XrInputListener? = null

    /** 每(布尔动作,手)的按下状态沿;仅在 XR 线程访问。 */
    private class Edge {
        var valid = false    // 是否已有首次观察(首观察只建档不触发事件)
        var pressed = false
    }

    private val edges = Array(3) { Array(2) { Edge() } }

    /**
     * C++ 布尔动作原始状态(action 索引 + isActive + state)→ 按下/松开事件沿。
     * - 无监听时整帧忽略:监听者挂上后从当前状态重新建档(后挂不丢下一次按下);
     * - 首次观察只建档,若已处于按下态则补发一次按下;
     * - isActive=false 视为松开(手柄休眠/断连不会卡住按下态);
     * - 不依赖 runtime 的 changedSinceLastSync 标志(跨 runtime 一致性不明),
     *   状态增量本身就是可靠的沿。
     */
    fun dispatchButton(action: Int, hand: Int, active: Boolean, state: Boolean) {
        if (listener == null) return
        if (action !in ACTION_PRIMARY..ACTION_GRIP) return
        if (hand !in HAND_LEFT..HAND_RIGHT) return
        val edge = edges[action][hand]
        val pressed = active && state
        if (!edge.valid) {
            edge.valid = true
            edge.pressed = pressed
            if (pressed) fireButton(action, hand, true)
            return
        }
        if (pressed != edge.pressed) {
            edge.pressed = pressed
            fireButton(action, hand, pressed)
        }
    }

    /** 摇杆每帧采样(active 才投;x/y ∈ -1..1)。 */
    fun dispatchJoystick(hand: Int, active: Boolean, x: Float, y: Float) {
        if (listener == null || !active) return
        if (hand !in HAND_LEFT..HAND_RIGHT) return
        fire { it.onJoystick(hand, x, y) }
    }

    /** 手柄位姿每帧采样(valid=位置+朝向均有效;STAGE 空间米制,四元数)。 */
    fun dispatchPose(
        hand: Int,
        valid: Boolean,
        px: Float, py: Float, pz: Float,
        qx: Float, qy: Float, qz: Float, qw: Float,
    ) {
        if (listener == null || !valid) return
        if (hand !in HAND_LEFT..HAND_RIGHT) return
        fire { it.onControllerPose(hand, px, py, pz, qx, qy, qz, qw) }
    }

    private fun fireButton(action: Int, hand: Int, pressed: Boolean) {
        when (action) {
            ACTION_PRIMARY -> fire { it.onPrimaryButton(hand, pressed) }
            ACTION_TRIGGER -> fire { it.onTrigger(hand, pressed) }
            ACTION_GRIP -> fire { it.onGrip(hand, pressed) }
        }
    }

    private inline fun fire(crossinline block: (XrInputListener) -> Unit) {
        val l = listener ?: return
        try {
            block(l)
        } catch (t: Throwable) {
            onError("[XR-INPUT] listener 回调异常(已吞,渲染不受影响): ${t.javaClass.name}: ${t.message}")
        }
    }
}
