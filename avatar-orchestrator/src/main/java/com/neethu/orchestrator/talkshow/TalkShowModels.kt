package com.neethu.orchestrator.talkshow

/**
 * 双人脱口秀直播间的公共模型（docs/talkshow-feasibility.md §5/§6.1/§7）。
 *
 * 本包是纯 JVM 可测的直播事实源：轮次引擎只认这里的类型，弹幕接入、渲染、
 * TTS、镜头都在 app 层适配。与 debate 包同构——骨架约束（单令牌 / epoch+turnId
 * 防迟到 / 同步蹦床串行 / 暂停恢复账目）沿用，见 [TalkShowEngine]。
 *
 * 计时基础设施直接复用 debate 包的 DebateClock/DebateTimer（同模块内泛用的
 * 单调时钟 + 一次性定时器，暂停冻结语义收口在引擎侧）。
 */

/** 直播间业务台位：两位主播固定 ID（显示名在 [TalkShowConfigDto.HostDto.name]）。 */
object TalkShowIds {
    const val A = "A"
    const val B = "B"
    val ALL = listOf(A, B)

    fun other(id: String): String = if (id == A) B else A
}

/** 直播间状态机（docs/talkshow-feasibility.md §5.1）：IDLE → LOADING → READY → RUNNING ⇄ PAUSED → STOPPED。 */
enum class ShowState { IDLE, LOADING, READY, RUNNING, PAUSED, STOPPED }

/** 单次发言的种类（决定话题来源、答谢主角与表演插幕语义）。 */
enum class TurnKind {
    /** 开场白：start 后的第一轮，台位 A 主讲。 */
    OPENING,

    /** 常规聊天轮：话题来自弹幕簇（wall 非空）或话题池（topic 非空）。 */
    CHAT,

    /** 礼物答谢轮：口播模板答谢 →（有动画时）GIFT_PERFORM 插幕 →（bothReact 时）搭档惊叹。 */
    GIFT_THANKS,

    /** 关注答谢轮：优先事件插队。 */
    FOLLOW_THANKS,

    /** 点赞里程碑播报轮：窗口内合并计数，跨过配置里程碑才生成。 */
    LIKE_MILESTONE,

    /** 寒暄/催互动轮：弹幕池空且话题池耗尽时的保底循环，可免搭档接话。 */
    IDLE_CHAT,

    /** 才艺表演插幕：无台词，占用令牌直到表演完成回调（vrmaFinished 同构缝）。 */
    GIFT_PERFORM,
}

/** 一段发言在一轮里的角色：主讲 / 接话 / 表演。 */
enum class LineRole { LEAD, REACT, PERFORM }

/** 单次发言的状态机（P0 子集：无姿态门，无个人 deadline）。 */
enum class TalkShowTurnStage {
    /** 台词异步生成中（lineProvider 缝）。 */
    GENERATING,

    /** 已交给播放层，等待 SpeechAudioStarted 确认。 */
    PREPARING_AUDIO,

    /** 音频实际起播。 */
    SPEAKING,

    /** 才艺表演进行中（等 notifyPerformFinished）。 */
    PERFORMING,
}

/** 发言结束原因（写入公共记录，区分正常播完/打断/超时/失败/跳过）。 */
enum class TalkShowTurnEndReason { COMPLETED, INTERRUPTED, TIMEOUT, FAILED, PAUSED, SKIPPED }

/** 发言的公共记录状态（结束时落定）。 */
enum class TalkShowTranscriptStatus { PLAYED, INTERRUPTED, FAILED, SKIPPED }

/**
 * 弹幕事件（docs/talkshow-feasibility.md §6.1 的事件契约）：DanmakuSource 三条
 * 实现路线（Android 直嵌 / PC sidecar / Mock+adb）统一投递本类型，app 层弹幕包
 * 直接复用；引擎经 [TalkShowEngine.injectEvent] 接收。
 */
sealed class DanmakuEvent {
    data class Chat(val user: String, val text: String) : DanmakuEvent()

    /** [count] 为本次点赞增量（窗口内由引擎合并计数，跨里程碑才播报）。 */
    data class Like(val user: String, val count: Int) : DanmakuEvent()
    data class Gift(val user: String, val gift: String, val count: Int) : DanmakuEvent()
    data class Follow(val user: String) : DanmakuEvent()

    /** 进入直播间：P0 只计数不生成轮次（寒暄话术由 IDLE_CHAT 兜底覆盖）。 */
    data class Enter(val user: String) : DanmakuEvent()
}

/** 发言的公共记录条目（环形窗口保留最近 16 条供 prompt，docs §5.2 长播稳定性）。 */
data class TranscriptEntry(
    val turnId: Long,
    val epoch: Long,
    val roundIndex: Int,
    val speakerId: String,
    val kind: TurnKind,
    val role: LineRole,
    val text: String,
    val status: TalkShowTranscriptStatus,
    val endReason: TalkShowTurnEndReason?,
    val consumedMs: Long,
    /** 该轮消费的弹幕簇用户（点名回应留痕）。 */
    val wallUsers: List<String> = emptyList(),
)

/** 引擎内在途发言（引擎单线程事实源内可变；对外只经快照暴露）。 */
data class TalkShowActiveTurn(
    val turnId: Long,
    val epoch: Long,
    val speakerId: String,
    val kind: TurnKind,
    val role: LineRole,
    var stage: TalkShowTurnStage = TalkShowTurnStage.GENERATING,
    var text: String? = null,
)

/** 当前发言令牌的对外快照。 */
data class TalkShowTurnSnapshot(
    val turnId: Long,
    val speakerId: String,
    val kind: TurnKind,
    val role: LineRole,
    val stage: TalkShowTurnStage,
    val frozen: Boolean,
)

/**
 * 公共状态快照（docs §5「当前轮 / 发言令牌 / 弹幕池规模 / lastError」）：
 * UI 与镜头导演消费 StateFlow，不回读引擎内部。
 */
data class TalkShowPublicState(
    val showState: ShowState,
    val epoch: Long,
    val showId: String?,
    /** 当前进行到的轮次序号（从 1 起）。 */
    val roundIndex: Int,
    /** 当前轮类型（无在途轮时为上一轮类型，IDLE 时 null）。 */
    val currentRoundKind: TurnKind?,
    /** 发言令牌持有者（同一时刻最多一人出声）。 */
    val currentTurn: TalkShowTurnSnapshot?,
    /** 弹幕池规模（未消费的 Chat 事件数，池上限丢最旧）。 */
    val danmakuPoolSize: Int,
    /** 待消费事件数（优先 + 普通答谢队列）。 */
    val pendingEventCount: Int,
    /** 直播间点赞累计值（窗口内合并计数后的总额）。 */
    val likeTotal: Int,
    /** 下一个未跨越的点赞里程碑（null = 已全部跨完）。 */
    val nextLikeMilestone: Int?,
    val lastError: String?,
) {
    companion object {
        fun idle() = TalkShowPublicState(
            showState = ShowState.IDLE, epoch = 0L, showId = null, roundIndex = 0,
            currentRoundKind = null, currentTurn = null, danmakuPoolSize = 0,
            pendingEventCount = 0, likeTotal = 0, nextLikeMilestone = null, lastError = null,
        )
    }
}

/** 引擎 → 外部的事件流（弹幕池/轮次/表演对 UI、镜头导演、字幕的可观测缝）。 */
sealed class TalkShowEvent {
    data class ShowStateChanged(val state: ShowState, val reason: String) : TalkShowEvent()

    /** [text] 为已定台词（模板/兜底/已缓存）；异步生成轮为 null，台词经播放缝送达。 */
    data class TurnStarted(val turn: TalkShowActiveTurn, val text: String?) : TalkShowEvent()
    data class SpeechAudioStarted(val turnId: Long, val speakerId: String) : TalkShowEvent()
    data class TurnEnded(
        val turnId: Long,
        val speakerId: String,
        val kind: TurnKind,
        val reason: TalkShowTurnEndReason,
        val consumedMs: Long,
    ) : TalkShowEvent()
    data class RoundCompleted(val roundIndex: Int, val kind: TurnKind, val leadId: String) : TalkShowEvent()

    /** 才艺表演插幕开始（app 据此起 vrma/VFX/全身机位，完成经 notifyPerformFinished 带回）。 */
    data class PerformStarted(
        val turnId: Long,
        val performerId: String,
        val animation: String?,
        val vfx: String?,
        val prop: String?,
        val loop: Boolean,
    ) : TalkShowEvent()
    data class TranscriptAppended(val entry: TranscriptEntry) : TalkShowEvent()
    data class Rejected(val command: String, val reason: String) : TalkShowEvent()
}

// ── 引擎 ← app 的执行缝（与 debate 包 DebateSpeechPlayer/DebatePostureDirector 同构）──

/**
 * 发言播放缝：start 异步起播（令牌门控已由引擎完成），结果一律经
 * [TalkShowEngine] 的 notify* 回调带回，携带 epoch+turnId 防串轮。
 */
interface TalkShowSpeechPlayer {
    /** 起播台词；同回合重复 start = 顶替前一次（暂停恢复续播）。 */
    fun start(turn: TalkShowActiveTurn, text: String)

    /** 取消当前播放（LLM 流 + 在途 TTS + 播放队列 + 口型）。无在途时为 no-op。 */
    fun cancelActive(reason: String)

    /** 释放资源（stop/页面销毁）。 */
    fun release()
}

/**
 * 才艺表演执行缝（docs §5.2 表演插幕）：引擎只管令牌账目，动作/VFX/机位由
 * app 落地；完成必须经 [TalkShowEngine.notifyPerformFinished] 带回。
 */
interface TalkShowPerformDirector {
    fun onPerform(command: PerformCommand)

    /** 暂停/超时/停止时取消在途表演。无在途时为 no-op。 */
    fun onCancel(reason: String)
}

data class PerformCommand(
    val turnId: Long,
    val performerId: String,
    val animation: String?,
    val vfx: String?,
    val prop: String?,
    val loop: Boolean,
)

/** 弹幕墙条目（聚合窗口内的一批弹幕，prompt 呈现 ≤6 条）。 */
data class WallItem(val user: String, val text: String)

/**
 * 台词生成缝（docs §7 双 LLM 独立）：引擎等待完成——实现方必须异步执行并在
 * 引擎串行线程上回调（与 DebateEngine 的 notify* 同线程约定）；结果 null/空白 =
 * 失败/空文，引擎改用兜底短句。迟到回调由 epoch+turnId+stage 三重校验丢弃。
 */
interface TalkShowLineProvider {
    /** 立即返回（内部自行 launch），完成后回调 [onResult]；清洗由引擎统一安全网兜底。 */
    fun generateLine(request: LineRequest, onResult: (String?) -> Unit)

    /** 暂停/超时/停止时放弃在途生成（引擎已会丢弃迟到结果，实现方尽力取消底层调用）。 */
    fun cancelGeneration(turnId: Long) {}
}

/** 一次台词生成请求的全部上下文（app 侧实现据此调 [TalkShowPrompt.messages] → LlmAdapter）。 */
data class LineRequest(
    val turnId: Long,
    val epoch: Long,
    val hostId: String,
    val hostName: String,
    val partnerId: String,
    val partnerName: String,
    val kind: TurnKind,
    val role: LineRole,
    /** 话题池话题（CHAT 兜底轮）。 */
    val topic: String? = null,
    /** 本轮消费的弹幕墙（CHAT 聚合轮，已按 ≤6 截断展示由 prompt 负责）。 */
    val wall: List<WallItem> = emptyList(),
    /** 搭档最近发言原文（互听高权重段，docs §5.2 双人互听）。 */
    val partnerLastLine: String? = null,
    val giftUser: String? = null,
    val giftName: String? = null,
    val giftCount: Int? = null,
    /** 点赞里程碑播报时的累计值。 */
    val likeTotal: Int? = null,
    val maxLineChars: Int = TalkShowPrompt.MAX_LINE_CHARS,
    /** 最近发言摘要快照（引擎环形窗口副本，prompt 取 ≤8 条）。 */
    val recent: List<TranscriptEntry> = emptyList(),
)
