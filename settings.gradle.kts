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
include(":avatar-orchestrator")
// XR(docs/xr-openxr-feasibility.md §4.1):OpenXR 全部关在 :avatar-xr,corelib 不依赖
include(":avatar-xr")
include(":xrapp")
