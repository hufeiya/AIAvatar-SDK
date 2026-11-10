plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// Package the existing demo model without maintaining a second 29 MB source copy.
val copyXrAvatar by tasks.registering(Sync::class) {
    from(rootProject.file("app/src/main/assets/vrms")) {
        include("Doubao_SideSweptBob_BlackHair_ARKit52_v4.vrm")
    }
    into(layout.buildDirectory.dir("generated/xrAssets/vrms"))
}

android {
    namespace = "com.neethu.aiavatar_xr"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.neethu.aiavatar_xr"  // docs §4.4 暂定包名,S0 后定案
        minSdk = 29                                // Pico OS = Android 10
        targetSdk = 29                             // PICO OpenXR 文档推荐 29
        versionCode = 1
        versionName = "0.1.0-s0"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/xrAssets"))
}

tasks.named("preBuild").configure { dependsOn(copyXrAvatar) }

dependencies {
    implementation(project(":avatar-xr"))
    // S0.2:XrStereoRenderer(C7 骨架)在 corelib,corelib 不依赖 OpenXR(§4.1 边界)
    implementation(project(":corelib"))
    // corelib 的 Filament 依赖是 implementation 不透出;xrapp 直接建 Engine(sharedContext)
    implementation("com.google.android.filament:filament-android:1.68.3")
    // Utils.init()(原生库加载,含 gltfio)在 filament-utils
    implementation("com.google.android.filament:filament-utils-android:1.68.3")
}
