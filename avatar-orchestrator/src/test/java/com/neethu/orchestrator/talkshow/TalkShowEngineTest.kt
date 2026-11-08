package com.neethu.orchestrator.talkshow

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 轮次引擎全流程虚拟时钟验证（docs/talkshow-feasibility.md §5.3 门禁）：
 * 轮换交替 / PRIORITY_EVENT 插队次序 / epoch 防迟到 / 聚合窗口节流与池上限 /
 * 表演轮占用与完成回调 / 点赞里程碑合并 / 暂停恢复账目 / 连续同讲上限 / 兜底短句。
 *
 * 测试驱动约定：台词缝 [DeferredLineProvider] 把生成结果挂起为待投递回调，
 * 由测试逐次 [DeferredLineProvider.deliverNext] 放行——若全同步放行，纯本地
 * 兜底 + 自动播完会让「事件驱动 + 无终点」的直播在单个蹦床里无限续链。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TalkShowEngineTest {

    // ── 测试替身 ────────────────────────────────────────────────────────

    class TestClock(var now: Long = 10_000L) : com.neethu.orchestrator.debate.DebateClock {
        override fun nowMs(): Long = now
        fun advance(ms: Long) { now += ms }
    }

    class TestTimer : com.neethu.orchestrator.debate.DebateTimer {
        class Pending(val key: String, val fireAt: Long, val action: () -> Unit)
        val pending = linkedMapOf<String, Pending>()
        var clock: TestClock? = null

        override fun schedule(key: String, delayMs: Long, onFire: () -> Unit) {
            pending[key] = Pending(key, (clock?.now ?: 0L) + delayMs, onFire)
        }

        override fun cancel(key: String) { pending.remove(key) }
        override fun cancelAll() { pending.clear() }

        fun fire(key: String) {
            val p = pending.remove(key) ?: error("timer $key not scheduled")
            p.action()
        }

        fun armed(key: String): Boolean = pending.containsKey(key)
    }

    /** 可编程发言播放层：auto 模式在 start 时自动报「音频起播 + 播完」。 */
    class FakeSpeechPlayer : TalkShowSpeechPlayer {
        val startedTurns = mutableListOf<TalkShowActiveTurn>()
        val startedTexts = mutableListOf<String>()
        val cancelReasons = mutableListOf<String>()
        var autoMode: AutoMode = AutoMode.NONE
        var consumeMsPerTurn: Long = 100L
        var clock: TestClock? = null

        enum class AutoMode { NONE, COMPLETE }

        lateinit var engine: TalkShowEngine

        override fun start(turn: TalkShowActiveTurn, text: String) {
            startedTurns += turn
            startedTexts += text
            if (autoMode == AutoMode.COMPLETE) {
                engine.notifySpeechAudioStarted(turn.epoch, turn.turnId)
                clock?.advance(consumeMsPerTurn)
                engine.notifySpeechCompleted(
                    turn.epoch, turn.turnId, interrupted = false, consumedOverrideMs = consumeMsPerTurn,
                )
            }
        }

        override fun cancelActive(reason: String) { cancelReasons += reason }
        override fun release() = Unit
    }

    /** 表演执行缝：HOLD = 挂起等测试放行；AUTO = 立即报完成。 */
    class FakePerformDirector : TalkShowPerformDirector {
        val commands = mutableListOf<PerformCommand>()
        val cancelReasons = mutableListOf<String>()
        var hold = true
        lateinit var engine: TalkShowEngine

        override fun onPerform(command: PerformCommand) {
            commands += command
            if (!hold) engine.notifyPerformFinished(engine.state.value.epoch, command.turnId)
        }

        override fun onCancel(reason: String) { cancelReasons += reason }

        fun release() {
            val c = commands.last()
            engine.notifyPerformFinished(engine.state.value.epoch, c.turnId)
        }
    }

    /** 台词缝：请求挂起，测试逐个放行预置响应；队列空 = null（走兜底短句）。 */
    class DeferredLineProvider : TalkShowLineProvider {
        val requests = mutableListOf<LineRequest>()
        val responses = ArrayDeque<String?>()
        val cancelledTurnIds = mutableListOf<Long>()
        private val pendingCallbacks = ArrayDeque<(String?) -> Unit>()

        override fun generateLine(request: LineRequest, onResult: (String?) -> Unit) {
            requests += request
            pendingCallbacks += onResult
        }

        override fun cancelGeneration(turnId: Long) { cancelledTurnIds += turnId }

        /** 放行最旧的一个在途生成（无在途时为 no-op）。 */
        fun deliverNext() {
            val cb = pendingCallbacks.removeFirstOrNull() ?: return
            cb(responses.removeFirstOrNull())
        }
    }

    // ── 装配 ────────────────────────────────────────────────────────────

    private class Harness(
        val live: TalkShowConfigDto.LiveParamsDto = TalkShowConfigDto.LiveParamsDto(danmakuWindowMs = 1_000L),
        val topics: List<String> = listOf("话题一：最近的流行梗", "话题二：周末去哪玩"),
        val giftRules: List<TalkShowConfigDto.GiftRule> = emptyList(),
    ) {
        val clock = TestClock()
        val timer = TestTimer().apply { this.clock = clock }
        val player = FakeSpeechPlayer()
        val perform = FakePerformDirector()
        val provider = DeferredLineProvider()
        val events = mutableListOf<TalkShowEvent>()
        lateinit var engine: TalkShowEngine

        val eventScope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())

        fun build(cfg: TalkShowConfigDto = quickConfig(live, topics, giftRules)) {
            engine = TalkShowEngine(clock, timer, player, perform, provider)
            player.engine = engine
            player.clock = clock
            perform.engine = engine
            eventScope.launch { engine.events.collect { events += it } }
            engine.load(cfg)
            engine.notifyLoadCompleted()
        }

        fun turnStarts() = events.filterIsInstance<TalkShowEvent.TurnStarted>()
        fun turnEnds() = events.filterIsInstance<TalkShowEvent.TurnEnded>()
        fun rejections() = events.filterIsInstance<TalkShowEvent.Rejected>()
        fun speakersInOrder(): List<String> = turnStarts().map { it.turn.speakerId }
        fun current(): TalkShowTurnSnapshot? = engine.state.value.currentTurn
        fun leadStartsOf(kind: TurnKind): List<String> =
            turnStarts().filter { it.turn.kind == kind && it.turn.role == LineRole.LEAD }.map { it.turn.speakerId }
        fun lastRequest(): LineRequest? = provider.requests.lastOrNull()
    }

    // ── 轮换交替 ────────────────────────────────────────────────────────

    @Test
    fun `开场后轮流保底_轮次内lead与react交替_轮间令牌轮换`() {
        val h = Harness()
        h.build()
        h.player.autoMode = FakeSpeechPlayer.AutoMode.COMPLETE
        h.engine.start()

        // 开场轮：A 主讲 + B 接话；之后话题轮 lead 轮换 B → A
        h.provider.deliverNext() // turn1 A 完成 → turn2 B
        h.provider.deliverNext() // turn2 B 完成 → 话题一轮 turn3 B 主讲
        h.provider.deliverNext() // turn3 完成 → turn4 A 接话
        h.provider.deliverNext() // turn4 完成 → 话题二轮 turn5 A 主讲

        assertEquals(listOf("A", "B", "B", "A", "A"), h.speakersInOrder())
        assertEquals(listOf(TurnKind.OPENING, TurnKind.OPENING, TurnKind.CHAT, TurnKind.CHAT, TurnKind.CHAT),
            h.turnStarts().map { it.turn.kind })
        val leads = h.turnStarts().filter { it.turn.role == LineRole.LEAD }.map { it.turn.speakerId }
        assertEquals(listOf("A", "B", "A"), leads)
        assertEquals(ShowState.RUNNING, h.engine.state.value.showState)
    }

    @Test
    fun `话题池按序消费_耗尽后进入寒暄循环`() {
        val h = Harness(topics = listOf("话题一", "话题二"))
        h.build()
        h.player.autoMode = FakeSpeechPlayer.AutoMode.COMPLETE
        h.engine.start()
        repeat(6) { h.provider.deliverNext() } // 开场轮 + 话题一 + 话题二 → 寒暄

        val kinds = h.turnStarts().map { it.turn.kind }
        assertTrue(kinds.containsAll(listOf(TurnKind.OPENING, TurnKind.CHAT, TurnKind.IDLE_CHAT)))
        assertEquals(TurnKind.IDLE_CHAT, h.current()!!.kind)
        // 寒暄轮免接话：当前轮只有主讲一人
        val idleTurn = h.turnStarts().last { it.turn.kind == TurnKind.IDLE_CHAT }
        assertEquals(LineRole.LEAD, idleTurn.turn.role)
    }

    // ── 优先事件插队 ────────────────────────────────────────────────────

    @Test
    fun `大额礼物优先于先到的弹幕_当前轮播完立即插入答谢轮`() {
        val highRule = TalkShowConfigDto.GiftRule(match = listOf("嘉年华"), priority = "high")
        val h = Harness(giftRules = listOf(highRule))
        h.build()
        h.player.autoMode = FakeSpeechPlayer.AutoMode.COMPLETE
        h.engine.start()
        h.provider.deliverNext()
        h.provider.deliverNext() // 开场轮完成 → 话题一轮 turn3 在途生成

        h.engine.injectEvent(DanmakuEvent.Chat("路人甲", "今天穿得不错啊"))
        h.engine.injectEvent(DanmakuEvent.Gift("土豪哥", "嘉年华", 1)) // priority high → 插队

        h.provider.deliverNext() // turn3 完成 → turn4
        h.provider.deliverNext() // 话题一轮完成 → 答谢轮插队

        assertEquals(TurnKind.GIFT_THANKS, h.current()!!.kind)
        // 答谢主角：轮换令牌（lastLead=B → 默认 A）
        assertEquals("A", h.current()!!.speakerId)

        // 弹幕未过窗口前不消费：答谢后先话题池兜底
        h.provider.deliverNext()
        assertEquals(TurnKind.CHAT, h.current()!!.kind)
        // 时钟推过聚合窗口；话题二轮（含接话）播完 → 弹幕簇成墙
        h.clock.advance(1_000L)
        h.provider.deliverNext()
        h.provider.deliverNext()
        val wallRequest = h.provider.requests.last { it.wall.isNotEmpty() }
        assertEquals(listOf("路人甲"), wallRequest.wall.map { it.user })
    }

    @Test
    fun `普通礼物不插队但当前轮完成后即消费_先于弹幕簇`() {
        val h = Harness()
        h.build()
        h.player.autoMode = FakeSpeechPlayer.AutoMode.COMPLETE
        h.engine.start()
        h.provider.deliverNext()
        h.provider.deliverNext() // 话题一轮 turn3 在途

        h.engine.injectEvent(DanmakuEvent.Chat("路人甲", "弹幕"))
        h.engine.injectEvent(DanmakuEvent.Gift("小心心哥", "小心心", 1)) // 1 < 阈值10 → 普通
        assertEquals(1, h.engine.state.value.pendingEventCount)

        h.provider.deliverNext()
        h.provider.deliverNext() // 话题一轮完成 → 普通礼物答谢（先于未成熟的弹幕簇）

        assertEquals(TurnKind.GIFT_THANKS, h.current()!!.kind)
        assertEquals("A", h.current()!!.speakerId) // 轮换令牌：话题一轮主讲 B → 答谢 A
    }

    // ── epoch / turnId 防迟到 ───────────────────────────────────────────

    @Test
    fun `迟到旧epoch与旧turnId回调被忽略_不会推进轮次`() {
        val h = Harness()
        h.build()
        h.player.autoMode = FakeSpeechPlayer.AutoMode.COMPLETE
        h.engine.start() // turn1 在途生成
        val epoch = h.engine.state.value.epoch
        val oldTurnId = h.current()!!.turnId
        h.provider.responses.add("开场词")
        h.provider.deliverNext() // turn1 播完 → turn2 在途
        assertTrue(h.current()!!.turnId != oldTurnId)

        val ends = h.turnEnds().size
        h.engine.notifySpeechCompleted(epoch - 1, oldTurnId, false)
        h.engine.notifySpeechCompleted(epoch, oldTurnId, false)
        h.engine.notifySpeechAudioStarted(epoch - 1, h.current()!!.turnId)
        h.engine.notifyPerformFinished(epoch - 1, h.current()!!.turnId)
        h.engine.notifySpeechFailed(epoch + 1, h.current()!!.turnId, RuntimeException("迟到"))
        assertEquals(ends, h.turnEnds().size)
        assertEquals(2L, h.current()!!.turnId)
    }

    @Test
    fun `重载递增epoch_旧台词生成回调被丢弃`() {
        val h = Harness()
        h.build()
        h.engine.start() // turn1 在途生成（epoch=1）
        h.engine.stop("test")
        h.engine.load(quickConfig(h.live, listOf("话题一"), emptyList())) // teardown + epoch++
        h.engine.notifyLoadCompleted()
        assertEquals(2L, h.engine.state.value.epoch) // load 自 IDLE 起 epoch 0→1，重载 1→2

        h.player.autoMode = FakeSpeechPlayer.AutoMode.COMPLETE
        h.engine.start() // 新 epoch 的 turn2 在途生成
        h.provider.deliverNext() // 先投递旧 epoch 的迟到台词 → 必须被丢弃
        assertTrue(h.player.startedTurns.isEmpty())
        h.provider.deliverNext() // 新请求正常起播
        assertEquals(1, h.player.startedTurns.size)
        assertEquals(ShowState.RUNNING, h.engine.state.value.showState)
    }

    // ── 聚合窗口节流与池上限 ────────────────────────────────────────────

    @Test
    fun `弹幕进池不即时消费_攒满聚合窗口成一墙`() {
        val h = Harness(live = TalkShowConfigDto.LiveParamsDto(danmakuWindowMs = 500L), topics = listOf("话题一"))
        h.build()
        h.player.autoMode = FakeSpeechPlayer.AutoMode.COMPLETE
        h.engine.start()
        h.provider.deliverNext()
        h.provider.deliverNext() // 开场轮完成 → 话题一轮 turn3 在途

        h.engine.injectEvent(DanmakuEvent.Chat("u1", "一"))
        h.engine.injectEvent(DanmakuEvent.Chat("u2", "二"))
        assertEquals(2, h.engine.state.value.danmakuPoolSize)

        h.provider.deliverNext() // turn3 完成（窗口内：不消费弹幕，话题池空 → 寒暄）
        h.provider.deliverNext() // 寒暄轮完成（仍未满窗）
        assertEquals(TurnKind.IDLE_CHAT, h.current()!!.kind)

        h.clock.advance(400L) // u1 已等待 >500ms
        h.provider.deliverNext() // 寒暄完成 → 弹幕簇成墙
        assertEquals(TurnKind.CHAT, h.current()!!.kind)
        val req = h.lastRequest()!!
        assertEquals(listOf("u1", "u2"), req.wall.map { it.user })
        assertEquals(0, h.engine.state.value.danmakuPoolSize)
    }

    @Test
    fun `弹幕池超上限丢最旧_窗口成熟时批量消费`() {
        val h = Harness(live = TalkShowConfigDto.LiveParamsDto(danmakuWindowMs = 100L), topics = emptyList())
        h.build()
        h.player.autoMode = FakeSpeechPlayer.AutoMode.COMPLETE
        h.engine.start()
        repeat(55) { h.engine.injectEvent(DanmakuEvent.Chat("u${it + 1}", "弹幕$it")) }
        assertEquals(TalkShowEngine.DANMAKU_POOL_CAPACITY, h.engine.state.value.danmakuPoolSize)

        h.clock.advance(200L)
        h.provider.deliverNext() // 开场主讲完成 → react
        h.provider.deliverNext() // 开场轮完成 → 弹幕批量消费
        val req = h.lastRequest()!!
        assertEquals(TurnKind.CHAT, h.current()!!.kind)
        assertEquals(TalkShowEngine.DANMAKU_POOL_CAPACITY, req.wall.size)
        assertEquals("u6", req.wall.first().user) // 最旧的 5 条被丢
    }

    // ── 表演插幕 ────────────────────────────────────────────────────────

    @Test
    fun `礼物答谢走模板_表演轮占用令牌直到完成回调`() {
        val rule = TalkShowConfigDto.GiftRule(
            match = listOf("嘉年华"), performer = "recipient", animation = "animations/dance.vrma",
            vfx = "confetti", lines = listOf("哇！{user} 的{gift}太豪横了！"), priority = "high", bothReact = true,
        )
        val h = Harness(giftRules = listOf(rule))
        h.build()
        h.player.autoMode = FakeSpeechPlayer.AutoMode.COMPLETE
        h.engine.start()
        h.provider.deliverNext()
        h.provider.deliverNext() // 开场轮完成 → 话题一轮 turn3 在途
        h.engine.injectEvent(DanmakuEvent.Gift("土豪哥", "嘉年华", 1)) // priority high → 插队
        h.provider.deliverNext() // turn3 完成 → turn4
        h.provider.deliverNext() // 话题一轮完成 → 答谢轮（模板直出）→ 表演插幕

        // 主讲答谢（模板，无生成请求）→ 表演轮占用令牌
        assertEquals(TalkShowTurnStage.PERFORMING, h.current()!!.stage)
        assertEquals(TurnKind.GIFT_PERFORM, h.current()!!.kind)
        assertEquals("A", h.current()!!.speakerId)
        assertTrue(h.timer.armed(TalkShowEngine.TIMER_PERFORM))
        assertTrue(h.player.startedTexts.any { it.startsWith("哇！土豪哥 的嘉年华") })
        val cmd = h.perform.commands.single()
        assertEquals("animations/dance.vrma", cmd.animation)
        assertEquals("confetti", cmd.vfx)
        assertTrue(cmd.loop == false)

        // 完成回调前：不开新轮；回调后：搭档惊叹接话
        h.perform.release()
        assertEquals(TurnKind.GIFT_THANKS, h.current()!!.kind)
        assertEquals("B", h.current()!!.speakerId) // bothReact → 搭档
        assertEquals(LineRole.REACT, h.current()!!.role)
        h.provider.deliverNext()
        assertTrue(h.turnEnds().any { it.kind == TurnKind.GIFT_PERFORM && it.reason == TalkShowTurnEndReason.COMPLETED })
    }

    @Test
    fun `表演完成回调超时被护栏强制收尾_轮次继续`() {
        val rule = TalkShowConfigDto.GiftRule(
            match = listOf("火箭"), animation = "animations/rocket.vrma", priority = "high",
        )
        val h = Harness(giftRules = listOf(rule))
        h.build()
        h.player.autoMode = FakeSpeechPlayer.AutoMode.COMPLETE
        h.engine.start()
        h.provider.deliverNext()
        h.provider.deliverNext() // 开场轮完成 → 话题一轮 turn3 在途
        h.engine.injectEvent(DanmakuEvent.Gift("土豪哥", "火箭", 1)) // priority high → 插队
        repeat(4) { h.provider.deliverNext() } // 话题一轮 + 答谢生成 → 表演在途（HOLD）

        assertEquals(TalkShowTurnStage.PERFORMING, h.current()!!.stage)
        h.timer.fire(TalkShowEngine.TIMER_PERFORM)

        assertTrue(h.perform.cancelReasons.contains("perform-timeout"))
        val performEnd = h.turnEnds().last { it.kind == TurnKind.GIFT_PERFORM }
        assertEquals(TalkShowTurnEndReason.TIMEOUT, performEnd.reason)
        // bothReact 未开 → 表演后直接下一轮
        assertFalse(h.current()!!.frozen)
        assertTrue(h.current()!!.turnId > performEnd.turnId)
    }

    // ── 点赞里程碑 ──────────────────────────────────────────────────────

    @Test
    fun `点赞窗口内合并计数_跨里程碑才生成一次播报轮`() {
        val h = Harness(live = TalkShowConfigDto.LiveParamsDto(danmakuWindowMs = 1_000L), topics = listOf("话题一"))
        h.build()
        h.player.autoMode = FakeSpeechPlayer.AutoMode.COMPLETE
        h.engine.start()
        h.provider.deliverNext()
        h.provider.deliverNext() // 话题一轮 turn3 在途

        h.engine.injectEvent(DanmakuEvent.Like("u", 300))
        assertEquals(500, h.engine.state.value.nextLikeMilestone)
        h.engine.injectEvent(DanmakuEvent.Like("u", 250)) // 合并 550 ≥ 500 → 跨越
        assertEquals(550, h.engine.state.value.likeTotal)
        assertEquals(1000, h.engine.state.value.nextLikeMilestone)

        // 窗口未满前不播报：先走完话题/寒暄
        repeat(3) { h.provider.deliverNext() }
        assertFalse(h.turnStarts().any { it.turn.kind == TurnKind.LIKE_MILESTONE })
        h.clock.advance(1_000L)
        h.provider.deliverNext()

        assertEquals(TurnKind.LIKE_MILESTONE, h.current()!!.kind)
        val req = h.provider.requests.last { it.kind == TurnKind.LIKE_MILESTONE }
        assertEquals(550, req.likeTotal)
        h.provider.deliverNext() // 播报轮完成
        assertEquals(
            1,
            h.turnStarts().count { it.turn.kind == TurnKind.LIKE_MILESTONE && it.turn.role == LineRole.LEAD },
        ) // 合并只播报一次
    }

    // ── 连续同讲上限 ────────────────────────────────────────────────────

    @Test
    fun `答谢人连续主讲达上限后强制换搭档接棒`() {
        val rule = TalkShowConfigDto.GiftRule(match = listOf("火箭"), performer = "A") // 每次都指定 A
        val h = Harness(giftRules = listOf(rule))
        h.build()
        h.player.autoMode = FakeSpeechPlayer.AutoMode.COMPLETE
        h.engine.start()
        h.provider.deliverNext()
        h.provider.deliverNext() // 开场轮完成 → 话题一轮 turn3 在途（lead B）
        // 礼物在话题轮完成前入队 → 三个答谢轮连续衔接（中间无其它轮打断链）
        repeat(3) { h.engine.injectEvent(DanmakuEvent.Gift("u", "火箭", 1)) }
        repeat(5) { h.provider.deliverNext() } // 话题一轮 + 火箭答谢×3

        // 答谢1 A（承接话题轮轮换）→ 答谢2 A（连续第 2 轮，未达上限）
        // → 答谢3 达连续上限 2，强制 B 接棒
        assertEquals(listOf("A", "A", "B"), h.leadStartsOf(TurnKind.GIFT_THANKS))
    }

    // ── 兜底短句与清洗安全网 ────────────────────────────────────────────

    @Test
    fun `台词缝缺失或空文时用兜底短句_清洗钳制超长`() {
        val h = Harness()
        h.build()
        h.player.autoMode = FakeSpeechPlayer.AutoMode.COMPLETE
        h.engine.start()
        // 队列为空 → 全部走兜底
        h.provider.deliverNext()
        assertTrue(h.player.startedTexts.first().isNotBlank())
        assertTrue(h.engine.state.value.lastError!!.contains("兜底"))

        // 空文（清洗后为空）→ 兜底
        h.provider.responses.add("<think>只有思考没有正文</think>")
        h.provider.deliverNext()
        assertTrue(h.engine.state.value.lastError!!.contains("空台词"))

        // 超长 → 引擎侧统一钳制 ≤48 字
        h.provider.responses.add("好".repeat(60) + "！")
        h.provider.deliverNext()
        assertTrue(h.player.startedTexts.last().length <= TalkShowPrompt.MAX_LINE_CHARS)
        assertTrue(h.player.startedTexts.last().endsWith("。"))
    }

    // ── 状态机门禁 ──────────────────────────────────────────────────────

    @Test
    fun `状态门禁_未就绪拒绝_直播中禁重载_stop后可重新load`() {
        val h = Harness()
        h.engine = TalkShowEngine(h.clock, h.timer, h.player, h.perform, h.provider)
        h.player.engine = h.engine
        h.player.clock = h.clock
        h.perform.engine = h.engine
        h.eventScope.launch { h.engine.events.collect { h.events += it } }

        h.engine.start()
        assertTrue(h.rejections().any { it.command == "start" })

        h.engine.load(quickConfig(h.live, listOf("t"), emptyList()))
        assertEquals(ShowState.LOADING, h.engine.state.value.showState)
        h.engine.start()
        assertTrue(h.rejections().any { it.command == "start" })

        h.engine.injectEvent(DanmakuEvent.Chat("u", "x"))
        assertEquals(0, h.engine.state.value.danmakuPoolSize) // 非直播态静默丢弃

        h.engine.notifyLoadCompleted()
        assertEquals(ShowState.READY, h.engine.state.value.showState)
        h.engine.start()
        assertEquals(ShowState.RUNNING, h.engine.state.value.showState)

        h.engine.load(quickConfig(h.live, listOf("t"), emptyList()))
        assertTrue(h.rejections().any { it.command == "load" })

        h.engine.stop("test")
        assertEquals(ShowState.STOPPED, h.engine.state.value.showState)
        h.engine.start()
        assertTrue(h.rejections().any { it.command == "start" })

        h.engine.load(quickConfig(h.live, listOf("t"), emptyList()))
        h.engine.notifyLoadCompleted()
        assertEquals(ShowState.READY, h.engine.state.value.showState)
    }

    @Test
    fun `配置校验失败不迁移状态_错误可见`() {
        val h = Harness()
        h.build()
        h.engine.load(TalkShowConfigDto(showId = "", hosts = emptyList()))
        assertEquals(ShowState.READY, h.engine.state.value.showState) // 不迁移
        assertTrue(h.engine.state.value.lastError!!.contains("配置校验失败"))
        assertTrue(h.rejections().any { it.command == "load" })
    }

    // ── 暂停恢复账目 ────────────────────────────────────────────────────

    @Test
    fun `播音中暂停冻结_迟到回调被吞_恢复续播同一回合`() {
        val h = Harness()
        h.build()
        h.engine.start() // turn1 生成在途
        val epoch = h.engine.state.value.epoch
        h.provider.responses.add("开场词")
        h.provider.deliverNext() // 交给播放层（NONE 模式，停在 PREPARING_AUDIO）
        h.engine.notifySpeechAudioStarted(epoch, 1)
        h.clock.advance(150)

        h.engine.pause("test")
        assertEquals(ShowState.PAUSED, h.engine.state.value.showState)
        assertEquals(1, h.turnEnds().size)
        assertEquals(TalkShowTurnEndReason.PAUSED, h.turnEnds()[0].reason)
        assertEquals(150L, h.turnEnds()[0].consumedMs)
        assertTrue(h.current()!!.frozen)

        // 暂停中迟到回调：吞掉不推进
        h.engine.notifySpeechCompleted(epoch, 1, true)
        h.engine.notifySpeechAudioStarted(epoch, 1)
        assertEquals(ShowState.PAUSED, h.engine.state.value.showState)
        assertEquals(1, h.turnEnds().size)

        h.engine.resume()
        assertEquals(ShowState.RUNNING, h.engine.state.value.showState)
        assertEquals(1L, h.current()!!.turnId) // 同一回合
        assertFalse(h.current()!!.frozen)
        // 续播：同文本重新 start
        assertEquals(2, h.player.startedTexts.size)
        assertEquals(h.player.startedTexts[0], h.player.startedTexts[1])
        h.engine.notifySpeechAudioStarted(epoch, 1)
        h.engine.notifySpeechCompleted(epoch, 1, false, 100L)
        assertEquals(2L, h.current()!!.turnId) // 正常交棒下一轮
        assertEquals(2, h.turnEnds().size)
    }

    @Test
    fun `生成中暂停_取消生成账目_恢复重新发起请求`() {
        val h = Harness()
        h.build()
        h.engine.start() // turn1 生成在途
        h.engine.pause("test")

        assertTrue(h.provider.cancelledTurnIds.contains(1L))
        h.provider.deliverNext() // 暂停中的迟到台词 → 丢弃
        assertTrue(h.player.startedTurns.isEmpty())
        assertEquals(ShowState.PAUSED, h.engine.state.value.showState)

        h.engine.resume()
        assertEquals(TalkShowTurnStage.GENERATING, h.current()!!.stage)
        assertEquals(2, h.provider.requests.size) // 重新发起生成
        assertTrue(h.timer.armed(TalkShowEngine.TIMER_GEN))

        h.provider.responses.add("恢复后重新生成的台词")
        h.provider.deliverNext()
        assertEquals(1, h.player.startedTurns.size)
        assertEquals(1L, h.player.startedTurns[0].turnId)
    }

    // ── 生成超时兜底 ────────────────────────────────────────────────────

    @Test
    fun `台词生成超时取消在途请求_兜底短句顶上`() {
        val h = Harness(live = TalkShowConfigDto.LiveParamsDto(generationTimeoutMs = 300L))
        h.build()
        h.engine.start()
        assertTrue(h.timer.armed(TalkShowEngine.TIMER_GEN))
        h.clock.advance(300L)
        h.timer.fire(TalkShowEngine.TIMER_GEN)

        assertTrue(h.provider.cancelledTurnIds.contains(1L))
        assertEquals(1, h.player.startedTurns.size)
        assertTrue(h.engine.state.value.lastError!!.contains("超时"))
        // 迟到的生成结果按 stage 丢弃
        h.provider.deliverNext()
        assertEquals(1, h.player.startedTurns.size)
    }

    // ── gift_map.json 契约 ──────────────────────────────────────────────

    @Test
    fun `giftRule字段名与资产gift_map_json严格同名可解析`() {
        val json = """
        {
          "schemaVersion": 1, "showId": "demo",
          "hosts": [{"name": "阿豆", "model": "asset:///a.vrm"}, {"name": "小七", "model": "asset:///b.vrm"}],
          "giftRules": [
            {"match": ["灯牌", "粉丝团灯牌"], "performer": "recipient",
             "animation": "animations/03_打招呼与礼仪/Waving.vrma", "loop": false,
             "vfx": "lightstick_spark", "prop": "lightstick",
             "lines": ["谢谢 {user} 的{gift}，举灯牌应援给你们看！"]},
            {"match": ["嘉年华", "火箭", "抖音1号"], "priority": "high",
             "animation": "animations/08_舞蹈与表演/The Popular K-Pop Dance.vrma",
             "vfx": "confetti", "lines": ["哇！{user} 太豪横了！这波必须上才艺！"],
             "bothReact": true},
            {"fallback": true, "animation": "animations/03_打招呼与礼仪/Being Thankful While Standing.vrma",
             "lines": ["谢谢 {user} 的{gift}，爱你！"]}
          ]
        }
        """.trimIndent()
        val dto = TalkShowConfigParser.parseAndValidate(json).getOrThrow()
        assertEquals(3, dto.giftRules.size)
        val lightstick = dto.giftRules[0]
        assertEquals(listOf("灯牌", "粉丝团灯牌"), lightstick.match)
        assertEquals("recipient", lightstick.performer)
        assertEquals(false, lightstick.loop)
        assertEquals("lightstick_spark", lightstick.vfx)
        assertEquals("lightstick", lightstick.prop)
        val big = dto.giftRules[1]
        assertEquals("high", big.priority)
        assertEquals(true, big.bothReact)
        val fallback = dto.giftRules[2]
        assertTrue(fallback.fallback)
        assertTrue(fallback.match.isEmpty())
        // 未命中礼物走 fallback 规则匹配
        val h = Harness(giftRules = dto.giftRules, live = dto.live)
        h.build()
        h.player.autoMode = FakeSpeechPlayer.AutoMode.COMPLETE
        h.engine.start()
        h.engine.injectEvent(DanmakuEvent.Gift("路人", "小星星", 1))
        h.provider.deliverNext() // 开场主讲完成
        h.provider.deliverNext() // 开场轮完成 → 未命中礼物走 fallback 规则答谢（模板直出）
        assertTrue(h.player.startedTexts.any { it.startsWith("谢谢 路人 的小星星") })
        // fallback 规则带动画 → 表演插幕占用令牌
        assertEquals(TurnKind.GIFT_PERFORM, h.current()!!.kind)
        assertEquals(TalkShowTurnStage.PERFORMING, h.current()!!.stage)
    }
}

/** 双主播最小配置（文件级，仿 DebateEngineTest.quickConfig）。 */
private fun quickConfig(
    live: TalkShowConfigDto.LiveParamsDto,
    topics: List<String>,
    giftRules: List<TalkShowConfigDto.GiftRule>,
) = TalkShowConfigDto(
    showId = "show-001",
    hosts = listOf(
        TalkShowConfigDto.HostDto(name = "阿豆", model = "asset:///a.vrm", persona = "捧哏担当"),
        TalkShowConfigDto.HostDto(name = "小七", model = "asset:///b.vrm", persona = "逗哏担当"),
    ),
    live = live,
    topicPool = topics,
    giftRules = giftRules,
)
