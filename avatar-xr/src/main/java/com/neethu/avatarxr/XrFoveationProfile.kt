package com.neethu.avatarxr

/**
 * P2「固定注视点渲染」配置(纯 JVM,可单测)。
 *
 * 文档口径 docs/xr-openxr-feasibility.md §6 P2 表「固定注视点渲染」:profile 用
 * 固定参数一次创建(dynamic = DISABLED),应用到双眼颜色 swapchain,逐帧零工作。
 * [level] 与 C++ XrFoveationLevelFB(openxr.h,XR_FOVEATION_LEVEL_*_FB)逐位对应:
 * NONE=0 / LOW=1 / MEDIUM=2 / HIGH=3。
 *
 * @property enabled 期望开关(默认开:MEDIUM 与 Pico OS 自身默认 FFR 档一致,
 *   未越出设备既有视觉基线;关闭经 [OpenXrHost.setFoveationProfile] 传 false)
 * @property level 固定注视点档位
 * @property verticalOffset 注视点垂直偏移(须为有限值,C++ 侧再防线同样校验)
 */
data class XrFoveationProfile(
    val enabled: Boolean = true,
    val level: Level = Level.MEDIUM,
    val verticalOffset: Float = 0.0f,
) {
    /** 与 C++ XrFoveationLevelFB 逐位对应的档位(0..3)。 */
    enum class Level(val code: Int) {
        NONE(0),
        LOW(1),
        MEDIUM(2),
        HIGH(3),
    }

    /** 非法配置抛 IllegalArgumentException(Kotlin 侧先挡,C++ 侧再防线)。 */
    fun validated(): XrFoveationProfile {
        require(verticalOffset.isFinite()) { "verticalOffset 必须为有限值:$verticalOffset" }
        require(level.code in 0..3) { "level 越界:${level.code}" }
        return this
    }

    /** 缺省配置。 */
    companion object {
        val DEFAULT = XrFoveationProfile()
    }
}
