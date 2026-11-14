package com.neethu.aiavatar_xr

/**
 * 面板页签清单正本(阶段2,docs/xr-app-feature-port-plan.md §5.2「分为对话/
 * 人物/动作表情/设置」):UiPanel 页签栏按钮、UiPanel.describe 回显与 XR_CMD
 * page 导航(后续分片接线)共用这一份清单,禁止各自硬编码页签文案/顺序。
 *
 * 纯 JVM(零 Android 依赖),PanelTabsTest 锁定清单/顺序/中文标签稳定。
 */
enum class PanelTab(
    /** 页签序号(0 起;XR_CMD page 导航的 index 与 [order] 对拍)。 */
    val order: Int,
    /** 中文标签(页签按钮文案 + state 回显)。 */
    val label: String,
) {
    CHAT(0, "对话"),
    CHARACTER(1, "人物"),
    MOTION(2, "动作表情"),
    SETTINGS(3, "设置");

    companion object {
        /** 页签清单(按 [order] 升序;面板打开的默认页 = 首签)。 */
        val ORDER: List<PanelTab> = entries.sortedBy { it.order }

        /** 页签总数(页容器/按钮数量;越界 index clamp 的上界)。 */
        val COUNT: Int = ORDER.size

        /** 越界 index 归一到合法页签(负数→首签,超尾→末签;页导航容错口径)。 */
        fun byIndexClamped(index: Int): PanelTab = ORDER[index.coerceIn(0, COUNT - 1)]

        /** 默认页(面板打开落在的页签)。 */
        fun first(): PanelTab = ORDER.first()
    }
}
