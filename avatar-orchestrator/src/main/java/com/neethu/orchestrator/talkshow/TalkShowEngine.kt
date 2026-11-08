package com.neethu.orchestrator.talkshow

import com.neethu.orchestrator.debate.DebateClock
import com.neethu.orchestrator.debate.DebateTimer
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 脱口秀直播引擎（docs/talkshow-feasibility.md §5/§7）：唯一的直播事实源。
 *
 * 与辩论引擎的差异（§5.1）：没有固定赛程游标，是「事件驱动 + 轮流保底」——
 * [TopicPicker] 按 优先事件(大额礼物/关注) > 聚合窗口内弹幕簇 > 普通弹幕先进先出
 * (池上限丢最旧) > 话题池兜底 > 寒暄循环 的次序出题；一轮 = lead(主讲) + react
 * (搭档接话，寒暄轮可免)，令牌与 lastSpeaker 交替，答谢轮由事件对象定主角
 * （若答谢人已连续主讲达上限则另一位接棒，原答谢人降为附和接话）。
 *
 * 骨架约束全部沿用（§5.1）：
 * 1. 同一时刻最多一个可播放音频的角色——单令牌即 [activeTurn]。
 * 2. 轮次推进只由引擎决定；台词、播放、表演回调都不能推进轮次。
 * 3. 每条异步回调绑定 epoch+turnId；迟到的台词/播放/表演回调被丢弃。
 * 4. 不以单句换人；以完整发言回调、失败或显式 stop 收尾，播完才交令牌。
 * 5. 全部命令/回调经同步蹦床串行（[step]），状态迁移不含挂起点；台词生成经
 *    [TalkShowLineProvider] 缝异步进行，引擎等待完成（超时/空文用兜底短句）。
 * 6. 暂停 = cancelAll + 引擎侧 fireAt 账目冻结 + 在途阶段冻结，恢复 = 各阶段
 *    显式重排（生成重发请求、播完的重播、表演重下指令），镜像 DebateEngine。
 *
 * 状态机（§5.1）：IDLE → [load] 校验通过进 LOADING（配置就绪、等 app 资产加载）
 * → [notifyLoadCompleted] 进 READY → [start] 进 RUNNING ⇄ [pause]/[resume] →
 * [stop] 进 STOPPED。直播无剧本终点，引擎不会自行 FINISH。
 *
 * GIFT_PERFORM 插幕（§5.2）：礼物答谢轮先口播模板答谢，有动画规则时开表演轮，
 * 占用令牌直到 [notifyPerformFinished]（护栏 [PERFORM_GUARD_MS] 防回调丢失卡死）。
 *
 * 播放层契约：[TalkShowSpeechPlayer.start] 必须异步起播、不得在 start 内同步回调
 * notify*——台词生成若也未挂起（lineProvider 为 null 时走兜底稿），同步回调会让
 * 轮次在同一蹦床里无限续链。
 */
class TalkShowEngine(
    private val clock: DebateClock,
    private val timer: DebateTimer,
    private val speechPlayer: TalkShowSpeechPlayer,
    /** 才艺表演执行缝（vrma/VFX/机位在 app）；null = 表演轮按 SKIPPED 收尾。 */
    private val performDirector: TalkShowPerformDirector? = null,
    /** AI 台词缝；null = 全部走内置兜底短句（纯本地可跑）。 */
    private val lineProvider: TalkShowLineProvider? = null,
) {

    // ── 公共可观测 ──────────────────────────────────────────────────────

    val state: StateFlow<TalkShowPublicState> get() = _state.asStateFlow()
    val events: SharedFlow<TalkShowEvent> get() = _events.asSharedFlow()
    val transcriptEntries: List<TranscriptEntry> get() = synchronized(transcript) { transcript.toList() }

    private val _state = MutableStateFlow(TalkShowPublicState.idle())
    private val _events = MutableSharedFlow<TalkShowEvent>(
        replay = 0, extraBufferCapacity = 128,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    // ── 内部账目 ────────────────────────────────────────────────────────

    private var config: TalkShowConfigDto? = null

    /** 仅在 load 前的占位（windowMs=0 无意义）；load 时按配置重建。 */
    private var picker = TopicPicker(0L, DANMAKU_POOL_CAPACITY)

    private var epoch = 0L
    private var showState = ShowState.IDLE
    private var lastError: String? = null

    private var turnSeq = 0L
    private var roundSeq = 0
    private var activeTurn: TalkShowActiveTurn? = null
    private var currentRound: RoundSpec? = null
    private var audioStartedAtMs: Long? = null
    private var generationTurnId: Long? = null

    /** 轮流令牌：上一轮主讲 + 其连续主讲轮数（达 [LiveParamsDto.maxConsecutiveSameSpeaker] 强制换人）。 */
    private var lastLeadId: String? = null
    private var consecutiveLeads = 0

    /** 话题池游标：一次性按序消费，耗尽转寒暄循环。 */
    private var topicCursor = 0
    private var fallbackCursor = 0
    private var giftLineCursor = 0
    private var likeTotal = 0
    private var milestoneIdx = 0
    private var enterCount = 0

    private val transcript = ArrayDeque<TranscriptEntry>()

    private class RoundSpec(
        val kind: TurnKind,
        val leadId: String,
        val reactId: String?,
        val event: DanmakuEvent? = null,
        val rule: TalkShowConfigDto.GiftRule? = null,
        val topic: String? = null,
        val wall: List<WallItem> = emptyList(),
        val likeTotal: Int? = null,
    )

    /** 暂停时冻结的在途发言（恢复时按阶段续跑）。 */
    private class FrozenTurn(val turn: TalkShowActiveTurn, val text: String?, val stage: TalkShowTurnStage)
    private var frozenTurn: FrozenTurn? = null

    /** 冻结的定时器账目：暂停时保留，恢复时按剩余重排（镜像 DebateEngine）。 */
    private class PendingTimer(val fireAtMs: Long, val action: () -> Unit)
    private val pendingTimers = LinkedHashMap<String, PendingTimer>()

    // ── 命令（全部经 step 串行）────────────────────────────────────────

    /** 载入配置：解析/校验在调用方（[TalkShowConfigParser.parseAndValidate]）或此处完成。 */
    fun load(dto: TalkShowConfigDto) = step {
        if (showState == ShowState.RUNNING || showState == ShowState.PAUSED) {
            reject("load", "直播中禁止重载（先 stop）")
            return@step
        }
        val issues = TalkShowConfigValidator.validate(dto)
        if (issues.isNotEmpty()) {
            lastError = "配置校验失败: " + issues.joinToString("; ") { it.toString() }
            emit(TalkShowEvent.Rejected("load", lastError!!))
            publish()
            return@step
        }
        teardownForReset()
        config = dto
        picker = TopicPicker(dto.live.danmakuWindowMs, DANMAKU_POOL_CAPACITY)
        epoch++
        showState = ShowState.LOADING
        emit(TalkShowEvent.ShowStateChanged(ShowState.LOADING, "load ${dto.showId}"))
        publish()
    }

    /** app 侧形象/资产加载完成后确认，进入 READY（docs §11「不 start 则停在 READY」）。 */
    fun notifyLoadCompleted() = step {
        if (showState != ShowState.LOADING) {
            reject("notifyLoadCompleted", "状态 $showState 不在加载中")
            return@step
        }
        showState = ShowState.READY
        emit(TalkShowEvent.ShowStateChanged(ShowState.READY, "assets-ready"))
        publish()
    }

    fun start() = step {
        if (showState != ShowState.READY) {
            reject("start", "状态 $showState 不允许开播（需 READY，先 load + notifyLoadCompleted）")
            return@step
        }
        showState = ShowState.RUNNING
        emit(TalkShowEvent.ShowStateChanged(ShowState.RUNNING, "start"))
        startRound(RoundSpec(TurnKind.OPENING, leadId = TalkShowIds.A, reactId = TalkShowIds.B))
        publish()
    }

    fun pause(reason: String = "pause") = step {
        if (showState != ShowState.RUNNING) {
            reject("pause", "状态 $showState 不在直播中"); return@step
        }
        freezeTimers()
        val turn = activeTurn
        if (turn != null && frozenTurn == null) {
            when (turn.stage) {
                TalkShowTurnStage.GENERATING -> {
                    lineProvider?.cancelGeneration(turn.turnId)
                    generationTurnId = null
                    frozenTurn = FrozenTurn(turn, null, turn.stage)
                }
                TalkShowTurnStage.PERFORMING -> {
                    performDirector?.onCancel("pause")
                    cancelTimer(TIMER_PERFORM)
                    frozenTurn = FrozenTurn(turn, null, turn.stage)
                }
                else -> {
                    speechPlayer.cancelActive("pause")
                    cancelTimer(TIMER_PREP)
                    frozenTurn = FrozenTurn(turn, turn.text, turn.stage)
                }
            }
            val consumed = consumedSoFar(turn)
            recordTranscript(turn, TalkShowTurnEndReason.PAUSED, consumed, TalkShowTranscriptStatus.INTERRUPTED)
            emit(TalkShowEvent.TurnEnded(turn.turnId, turn.speakerId, turn.kind, TalkShowTurnEndReason.PAUSED, consumed))
        }
        showState = ShowState.PAUSED
        emit(TalkShowEvent.ShowStateChanged(ShowState.PAUSED, reason))
        publish()
    }

    fun resume() = step {
        if (showState != ShowState.PAUSED) {
            reject("resume", "状态 $showState 未暂停"); return@step
        }
        showState = ShowState.RUNNING
        emit(TalkShowEvent.ShowStateChanged(ShowState.RUNNING, "resume"))
        val frozen = frozenTurn
        frozenTurn = null
        // 定时器账目全数清空——生成/播放/表演在下面按阶段显式重排
        pendingTimers.clear()
        if (frozen != null) {
            activeTurn = frozen.turn
            when (frozen.stage) {
                TalkShowTurnStage.GENERATING -> beginGeneration(frozen.turn)
                TalkShowTurnStage.PERFORMING -> {
                    val director = performDirector
                    if (director == null) {
                        finishTurn(frozen.turn, TalkShowTurnEndReason.SKIPPED, 0L)
                    } else {
                        reissuePerform(frozen.turn, director)
                    }
                }
                else -> beginAudio(frozen.turn, frozen.text ?: fallbackLine(frozen.turn.kind))
            }
        } else {
            unfreezeTimers()
        }
        publish()
    }

    fun stop(reason: String = "stop") = step {
        if (showState == ShowState.IDLE) {
            reject("stop", "尚未加载任何直播"); return@step
        }
        if (showState == ShowState.STOPPED) return@step
        lineProvider?.let { p -> generationTurnId?.let { p.cancelGeneration(it) } }
        speechPlayer.cancelActive("stop")
        performDirector?.onCancel("stop")
        timer.cancelAll()
        pendingTimers.clear()
        activeTurn?.let { turn ->
            val consumed = consumedSoFar(turn)
            recordTranscript(turn, TalkShowTurnEndReason.INTERRUPTED, consumed, TalkShowTranscriptStatus.INTERRUPTED)
            emit(TalkShowEvent.TurnEnded(turn.turnId, turn.speakerId, turn.kind, TalkShowTurnEndReason.INTERRUPTED, consumed))
        }
        activeTurn = null
        frozenTurn = null
        currentRound = null
        generationTurnId = null
        showState = ShowState.STOPPED
        emit(TalkShowEvent.ShowStateChanged(ShowState.STOPPED, reason))
        publish()
    }

    /**
     * 弹幕/点赞/礼物/关注/进入事件入口（mock 回放与 adb 注入同款，docs §6.4）。
     * 仅 RUNNING 态消费；其余状态静默丢弃（避免非直播时段刷屏拒绝事件）。
     */
    fun injectEvent(event: DanmakuEvent) = step {
        if (showState != ShowState.RUNNING) return@step
        when (event) {
            is DanmakuEvent.Chat -> picker.addChat(event.user, event.text, clock.nowMs())
            is DanmakuEvent.Like -> {
                if (event.count > 0) {
                    likeTotal += event.count
                    var crossed = false
                    val milestones = configLive().likeMilestones
                    while (milestoneIdx < milestones.size && likeTotal >= milestones[milestoneIdx]) {
                        milestoneIdx++
                        crossed = true
                    }
                    if (crossed) picker.onLikeCrossed(likeTotal, clock.nowMs())
                }
            }
            is DanmakuEvent.Gift -> {
                val rule = matchGiftRule(event.gift)
                val pending = TopicPicker.PendingEvent(event, rule)
                val priority = event.count >= configLive().giftPriorityThreshold ||
                    rule?.priority == TalkShowConfigSchema.GIFT_PRIORITY_HIGH
                if (priority) picker.addPriority(pending) else picker.addNormal(pending)
            }
            is DanmakuEvent.Follow -> picker.addPriority(TopicPicker.PendingEvent(event, null))
            is DanmakuEvent.Enter -> enterCount++
        }
        publish()
    }

    // ── app → 引擎回调（epoch/turnId 绑定，迟到即弃）──────────────────

    fun notifySpeechAudioStarted(epochAt: Long, turnId: Long) = step {
        if (epochAt != epoch) return@step
        val turn = activeTurn ?: return@step
        if (turn.turnId != turnId || frozenTurn != null) return@step
        if (showState != ShowState.RUNNING) return@step
        if (turn.stage == TalkShowTurnStage.PREPARING_AUDIO) {
            turn.stage = TalkShowTurnStage.SPEAKING
            cancelTimer(TIMER_PREP)
            audioStartedAtMs = clock.nowMs()
            emit(TalkShowEvent.SpeechAudioStarted(turn.turnId, turn.speakerId))
            publish()
        }
    }

    /** 完整发言播完/被打断；[consumedOverrideMs] = 播放层实测时长（null 引擎采样）。 */
    fun notifySpeechCompleted(
        epochAt: Long,
        turnId: Long,
        interrupted: Boolean,
        consumedOverrideMs: Long? = null,
    ) = step {
        if (epochAt != epoch) return@step
        val turn = activeTurn ?: return@step
        if (turn.turnId != turnId) return@step
        if (frozenTurn != null || showState != ShowState.RUNNING) return@step
        if (turn.stage != TalkShowTurnStage.SPEAKING && turn.stage != TalkShowTurnStage.PREPARING_AUDIO) {
            return@step // 未起播就回调完成：忽略（异常播放层行为）
        }
        finishTurn(
            turn,
            if (interrupted) TalkShowTurnEndReason.INTERRUPTED else TalkShowTurnEndReason.COMPLETED,
            consumedOverrideMs,
        )
    }

    fun notifySpeechFailed(epochAt: Long, turnId: Long, error: Throwable) = step {
        if (epochAt != epoch) return@step
        val turn = activeTurn ?: return@step
        if (turn.turnId != turnId || frozenTurn != null) return@step
        if (showState != ShowState.RUNNING) return@step
        lastError = "发言播放失败: ${error.message}"
        finishTurn(turn, TalkShowTurnEndReason.FAILED)
    }

    /** 表演完成（vrmaFinished 同构缝）：交还令牌，继续本轮剩余段或下一轮。 */
    fun notifyPerformFinished(epochAt: Long, turnId: Long) = step {
        if (epochAt != epoch) return@step
        val turn = activeTurn ?: return@step
        if (turn.turnId != turnId || frozenTurn != null) return@step
        if (showState != ShowState.RUNNING) return@step
        if (turn.stage != TalkShowTurnStage.PERFORMING) return@step
        cancelTimer(TIMER_PERFORM)
        finishTurn(turn, TalkShowTurnEndReason.COMPLETED, 0L)
    }

    // ── 轮次推进核心 ────────────────────────────────────────────────────

    private fun startRound(spec: RoundSpec) {
        roundSeq++
        currentRound = spec
        consecutiveLeads = if (spec.leadId == lastLeadId) consecutiveLeads + 1 else 1
        lastLeadId = spec.leadId
        startTurn(spec.leadId, spec.kind, LineRole.LEAD)
    }

    private fun startTurn(speakerId: String, kind: TurnKind, role: LineRole) {
        turnSeq++
        val turn = TalkShowActiveTurn(
            turnId = turnSeq, epoch = epoch, speakerId = speakerId, kind = kind, role = role,
        )
        activeTurn = turn
        audioStartedAtMs = null
        // 事件收集者可能立即执行（Main.immediate）；先发布新回合再通知播放层。
        publish()
        val fixedText = if (role == LineRole.LEAD) fixedLineFor(kind) else null
        emit(TalkShowEvent.TurnStarted(turn, fixedText))
        when {
            kind == TurnKind.GIFT_PERFORM -> {
                val director = performDirector
                if (director == null) {
                    lastError = "未注入表演执行缝（TalkShowPerformDirector），表演轮跳过"
                    finishTurn(turn, TalkShowTurnEndReason.SKIPPED, 0L)
                } else {
                    reissuePerform(turn, director)
                }
            }
            fixedText != null -> beginAudio(turn, fixedText)
            else -> beginGeneration(turn)
        }
    }

    /** 表演插幕（含恢复续演重下指令）：令牌保持占用直到完成回调/护栏超时。 */
    private fun reissuePerform(turn: TalkShowActiveTurn, director: TalkShowPerformDirector) {
        val rule = currentRound?.rule
        turn.stage = TalkShowTurnStage.PERFORMING
        emit(
            TalkShowEvent.PerformStarted(
                turn.turnId, turn.speakerId, rule?.animation, rule?.vfx, rule?.prop, rule?.loop == true,
            )
        )
        director.onPerform(
            PerformCommand(turn.turnId, turn.speakerId, rule?.animation, rule?.vfx, rule?.prop, rule?.loop == true)
        )
        scheduleTimer(TIMER_PERFORM, PERFORM_GUARD_MS)
        publish()
    }

    /** 台词生成缝：引擎等待完成；超时由 [TIMER_GEN] 兜底，迟到结果按 stage 丢弃。 */
    private fun beginGeneration(turn: TalkShowActiveTurn) {
        val provider = lineProvider
        if (provider == null) {
            beginAudio(turn, fallbackLine(turn.kind))
            return
        }
        generationTurnId = turn.turnId
        scheduleTimer(TIMER_GEN, configLive().generationTimeoutMs)
        provider.generateLine(buildLineRequest(turn)) { text -> notifyLineReady(turn.epoch, turn.turnId, text) }
    }

    private fun notifyLineReady(epochAt: Long, turnId: Long, raw: String?) = step {
        if (epochAt != epoch) return@step
        val turn = activeTurn ?: return@step
        if (turn.turnId != turnId || turn.stage != TalkShowTurnStage.GENERATING) return@step
        if (frozenTurn != null || showState != ShowState.RUNNING) return@step
        generationTurnId = null
        cancelTimer(TIMER_GEN)
        val cleaned = raw?.let { TalkShowPrompt.clean(it, configLive().maxLineChars, hostOf(turn.speakerId).name) }
        if (cleaned.isNullOrBlank()) {
            lastError = if (raw == null) "台词生成失败，使用兜底短句" else "AI 返回空台词，使用兜底短句"
            beginAudio(turn, fallbackLine(turn.kind))
        } else {
            beginAudio(turn, cleaned)
        }
    }

    private fun beginAudio(turn: TalkShowActiveTurn, text: String) {
        turn.stage = TalkShowTurnStage.PREPARING_AUDIO
        turn.text = text
        speechPlayer.start(turn, text)
        // 首音频护栏：与生成超时同预算，防播放层静默丢回调卡死令牌
        scheduleTimer(TIMER_PREP, configLive().generationTimeoutMs)
        publish()
    }

    private fun finishTurn(turn: TalkShowActiveTurn, reason: TalkShowTurnEndReason, consumedOverrideMs: Long? = null) {
        cancelTimer(TIMER_GEN)
        cancelTimer(TIMER_PREP)
        cancelTimer(TIMER_PERFORM)
        generationTurnId = null
        val consumed = (consumedOverrideMs ?: consumedSoFar(turn)).coerceAtLeast(0L)
        val status = when (reason) {
            TalkShowTurnEndReason.COMPLETED -> TalkShowTranscriptStatus.PLAYED
            TalkShowTurnEndReason.FAILED -> TalkShowTranscriptStatus.FAILED
            TalkShowTurnEndReason.SKIPPED -> TalkShowTranscriptStatus.SKIPPED
            else -> TalkShowTranscriptStatus.INTERRUPTED
        }
        recordTranscript(turn, reason, consumed, status)
        emit(TalkShowEvent.TurnEnded(turn.turnId, turn.speakerId, turn.kind, reason, consumed))
        activeTurn = null
        audioStartedAtMs = null

        val round = currentRound
        if (round == null) {
            publish()
            return
        }
        if (reason != TalkShowTurnEndReason.COMPLETED) {
            // 失败/超时/被打断：整轮放弃，直播不断流，直接开下一轮
            endRound()
            return
        }
        when (turn.role) {
            LineRole.LEAD -> when {
                round.kind == TurnKind.GIFT_THANKS && round.rule?.animation != null ->
                    startTurn(round.leadId, TurnKind.GIFT_PERFORM, LineRole.PERFORM)
                round.reactId != null -> startTurn(round.reactId, round.kind, LineRole.REACT)
                else -> endRound()
            }
            LineRole.PERFORM ->
                if (round.reactId != null) startTurn(round.reactId, round.kind, LineRole.REACT) else endRound()
            LineRole.REACT -> endRound()
        }
        publish()
    }

    private fun endRound() {
        val round = currentRound
        currentRound = null
        if (round != null) emit(TalkShowEvent.RoundCompleted(roundSeq, round.kind, round.leadId))
        pickNextRound()
    }

    private fun pickNextRound() {
        if (showState != ShowState.RUNNING) return
        startRound(nextRoundSpec())
    }

    // ── TopicPicker 优先级落地（docs §5.1 主循环第 1 步）──────────────

    private fun nextRoundSpec(): RoundSpec {
        return when (val pick = picker.pick(clock.nowMs())) {
            is TopicPicker.Pick.Event -> thanksRoundSpec(pick.pending)
            is TopicPicker.Pick.Milestone -> {
                val lead = pickLead(null)
                RoundSpec(TurnKind.LIKE_MILESTONE, lead, TalkShowIds.other(lead), likeTotal = pick.likeTotal)
            }
            is TopicPicker.Pick.ChatBatch -> {
                val lead = pickLead(null)
                RoundSpec(TurnKind.CHAT, lead, TalkShowIds.other(lead), wall = pick.items.map { WallItem(it.user, it.text) })
            }
            null -> {
                val topic = nextTopic()
                if (topic != null) {
                    val lead = pickLead(null)
                    RoundSpec(TurnKind.CHAT, lead, TalkShowIds.other(lead), topic = topic)
                } else {
                    // 弹幕池空且话题池耗尽 → 寒暄/催互动循环（§5.1，无搭档接话）
                    RoundSpec(TurnKind.IDLE_CHAT, pickLead(null), reactId = null)
                }
            }
        }
    }

    /** 答谢轮：事件对象定主角；答谢人连续主讲达上限时另一位接棒（原主角降为附和）。 */
    private fun thanksRoundSpec(pending: TopicPicker.PendingEvent): RoundSpec {
        return when (val e = pending.event) {
            is DanmakuEvent.Gift -> {
                val rule = pending.rule
                val designated = resolvePerformer(rule?.performer, rotationDefault())
                val lead = pickLead(designated)
                RoundSpec(
                    kind = TurnKind.GIFT_THANKS,
                    leadId = lead,
                    reactId = if (rule?.bothReact == true) TalkShowIds.other(lead) else null,
                    event = e,
                    rule = rule,
                )
            }
            is DanmakuEvent.Follow -> {
                val lead = pickLead(null)
                RoundSpec(TurnKind.FOLLOW_THANKS, lead, TalkShowIds.other(lead), event = e)
            }
            // 防御：答谢队列只进 Gift/Follow
            else -> RoundSpec(TurnKind.IDLE_CHAT, pickLead(null), reactId = null)
        }
    }

    /** 轮流令牌：默认与 lastSpeaker 交替；[designated] 事件指定者受连续同讲上限约束。 */
    private fun pickLead(designated: String?): String {
        val d = designated ?: rotationDefault()
        return if (d == lastLeadId && consecutiveLeads >= configLive().maxConsecutiveSameSpeaker) {
            TalkShowIds.other(d)
        } else {
            d
        }
    }

    private fun rotationDefault(): String = lastLeadId?.let { TalkShowIds.other(it) } ?: TalkShowIds.A

    private fun nextTopic(): String? {
        val pool = config?.topicPool ?: return null
        if (topicCursor >= pool.size) return null
        return pool[topicCursor++]
    }

    // ── 定时器（引擎侧 fireAt 账目 + 暂停冻结，镜像 DebateEngine）─────

    private fun cancelTimer(key: String) {
        synchronized(pendingTimers) { pendingTimers.remove(key) }
        timer.cancel(key)
    }

    private fun scheduleTimer(key: String, delayMs: Long) {
        if (delayMs <= 0L) {
            handleTimer(key)
            return
        }
        pendingTimers[key] = PendingTimer(clock.nowMs() + delayMs) { step { handleTimer(key) } }
        timer.schedule(key, delayMs) { onTimerFired(key) }
    }

    private fun onTimerFired(key: String) {
        val action = synchronized(pendingTimers) { pendingTimers.remove(key)?.action } ?: return
        action()
    }

    private fun freezeTimers() {
        timer.cancelAll()
        // pendingTimers 保留：恢复时按 fireAt - now 重排
    }

    private fun unfreezeTimers() {
        val now = clock.nowMs()
        val entries = synchronized(pendingTimers) { pendingTimers.toList() }
        for ((key, pending) in entries) {
            val remaining = pending.fireAtMs - now
            if (remaining <= 0L) {
                synchronized(pendingTimers) { pendingTimers.remove(key) }
                step { handleTimer(key) }
            } else {
                timer.schedule(key, remaining) { onTimerFired(key) }
            }
        }
    }

    private fun handleTimer(key: String) {
        if (showState != ShowState.RUNNING) return
        val turn = activeTurn ?: return
        when (key) {
            TIMER_GEN -> if (turn.stage == TalkShowTurnStage.GENERATING && generationTurnId == turn.turnId) {
                lastError = "台词生成超时（${configLive().generationTimeoutMs}ms），使用兜底短句"
                lineProvider?.cancelGeneration(turn.turnId)
                generationTurnId = null
                beginAudio(turn, fallbackLine(turn.kind))
            }
            TIMER_PREP -> if (turn.stage == TalkShowTurnStage.PREPARING_AUDIO) {
                lastError = "首音频起播超时，回合按失败处理"
                speechPlayer.cancelActive("prep-timeout")
                finishTurn(turn, TalkShowTurnEndReason.FAILED)
            }
            TIMER_PERFORM -> if (turn.stage == TalkShowTurnStage.PERFORMING) {
                lastError = "表演完成回调超时，强制收尾"
                performDirector?.onCancel("perform-timeout")
                finishTurn(turn, TalkShowTurnEndReason.TIMEOUT, 0L)
            }
        }
        publish()
    }

    // ── 台词素材（模板 → LLM → 兜底 三级，docs §5.2/§7/§9）───────────

    /** 有台词模板的轮次（礼物答谢）直接定稿，不进 LLM；其余返回 null 走生成。 */
    private fun fixedLineFor(kind: TurnKind): String? {
        if (kind != TurnKind.GIFT_THANKS) return null
        val round = currentRound ?: return null
        val rule = round.rule ?: return null
        if (rule.lines.isEmpty()) return null
        val line = rule.lines[giftLineCursor++ % rule.lines.size]
        val gift = round.event as? DanmakuEvent.Gift
        return TalkShowPrompt.clean(
            applyTemplate(
                line,
                mapOf(
                    "user" to (gift?.user ?: "家人们"),
                    "gift" to (gift?.gift ?: "礼物"),
                    "count" to (gift?.count?.toString() ?: ""),
                ),
            ),
            configLive().maxLineChars,
        )
    }

    private fun fallbackLine(kind: TurnKind): String {
        val round = currentRound
        val pool = FALLBACK_LINES[kind].orEmpty().ifEmpty { FALLBACK_LINES.getValue(TurnKind.IDLE_CHAT) }
        val line = pool[fallbackCursor++ % pool.size]
        val gift = round?.event as? DanmakuEvent.Gift
        return applyTemplate(
            line,
            mapOf(
                "user" to (gift?.user ?: "家人们"),
                "gift" to (gift?.gift ?: "礼物"),
                "count" to (gift?.count?.toString() ?: ""),
                "total" to (round?.likeTotal ?: likeTotal).toString(),
            ),
        )
    }

    private fun applyTemplate(template: String, values: Map<String, String>): String =
        // 右花括号必须转义：桌面 JVM 容忍孤立 '}'（单测测不出），ART/libcore 抛 PatternSyntaxException
        Regex("\\{(\\w+)\\}").replace(template) { m -> values[m.groupValues[1]] ?: m.value }

    /** 礼物名精确/子串匹配 → 规则；未命中走 fallback（docs §9）。 */
    private fun matchGiftRule(giftName: String): TalkShowConfigDto.GiftRule? {
        val rules = config?.giftRules ?: return null
        rules.firstOrNull { r -> r.match.any { it.equals(giftName, ignoreCase = true) } }?.let { return it }
        rules.firstOrNull { r -> r.match.any { it.isNotBlank() && giftName.contains(it, ignoreCase = true) } }
            ?.let { return it }
        return rules.firstOrNull { it.fallback }
    }

    /** performer 语义解析：recipient/partner/台位 ID/主播名 → 台位 ID；不可解析回落默认。 */
    private fun resolvePerformer(performer: String?, defaultId: String): String {
        val p = performer?.trim()?.lowercase() ?: return defaultId
        return when {
            p.isEmpty() || p == TalkShowConfigSchema.PERFORMER_RECIPIENT -> defaultId
            p == TalkShowConfigSchema.PERFORMER_PARTNER -> TalkShowIds.other(defaultId)
            else -> {
                val hostIdx = config?.hosts?.indexOfFirst { it.name.trim().lowercase() == p } ?: -1
                when {
                    hostIdx == 0 -> TalkShowIds.A
                    hostIdx == 1 -> TalkShowIds.B
                    else -> TalkShowIds.ALL.firstOrNull { it.lowercase() == p } ?: defaultId
                }
            }
        }
    }

    // ── 查询辅助 ────────────────────────────────────────────────────────

    private fun hostOf(id: String): TalkShowConfigDto.HostDto {
        val hosts = config?.hosts ?: error("主播配置未加载")
        return if (id == TalkShowIds.B) hosts[1] else hosts[0]
    }

    private fun buildLineRequest(turn: TalkShowActiveTurn): LineRequest {
        val host = hostOf(turn.speakerId)
        val partner = hostOf(TalkShowIds.other(turn.speakerId))
        val round = currentRound
        val gift = round?.event as? DanmakuEvent.Gift
        return LineRequest(
            turnId = turn.turnId,
            epoch = turn.epoch,
            hostId = turn.speakerId,
            hostName = host.name,
            partnerId = TalkShowIds.other(turn.speakerId),
            partnerName = partner.name,
            kind = turn.kind,
            role = turn.role,
            topic = round?.topic,
            wall = round?.wall ?: emptyList(),
            partnerLastLine = lastPlayedLineOf(TalkShowIds.other(turn.speakerId)),
            giftUser = gift?.user,
            giftName = gift?.gift,
            giftCount = gift?.count,
            likeTotal = round?.likeTotal,
            maxLineChars = configLive().maxLineChars,
            recent = synchronized(transcript) { transcript.toList() },
        )
    }

    private fun lastPlayedLineOf(speakerId: String): String? =
        synchronized(transcript) {
            transcript.lastOrNull { it.speakerId == speakerId && it.status == TalkShowTranscriptStatus.PLAYED }?.text
        }

    private fun consumedSoFar(turn: TalkShowActiveTurn): Long {
        val started = audioStartedAtMs ?: return 0L
        if (turn.stage != TalkShowTurnStage.SPEAKING) return 0L
        return (clock.nowMs() - started).coerceAtLeast(0L)
    }

    private fun recordTranscript(
        turn: TalkShowActiveTurn,
        reason: TalkShowTurnEndReason,
        consumedMs: Long,
        status: TalkShowTranscriptStatus,
    ) {
        val entry = TranscriptEntry(
            turnId = turn.turnId,
            epoch = epoch,
            roundIndex = roundSeq,
            speakerId = turn.speakerId,
            kind = turn.kind,
            role = turn.role,
            text = turn.text ?: "",
            status = status,
            endReason = reason,
            consumedMs = consumedMs,
            wallUsers = currentRound?.wall?.map { it.user } ?: emptyList(),
        )
        synchronized(transcript) {
            transcript.addLast(entry)
            while (transcript.size > TRANSCRIPT_WINDOW) transcript.removeFirst()
        }
        emit(TalkShowEvent.TranscriptAppended(entry))
    }

    private fun teardownForReset() {
        lineProvider?.let { p -> generationTurnId?.let { p.cancelGeneration(it) } }
        speechPlayer.cancelActive("reset")
        timer.cancelAll()
        pendingTimers.clear()
        activeTurn = null
        frozenTurn = null
        currentRound = null
        generationTurnId = null
        audioStartedAtMs = null
        roundSeq = 0
        turnSeq = 0L
        lastLeadId = null
        consecutiveLeads = 0
        topicCursor = 0
        fallbackCursor = 0
        giftLineCursor = 0
        likeTotal = 0
        milestoneIdx = 0
        enterCount = 0
        synchronized(transcript) { transcript.clear() }
        lastError = null
        picker.reset()
    }

    /**
     * 串行执行（同步蹦床）：所有状态迁移不含挂起点，重入（台词/播放/表演在引擎
     * 调用内同步回调）时入队、外层收尾后迭代排空。与 DebateEngine 的差异仅一处：
     * 台词生成回调可能来自任意线程，因此蹦床整体加锁——同线程重入不受影响
     * （synchronized 可重入），跨线程回调在此排队，单线程事实源不变。
     */
    private var stepping = false
    private val stepQueue = ArrayDeque<() -> Unit>()
    private val stepLock = Any()

    private fun step(block: () -> Unit) {
        synchronized(stepLock) {
            if (stepping) {
                stepQueue += block
                return
            }
            stepping = true
            try {
                block()
                while (stepQueue.isNotEmpty()) {
                    stepQueue.removeFirst().invoke()
                }
            } catch (t: Throwable) {
                android.util.Log.e(TAG, "engine step crashed", t)
                lastError = "engine step: ${t.javaClass.simpleName}: ${t.message}"
                showState = ShowState.STOPPED
                publish()
            } finally {
                stepping = false
                stepQueue.clear()
            }
        }
    }

    private fun emit(event: TalkShowEvent) {
        _events.tryEmit(event)
    }

    private fun reject(command: String, reason: String) {
        emit(TalkShowEvent.Rejected(command, reason))
        publish()
    }

    private fun publish() {
        val turn = activeTurn
        _state.value = TalkShowPublicState(
            showState = showState,
            epoch = epoch,
            showId = config?.showId,
            roundIndex = roundSeq,
            currentRoundKind = currentRound?.kind,
            currentTurn = turn?.let {
                TalkShowTurnSnapshot(it.turnId, it.speakerId, it.kind, it.role, it.stage, frozenTurn != null)
            },
            danmakuPoolSize = picker.chatCount,
            pendingEventCount = picker.pendingEventCount,
            likeTotal = likeTotal,
            nextLikeMilestone = configLive().likeMilestones.getOrNull(milestoneIdx),
            lastError = lastError,
        )
    }

    private fun configLive(): TalkShowConfigDto.LiveParamsDto =
        config?.live ?: TalkShowConfigDto.LiveParamsDto()

    /** 内置兜底短句池（docs §5.2「备用短句池（寒暄类兜底稿）」），超时/空文轮换取用。 */
    private val FALLBACK_LINES: Map<TurnKind, List<String>> = mapOf(
        TurnKind.OPENING to listOf("家人们晚上好，欢迎来到直播间，今天我们俩陪大家唠嗑！"),
        TurnKind.CHAT to listOf("这条弹幕有点意思，我们来聊聊～", "弹幕都刷起来了，随机翻一个回应一下！"),
        TurnKind.GIFT_THANKS to listOf("谢谢 {user} 送的{gift}，爱你哟！"),
        TurnKind.FOLLOW_THANKS to listOf("谢谢 {user} 的关注，以后就是自己人了！"),
        TurnKind.LIKE_MILESTONE to listOf("点赞冲到 {total} 啦，家人们太给力了，继续刷起来！"),
        TurnKind.IDLE_CHAT to listOf(
            "点点关注不迷路，想听什么弹幕里告诉我～",
            "直播间冷场啦，弹幕动起来，让我看到你们！",
        ),
    )

    // ── TopicPicker（docs §5.1 优先级链的独立实现，纯内存无时钟依赖）──

    /**
     * 优先级 = 优先事件(大额礼物/关注) > 普通答谢事件(普通礼物当前轮完成后消费)
     * > 点赞里程碑(跨窗) > 聚合窗口内弹幕簇(≥1 条，窗口攒簇) > null(话题池/寒暄)。
     * Chat 进池不即时消费：最旧一条等满聚合窗口才放行，窗口内到齐的合并成一墙。
     */
    internal class TopicPicker(private val windowMs: Long, private val poolCapacity: Int) {

        sealed class Pick {
            data class Event(val pending: PendingEvent) : Pick()
            data class Milestone(val likeTotal: Int) : Pick()
            data class ChatBatch(val items: List<ChatItem>) : Pick()
        }

        data class PendingEvent(val event: DanmakuEvent, val rule: TalkShowConfigDto.GiftRule?)

        data class ChatItem(val user: String, val text: String, val arrivedAtMs: Long)

        private val priorityQueue = ArrayDeque<PendingEvent>()
        private val normalQueue = ArrayDeque<PendingEvent>()
        private val chats = ArrayDeque<ChatItem>()
        private var pendingLikeTotal: Int? = null
        private var likeCrossedAtMs: Long? = null

        val chatCount: Int get() = chats.size
        val pendingEventCount: Int get() = priorityQueue.size + normalQueue.size

        fun addChat(user: String, text: String, atMs: Long) {
            if (text.isBlank()) return
            if (chats.size >= poolCapacity) chats.removeFirst() // 池上限丢最旧
            chats.addLast(ChatItem(user, text, atMs))
        }

        fun addPriority(pending: PendingEvent) {
            priorityQueue.addLast(pending)
        }

        fun addNormal(pending: PendingEvent) {
            normalQueue.addLast(pending)
        }

        /** 点赞跨里程碑：窗口内合并计数，首个跨越时刻起算成熟窗口。 */
        fun onLikeCrossed(total: Int, nowMs: Long) {
            pendingLikeTotal = total
            if (likeCrossedAtMs == null) likeCrossedAtMs = nowMs
        }

        fun pick(nowMs: Long): Pick? {
            priorityQueue.removeFirstOrNull()?.let { return Pick.Event(it) }
            normalQueue.removeFirstOrNull()?.let { return Pick.Event(it) }
            val crossedAt = likeCrossedAtMs
            if (crossedAt != null && nowMs - crossedAt >= windowMs) {
                val total = pendingLikeTotal ?: 0
                pendingLikeTotal = null
                likeCrossedAtMs = null
                return Pick.Milestone(total)
            }
            val oldest = chats.firstOrNull() ?: return null
            if (nowMs - oldest.arrivedAtMs < windowMs) return null // 节流：窗口内继续攒簇
            val batch = mutableListOf(oldest)
            chats.removeFirst()
            val horizon = oldest.arrivedAtMs + windowMs
            while (chats.isNotEmpty() && chats.first().arrivedAtMs <= horizon) {
                batch += chats.removeFirst()
            }
            return Pick.ChatBatch(batch)
        }

        fun reset() {
            priorityQueue.clear()
            normalQueue.clear()
            chats.clear()
            pendingLikeTotal = null
            likeCrossedAtMs = null
        }
    }

    companion object {
        const val TAG = "TalkShowEngine"
        const val TIMER_GEN = "gen"
        const val TIMER_PREP = "prep"
        const val TIMER_PERFORM = "perform"

        /** 弹幕池上限（docs §5.1「池上限丢最旧」）。 */
        const val DANMAKU_POOL_CAPACITY = 50

        /** transcript 环形窗口（docs §5.2 长播稳定性）。 */
        const val TRANSCRIPT_WINDOW = 16

        /**
         * 表演完成回调护栏（vrma/VFX 时长不可知）：超时强制收尾，防令牌永久卡死。
         * 正常路径表演时长以回调为准，护栏只兜底。
         */
        const val PERFORM_GUARD_MS = 120_000L
    }
}
