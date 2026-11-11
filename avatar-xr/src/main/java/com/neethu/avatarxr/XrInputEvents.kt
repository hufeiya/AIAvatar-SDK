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
