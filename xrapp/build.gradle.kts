plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// Package the existing demo model without maintaining a second 29 MB source copy.
// P1(评审①)加打包走动步态 VRMA:与手机端默认走步正本同文件
// (app SceneMetaParser.DEFAULT_WALK_CLIP),无步态 = walkToStage/comeToUser
// NO_GAIT 拒绝(MainActivity.WALK_GAIT_ASSET 与此一致)。
val copyXrAvatar by tasks.registering(Sync::class) {
    from(rootProject.file("app/src/main/assets/vrms")) {
        include("Doubao_SideSweptBob_BlackHair_ARKit52_v4.vrm")
        into("vrms")
    }
    from(rootProject.file("app/src/main/assets/animations")) {
        include("Female Normal Walk.vrma")
        // P2 挥手回应(XrInteraction.WAVE_ANIM_ASSET):识别到挥手挂 play_anim 链
        include("Greeting While Standing.vrma")
        into("animations")
    }
    into(layout.buildDirectory.dir("generated/xrAssets"))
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
    // P1 任务 1(接大脑):AvatarSession 在 orchestrator;其 api 链带上
    // avatar-ai-adapter(LLM/TTS/ASR 适配器)与 corelib,协程经 api 暴露
    implementation(project(":avatar-orchestrator"))
    // §4.1:XrBrainHost.buildTtsAdapter 委托共享 TTS 适配器工厂(createTtsAdapter);
    // XrAiPrefs 键位读取不动,xr_anchor_book_v1 锚点书仍在 XR 自己的存储
    implementation(project(":avatar-companion"))
    // corelib 的 Filament 依赖是 implementation 不透出;xrapp 直接建 Engine(sharedContext)
    implementation("com.google.android.filament:filament-android:1.68.3")
    // Utils.init()(原生库加载,含 gltfio)在 filament-utils
    implementation("com.google.android.filament:filament-utils-android:1.68.3")
    // P2 C3 纯 JVM 单测(XrFreeDialogFsmTest/XrAnchorBookTest),与各模块同款 junit4
    testImplementation(libs.junit)
}
