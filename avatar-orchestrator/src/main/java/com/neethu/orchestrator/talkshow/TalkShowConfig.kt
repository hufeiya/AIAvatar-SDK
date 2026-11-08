package com.neethu.orchestrator.talkshow

import com.neethu.orchestrator.debate.ConfigIssue
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 脱口秀规则包（docs/talkshow-feasibility.md §7/§9/§10）：UTF-8 JSON、时间统一
 * 整数毫秒。本文件只负责「JSON ⇄ DTO + 校验」，轮次推进见 [TalkShowEngine]；
 * [GiftRule] 字段名与资产 gift_map.json 严格同名（§9 示例即合法输入）。
 *
 * 未写的字段全部落在本文件的默认值上，导出经 [TalkShowConfigDto.expanded] 展开。
 */
object TalkShowConfigSchema {
    const val SCHEMA_VERSION = 1

    /** [GiftRule.priority] 目前仅支持 high（PRIORITY_EVENT 插队，§5.2）。 */
    const val GIFT_PRIORITY_HIGH = "high"

    /** [GiftRule.performer] 语义值：礼物接收者答谢 / 搭档代答谢；其余按主播名或台位 ID 匹配。 */
    const val PERFORMER_RECIPIENT = "recipient"
    const val PERFORMER_PARTNER = "partner"
}

@Serializable
data class TalkShowConfigDto(
    val schemaVersion: Int = TalkShowConfigSchema.SCHEMA_VERSION,
    val showId: String,
    /** 恰好两位主播：hosts[0] = 台位 A（开场主讲），hosts[1] = 台位 B。 */
    val hosts: List<HostDto> = emptyList(),
    val live: LiveParamsDto = LiveParamsDto(),
    /** 话题池兜底（弹幕空窗时的预置话题，池空转 IDLE_CHAT 寒暄循环）。 */
    val topicPool: List<String> = emptyList(),
    /** 礼物 → 才艺映射（§9 gift_map.json 的 rules 数组，字段名与资产同名）。 */
    val giftRules: List<GiftRule> = emptyList(),
) {
    @Serializable
    data class HostDto(
        val name: String,
        /** 形象模型（asset:/file: 前缀，app 层按资产实况校验）。 */
        val model: String = "",
        val voice: String = "",
        /** 人设（设置面板可编辑，直接进 system prompt，docs §7）。 */
        val persona: String = "",
        /** 直播间上下文（场地/活动/禁忌话题等，追加进 system prompt）。 */
        val context: String = "",
    )

    @Serializable
    data class LiveParamsDto(
        /** 弹幕/点赞聚合窗口（docs §5.2 默认 8s）：窗口内攒簇，攒满才消费。 */
        val danmakuWindowMs: Long = 8_000L,
        /** 大额礼物阈值：礼物数量 ≥ 阈值或规则 priority=high 时插队（PRIORITY_EVENT）。 */
        val giftPriorityThreshold: Int = 10,
        /** 单次特写最长时长（镜头导演消费，§8 防特写粘连）。 */
        val maxCloseupMs: Long = 8_000L,
        /** 台词上限（字）：system 纪律 + 引擎清洗钳制共用。 */
        val maxLineChars: Int = 48,
        /** 台词生成超时（docs §5.2 默认 10s），超时/空文用兜底短句。 */
        val generationTimeoutMs: Long = 10_000L,
        /** 连续同讲上限（§8 同一人连续主导 ≤2 轮后强制换人）。 */
        val maxConsecutiveSameSpeaker: Int = 2,
        /** 点赞里程碑阶梯（§5.2「配置，如 500/1000」），升序；跨过才生成播报轮。 */
        val likeMilestones: List<Int> = listOf(500, 1000, 5000),
    )

    /** 礼物→才艺规则（字段名与资产 gift_map.json 严格同名，docs §9）。 */
    @Serializable
    data class GiftRule(
        /** 匹配的礼物名列表（精确/子串匹配，空 match 仅允许 fallback 规则）。 */
        val match: List<String> = emptyList(),
        /** 表演者：recipient / partner / 主播名或台位 ID（缺省 = recipient）。 */
        val performer: String? = null,
        val animation: String? = null,
        val loop: Boolean = false,
        val vfx: String? = null,
        val prop: String? = null,
        /** 答谢台词模板，{user}/{gift}/{count} 占位注入；空 = 走 LLM/兜底。 */
        val lines: List<String> = emptyList(),
        /** high = PRIORITY_EVENT 插队。 */
        val priority: String? = null,
        /** 搭档也来一句惊叹。 */
        val bothReact: Boolean = false,
        /** 未命中规则时的兜底条目（至多一条）。 */
        val fallback: Boolean = false,
    )

    /** 展开缺省字段后的完整配置（导出/复现用；校验经 [TalkShowConfigValidator]）。 */
    fun expanded(): TalkShowConfigDto = copy(
        hosts = hosts.map { it.copy(name = it.name.trim()) },
    )
}

/**
 * 配置校验（P0 子集）：恰好两位主播、姓名/模型非空、时间与阈值合法、里程碑
 * 升序、礼物规则完整性（match 非空除非 fallback、至多一条 fallback、performer
 * 可解析）。「模型已加载 / 动画文件存在」在 app 层按资产实况校验（orchestrator
 * 不碰文件系统，docs §9 白名单校验）。
 */
object TalkShowConfigValidator {

    fun validate(dto: TalkShowConfigDto): List<ConfigIssue> {
        val issues = mutableListOf<ConfigIssue>()
        if (dto.schemaVersion != TalkShowConfigSchema.SCHEMA_VERSION) {
            issues += ConfigIssue("schemaVersion", "仅支持 ${TalkShowConfigSchema.SCHEMA_VERSION}，收到 ${dto.schemaVersion}")
        }
        if (dto.showId.isBlank()) issues += ConfigIssue("showId", "不能为空")
        validateHosts(dto, issues)
        validateLive(dto.live, issues)
        dto.topicPool.forEachIndexed { i, topic ->
            if (topic.isBlank()) issues += ConfigIssue("topicPool[$i]", "不能为空白")
        }
        validateGiftRules(dto, issues)
        return issues
    }

    private fun validateHosts(dto: TalkShowConfigDto, issues: MutableList<ConfigIssue>) {
        if (dto.hosts.size != 2) {
            issues += ConfigIssue("hosts", "双人脱口秀必须恰好两位主播，收到 ${dto.hosts.size}")
            return
        }
        val names = mutableSetOf<String>()
        for ((idx, h) in dto.hosts.withIndex()) {
            val path = "hosts[$idx]"
            if (h.name.isBlank()) issues += ConfigIssue("$path.name", "不能为空")
            if (!names.add(h.name.trim().lowercase())) {
                issues += ConfigIssue("$path.name", "主播显示名重复「${h.name}」")
            }
            if (h.model.isBlank()) issues += ConfigIssue("$path.model", "不能为空")
        }
    }

    private fun validateLive(live: TalkShowConfigDto.LiveParamsDto, issues: MutableList<ConfigIssue>) {
        if (live.danmakuWindowMs <= 0) issues += ConfigIssue("live.danmakuWindowMs", "必须为正整数毫秒")
        if (live.giftPriorityThreshold <= 0) issues += ConfigIssue("live.giftPriorityThreshold", "必须为正整数")
        if (live.maxCloseupMs <= 0) issues += ConfigIssue("live.maxCloseupMs", "必须为正整数毫秒")
        if (live.maxLineChars <= 0) issues += ConfigIssue("live.maxLineChars", "必须为正整数")
        if (live.generationTimeoutMs <= 0) issues += ConfigIssue("live.generationTimeoutMs", "必须为正整数毫秒")
        if (live.maxConsecutiveSameSpeaker < 1) {
            issues += ConfigIssue("live.maxConsecutiveSameSpeaker", "至少为 1")
        }
        var last = 0
        for ((i, m) in live.likeMilestones.withIndex()) {
            if (m <= last) issues += ConfigIssue("live.likeMilestones[$i]", "必须为正且严格递增，收到 $m")
            last = m
        }
    }

    private fun validateGiftRules(dto: TalkShowConfigDto, issues: MutableList<ConfigIssue>) {
        var fallbackCount = 0
        val hostNames = dto.hosts.map { it.name.trim().lowercase() }.toSet()
        for ((idx, rule) in dto.giftRules.withIndex()) {
            val path = "giftRules[$idx]"
            if (rule.fallback) {
                fallbackCount++
                continue
            }
            if (rule.match.none { it.isNotBlank() }) {
                issues += ConfigIssue("$path.match", "非 fallback 规则必须至少一个礼物名")
            }
            if (rule.priority != null && rule.priority != TalkShowConfigSchema.GIFT_PRIORITY_HIGH) {
                issues += ConfigIssue("$path.priority", "仅支持 ${TalkShowConfigSchema.GIFT_PRIORITY_HIGH}，收到「${rule.priority}」")
            }
            validatePerformer(rule.performer, hostNames, "$path.performer", issues)
            rule.lines.forEachIndexed { i, line ->
                if (line.isBlank()) issues += ConfigIssue("$path.lines[$i]", "不能为空白")
            }
        }
        if (fallbackCount > 1) issues += ConfigIssue("giftRules", "fallback 规则至多一条，收到 $fallbackCount")
    }

    private fun validatePerformer(
        performer: String?,
        hostNames: Set<String>,
        path: String,
        issues: MutableList<ConfigIssue>,
    ) {
        val p = performer?.trim()?.lowercase() ?: return
        if (p.isEmpty()) return
        if (p == TalkShowConfigSchema.PERFORMER_RECIPIENT || p == TalkShowConfigSchema.PERFORMER_PARTNER) return
        if (p in TalkShowIds.ALL.map { it.lowercase() }.toSet()) return
        if (p in hostNames) return
        issues += ConfigIssue(path, "必须是 ${TalkShowConfigSchema.PERFORMER_RECIPIENT}/${TalkShowConfigSchema.PERFORMER_PARTNER}、台位 ID 或主播名，收到「$performer」")
    }
}

/** JSON ⇄ DTO。lenient 关（坏 JSON 直接失败，与 DebateConfigParser 同风格）。 */
object TalkShowConfigParser {
    val json: Json = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    fun parse(text: String): TalkShowConfigDto = json.decodeFromString<TalkShowConfigDto>(text)

    fun encode(dto: TalkShowConfigDto): String = json.encodeToString(TalkShowConfigDto.serializer(), dto.expanded())

    /** 解析 + 校验一步走；成功返回配置，失败返回全部 [ConfigIssue]。 */
    fun parseAndValidate(text: String): Result<TalkShowConfigDto> = runCatching { parse(text) }.mapCatching { dto ->
        val issues = TalkShowConfigValidator.validate(dto)
        if (issues.isNotEmpty()) throw TalkShowConfigException(issues)
        dto
    }
}

class TalkShowConfigException(val issues: List<ConfigIssue>) :
    IllegalArgumentException("脱口秀配置校验失败:\n" + issues.joinToString("\n") { "  - $it" })
