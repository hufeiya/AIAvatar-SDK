package com.neethu.aiavatar_sdk.talkshow

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.neethu.aiadapter.openai.OpenAiCompatibleLlmAdapter
import com.neethu.aiavatar_sdk.AiChatPrefs
import com.neethu.aiavatar_sdk.parseSceneMeta
import com.neethu.aiavatar_sdk.talkshow.danmaku.DanmakuOptions
import com.neethu.aiavatar_sdk.talkshow.danmaku.DanmakuSource
import com.neethu.aiavatar_sdk.talkshow.danmaku.MockDanmakuSource
import com.neethu.aiavatar_sdk.talkshow.danmaku.SidecarDanmakuSource
import com.neethu.corelib.AvatarState
import com.neethu.corelib.stage.AvatarHandle
import com.neethu.corelib.stage.AvatarSpec
import com.neethu.corelib.stage.AvatarSpawn
import com.neethu.corelib.stage.AvatarStage
import com.neethu.orchestrator.debate.CoroutineDebateTimer
import com.neethu.orchestrator.debate.DebateClock
import com.neethu.orchestrator.facade.AIAvatarSdk
import com.neethu.orchestrator.facade.llmExtraBody
import com.neethu.orchestrator.history.InMemoryConversationStore
import com.neethu.orchestrator.session.AvatarEvent
import com.neethu.orchestrator.talkshow.LineRequest
import com.neethu.orchestrator.talkshow.LineRole
import com.neethu.orchestrator.talkshow.ShowState
import com.neethu.orchestrator.talkshow.TalkShowActiveTurn
import com.neethu.orchestrator.talkshow.TalkShowConfigDto
import com.neethu.orchestrator.talkshow.TalkShowEngine
import com.neethu.orchestrator.talkshow.TalkShowEvent
import com.neethu.orchestrator.talkshow.TalkShowIds
import com.neethu.orchestrator.talkshow.TalkShowLineProvider
import com.neethu.orchestrator.talkshow.TalkShowPrompt
import com.neethu.orchestrator.talkshow.TalkShowSpeechPlayer
import com.neethu.orchestrator.talkshow.TalkShowTurnStage
import com.neethu.orchestrator.talkshow.TurnKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 双人脱口秀舞台装配（docs/talkshow-feasibility.md §4 装配层 / §5 引擎接线 /
 * §8 镜头 / §9 礼物）。DebateRig.kt 的同构范式：场景 + 双 Avatar 显式上台
 * （不依赖舞台自动站位）、每人独立 TTS 会话、引擎三缝（播放/台词生成/表演）、
 * 镜头导演、弹幕源接线。
 *
 * 纪律（§4 职责红线）：引擎是唯一事实源，本类只装配与搬运事件，不自行推进轮次；
 * LLM 相机/走动在 ChatConfig 层禁用（[TalkShowSettings.toChatConfig]）而非靠
 * 提示词自觉；镜头只读引擎状态出图（[TalkShowCameraDirector] 与发言权解耦）；
 * corelib 零改动。
 *
 * 上台（§3.1 锚点换算，DebateRig.kt 同款）：[AvatarSpawn] 是相对 unit-cube 中心
 * (0,0,-4) 的偏移——left/right_performer 世界坐标 (±1.45,-1,-4.45)（场景 meta
 * 套用后）→ 偏移 (±1.45,0,-0.45)（y=0：归一化脚底 ≈ -1 正踩地台），yawDeg=0
 * 面向观众；场景自带桌与麦克风（§3.1），不挂配件。
 * 站姿 idle = Arms Down，说话手势 = General Conversation（SentenceStarted/
 * TurnEnded 切换，仿 DebateRig.setTalkGesture）；站立演出无坐站姿态链（§3.2）。
 *
 * OPENING（§5.1）：[start] → engine.start() 进 OPENING 轮（A 主讲 → B 接话各
 * 一段，engine.startRound 写死 A 先 B 后），两段都经 [RigLineProvider] 用各自
 * host 的 persona+context 生成开场白（TalkShowPrompt.messages 注入），随后进
 * 常规轮——rig 侧无需额外流程。
 */
class TalkShowRig(
    val appContext: Context,
    val stage: AvatarStage,
    private val globalPrefs: () -> AiChatPrefs,
    externalScope: CoroutineScope? = null,
) {
    private val TAG = "TalkShowRig"

    val rigScope: CoroutineScope = externalScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    inner class Part(
        val id: String,
        val dto: TalkShowConfigDto.HostDto,
        /** 站位世界坐标 (x, y, z)——GiftPerformer 的 VFX 锚点用（spawn 偏移 + 中心 z=-4）。 */
        val spawnWorld: FloatArray,
    ) {
        var handle: AvatarHandle? = null
        var chat: ParticipantChat? = null
    }

    val parts = linkedMapOf<String, Part>()
    var config: TalkShowConfigDto? = null
        private set

    /** 双人装载状态快照（准备页）。 */
    data class PartStatus(val id: String, val name: String, val loaded: Boolean, val ready: Boolean, val failed: Boolean)

    private val _loadStatus = MutableStateFlow<List<PartStatus>>(emptyList())
    val loadStatus: StateFlow<List<PartStatus>> get() = _loadStatus

    /** 当前字幕（发言人台位 id + 正在播的句子）。 */
    private val _subtitle = MutableStateFlow<Pair<String, String>?>(null)
    val subtitle: StateFlow<Pair<String, String>?> get() = _subtitle

    /** TTS Key 缺席等装配期错误（UI 横幅；DebateRig.speechError 同语义）。 */
    private val _speechError = MutableStateFlow<String?>(null)
    val speechError: StateFlow<String?> get() = _speechError

    /** 弹幕源状态横幅（模拟弹幕/弹幕链路两类前缀，DanmakuSource.status 透传）。 */
    private val _danmakuStatus = MutableStateFlow("")
    val danmakuStatus: StateFlow<String> get() = _danmakuStatus

    // ── 引擎与三缝 ──────────────────────────────────────────────────────

    private val monotonicClock = DebateClock { SystemClock.elapsedRealtime() }

    private val speechPlayer = RigSpeechPlayer()

    private val lineProvider = RigLineProvider()

    /** 表演执行缝（先于 engine 声明：engine 构造引用它）。 */
    val giftPerformer = GiftPerformer(appContext, this)

    val engine: TalkShowEngine = TalkShowEngine(
        clock = monotonicClock,
        timer = CoroutineDebateTimer(rigScope),
        speechPlayer = speechPlayer,
        performDirector = giftPerformer,
        lineProvider = lineProvider,
    )

    /** 镜头导演（maxCloseupMs 随配置变化在 rebuild 里重建，见 cameraMaxCloseupMs）。 */
    var camera: TalkShowCameraDirector =
        TalkShowCameraDirector(stage, rigScope, TalkShowSettings.DEFAULT_MAX_CLOSEUP_MS)
        private set

    private var cameraMaxCloseupMs: Long = TalkShowSettings.DEFAULT_MAX_CLOSEUP_MS

    // ── 装配与重建 ──────────────────────────────────────────────────────

    /**
     * 按配置整体重建舞台（§4：loadScene + 双 Avatar 上台 + 每人 Chat + 引擎两缝 +
     * 镜头）。挂起直到两人 Ready / 失败；返回是否全部就绪。成功后引擎停在
     * READY（§11「不 start 则停在 READY」），开播走 [start]。
     */
    suspend fun rebuild(dto: TalkShowConfigDto): Boolean {
        engine.stop("rebuild")
        teardown()
        config = dto
        if (dto.live.maxCloseupMs != cameraMaxCloseupMs) {
            camera = TalkShowCameraDirector(stage, rigScope, dto.live.maxCloseupMs)
            cameraMaxCloseupMs = dto.live.maxCloseupMs
        }
        engine.load(dto)
        if (engine.state.value.showState != ShowState.LOADING) {
            Log.e(TAG, "引擎拒绝配置：${engine.state.value.lastError}")
            publishLoadStatus()
            return false
        }

        // 场景对位 meta（§3.1）：placement 只在显式传参时套用（MultiAvatarActivity
        // 同款先例）——不传则 glb 停在 authored 坐标，与按 SDK 世界坐标算出的
        // spawn 全错位；缺文件/坏文件 = 原样加载（parseSceneMeta 容错）。
        val sceneMeta = runCatching {
            appContext.assets.open(SCENE_META_ASSET).use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrNull()?.let { parseSceneMeta(it) }
        stage.loadScene(SCENE_ASSET, sceneMeta)
        // loadAvatar 会立即启动加载；在创建下一个演员前等待，限制真正的在途资源。
        for ((idx, host) in dto.hosts.withIndex()) {
            val id = TalkShowIds.ALL[idx]
            val spawn = spawnOffsetOf(id)
            val part = Part(
                id, host,
                floatArrayOf(spawn.x, STAGE_FLOOR_Y, spawn.z + UNIT_CUBE_CENTER_Z),
            )
            parts[id] = part
            val model = resolveModel(host.model)
            val spec = when {
                model.startsWith("asset:") ->
                    AvatarSpec(modelAssetPath = model.removePrefix("asset:"), spawn = spawn)
                model.startsWith("file:") ->
                    AvatarSpec(modelFilePath = model.removePrefix("file:"), spawn = spawn)
                else -> {
                    Log.e(TAG, "非法模型来源 ${host.model}（$id）")
                    publishLoadStatus()
                    continue
                }
            }
            val handle = stage.loadAvatar(spec)
            part.handle = handle
            publishLoadStatus()
            handle.state.first { it is AvatarState.Ready || it is AvatarState.Error }
            publishLoadStatus()
        }
        publishLoadStatus()

        val failed = parts.values.filter { it.handle?.state?.value !is AvatarState.Ready }
        if (failed.isNotEmpty()) {
            Log.e(TAG, "模型加载失败: ${failed.map { it.id }}")
            publishLoadStatus()
            return false
        }

        // 站姿 idle（§3.2：站立演出，无坐站链；说话手势在事件接线里切 TALK_CLIP）
        for (part in parts.values) {
            runCatching { check(part.handle!!.setVrmaIdleAnimation(IDLE_CLIP)) { "站姿 idle 加载失败" } }
                .onFailure { Log.e(TAG, "站姿 idle 失败 ${part.id}: ${it.message}") }
        }
        buildChats(dto)
        bindCamera()
        camera.lock(TalkShowCameraDirector.ShotSpec(TalkShowCameraDirector.ShotSpec.Kind.WIDE), holdMs = 1L)
        activate()
        engine.notifyLoadCompleted()
        publishLoadStatus()
        Log.i(TAG, "脱口秀舞台装配完成: ${parts.keys.joinToString()}")
        return true
    }

    private fun publishLoadStatus() {
        _loadStatus.value = config?.hosts?.mapIndexed { idx, h ->
            val id = TalkShowIds.ALL[idx]
            val part = parts[id]
            val state = part?.handle?.state?.value
            PartStatus(
                id = id,
                name = h.name,
                loaded = part?.handle != null,
                ready = state is AvatarState.Ready,
                failed = state is AvatarState.Error,
            )
        } ?: emptyList()
    }

    /**
     * 台位 → spawn 偏移（§3.1）：A = 左位 left_performer，B = 右位
     * right_performer；y=0——unit-cube 归一后脚底 ≈ -1（AvatarRuntime 约定），
     * 正踩场景 meta 套用后的地台 Y=-1（DebateRig.kt 同款，多叠 -1 会整体沉
     * 入舞台 1m）；yawDeg=0 面向观众。
     */
    private fun spawnOffsetOf(id: String): AvatarSpawn = AvatarSpawn(
        x = if (id == TalkShowIds.A) STAGE_LEFT_X else STAGE_RIGHT_X,
        y = 0f,
        z = SPAWN_Z_OFFSET,
        yawDeg = 0f,
    )

    /** file: 约定相对 filesDir/talkshow/（§9 同辩论 file: 惯例）；绝对路径原样。 */
    private fun resolveModel(model: String): String {
        if (!model.startsWith("file:")) return model
        val raw = model.removePrefix("file:")
        if (raw.startsWith("/")) return model
        return "file:${File(appContext.filesDir, LOCAL_FILES_DIR).resolve(raw).absolutePath}"
    }

    // ── 引擎事件接线（镜头/手势/字幕/反应轮计数）────────────────────────

    private var eventJob: Job? = null

    /** 装配完成后接线引擎事件流（rebuild 内调用；幂等，重复调用先撤旧订阅）。 */
    fun activate() {
        eventJob?.cancel()
        eventJob = engine.events.onEach { event ->
            when (event) {
                is TalkShowEvent.TurnStarted -> camera.onShowEvent()
                is TalkShowEvent.SpeechAudioStarted -> {
                    camera.onShowEvent()
                    setTalkGesture(event.speakerId, talking = true)
                }
                is TalkShowEvent.TurnEnded -> {
                    setTalkGesture(event.speakerId, talking = false)
                    _subtitle.value = null
                }
                is TalkShowEvent.RoundCompleted -> onRoundCompleted(event.leadId)
                is TalkShowEvent.PerformStarted -> camera.onShowEvent()
                else -> Unit
            }
        }.launchIn(rigScope)
    }

    private fun setTalkGesture(speakerId: String, talking: Boolean) {
        val part = parts[speakerId] ?: return
        val handle = part.handle ?: return
        val anim = if (talking) TALK_CLIP else IDLE_CLIP
        runCatching { handle.setVrmaIdleAnimation(anim) }
            .onFailure { Log.w(TAG, "手势切换失败 $speakerId: ${it.message}") }
    }

    // ── 镜头（§8 规则表的 rig 侧实现）────────────────────────────────────

    /**
     * 连续同讲反应轮（§8「同一人连续主导 ≤2 轮后强制一轮」）的 rig 侧账目：
     * 从 RoundCompleted.leadId 统计连续同讲轮数（镜像引擎 startRound 的
     * consecutiveLeads），达上限后的下一轮为强制反应轮——该轮主讲发言保持
     * 双人同框，搭档（REACT）起播时切接话人特写（§8「搭档接话瞬间→接话人
     * 特写」天然覆盖，无需额外规则）。
     */
    private var lastRoundLead: String? = null
    private var consecutiveLeadRounds = 0
    private var forcedReactionRound = false

    private fun onRoundCompleted(leadId: String) {
        consecutiveLeadRounds = if (leadId == lastRoundLead) consecutiveLeadRounds + 1 else 1
        lastRoundLead = leadId
        val max = config?.live?.maxConsecutiveSameSpeaker
            ?: TalkShowConfigDto.LiveParamsDto().maxConsecutiveSameSpeaker
        forcedReactionRound = consecutiveLeadRounds >= max
    }

    private fun bindCamera() {
        camera.handleResolver = { id -> parts[id]?.handle }
        camera.autoSpecProvider = { autoSpec() }
    }

    /** 自动取景规则（§8）：同框为底、起播切主讲特写、表演轮机位让位 GiftPerformer。 */
    private fun autoSpec(): TalkShowCameraDirector.ShotSpec? {
        val turn = engine.state.value.currentTurn ?: return wideSpec()
        if (turn.kind == TurnKind.GIFT_PERFORM) {
            // 表演机位（FULL_SHOT→WIDE）由 GiftPerformer 全权下发，自动规则不插手
            return null
        }
        if (turn.stage != TalkShowTurnStage.SPEAKING) return wideSpec() // 发言起播才切特写
        if (forcedReactionRound && turn.role == LineRole.LEAD) return wideSpec()
        return TalkShowCameraDirector.ShotSpec(
            TalkShowCameraDirector.ShotSpec.Kind.SPEAKER,
            targetId = turn.speakerId,
        )
    }

    private fun wideSpec() = TalkShowCameraDirector.ShotSpec(TalkShowCameraDirector.ShotSpec.Kind.WIDE)

    /** 表演收尾回双人同框（GiftPerformer 调用）：经导演下账（hold 1ms 回自动），保持签名一致。 */
    fun restoreWideShot() {
        camera.lock(wideSpec(), holdMs = 1L)
    }

    // ── 会话（TTS + 口型 + 表情；SentenceStarted 驱动字幕）──────────────

    private fun buildChats(dto: TalkShowConfigDto) {
        val prefs = globalPrefs()
        _speechError.value = if (prefs.apiKeyVolcanoTts.isBlank()) {
            "请在主界面 AI 设置中配置火山豆包语音 Key，再重新载入直播"
        } else null
        if (_speechError.value != null) return
        for ((idx, host) in dto.hosts.withIndex()) {
            val id = TalkShowIds.ALL[idx]
            val part = parts[id] ?: continue
            val handle = part.handle ?: continue
            val slot = TalkShowHostSlot.load(TalkShowSettings.prefs(appContext), id)
            val chatConfig = prefs.toChatConfig(slot, id, dto.showId)
            Log.i(TAG, "直播语音 $id: VOLCANO ${chatConfig.resolvedVoice}")
            part.chat = ParticipantChat(part, chatConfig).also { it.start() }
        }
    }

    inner class ParticipantChat(
        private val part: Part,
        private val chatConfig: AIAvatarSdk.ChatConfig,
    ) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        /** 生成/重放台词时读的会话参数（lineProvider 据此逐主持人独立调 LLM）。 */
        val chatConfigSnapshot: AIAvatarSdk.ChatConfig get() = chatConfig

        val sdk = AIAvatarSdk(
            scope,
            controller = checkNotNull(part.handle),
            appContext = appContext,
            storeFactory = { _, _ -> InMemoryConversationStore() },
        )

        fun start() {
            val handle = checkNotNull(part.handle)
            checkNotNull(sdk.configure(chatConfig, modelReady = handle.isReady)) { "直播语音配置不完整" }
            scope.launch {
                sdk.events.collect { event ->
                    if (event is AvatarEvent.SentenceStarted) {
                        _subtitle.value = part.id to event.text
                    }
                }
            }
        }

        fun close() {
            runCatching { sdk.close() }
            scope.cancel()
        }
    }

    // ── 台词生成缝（engine ← rig，docs §7 双 LLM 独立）──────────────────

    /**
     * 引擎 [TalkShowLineProvider] 实现：按当下发言人自己的 ChatConfig
     * （provider/baseUrl/key/model 逐主持人独立，§7「lead/react 均由当下的
     * 发言人自己生成」）组装 [TalkShowPrompt.LlmParams]，[TalkShowPrompt.generate]
     * 流式生成（prompt 已含 persona/context/弹幕墙/互听窗口；清洗由引擎统一
     * 安全网兜底）。超时/空文回退兜底句是引擎 TIMER_GEN + notifyLineReady 的
     * 职责（§5.2），本类只保证：失败给 null、取消不回调、账目被顶替（token
     * 防串台）不回调。
     *
     * 回调线程纪律：一律不在 generateLine 内同步回调（引擎蹦床同步重入会在
     * 「无会话」场景下无限续链空转），走 Default 调度异步回。
     */
    private inner class RigLineProvider : TalkShowLineProvider {
        private val jobs = ConcurrentHashMap<Long, Job>()

        private val generationAdapters = ConcurrentHashMap<Pair<String, String>, OpenAiCompatibleLlmAdapter>()

        /** 同连接复用适配器（DebateRig.generationAdapter 同款，跨主持人按端点+Key 分桶）。 */
        private fun generationAdapter(chat: AIAvatarSdk.ChatConfig): OpenAiCompatibleLlmAdapter =
            generationAdapters.getOrPut(chat.llmBaseUrl to chat.apiKey) {
                OpenAiCompatibleLlmAdapter(chat.llmBaseUrl, chat.apiKey)
            }

        override fun generateLine(request: LineRequest, onResult: (String?) -> Unit) {
            val host = hostDtoOf(request.hostId)
            val partner = hostDtoOf(request.partnerId)
            val chatConfig = parts[request.hostId]?.chat?.chatConfigSnapshot
            if (host == null || partner == null || chatConfig == null || chatConfig.apiKey.isBlank()) {
                Log.w(TAG, "台词生成跳过 ${request.hostId}（无会话/未配 LLM Key），引擎走兜底短句")
                rigScope.launch(Dispatchers.Default) { onResult(null) }
                return
            }
            jobs[request.turnId]?.cancel() // 恢复续跑重发同 turnId 时顶替旧在途请求
            val adapter = generationAdapter(chatConfig)
            val params = TalkShowPrompt.LlmParams(
                baseUrl = chatConfig.llmBaseUrl,
                apiKey = chatConfig.apiKey,
                model = chatConfig.resolvedLlmModel,
                extraBody = if (chatConfig.isCustomEndpoint) {
                    null
                } else {
                    llmExtraBody(chatConfig.provider, chatConfig.resolvedLlmModel)
                },
            )
            jobs[request.turnId] = rigScope.launch(Dispatchers.Default) {
                val self = coroutineContext[Job]!!
                val result = try {
                    TalkShowPrompt.generate(adapter, params, host, partner, request)
                } catch (c: CancellationException) {
                    throw c // 取消（暂停/超时/停止）由引擎兜底，静默即可
                } catch (t: Throwable) {
                    Log.w(TAG, "AI 台词生成失败 turn=${request.turnId}: ${t.javaClass.simpleName}: ${t.message}")
                    null
                }
                // token 防串台：按 key+Job 原子对账——只有自己的账还在（未被
                // cancelGeneration/顶替）才上报；两参 remove 防已取消的旧协程
                // 把新账目顶掉、旧台词反被引擎消费
                if (jobs.remove(request.turnId, self)) onResult(result)
            }
        }

        override fun cancelGeneration(turnId: Long) {
            jobs.remove(turnId)?.cancel()
        }

        fun cancelAll() {
            jobs.values.forEach { it.cancel() }
            jobs.clear()
        }
    }

    private fun hostDtoOf(id: String): TalkShowConfigDto.HostDto? {
        val hosts = config?.hosts ?: return null
        return if (id == TalkShowIds.B) hosts.getOrNull(1) else hosts.getOrNull(0)
    }

    // ── 发言播放缝（engine ← rig）────────────────────────────────────────

    /**
     * 每回合：speak()（等首句 SentenceStarted → 报音频起播）→ 播完按实测时长
     * 回报完成。与 DebateRig.RigSpeechPlayer 的差异：脱口秀台词生成走引擎的
     * lineProvider 缝（进入本类前台词已定稿），本类不做生成。取消 = seq 顶替 +
     * cancel 协程 + interrupt；迟到回调按 token 丢弃（防串台）。
     */
    private inner class RigSpeechPlayer : TalkShowSpeechPlayer {
        private var activeJob: Job? = null
        private val seq = AtomicLong(0)

        override fun start(turn: TalkShowActiveTurn, text: String) {
            val part = parts[turn.speakerId]
            val chat = part?.chat
            if (part == null || chat == null || part.handle?.isReady != true) {
                Log.e(TAG, "发言无会话/模型未就绪: ${turn.speakerId}")
                // 异步回报：同步回调会在「全员无会话」时把引擎蹦床续成同步死循环
                val epoch = turn.epoch
                val turnId = turn.turnId
                rigScope.launch(Dispatchers.Default) {
                    engine.notifySpeechFailed(epoch, turnId, IllegalStateException("no session"))
                }
                return
            }
            val epoch = turn.epoch
            val turnId = turn.turnId
            val token = seq.incrementAndGet()
            var audioStartedAt = 0L
            val audioStarted = arrayOf(false)
            var playbackFailure: Throwable? = null
            activeJob = rigScope.launch {
                val sdk = chat.sdk
                val watcher = launch {
                    sdk.events.collect { event ->
                        if (event is AvatarEvent.TurnFailed) playbackFailure = event.error
                        if (event is AvatarEvent.SentenceFailed) playbackFailure = IllegalStateException(event.message)
                        if (event is AvatarEvent.SentenceStarted && !audioStarted[0] && token == seq.get()) {
                            audioStarted[0] = true
                            audioStartedAt = SystemClock.elapsedRealtime()
                            engine.notifySpeechAudioStarted(epoch, turnId)
                        }
                    }
                }
                try {
                    if (token != seq.get()) return@launch
                    sdk.speak(text)
                    if (token != seq.get()) return@launch
                    playbackFailure?.let { throw it }
                    check(audioStarted[0]) { "TTS 回合结束但没有音频起播" }
                    val consumed = SystemClock.elapsedRealtime() - audioStartedAt
                    Log.i(TAG, "发言播完 ${turn.speakerId} turnId=$turnId consumed=${consumed}ms")
                    engine.notifySpeechCompleted(epoch, turnId, interrupted = false, consumedOverrideMs = consumed)
                } catch (t: Throwable) {
                    if (token == seq.get()) {
                        Log.e(TAG, "发言失败 ${turn.speakerId}: ${t.message}")
                        engine.notifySpeechFailed(epoch, turnId, t)
                    }
                } finally {
                    watcher.cancel()
                }
            }
        }

        override fun cancelActive(reason: String) {
            seq.incrementAndGet() // 在途失败回调按 token 丢弃
            activeJob?.cancel()
            activeJob = null
            for (part in parts.values) {
                runCatching { part.chat?.sdk?.interrupt() }
            }
        }

        override fun release() {
            cancelActive("release")
        }
    }

    // ── 弹幕接线（§6：唯一抽象 DanmakuSource，按设置 mode 启动）─────────

    private var danmakuSource: DanmakuSource? = null
    private var danmakuEventJob: Job? = null
    private var danmakuStatusJob: Job? = null

    /**
     * 按设置（talkshow_live_mode）启动弹幕源并把事件喂引擎 [TalkShowEngine.injectEvent]
     * （引擎只消费 RUNNING 态，暂停期事件按设计静默丢弃，故暂停不停源、避免
     * mock 重启整条时间轴）。watcher 路线 A 未实现（DanmakuSource.kt 头注：
     * 2026-11-06 依赖侦察 verdict=no_go），选到该模式只报状态不启动。
     */
    fun startDanmaku() {
        stopDanmaku()
        val live = TalkShowLivePrefs.load(TalkShowSettings.prefs(appContext))
        val source: DanmakuSource? = when (live.mode) {
            TalkShowLiveMode.MOCK -> MockDanmakuSource(rigScope) {
                appContext.assets.open(DANMAKU_SIM_ASSET).bufferedReader().use { it.readText() }
            }
            TalkShowLiveMode.SIDECAR -> SidecarDanmakuSource(rigScope)
            TalkShowLiveMode.WATCHER -> null
        }
        if (source == null) {
            _danmakuStatus.value = "弹幕链路：watcher 路线未实现（依赖侦察 verdict=no_go），请改用 mock/sidecar"
            return
        }
        danmakuSource = source
        danmakuStatusJob = source.status.onEach { _danmakuStatus.value = it }.launchIn(rigScope)
        danmakuEventJob = source.events.onEach { engine.injectEvent(it) }.launchIn(rigScope)
        rigScope.launch {
            source.start(
                DanmakuOptions(
                    roomUrl = live.roomUrl,
                    cookie = live.cookie,
                    wsUrl = live.wsUrl,
                    sidecarUrl = live.sidecarUrl,
                )
            )
        }
    }

    fun stopDanmaku() {
        danmakuEventJob?.cancel()
        danmakuEventJob = null
        danmakuStatusJob?.cancel()
        danmakuStatusJob = null
        danmakuSource?.stop()
        danmakuSource = null
        _danmakuStatus.value = ""
    }

    // ── 生命周期（DebateRig 同严格度：协程/会话/弹幕源/镜头全清理）──────

    /** 开播（§11）：引擎 start（OPENING 轮 A 先 B 后）+ 弹幕源启动。需先 rebuild 至 READY。 */
    fun start() {
        engine.start()
        startDanmaku()
    }

    /** 暂停直播（引擎冻结在途回合；弹幕源保持在线，事件由引擎按设计丢弃）。 */
    fun pause() {
        engine.pause("ui-pause")
    }

    /** 恢复直播（生成重发请求/播完重播/表演重下指令，引擎侧账目自愈）。 */
    fun resume() {
        engine.resume()
    }

    /** 停播（停引擎+弹幕源，镜头复位双人同框；形象留在台上，重开需 rebuild）。 */
    fun stop() {
        engine.stop("ui-stop")
        stopDanmaku()
        camera.reset()
        restoreWideShot()
    }

    /** 拆台：全部订阅/会话/演员/VFX/镜头账目清理（rebuild 与 close 共用）。 */
    private fun teardown() {
        eventJob?.cancel()
        eventJob = null
        lineProvider.cancelAll()
        speechPlayer.cancelActive("teardown")
        stopDanmaku()
        for (part in parts.values) {
            part.chat?.close()
            part.chat = null
            part.handle?.let { stage.removeAvatar(it) }
            part.handle = null
        }
        parts.clear()
        runCatching { stage.stopAllVfx() }
        camera.reset()
        _subtitle.value = null
        _speechError.value = null
        _loadStatus.value = emptyList()
        lastRoundLead = null
        consecutiveLeadRounds = 0
        forcedReactionRound = false
    }

    fun close() {
        rigScope.cancel()
        teardown()
    }

    companion object {
        private const val TAG = "TalkShowRig"

        /** 舞台场景（§3.1：talkshow.glb 五件套已就位）。 */
        const val SCENE_ASSET = "scene/talkshow.glb"

        /** 站姿 idle（任务单指定：01_待机与站姿/Arms Down）。 */
        const val IDLE_CLIP = "animations/01_待机与站姿/Arms Down.vrma"

        /** 说话手势（任务单指定：04_交流手势/General Conversation）。 */
        const val TALK_CLIP = "animations/04_交流手势/General Conversation.vrma"

        /** mock 弹幕时间轴脚本（§6.4）。 */
        const val DANMAKU_SIM_ASSET = "talkshow/danmaku_sim.json"

        /** 舞台场景对位 meta（§3.1 placement：offset (0,-1,-4) → 地台 SDK Y=-1）。 */
        const val SCENE_META_ASSET = "scene/talkshow.meta.json"

        /**
         * 台位 spawn 偏移（§3.1）：AvatarSpawn 相对 unit-cube 中心 (0,0,-4)；
         * left/right_performer 世界坐标 (±1.45,-1,-4.45) → 偏移 (±1.45,0,-0.45)
         * （y=0：归一化脚底 ≈ -1；[STAGE_FLOOR_Y] 只留给 VFX 世界锚点）。
         */
        const val STAGE_LEFT_X = -1.45f
        const val STAGE_RIGHT_X = 1.45f
        const val STAGE_FLOOR_Y = -1f
        const val SPAWN_Z_OFFSET = -0.45f
        const val UNIT_CUBE_CENTER_Z = -4f

        /** file: 模型的本地根目录（resolveModel）。 */
        const val LOCAL_FILES_DIR = "talkshow"
    }
}
