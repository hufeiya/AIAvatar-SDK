package com.neethu.companion

/**
 * 功能红线开关：已实现但体验未达标、**暂时下线**的能力（与 app 模块同名
 * 开关保持一致，逐宿主各自声明——两模块无公共 home）。
 *
 * false = 硬关：无视用户已存储的偏好，挂载点接线原样保留，翻回 true 即
 * 整体恢复。每个开关注释写明下线日期与原因。
 */
internal object FeatureFlags {
    /**
     * 自主生命体整层（docs/autonomy-feasibility.md）：FSM 自主走动/活动决策
     * + 不定时问候 + 思考气泡。
     * 2026-11-05 下线：自主走动体验未达标，暂不可用（与 app 主应用同步）。
     */
    const val AUTONOMY: Boolean = false

    /**
     * 实时运镜（LLM `<cam:>` 标签协议；companion 无 CameraDirector，标签经
     * session → corelib 直接落机位）。2026-11-05 下线：自动运镜体验未达标，
     * 暂不可用（与 app 主应用同步）。手动拖动镜头不受影响。
     */
    const val CINEMATIC_CAMERA: Boolean = false
}
