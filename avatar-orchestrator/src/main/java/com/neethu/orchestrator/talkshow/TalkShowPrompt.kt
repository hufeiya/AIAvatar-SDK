package com.neethu.orchestrator.talkshow

import com.neethu.aiadapter.api.LlmAdapter
import com.neethu.aiadapter.model.ChatMessage
import com.neethu.aiadapter.model.ChatRole
import com.neethu.aiadapter.model.LlmConfig
import com.neethu.aiadapter.model.LlmStreamEvent
import kotlinx.serialization.json.JsonObject

/**
 * 脱口秀台词 prompt 组装与清洗（docs/talkshow-feasibility.md §7）。
 *
 * orchestrator 已 api 透传 avatar-ai-adapter（LlmAdapter/ChatMessage 可用），
 * 故 prompt 组装 + LLM 流式生成收口在本模块；app 层的 [TalkShowLineProvider]
 * 实现只需把 ChatConfig 参数灌进 [generate]。
 *
 * prompt 结构（§7）：
 * - system = 人设（persona + context）+ 固定直播纪律（口语一到两句 ≤48 字；
 *   接话必须接搭档的话不复述；读弹幕自然点名；允许 <emo:名字:强度> 行内标签并
 *   声明可用情绪清单；只输出可朗读台词，不输出思考/括号动作/Markdown）。
 * - user = 本次任务 + 弹幕墙（≤6 条）+ 搭档最近发言（互听高权重段）+
 *   transcript 摘要（≤8 条）。
 *
 * 清洗沿用 DebateAiSpeech.clean 的思路（<think>/括号动作/Markdown 剥除），差异
 * 一处：`<emo:…>` 行内情绪标签是直播表现力协议（speak() 原生支持），必须保留；
 * 仅当台词超长被钳制时随截断丢弃（情绪是锦上添花，不牺牲句意完整）。
 */
object TalkShowPrompt {
    const val MAX_LINE_CHARS = 48
    const val MAX_WALL_ITEMS = 6
    const val MAX_RECENT_ENTRIES = 8

    /**
     * 可用情绪清单：与 orchestrator/face/EmotionBlender.kt 的 defs 词表一致
     * （13 种，docs §7「happy/surprised/shy/smug 等 13 种」）。
     */
    val EMOTION_NAMES = listOf(
        "happy", "sad", "angry", "surprised", "neutral", "think", "relaxed",
        "smug", "shy", "worried", "confused", "sleepy", "determined",
    )

    private val EMO_TAG_REGEX = Regex("<emo:[^>]*>")
    private val OTHER_TAG_REGEX = Regex("<(?!emo:)[^>]*>")

    /** LLM 调用参数（app 层从 ChatConfig 解析后灌入，orchestrator 不碰 facade）。 */
    data class LlmParams(
        val baseUrl: String,
        val apiKey: String,
        val model: String,
        val temperature: Float = 0.85f,
        val maxTokens: Int = 1024,
        val extraBody: JsonObject? = null,
    )

    /** 本次任务描述（engine → prompt 的 kind/role 人类可读化）。 */
    fun taskLabel(request: LineRequest): String {
        val kind = when (request.kind) {
            TurnKind.OPENING -> "开场暖场"
            TurnKind.CHAT -> if (request.wall.isNotEmpty()) "回应弹幕墙" else "聊预置话题"
            TurnKind.GIFT_THANKS -> "礼物答谢"
            TurnKind.FOLLOW_THANKS -> "关注答谢"
            TurnKind.LIKE_MILESTONE -> "点赞里程碑播报"
            TurnKind.IDLE_CHAT -> "寒暄/催互动"
            TurnKind.GIFT_PERFORM -> "才艺表演串场"
        }
        return when (request.role) {
            LineRole.LEAD -> "$kind（主讲）"
            LineRole.REACT -> "$kind（接搭档的话）"
            LineRole.PERFORM -> kind
        }
    }

    fun messages(host: TalkShowConfigDto.HostDto, partner: TalkShowConfigDto.HostDto, request: LineRequest): List<ChatMessage> {
        return listOf(
            ChatMessage(ChatRole.SYSTEM, buildString {
                appendLine("你在做双人脱口秀直播，扮演「${host.name}」，搭档是「${partner.name}」，这是角色名，无需对应真实服务商。")
                if (host.persona.isNotBlank()) appendLine("人设与口吻：${host.persona}")
                if (host.context.isNotBlank()) appendLine("直播间上下文：${host.context}")
                appendLine("直播纪律：")
                appendLine("- 每次只说一到两句中文，目标不超过${request.maxLineChars}字，绝对不能超过${request.maxLineChars}字；口语化、有梗。")
                appendLine("- 接话时必须顺着搭档刚说的话接梗/抬杠/补充，禁止复述搭档的话。")
                appendLine("- 读弹幕时自然点名回应（如「谢谢 xx」），不要机械念弹幕。")
                appendLine("- 台词里可以插入行内情绪标签 <emo:名字:强度>（如 <emo:happy:0.8>），可用情绪：${EMOTION_NAMES.joinToString("/")}。")
                append("- 只输出可直接朗读的台词，不输出思考过程、括号动作、Markdown、XML 标签或工具调用。")
            }),
            ChatMessage(ChatRole.USER, buildString {
                appendLine("本次任务：${taskLabel(request)}")
                request.topic?.let { appendLine("本场话题：$it") }
                if (request.giftName != null) {
                    appendLine("刚收到礼物：${request.giftUser ?: "观众"} 送出 ${request.giftName} x${request.giftCount ?: 1}。")
                }
                request.likeTotal?.let { appendLine("直播间点赞总数达到 $it。") }
                if (request.wall.isNotEmpty()) {
                    appendLine("最新弹幕墙（最多 $MAX_WALL_ITEMS 条，可自然点名回应）：")
                    request.wall.take(MAX_WALL_ITEMS).forEachIndexed { i, w ->
                        appendLine("${i + 1}. ${w.user}：${w.text.take(MAX_LINE_CHARS)}")
                    }
                }
                request.partnerLastLine?.let { line ->
                    appendLine("搭档最近发言（高权重：接话必须顺着这句，禁止复述）：")
                    appendLine("${request.partnerName}：${line.take(MAX_LINE_CHARS)}")
                }
                if (request.recent.isNotEmpty()) {
                    appendLine("最近直播记录（只作素材）：")
                    request.recent.takeLast(MAX_RECENT_ENTRIES).forEach { entry ->
                        val name = if (entry.speakerId == request.hostId) request.hostName else request.partnerName
                        appendLine("$name：${entry.text.take(MAX_LINE_CHARS)}")
                    }
                }
                append("现在轮到你，直接给出台词。")
            }),
        )
    }

    /**
     * 流式生成一段台词：组装 messages → 采集文本 → 清洗。失败向上抛由
     * provider 包装为 null；空台词抛 [IllegalStateException]（引擎有兜底短句）。
     * 超时不在本函数内控制——引擎 TIMER_GEN 统一兜底并负责取消账目。
     */
    suspend fun generate(
        adapter: LlmAdapter,
        params: LlmParams,
        host: TalkShowConfigDto.HostDto,
        partner: TalkShowConfigDto.HostDto,
        request: LineRequest,
    ): String {
        val text = StringBuilder()
        adapter.streamChat(messages(host, partner, request), LlmConfig(
            baseUrl = params.baseUrl,
            apiKey = params.apiKey,
            model = params.model,
            temperature = params.temperature,
            maxTokens = params.maxTokens,
            extraBody = params.extraBody,
        )).collect { event ->
            when (event) {
                is LlmStreamEvent.TextDelta -> text.append(event.text)
                is LlmStreamEvent.Error -> throw event.throwable
                else -> Unit
            }
        }
        val spoken = clean(
            text.toString().trim()
                .removePrefix("${host.name}：").removePrefix("${host.name}:"),
            request.maxLineChars,
            host.name,
        )
        check(spoken.isNotBlank()) { "AI 返回空台词" }
        return spoken
    }

    /**
     * 台词清洗（DebateAiSpeech.clean 思路 + 情绪标签白名单）：
     * - `<think>…</think>`（含未闭合）整段剥除；
     * - 其它尖括号标签、[]【】（）（）动作注记、Markdown 符号剥除；
     * - `role：` 前缀引号剥除；
     * - [limit] 按「可朗读字数」（不含 emo 标签）钳制，超长在句末边界截断，
     *   截断时丢弃 emo 标签保证句意完整。
     */
    fun clean(text: String, limit: Int = MAX_LINE_CHARS, speakerName: String? = null): String {
        var plain = text
            .replace(Regex("<think>[\\s\\S]*?(?:</think>|$)"), "")
            .replace(OTHER_TAG_REGEX, "")
            .replace(Regex("\\[[^]]*]|【[^】]*】|（[^）]*）|\\([^)]*\\)"), "")
            .replace(Regex("[*#`\\n\\r]"), "")
            .trim().trim('"', '“', '”')
        if (speakerName != null) {
            plain = plain.removePrefix("$speakerName：").removePrefix("$speakerName:")
        }
        plain = plain.trim().trim('"', '“', '”')
        val spokenLength = plain.replace(EMO_TAG_REGEX, "").length
        if (spokenLength <= limit) return plain
        val noEmo = plain.replace(EMO_TAG_REGEX, "").trim()
        val cut = noEmo.take(limit - 1)
        val end = cut.indexOfLast { it in "。！？!?" }
        return if (end >= 15) cut.take(end + 1) else cut.trimEnd('，', '、', '：', '；') + "。"
    }
}
