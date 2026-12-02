plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.neethu.avatarxr"
    compileSdk = 37
    ndkVersion = "27.0.12077973"  // 本机已装,任务指定

    defaultConfig {
        minSdk = 29
        ndk {
            // Pico 4 = 骁龙 XR2 Gen1,只出 64 位(docs/xr-openxr-feasibility.md §4.3)
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                arguments += "-DANDROID_STL=c++_shared"
            }
        }
    }

    buildFeatures {
        prefab = true
    }

    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    testImplementation(libs.junit)
    // Khronos 官方 OpenXR loader(pure-native prefab AAR,无 Java 类需要初始化)。
    // 版本与 runtime 解耦:请求 API 版本用 XR_API_VERSION_1_0 匹配 Pico runtime。
    // 若 Pico 上拿不到 runtime(S0.1 实测),退路是 PICO OpenXR SDK 自带 loader。
    implementation("org.khronos.openxr:openxr_loader_for_android:1.1.65")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}
