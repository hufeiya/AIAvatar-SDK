package com.neethu.avatarxr

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * 字幕/聊天四边形层的位姿纯数学(docs/xr-openxr-feasibility.md §6 P2 表「字幕/
 * 聊天面板」;XR_KHR_android_surface_swapchain 的 XrCompositionLayerQuad 挂点,
 * C++ 侧 xr_subtitle.cpp 消费)。纯 JVM,无 Android/OpenXR 依赖,单测覆盖。
 *
 * 坐标系:STAGE 米制(与 xrLocateViews 输出的双眼位姿同空间,OpenXrHost 把
 * begin 段 outPoseFov 的双眼中点与本函数结果直接喂 nativeSetSubtitleQuadPose)。
 *
 * 模型:字幕面板跟随用户——双眼中点 XZ + 头部朝向的水平投影方向推 [Config.
 * distanceMeters],高度 = 眼高 + [Config.offsetYMeters];朝向取 **yaw-only
 * billboard**(绕世界 Y 轴旋转,丢弃俯仰/滚转):低头/抬头看虚拟人时面板保持
 * 竖直可读,不随视线倾斜。quad 的可见面是位姿 +Z 侧(XrCompositionLayerQuad
 * 单面),同一 yaw 下 quad +Z = (sin a, 0, cos a) 恰好指回用户头部。
 *
 * 头部 heading(绕世界 Y 的朝向角,0 = 面向 −Z):由 forward = q·(0,0,−1) 的
 * 水平投影反解——旋转矩阵第三列 R[·][2] = (2(xz+wy), 2(yz−wx), 1−2(x²+y²)),
 * forward = −第三列 → −fx = 2(xz+wy)、−fz = 1−2(x²+y²),故
 * `yaw = atan2(2(xz + wy), 1 − 2(x² + y²))`,俯仰 ±90° 以内该角与真实朝向一致。
 */
object XrSubtitleQuadPose {

    /**
     * 面板几何(STAGE 米)。宽高比应与 Surface 像素宽高比一致防拉伸
     * (xrapp SubtitlePanel.DEFAULT_SURFACE 常量与 DEFAULT 同源注释)。
     *
     * @property distanceMeters 面板中心距双眼中点的水平距离(米)
     * @property offsetYMeters 面板中心相对眼高的垂直偏移(米;负 = 略低于视线,
     *   不挡虚拟人面部)
     * @property widthMeters quad 物理宽(米;XrCompositionLayerQuad.size)
     * @property heightMeters quad 物理高(米)
     */
    data class Config(
        val distanceMeters: Float = 1.3f,
        val offsetYMeters: Float = -0.15f,
        val widthMeters: Float = 0.8f,
        val heightMeters: Float = 0.25f,
    ) {
        init {
            require(distanceMeters.isFinite() && distanceMeters > 0f) {
                "distanceMeters 必须为正有限值: $distanceMeters"
            }
            require(offsetYMeters.isFinite()) { "offsetYMeters 必须为有限值: $offsetYMeters" }
            require(widthMeters.isFinite() && widthMeters > 0f) {
                "widthMeters 必须为正有限值: $widthMeters"
            }
            require(heightMeters.isFinite() && heightMeters > 0f) {
                "heightMeters 必须为正有限值: $heightMeters"
            }
        }

        companion object {
            val DEFAULT = Config()
        }
    }

    /**
     * quad 层位姿结果(worldSpace=STAGE 米;px..qw 直接喂
     * nativeSetSubtitleQuadPose)。[valid]=false 时消费方跳过本帧喂送。
     */
    data class QuadPose(
        val px: Float,
        val py: Float,
        val pz: Float,
        val qx: Float,
        val qy: Float,
        val qz: Float,
        val qw: Float,
        val valid: Boolean,
    )

    /** 头部 heading(弧度,绕世界 Y;0 = 面向 −Z,正 = 向左转/−X 方向)。 */
    fun yawOf(qx: Float, qy: Float, qz: Float, qw: Float): Float =
        atan2(2f * (qx * qz + qw * qy), 1f - 2f * (qx * qx + qy * qy))

    /**
     * 双眼中点位姿 → 字幕 quad 位姿。非有限输入返回 valid=false(消费方跳帧,
     * 不产生垃圾层)。
     */
    fun fromHeadPose(
        headX: Float,
        headY: Float,
        headZ: Float,
        qx: Float,
        qy: Float,
        qz: Float,
        qw: Float,
        cfg: Config,
    ): QuadPose {
        val inputsFinite = listOf(headX, headY, headZ, qx, qy, qz, qw).all { it.isFinite() }
        if (!inputsFinite) return QuadPose(0f, 0f, 0f, 0f, 0f, 0f, 1f, valid = false)
        val yaw = yawOf(qx, qy, qz, qw)
        val sinA = sin(yaw)
        val cosA = cos(yaw)
        // 水平前向 = (−sin a, −cos a)(俯仰丢弃;面 −Z 前向绕 Y 转 yaw)
        val px = headX - sinA * cfg.distanceMeters
        val py = headY + cfg.offsetYMeters
        val pz = headZ - cosA * cfg.distanceMeters
        val half = yaw * 0.5f
        // quad 朝向 = yaw-only 四元数 (0, sin(a/2), 0, cos(a/2)):+Z 轴 = (sin a, 0, cos a)
        return QuadPose(
            px = px, py = py, pz = pz,
            qx = 0f, qy = sin(half), qz = 0f, qw = cos(half),
            valid = true,
        )
    }
}
