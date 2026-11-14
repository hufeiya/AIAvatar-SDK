package com.neethu.avatarcompanion

/**
 * `:avatar-companion` 模块骨架占位(docs/xr-app-feature-port-plan.md §4)。
 *
 * 本模块承载跨端共享的 AI 配置/校验、卡/书库、卡绑定、上下文用例、
 * 拟人设置与会话装配策略;当前骨架阶段仅留占位,真实共享层将随迁移任务
 * 陆续迁入。Android library:不引 Compose/UI,不持有 Filament/OpenXR 对象,
 * 只可依赖 SDK 模块(:avatar-orchestrator/:avatar-ai-adapter/:corelib)。
 */
object AvatarCompanion {
    /** 模块标识,骨架阶段占位。 */
    const val MODULE_NAME: String = "avatar-companion"
}
