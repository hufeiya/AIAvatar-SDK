package com.neethu.avatarxr

/**
 * C++→Kotlin 输入事件分发与状态沿提取(纯 JVM,可单测)。
 *
 * 职责拆分(契约 B 的实现分工):
 * - C++(xr_input.cpp 每帧轮询)只负责把 OpenXR 动作的**原始状态**
 *   (isActive + 当前值)经 JNI 投进本类;
 * - 本类维护每(动作,手)的按下状态沿,产出契约 B 的按下/松开事件,并转发
 *   摇杆/位姿的每帧采样;
 * - P2 手部追踪(XR_EXT_hand_tracking)走独立通道 [dispatchHandJoints] →
 *   [handJointsListener](无事件沿,每帧转发;OpenXrHost 挂 [XrHandWaveDetector]);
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

        // ── 手部关节数据布局契约(P2 手势;与 C++ xr_common.h kHand* 常量一致)──
        /** 关节数(XR_HAND_JOINT_COUNT_EXT;索引 = XrHandJointEXT 枚举值)。 */
        const val HAND_JOINT_COUNT = 26
        /** 每关节 float 数:[px,py,pz,qx,qy,qz,qw,radius]。 */
        const val HAND_JOINT_FLOATS = 8
        /** 头部参照 float 数:[hx,hy,hz](VIEW 空间原点定位到 worldSpace,米制)。 */
        const val HAND_HEAD_FLOATS = 3
        /** dispatchHandJoints 的 data 最小长度 = 头部 + 26 关节 × 8。 */
        const val HAND_DATA_FLOATS = HAND_HEAD_FLOATS + HAND_JOINT_COUNT * HAND_JOINT_FLOATS
        /** XrHandJointEXT:PALM=0(姿态 −Z=掌心法线,挥手「掌心摆动」判定用)。 */
        const val HAND_JOINT_PALM = 0
        /** XrHandJointEXT:WRIST=1(挥手「抬手」判定用)。 */
        const val HAND_JOINT_WRIST = 1
    }

    /** 消费方监听(OpenXrHost.inputListener 写入时同步到这里);XR 线程读。 */
    @Volatile var listener: XrInputListener? = null

    /**
     * 手部关节原始采样监听(P2 手势):OpenXrHost 装配期挂 [XrHandWaveDetector],
     * XR 线程读。无监听时样本直接丢弃(手势链路未装配,零开销)。
     */
    @Volatile var handJointsListener: XrHandJointsListener? = null

    /** 每(布尔动作,手)的按下状态沿;仅在 XR 线程访问。 */
    private class Edge {
        var valid = false    // 是否已有首次观察(首观察只建档不触发事件)
        var pressed = false
    }

    private val edges = Array(3) { Array(2) { Edge() } }

    // isActive 沿观察(诊断仪表,2026-11-13 手柄输入失效排查引入):动作
    // isActive=false = runtime 不再激活该动作(绑定失效/profile 切换/手柄休眠),
    // 是「组合键无响应」的头号嫌疑;只沿触发打日志,不逐帧刷屏。仅 XR 线程访问。
    private val actionNames = arrayOf("primary", "trigger", "grip")
    private val lastActive = Array(3) { BooleanArray(2) }
    private val activeSeen = Array(3) { BooleanArray(2) }
    private val poseSeen = BooleanArray(2)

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
        if (!activeSeen[action][hand] || active != lastActive[action][hand]) {
            onError("[XR-INPUT] ${actionNames[action]} ${if (hand == HAND_LEFT) "L" else "R"} " +
                "isActive=$active state=$state" +
                (if (activeSeen[action][hand]) "(isActive 翻转)" else "(首观察)"))
        }
        lastActive[action][hand] = active
        activeSeen[action][hand] = true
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

    /**
     * 摇杆每帧采样(x/y ∈ -1..1)。投递与否由 C++ 轮询侧决定(isActive=true 恒投;
     * isActive=false 但值非零也投——PICO runtime 对 neo3 profile 的 isActive 怪癖,
     * 2026-11-14 joy=0 排查,同 value 备用路径先例),[active] 仅为元数据透传。
     */
    fun dispatchJoystick(hand: Int, active: Boolean, x: Float, y: Float) {
        if (listener == null) return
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
        if (!poseSeen[hand]) {
            poseSeen[hand] = true
            onError("[XR-INPUT] aim pose 首次送达 hand=${if (hand == HAND_LEFT) "L" else "R"} " +
                "p=(%.2f,%.2f,%.2f)".format(px, py, pz))
        }
        fire { it.onControllerPose(hand, px, py, pz, qx, qy, qz, qw) }
    }

    /**
     * 手部关节原始采样(C++ xr_input.cpp 每帧投递,P2 手势链路;无事件沿概念,
     * 每帧转发)。tracking=false(runtime 定位失败/该手未跟踪)照常转发——
     * 消费方([XrHandWaveDetector])把它当「手丢失」清窗信号,与布尔沿的
     * isActive=false 清理卡住按下同款纪律。数据长度不足契约直接拒收并记
     * [onError],不向下游投半份数据。
     */
    fun dispatchHandJoints(
        hand: Int,
        tracking: Boolean,
        headValid: Boolean,
        jointFlags: Int,
        data: FloatArray,
    ) {
        if (hand !in HAND_LEFT..HAND_RIGHT) return
        val l = handJointsListener ?: return
        if (data.size < HAND_DATA_FLOATS) {
            onError("[XR-INPUT] dispatchHandJoints data 长度 ${data.size} < $HAND_DATA_FLOATS(布局契约不符),整帧拒收")
            return
        }
        try {
            l.onHandJoints(hand, tracking, headValid, jointFlags, data)
        } catch (t: Throwable) {
            onError("[XR-INPUT] handJoints listener 回调异常(已吞,渲染不受影响): ${t.javaClass.name}: ${t.message}")
        }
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
