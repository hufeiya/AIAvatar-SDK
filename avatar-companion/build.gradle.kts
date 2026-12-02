// 跨端共享业务层(docs/xr-app-feature-port-plan.md §4):AI 配置/校验、卡/书库、
// 卡绑定、上下文用例、拟人设置、会话装配策略。Android library,不引 Compose,
// 不持有 Filament/OpenXR 对象;仅可依赖 SDK 模块(:avatar-orchestrator/
// :avatar-ai-adapter/:corelib),禁止依赖 :app/:xrapp/:companion 等 application。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.neethu.avatarcompanion"
    compileSdk = 37

    defaultConfig {
        minSdk = 29
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    testOptions {
        // 迁入的共享类(如 prefs 编解码)在主代码路径上有 android.util.Log,
        // JVM 单测没有 mock,return default values 让 Log 变 no-op 而不是抛
        // RuntimeException(与 :avatar-orchestrator 同款处理)。
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // §4 依赖边界:仅 SDK 模块,禁止依赖 :app/:xrapp/:companion 等 application。
    // 三个依赖都经 api 暴露——AiProvider.sdk(ChatProvider)/createTtsAdapter
    // (TtsAdapter)/createTtsAdapter(lang: Lang) 都出现在本模块公开签名里
    // (与 :avatar-orchestrator 的 api 风格一致)。
    // orchestrator:ChatProvider/TtsEngine/facade 解析正本(resolveLlmModel/
    // asrProviderFor/edgeTtsTexts 等)、卡/书解析正本(CharacterCardStore/
    // LorebookParser)与 AIAvatarSdk.ChatConfig 装配货币
    api(project(":avatar-orchestrator"))
    // aiadapter:TTS 适配器工厂(Edge/OpenAI 兼容/火山/百炼)
    api(project(":avatar-ai-adapter"))
    // corelib:Lang(工厂文案语言参数)
    api(project(":corelib"))
    // 卡/书库的 Flow 状态(cardsFlow/entriesFlow/…)
    implementation(libs.kotlinx.coroutines.core)
    // 卡绑定/书索引/预置卡映射的 JSON 编解码(org.json 在 JVM 单测不可用,
    // 与 CardBindingsJson 的既有先例一致;输出与原 org.json 版逐字节同构)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
    // 用例与会话切换单测的虚拟时间/主线程调度(AvatarSession 播放回调经
    // Dispatchers.Main.immediate;与 :avatar-orchestrator 测试同款)
    testImplementation(libs.kotlinx.coroutines.test)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}
