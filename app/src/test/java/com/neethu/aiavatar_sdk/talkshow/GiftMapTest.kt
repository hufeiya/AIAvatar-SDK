package com.neethu.aiavatar_sdk.talkshow

import com.neethu.orchestrator.talkshow.TalkShowConfigDto
import com.neethu.orchestrator.talkshow.TalkShowConfigValidator
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * gift_map.json 资产门禁（docs/talkshow-feasibility.md §5.3/§9/§13）：真实资产走
 * [TalkShowSettings.readGiftRules] 同款宽松解析（逐条 decode，坏规则跳过）→ 组进
 * 最小合法双人配置 → [TalkShowConfigValidator.validate] 必须零 issue。拦住规则
 * 字段取值越界（如 priority:"normal"，校验器仅认 null/high——越界会在运行期被
 * TalkShowEngine.load 拒载、整场直播装配不起来）上线前先红。工作目录 = app/
 * （ActivitiesAssetsTest 同款惯例）。
 */
class GiftMapTest {

    private fun assetFile(rel: String) = File("src/main/assets/$rel")

    /** TalkShowSettings.readGiftRules 同款解析（assetJson 宽松 + 坏规则跳过）。 */
    private fun giftRules(): List<TalkShowConfigDto.GiftRule> {
        val assetJson = Json { ignoreUnknownKeys = true }
        val rules = Json.parseToJsonElement(assetFile("talkshow/gift_map.json").readText(Charsets.UTF_8))
            .jsonObject["rules"]?.jsonArray ?: error("gift_map.json 缺 rules 数组")
        return rules.mapIndexedNotNull { index, element ->
            runCatching { assetJson.decodeFromString<TalkShowConfigDto.GiftRule>(element.toString()) }
                .getOrNull()
        }
    }

    @Test
    fun `real gift map parses and passes the config validator with zero issues`() {
        val rules = giftRules()
        assertTrue("gift_map.json 至少要解析出一条规则（解析全坏 = 礼物走无映射兜底）", rules.isNotEmpty())
        val dto = TalkShowConfigDto(
            showId = "gift_map_gate",
            hosts = listOf(
                TalkShowConfigDto.HostDto(name = "主持人A", model = "asset:gate_a.vrm"),
                TalkShowConfigDto.HostDto(name = "主持人B", model = "asset:gate_b.vrm"),
            ),
            giftRules = rules,
        )
        val issues = TalkShowConfigValidator.validate(dto)
        assertEquals("真实资产必须零校验 issue（TalkShowEngine.load 会拒载）: $issues", 0, issues.size)
    }
}
