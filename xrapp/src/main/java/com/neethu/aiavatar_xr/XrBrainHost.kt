package com.neethu.aiavatar_xr

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.neethu.avatarxr.FrameSyncLevel
import com.neethu.avatarxr.OpenXrHost
import com.neethu.aiadapter.bailian.BailianAsrAdapter
import com.neethu.aiadapter.model.AsrConfig
import com.neethu.aiadapter.model.TtsConfig
import com.neethu.aiadapter.model.ToolSpec
import com.neethu.aiadapter.openai.OpenAiCompatibleAsrAdapter
import com.neethu.avatarcompanion.ai.session.CompanionStores
import com.neethu.avatarcompanion.ai.session.ContextHandover
import com.neethu.avatarcompanion.ai.session.buildLlmAssembly
import com.neethu.avatarcompanion.ai.session.createTtsAdapter
import com.neethu.avatarcompanion.ai.session.resolveSessionVoice
import com.neethu.corelib.AvatarActor
import com.neethu.corelib.CameraShot
import com.neethu.corelib.Lang
import com.neethu.corelib.WalkFinished
import com.neethu.corelib.WalkSnapshot
import com.neethu.corelib.WalkStartResult
import com.neethu.corelib.xr.XrAvatarMount
import com.neethu.corelib.xr.XrStereoRenderer
import com.neethu.orchestrator.agent.ToolExecutor
import com.neethu.orchestrator.agent.ToolResult
import com.neethu.orchestrator.audio.AudioTrackPlaybackQueue
import com.neethu.orchestrator.audio.SpatialPan
import com.neethu.orchestrator.facade.ChatProvider
import com.neethu.orchestrator.facade.TtsEngine
import com.neethu.orchestrator.facade.asrProviderFor
import com.neethu.orchestrator.facade.resolveAsrModel
import com.neethu.orchestrator.facade.resolveEdgeVoice
import com.neethu.orchestrator.facade.resolveTtsModel
import com.neethu.orchestrator.gesture.ActionEntry
import com.neethu.orchestrator.session.AvatarEvent
import com.neethu.orchestrator.session.AvatarSession
import com.neethu.orchestrator.session.ConversationPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File
import kotlin.math.atan2
import kotlin.math.sqrt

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
 * - 存储(docs/xr-app-feature-port-plan.md §2「会话」行差距注入,共享正本
 *   :avatar-companion [CompanionStores]):Room 持久化历史(store,上下文 id 取
 *   [currentContextId] = companion.contexts.contextId,无 companion 回退
 *   [SESSION_ID],重启恢复)+ 长期记忆(memoryStore + 向量化,硅基流动 Key 空 =
 *   关键词降级)+ 关系库(relationshipStore;分片键 relationshipSubjectId 无卡
 *   阶段空串 = 默认分片)。XR 独立 sandbox,Room 库/prefs 都是自己一份;会话
 *   切换(保存生效/上下文轮换)的冲刷/停止顺序按 ContextHandover 契约(flush →
 *   close → build)在 [rebuildSession] 执行;
 * - AI 配置保存生效链(计划 §6.1;分片1 宿主基建):[XrCompanionHost] 装配共享
 *   用例并发起 [XrCompanionHost.apply] 请求,本类持有应用状态机([applyStatus]:
 *   已保存/正在应用/已生效/失败及原因)与 [rebuildSession] 执行,代次闸
 *   ([staleCallback])挡旧回调写新会话;
 * - TTS:引擎解析与 AIAvatarSdk.ChatConfig.ttsEngineResolved 同规则(Edge 免费
 *   无 Key / OpenAI 兼容按服务商);speak→TTS→播放→phase=SPEAKING 全链在
 *   AvatarSession 内;
 * - ASR:云端(AsrEngine.CLOUD,Pico 无 GMS 系统识别靠不住),服务商跟随大模型
 *   (火山/DeepSeek 回落硅基流动,正本 facade asrProviderFor);
 * - PTT:按住=录音(VOICE_COMMUNICATION 音源借硬件 AEC),松开=停止→云端
 *   ASR→session.send;半双工:TTS 播放(phase=SPEAKING)期间忽略新 PTT;
 * - 免按说话档(docs/xr-openxr-feasibility.md §6 P2「自由对话+半双工」+ §10
 *   风险 13,`XR_FREE_DIALOG` 默认关):PTT 之外自动开麦——[XrFreeDialogFsm]
 *   纯 JVM 状态机裁决开录/收口/丢弃;SPEAKING 期间强制暂停收音(半双工兜底),
 *   恢复带防抖;复用 [XrVoiceInput] 同一 recorder/音源/权限链;
 * - 命名锚点(§6 P2「用户命名空间锚点,进 move_to 枚举」):[anchorBook] 持久化
 *   到 `demo_settings/xr_anchor_book_v1`([XrAnchorBook] 纯 JVM),注册
 *   `move_to` 工具(枚举=伪锚点 user + 命名锚点,随存/删重注册);XR_CMD 的
 *   `anchor save/list/goto/remove` 经本类 [refreshMoveToTool] 同步枚举;
 * - 空间音频 v1(docs/xr-openxr-feasibility.md §5):`XRFeatureFlags.
 *   XR_SPATIAL_AUDIO`=true 时注入带空间缝的 [AudioTrackPlaybackQueue] 并由
 *   主线程 tick 把「虚拟人头相对用户头」方位写进队列的 @Volatile 位姿字段
 *   (方案原文);开关 false / 手机路径不触碰该缝,现行单声道逐位不变。
 * - 字幕/聊天面板(§6 P2「字幕/聊天面板」,`XRFeatureFlags.XR_SUBTITLE_PANEL`
 *   默认开):会话文本钩子喂 [SubtitlePanel](纯 JVM 模型 SubtitleTranscript)——
 *   用户侧 = ASR 识别文本/XR_CMD send_chat,虚拟人侧 = AvatarEvent.SentenceStarted
 *   (TTS 句与文本同步上屏),失败/状态行 = TurnFailed/PTT 生命周期;Surface 由
 *   XR 侧 runtime 创建(avatar-xr xr_subtitle.cpp,装配缝 OpenXrHost.
 *   subtitleListener),teardown 先 quiesce 停写(spec STOPPING 约束)。
 *
 * 失败必须可观察(docs §8「不要静默黑屏」):装配异常进 [initError]、运行期
 * 失败进 [lastError]/[lastNotice],全部经 [XR_CMD state] 可见 + logcat。
 */
class XrBrainHost(
    private val appContext: Context,
    /** 主线程 scope(与生命周期同寿,MainActivity onDestroy 取消)。 */
    private val scope: CoroutineScope,
    private val log: (String) -> Unit,
) {

    /**
     * AI 配置快照(读模型,构造期读一次)。**重建会话前必须重取**([rebuildSession]
     * 开头 [XrAiPrefs.load]):provider/ttsProvider/ttsEngine 是构造期 eager val
     * (XrAiPrefs.kt:28-51),不重取则改服务商保存后 rebuild 仍按旧 provider
     * 装配、新 Key 路由到旧端点(2026-11-14 评审意见1)。写权限私有——只有
     * [rebuildSession] 换快照(新配置重取 / 失败臂回指 pre-apply);ASR IO 段
     * ([buildAsr] 经 Dispatchers.IO)跨线程读,加 @Volatile 保可见。
     */
    @Volatile
    var prefs: XrAiPrefs = XrAiPrefs.load(appContext)
        private set

    // ── AI 配置保存生效链(计划 §6.1;XrCompanionHost.apply 发起)────────────

    /** 应用状态机(纯 JVM [XrApplyStatusMachine];推进点:入口 [requestApplySave]、
     *  [rebuildSession] 的 beginApply/markApplied/markFailed)。 */
    private val applyStatusMachine = XrApplyStatusMachine()

    /** 保存/应用状态流(已保存/正在应用/已生效/失败及原因;UI 可观察,Key 不外显)。 */
    val applyStatus: StateFlow<XrApplyStatus> get() = applyStatusMachine.state

    /** 保存请求认领(仅 [XrCompanionHost.apply] 入口调用):在途(SAVED/APPLYING)返回 false。 */
    fun requestApplySave(): Boolean = applyStatusMachine.requestSave()

    /**
     * 认领后的失败标记(评审#2 SAVED 失败臂的宿主出口;[XrApplyStatusMachine
     * .markFailed] 已扩为同时接受 SAVED):「认领后、beginApply 前」的失败路径
     * ——上下文删除的 DAO IO 抛错、参数校验失败、分片3 pipeline 应用前的失败
     * 回调——统一走这里释放认领,状态机回 FAILED,杜绝楔死 SAVED(busy 拒绝
     * 一切直到重启)。代次不符 = 迟到结果拒绝(状态机语义不变)。
     */
    fun markApplyFailed(generation: Long, reason: String): Boolean =
        applyStatusMachine.markFailed(generation, reason)

    /**
     * companion 用例装配([XrCompanionHost] init 反向挂接;null = 尚未装配,
     * 上下文 id 回退 [SESSION_ID]——与 ai_context_id 种子值同字面,Room 历史
     * 连续不受装配顺序影响)。
     */
    var companionHost: XrCompanionHost? = null
        private set

    /** [XrCompanionHost] 挂接(装配期一次;重复挂接以最后者为准)。 */
    fun attachCompanion(host: XrCompanionHost) {
        companionHost = host
    }

    /**
     * LLM `<act:>` 动作目录注入缝(阶段4 S5 接线;分片1 只留缝):null = 默认
     * 空目录 = 现行为——空目录下动作 tag 在 TagCapabilityRegistry 层即被拒
     * (AvatarSession.kt:1333-1340/1355,UNKNOWN_NAME 可观测)。非空时
     * [buildSession] 装配完成后取值注入 `session.actionCatalog`(该 setter 即接
     * GestureDriver,AvatarSession.kt:334-339)。闭包在主线程被调
     * ([buildSession] 主线程装配),不得触碰 XR/加载线程。
     */
    var actionCatalogProvider: (() -> List<ActionEntry>)? = null

    /**
     * 动作/表情面板描述缝(阶段4 S5 接 XrMotionControl.describe;分片1 只留缝):
     * [describeState] 的 motion 行取值,null 返回值或缝未装配时显示「(未装配)」。
     * 闭包主线程被调(state 构造在主线程)。
     */
    var describeMotionFace: (() -> String?)? = null

    /**
     * 会话替换/失效通知缝(阶段4 S5 评审修复:手动表情簿记跨会话清理):宿主
     * (MainActivity)用它清 XrMotionControl 手动表情簿记并刷动作表情页。触发点
     * = [adoptRebuiltSession](重建成功)/重建双失败 session=null/[close](全生命
     * 周期关闭)——手动 hold 是 FaceDriver 会话态,随旧会话销毁即回中性,簿记
     * 不清则面板/state 行复显过期口径。未接线 = no-op;主线程被调。
     */
    var onSessionReplaced: (() -> Unit)? = null

    /** 当前上下文 id(活值:companion 接线后取 contexts.contextId,轮换即见新 id)。 */
    private fun currentContextId(): String =
        companionHost?.contexts?.contextId ?: SESSION_ID

    /**
     * 用户命名空间锚点书(§6 P2;持久化 `demo_settings/xr_anchor_book_v1`)。
     * 构造期读快照,存/删经 [XrAiPrefs.saveAnchorBookJson] 回写;move_to 工具
     * 枚举与 XR_CMD `anchor` 子命令共用此实例。
     */
    val anchorBook = XrAnchorBook(prefs.loadAnchorBookJson()) { json ->
        prefs.saveAnchorBookJson(json)
    }

    /**
     * 共享会话存储束(:avatar-companion 单份装配正本,计划 §2「会话」行差距注入):
     * Room 持久化历史 + 长期记忆 + 关系库 + 向量化。XR 是独立 sandbox——Room 库
     * 落在 com.neethu.aiavatar_xr 自己的 databases 目录,prefs(`demo_settings`,
     * [XrAiPrefs])仍归 XR 自己读写,不与手机共享任何文件(§6.3 一期各自数据)。
     */
    private val stores = CompanionStores(appContext)

    /** AvatarActor 晚绑定桥(构造期即交给会话;渲染就绪后 [attachAvatarActor])。 */
    private val actorBridge = XrMountActorBridge(scope, log)

    /** 装配成功的会话(null=装配失败或未配置,原因在 [initError])。 */
    var session: AvatarSession? = null
        private set

    /** 会话事件 collector(重建时取消重挂;旧回调不得写新会话,见 [staleCallback])。 */
    private var eventsJob: Job? = null

    /**
     * 活会话的生命周期 Job([newSessionScope] 建,每会话一颗):会话的全部协程
     * (回合/摘要压缩/记忆提炼/关系预热)都 launch 在它上面,重建/关闭时整颗撤——
     * AvatarSession.close 只撤 turnJob 与走动订阅,摘要与提炼类会话级协程不随
     * close 死(见 [newSessionScope] KDoc)。
     */
    private var sessionJob: Job? = null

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

    // ── 字幕/聊天面板(§6 P2;XRFeatureFlags.XR_SUBTITLE_PANEL 默认开)────────────

    /**
     * 字幕/聊天面板(docs/xr-openxr-feasibility.md §6 P2 表;XR_KHR_android_surface_
     * swapchain):Canvas 会话文本 → runtime Surface → C++ XrCompositionLayerQuad。
     * 本类三件事:①装配期注册 [OpenXrHost.subtitleListener] 装配缝(Surface 到达
     * /未就绪/teardown 停写);②会话文本钩子喂内容(用户 ASR/send_chat、TTS 句、
     * 失败提示、聆听/识别状态);③teardown 释放。Surface 由 C++ 侧 runtime 创建
     * (xr_subtitle.cpp),到达前文本在面板内暂存,到达即补画。开关关 = null,
     * 全程不触碰 native 面。
     */
    private var subtitlePanel: SubtitlePanel? = null

    // ── 免按说话档(§6 P2「自由对话+半双工」;XR_FREE_DIALOG 默认关)────────────

    /** 免按说话裁决状态机(纯 JVM,单测覆盖;宿主只执行其 [XrFreeDialogFsm.Action])。 */
    private val freeDialogFsm = XrFreeDialogFsm()

    /** FSM 已判 START 且 recorder 真开成功(与 [freeDialogFsm.isRecording] 双向校验)。 */
    private var freeDialogRecording = false

    /** 免按说话开麦连续失败计数(成功开麦清零;退避 = 次数 × 30s,封顶 10min)。 */
    private var freeDialogStartFailures = 0

    /** 开麦失败退避窗截止(elapsedRealtime;窗内 micAllowed=false,FSM 不再 arm)。 */
    private var freeDialogRetryNotBeforeMs = 0L

    /** 免按说话轮询 tick(主线程;与空间音频方位 tick 同 Handler 机制)。 */
    private val freeDialogTick = object : Runnable {
        override fun run() {
            try {
                freeDialogStep()
            } catch (t: Throwable) {
                Log.w("AvatarXR", "BRAIN: 免按说话单步失败: ${t.message}")
            }
            mainHandler.postDelayed(this, XrFreeDialogFsm.Config.DEFAULT_TICK_MS)
        }
    }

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

    // ── 空间音频 v1(§5;XRFeatureFlags.XR_SPATIAL_AUDIO=true 才启用)──────────

    /**
     * 带空间缝的播放队列(开关 on 时建并注入会话;null=关闭,会话自建默认队列
     * =现行单声道)。方位快照由 [spatialTick] 主线程喂,详见 [feedSpatialPose]。
     */
    private var spatialQueue: AudioTrackPlaybackQueue? = null

    /** 主线程 Handler(方位喂送 tick;XR 模式主线程持续运转,STATUS 行同机制)。 */
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 方位喂送 tick(§5 原文:方位由主线程 tick 写入 @Volatile 字段)。主线程
     *  Runnable 抛异常 = 宿主崩溃,喂送链整体 try-catch 隔离(与 XrInputDispatcher
     *  同款纪律):单帧位姿失败只丢该帧,自续拍不断。 */
    private val spatialTick = object : Runnable {
        override fun run() {
            try {
                feedSpatialPose()
            } catch (t: Throwable) {
                Log.w("AvatarXR", "BRAIN: 空间音频方位喂送单帧失败: ${t.message}")
            }
            mainHandler.postDelayed(this, SPATIAL_TICK_INTERVAL_MS)
        }
    }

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
            // 构造抛出的孤儿 Job(构造期可能已启动协程)一并撤,见 [newSessionScope]
            sessionJob?.cancel()
            sessionJob = null
            null
        }
        if (session == null && initError == null) {
            initError = "会话未装配(TTS 适配器不可用,见上文日志)"
        }
        session?.let { s ->
            eventsJob = scope.launch {
                s.events.collect { event -> onEvent(event) }
            }
            // 会话重放(分片1;null 防御——companion 装配先于 brain.start,但装配
            // 失败路径仍可能为空):有激活卡 = 重放卡人设+世界书,开场白只在
            // pendingGreeting 延迟激活时补播(greeted 闸 + onSessionAvailable 语义
            // 双保险,计划 §6.2「重建 session 不重复触发」)
            companionHost?.selectCharacter?.onSessionAvailable(s)
            // 拟人感重放(阶段4 分片1;MotionSettings KDoc 明文要求:会话(重)建
            // 后由调用方 applyTo 重放,呼吸/视线/眨眼跨会话存续;未装配 = no-op)
            companionHost?.liveness?.applyTo(s)
        }
        log("BRAIN: 会话装配 ${if (brainReady) "完成" else "失败"} " +
            "llm=${prefs.llmConfigured} ttsReady=${prefs.ttsReady} " +
            "(${if (session?.llmConfig != null) "对话+说话" else "纯说话会话(send 不可用)"})")
        // 对视/口型链可见性(PICO 冒烟 R1/R2):FaceDriver 是否装配由 controller
        // 非 null 闸决定(AvatarSession 构造处)。controller 现为晚绑定桥 → faceDriver
        // 应恒 on;若此行意外打 off,说明桥没接上——对视/口型/走动工具会一起失效。
        log("BRAIN: faceDriver=${if (session?.faceDriver != null) "on(对视链活)" else "off(controller=null,GazeMode.CAMERA 对视停用)"}")
        log("BRAIN: 空间音频 v1 " +
            if (spatialQueue != null) {
                "已启用(立体声+按块声像;方位喂送随渲染挂载启动)"
            } else {
                "关闭(XR_SPATIAL_AUDIO=false,现行单声道)"
            })
        // 免按说话档(默认关;开关见 XR_FREE_DIALOG KDoc 的搬运说明)
        log("BRAIN: 免按说话档 " +
            if (XR_FREE_DIALOG) {
                "on(自动开麦;SPEAKING 暂停收音,恢复防抖 " +
                    "${freeDialogFsm.cfg.armDebounceMs}ms)"
            } else {
                "off(仅 PTT;XR_FREE_DIALOG=false)"
            })
        if (XR_FREE_DIALOG) startFreeDialogLoop()
        // 字幕/聊天面板装配(§6 P2):FeatureFlags 开 → 注册 OpenXrHost 装配缝,
        // XR 线程创建 surface swapchain 后主线程把 runtime Surface 交面板;
        // 未就绪(扩展未启用/创建失败)loudly 进 state,渲染主链路照常。
        armSubtitlePanel()
    }

    /** 字幕面板装配缝注册([XRFeatureFlags.XR_SUBTITLE_PANEL] 门禁;主线程装配期)。 */
    private fun armSubtitlePanel() {
        if (!XRFeatureFlags.XR_SUBTITLE_PANEL) {
            log("SUBTITLE: 字幕面板关(XR_SUBTITLE_PANEL=false,装配缝不注册)")
            return
        }
        val panel = SubtitlePanel(log)
        subtitlePanel = panel
        OpenXrHost.subtitleListener = object : OpenXrHost.SubtitleListener {
            override fun desiredSurfaceSize(): Pair<Int, Int> =
                Pair(SubtitlePanel.DEFAULT_SURFACE_WIDTH, SubtitlePanel.DEFAULT_SURFACE_HEIGHT)

            override fun onSubtitleSurface(surface: Surface, width: Int, height: Int) {
                panel.onSubtitleSurface(surface, width, height)
            }

            override fun onSubtitleUnavailable(reason: String) {
                Log.w("AvatarXR", "BRAIN: 字幕面板未就绪($reason)")
                setNotice("字幕面板未就绪: $reason")
            }

            override fun quiesceBeforeTeardown() = panel.quiesce()
        }
        log("SUBTITLE: 字幕面板装配(XR_SUBTITLE_PANEL=true;层挂 avatar-xr xr_subtitle.cpp," +
            "扩展启用状态见 logcat [XR-SUBTITLE])")
    }

    /**
     * 清空字幕显示面(评审#9 落点):上下文切换/删除成功后由上下文操作调用
     * ([SubtitlePanel.reset] 委托 SubtitleTranscript.clear)——历史都在各自
     * Room 行里,不清会把旧上下文的对话串写进新上下文的显示面。面板未装配时
     * no-op。fail-safe:switch 成功后手动调,避免随会话重建的隐式时序。
     */
    fun resetSubtitlePanel() {
        subtitlePanel?.reset()
    }

    // ── 免按说话档主循环(主线程;SPEAKING 期间暂停收音 = 半双工兜底)────────────

    private fun startFreeDialogLoop() {
        mainHandler.removeCallbacks(freeDialogTick)
        mainHandler.post(freeDialogTick)
    }

    private fun stopFreeDialogLoop() {
        mainHandler.removeCallbacks(freeDialogTick)
    }

    /**
     * 轮询单步:算放行条件 → 读幅度 → FSM 裁决 → 执行录音动作。
     * 放行(micAllowed)= 免按说话档开 && 会话就绪 && PTT 未在录 &&
     * phase != SPEAKING(THINKING 放行对齐 PTT 既有口径:半双工只挡播放)。
     */
    private fun freeDialogStep() {
        val s = session ?: return
        if (!XR_FREE_DIALOG) return
        val nowMs = SystemClock.elapsedRealtime()
        // 开麦失败退避窗内不放行(FSM.abort 不带冷却——否则 RECORD_AUDIO 被拒/
        // 麦被占时按「防抖 ~800ms + 重试」周期无限重建 MediaRecorder 刷日志)
        val micAllowed = !pttRecording && s.phase.value != ConversationPhase.SPEAKING &&
            nowMs >= freeDialogRetryNotBeforeMs
        val amp = if (freeDialogFsm.isRecording) recorder.currentMaxAmplitude() else 0
        when (freeDialogFsm.evaluate(amp, micAllowed, nowMs)) {
            XrFreeDialogFsm.Action.START -> try {
                recorder.start(echoCancellation = true)
                freeDialogRecording = true
                freeDialogStartFailures = 0
                freeDialogRetryNotBeforeMs = 0L
                log("FREE-DIALOG: 开麦(免按说话档;安静说一句,停顿自动收)")
            } catch (t: IllegalStateException) {
                freeDialogFsm.abort()
                freeDialogRecording = false
                // 失败退避:连续失败次数 × 30s(封顶 10min),开麦成功即清零;
                // 窗内 FSM 保持 micAllowed=false,不再进入 arm 防抖
                freeDialogStartFailures++
                val backoffMs = (freeDialogStartFailures * FREE_DIALOG_RETRY_BASE_MS)
                    .coerceAtMost(FREE_DIALOG_RETRY_MAX_MS)
                freeDialogRetryNotBeforeMs = nowMs + backoffMs
                setError(
                    "免按说话开麦失败(第 $freeDialogStartFailures 次," +
                        "${backoffMs / 1000}s 后重试): ${t.message}",
                )
            }
            XrFreeDialogFsm.Action.SEND -> {
                freeDialogRecording = false
                val file = recorder.stop()
                if (file != null) {
                    dispatchRecordedFile(file, "FREE-DIALOG")
                } else {
                    setNotice("FREE-DIALOG: 未录到有效音频")
                }
            }
            XrFreeDialogFsm.Action.DISCARD -> {
                freeDialogRecording = false
                recorder.stop()?.delete()
                // 只给半双工暂停一条日志;无语音超时丢弃会周期发生,不刷屏(计数进 state)
                if (!micAllowed) {
                    log("FREE-DIALOG: 扬声器播放中暂停收音(半双工,在录音频已丢弃)")
                }
            }
            XrFreeDialogFsm.Action.NONE -> Unit
        }
    }

    /** 渲染面就绪(setupRenderer)时由宿主调用一次:把 AvatarActor 消费面从
     *  晚绑定空档切到真实 mount(FaceDriver 的口型/对视、LocomotionDriver 的
     *  getWalkState、WalkFinished 事件流随之活过来);空间音频 v1 开时同步启动
     *  方位喂送 tick(此前无 mount 不喂,位姿 null=该 item 按单声道播);并挂
     *  栅栏流水线档位装配钩子([armFrameSyncLevel],bindStereoRenderer 瞬间
     *  触发,见 [XRFeatureFlags.XR_FENCE_PIPELINE_LEVEL])。 */
    fun attachAvatarActor(mount: XrAvatarMount) {
        actorBridge.attach(mount)
        mount.onStereoBound = { stereo -> armFrameSyncLevel(stereo) }
        if (spatialQueue != null) startSpatialPoseFeed()
    }

    /**
     * 跨上下文同步档位装配(批次二帧节拍,docs/xr-openxr-feasibility.md §10
     * 风险 2 退路②;bindStereoRenderer 装配点、主线程回调):
     * - 第②级(XR_FENCE_PIPELINE_LEVEL=2):**成对**写入两端——渲染器
     *   deferGpuWaitToXrThread=true(主线程 renderFrame 不再 flushAndWait,
     *   CPU 段结束即返回) + OpenXrHost.crossThreadGpuWaiter(XR 线程在 release
     *   图像前等 Filament 栅栏;filament 1.68.3 FFence::wait 为 condition_
     *   variable 机制任意线程可等,GPU 完成保证与第①级相同)。同点决策,
     *   杜绝「defer 开而等待器缺」的装配错误。
     * - 第①级(默认):两端显式清空——渲染器逐位保持 S0 行为(主线程
     *   flushAndWait),装配桥无等待器。
     * 默认档位保持第①级:是否升到第②级由佩戴态 G5 分段真值决定(本轮无
     * 佩戴数据);档位判定/降级原因经 FrameSyncLevel 纯逻辑给出并打日志。
     */
    private fun armFrameSyncLevel(stereo: XrStereoRenderer) {
        val decision = FrameSyncLevel.fromConfig(XRFeatureFlags.XR_FENCE_PIPELINE_LEVEL)
        when (decision.level) {
            FrameSyncLevel.XR_FENCE_WAIT -> {
                stereo.deferGpuWaitToXrThread = true
                OpenXrHost.crossThreadGpuWaiter = object : OpenXrHost.CrossThreadGpuWaiter {
                    override fun waitForGpuCompletion(): Boolean =
                        stereo.waitForGpuCompletionCrossThread()
                }
            }
            else -> {
                stereo.deferGpuWaitToXrThread = false
                OpenXrHost.crossThreadGpuWaiter = null
            }
        }
        val downgrade = decision.reason?.let { ";$it" } ?: ""
        log("FRAME-SYNC: ${decision.level.label} defer=${stereo.deferGpuWaitToXrThread} " +
            "waiter=${OpenXrHost.crossThreadGpuWaiter != null}$downgrade " +
            "(默认档第①级,升级由佩戴态 G5 实测决定)")
    }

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

    // ── 模型切换消费面(分片2;XrAvatarPipeline 调)────────────────────────────

    /** 开 actor 桥加载窗口(见 [XrMountActorBridge.pauseForLoad];主线程)。 */
    fun pauseAvatarBridgeForLoad() {
        actorBridge.pauseForLoad()
    }

    /** 关 actor 桥加载窗口(见 [XrMountActorBridge.resumeAfterLoad];主线程)。 */
    fun resumeAvatarBridgeAfterLoad() {
        actorBridge.resumeAfterLoad()
    }

    /** actor 桥是否处于加载窗口(feedSpatialPose 同期收口:窗口内不喂方位)。 */
    val avatarBridgeInLoadWindow: Boolean get() = actorBridge.inLoadWindow

    /**
     * 模型切换/恢复装载成功后调用一次([XrAvatarPipeline] 装配收尾、桥复接后
     * ):重启面部驱动——FaceDriver.start 对已运行实例只 refreshExpressions,
     * 重捕**新**模型的表情词表(旧词表会把新模型的 morph 名静默丢弃,计划
     * §6.2 第3步「更新 FaceDriver 表情词表」)。与 [onModelReady] 的区别:
     * 不重播开场白(greeted 闸不涉及,本方法无 greet 面)。
     */
    fun onModelReloaded() {
        session?.startFaceDriving()
        log("BRAIN: onModelReloaded(模型重载,FaceDriver 表情词表已重捕)")
    }

    /** 模型装卸链失败上屏(进 [lastError],XR_CMD state 可见;pipeline 调)。 */
    fun reportModelError(msg: String) {
        setError(msg)
    }

    // ── 空间音频 v1:方位喂送(§5;全部主线程,契约 A 同线程纪律)──────────────

    private fun startSpatialPoseFeed() {
        mainHandler.removeCallbacks(spatialTick)
        mainHandler.post(spatialTick)
        log("BRAIN: 空间音频 v1 方位喂送启动(主线程 tick ${SPATIAL_TICK_INTERVAL_MS}ms)")
    }

    private fun stopSpatialPoseFeed() {
        mainHandler.removeCallbacks(spatialTick)
    }

    /**
     * 采「虚拟人头相对用户头」的方位+距离,写进播放队列的 @Volatile 快照
     * (方案 §5 原文:方位由主线程 tick 写入 @Volatile 字段;写循环每块现读)。
     * 数据源(同在世界单位系,均为 XrAvatarMount 主线程面):
     * - 用户头位/视线 = [XrAvatarMount.cameraLookAt](C4 头部位姿源;target =
     *   eye + forward·前瞻,取差即得视线方向);
     * - 虚拟人头水平位 = [XrAvatarMount.getWalkState] 根位(站姿头在根正上方,
     *   水平方位/距离同头位)。
     *
     * 距离换算(世界单位→米):s = 眼高假设 / 眼世界高。眼世界高 = 真实眼高
     * (米)/s——头位姿源首帧前的确定性默认位姿眼高恰为常量 1.6 m,该窗口内
     * 标定精确;之后随真实眼高波动(站姿 ±10% 量级,深蹲系统性偏大),v1 近似,
     * XrAvatarMount 暴露 mapping 后可换真值(见 followUps)。退化帧(视线零向量/
     * 非有限距离)跳过,保持上一方位。
     */
    private fun feedSpatialPose() {
        val queue = spatialQueue ?: return
        // 模型加载窗口同期收口(评审#3):本方法读 attachedMount 直通(不经桥的
        // override,闸挡不住),窗口内 mount.cameraLookAt/getWalkState 触碰加载
        // 线程独占的 SoulLink 状态——跳过本帧喂送,保持上一方位(该 item 按既有
        // 方位继续播,窗口秒级,听感无跳变)
        if (avatarBridgeInLoadWindow) return
        val mount = actorBridge.attachedMount ?: return
        val snap = mount.getWalkState() ?: return
        val look = mount.cameraLookAt()
        val eye = look.first
        val target = look.second
        // 用户水平视线方向(世界单位)
        val fx = target[0] - eye[0]
        val fz = target[2] - eye[2]
        // 虚拟人头(根位)相对用户头的水平向量
        val tx = snap.x - eye[0]
        val tz = snap.z - eye[2]
        val fwdLen = sqrt(fx * fx + fz * fz)
        val distWorld = sqrt(tx * tx + tz * tz)
        if (fwdLen < 1e-5f || !distWorld.isFinite()) return
        // 方位角(度):视线系 atan2(右分量, 前分量);right = forward × up = (−fz, fx)
        // → 0=正前,+右 −左(与 SpatialPan.Pose 约定一致)
        val azDeg = Math.toDegrees(
            atan2(
                (tx * (-fz) + tz * fx).toDouble() / fwdLen,
                (tx * fx + tz * fz).toDouble() / fwdLen,
            ),
        ).toFloat()
        val scale = if (eye[1] > 1e-3f) {
            // 眼高假设取 corelib 出口(XrAvatarMount.defaultEyeHeightMeters = 内部
            // 类 XrHeadCameraPoseSource.DEFAULT_EYE_HEIGHT_METERS),不手抄副本
            (XrAvatarMount.defaultEyeHeightMeters / eye[1]).coerceIn(0.2f, 5f)
        } else {
            1f
        }
        queue.spatialPose = SpatialPan.Pose(azDeg, distWorld * scale)
    }

    // ── 会话装配(映射正本收拢到 :avatar-companion 共享工厂,§4.3)──────────

    /**
     * 会话生命周期 scope(每会话一颗 [sessionJob]):AvatarSession 的 turnJob/
     * walkEventJob 在 close 里撤,但 historySummaryJob(独立于回合,close 不撤)
     * 与记忆提炼(MemoryCoordinator fire-and-forget,经 llmProvider 捕获旧会话
     * 适配器=旧端点/旧 Key)等会话级协程只随 scope 死。曾直接传宿主 mainScope:
     * 重建后旧会话的这些协程仍在共享 scope 上跑——真网络调用旧服务商,并把共享
     * memoryStore 的待提炼窗口写回(last-writer-wins 覆盖新会话状态),违反
     * §6.1「取消或等待当前回合后关闭旧 session……避免旧回调写新会话」。改为每
     * 会话独立 scope,重建/关闭时整颗撤([rebuildSession] 步②/[close])。
     * SupervisorJob(parent=mainScope 的 Job):宿主 onDestroy 撤 mainScope 时
     * 级联撤到会话;子失败互不殃及(与 mainScope 的 SupervisorJob 同语义);
     * 调度器恒 Main.immediate(会话协程在主线程,契约 A 同线程纪律,与原接线
     * 一致)。
     */
    private fun newSessionScope(): CoroutineScope {
        // 防御:上一颗 Job 若因 AvatarSession 构造抛错未随会话交接(重建失败臂
        // 第一次 build 抛出),其上可能残留构造期启动的协程,先撤
        sessionJob?.cancel()
        val job = SupervisorJob(scope.coroutineContext[Job])
        sessionJob = job
        return CoroutineScope(job + Dispatchers.Main.immediate)
    }

    private fun buildSession(): AvatarSession? {
        val tts = buildTtsAdapter() ?: return null
        // llm=null = 纯 TTS 会话(SimpleDemo 同款:Key 空则说话照常、send 报错)。
        // LLM 适配器+LlmConfig 的组装委托共享工厂 buildLlmAssembly(与手机
        // AIAvatarSdk.configure 的 LLM 段同源;CUSTOM 空模型名用 "default" 占位
        // 保持原行为)。⚠ 非 CUSTOM 端点会按手机行为组装 extraBody 关深度思考
        // ——XR 原手写映射从不发送该字段,委托共享工厂属有意的行为对齐而非
        // 原样等价(详见 buildLlmAssembly KDoc);平台差异面(控制器桥/
        // TtsConfig 声明/XR 工具注册)仍在本类。
        val llmAssembly = if (prefs.llmConfigured) {
            buildLlmAssembly(
                provider = prefs.provider,
                customBaseUrl = prefs.customBaseUrl,
                apiKey = prefs.apiKeyFor(prefs.provider),
                llmModel = prefs.llmModel,
                // AIAvatarSdk.ChatConfig 默认(行内标签协议对温度敏感)
                temperature = 0.6f,
                blankModelFallback = "default",
            )
        } else {
            log("BRAIN: 大模型 Key 未配置(demo_settings/${prefs.provider.name}),纯 TTS 会话")
            null
        }
        val llm = llmAssembly?.adapter
        // 空间音频 v1(§5):开关 on → 注入带空间缝的播放队列(立体声+按块声像,
        // 方位由 [spatialTick] 主线程喂);off → 不传,会话自建默认队列=现行单声道
        // 逐位不变(开关翻转由 XRFeatureFlags 归属工位负责,本类只管代码路径)。
        val spatial = if (XRFeatureFlags.XR_SPATIAL_AUDIO) {
            AudioTrackPlaybackQueue().also { it.spatialEnabled = true }
        } else {
            null
        }
        val s = try {
            AvatarSession(
                // 每会话独立生命周期 scope(不传共享 mainScope):摘要压缩/记忆
                // 提炼等会话级协程随本会话 Job 生死,重建后不留僵尸(见
                // [newSessionScope] KDoc)
                scope = newSessionScope(),
                llm = llm,
                tts = tts,
                // AvatarActor 晚绑定桥(R2 前 controller=null → faceDriver/gestureDriver/
                // locomotionDriver 三者同闸装配不出来;详见类 KDoc 与 [XrMountActorBridge])
                controller = actorBridge,
                // Room 持久化历史无界,必须带手机默认同款的裁剪上限
                // (recentTurnLimit=40 = AIAvatarSdk.ChatConfig 默认,≈20 轮):
                // 否则全量历史逐轮进请求、摘要压缩因上限为 null 被 AvatarSession
                // 短路永不触发,token 成本随会话无界增长。40 条裁剪 + 默认开的
                // 摘要压缩也补回原 InMemoryConversationStore(80 条环形/进程内)
                // 被 Room store 替换后失去的两道隐性上限。纯 TTS(llm=null)会话
                // 的摘要路在 AvatarSession 内部安全短路(llmConfig/adapter 空即跳过)。
                options = AvatarSession.Options(recentTurnLimit = 40),
                playbackQueue = spatial,
                // 计划 §2「会话」行差距注入(共享正本 [CompanionStores];与手机
                // AIAvatarSdk.configure/AiChatController 默认装配同构):Room 持久化
                // 历史(活上下文 [currentContextId] = companion.contexts.contextId,
                // 新 contextId 新 store 实例,两段历史互不串写;重建/轮换的冲刷
                // 顺序按 ContextHandover 契约在 [rebuildSession])+ 长期记忆 +
                // 关系库 + 向量化(硅基流动 Key 每次现取,空 = 关键词降级检索)。
                // recentTurnLimit 对齐手机默认(见上),其余 Options 取默认即与
                // 手机默认装配一致。
                store = stores.conversationStore(currentContextId()),
                memoryStore = stores.memoryStore,
                relationshipStore = stores.relationshipStore,
                embeddingAdapter = stores.embeddingAdapter,
                embeddingConfig = { CompanionStores.embeddingConfig(prefs.apiKeyFor(ChatProvider.SILICONFLOW)) },
            )
        } catch (t: Throwable) {
            // 装配失败不留无主队列(其 writer 线程会常驻);正常生命周期归 session.close
            spatial?.release()
            throw t
        }
        spatialQueue = spatial
        s.ttsConfig = buildTtsConfig()
        registerXrTools(s)
        if (llmAssembly != null) {
            s.llmConfig = llmAssembly.config
        }
        // LLM <act:> 目录注入点(阶段4 分片1 缝,S5 接线;默认 null = 空目录 =
        // 现行为,动作 tag 在 TagCapabilityRegistry 层即被拒)。setter 即接
        // GestureDriver(AvatarSession.kt:334-339),主线程装配段直调
        s.actionCatalog = actionCatalogProvider?.invoke().orEmpty()
        log("BRAIN: 会话存储已注入 Room 历史(session=${currentContextId()})+长期记忆+关系库" +
            "(:avatar-companion CompanionStores;XR 独立 sandbox)" +
            if (s.actionCatalog.isNotEmpty()) ";动作目录 ${s.actionCatalog.size} 条" else "")
        return s
    }

    /** TTS 适配器(分支正本收拢到 :avatar-companion createTtsAdapter,与
     * AIAvatarSdk.configure 工厂同表);null=装配失败。 */
    private fun buildTtsAdapter(): com.neethu.aiadapter.api.TtsAdapter? {
        return try {
            // XR 侧文案语言恒 ZH(与原实现一致);引擎解析/Key 路由仍是 XrAiPrefs 的
            // 同键规则(ttsEngineResolved/apiKeyForTts),工厂只收「已解析」值
            createTtsAdapter(
                engine = prefs.ttsEngineResolved,
                provider = prefs.ttsProviderResolved,
                baseUrl = prefs.ttsBaseUrl,
                apiKey = prefs.apiKeyForTts(),
                lang = Lang.ZH,
            )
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

    /** 音色解析(CUSTOM 透传,其余走目录默认/校验;规则正本 = :avatar-companion
     * resolveSessionVoice,与 ChatConfig.resolvedVoice 非Edge臂同源)。 */
    private fun resolveVoiceFor(p: ChatProvider): String =
        resolveSessionVoice(p, prefs.voice)

    // ── 会话重建(保存生效链执行半;计划 §6.1 + ContextHandover 契约)──────────

    /**
     * 按当前配置重建会话(认领方在 SAVED 后调用;调用方 = AI 配置保存链
     * [XrCompanionHost.apply] 与分片1 上下文操作 [XrCompanionHost.switchContext]
     * 族,同一状态机串行化):
     * 代次认领(APPLYING)→ 重取配置快照(评审意见1:eager val 不重取则仍按旧
     * provider 装配)→ ①停录音/播放侧 → ②取消旧事件 collector → ③④⑤按
     * ContextHandover 契约 flush 旧 store → close 旧会话 → build 新(顺序固定;
     * close 后旧 store 不再有写入,同 contextId 不产生双镜像分叉)。
     *
     * 失败臂(§6.1「失败时…或明确恢复旧配置,提供重试」):新配置 build 失败 →
     * 回指 [preApply] 快照再重建一次;成功 = FAILED(已恢复旧配置,重试方式随
     * [kind] 措辞);再失败 = session=null + FAILED(两次原因)。失败文案与
     * APPLIED 日志随 [kind](评审#10:上下文/人物切换不再套「新配置/再按保存」
     * 的 AI 配置语境)。
     *
     * beginApply 之后、ContextHandover 之前的段(快照重取/录音复位/撤 Job)包
     * 异常兜底(阶段2 低危#3):前段抛出原会让状态机永久卡 APPLYING(busy 拒绝
     * 一切直到重启)——兜底 = markFailed 释放认领 + 错误上屏,前段未触 teardown
     * 前旧会话仍在,保留现场等重试。
     *
     * @param preApply 保存前快照(AI 配置 + 上下文身份;apply 入口捕获穿透,
     *   失败臂恢复源)。
     * @param contextRotated 本次保存是否轮换了上下文(UpdateAiSettings.Outcome
     *   透传;APPLIED 时随状态机透传,状态行「已生效」附新上下文)。
     * @param newContextId 应用后的当前上下文 id(轮换时为新 id;同上透传上屏)。
     * @param kind 重建动机(评审#10;失败文案与 APPLIED 日志随 kind,默认 =
     *   AI 配置保存链,阶段2 行为不变)。
     */
    suspend fun rebuildSession(
        preApply: XrPreApplySnapshot,
        contextRotated: Boolean,
        newContextId: String,
        kind: XrRebuildKind = XrRebuildKind.AI_CONFIG,
    ): XrRebuildOutcome {
        check(applyStatusMachine.beginApply()) {
            "rebuildSession 须经 apply 入口(requestApplySave 认领 SAVED)后调用," +
                "当前 ${applyStatusMachine.state.value.phase}"
        }
        val gen = applyStatusMachine.state.value.generation
        // ── beginApply 之后、ContextHandover 之前的段(阶段2 低危#3 兜底):
        //    抛出即释放认领,不楔死 APPLYING;此段未触 teardown,旧会话保留 ──
        try {
            // 重取快照:SP 已是刚保存的新配置;provider/ttsProvider/ttsEngine 构造期
            // eager,必须换实例才读得到(XrAiPrefs.load 每次新建实例读当前 SP)
            prefs = XrAiPrefs.load(appContext)
            log("BRAIN: ${kind.appliedLabel()}重建会话 gen=$gen ${prefs.describe()}")
            // ①停录音/播放侧(对齐 close() 录制复位段;免按说话轮询保留,逐 tick 自愈)
            recorder.cancel()
            freeDialogFsm.abort()
            freeDialogRecording = false
            pttRecording = false
            pttRecognizing = false
            // ②取消旧 events collector + 撤旧会话生命周期 Job(旧回调不得写新会话,
            // 见 [staleCallback]/[newSessionScope]):close 只撤 turnJob/走动订阅,
            // 摘要压缩与记忆提炼等会话级协程不随 close 死——handOver(flush→close→
            // build)前整颗撤,旧适配器(旧端点/旧 Key)不再有恢复点,共享 memoryStore
            // 的待提炼窗口不再被旧协调器回写
            eventsJob?.cancel()
            eventsJob = null
            sessionJob?.cancel()
            sessionJob = null
        } catch (t: Throwable) {
            val reason = "重建前段失败: ${t.message ?: t::class.java.simpleName}" +
                "(认领已释放,原会话保留;稍后重试)"
            applyStatusMachine.markFailed(gen, reason)
            setError(reason)
            return XrRebuildOutcome.FAILED_NO_SESSION
        }
        // ③④⑤ flush 旧 store → close 旧会话(=interrupt+停驱动+queue.release+
        // 撤走动订阅,覆盖「取消在途回合/释放旧队列」)→ build 新
        val old = session
        val fresh = try {
            ContextHandover.handOver(old) { buildSessionOrThrow() }
        } catch (t: Throwable) {
            val firstReason = t.message ?: t::class.java.simpleName
            setError(kind.rebuildFailBrief(firstReason))
            // 失败臂:按保存前快照再重建一次(pre-apply 快照穿透 apply→rebuild)
            prefs = preApply.prefs
            // 上下文身份一并还原(§6.1「失败时……明确恢复旧配置」):轮换在
            // updateAiSettings.apply 内已把 ai_context_id/ai_context_llm_sig 换新
            // 落盘,不还原则恢复出的会话落在新空上下文(旧历史留旧 id 名下,阶段2
            // 无切换 UI 不可达),且存档签名=失败配置签名,重试保存旧配置会因签名
            // 失配再轮换一次。必须在恢复重建**之前**调——buildSession 按
            // currentContextId() 取 store
            companionHost?.restoreContextIdentity(preApply.contextId, preApply.identitySig)
            val restored = try {
                ContextHandover.handOver(null) { buildSessionOrThrow() }
            } catch (t2: Throwable) {
                val secondReason = t2.message ?: t2::class.java.simpleName
                session = null
                // 手动表情簿记随会话失效清零(阶段4 评审修复,通知缝见
                // [onSessionReplaced];session=null 空档内 expr 族由就绪拒绝臂
                // 如实拒绝,不再落「接受但不生效」假象)
                onSessionReplaced?.invoke()
                // 恢复构建也抛出的孤儿 Job(构造期可能已启动协程)一并撤,不留
                // 无主协程到下次保存/关闭
                sessionJob?.cancel()
                sessionJob = null
                applyStatusMachine.markFailed(gen, kind.rebuildFailDouble(firstReason, secondReason))
                setError("按保存前配置恢复也失败: $secondReason(会话已停止,再按保存可重试)")
                return XrRebuildOutcome.FAILED_NO_SESSION
            }
            adoptRebuiltSession(restored)
            applyStatusMachine.markFailed(gen, kind.rebuildFailRestored(firstReason))
            log("BRAIN: 已按保存前配置恢复会话 context=${currentContextId()}")
            return XrRebuildOutcome.RESTORED_TO_PREVIOUS
        }
        adoptRebuiltSession(fresh)
        // APPLIED 回显(分片4):轮换标记与新上下文 id 随状态透传,设置页状态行
        // 「已生效(新上下文 …)」;身份未变(voice/Key 变化)不带标记
        applyStatusMachine.markApplied(gen, contextRotated, newContextId)
        log("BRAIN: ${kind.appliedLabel()}已生效 gen=$gen context=${currentContextId()}" +
            if (contextRotated) "(身份轮换)" else "")
        return XrRebuildOutcome.APPLIED
    }

    /** 重建成功收尾:换引用 → 面部驱动重启(FaceDriver 随会话实例重建,必须在
     *  新会话上再 start;开场白不重播——greeted 闸已挡,计划 §6.2「重建 session
     *  不重复触发」)→ 重挂事件 collector → 会话重放(companion 已装配时重放卡
     *  人设+世界书,分片1;开场白只在 pendingGreeting 延迟激活时补播,同上)+
     *  拟人感重放(阶段4 分片1:onSessionAvailable 同位 [UpdateLiveness.applyTo],
     *  视线/眨眼属 FaceDriver 会话态、呼吸经 pipeline.breathSettings 重挂,此处
     *  补 FaceDriver 侧存续;未装配 = no-op)。 */
    private fun adoptRebuiltSession(s: AvatarSession) {
        session = s
        s.startFaceDriving()
        eventsJob = scope.launch {
            s.events.collect { event -> onEvent(event) }
        }
        companionHost?.selectCharacter?.onSessionAvailable(s)
        companionHost?.liveness?.applyTo(s)
        // 手动表情簿记随会话替换清零(阶段4 评审修复:旧会话 FaceDriver 已销毁,
        // 新会话回中性;通知缝见 [onSessionReplaced])
        onSessionReplaced?.invoke()
    }

    /** buildSession 的抛错版([ContextHandover.handOver] 的 buildNew 要求非 null;
     *  TTS 适配器装配失败折成异常走失败臂)。 */
    private fun buildSessionOrThrow(): AvatarSession =
        buildSession() ?: throw IllegalStateException(initError ?: "TTS 适配器装配失败")

    /**
     * 旧回调代次闸(§6.1「避免旧回调写新会话」):发起时捕获的代次与会话引用,
     * 落写前校验。三条件:①应用在途(SAVED/APPLYING)一律拒写——重建窗口内
     * session 引用可能是刚 close 的旧实例,仅「代次+引用」双条件挡不住窗口内
     * 新派发的回调;②代次已推进(期间发生过保存/重建);③会话引用已换(含置
     * null)。真机验收矩阵:对话/播放中 save、APPLYING 连按 save(分片6;
     * XrBrainHost 接线不 JVM 可测,如实以真机条目验收)。
     */
    private fun staleCallback(gen: Long, s: AvatarSession, source: String): Boolean {
        val st = applyStatusMachine.state.value
        val stale = st.busy || gen != st.generation || s !== session
        if (stale) {
            setNotice("$source: 本次输入丢弃(配置应用中,回调已过期);稍后可重发")
        }
        return stale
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
        registerMoveToTool(s)
    }

    /**
     * move_to(§6 P2「用户命名空间锚点,进 move_to 枚举」):枚举 = 伪锚点
     * user(走到用户面前约 1 m,同 come_to_user 语义)+ [anchorBook] 命名锚点
     * (虚拟人当前位置,STAGE 米)。schema 形状对齐手机端
     * AgentToolCatalog.moveTo(anchor enum + required);同名覆盖注册
     * (ToolRegistry 语义),锚点存/删经 [refreshMoveToTool] 重注册刷新快照。
     */
    private fun registerMoveToTool(s: AvatarSession) {
        val choices = listOf(PSEUDO_ANCHOR_USER) + anchorBook.enumChoices()
        val spec = ToolSpec(
            name = "move_to",
            description = "走到指定位置并转身面向用户。anchor 取值:伪锚点 user(用户面前约1米),或用户保存的命名锚点之一(用户说「去X/到X那边」且 X 在枚举里时调用)。",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put(
                            "anchor",
                            buildJsonObject {
                                put("type", "string")
                                put("enum", buildJsonArray { choices.forEach { add(JsonPrimitive(it)) } })
                                put("description", "要走向的位置(锚点名,见工具说明)")
                            },
                        )
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("anchor")) })
            },
            systemHint = "用户说「去某处/到某处那边」且该处是已保存锚点时调用 move_to;「过来/靠近我」用 user。异步:返回即已起步,到达后面向用户,不要等到达再回复。已在走动中或枚举里没有该地点时口头回应即可,不要硬编造锚点名。",
        )
        s.tools.register(spec, ToolExecutor { args -> executeMoveTo(args) })
        log("BRAIN: 已注册 LLM 工具 move_to(枚举=user + ${anchorBook.size} 个命名锚点;存/删锚点自动刷新)")
    }

    /** 锚点存/删后重注册 move_to(枚举快照跟随;无会话时静默——下次装配自然新)。 */
    fun refreshMoveToTool() {
        session?.let { registerMoveToTool(it) }
    }

    /** move_to 执行体(user → comeToUser;命名锚点 → walkToStage 到达转身)。 */
    private fun executeMoveTo(argsJson: String): ToolResult {
        val raw = stringArg(argsJson, "anchor")?.trim().orEmpty()
        val m = actorBridge.attachedMount
        return when {
            raw.isEmpty() ->
                ToolResult("move_to 缺 anchor 参数(可选: ${moveToChoicesText()})", isError = true)
            m == null ->
                ToolResult("渲染未就绪,暂时走不了,请稍后再试", isError = true)
            m.isWalking() ->
                ToolResult("已经在走动中了")
            raw.equals(PSEUDO_ANCHOR_USER, ignoreCase = true) ->
                if (m.comeToUser()) ToolResult("正在走向用户,到达后面向用户")
                else ToolResult("暂时无法走动(未就绪或虚拟地面未开)", isError = true)
            else -> {
                val anchor = anchorBook.resolve(raw)
                when {
                    anchor == null ->
                        ToolResult("没有叫「$raw」的锚点。可选: ${moveToChoicesText()}", isError = true)
                    m.walkToStage(anchor.xStageMeters, anchor.zStageMeters, true) ->
                        ToolResult("正在走向锚点「${anchor.name}」,到达后面向用户")
                    else ->
                        ToolResult("暂时无法走动(未就绪或虚拟地面未开)", isError = true)
                }
            }
        }
    }

    private fun moveToChoicesText(): String =
        (listOf(PSEUDO_ANCHOR_USER) + anchorBook.enumChoices())
            .joinToString("、")
            .ifBlank { PSEUDO_ANCHOR_USER }

    /** 工具参数 JSON 顶层字符串字段(对齐 AgentToolCatalog.stringArg;坏 JSON → null)。 */
    private fun stringArg(argumentsJson: String, key: String): String? = try {
        val obj = Json.parseToJsonElement(argumentsJson) as? JsonObject
        (obj?.get(key) as? JsonPrimitive)
            ?.takeIf { it !is JsonNull }
            ?.contentOrNull
            ?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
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
        // 免按说话让位:PTT 抢麦,FSM 在录音频丢弃(recorder 单实例,必须先清)
        if (freeDialogFsm.isRecording) {
            freeDialogFsm.abort()
            freeDialogRecording = false
            recorder.stop()?.delete()
            setNotice("FREE-DIALOG: 让位 PTT,在录音频已丢弃")
        }
        val s = session
        if (s == null) {
            setNotice("PTT 忽略:大脑未就绪(${initError ?: "未装配"})")
            beep(ToneGenerator.TONE_PROP_NACK)
            return
        }
        if (s.phase.value == ConversationPhase.SPEAKING) {
            pttIgnoredWhileSpeaking++
            // 拒绝原因上屏(2026-11-14 佩戴反馈:只靠提示音分不清是拒绝还是别的,
            // 字幕状态行直说)
            subtitlePanel?.setStatus("回复播放中(半双工),播完再按")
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
            subtitlePanel?.setStatus("正在聆听…")
            log("PTT: 开始录音(VOICE_COMMUNICATION)")
        } catch (t: IllegalStateException) {
            setError("录音启动失败: ${t.message}(查 RECORD_AUDIO 运行时权限)")
            subtitlePanel?.setStatus(null)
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
            subtitlePanel?.setStatus(null)
            beep(ToneGenerator.TONE_PROP_NACK)
            return
        }
        beep(ToneGenerator.TONE_PROP_ACK)
        subtitlePanel?.setStatus("识别中…")
        dispatchRecordedFile(file, "PTT", nackBeepOnEmpty = true)
    }

    /**
     * 已停录的音频文件 → 云端 ASR → [AvatarSession.send](PTT 与免按说话档共用
     * 一条识别链;[source] 只进日志/提示文案)。文件在 finally 里删除,不留
     * cacheDir 垃圾。`nackBeepOnEmpty` 仅 PTT 用(免按说话档全程不出提示音,
     * 防止提示音被下一轮收音当成语音)。
     */
    private fun dispatchRecordedFile(file: File, source: String, nackBeepOnEmpty: Boolean = false) {
        val s = session
        if (s == null) {
            file.delete()
            return
        }
        pttRecognizing = true
        asrRequests++
        // 旧回调代次闸:捕获发起时的代次与会话引用,落 send 前校验([staleCallback])
        val gen = applyStatusMachine.state.value.generation
        scope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    val bytes = file.readBytes()
                    val (adapter, config) = buildAsr()
                    adapter.transcribe(bytes, mimeForFileName(file.name), config).trim()
                }
                asrSuccesses++
                log("$source: ASR -> \"$text\"")
                if (text.isEmpty()) {
                    setNotice("$source: 没听清(识别为空)")
                    subtitlePanel?.setStatus(null)
                    if (nackBeepOnEmpty) beep(ToneGenerator.TONE_PROP_NACK)
                } else {
                    if (staleCallback(gen, s, source)) return@launch
                    setNotice(null)
                    // 字幕面板:用户侧文本上屏(TTS 句经事件流自动跟屏)
                    subtitlePanel?.onUserUtterance(text)
                    subtitlePanel?.setStatus("思考中…")
                    s.send(text)
                }
            } catch (t: Throwable) {
                asrFailures++
                setError("$source ASR 失败: ${t.message}")
                subtitlePanel?.onSystem("识别失败")
                subtitlePanel?.setStatus(null)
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
        // 旧回调代次闸(同步调用点,代次即取即校验;[staleCallback])
        val gen = applyStatusMachine.state.value.generation
        if (staleCallback(gen, s, "send_chat")) return
        sendChats++
        log("XR_CMD: send_chat \"$text\"")
        subtitlePanel?.onUserUtterance(text)
        subtitlePanel?.setStatus("思考中…")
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
        val gen = applyStatusMachine.state.value.generation
        scope.launch {
            try {
                // 旧回调代次闸:应用在途/代次已换/引用已换都拒写([staleCallback])
                if (staleCallback(gen, s, "speak")) return@launch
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
        stopSpatialPoseFeed()
        // 字幕面板半场:先停 Canvas 写(quiesce 同步,spec STOPPING 前停写),再拆
        // 装配缝;C++ 半场(surface swapchain 销毁)由 OpenXrHost.runLoop finally
        // 的 nativeSubtitleShutdown 承担(先于 nativeStop)
        subtitlePanel?.release()
        subtitlePanel = null
        OpenXrHost.subtitleListener = null
        // 免按说话档:停轮询 + 复位 FSM + 丢弃在录音(recorder.cancel 内部 stop+删)
        stopFreeDialogLoop()
        freeDialogFsm.abort()
        freeDialogRecording = false
        recorder.cancel()
        pttRecording = false
        pttRecognizing = false
        // 事件 collector 一并撤(重建路径在 rebuildSession 里撤,这里是全生命周期关闭)
        eventsJob?.cancel()
        eventsJob = null
        try {
            session?.close()
        } catch (t: Throwable) {
            Log.e("AvatarXR", "BRAIN: session.close 异常", t)
        }
        session = null
        // 手动表情簿记随会话关闭清零(阶段4 评审修复,通知缝见 [onSessionReplaced];
        // 全生命周期关闭,面板随 Activity 拆除,刷新缝 no-op 安全)
        onSessionReplaced?.invoke()
        // 会话级协程随生命周期 Job 撤(与 rebuildSession 步②同款;onDestroy 撤
        // mainScope 亦级联到此,这里显式收口)
        sessionJob?.cancel()
        sessionJob = null
    }

    // ── 事件观测(state/log 可观察面)────────────────────────────────────────

    private fun onEvent(event: AvatarEvent) {
        when (event) {
            is AvatarEvent.TurnFailed -> {
                setError("TurnFailed: ${event.error.message}")
                // 字幕面板:失败可见(消息截 80 字防面板溢出;详情在 lastError)
                subtitlePanel?.onSystem("本轮失败: ${event.error.message}".take(80))
                subtitlePanel?.setStatus(null)
            }
            is AvatarEvent.SentenceStarted -> {
                lastReplyPreview = (lastReplyPreview + " " + event.text)
                    .trim()
                    .take(MAX_REPLY_PREVIEW)
                log("TTS 链路: 句 #${event.sequence} 开始播放 \"${event.text.take(24)}\"")
                // 字幕面板:TTS 句上屏(TTS 与文本同步的挂点;开场白 speak 亦走此事件)
                subtitlePanel?.onAssistantSentence(event.text)
                subtitlePanel?.setStatus(null)
            }
            is AvatarEvent.SentenceFailed -> {
                setError("TTS 句 #${event.sequence} 失败: ${event.message}")
                // 字幕面板:播放失败可见(「听不到回复」时面板有文字反馈)
                subtitlePanel?.onSystem("语音播放失败(句 #${event.sequence})")
            }
            is AvatarEvent.TurnCompleted ->
                log("TTS 链路: 回合完成 interrupted=${event.interrupted}")
            is AvatarEvent.PlaybackInterrupted -> log("TTS 链路: 播放被打断")
            // AI 情绪观测(阶段4 分片1;观测标记正本形态):EmotionChanged 实际在
            // 句子开播时刻由 AvatarSession onPlaybackStarted→applyEmotionCues 发射
            // (AvatarSession.kt:584-592),与手动表情(XrMotionControl 补位日志,
            // 引擎手动链不 emit 事件)仲裁不互相覆盖——本行只观测,不写会话态
            is AvatarEvent.EmotionChanged -> log(
                "EMOTION: ai cue=${event.cue.name} " +
                    "w=${"%.2f".format(event.cue.intensity)}(句子开播时刻应用)")
            // LLM 动作观测(<act:> 目录注入后随目录起播;S5 接 actionCatalogProvider)
            is AvatarEvent.ActionStarted ->
                log("MOTION-ACT: tag=${event.tag} label=${event.label}")
            // 词表外可见(阶段4 分片1;词表外/校验拒绝此前落 else Unit 不可见):
            // UnknownTag = 模型自造名字(常态,AvatarSession.kt:1322 注释),
            // TagRejected = 校验/执行拒绝(冒烟等价判定只认 RESOURCE_LOAD_FAILED,
            // 不认 UNKNOWN_NAME)
            is AvatarEvent.TagRejected -> Log.w(
                "AvatarXR",
                "TAG-REJECT: kind=${event.kind} raw=${event.raw} " +
                    "reason=${event.reason}(校验拒绝,未进语音)")
            is AvatarEvent.UnknownTag -> Log.w(
                "AvatarXR",
                "TAG-UNKNOWN: kind=${event.kind} raw=${event.raw}(词表外,未进语音)")
            else -> Unit
        }
        pushEvent(
            when (event) {
                is AvatarEvent.TurnFailed -> "TurnFailed: ${event.error.message}"
                is AvatarEvent.SentenceStarted -> "#${event.sequence} \"${event.text.take(20)}\""
                is AvatarEvent.TurnCompleted -> "TurnCompleted(interrupted=${event.interrupted})"
                is AvatarEvent.EmotionChanged -> "EMOTION(ai) ${event.cue.name}"
                is AvatarEvent.ActionStarted -> "MOTION-ACT ${event.tag}"
                is AvatarEvent.TagRejected -> "TAG-REJECT ${event.kind}:${event.raw.take(16)}"
                is AvatarEvent.UnknownTag -> "TAG-UNKNOWN ${event.kind}:${event.raw.take(16)}"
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
        // 计划 §2 会话差距注入的可见性(memory 链路=memoryCoordinator,纯 TTS 会话
        // llm=null 时为 off;relationship=tracker,随会话装配常在)。history 的
        // session=活上下文 id(身份轮换后即见新 id,分片6 验收数据源)
        appendLine("stores: history=Room(session=${currentContextId()}) " +
            "memory=${if (s?.memoryCoordinator != null) "on" else "off(纯 TTS 会话无检索链)"} " +
            "relationship=${if (s?.relationship != null) "on" else "off"}")
        // 卡/人物重放可见性(分片1):activeCard=当前激活卡(无=未激活),cards=卡
        // 库张数,contextId=当前上下文 id(与 stores 行 history 同源,轮换/切换即见)
        appendLine("card: " + (companionHost?.let { c ->
            "activeCard=${c.selectCharacter.activeFileValue ?: "无"} " +
                "cards=${c.cards.cards.size} contextId=${c.contexts.contextId}"
        } ?: "companion 未接线"))
        // 人物切换事务行(分片3):tx 机 phase/gen/target=目标卡(装载段附目标模型);
        // 与 apply 行(共享状态机)同看——事务 PREPARING 段 = apply SAVED + tx preparing
        appendLine("tx: " + (companionHost?.describeCharTx() ?: "companion 未接线"))
        // 世界书行(分片5):总开关/生效书(卡绑定>全局,经书库存留校验)/绑定上下文/
        // 库册数;书操作热应用与会话重建重放(SelectCharacter.onSessionAvailable)
        // 都以库 prefs+filesDir 为正本,本行观察库态与生效态
        appendLine("lore: " + (companionHost?.describeLore() ?: "companion 未接线"))
        // 拟人感行(阶段4 分片1):motion_* 七键当前取值(热应用+会话(重)建重放
        // 的正本态;companionHost.describeLiveness → XrLivenessLine 文案正本)
        appendLine(companionHost?.describeLiveness() ?: "liveness: companion 未接线")
        // 动作/表情行(阶段4 分片1 留缝,S5 接 XrMotionControl.describe;
        // 缝未装配或无内容 = 占位「(未装配)」)
        appendLine("motion: " + (describeMotionFace?.invoke() ?: "(未装配)"))
        val applySt = applyStatusMachine.state.value
        appendLine("apply: phase=${applySt.phase} gen=${applySt.generation}" +
            (applySt.contextId?.let { " contextId=$it" } ?: "") +
            (applySt.reason?.let { " reason=$it" } ?: ""))
        appendLine("ptt: recording=$pttRecording recognizing=$pttRecognizing " +
            "presses=$pttPresses ignoredWhileSpeaking=$pttIgnoredWhileSpeaking " +
            "asr(req/succ/fail)=$asrRequests/$asrSuccesses/$asrFailures")
        appendLine(
            "freeDialog: " + if (!XR_FREE_DIALOG) {
                "off(XR_FREE_DIALOG=false,仅 PTT)"
            } else {
                "on ${freeDialogFsm.describe()} rec=$freeDialogRecording"
            }
        )
        appendLine("anchors: ${anchorBook.size}/${XrAnchorBook.MAX_ANCHORS} 个" +
            "(XR_CMD anchor list 看明细;进 move_to 枚举)")
        appendLine("cmds: send_chat=$sendChats speak=$speakCalls")
        appendLine(
            "spatial: " + if (spatialQueue == null) {
                "off(单声道)"
            } else {
                "on pose=" + (spatialQueue?.spatialPose?.let {
                    "az=%.0f° d=%.2fm".format(it.azimuthDegrees, it.distanceMeters)
                } ?: "未喂(等渲染挂载)")
            }
        )
        appendLine("lastReply: ${lastReplyPreview.ifBlank { "无" }}")
        appendLine(
            "subtitle: " + (subtitlePanel?.describe()
                ?: "off(XR_SUBTITLE_PANEL=${XRFeatureFlags.XR_SUBTITLE_PANEL} 或未装配)"))
        appendLine("events: ${eventLog.joinToString(" | ").ifBlank { "无" }}")
    }

    companion object {
        /** 开场白(照抄 SimpleDemoActivity:行内标签 <emo:joy> 被解释成笑容)。 */
        const val GREETING = "<emo:joy>你好呀！我是用几行代码接进来的虚拟人，很高兴见到你。"

        /**
         * 免按说话档(批次二 P2「自由对话 + 半双工」,docs/xr-openxr-feasibility.md
         * §6 P2 + §10 风险 13;§5 原文「自由对话放 P2:头显扬声器离麦克风很近,
         * 回声风险高」)。true = PTT 之外自动开麦:[XrFreeDialogFsm] 按「静默
         * 防抖开麦 → 语音确认 → 句尾静默收口送 ASR」循环;**SPEAKING 期间强制
         * 暂停收音**(半双工兜底),恢复带防抖;PTT 按下即抢麦。2026-11-14 起
         * 默认 **true**(佩戴反馈「功能看不出」后打开;阈值仍是桌面推定值,
         * 误触发/回声时改 XrFreeDialogFsm.Config 或翻回 false)。
         *
         * ⚠按 XRFeatureFlags 模式落常量;XRFeatureFlags.kt 不在本波文件独占
         * 清单内,搬运归移交 followUps(行为不变,只挪位置)。
         */
        const val XR_FREE_DIALOG: Boolean = true

        /** move_to 伪锚点名(§5「过来」语义:用户面前约 1 m 保持社交距离)。 */
        const val PSEUDO_ANCHOR_USER = "user"

        /**
         * 回退上下文 id("xr_default"):companion 未接线时 [currentContextId]
         * 用它,也是 [XrCompanionHost] init 写入 ai_context_id 的种子值(保既有
         * 设备 Room 历史连续)。companion 接线后活值取 contexts.contextId
         * (身份轮换即换新 id、新 store 实例),重建/切换的冲刷/停止顺序按
         * ContextHandover 契约(flush → close → build)在 [rebuildSession] 执行。
         */
        const val SESSION_ID = "xr_default"

        private const val EVENT_LOG_SIZE = 8
        private const val MAX_REPLY_PREVIEW = 120

        /**
         * 空间音频方位喂送周期。播放块 = 4096 帧(@16k = 256ms,块内声像恒定),
         * 本周期 5× 超前采样,head 转动在块粒度内即时反映。
         */
        private const val SPATIAL_TICK_INTERVAL_MS = 50L

        /** 免按说话开麦失败退避基数(30s × 连续失败次数,线性递增)。 */
        private const val FREE_DIALOG_RETRY_BASE_MS = 30_000L

        /** 免按说话开麦失败退避上限(10min;权限被拒/麦长期占用不再刷屏)。 */
        private const val FREE_DIALOG_RETRY_MAX_MS = 600_000L

        // 距离换算的眼高假设已收口到 corelib 出口(XrAvatarMount.
        // defaultEyeHeightMeters,唯一事实源 = XrHeadCameraPoseSource.
        // DEFAULT_EYE_HEIGHT_METERS);此处不再保留手抄副本。
    }
}

/**
 * 保存链 pre-apply 快照([XrCompanionHost.apply] 入口捕获,穿透 apply→rebuild;
 * 失败臂恢复源):AI 配置([prefs],rebuild 回指的装配源)+ 上下文身份
 * ([contextId]/[identitySig])——轮换在 UpdateAiSettings.apply 内已即时落盘,
 * 失败臂经 XrCompanionHost.restoreContextIdentity 一并还原;同一次保存写动的
 * AI 配置 + 上下文身份三组键只还原 AI 配置组的话,恢复会话落新空上下文、重试
 * 还会因签名失配再轮换一次。
 */
data class XrPreApplySnapshot(
    /** 保存前的 AI 配置(XrAiPrefs.load 现读 SP;失败臂重建用它)。 */
    val prefs: XrAiPrefs,
    /** 保存前的上下文 id(失败臂还原 ai_context_id 用)。 */
    val contextId: String,
    /** 保存前的身份签名(失败臂还原 ai_context_llm_sig 用;采纳前理论 null)。 */
    val identitySig: String?,
)

/**
 * [XrBrainHost.rebuildSession] 的结果(apply 链内部分发用;用户可见状态在
 * [XrApplyStatus]/[XrBrainHost.applyStatus]):APPLIED=新配置已生效;
 * RESTORED_TO_PREVIOUS=新配置失败,已按保存前快照恢复(§6.1「明确恢复旧配置」;
 * 上下文身份已在 rebuild 内还原,调用方把 SP 的 AI 配置键回写保存前值);
 * FAILED_NO_SESSION=恢复也失败,会话已停止(可再按保存重试)。
 */
enum class XrRebuildOutcome { APPLIED, RESTORED_TO_PREVIOUS, FAILED_NO_SESSION }

/**
 * 重建动机(评审#10 kind 化:[rebuildSession] 的失败文案与 APPLIED 日志随
 * kind,不再硬编码 AI 配置语境——上下文切换/人物切换共用同一重建链,「新配置
 * 装配失败」「再按保存可重试」的措辞只对保存链成立)。
 */
enum class XrRebuildKind(private val label: String) {

    /** AI 配置保存链(阶段2 既有路径;文案保持阶段2 原措辞,冒烟证据可比对)。 */
    AI_CONFIG("AI 配置"),

    /** 上下文切换/新建/删除(分片1 ctx 操作;失败臂还原原上下文)。 */
    CONTEXT_SWITCH("上下文切换"),

    /** 人物卡激活/切换(分片3 tx 独占消费;本分片仅定义正本)。 */
    CHARACTER_SWITCH("人物切换"),
    ;

    /** APPLIED 日志/重建中日志的主体名(AI 配置链保持「新配置」原措辞)。 */
    fun appliedLabel(): String = if (this == AI_CONFIG) "新配置" else label

    /** build 第一次失败的错误行(setError 上屏)。 */
    fun rebuildFailBrief(reason: String): String = when (this) {
        AI_CONFIG -> "新配置重建失败: $reason"
        else -> "${label}重建失败: $reason"
    }

    /** 恢复成功后的 FAILED 文案(重试方式随 kind)。 */
    fun rebuildFailRestored(reason: String): String = when (this) {
        AI_CONFIG -> "新配置装配失败: $reason;已恢复保存前配置,再按保存可重试"
        CONTEXT_SWITCH -> "上下文切换重建失败: $reason;已还原原上下文,重新切换可重试"
        CHARACTER_SWITCH -> "人物切换重建失败: $reason;已恢复原人物与配置,重新切换人物可重试"
    }

    /** 恢复也失败(会话已停止)的 FAILED 文案。 */
    fun rebuildFailDouble(reason: String, second: String): String = when (this) {
        AI_CONFIG ->
            "新配置装配失败: $reason;按保存前配置恢复也失败: $second(会话已停止,再按保存可重试)"
        else ->
            "${label}重建失败: $reason;恢复也失败: $second(会话已停止,稍后重试)"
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
 * **加载窗口闸**(分片2,评审#3「桥窗口闸」;[pauseForLoad]/[resumeAfterLoad]
 * 由 XrAvatarPipeline 在模型切换窗口开/关):窗口内全部委托方法走上面既有的
 * 「未接线安全空档」语义——FaceDriver tick(Choreographer,主线程)照常跑,但
 * 对 mount 的每一触碰都落空档(setExpression/getAvailableExpressions/startWalk/
 * getWalkState…),不触碰加载线程独占的 SoulLink/Filament 状态
 * (XrAvatarMount.loadAvatarFromAssetsAsync 线程边界合同);resume 后由
 * XrBrainHost.onModelReloaded() startFaceDriving 重捕新模型表情词表
 * (FaceDriver.start 对已运行实例只 refreshExpressions,计划 §6.2 第3步)。
 *
 * 线程:attach 与全部 override 只在主线程(会话 scope 与 FaceDriver tick 都在
 * 主线程,契约 A 同线程纪律)。闸位 [inLoadWindow] @Volatile(窗口开/关都在
 * 主线程写,读侧同线程,volatile 仅作跨 Handler 可见性兜底)。
 */
private class XrMountActorBridge(
    private val scope: CoroutineScope,
    private val log: (String) -> Unit,
) : AvatarActor {

    /** 当前接线 mount(null=渲染面未就绪,全部走安全空档)。 */
    @Volatile
    var attachedMount: XrAvatarMount? = null
        private set

    /**
     * 模型加载窗口闸(true = 窗口内,全部委托方法落「未接线安全空档」;
     * XrAvatarPipeline.openLoadWindow/closeLoadWindow 开关)。观测面
     * [XrBrainHost.avatarBridgeInLoadWindow] 供 feedSpatialPose 同期收口
     * (它读 attachedMount 直通,不经 override)。
     */
    @Volatile
    var inLoadWindow: Boolean = false
        private set

    /** 开窗(pipeline 在发起后台加载前调;此后 FaceDriver/actor 消费面全部空档)。 */
    fun pauseForLoad() {
        inLoadWindow = true
        log("BRAIN: actor 桥加载窗口开启(FaceDriver/actor 消费面落空档)")
    }

    /** 关窗(pipeline 装配收尾调;词表重捕由 onModelReloaded 另行触发)。 */
    fun resumeAfterLoad() {
        inLoadWindow = false
        log("BRAIN: actor 桥加载窗口关闭(消费面复接)")
    }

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

    // ── 委托面(加载窗口闸:窗口内一律落「未接线安全空档」,见类 KDoc;
    //    空档语义与 attachedMount=null 完全同款,不区分两种来源)────────────────

    override fun setExpression(name: String, weight: Float) {
        if (inLoadWindow) return
        attachedMount?.setExpression(name, weight)
    }

    override fun clearAllExpressions() {
        if (inLoadWindow) return
        attachedMount?.clearAllExpressions()
    }

    /** 窗口内回空 = 词表门全开(FaceDriver 对模型重载期不再向旧骨架投表情)。 */
    override fun getAvailableExpressions(): List<String> =
        if (inLoadWindow) emptyList()
        else attachedMount?.getAvailableExpressions() ?: emptyList()

    override fun setExpressionTransitionDuration(durationMs: Long) {
        if (inLoadWindow) return
        attachedMount?.setExpressionTransitionDuration(durationMs)
    }

    override fun loadVrmaAnimation(assetPath: String): Boolean =
        !inLoadWindow && (attachedMount?.loadVrmaAnimation(assetPath) ?: false)

    override fun loadVrmaAnimationFromFile(path: String): Boolean =
        !inLoadWindow && (attachedMount?.loadVrmaAnimationFromFile(path) ?: false)

    override fun playVrmaAnimation(loop: Boolean, speed: Float, fadeSeconds: Float) {
        if (inLoadWindow) return
        attachedMount?.playVrmaAnimation(loop, speed, fadeSeconds)
    }

    override fun stopVrmaAnimation(fadeSeconds: Float) {
        if (inLoadWindow) return
        attachedMount?.stopVrmaAnimation(fadeSeconds)
    }

    override fun setVrmaIdleAnimation(assetPath: String): Boolean =
        !inLoadWindow && (attachedMount?.setVrmaIdleAnimation(assetPath) ?: false)

    override fun setVrmaIdleAnimationFromFile(path: String): Boolean =
        !inLoadWindow && (attachedMount?.setVrmaIdleAnimationFromFile(path) ?: false)

    override fun clearVrmaIdleAnimation() {
        if (inLoadWindow) return
        attachedMount?.clearVrmaIdleAnimation()
    }

    override fun setLookAtTarget(x: Float, y: Float, z: Float) {
        if (inLoadWindow) return
        attachedMount?.setLookAtTarget(x, y, z)
    }

    override fun clearLookAtTarget() {
        if (inLoadWindow) return
        attachedMount?.clearLookAtTarget()
    }

    /** 窗口内回 null = 注视保持(GazeMode.CAMERA 无数据源不写视线)。 */
    override fun getCameraLookAt(): Triple<FloatArray, FloatArray, FloatArray>? =
        if (inLoadWindow) null else attachedMount?.cameraLookAt()

    override fun setBreathEnabled(enabled: Boolean) {
        if (inLoadWindow) return
        attachedMount?.setBreathEnabled(enabled)
    }

    override fun setBreathAmplitudeScale(scale: Float) {
        if (inLoadWindow) return
        attachedMount?.setBreathAmplitudeScale(scale)
    }

    override fun setBreathRateBpm(bpm: Float) {
        if (inLoadWindow) return
        attachedMount?.setBreathRateBpm(bpm)
    }

    override fun setBreathSpeaking(speaking: Boolean) {
        if (inLoadWindow) return
        attachedMount?.setBreathSpeaking(speaking)
    }

    override fun startWalk(targetX: Float, targetZ: Float, speed: Float): WalkStartResult =
        if (inLoadWindow) WalkStartResult.NO_RENDERER
        else attachedMount?.startWalk(targetX, targetZ, speed) ?: WalkStartResult.NO_RENDERER

    override fun stopWalk() {
        if (inLoadWindow) return
        attachedMount?.stopWalk()
    }

    override fun turnTo(targetX: Float, targetZ: Float): Boolean =
        !inLoadWindow && (attachedMount?.turnTo(targetX, targetZ) ?: false)

    override fun getWalkState(): WalkSnapshot? =
        if (inLoadWindow) null else attachedMount?.getWalkState()

    override fun getActiveCameraShot(): CameraShot? =
        if (inLoadWindow) null else attachedMount?.getActiveCameraShot()

    override fun setCameraShot(shot: CameraShot) {
        if (inLoadWindow) return
        attachedMount?.setCameraShot(shot)
    }
}
