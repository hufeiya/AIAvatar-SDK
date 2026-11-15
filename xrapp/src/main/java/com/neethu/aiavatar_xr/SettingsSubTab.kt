package com.neethu.aiavatar_xr

/**
 * 设置页子页签清单正本(分片1;docs/xr-app-feature-port-plan.md §5.2「设置内
 * 再分 AI、世界书、上下文、拟人感」):UiPanel 设置页容器内的子导航按钮、
 * 子页容器与 describe 回显共用这一份清单,禁止各自硬编码子页文案/顺序——与
 * [PanelTab](顶层四页签)同款正本纪律。
 *
 * 分片1 接线范围:AI(既有表单逐位保留)+ 上下文([UiPanelContextPage]);世界书
 * 归分片5、拟人感归阶段4,两子页先落占位文案。
 *
 * 纯 JVM(零 Android 依赖),[SettingsSubTabTest] 锁定清单/顺序/中文标签稳定。
 */
enum class SettingsSubTab(
    /** 子页序号(0 起;子页容器/按钮数量与 [order] 对拍)。 */
    val order: Int,
    /** 中文标签(子导航按钮文案)。 */
    val label: String,
) {
    AI(0, "AI"),
    LOREBOOK(1, "世界书"),
    CONTEXT(2, "上下文"),
    PERSONA(3, "拟人感"),
    ;

    companion object {
        /** 子页清单(按 [order] 升序;进设置页默认落在首子页 = AI)。 */
        val ORDER: List<SettingsSubTab> = entries.sortedBy { it.order }

        /** 子页总数(子容器/按钮数量;越界 index clamp 的上界)。 */
        val COUNT: Int = ORDER.size

        /** 越界 index 归一到合法子页(负数→首子页,超尾→末子页;容错口径)。 */
        fun byIndexClamped(index: Int): SettingsSubTab =
            ORDER[index.coerceIn(0, COUNT - 1)]

        /** 默认子页(进设置页落在的子页,现行为 = AI 表单)。 */
        fun first(): SettingsSubTab = ORDER.first()
    }
}
