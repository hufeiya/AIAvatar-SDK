package com.neethu.avatarxr

/**
 * P2「提交深度层做位置重投影」配置(纯 JVM,可单测)。
 *
 * 文档口径 docs/xr-openxr-feasibility.md §6 P2 表「提交深度层做位置重投影」:
 * XR_KHR_composition_layer_depth(S0 dump 确认 runtime 可用)提交
 * XrCompositionLayerDepthInfoKHR,由 runtime 做逐像素位置重投影。
 *
 * 本波实现边界(诚实口径):XR 侧深度 swapchain 资源 + acquire/填充/提交全链路
 * 已通;填充 = 每帧清到 far——全远深度对 compositor 的位置修正≈0,是不引入
 * 伪影的安全基线。真实逐像素深度需把深度 swapchain 图像导入 Filament 作
 * RenderTarget 的 DEPTH 附着(corelib XrStereoRenderer,归后续波次,
 * [OpenXrHost.SessionInfo] 已暴露每眼深度纹理名)。
 *
 * @property enabled 期望开关(默认开;扩展缺失/创建失败/runtime 拒绝时 loudly
 *   降级停用,不拖垮渲染主链路)
 * @property nearZ 提交的近平面,须与渲染投影一致(corelib §3.4:n=0.05/s,
 *   STAGE 米制 s=1 → 0.05)
 * @property farZ 提交的远平面(同上:f=100/s → 100)
 */
data class XrDepthLayerConfig(
    val enabled: Boolean = true,
    val nearZ: Float = 0.05f,
    val farZ: Float = 100.0f,
) {
    /** 非法配置抛 IllegalArgumentException(Kotlin 侧先挡,C++ 侧再防线)。 */
    fun validated(): XrDepthLayerConfig {
        require(nearZ.isFinite() && farZ.isFinite()) { "nearZ/farZ 必须为有限值" }
        require(nearZ > 0.0f) { "nearZ 必须为正:$nearZ" }
        require(farZ > nearZ) { "farZ 必须大于 nearZ:$farZ <= $nearZ" }
        return this
    }

    /** 缺省配置(与 corelib XrStereoRenderer 装配期自检的 n/f=0.05/100 一致)。 */
    companion object {
        val DEFAULT = XrDepthLayerConfig()
    }
}

/**
 * nativeGetEyeDepthInfo 数组布局的纯 JVM 解析(JNI 契约,见 xr_depth.cpp):
 * `[w, h, count, tex0..texN-1, formatLow16]`,恒有 `count == raw.size - 4`。
 * 解析失败(数组为 null/过短/count 不符)返回 null,消费方按无深度处理。
 */
object XrEyeDepthLayout {
    /** 与 [OpenXrHost.SessionInfo.EyeInfo] 同构(width/height/纹理名/格式低 16 位)。 */
    class Info(
        val width: Int,
        val height: Int,
        val textureIds: IntArray,
        val formatCode: Int,
    )

    fun parseOrNull(raw: IntArray?): Info? {
        if (raw == null) return null
        if (raw.size < 5) return null
        val count = raw[2]
        if (count < 0 || count != raw.size - 4) return null
        return Info(raw[0], raw[1], IntArray(count) { raw[3 + it] }, raw[raw.size - 1])
    }
}
