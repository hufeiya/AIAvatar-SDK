package com.neethu.avatarcompanion.card

import com.neethu.avatarcompanion.ai.InMemorySharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 卡级绑定行为等价测试(P2-3 语义锁):字段级合并(为空沿用既有绑定值)、
 * 「卡绑定字段为空沿用全局值」生效规则、全空清除、JSON 格式锁与脏数据容错。
 */
class CardBindingsTest {

    @Test
    fun `update merges field by field - empty fields keep previous binding values`() {
        val prefs = InMemorySharedPreferences()
        val bindings = CardBindings(prefs)

        bindings.update("a.png", CardBinding(voice = "ann", greetingIndex = 2))
        bindings.update("a.png", CardBinding(modelFile = "A.vrm"))

        val bound = bindings.forCard("a.png")!!
        assertEquals("ann", bound.voice)
        assertEquals("A.vrm", bound.modelFile)
        assertEquals(2, bound.greetingIndex)
    }

    @Test
    fun `binding field left empty falls back to global value`() {
        // 生效值规则(boundOrGlobal):绑定非空用绑定,为空/空白沿用全局
        assertEquals("全局音色", boundOrGlobal(null, "全局音色"))
        assertEquals("全局音色", boundOrGlobal("", "全局音色"))
        assertEquals("绑定音色", boundOrGlobal("绑定音色", "全局音色"))
        assertNull(boundOrGlobal(null, null))
        // 没绑定过的卡:forCard = null → 宿主保持全局设置不动
        val bindings = CardBindings(InMemorySharedPreferences())
        assertNull(bindings.forCard("other.png"))
        assertNull(bindings.forCard(null))
    }

    @Test
    fun `all-empty update merges to previous values and never creates blank entries`() {
        val prefs = InMemorySharedPreferences()
        val bindings = CardBindings(prefs)
        // 无既有绑定时全空 update:合并后仍全空 → 不新增条目(仅空表落盘)
        bindings.update("b.png", CardBinding())
        assertNull(bindings.forCard("b.png"))
        assertEquals("{}", prefs.map["ai_card_bindings"])
        // 有既有绑定时全空 update:字段合并保留原值(原实现 merge-first 语义)
        bindings.update("a.png", CardBinding(voice = "v"))
        bindings.update("a.png", CardBinding())
        assertEquals(CardBinding(voice = "v"), bindings.forCard("a.png"))
    }

    @Test
    fun `remove only persists when an entry was removed`() {
        val prefs = InMemorySharedPreferences()
        val bindings = CardBindings(prefs)

        bindings.remove("missing.png")
        assertFalse(prefs.map.containsKey("ai_card_bindings"))

        bindings.update("a.png", CardBinding(voice = "v"))
        bindings.remove("a.png")
        assertEquals("{}", prefs.map["ai_card_bindings"])
    }

    @Test
    fun `json format lock - compact object keyed by file name, blank dropped`() {
        val map = linkedMapOf(
            "a.png" to CardBinding(voice = "ann", modelFile = "A.vrm", greetingIndex = 0),
            "b.json" to CardBinding(greetingIndex = 1),
            "empty.png" to CardBinding(),
        )
        assertEquals(
            """{"a.png":{"voice":"ann","modelFile":"A.vrm","greetingIndex":0},""" +
                """"b.json":{"greetingIndex":1}}""",
            CardBindingsJson.toJson(map),
        )
        assertEquals(map - "empty.png", CardBindingsJson.fromJson(CardBindingsJson.toJson(map)))
    }

    @Test
    fun `corrupt json and missing fields read safely`() {
        assertTrue(CardBindingsJson.fromJson(null).isEmpty())
        assertTrue(CardBindingsJson.fromJson("").isEmpty())
        assertTrue(CardBindingsJson.fromJson("{not json").isEmpty())
        assertTrue(CardBindingsJson.fromJson("[1,2,3]").isEmpty())
        val b = CardBindingsJson.fromJson("""{"a.png": {"voice": "ann"}}""").getValue("a.png")
        assertEquals("ann", b.voice)
        assertNull(b.modelFile)
        assertNull(b.greetingIndex)
    }

    @Test
    fun `bindingsFlow mirrors updates and removals`() {
        val bindings = CardBindings(InMemorySharedPreferences())
        bindings.update("a.png", CardBinding(voice = "v"))
        assertEquals(mapOf("a.png" to CardBinding(voice = "v")), bindings.bindingsFlow.value)
        bindings.remove("a.png")
        assertTrue(bindings.bindingsFlow.value.isEmpty())
        assertEquals(bindings.bindingsFlow.value, bindings.bindings)
    }
}
