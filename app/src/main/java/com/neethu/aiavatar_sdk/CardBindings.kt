package com.neethu.aiavatar_sdk

/**
 * 卡级绑定正本已迁 :avatar-companion(docs/xr-app-feature-port-plan.md §4.2,
 * com.neethu.avatarcompanion.card):键名 `ai_card_bindings` 与 JSON 字段
 * (voice/modelFile/greetingIndex)不变;共享层新增 bindingsFlow 状态流与
 * [boundOrGlobal] 生效值规则(绑定字段为空沿用全局值)。
 */
typealias CardBinding = com.neethu.avatarcompanion.card.CardBinding
typealias CardBindingsJson = com.neethu.avatarcompanion.card.CardBindingsJson
typealias CardBindings = com.neethu.avatarcompanion.card.CardBindings
