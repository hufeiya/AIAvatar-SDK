package com.neethu.aiavatar_sdk

/**
 * 世界书库正本已迁 :avatar-companion(docs/xr-app-feature-port-plan.md §4.2,
 * com.neethu.avatarcompanion.card.LorebookLibrary):Flow 状态(entriesFlow/
 * cardBindingsFlow/globalFileFlow/enabledFlow)与导入结果类型在共享层;键名
 * lorebook_index/lorebook_bindings/lorebook_global/lorebook_enabled、索引格式
 * ([{"file":..,"source":..}])与落盘 filesDir/lorebooks 均逐位保持。
 * [LorebookLibrary.import] 返回 LibraryResult,宿主调用点(仅
 * DemoUiState.importLorebookBytes)以 getOrNull 映回原 nullable 语义。
 */
internal typealias LorebookLibrary = com.neethu.avatarcompanion.card.LorebookLibrary

/** 嵌套条目类型(Kotlin typealias 不能穿透访问嵌套类,宿主侧显式别名)。 */
internal typealias LorebookLibraryEntry = com.neethu.avatarcompanion.card.LorebookLibrary.Entry
