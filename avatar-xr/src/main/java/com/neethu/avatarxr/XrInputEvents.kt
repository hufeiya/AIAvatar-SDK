package com.neethu.avatarxr

/**
 * 手柄输入事件监听(契约 B)。C++ xr_input.cpp 每帧轮询 OpenXR 动作,把原始状态
 * 投给 [XrInputDispatcher],由它提取按下/松开事件沿后回调本接口。
 *
 * 线程纪律:全部回调都在 XR 线程触发,消费方自行切主线程;
 * 回调里抛出的异常会被吞掉(记日志),不会拖垮渲染主链路。
 */
interface XrInputListener {
    fun onPrimaryButton(hand: Int, pressed: Boolean)   // hand: 0=left 1=right;PTT 用右手;按钮实体以运行时枚举 dump 为准(优先右手 A/B 类,次选 X/Y)
    fun onTrigger(hand: Int, pressed: Boolean)
    fun onGrip(hand: Int, pressed: Boolean)
    fun onJoystick(hand: Int, x: Float, y: Float)      // -1..1
    fun onControllerPose(hand: Int, px: Float, py: Float, pz: Float, qx: Float, qy: Float, qz: Float, qw: Float)  // STAGE 空间米制,四元数
}

/**
 * 手部关节原始采样监听(P2 手势链路):C++ xr_input.cpp 每帧把双手 26 关节
 * (XR_EXT_hand_tracking)与头部参照打包投给 [XrInputDispatcher.dispatchHandJoints],
 * 由它转发本接口(OpenXrHost 挂 [XrHandWaveDetector] 手势状态机)。
 *
 * 数据布局契约(与 C++ xr_common.h kHand* 常量一一对应,见 XrInputDispatcher
 * companion 的 HAND_* 常量):data = 头部 xyz + 每关节 [px,py,pz,qx,qy,qz,qw,radius],
 * STAGE/LOCAL worldSpace 米制;[jointFlags] 第 j 位 = 第 j 个关节位置+朝向均有效。
 *
 * 线程纪律:XR 线程回调;异常由 XrInputDispatcher 吞掉,不拖垮渲染主链路。
 */
fun interface XrHandJointsListener {
    fun onHandJoints(hand: Int, tracking: Boolean, headValid: Boolean, jointFlags: Int, data: FloatArray)
}

/** 已识别手势(P2 仅「挥手回应」;后续批次按需扩充)。 */
enum class XrHandGesture { WAVE }

/**
 * 手势事件监听(P2「挥手回应」)。[XrHandWaveDetector] 状态机识别出手势后回调。
 *
 * 线程纪律:XR 线程触发,消费方自行切主线程;异常由状态机/分发器吞掉并记日志。
 */
fun interface XrHandGestureListener {
    fun onHandGesture(hand: Int, gesture: XrHandGesture)
}
