package com.neethu.avatarxr

/**
 * 单帧数据(docs/xr-openxr-feasibility.md §4.3 Kotlin 清单)。
 * S0.2 起 XR 线程把它投递给主线程的 tick()+Filament 渲染(§3.2 帧节拍表)。
 *
 * @param frameIndex            XR 循环累计帧号
 * @param predictedDisplayTime  预测显示时间(XrTime,纳秒)
 * @param predictedDisplayPeriod 预测帧周期(纳秒;72Hz≈13.89ms)
 * @param leftPoses/rightPoses  每眼 [x,y,z,qx,qy,qz,qw],world 空间(优先 STAGE)
 * @param fovs                  每眼 [angleLeft, angleRight, angleDown, angleUp](弧度)
 * @param visible               会话是否 VISIBLE/FOCUSED(可提交)
 * @param submitted             本帧是否真的提交了投影层(不可见时是空帧)
 * @param leftImageIndex        左眼本帧 acquire 的 swapchain 图像索引(S0.2,-1=未 acquire)
 * @param rightImageIndex       右眼本帧 acquire 的 swapchain 图像索引(S0.2)
 */
data class XrFrame(
    val frameIndex: Long,
    val predictedDisplayTime: Long,
    val predictedDisplayPeriod: Long,
    val leftPoses: FloatArray,
    val rightPoses: FloatArray,
    val fovs: FloatArray,
    val visible: Boolean,
    val submitted: Boolean,
    val leftImageIndex: Int = -1,
    val rightImageIndex: Int = -1,
)
