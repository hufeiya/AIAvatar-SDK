pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "AIAvatar-SDK"
include(":app")
include(":companion")
include(":corelib")
include(":avatar-ai-adapter")
// 跨端共享业务层(docs/xr-app-feature-port-plan.md §4):AI 配置/卡书/用例。
// 仅可依赖 SDK 模块(:avatar-orchestrator/:avatar-ai-adapter/:corelib),禁止依赖任一 application。
include(":avatar-companion")
include(":avatar-orchestrator")
// XR(docs/xr-openxr-feasibility.md §4.1):OpenXR 全部关在 :avatar-xr,corelib 不依赖
include(":avatar-xr")
include(":xrapp")
