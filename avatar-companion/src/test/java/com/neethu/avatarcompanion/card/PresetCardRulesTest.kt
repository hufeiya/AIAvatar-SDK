package com.neethu.avatarcompanion.card

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 预置卡纯规则(随 :app PresetCardsTest 同款语义随迁共享层):导入去重映射
 * (`ai_preset_cards`)与人物卡提示词覆盖(`ai_card_prompt_overrides`)。
 */
class PresetCardRulesTest {

    @Test
    fun `preset import - unmapped asset needs import`() {
        val (existing, map) = PresetCardImport.resolve(null, "cards/preset_xiaoman.png", setOf())
        assertNull(existing)
        assertEquals("{}", map)
    }

    @Test
    fun `preset import - mapped and present reuses without reimport`() {
        val map = PresetCardImport.record(null, "cards/preset_xiaoman.png", "林小满_ab12cd34.png")
        val (existing, newMap) = PresetCardImport.resolve(
            map, "cards/preset_xiaoman.png", setOf("林小满_ab12cd34.png"),
        )
        assertEquals("林小满_ab12cd34.png", existing)
        assertEquals(map, newMap)
    }

    @Test
    fun `preset import - stale mapping dropped and reverse lookup works`() {
        val map = PresetCardImport.record(null, "cards/preset_suisui.png", "岁岁_99aa99aa.png")
        val (existing, newMap) = PresetCardImport.resolve(map, "cards/preset_suisui.png", setOf("别的卡.png"))
        assertNull(existing)
        assertEquals("{}", newMap)
        assertEquals("cards/preset_suisui.png", PresetCardImport.reverseGet(map, "岁岁_99aa99aa.png"))
        assertNull(PresetCardImport.reverseGet(map, "手工导入.png"))
        assertNull(PresetCardImport.reverseGet(map, null))
    }

    @Test
    fun `prompt override - set get clear round trip`() {
        var json: String? = null
        assertNull(CardPromptOverrides.get(json, "a.png"))

        json = CardPromptOverrides.set(json, "a.png", "自定义人设")
        assertEquals("自定义人设", CardPromptOverrides.get(json, "a.png"))
        assertNull(CardPromptOverrides.get(json, "b.png"))

        json = CardPromptOverrides.set(json, "a.png", null)
        assertEquals("{}", json)
        assertNull(CardPromptOverrides.get(json, "a.png"))
    }

    @Test
    fun `prompt override - empty text clears and corrupt json is safe`() {
        val json = CardPromptOverrides.set(null, "a.png", "  ")
        assertNull(CardPromptOverrides.get(json, "a.png"))
        assertNull(CardPromptOverrides.get("corrupt{", "a.png"))
        assertNull(CardPromptOverrides.get("""{"a.png":"覆盖"}""", null))
    }
}
