package com.neethu.aiavatar_xr

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 设置子页签清单纯 JVM 锁(分片1,SettingsSubTab.kt;对拍 PanelTabsTest 风格):
 * 四子页清单/顺序/中文标签稳定;越界 index clamp 归一;id 与标签一一对应——
 * UiPanel 设置页子导航按钮/子容器与后续 describe 回显共用这份正本,清单一改
 * 这里先红,防止子导航三方口径漂移。
 */
class SettingsSubTabTest {

    @Test
    fun `four sub tabs in fixed order`() {
        assertEquals(
            listOf("AI", "LOREBOOK", "CONTEXT", "PERSONA"),
            SettingsSubTab.ORDER.map { it.name })
        // order 与列表下标一致(子页容器/按钮数量与这份正本对拍)
        SettingsSubTab.ORDER.forEachIndexed { index, sub -> assertEquals(index, sub.order) }
    }

    @Test
    fun `chinese labels are stable`() {
        // §5.2「设置内再分 AI、世界书、上下文、拟人感」的正本顺序
        assertEquals(
            listOf("AI", "世界书", "上下文", "拟人感"),
            SettingsSubTab.ORDER.map { it.label })
    }

    @Test
    fun `out of range index clamps to nearest end`() {
        // 负数→首子页,超尾→末子页,合法 index 原样返回
        assertEquals(SettingsSubTab.AI, SettingsSubTab.byIndexClamped(-1))
        assertEquals(SettingsSubTab.AI, SettingsSubTab.byIndexClamped(-99))
        assertEquals(SettingsSubTab.PERSONA, SettingsSubTab.byIndexClamped(SettingsSubTab.COUNT))
        assertEquals(SettingsSubTab.PERSONA, SettingsSubTab.byIndexClamped(99))
        SettingsSubTab.ORDER.forEachIndexed { index, sub ->
            assertEquals(sub, SettingsSubTab.byIndexClamped(index))
        }
    }

    @Test
    fun `sub tab ids and labels map one to one`() {
        val ids = SettingsSubTab.ORDER.map { it.name }
        val labels = SettingsSubTab.ORDER.map { it.label }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(labels.size, labels.toSet().size)
        assertEquals(SettingsSubTab.COUNT, ids.size)
        // id→标签一一对应(子导航回显对拍:同 id 必得同标签)
        assertEquals(ids.size, ids.zip(labels).toMap().size)
        // 默认子页 = 首子页 AI(进设置页行为与子导航引入前逐位一致)
        assertEquals(SettingsSubTab.AI, SettingsSubTab.first())
    }
}
