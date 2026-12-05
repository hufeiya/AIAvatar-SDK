package com.neethu.aiavatar_sdk

/**
 * 功能红线开关：已实现但体验未达标、**暂时下线**的能力。
 *
 * false = 硬关：无视用户已存储的偏好（设置页入口同步隐藏），各挂载点接线
 * 原样保留，翻回 true 即整体恢复，无需重改接线。每个开关注释写明下线日期
 * 与原因，修复达标后翻开关即可。
 */
internal object FeatureFlags {
    /**
     * 自主生命体整层（docs/autonomy-feasibility.md）：FSM 自主走动/活动决策
     * + 不定时问候 + 思考气泡（app 与 companion 两个宿主同源）。
     * 2026-11-05 下线：自主走动体验未达标，暂不可用。
     */
    const val AUTONOMY: Boolean = false

    /**
     * 实时运镜（docs/cinematic-camera-feasibility.md，[CameraDirector] +
     * ShotSolver）：LLM `<cam:>` 标签 + 走动/说话事件自动切镜 + 0.5s 监督
     * 重取景。2026-11-05 下线：自动运镜体验未达标（躺姿顶拍盖脸、solver 空
     * 解回落死循环两已知缺陷未修），暂不可用。
     *
     * 走路时沿用当前方位的基础跟拍仍可用。手动相机操作完整保留（拖动/捏合、视角 FAB、
     * ai_cmd camera_shot 仍走 Solver 落位）；双人脱口秀舞台的
     * DebateCameraDirector 是独立驱动链，不受本开关影响。
     */
    const val CINEMATIC_CAMERA: Boolean = false
}
