package com.neethu.aiavatar_xr

/**
 * XR 宿主红线开关(docs/xr-openxr-feasibility.md §4.4「按 app/companion 的红线
 * 开关模式另立一份」)。val 常量:构建期定值,不做设置页——XR 宿主无 2D 设置
 * 界面,改行为改这里重装。
 */
object XRFeatureFlags {

    /**
     * 透视(批次一,S0 已落地):核心 API ALPHA_BLEND 投影层叠在透视层上
     * (§11 定案 2)。false = 启动即置不透明投影层(盖住透视,诊断用,
     * 等价于 XR_CMD opaque 打开后的稳态)。
     */
    const val XR_PASSTHROUGH: Boolean = true

    /**
     * 空间音频 v1(**批次二**,未实现):AudioTrackPlaybackQueue 立体声 +
     * 等功率声像 + 距离衰减(§5)。当前 TTS 恒走单声道直放,此开关只出现在
     * state 快照里作提示。
     */
    const val XR_SPATIAL_AUDIO: Boolean = false

    /**
     * 接触阴影接影地面(**批次二**,未实现):UNLIT+shadowMultiplier 隐形接影
     * 地面(C7 完整版,§3.6)。当前双眼 View 阴影默认关
     * (MainActivity KNOBS: eye shadows disabled),此开关只出现在 state 快照里。
     */
    const val XR_SHADOW_CATCHER: Boolean = false

    /** state 快照用的一行摘要。 */
    fun describe(): String =
        "passthrough=$XR_PASSTHROUGH spatialAudio=$XR_SPATIAL_AUDIO(批次二) " +
            "shadowCatcher=$XR_SHADOW_CATCHER(批次二)"
}
