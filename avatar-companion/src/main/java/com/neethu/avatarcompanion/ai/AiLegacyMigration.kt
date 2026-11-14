package com.neethu.avatarcompanion.ai

/**
 * 旧版 prefs 迁移纯函数（docs/xr-app-feature-port-plan.md §4「旧版单 Key、
 * baseUrl 和火山双 Key 拆分迁移须原样保留并用旧数据验证」）——从 :app
 * AiProviders.kt 逐位迁入，两个函数体零改动。
 */

/** 旧版 prefs 只有 baseUrl；按端点推断服务商（迁移用，纯函数可测）。 */
fun inferProviderFromBaseUrl(baseUrl: String): AiProvider = when {
    baseUrl.contains("volces.com", ignoreCase = true) -> AiProvider.VOLCANO
    baseUrl.contains("openrouter.ai", ignoreCase = true) -> AiProvider.OPENROUTER
    baseUrl.contains("deepseek.com", ignoreCase = true) -> AiProvider.DEEPSEEK
    baseUrl.contains("aliyuncs.com", ignoreCase = true) -> AiProvider.BAILIAN
    else -> AiProvider.SILICONFLOW
}

/**
 * 旧版只有一个「火山引擎 API Key」字段（单字段时代两把 key 填过哪把算哪把）；
 * 拆分为方舟（大模型）/豆包语音（合成）两个字段时按 key 形态归类——
 * 方舟 key 带 `ark-` 前缀，豆包语音 key 是 UUID 形。返回 (大模型key, 语音key)。
 */
fun splitLegacyVolcanoKey(legacy: String): Pair<String, String> {
    val v = legacy.trim()
    return if (v.startsWith("ark-", ignoreCase = true)) v to "" else "" to v
}
