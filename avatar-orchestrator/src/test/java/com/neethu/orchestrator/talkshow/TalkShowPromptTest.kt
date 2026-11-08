package com.neethu.orchestrator.talkshow

import com.neethu.aiadapter.api.LlmAdapter
import com.neethu.aiadapter.model.ChatMessage
import com.neethu.aiadapter.model.LlmConfig
import com.neethu.aiadapter.model.LlmStreamEvent
import com.neethu.orchestrator.talkshow.TalkShowConfigDto.HostDto
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * prompt 组装与清洗验证（docs/talkshow-feasibility.md §7 门禁）：
 * 互听注入（搭档最近发言高权重段）/ 弹幕墙截断（≤6 条）/ 清洗（剥思考、
 * 括号动作、Markdown，保留 <emo:> 行内情绪标签，超长句末钳制）。
 */
class TalkShowPromptTest {

    private val host = HostDto(name = "阿豆", persona = "捧哏担当，接梗稳", context = "双十一带货专场")
    private val partner = HostDto(name = "小七", persona = "逗哏担当，嘴皮子溜")

    private fun request(
        kind: TurnKind = TurnKind.CHAT,
        role: LineRole = LineRole.LEAD,
        wall: List<WallItem> = emptyList(),
        partnerLastLine: String? = null,
        recent: List<TranscriptEntry> = emptyList(),
        topic: String? = null,
    ) = LineRequest(
        turnId = 7L, epoch = 1L,
        hostId = TalkShowIds.A, hostName = host.name,
        partnerId = TalkShowIds.B, partnerName = partner.name,
        kind = kind, role = role,
        topic = topic, wall = wall, partnerLastLine = partnerLastLine, recent = recent,
    )

    private fun userText(messages: List<ChatMessage>): String = messages[1].content

    // ── 互听注入 ────────────────────────────────────────────────────────

    @Test
    fun `互听注入_搭档最近发言以高权重段落进user消息`() {
        val messages = TalkShowPrompt.messages(host, partner, request(partnerLastLine = "刚才这个梗也太离谱了"))
        val user = userText(messages)
        assertTrue(user.contains("搭档最近发言"))
        assertTrue(user.contains("小七：刚才这个梗也太离谱了"))
        assertTrue(user.contains("禁止复述"))
        // system 声明搭档身份与接话纪律
        val system = messages[0].content
        assertTrue(system.contains("搭档是「小七」"))
        assertTrue(system.contains("禁止复述搭档的话"))
    }

    @Test
    fun `无搭档发言时不输出互听段落`() {
        val messages = TalkShowPrompt.messages(host, partner, request())
        assertFalse(userText(messages).contains("搭档最近发言"))
    }

    @Test
    fun `react角色任务标注接话_lead标注主讲`() {
        assertTrue(userText(TalkShowPrompt.messages(host, partner, request(role = LineRole.REACT))).contains("（接搭档的话）"))
        assertTrue(userText(TalkShowPrompt.messages(host, partner, request(role = LineRole.LEAD))).contains("（主讲）"))
    }

    // ── 弹幕墙截断 ──────────────────────────────────────────────────────

    @Test
    fun `弹幕墙最多六条_超出部分截断`() {
        val wall = (1..8).map { WallItem("用户$it", "弹幕内容$it") }
        val user = userText(TalkShowPrompt.messages(host, partner, request(wall = wall)))
        assertTrue(user.contains("6. 用户6：弹幕内容6"))
        assertFalse(user.contains("7. 用户7"))
        assertFalse(user.contains("8. 用户8"))
    }

    @Test
    fun `任务上下文齐全_话题礼物点赞与transcript摘要`() {
        val recent = listOf(
            TranscriptEntry(1, 1, 1, TalkShowIds.A, TurnKind.CHAT, LineRole.LEAD, "开场白", TalkShowTranscriptStatus.PLAYED, null, 100),
            TranscriptEntry(2, 1, 1, TalkShowIds.B, TurnKind.CHAT, LineRole.REACT, "接话内容", TalkShowTranscriptStatus.PLAYED, null, 100),
        )
        val user = userText(TalkShowPrompt.messages(host, partner, request(
            kind = TurnKind.GIFT_THANKS, role = LineRole.LEAD,
            recent = recent,
        ).copy(topic = "周末计划", giftUser = "土豪哥", giftName = "嘉年华", giftCount = 1)))
        assertTrue(user.contains("礼物答谢（主讲）"))
        assertTrue(user.contains("本场话题：周末计划"))
        assertTrue(user.contains("土豪哥 送出 嘉年华 x1"))
        assertTrue(user.contains("阿豆：开场白"))
        assertTrue(user.contains("小七：接话内容"))
    }

    @Test
    fun `system携带人设上下文字数纪律与情绪清单`() {
        val system = TalkShowPrompt.messages(host, partner, request())[0].content
        assertTrue(system.contains("人设与口吻：捧哏担当"))
        assertTrue(system.contains("直播间上下文：双十一带货专场"))
        assertTrue(system.contains("不能超过${TalkShowPrompt.MAX_LINE_CHARS}字"))
        assertTrue(system.contains("<emo:名字:强度>"))
        TalkShowPrompt.EMOTION_NAMES.forEach { assertTrue("缺情绪 $it", system.contains(it)) }
        assertTrue(system.contains("只输出可直接朗读的台词"))
    }

    // ── 清洗 ────────────────────────────────────────────────────────────

    @Test
    fun `清洗剥除think括号动作与Markdown`() {
        val cleaned = TalkShowPrompt.clean("<think>推理过程</think>（笑）<b>哈喽</b>【摆手】*大家好* #直播 大家好呀")
        assertFalse(cleaned.contains("推理过程"))
        assertFalse(cleaned.contains("（笑）"))
        assertFalse(cleaned.contains("【摆手】"))
        assertFalse(cleaned.contains("<b>"))
        assertFalse(cleaned.contains("**"))
        assertFalse(cleaned.contains("#"))
        assertTrue(cleaned.contains("哈喽"))
        assertTrue(cleaned.contains("大家好"))
    }

    @Test
    fun `清洗保留emo行内情绪标签_且不计入字数`() {
        val line = "<emo:happy:0.8>谢谢老板的嘉年华！"
        assertEquals(line, TalkShowPrompt.clean(line))
        // 44 个可朗读字 + 标签：标签不计入字数，不触发钳制
        val tagged = "<emo:happy:0.8>" + "好".repeat(47) + "！"
        assertEquals(tagged, TalkShowPrompt.clean(tagged))
    }

    @Test
    fun `清洗按可朗读字数钳制_句末边界截断`() {
        val long = "一二三四五六七八九十壹贰叁肆伍陆柒捌玖拾。" + "子丑寅卯辰巳午未申酉戌亥".repeat(3) + "完"
        val cleaned = TalkShowPrompt.clean(long)
        val spoken = cleaned.replace(Regex("<emo:[^>]*>"), "")
        assertTrue("钳制后 ${spoken.length} 字", spoken.length <= TalkShowPrompt.MAX_LINE_CHARS)
        assertTrue(cleaned.endsWith("。"))
    }

    @Test
    fun `清洗剥除角色名前缀与引号`() {
        assertEquals("大家好", TalkShowPrompt.clean("阿豆：\"大家好\"", speakerName = "阿豆"))
    }

    @Test
    fun `清洗后为空返回空串_引擎侧据此走兜底`() {
        assertEquals("", TalkShowPrompt.clean("<think>只有思考</think>"))
        assertEquals("", TalkShowPrompt.clean("（鼓掌）（鞠躬）"))
    }

    // ── generate 缝 ─────────────────────────────────────────────────────

    private class FakeLlmAdapter(private val reply: String) : LlmAdapter {
        val seenConfigs = mutableListOf<LlmConfig>()
        val seenMessages = mutableListOf<List<ChatMessage>>()

        override fun streamChat(messages: List<ChatMessage>, config: LlmConfig) = flowOf(
            LlmStreamEvent.TextDelta(reply),
            LlmStreamEvent.Finish("stop"),
        ).also { seenConfigs += config; seenMessages += messages }
    }

    @Test
    fun `generate采集流式输出并清洗角色名前缀`() = runTest {
        val adapter = FakeLlmAdapter("阿豆：<emo:happy:0.8>家人们晚上好啊！")
        val line = TalkShowPrompt.generate(adapter, TalkShowPrompt.LlmParams("http://x", "key", "model"), host, partner, request())
        assertEquals("<emo:happy:0.8>家人们晚上好啊！", line)
        assertEquals(1, adapter.seenMessages.size)
        assertEquals("model", adapter.seenConfigs[0].model)
    }

    @Test
    fun `generate空台词抛出异常_由引擎兜底`() = runTest {
        val adapter = FakeLlmAdapter("<think>全部被剥掉</think>")
        val error = runCatching {
            TalkShowPrompt.generate(adapter, TalkShowPrompt.LlmParams("http://x", "key", "model"), host, partner, request())
        }
        assertTrue(error.exceptionOrNull() is IllegalStateException)
    }
}
