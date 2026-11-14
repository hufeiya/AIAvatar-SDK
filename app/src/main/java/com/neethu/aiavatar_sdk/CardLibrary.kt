package com.neethu.aiavatar_sdk

/**
 * 人物卡库正本已迁 :avatar-companion(docs/xr-app-feature-port-plan.md §4.2,
 * com.neethu.avatarcompanion.card.CardLibrary):Flow 状态(cardsFlow/
 * activeFileFlow)与导入结果类型(成功/缺文件/解析失败)在共享层;键名
 * ai_cards/ai_active_card、索引格式(纯文件名数组)、落盘 filesDir/cards 与
 * 「卡字节不重写」铁律均逐位保持。导入(op)返回 LibraryResult,宿主调用点
 * 以 getOrNull 映回原 nullable 语义(仅 DemoUiState 的两个导入入口)。
 */
internal typealias CardLibrary = com.neethu.avatarcompanion.card.CardLibrary
