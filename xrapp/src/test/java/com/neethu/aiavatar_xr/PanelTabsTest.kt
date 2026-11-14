package com.neethu.aiavatar_xr

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 面板页签清单纯 JVM 锁(阶段2,UiPanelTabs.kt):四页签清单/顺序/中文标签
 * 稳定;越界 index clamp 归一;id 与标签一一对应——XR_CMD page 导航按 index
 * 对拍这份正本,清单一改这里先红,防止页签栏/回显/导航三方口径漂移。
 */
class PanelTabsTest {

    @Test
    fun `four tabs in fixed order`() {
        assertEquals(
            listOf("CHAT", "CHARACTER", "MOTION", "SETTINGS"),
            PanelTab.ORDER.map { it.name })
        // order 与列表下标一致(XR_CMD page 导航的 index 语义)
        PanelTab.ORDER.forEachIndexed { index, tab -> assertEquals(index, tab.order) }
    }

    @Test
    fun `chinese labels are stable`() {
        assertEquals(
            listOf("对话", "人物", "动作表情", "设置"),
            PanelTab.ORDER.map { it.label })
    }

    @Test
    fun `out of range index clamps to nearest end`() {
        // 负数→首签,超尾→末签,合法 index 原样返回
        assertEquals(PanelTab.CHAT, PanelTab.byIndexClamped(-1))
        assertEquals(PanelTab.CHAT, PanelTab.byIndexClamped(-99))
        assertEquals(PanelTab.SETTINGS, PanelTab.byIndexClamped(PanelTab.COUNT))
        assertEquals(PanelTab.SETTINGS, PanelTab.byIndexClamped(99))
        PanelTab.ORDER.forEachIndexed { index, tab ->
            assertEquals(tab, PanelTab.byIndexClamped(index))
        }
    }

    @Test
    fun `tab ids and labels map one to one`() {
        val ids = PanelTab.ORDER.map { it.name }
        val labels = PanelTab.ORDER.map { it.label }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(labels.size, labels.toSet().size)
        assertEquals(PanelTab.COUNT, ids.size)
        // id→标签一一对应(page 导航回显对拍:同 id 必得同标签)
        assertEquals(ids.size, ids.zip(labels).toMap().size)
    }
}
