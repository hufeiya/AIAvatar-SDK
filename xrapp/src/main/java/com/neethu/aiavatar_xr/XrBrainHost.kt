package com.neethu.aiavatar_xr

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.util.Log
import com.neethu.aiadapter.bailian.BailianAsrAdapter
import com.neethu.aiadapter.bailian.BailianTtsAdapter
import com.neethu.aiadapter.edge.EdgeTtsAdapter
import com.neethu.aiadapter.model.AsrConfig
import com.neethu.aiadapter.model.LlmConfig
import com.neethu.aiadapter.model.TtsConfig
import com.neethu.aiadapter.model.ToolSpec
import com.neethu.aiadapter.openai.OpenAiCompatibleAsrAdapter
import com.neethu.aiadapter.openai.OpenAiCompatibleLlmAdapter
import com.neethu.aiadapter.openai.OpenAiCompatibleTtsAdapter
import com.neethu.aiadapter.volcengine.VolcanoEngineTtsAdapter
import com.neethu.corelib.AvatarActor
import com.neethu.corelib.CameraShot
import com.neethu.corelib.Lang
import com.neethu.corelib.WalkFinished
import com.neethu.corelib.WalkSnapshot
import com.neethu.corelib.WalkStartResult
import com.neethu.corelib.xr.XrAvatarMount
import com.neethu.orchestrator.agent.ToolExecutor
import com.neethu.orchestrator.agent.ToolResult
import com.neethu.orchestrator.facade.ChatProvider
import com.neethu.orchestrator.facade.TtsEngine
import com.neethu.orchestrator.facade.asrProviderFor
import com.neethu.orchestrator.facade.edgeTtsTexts
import com.neethu.orchestrator.facade.resolveAsrModel
import com.neethu.orchestrator.facade.resolveEdgeVoice
import com.neethu.orchestrator.facade.resolveLlmModel
import com.neethu.orchestrator.facade.resolveTtsModel
import com.neethu.orchestrator.facade.volcanoTtsTexts
import com.neethu.orchestrator.session.AvatarEvent
import com.neethu.orchestrator.session.AvatarSession
import com.neethu.orchestrator.session.ConversationPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * XR 宿主的大脑接线(docs/xr-openxr-feasibility.md §4.4「接大脑:照抄
 * SimpleDemoActivity.kt,只用公开 API」):
 * - 会话:[AvatarSession](与手机 SimpleDemo 同一构造形态;controller = 晚绑定
 *   AvatarActor 桥 [XrMountActorBridge]——PICO 冒烟 R2 证实 controller=null 使
 *   FaceDriver/GestureDriver/LocomotionDriver 在 AvatarSession 构造处全部装配
 *   不出来(三者同闸,AvatarSession.kt:290/297/310),口型/对视/move 工具全灭;
 *   XrAvatarMount 已实现 corelib AvatarActor,渲染就绪后经 [attachAvatarActor]
 *   接线,口型/对视/手势驱动随之生效);
 * - LLM:OpenAI 兼容,Key 从 `demo_settings` prefs 读([XrAiPrefs],
 *   push-api-keys 脚本写入);无 Key = 纯 TTS 会话(send 会发 TurnFailed,可观察);
 * - TTS:引擎解析与 AIAvatarSdk.ChatConfig.ttsEngineResolved 同规则(Edge 免费
 *   无 Key / OpenAI 兼容按服务商);speak→TTS→播放→phase=SPEAKING 全链在
 *   AvatarSession 内;
 * - ASR:云端(AsrEngine.CLOUD,Pico 无 GMS 系统识别靠不住),服务商跟随大模型
 *   (火山/DeepSeek 回落硅基流动,正本 facade asrProviderFor);
 * - PTT:按住=录音(VOICE_COMMUNICATION 音源借硬件 AEC),松开=停止→云端
 *   ASR→session.send;半双工:TTS 播放(phase=SPEAKING)期间忽略新 PTT。
 *
 * 失败必须可观察(docs §8「不要静默黑屏」):装配异常进 [initError]、运行期
 * 失败进 [lastError]/[lastNotice],全部经 [XR_CMD state] 可见 + logcat。
 */
class XrBrainHost(
    appContext: Context,
    /** 主线程 scope(与生命周期同寿,MainActivity onDestroy 取消)。 */
    private val scope: CoroutineScope,
    private val log: (String) -> Unit,
) {

    val prefs: XrAiPrefs = XrAiPrefs.load(appContext)

    /** AvatarActor 晚绑定桥(构造期即交给会话;渲染就绪后 [attachAvatarActor])。 */
    private val actorBridge = XrMountActorBridge(scope, log)

    /** 装配成功的会话(null=装配失败或未配置,原因在 [initError])。 */
    var session: AvatarSession? = null
        private set

    /** 装配期失败原因(可观察,XR_CMD state 可见)。 */
    var initError: String? = null
        private set

    /** 运行期最近一次失败(事件 TurnFailed/ASR/录音失败)。 */
    var lastError: String? = null
        private set

    /** 最近一次提示(半双工忽略/地面未开等非失败性提示)。 */
    var lastNotice: String? = null
        private set

    /** 最近一轮回复预览(句子级拼接,state 用)。 */
    var lastReplyPreview: String = ""
        private set

    // ── PTT 观测计数 ────────────────────────────────────────────────────────
    var pttRecording: Boolean = false
        private set
    var pttRecognizing: Boolean = false
        private set
    var pttPresses: Int = 0
        private set
    var pttIgnoredWhileSpeaking: Int = 0
        private set
    var asrRequests: Int = 0
        private set
    var asrSuccesses: Int = 0
        private set
    var asrFailures: Int = 0
        private set
    var sendChats: Int = 0
        private set
    var speakCalls: Int = 0
        private set

    private val recorder = XrVoiceInput(appContext)

    /**
     * PTT 按压/收录提示音(真机 R3 用户反馈:按压无任何反馈,不知道按键有没有
     * 生效、说话有没有被收录)。语义:按下开始录音=BEEP;松开且录到音频=ACK
     * (已收录,识别中);忽略/太短/没听清=NACK。STREAM_MUSIC 走头显扬声器。
     */
    private var toneGen: ToneGenerator? = null
    private fun beep(tone: Int) {
        try {
            val tg = toneGen ?: ToneGenerator(AudioManager.STREAM_MUSIC, 80).also { toneGen = it }
            tg.startTone(tone)
        } catch (t: RuntimeException) {
            log("PTT: 提示音不可用(${t.message})")
        }
    }

    /** 事件环形缓冲(state 快照用,最新在后)。 */
    private val eventLog = ArrayDeque<String>()
    private var greeted = false

    /** 初始化是否就绪(会话非空即视为大脑就绪;LLM Key 缺失时是纯 TTS 会话)。 */
    val brainReady: Boolean get() = session != null

    // ── 装配(主线程,MainActivity 装配期调用)────────────────────────────────

    fun start() {
        log("BRAIN: prefs ${prefs.describe()}")
        if (prefs.storedAsrEngineName == "SYSTEM") {
            log("BRAIN: prefs 存过 SYSTEM ASR 引擎,Pico 无 GMS 按任务定案强制云端识别")
        }
        session = try {
            buildSession()
        } catch (t: Throwable) {
            initError = "会话装配失败: ${t.message}"
            Log.e("AvatarXR", "BRAIN: 会话装配失败", t)
            log("BRAIN: ${initError}")
            null
        }
        if (session == null && initError == null) {
            initError = "会话未装配(TTS 适配器不可用,见上文日志)"
        }
        session?.let { s ->
            scope.launch {
                s.events.collect { event -> onEvent(event) }
            }
        }
        log("BRAIN: 会话装配 ${if (brainReady) "完成" else "失败"} " +
            "llm=${prefs.llmConfigured} ttsReady=${prefs.ttsReady} " +
            "(${if (session?.llmConfig != null) "对话+说话" else "纯说话会话(send 不可用)"})")
        // 对视/口型链可见性(PICO 冒烟 R1/R2):FaceDriver 是否装配由 controller
        // 非 null 闸决定(AvatarSession 构造处)。controller 现为晚绑定桥 → faceDriver
        // 应恒 on;若此行意外打 off,说明桥没接上——对视/口型/走动工具会一起失效。
        log("BRAIN: faceDriver=${if (session?.faceDriver != null) "on(对视链活)" else "off(controller=null,GazeMode.CAMERA 对视停用)"}")
    }

    /** 渲染面就绪(setupRenderer)时由宿主调用一次:把 AvatarActor 消费面从
     *  晚绑定空档切到真实 mount(FaceDriver 的口型/对视、LocomotionDriver 的
     *  getWalkState、WalkFinished 事件流随之活过来)。 */
    fun attachAvatarActor(mount: XrAvatarMount) = actorBridge.attach(mount)

    /**
     * 模型加载就绪后调用一次:启动面部驱动(FaceDriver.start 此刻重捕模型的
     * 表情词表——必须在 loadAvatarFromAssets 之后)+ 说一句开场白(TTS 链路的
     * 现场自检,对齐 SimpleDemoActivity 的 greeted 时序)。
     */
    fun onModelReady() {
        if (greeted) return
        val s = session ?: return
        greeted = true
        s.startFaceDriving()
        scope.launch {
            try {
                s.speak(GREETING)
            } catch (t: Throwable) {
                setError("开场白 speak 失败: ${t.message}")
            }
        }
    }

    // ── 会话装配正本(照抄 SimpleDemoActivity + AIAvatarSdk.configure 的映射)──

    private fun buildSession(): AvatarSession? {
        val tts = buildTtsAdapter() ?: return null
        // llm=null = 纯 TTS 会话(SimpleDemo 同款:Key 空则说话照常、send 报错)
        val llmKey = prefs.apiKeyFor(prefs.provider)
        val llm = if (prefs.llmConfigured) {
            OpenAiCompatibleLlmAdapter(prefs.llmBaseUrl, llmKey)
        } else {
            log("BRAIN: 大模型 Key 未配置(demo_settings/${prefs.provider.name}),纯 TTS 会话")
            null
        }
        val s = AvatarSession(
            scope = scope,
            llm = llm,
            tts = tts,
            // AvatarActor 晚绑定桥(R2 前 controller=null → faceDriver/gestureDriver/
            // locomotionDriver 三者同闸装配不出来;详见类 KDoc 与 [XrMountActorBridge])
            controller = actorBridge,
        )
        s.ttsConfig = buildTtsConfig()
        registerXrTools(s)
        if (llm != null) {
            s.llmConfig = LlmConfig(
                baseUrl = prefs.llmBaseUrl,
                apiKey = llmKey,
                model = if (prefs.provider == ChatProvider.CUSTOM) {
                    prefs.llmModel.trim().ifBlank { "default" }
                } else {
                    resolveLlmModel(prefs.provider, prefs.llmModel)
                },
                temperature = 0.6f,  // AIAvatarSdk.ChatConfig 默认(行内标签协议对温度敏感)
            )
        }
        return s
    }

    /** TTS 适配器(与 AIAvatarSdk.configure 的工厂分支同构);null=装配失败。 */
    private fun buildTtsAdapter(): com.neethu.aiadapter.api.TtsAdapter? {
        return try {
            when (prefs.ttsEngineResolved) {
                TtsEngine.EDGE -> EdgeTtsAdapter(texts = edgeTtsTexts(Lang.ZH))
                TtsEngine.OPENAI_COMPATIBLE -> when (prefs.ttsProviderResolved) {
                    ChatProvider.SILICONFLOW ->
                        OpenAiCompatibleTtsAdapter(prefs.ttsBaseUrl, prefs.apiKeyForTts())
                    ChatProvider.VOLCANO ->
                        VolcanoEngineTtsAdapter(prefs.apiKeyForTts(), texts = volcanoTtsTexts(Lang.ZH))
                    ChatProvider.OPENROUTER ->
                        OpenAiCompatibleTtsAdapter(prefs.ttsBaseUrl, prefs.apiKeyForTts())
                    ChatProvider.BAILIAN -> BailianTtsAdapter(prefs.apiKeyForTts())
                    // ttsEngineResolved 已把 DeepSeek 归入 EDGE 分支,此臂编译期兜底
                    ChatProvider.DEEPSEEK -> EdgeTtsAdapter(texts = edgeTtsTexts(Lang.ZH))
                    ChatProvider.CUSTOM ->
                        OpenAiCompatibleTtsAdapter(prefs.ttsBaseUrl, prefs.apiKeyForTts())
                }
            }
        } catch (t: Throwable) {
            initError = "TTS 适配器装配失败: ${t.message}"
            Log.e("AvatarXR", "BRAIN: TTS 适配器装配失败", t)
            log("BRAIN: ${initError}")
            null
        }
    }

    /** TtsConfig(AIAvatarSdk.configure 同款:格式/采样率按服务商定)。 */
    private fun buildTtsConfig(): TtsConfig = when (prefs.ttsEngineResolved) {
        TtsEngine.EDGE -> TtsConfig(
            model = "edge-readaloud",
            voice = resolveEdgeVoice(prefs.voice, Lang.ZH),
            responseFormat = "mp3",
        )
        TtsEngine.OPENAI_COMPATIBLE -> when (prefs.ttsProviderResolved) {
            // OpenRouter 只认 mp3(mp3 容器自带采样率)
            ChatProvider.OPENROUTER -> TtsConfig(
                model = resolveTtsModel(prefs.ttsProviderResolved, prefs.ttsModel),
                voice = resolveVoiceFor(prefs.ttsProviderResolved),
                responseFormat = "mp3",
            )
            // 百炼 qwen3-tts:适配器输出恒 16k PCM,wLipSync 标定输入率
            ChatProvider.BAILIAN -> TtsConfig(
                model = resolveTtsModel(prefs.ttsProviderResolved, prefs.ttsModel),
                voice = resolveVoiceFor(prefs.ttsProviderResolved),
                responseFormat = "wav",
                sampleRate = 16_000,
            )
            // DeepSeek 兜底臂不可达(见 ttsEngineResolved);CUSTOM 走 mp3
            ChatProvider.DEEPSEEK -> TtsConfig(
                model = "edge-readaloud",
                voice = resolveEdgeVoice(prefs.voice, Lang.ZH),
                responseFormat = "mp3",
            )
            ChatProvider.CUSTOM -> TtsConfig(
                model = prefs.ttsModel.trim().ifBlank { "tts-1" },
                voice = prefs.voice.trim(),
                responseFormat = "mp3",
            )
            // 硅基流动(PICO 冒烟 R1 实测:该端点无视 response_format=wav,恒回
            // audio/mpeg)→ 声明 mp3 让适配器魔数校验过、走 orchestrator 手机端
            // 同一条 MP3→MediaCodec 解码路(容器自带采样率,播放照实测率出声);
            // 与 OpenRouter 分支同款。XR 侧 controller=null 无口型,无 wLipSync
            // 16k 标定前提
            else -> TtsConfig(
                model = resolveTtsModel(prefs.ttsProviderResolved, prefs.ttsModel),
                voice = resolveVoiceFor(prefs.ttsProviderResolved),
                responseFormat = "mp3",
            )
        }
    }

    /** 音色解析(CUSTOM 透传,其余走目录默认/校验;resolveVoice 是 facade 正本)。 */
    private fun resolveVoiceFor(p: ChatProvider): String = when (p) {
        ChatProvider.CUSTOM -> prefs.voice.trim()
        else -> com.neethu.orchestrator.facade.resolveVoice(p, prefs.voice)
    }

    /**
     * XR 会话的 LLM 走动工具(PICO 冒烟 R2「过来」fail:brainPhase=SPEAKING 回合
     * 内无任何 walk 工具调用——注册表里没有走动类工具,模型无从调用)。手机端
     * move_to 是锚点 enum 白名单(app MainActivity.kt:1857 注册),XR 无场景锚点
     * → 注册「走到用户面前」单工具,实现走契约 A [XrAvatarMount.comeToUser]
     * (头位+视线×1m → walkToStage(turnToUserAfter=true),与指地走同一条已实测
     * 走动链)。异步起步语义对齐手机 move_to:起步即回话(工具层 10s 超时,
     * 等到达必超时),到达经 WalkArrived 事件外流。
     */
    private fun registerXrTools(s: AvatarSession) {
        val spec = ToolSpec(
            name = "come_to_user",
            description = "走到用户面前约1米处并转身面向用户。用户说「过来/来我这/到你跟前/靠近点」时调用。",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject { })
                put("required", buildJsonArray { })
            },
            systemHint = "用户让你过去、要你靠近或到你身边时调用(异步:返回即已起步,到达后面向用户,不要等到达再回复)。已在走动中或暂时不可走时口头回应即可,不要重复调用。",
        )
        s.tools.register(spec, ToolExecutor { _ ->
            val m = actorBridge.attachedMount
            when {
                m == null -> ToolResult("渲染未就绪,暂时走不了,请稍后再试", isError = true)
                m.isWalking() -> ToolResult("已经在走动中了")
                else -> if (m.comeToUser()) ToolResult("正在走向用户,到达后面向用户")
                else ToolResult("暂时无法走动(未就绪或虚拟地面未开)", isError = true)
            }
        })
        log("BRAIN: 已注册 LLM 工具 come_to_user(实现=契约A comeToUser,异步起步)")
    }

    // ── 云端 ASR(每次识别现建适配器读 prefs,对齐 app asrFor() 的做法)────────

    private fun buildAsr(): Pair<com.neethu.aiadapter.api.AsrAdapter, AsrConfig> {
        val p = asrProviderFor(prefs.provider)
        val key = prefs.apiKeyFor(p)
        check(key.isNotBlank()) { "ASR Key 未配置(${p.name},demo_settings)" }
        val adapter = when (p) {
            ChatProvider.BAILIAN -> BailianAsrAdapter(p.baseUrl, key)
            else -> OpenAiCompatibleAsrAdapter(p.baseUrl, key)
        }
        return adapter to AsrConfig(model = resolveAsrModel(p.baseUrl, prefs.asrModel))
    }

    // ── PTT(主线程调用;事件由 XrInteraction 从 XR 线程投递过来)──────────────

    /** 按下右手主键:开始录音。半双工:TTS 播放中忽略。 */
    fun onPttPressed() {
        pttPresses++
        val s = session
        if (s == null) {
            setNotice("PTT 忽略:大脑未就绪(${initError ?: "未装配"})")
            beep(ToneGenerator.TONE_PROP_NACK)
            return
        }
        if (s.phase.value == ConversationPhase.SPEAKING) {
            pttIgnoredWhileSpeaking++
            setNotice("PTT 忽略:回复播放中(半双工),播完再按")
            beep(ToneGenerator.TONE_PROP_NACK)
            return
        }
        if (recorder.isRecording) return
        try {
            recorder.start(echoCancellation = true)
            pttRecording = true
            setNotice(null)
            beep(ToneGenerator.TONE_PROP_BEEP)
            log("PTT: 开始录音(VOICE_COMMUNICATION)")
        } catch (t: IllegalStateException) {
            setError("录音启动失败: ${t.message}(查 RECORD_AUDIO 运行时权限)")
            beep(ToneGenerator.TONE_PROP_NACK)
        }
    }

    /** 松开右手主键:停止→云端 ASR→会话回复。 */
    fun onPttReleased() {
        if (!recorder.isRecording) {
            pttRecording = false
            return
        }
        pttRecording = false
        val file = recorder.stop()
        if (file == null) {
            setNotice("PTT: 未录到有效音频(按住太短)")
            beep(ToneGenerator.TONE_PROP_NACK)
            return
        }
        beep(ToneGenerator.TONE_PROP_ACK)
        val s = session ?: return
        pttRecognizing = true
        asrRequests++
        scope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    val bytes = file.readBytes()
                    val (adapter, config) = buildAsr()
                    adapter.transcribe(bytes, mimeForFileName(file.name), config).trim()
                }
                asrSuccesses++
                log("PTT: ASR -> \"$text\"")
                if (text.isEmpty()) {
                    setNotice("PTT: 没听清(识别为空)")
                    beep(ToneGenerator.TONE_PROP_NACK)
                } else {
                    setNotice(null)
                    s.send(text)
                }
            } catch (t: Throwable) {
                asrFailures++
                setError("ASR 失败: ${t.message}")
            } finally {
                file.delete()
                pttRecognizing = false
            }
        }
    }

    // ── XR_CMD 直通 ─────────────────────────────────────────────────────────

    /** send_chat:文本进 LLM 会话。 */
    fun sendChat(text: String) {
        val s = session
        if (s == null) {
            setError("send_chat 失败: 会话未就绪(${initError ?: "未装配"})")
            return
        }
        if (s.llmConfig == null) {
            setError("send_chat 失败: 大模型 Key 未配置(纯 TTS 会话)")
            return
        }
        sendChats++
        log("XR_CMD: send_chat \"$text\"")
        s.send(text)
    }

    /** speak:不经 LLM 直接 TTS(挂起播完,错误可观察)。 */
    fun speak(text: String) {
        val s = session
        if (s == null) {
            setError("speak 失败: 会话未就绪(${initError ?: "未装配"})")
            return
        }
        speakCalls++
        log("XR_CMD: speak \"$text\"")
        scope.launch {
            try {
                s.speak(text)
            } catch (t: Throwable) {
                setError("speak 失败: ${t.message}")
            }
        }
    }

    /** 中断当前回合(LLM 流+在途 TTS+播放)。 */
    fun interrupt() {
        session?.interrupt() ?: setNotice("interrupt: 会话未就绪")
    }

    fun close() {
        recorder.cancel()
        pttRecording = false
        pttRecognizing = false
        try {
            session?.close()
        } catch (t: Throwable) {
            Log.e("AvatarXR", "BRAIN: session.close 异常", t)
        }
        session = null
    }

    // ── 事件观测(state/log 可观察面)────────────────────────────────────────

    private fun onEvent(event: AvatarEvent) {
        when (event) {
            is AvatarEvent.TurnFailed -> setError("TurnFailed: ${event.error.message}")
            is AvatarEvent.SentenceStarted -> {
                lastReplyPreview = (lastReplyPreview + " " + event.text)
                    .trim()
                    .take(MAX_REPLY_PREVIEW)
                log("TTS 链路: 句 #${event.sequence} 开始播放 \"${event.text.take(24)}\"")
            }
            is AvatarEvent.TurnCompleted ->
                log("TTS 链路: 回合完成 interrupted=${event.interrupted}")
            is AvatarEvent.PlaybackInterrupted -> log("TTS 链路: 播放被打断")
            is AvatarEvent.SentenceFailed ->
                setError("TTS 句 #${event.sequence} 失败: ${event.message}")
            else -> Unit
        }
        pushEvent(
            when (event) {
                is AvatarEvent.TurnFailed -> "TurnFailed: ${event.error.message}"
                is AvatarEvent.SentenceStarted -> "#${event.sequence} \"${event.text.take(20)}\""
                is AvatarEvent.TurnCompleted -> "TurnCompleted(interrupted=${event.interrupted})"
                else -> event::class.simpleName ?: "Event"
            }
        )
    }

    private fun pushEvent(line: String) {
        if (eventLog.size >= EVENT_LOG_SIZE) eventLog.removeFirst()
        eventLog.addLast(line)
    }

    private fun setError(msg: String) {
        lastError = msg
        Log.e("AvatarXR", "BRAIN: $msg")
    }

    private fun setNotice(msg: String?) {
        lastNotice = msg
        if (msg != null) log("BRAIN: $msg")
    }

    /** 外部提示入口(交互层/命令层的非失败性提示,进 state lastNotice)。 */
    fun notice(msg: String) = setNotice(msg)

    /** state 快照(多行,XR_CMD state 打印)。 */
    fun describeState(): String = buildString {
        val s = session
        appendLine("brain: ready=$brainReady phase=${s?.phase?.value ?: "N/A"} " +
            "llm=${if (s?.llmConfig != null) "on" else "off"} tts=${if (s?.ttsConfig != null) "on" else "off"}")
        appendLine("brain: initError=${initError ?: "无"} lastError=${lastError ?: "无"} " +
            "lastNotice=${lastNotice ?: "无"}")
        appendLine("ptt: recording=$pttRecording recognizing=$pttRecognizing " +
            "presses=$pttPresses ignoredWhileSpeaking=$pttIgnoredWhileSpeaking " +
            "asr(req/succ/fail)=$asrRequests/$asrSuccesses/$asrFailures")
        appendLine("cmds: send_chat=$sendChats speak=$speakCalls")
        appendLine("lastReply: ${lastReplyPreview.ifBlank { "无" }}")
        appendLine("events: ${eventLog.joinToString(" | ").ifBlank { "无" }}")
    }

    companion object {
        /** 开场白(照抄 SimpleDemoActivity:行内标签 <emo:joy> 被解释成笑容)。 */
        const val GREETING = "<emo:joy>你好呀！我是用几行代码接进来的虚拟人，很高兴见到你。"

        private const val EVENT_LOG_SIZE = 8
        private const val MAX_REPLY_PREVIEW = 120
    }
}

/**
 * 晚绑定 AvatarActor 桥(PICO 冒烟 R2:controller=null → FaceDriver/GestureDriver/
 * LocomotionDriver 在 AvatarSession 构造处同闸装配不出来 → 口型/对视/move 工具
 * 全灭;三个 driver 都是构造期 val,无法事后补——会话必须从构造起就拿到非 null
 * controller)。
 *
 * 装配时序:大脑会话在 MainActivity.onCreate 建(brain.start(),XR session 未就绪、
 * mount 不存在),渲染面 setupRenderer 建好 mount 后经 [XrBrainHost.attachAvatarActor]
 * 接线。因此:
 * - [walkFinished] 用**自有** SharedFlow(构造即存在)——AvatarSession 在自己
 *   init 块订阅 controller.walkFinished(AvatarSession.kt init「走动完成事件」段),
 *   attach 后把 mount 的同源流转进来,订阅不丢;
 * - 其余方法全部延迟转发当前 mount,未接线时走安全空档:FaceDriver 未接线期间
 *   getCameraLookAt=null=注视保持、getAvailableExpressions 空=词表门全开
 *   (模型未载时 soulLink 各 setter 本就 no-op,无害);
 * - startWalk 未接线回 NO_RENDERER(与手机 AvatarController 无渲染层同语义)。
 *
 * 线程:attach 与全部 override 只在主线程(会话 scope 与 FaceDriver tick 都在
 * 主线程,契约 A 同线程纪律)。
 */
private class XrMountActorBridge(
    private val scope: CoroutineScope,
    private val log: (String) -> Unit,
) : AvatarActor {

    /** 当前接线 mount(null=渲染面未就绪,全部走安全空档)。 */
    @Volatile
    var attachedMount: XrAvatarMount? = null
        private set

    private var relayJob: Job? = null

    private val _walkFinished = MutableSharedFlow<WalkFinished>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** 渲染就绪时接线;重复调用(XR 会话重建)换新 mount 并重启转发。 */
    fun attach(m: XrAvatarMount) {
        attachedMount = m
        relayJob?.cancel()
        relayJob = scope.launch {
            m.walkFinished.collect { _walkFinished.tryEmit(it) }
        }
        log("BRAIN: AvatarActor 桥已接线(FaceDriver 口型/对视消费面就位)")
    }

    override val walkFinished: SharedFlow<WalkFinished> get() = _walkFinished

    override fun setExpression(name: String, weight: Float) {
        attachedMount?.setExpression(name, weight)
    }

    override fun clearAllExpressions() {
        attachedMount?.clearAllExpressions()
    }

    override fun getAvailableExpressions(): List<String> =
        attachedMount?.getAvailableExpressions() ?: emptyList()

    override fun setExpressionTransitionDuration(durationMs: Long) {
        attachedMount?.setExpressionTransitionDuration(durationMs)
    }

    override fun loadVrmaAnimation(assetPath: String): Boolean =
        attachedMount?.loadVrmaAnimation(assetPath) ?: false

    override fun loadVrmaAnimationFromFile(path: String): Boolean =
        attachedMount?.loadVrmaAnimationFromFile(path) ?: false

    override fun playVrmaAnimation(loop: Boolean, speed: Float, fadeSeconds: Float) {
        attachedMount?.playVrmaAnimation(loop, speed, fadeSeconds)
    }

    override fun stopVrmaAnimation(fadeSeconds: Float) {
        attachedMount?.stopVrmaAnimation(fadeSeconds)
    }

    override fun setVrmaIdleAnimation(assetPath: String): Boolean =
        attachedMount?.setVrmaIdleAnimation(assetPath) ?: false

    override fun setVrmaIdleAnimationFromFile(path: String): Boolean =
        attachedMount?.setVrmaIdleAnimationFromFile(path) ?: false

    override fun clearVrmaIdleAnimation() {
        attachedMount?.clearVrmaIdleAnimation()
    }

    override fun setLookAtTarget(x: Float, y: Float, z: Float) {
        attachedMount?.setLookAtTarget(x, y, z)
    }

    override fun clearLookAtTarget() {
        attachedMount?.clearLookAtTarget()
    }

    /** XR 口径 = 头部位姿源(FaceDriver GazeMode.CAMERA 取 eye 看向用户眼睛)。 */
    override fun getCameraLookAt(): Triple<FloatArray, FloatArray, FloatArray>? =
        attachedMount?.cameraLookAt()

    override fun setBreathEnabled(enabled: Boolean) {
        attachedMount?.setBreathEnabled(enabled)
    }

    override fun setBreathAmplitudeScale(scale: Float) {
        attachedMount?.setBreathAmplitudeScale(scale)
    }

    override fun setBreathRateBpm(bpm: Float) {
        attachedMount?.setBreathRateBpm(bpm)
    }

    override fun setBreathSpeaking(speaking: Boolean) {
        attachedMount?.setBreathSpeaking(speaking)
    }

    override fun startWalk(targetX: Float, targetZ: Float, speed: Float): WalkStartResult =
        attachedMount?.startWalk(targetX, targetZ, speed) ?: WalkStartResult.NO_RENDERER

    override fun stopWalk() {
        attachedMount?.stopWalk()
    }

    override fun turnTo(targetX: Float, targetZ: Float): Boolean =
        attachedMount?.turnTo(targetX, targetZ) ?: false

    override fun getWalkState(): WalkSnapshot? = attachedMount?.getWalkState()

    override fun getActiveCameraShot(): CameraShot? = attachedMount?.getActiveCameraShot()

    override fun setCameraShot(shot: CameraShot) {
        attachedMount?.setCameraShot(shot)
    }
}
