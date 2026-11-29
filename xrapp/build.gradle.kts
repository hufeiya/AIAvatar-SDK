plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// Package the existing demo model without maintaining a second 29 MB source copy.
// P1(评审①)加打包走动步态 VRMA:与手机端默认走步正本同文件
// (app SceneMetaParser.DEFAULT_WALK_CLIP),无步态 = walkToStage/comeToUser
// NO_GAIT 拒绝(MainActivity.WALK_GAIT_ASSET 与此一致)。
//
// ── XR 打包资产正本与体积/授权预算(分片2 落档,结题文档登记位)──────────────
// 正本:app/src/main/assets/vrms(app/src/main/assets/animations)单一来源,
// XR 经本 copyXrAvatar 引用同一源文件——「两端产物同一份源」由 gradle copy
// 保证,不迁独立源目录(对计划 §4 公共资产行/§7 阶段3 行的决策变更,理由=
// 免第二正本漂移,回退条件=两端模型清单不再重合时另立源目录)。
// 体积预算(方案分片2):每增一模型 APK 增量 ≤25MB,XR 打包模型总数 ≤3。
//   当前 2 模型 = 默认 25MB(HatsuneMikuNT.vrm,2026-11-28 用户指定换默认
//   人物;止丸式初音ミクNT,VRM 0.x,53 骨全 humanoid,A/I/U/E/O 0.x 口型名
//   走 VrmExpressionManager 归一,无弹簧骨=发丝静态)+ 第二模型 18MB
//   (4705834820915235427.vrm,既有 4 个 VRM 中最小;load_model 切换链真机
//   冒烟的切换目标,不影响切换机制)。
// 授权:既有 4 文件沿用 app/src/main/assets/vrms 正本(120MB 已随手机 APK
// 出货);Miku 为 XR 换默认新增来源(止丸/tomaru_o,模型 Redistribution_
// Prohibited+piapro 角色利用规约,本地/个人使用,公开分发前须替换或取得
// 授权),XR 打包为 25MB 增量。
// 运行时对应:XrCommands.load_model 做 assets.list("vrms") 全集校验,
// MainActivity.VRM_ASSET 为默认/兜底模型。
val copyXrAvatar by tasks.registering(Sync::class) {
    from(rootProject.file("app/src/main/assets/vrms")) {
        include("HatsuneMikuNT.vrm")
        // 分片2:第二模型(load_model 切换链真机冒烟的切换目标)
        include("4705834820915235427.vrm")
        into("vrms")
    }
    from(rootProject.file("app/src/main/assets/animations")) {
        include("Female Normal Walk.vrma")
        // P2 挥手回应(XrInteraction.WAVE_ANIM_ASSET):识别到挥手经 one-shot
        // 播放(播完自然回待机;阶段4 起 onWaveGreet 改 XrMotionControl.playOneShotByAsset)
        include("Greeting While Standing.vrma")
        // 阶段4(S5):一次/循环动作演示集四件,LLM <act:> 目录与 panel motion
        // list 白名单随之扩充(XR 打包 animations 全集=Neutral Idle/Female
        // Normal Walk/Greeting While Standing+本四件,即 7 件;xrapp 自有
        // assets/animations/Neutral Idle.vrma 不在本 copy 段,经 src/main/assets
        // 打包,恒为待机默认正本)。
        // 体积(源文件实测字节):Being Thankful While Standing 88,436 B、
        // Dismissing With Back Hand 51,688 B、Celebrating After A Win 201,332 B、
        // Afoxe Samba Reggae Dance 430,316 B,合计 771,772 B(≈0.77 MB)——远低
        // 于 ≤25MB/模型增量预算,不新增模型。
        // 授权:沿用 app/src/main/assets/animations 正本(已随手机 APK 出货的
        // 既有授权口径,XR 经 gradle copy 引用同一源文件,不迁独立源目录)。
        include("Being Thankful While Standing.vrma")
        include("Dismissing With Back Hand.vrma")
        include("Celebrating After A Win.vrma")
        include("Afoxe Samba Reggae Dance.vrma")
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
