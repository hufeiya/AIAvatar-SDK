package com.neethu.aiavatar_sdk

/**
 * 预置卡正本已迁 :avatar-companion(docs/xr-app-feature-port-plan.md §4.2,
 * com.neethu.avatarcompanion.card):assets/cards 读取、导入去重映射
 * (`ai_preset_cards`)与提示词人工编辑覆盖(`ai_card_prompt_overrides`)
 * 的键名与 JSON 格式不变。
 */
internal typealias PresetCard = com.neethu.avatarcompanion.card.PresetCard
internal typealias PresetCardLibrary = com.neethu.avatarcompanion.card.PresetCardLibrary
internal typealias PresetCardImport = com.neethu.avatarcompanion.card.PresetCardImport
internal typealias CardPromptOverrides = com.neethu.avatarcompanion.card.CardPromptOverrides
