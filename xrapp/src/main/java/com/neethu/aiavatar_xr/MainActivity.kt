package com.neethu.aiavatar_xr

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.widget.TextView
import com.google.android.filament.Engine
import com.google.android.filament.utils.Utils
import com.neethu.avatarcompanion.ai.AiChatPrefs
import com.neethu.avatarcompanion.liveness.MotionSettings
import com.neethu.avatarxr.OpenXrHost
import com.neethu.avatarxr.XrDepthLayerConfig
import com.neethu.corelib.AmbientOcclusionQuality
import com.neethu.corelib.AvatarConfig
import com.neethu.corelib.AvatarRenderSettings
import com.neethu.corelib.xr.XrAvatarMount
import com.neethu.corelib.xr.XrStereoRenderer
import com.neethu.corelib.xr.XrWorldMapping
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * XR 宿主(docs/xr-openxr-feasibility.md §4.4):S0.3 渲染装配 + 大脑接线 +
 * PTT/指地走交互 + XR_CMD 调试通道。
 *
 * - 渲染链路(C1/C2/等身/透明背景/两段式帧管线)与 S0.3 相同,帧面拆到
 *   [XrFrameSink];
 * - 大脑(任务 1):[XrBrainHost] 主线程装配期接 [com.neethu.orchestrator.session.AvatarSession]
 *   (ASR 云端/TTS/LLM,Key 从 demo_settings 读),模型就绪后说开场白;失败全部
 *   可观察(log + XR_CMD state),不静默黑屏;
 * - 手柄(任务 2/3,契约 B):[XrInteraction] 消费 OpenXrHost.inputListener
 *   (XR 线程回调,切主线程)——右手主键 PTT,右手握把+扳机指地走
 *   ([XrAvatarMount.walkToStage]),左手握把+扳机重新放置([XrAvatarMount.reanchorToHead]);
 * - 调试(任务 4):[XrCommands] 广播命令表(am start 会闪断沉浸会话,一律走广播);
 * - 开关(任务 5):[XRFeatureFlags]。
 */
class MainActivity : Activity() {

    private var host: OpenXrHost? = null
    private var stereoRenderer: XrStereoRenderer? = null
    private var mount: XrAvatarMount? = null
    private var engine: Engine? = null
    private var statusView: TextView? = null
    private var mapping: XrWorldMapping? = null

    // ── 模型切换执行体(分片2;assembleScene 末尾装配,load_model 切换链)────────
    private var modelPipeline: XrAvatarPipeline? = null

    // ── 阶段4 S5:动作/表情控制面(S3 XrMotionControl 的缝消费方)──────────────
    // onCreate 装配、先于 brain.start()(actionCatalogProvider 在 buildSession
    // 主线程同步取值注入 session.actionCatalog,晚装配会让首个会话拿空目录);
    // panel motion/expr 冒烟分派、UiPanel 动作表情页缝、挥手 one-shot 都消费本对象。
    private var motionControl: XrMotionControl? = null

    /**
     * 初始装配加载窗口旗(评审修复:XR_BACKGROUND_LOAD=true 时模型加载走
     * loadAvatarFromAssetsAsync,modelPipeline 要到加载回调内的 assembleScene
     * 末尾才装配——窗口内 [modelSwitchBusy] 若只读 pipeline 会恒 null,XR_CMD
     * 的 MOUNT_GATE_CMDS 与交互手势闸全部放行,play_anim/挥手等 setIdleAnimation
     * 调用会触碰加载期未就绪的 SoulLink 动画状态)。发起加载前置位,回调到达
     * (加载段收口)即清;发起被拒的同臂也清。2026-11-15 起 loadAvatarFromAssets
     * Async 为门控+主线程排队执行(Filament 1.68.3 线程契约禁背景 GL,见
     * XrAvatarMount KDoc),窗口内主线程被 GL 段占用、闸拒绝语义不变。
     * 主线程读写(XrInteraction 回调 main.post、广播 onReceive、回调经 mainHandler),
     * volatile 仅作标记冗余。切换链窗口(modelPipeline 装配后)不经过此旗,闸源
     * 仍是 pipeline.busyReason。
     */
    @Volatile private var initialLoadWindow = false

    /** FRAME-PROBE 采样帧数(assembleScene 从 intent 读;sink 工厂闭包消费)。 */
    private var frameProbeFrames = 0

    // ── 大脑/交互/命令(任务 1-4)─────────────────────────────────────────────
    private var brainHost: XrBrainHost? = null

    /** companion 用例装配(分片4:保存生效链入口 XrCompanionHost.apply 的持有方;
     *  分片3:人物切换事务执行体与模型装载缝 XrCompanionHost.modelSwitchSeam 的持有方)。 */
    private var companionHost: XrCompanionHost? = null

    private var interaction: XrInteraction? = null
    private var commands: XrCommands? = null

    // ── 阶段0 UI 面板 POC(§5.1;XRFeatureFlags.XR_UI_PANEL 总闸)──────────────
    private var uiPanel: UiPanel? = null

    /** 文件选择器可达性探针(阶段2 首日补测;XR_CMD panel probe 触发)。 */
    private var pickerProbe: XrFilePickerProbe? = null

    /** SAF 文档导入器(分片4,评审#7 双码 4002=卡/4003=书;人物页发起,回传交 host 导入缝)。 */
    private var documentImporter: XrDocumentImporter? = null

    /** 会话/ASR 协程域(主线程;onDestroy 取消)。 */
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 诊断旋钮:不透明投影层(验证 Pico ATW 是否跳过 alpha 层)。 */
    private var opaqueLayer = false
    private var xrCmdReceiver: BroadcastReceiver? = null

    // ── 风险 #8 探针:沉浸会话下的 Choreographer 心跳(机制级,与 FaceDriver 同款)──
    private var choreoFrames = 0
    private val choreoProbe = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            choreoFrames++
            Choreographer.getInstance().postFrameCallback(this)
        }
    }
    private val statusTicker = object : Runnable {
        override fun run() {
            val m = mount
            refreshFloorSnapshot()
            Log.i(TAG, "STATUS: idlePlaying=" + (m?.idlePlaying) +
                " choreoFrames(5s)=" + choreoFrames +
                " brainPhase=" + (brainHost?.session?.phase?.value ?: "N/A") +
                " walking=" + (m?.isWalking() ?: "N/A"))
            choreoFrames = 0
            handler.postDelayed(this, STATUS_PERIOD_MS)
        }
    }
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i("AvatarXR", "MainActivity onCreate")
        // 黑底 + 状态行:沉浸会话下不可见,仅当 2D 兜底(会话起不来时能看清)
        val tv = TextView(this).apply {
            text = "AIAvatarXR s1\n大脑装配中…状态见 logcat tag=AvatarXR"
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF000000.toInt())
            setTextColor(0xFFFFFFFF.toInt())
        }
        setContentView(tv)
        statusView = tv
        window.decorView.keepScreenOn = true

        // filament-android/gltfio 原生库(必须先于 Engine/AssetLoader)
        Utils.init()

        // 风险 #8:主线程 Choreographer 心跳计数贯穿全生命周期(含沉浸会话)
        Choreographer.getInstance().postFrameCallback(choreoProbe)
        handler.postDelayed(statusTicker, STATUS_PERIOD_MS)

        // ── 任务 1:大脑装配(主线程装配期;失败可观察,不静默)────────────────
        val brain = XrBrainHost(applicationContext, mainScope) { line -> Log.i(TAG, line) }
        brainHost = brain
        // companion 用例装配(分片4;init 两步:种 ai_context_id + adoptInitialIdentity
        // 采纳初始身份):先于 brain.start(),会话首建即取活 contextId;其 apply
        // 随后经 setupUiPanel 接进设置页「保存并生效」按钮
        companionHost = XrCompanionHost(applicationContext, brain, mainScope) { line ->
            Log.i(TAG, line)
        }
        // ── 阶段4 S5:动作/表情控制面装配(XrMotionControl)────────────────────
        // 装配点先于 brain.start():actionCatalogProvider 在 buildSession(主线程
        // 同步段)取值注入 session.actionCatalog,晚装配 = 首个会话拿空目录(LLM
        // 动作整段失效);面板面缝(motionLoadRows/exprList/personaLoad/…)在
        // setupUiPanel 同期传入本对象。全部闭包主线程被调(引擎调用收口主线程,
        // Filament 1.68.3 线程契约);mount 在装配期尚为 null 属预期(λ 现读)。
        val motion = XrMotionControl(
            exists = ::vrmaAssetExists,
            listAnimations = ::listVrmaAssets,
            mount = { mount },
            // 手动表情仲裁唯一入口(FaceDriver.applyManualExpression/clear;
            // EmotionBlender HOLD_NO_RESET):AI 情绪谁后到谁覆盖,仲裁核心零改动。
            // 返回 Boolean=会话就绪事实(评审修复:expr 族就绪拒绝臂):faceDriver
            // 空(会话未装配/重建双失败)或应用在途(applyStatus busy=SAVED/APPLYING
            // ——重建 handOver 窗口内 session 字段仍指已 close 的旧会话,写入随旧
            // 会话销毁)一律 false,执行侧如实拒绝,不落「接受但不生效」假象
            faceApply = { name, w ->
                val fd = brainHost?.session?.faceDriver
                if (fd == null || brainHost?.applyStatus?.value?.busy == true) {
                    false
                } else {
                    fd.applyManualExpression(name, w)
                    true
                }
            },
            faceClear = {
                val fd = brainHost?.session?.faceDriver
                if (fd == null || brainHost?.applyStatus?.value?.busy == true) {
                    false
                } else {
                    fd.clearManualExpression()
                    true
                }
            },
            // 词表缝分位:faceList=模型 morph 词表(faceList 徽标判定基准),
            // faceEmotions=已知情绪词表(徽标分来源+独有名垫后),并集由
            // XrMotionControl.expressionNames 合并(接 FaceDriver.kt:77/80)
            faceList = {
                brainHost?.session?.faceDriver?.availableExpressions?.toList() ?: emptyList()
            },
            faceEmotions = {
                brainHost?.session?.faceDriver?.knownEmotionNames ?: emptySet()
            },
            busyGate = ::modelSwitchBusy,
            defaultIdleAsset = IDLE_ASSET,
            loadIdle = ::loadIdleAsset,
            saveIdle = ::saveIdleAsset,
            log = { line -> Log.i(TAG, line) },
        )
        motionControl = motion
        // 会话重建/失效通知缝(评审修复:手动表情簿记跨会话清理):手动 hold 是
        // FaceDriver 会话态,随旧会话销毁而新会话回中性——重建成功/重建双失败/
        // 关闭时清 XrMotionControl 簿记并刷动作表情页(在页时),防「表情:」行
        // 与 XR-STATE face 行复显过期簿记(仍宣称「保持至替换/清除」中)
        brain.onSessionReplaced = {
            motion.onSessionReplaced()
            uiPanel?.onMotionOpCompleted()
        }
        // LLM <act:> 动作目录缝(S4 留缝,buildSession 注入 session.actionCatalog,
        // setter 即接 GestureDriver):XR 打包 animations 全集生成目录,tag 转换
        // 正本在 XrMotionControl.buildCatalog(与手机 sanitizeActionTag 同规则)
        brain.actionCatalogProvider = { motion.buildCatalog(listVrmaAssets()) }
        // XR-STATE motion 行描述缝(S4 留缝):describe 正本自带「motion: 」前缀
        // (echo/日志双面正本),宿主缝内剥前缀——describeState 行首已带同款前缀
        // (跨片拼合注:XrBrainHost.kt describeState 段 appendLine("motion: " + …))
        brain.describeMotionFace = { motion.describe().removePrefix("motion: ") }
        brain.start()
        requestMicPermissionIfNeeded()

        // ── 任务 3:交互层(契约 B 事件消费;回调全在主线程执行)──────────────────
        val inter = XrInteraction(
            log = { line -> Log.i(TAG, line) },
            onPttPress = { brain.onPttPressed() },
            onPttRelease = { brain.onPttReleased() },
            onReanchor = {
                // 分片2:模型加载窗口内拒绝(重锚传送触碰加载线程独占的根变换)
                modelSwitchBusy()?.let {
                    Log.w(TAG, "重新放置: $it")
                    brainHost?.notice("重新放置: $it")
                } ?: run {
                    mount?.reanchorToHead()
                    refreshFloorSnapshot()
                }
            },
            onPointGround = { x, z -> walkViaContract(x, z) },
            onNotice = { msg -> brain.notice(msg) },
            // P2 挥手回应:阶段4 S5 起 one-shot 链路(此前 setIdleAnimationFromAssets
            // 挂成 idle 循环会永久顶掉待机=既有缺陷)——播完引擎自行淡入待机,宿主
            // 不补恢复。闸在缝内(XrMotionControl.busyGate=modelSwitchBusy 同源缝,
            // S3 API ⑧):加载窗口/未佩戴/资产缺失由缝内如实回显 + MOTION: 观测行
            onWaveGreet = {
                Log.i(TAG, "WAVE: ${motion.playOneShotByAsset(XrInteraction.WAVE_ANIM_ASSET)}")
            },
        )
        interaction = inter

        // ── 任务 4:XR_CMD 命令层 ────────────────────────────────────────────────
        val cmds = XrCommands(
            appAssets = applicationContext.assets,
            log = { line -> Log.i(TAG, line) },
            brain = { brainHost },
            mount = { mount },
            mapping = { mapping },
            toggleOpaque = { toggleOpaqueLayer() },
            statusLine = { line -> statusView?.text = "AIAvatarXR\n$line" },
        )
        commands = cmds
        cmds.describeInteraction = { inter.describeState() }

        val eyeRenderScale = intent.getFloatExtra("render_scale", DEFAULT_EYE_RENDER_SCALE)
            .takeIf { it in 0.5f..1.5f } ?: DEFAULT_EYE_RENDER_SCALE
        host = OpenXrHost(this, object : OpenXrHost.Listener {
            override fun onLog(line: String) {
                Log.i(TAG, "host: $line")
            }

            override fun onReady(info: OpenXrHost.SessionInfo) {
                // 已在主线程(OpenXrHost 经 mainHandler 投递)
                try {
                    setupRenderer(info)
                } catch (t: Throwable) {
                    Log.e(TAG, "渲染器初始化失败", t)
                    statusView?.text = "XR 渲染器初始化失败:\n${t.message}\n详见 logcat"
                }
            }

            override fun onFatal(error: String) {
                // 失败给明确原因再退出(docs §8:不要静默黑屏)
                Log.e(TAG, "FATAL: $error")
                runOnUiThread {
                    statusView?.text = "XR 启动失败:\n$error\n详见 logcat tag=AvatarXR"
                }
                // 不立即 finish():保留失败原因在屏幕上便于头显现场查看
            }
        })
        // 当前深度层只填远平面，没有逐像素深度，却会每帧清双眼纹理并等待 GPU。
        // 在会话启动前关掉这条占位路径；depth=1 可用于显式对照。
        val depthEnabled = intent.getIntExtra("depth", 0) == 1
        host?.setDepthLayerEnabled(XrDepthLayerConfig(enabled = depthEnabled))
        Log.i(TAG, "KNOBS: depthLayer=$depthEnabled (placeholder far depth)")
        host?.start(eyeRenderScale)
        // 任务 2/3 输入源(契约 B):事件在 XR 线程回调,XrInteraction 内部切主线程
        host?.inputListener = inter

        // 阶段0 UI 面板 POC(§5.1):可交互面板 + 射线→触摸桥 + 握把长按开关
        // (XR_UI_PANEL=false 时整组不装配,输入路径与无挂点逐位一致)
        if (XRFeatureFlags.XR_UI_PANEL) setupUiPanel(inter)

        // §4.4 XR_CMD 广播调试通道(am start 会闪断沉浸会话,一律走广播):
        //   adb shell am broadcast -a com.neethu.aiavatar_xr.XR_CMD --es cmd "state"
        xrCmdReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                cmds.execute(intent?.getStringExtra("cmd"))
            }
        }
        registerReceiver(xrCmdReceiver, IntentFilter(ACTION_XR_CMD))
    }

    /**
     * 渲染装配(主线程,与 S0.3 同链路):共享上下文引擎 → XrAvatarMount 创建
     * (本段保持同步,毫秒级)→ 模型加载装配按 [XRFeatureFlags.XR_BACKGROUND_LOAD]
     * 分流(分片2):true = [loadAndAssembleAsync](加载移出主线程,加载窗口 XR
     * 循环按 sink==null 既有路径交透视空帧,主线程不卡 1.2~10.2s);false =
     * [loadAndAssembleSync] 现行同步加载逐位不变(一键回退)。两条路径汇入
     * [assembleScene](回调用内按现装配序完成 idle/skybox/mapping/stereo/gait/
     * floor/frameSink/onModelReady,首帧行为对拍现状)。
     */
    private fun setupRenderer(info: OpenXrHost.SessionInfo) {
        // 诊断旋钮:engine=0 → Engine.create()（无共享上下文,隔离 C1 变量）
        val sharedEngine = intent.getIntExtra("engine", 1) == 1
        // §2.1 C1:引擎与 XR 线程 EGL 上下文同属一个共享组,swapchain 图像互通
        val eng = if (sharedEngine) {
            Engine.Builder()
                .sharedContext(info.eglContext)
                .build()
        } else {
            Engine.create()
        }
        engine = eng

        // S0 A/B 旋钮(intent extra):spring=0/1 弹簧骨, idle=0/1 VRMA idle+呼吸
        val springOn = intent.getIntExtra("spring", 1) == 1
        val idleOn = intent.getIntExtra("idle", 1) == 1
        val collidersOn = intent.getIntExtra("colliders", 1) == 1
        val subHz = intent.getFloatExtra("subhz", 45f)
        val ambientOcclusion = if (intent.getIntExtra("ao", 0) == 1) {
            AmbientOcclusionQuality.HIGH
        } else {
            AmbientOcclusionQuality.OFF
        }
        Log.i(TAG, ("KNOBS: spring=" + springOn + " idle=" + idleOn + " breath=" + idleOn +
            " colliders=" + collidersOn + " subhz=" + subHz + " sharedEngine=" + sharedEngine +
            " backgroundLoad=" + XRFeatureFlags.XR_BACKGROUND_LOAD + " ambientOcclusion=" + ambientOcclusion))
        val avatarMount = XrAvatarMount.create(
            applicationContext, eng, AvatarConfig(
                enableSpringBone = springOn,
                springSubstepTargetHz = subHz,
                springCollidersEnabled = collidersOn,
                // Filament still schedules the AO pass with post-processing disabled.
                renderSettings = AvatarRenderSettings(ambientOcclusion = ambientOcclusion),
            ),
            animationFrameStride = intent.getIntExtra("tick_stride", 1).coerceIn(1, 2).toLong(),
            // The current outline shader draws a second hull without expanding it.
            mtoonOutlinesEnabled = intent.getIntExtra("mtoon_outlines", 0) == 1,
        )
        mount = avatarMount
        // AvatarActor 晚绑定接线(大脑会话在 onCreate 已建,mount 此刻才存在;
        // FaceDriver 口型/对视、LocomotionDriver、WalkFinished 事件流随之激活)
        brainHost?.attachAvatarActor(avatarMount)

        if (XRFeatureFlags.XR_BACKGROUND_LOAD) {
            loadAndAssembleAsync(info, eng, avatarMount, idleOn)
        } else {
            loadAndAssembleSync(info, eng, avatarMount, idleOn)
        }
    }

    /**
     * 同步装配([XRFeatureFlags.XR_BACKGROUND_LOAD]=false 一键回退路径):与
     * 本分片之前逐位一致——主线程 loadAvatarFromAssets(1.2~10.2s 阻塞窗口)后
     * 进 [assembleScene]。
     */
    private fun loadAndAssembleSync(
        info: OpenXrHost.SessionInfo,
        eng: Engine,
        avatarMount: XrAvatarMount,
        idleOn: Boolean,
    ) {
        val tSetup0 = System.nanoTime()
        val avatarInfo = avatarMount.loadAvatarFromAssets(VRM_ASSET)
        val tLoaded = System.nanoTime()
        Log.i(TAG, ("TIMING: mount.create+loadModel=%.1fs").format(
            (tLoaded - tSetup0) / 1e9))
        assembleScene(info, eng, avatarMount, avatarInfo, idleOn)
    }

    /**
     * 异步装配([XRFeatureFlags.XR_BACKGROUND_LOAD]=true,分片2 接线):模型
     * 加载走 [XrAvatarMount.loadAvatarFromAssetsAsync](S0 遗留 13/19)。2026-11-15
     * 真机取证 Filament 1.68.3 线程契约禁背景 GL 后,该方法已修订为门控+主
     * 线程排队执行(GL 段占主线程,XR 循环同样无法出帧=同步路径行为),本
     * 分支保留的价值=统一回调装配序与窗口旗/桥闸收口;XR 循环对 sink==null
     * 的帧立即取消、FaceDriver 尚未 start(onModelReady 在回调末尾),spatialTick
     * 的 mount 直通读由桥窗口闸收口([XrBrainHost.pauseAvatarBridgeForLoad])。
     * 失败 loudly(statusView+lastError,透传保节拍),不静默黑屏。
     */
    private fun loadAndAssembleAsync(
        info: OpenXrHost.SessionInfo,
        eng: Engine,
        avatarMount: XrAvatarMount,
        idleOn: Boolean,
    ) {
        brainHost?.pauseAvatarBridgeForLoad()
        // 加载窗口旗先于发起置位(评审修复:mountBusy 缝在窗口内报忙,MOUNT_GATE
        // _CMDS 与交互手势闸不再放行;见 initialLoadWindow KDoc)
        initialLoadWindow = true
        val tSetup0 = System.nanoTime()
        Log.i(TAG, "LOAD-ASYNC: 初始装配改后台加载 $VRM_ASSET(主线程不阻塞;加载窗口透视空帧)")
        val accepted = avatarMount.loadAvatarFromAssetsAsync(VRM_ASSET) { avatarInfo, error ->
            // 主线程回调(loadAvatarFromAssetsAsync 经 mainHandler post):回调到达
            // = 加载线程已收口,窗口旗先清再走装配(装配序触碰 mount 合法)
            initialLoadWindow = false
            brainHost?.resumeAvatarBridgeAfterLoad()
            if (isFinishing || isDestroyed) {
                Log.w(TAG, "LOAD-ASYNC: 回调到达时 Activity 已拆除,丢弃")
                return@loadAvatarFromAssetsAsync
            }
            if (avatarInfo == null) {
                val reason = error?.message ?: error?.let { it::class.java.simpleName } ?: "未知错误"
                Log.e(TAG, "LOAD-ASYNC: 初始模型后台加载失败 $VRM_ASSET", error)
                statusView?.text = "AIAvatarXR 模型加载失败:\n$reason\n透视保节拍,详见 logcat"
                brainHost?.reportModelError("初始模型后台加载失败: $reason(透视透传,无模型)")
                return@loadAvatarFromAssetsAsync
            }
            Log.i(TAG, ("TIMING: mount.create+loadModel(async)=%.1fs").format(
                (System.nanoTime() - tSetup0) / 1e9))
            assembleScene(info, eng, avatarMount, avatarInfo, idleOn)
        }
        if (!accepted) {
            // 首次装配不存在并发加载,此臂只为合同完备(拒绝即 loudly,不静默)
            initialLoadWindow = false
            brainHost?.resumeAvatarBridgeAfterLoad()
            val msg = "初始装配被拒:已有加载在进行(异常现场)"
            Log.e(TAG, "LOAD-ASYNC: $msg")
            statusView?.text = "AIAvatarXR $msg"
            brainHost?.reportModelError(msg)
        }
    }

    /**
     * 装配尾段(同步/异步两路汇入;**按现装配序逐位对拍**):idle/skybox →
     * mapping → XrStereoRenderer+RT 池 → 数值自检 → 交帧 → gait → 虚拟地面 →
     * onModelReady。异步路径下本段跑在加载回调内(主线程,加载线程已收口)。
     */
    private fun assembleScene(
        info: OpenXrHost.SessionInfo,
        eng: Engine,
        avatarMount: XrAvatarMount,
        avatarInfo: XrAvatarMount.MountInfo,
        idleOn: Boolean,
    ) {
        avatarMount.setBreathEnabled(idleOn)
        // 阶段4 S5:呼吸参数初挂(此前只挂开关,幅度/频率从不设置=拟人感全缺环):
        // 幅度/频率取拟人感持久键现值(companionHost.liveness,同名 demo_settings
        // motion_breath_* 键);companionHost 未装配 = 缺省,不动
        companionHost?.liveness?.settings?.let { ls ->
            avatarMount.setBreathAmplitudeScale(ls.breathAmplitude)
            avatarMount.setBreathRateBpm(ls.breathRateBpm)
        }
        // 阶段4 S5:初始待机改持久键优先(persisted ?: IDLE_ASSET;用户「设待机」
        // 的选择经 ai_idle_animation 持久键跨重启,无持久值回落默认)。挂载失败
        // (持久值资产缺失)回落默认,不留「idle 不播」现场
        val persistedIdle = if (idleOn) loadIdleAsset() else null
        val idleOk = idleOn && avatarMount.setIdleAnimationFromAssets(persistedIdle ?: IDLE_ASSET)
        if (idleOn && !idleOk && persistedIdle != null) {
            Log.w(TAG, "IDLE: 持久待机 '$persistedIdle' 挂载失败(资产缺失?),回落默认 '$IDLE_ASSET'")
            avatarMount.setIdleAnimationFromAssets(IDLE_ASSET)
        }
        if (persistedIdle != null) Log.i(TAG, "IDLE: 持久待机生效 '$persistedIdle'")
        avatarMount.applyTransparentSkybox()

        // 探针只观察正常 acquire/wait 后的真实帧，不能在装配期直接写 image 0。
        frameProbeFrames = intent.getIntExtra("frames", 0).coerceAtLeast(0)
        avatarMount.onFpsUpdated = { fps -> Log.i(TAG, "AVATAR-ANIMATION-FPS: $fps") }

        // §3.4 等身映射:s=1/k;出生点=用户前方 1.5 m、面向用户(首帧按头部实测
        // 位姿重锚,见 XrFrameSink);STAGE 地面 y=0 → worldFloorY=0
        val worldMapping = XrWorldMapping(
            unitCubeScaleK = avatarInfo.hipsRenderScaleK,
            placementMetersX = SPAWN_METERS_X,
            placementMetersZ = SPAWN_METERS_Z,
            placementYawRadians = 0f,
            worldOriginX = 0f, worldFloorY = 0f, worldOriginZ = 0f,
        )
        mapping = worldMapping
        Log.i(TAG, (
            "MAPPING: k=%.4f s=%.4f spawn=(%.1f,%.1f)m " +
                "near=%.4fu far=%.2fu"
            ).format(
                avatarInfo.hipsRenderScaleK, worldMapping.metersPerWorldUnit,
                SPAWN_METERS_X, SPAWN_METERS_Z,
                worldMapping.nearPlaneWorldUnits(), worldMapping.farPlaneWorldUnits()))

        // Resolve once, before binding: eye views and the shadow-catcher geometry must
        // follow the same value, including the explicit diagnostic override.
        val shadowEnabled = intent.getIntExtra(
            "shadow", if (XRFeatureFlags.XR_SHADOW_CATCHER) 1 else 0) != 0
        Log.i(TAG, "KNOBS: shadow=$shadowEnabled")
        val renderer = XrStereoRenderer(
            engine = eng,
            assetContext = applicationContext,
            mapping = worldMapping,
            log = { line -> Log.i(TAG, line) },
            hostScene = avatarMount.scene,        // 双眼渲 SoulLink 场景
            hostRenderer = avatarMount.renderer,  // §3.2:modelViewer.renderer 照常渲
            swapchainColorFormat = info.colorFormat,  // 导入格式跟随协商结果(§3.3)
            // bindStereoRenderer also applies this to the ground and its shadow light.
            shadowCatcherEnabled = shadowEnabled,
        )
        stereoRenderer = renderer
        renderer.initialize(info.leftEye.width, info.leftEye.height)
        renderer.attachEyeTargets(0, info.leftEye.width, info.leftEye.height, info.leftEye.textureIds)
        renderer.attachEyeTargets(1, info.rightEye.width, info.rightEye.height, info.rightEye.textureIds)

        // Apply the same MSAA level to both eyes, including after hot model switches.
        val msaaSamples = intent.getIntExtra("msaa", DEFAULT_EYE_MSAA)
            .takeIf { it == 1 || it == 2 || it == 4 } ?: DEFAULT_EYE_MSAA
        avatarMount.attachEyeViews(renderer.eyeViews, msaaSamples)
        Log.i(TAG, "KNOBS: msaa=$msaaSamples")
        // C2:tick 槽 = XrAvatarMount.tick(= SoulLinkRenderer.tick,含动画/idle/
        // 弹簧骨/表情;XR 模式无 Choreographer 自投递,一帧只算一遍)
        renderer.tickHandler = { t -> avatarMount.tick(t) }

        // C4 帧侧(XrAvatarMount KDoc 装配序):把每帧双眼位姿接进头部位姿源
        // (对视链路看用户眼睛 + reanchorToHead/comeToUser/walkToStage 的
        // 「用户在哪」数据源)并取同一份映射——契约 A 全部方法的前提,未绑定时
        // 它们安全拒绝(walkToStage/reanchorToHead 的 "bindStereoRenderer 未调用" 分支)。
        avatarMount.bindStereoRenderer(renderer)

        // 任务 3 走动前提:无步态 = startWalk NO_GAIT 拒绝。步态文件与标定值
        // 用手机端默认走步正本( SceneMetaParser.DEFAULT_WALK_CLIP/
        // DEFAULT_WALK_BASE_SPEED ),同一文件由 build.gradle.kts copyXrAvatar
        // 打进 xrapp assets(评审 ①:此前 xrapp assets 只有 idle 无步态)。
        val gaitOk = avatarMount.setWalkGait(WALK_GAIT_ASSET, WALK_GAIT_BASE_SPEED)
        if (!gaitOk) Log.w(TAG, "WALK-GAIT: 步态装配失败(walkToStage 将 NO_GAIT 拒绝)")

        // 任务 3:开虚拟地面(无界,null=无界;§3.6 合成地板碰撞体+Pico 常态
        // XR_SPACE_BOUNDS_UNAVAILABLE 不挂墙)。必须在 bindStereoRenderer 之后
        // (SoulLinkRenderer:1483 对 mapping=null 告警丢弃)与 setWalkGait 之后。
        avatarMount.setVirtualFloor(true, null)
        commands?.virtualFloorArmed = true
        refreshFloorSnapshot()

        // 数值断言(装配期自检,不依赖佩戴)
        val selfTestPass = renderer.selfTest()
        Log.i(TAG, ("SELF-TEST: " + selfTestPass))

        host?.frameSink = XrFrameSink(
            renderer, avatarMount, worldMapping, frameProbeFrames, avatarInfo.metersPerWorldUnit)

        // 任务 5:透视红线开关(false=启动即不透明投影层,盖住透视)
        if (!XRFeatureFlags.XR_PASSTHROUGH) {
            opaqueLayer = true
            host?.setOpaqueLayer(true)
            Log.i(TAG, "FLAGS: XR_PASSTHROUGH=false → 启动即不透明投影层")
        }

        val brainLine = "brain=" + (brainHost?.brainReady ?: false) +
            (brainHost?.initError?.let { "(initError: $it)" } ?: "")
        Log.i(TAG, ("渲染器就绪: 格式=0x" + info.colorFormat.toString(16) +
            " 眼=" + info.leftEye.width + "x" + info.leftEye.height +
            " 图像数=" + info.leftEye.textureIds.size + " idle=" + idleOk +
            " mtoon=" + avatarInfo.mtoonActive + " " + brainLine))
        statusView?.text = "AIAvatarXR 就绪\nk=${avatarInfo.hipsRenderScaleK} " +
            "s=${avatarInfo.metersPerWorldUnit} $brainLine"

        // 任务 1:模型就绪 → 面部驱动(FaceDriver.start 重捕表情词表,须在
        // loadAvatarFromAssets 之后)+ 开场白(TTS 自检)
        brainHost?.onModelReady()

        // 分片2:模型切换执行体装配(初始模型即 currentAsset;load_model XR_CMD
        // 通道与 state model= 行随之就位)
        armModelPipeline(renderer, avatarMount, idleOn)
    }

    /**
     * 模型切换执行体装配(分片2;初始装配两条路径汇入点):以本帧渲染面为
     * 基准建 [XrAvatarPipeline],接 XR_CMD 的 load_model/model 行/窗口期命令闸
     * 三条缝。工厂闭包捕获 renderer/mount/probeFrames(同一 mount 换模型不换
     * 渲染面)。
     */
    private fun armModelPipeline(renderer: XrStereoRenderer, avatarMount: XrAvatarMount, idleOn: Boolean) {
        val h = host ?: return
        val brain = brainHost ?: return
        // 阶段4 S5(S2 新缝):模型重载后的呼吸三连挂与待机持久选择重挂——
        // loadModelBytes 清 breathEngine/idleSource,只挂单开关会把幅度/频率
        // 打回引擎默认、待机选择不存续;装配期现读持久键(非构造期快照)。
        // **两个 provider 按 idleOn 收口(评审修复)**:idle=0 诊断旋钮下置 null
        // (pipeline 回落构造参数 breathEnabled=false / idleAsset=null),否则任
        // 一次 load_model 后 breathSettings 恒非 null 复开呼吸、持久
        // ai_idle_animation 有值复挂待机,无声推翻初始装配的 if (idleOn) 收口
        // (assembleScene 同款口径;idle=0 = 切换链也保持呼吸关/待机不挂)
        val breathSettingsSeam: (() -> MotionSettings?)? =
            if (idleOn) {
                { companionHost?.liveness?.settings }
            } else {
                null
            }
        val idleAssetSeam: (() -> String?)? = if (idleOn) ::loadIdleAsset else null
        val pipeline = XrAvatarPipeline(
            host = h,
            stereo = renderer,
            mount = avatarMount,
            brain = brain,
            log = { line -> Log.i(TAG, line) },
            onMappingReplaced = { mapping = it },
            defaultVrmAsset = VRM_ASSET,
            idleAsset = if (idleOn) IDLE_ASSET else null,
            breathEnabled = idleOn,
            gaitAsset = WALK_GAIT_ASSET,
            gaitBaseSpeed = WALK_GAIT_BASE_SPEED,
            makeSink = { newMapping, mPerWu ->
                XrFrameSink(renderer, avatarMount, newMapping, frameProbeFrames, mPerWu)
            },
            tickRestore = { t -> avatarMount.tick(t) },
            // provider 非 null = 装配收尾现读并三连挂/重挂;null = 回落构造参数
            // (breathEnabled / idleAsset),idle=0 时两者均按上面的收口为 null
            breathSettings = breathSettingsSeam,
            idleAssetProvider = idleAssetSeam,
        )
        modelPipeline = pipeline
        commands?.modelSwitch = { arg -> pipeline.switchTo(arg) }
        commands?.describeModel = { pipeline.describeCurrentModel() }
        commands?.describeSwitchState = { pipeline.describeSwitchState() }
        // MOUNT_GATE_CMDS 前置闸与交互手势同源(评审修复:初始装配加载窗口也
        // 报忙——此前本缝只读 pipeline,窗口内恒 null、闸全放行)
        commands?.mountBusy = { modelSwitchBusy() }
        // 分片3:人物切换事务的模型装载缝(tx 经此发起 switchTo 并观察收口,
        // pipeline 的闸序/装配序/回调链不经此改动,分片2 合同原样;回执结构化
        // =SwitchOutcome,事务侧据此即时区分受理/拒绝,不解析文案)
        companionHost?.modelSwitchSeam = XrCompanionHost.XrModelSwitchSeam(
            switchTo = { asset -> pipeline.switchToOutcome(asset) },
            busyReason = { pipeline.busyReason() },
            currentModelFile = { pipeline.describeCurrentModel() },
        )
        Log.i(TAG, "MODEL-PIPELINE: 装配完成(current=${pipeline.describeCurrentModel()}; " +
            "XR_CMD load_model 切换链就绪;char tx 装载缝已接)")
    }

    /**
     * 模型加载窗口闸(交互层走动/放置类手势与 XR_CMD MOUNT_GATE_CMDS 共用同
     * 一缝;分片2 + 评审修复):窗口内 mount 触碰走动/重锚/挂动画都会踩到加载
     * 线程独占的 SoulLink 状态(主线程纪律同 XR_CMD 命令闸)。两个窗口期闸源:
     * 初始装配后台加载([initialLoadWindow],此时 pipeline 尚未装配)与切换链
     * 装载窗口(pipeline.busyReason)。null = 不忙。
     */
    private fun modelSwitchBusy(): String? =
        if (initialLoadWindow) "初始模型加载中(加载窗口人物暂隐+透视保节拍),稍后再试"
        else modelPipeline?.busyReason()

    /** 指地走命中(主线程,XrInteraction 投递):契约 A walkToStage。 */
    private fun walkViaContract(x: Float, z: Float) {
        modelSwitchBusy()?.let {
            Log.w(TAG, "指地走: $it")
            brainHost?.notice("指地走: $it")
            return
        }
        val m = mount
        if (m == null) {
            Log.w(TAG, "指地走: 渲染挂载未就绪,忽略")
            return
        }
        val ok = m.walkToStage(x, z, true)
        if (ok) {
            Log.i(TAG, ("指地走: (" + "%.2f" + ", " + "%.2f" + ") m 已接受").format(x, z))
        } else {
            Log.w(TAG, "指地走: walkToStage 返回 false(暂不可走)")
            brainHost?.notice("指地走: 暂不可走(未就绪/已在走)")
        }
        refreshFloorSnapshot()
    }

    /** 地面高度快照发布(XR 线程射线求交只读;地面不常变,低频刷新足够)。 */
    private fun refreshFloorSnapshot() {
        interaction?.floorYStageSnapshot = mount?.virtualFloorYStage()
    }

    // ── 阶段4 S5:待机持久键与 XR 动作资产缝(XrMotionControl 构造参数消费)────

    /**
     * 持久待机 assets 路径读(demo_settings 的 `ai_idle_animation`;null = 从未
     * 选过)。**值口径与手机端不同,如实声明**:手机 assets 模式存**不带**
     * `animations/` 前缀的 relativePath(app LlmActionCatalog.idlePrefValueFor
     * 正本),XR 侧存**带** `animations/` 前缀的 assets 相对路径(与 XR 装配
     * 挂载/[vrmaAssetExists] 探针/[listVrmaAssets] 直通;XR 无 ext: 外置模式)。
     * 两端 sandbox 独立且阶段4 无导入导出,不构成行为冲突;阶段5 导入导出若涉
     * 该键须按端内口径转换,防踩。键名复用手机同名键(正本 app LlmActionCatalog
     * .KEY_IDLE_ANIMATION:7),XR 侧键常量本地声明,不 import :app。
     */
    private fun loadIdleAsset(): String? =
        applicationContext.getSharedPreferences(XrAiPrefs.PREFS_NAME, MODE_PRIVATE)
            .getString(IDLE_ANIMATION_PREF_KEY, null)?.takeIf { it.isNotBlank() }

    /** 持久待机 assets 路径写(null = 清持久键,装配回落默认 [IDLE_ASSET])。 */
    private fun saveIdleAsset(value: String?) {
        val sp = applicationContext.getSharedPreferences(XrAiPrefs.PREFS_NAME, MODE_PRIVATE)
        if (value == null) sp.edit().remove(IDLE_ANIMATION_PREF_KEY).apply()
        else sp.edit().putString(IDLE_ANIMATION_PREF_KEY, value).apply()
    }

    /** assets 存在性探针(assets.open(path).use;XrCommands.play_anim 同款口径)。 */
    private fun vrmaAssetExists(path: String): Boolean = try {
        applicationContext.assets.open(path).use { true }
    } catch (_: Throwable) {
        false
    }

    /**
     * XR 打包 animations 全集(assets.list("animations") 过滤 .vrma 后**补带
     * animations/ 前缀**——XrMotionControl 的统一 assets 相对路径口径:exists
     * 探针/挂载/持久键值/buildCatalog 分类都按带前缀路径直通;= build.gradle
     * .kts copyXrAvatar 的打包清单 + xrapp 自有 assets/animations 正本,共 7 件)。
     * LLM `<act:>` 目录与 panel motion list 的白名单同源。
     */
    private fun listVrmaAssets(): List<String> = try {
        applicationContext.assets.list("animations")?.filter { it.endsWith(".vrma") }
            ?.map { "animations/$it" } ?: emptyList()
    } catch (_: Throwable) {
        emptyList()
    }

    // ── 阶段0 UI 面板 POC 装配(§5.1)──────────────────────────────────────────

    /** 面板装配:View 宿主 + 射线→触摸桥 + 握把长按开关 + XR_CMD panel 通道。 */
    private fun setupUiPanel(inter: XrInteraction) {
        val h = host ?: run {
            Log.w(TAG, "UI-PANEL: host 未就绪,POC 不装配")
            return
        }
        val panel = UiPanel(
            applicationContext, h, ::chatSummaryLines, ::saveAiSettingsFromPanel,
            ::ctxLoadRowsSeam, ::ctxRunActionSeam, ::ctxLoadHistorySeam, ::ctxCurrentId,
            ::charPageRowsSeam, ::charRunActionSeam, ::charTxStateSeam, ::charTxDescribeSeam,
            ::charGreetingFileSeam, ::charGreetingChoicesSeam, ::charDismissGreetingSeam,
            ::charLoadInboxSeam, ::charImportInboxSeam, ::pickDocumentSeam,
            // 分片5:世界书子页缝(列表/操作/生效书快照同步读,SAF 发起共用导入器)
            ::lorePageRowsSeam, ::loreRunActionSeam, ::loreActiveInfoSeam, ::pickDocumentSeam,
            // ── 阶段4 S5:动作表情页 + 拟人感子页缝(S4 UiPanelMotionPage/
            // UiPanelPersonaPage 新缝;动作/表情与 panel motion/expr 冒烟同一条
            // 执行面,拟人感与 panel liveness 冒烟同一条 companion 缝)──────────
            motionLoadRows = ::motionLoadRowsSeam,
            motionRunAction = ::motionRunActionSeam,
            exprList = ::exprListSeam,
            exprRunAction = ::exprRunActionSeam,
            personaLoad = ::personaLoadSeam,
            personaApply = ::personaApplySeam,
        ) { line -> Log.i(TAG, line) }
        uiPanel = panel
        OpenXrHost.uiPanelListener = panel
        inter.panelHook = UiPanelInputBridge(panel, handler) { line -> Log.i(TAG, line) }
        // 分片4:applyStatus → 面板(主线程采集;StateFlow.collect 首发当前值,
        // 面板建树即对齐初态;collector 随 mainScope 在 onDestroy 取消,不另挂
        // 生命周期钩子)
        mainScope.launch {
            brainHost?.applyStatus?.collect { status -> panel.onApplyStatus(status) }
        }
        pickerProbe = XrFilePickerProbe(this, { line -> Log.i(TAG, line) }) {
            if (host != null) "host=alive" else "host=released"
        }
        // 分片4:SAF 文档导入(双码 4002=卡/4003=书;回传只转发 kind+Uri,读 bytes
        // 与分流在 companionHost.importSafDocument 的 IO 段)
        documentImporter = XrDocumentImporter(this, { kind, uri -> importSafDocument(kind, uri) }) {
            line -> Log.i(TAG, line)
        }
        commands?.panelControl = { arg -> panelControl(arg) }
        // 分片5:冒烟子命令缝(page/form/save/status/probe,解析正本 PanelSmokeCmd)
        // 与 XR_CMD state 的 panel 行(含探针结果缓存,XR_UI_PANEL 关时走 seam 默认占位)
        commands?.panelSmoke = { arg -> panelSmokeControl(arg) }
        commands?.describePanel = { panelStateLine() }
        Log.i(TAG, "UI-PANEL: 装配完成(握把单独长按开/关;XR_CMD panel ${PanelSmokeCmd.PANEL_SUBS_TEXT};" +
            "设置页「保存并生效」→ companion.apply 保存生效链已接;" +
            "人物页卡列表/事务/导入已接,SAF 双码 4002/4003;" +
            "世界书子页总开关/生效书/书列表/导入已接;" +
            "动作表情页行列表/播一次/循环/设待机/停止+表情 Set/清除已接;" +
            "拟人感子页七值读写热应用已接;" +
            "三族入口=panel liveness get|set <字段> <值> / panel motion list|play|loop|" +
            "stop|idle <id|null>|state / panel expr list|set <名> [权重]|clear;help 自动跟随)")
    }

    /**
     * 设置页保存提交(分片4):整份草稿 → [XrCompanionHost.apply](next=合并后
     * 配置,previous=草稿 base 快照)。宿主未装配时拒绝并上屏(不静默)。
     */
    private fun saveAiSettingsFromPanel(next: AiChatPrefs, previous: AiChatPrefs) {
        val companion = companionHost
        if (companion == null) {
            Log.w(TAG, "UI-PANEL: 保存被拒(companion 宿主未装配)")
            brainHost?.notice("AI 配置保存被拒:用例装配未完成")
            return
        }
        companion.apply(next, previous)
    }

    /**
     * XR_CMD panel 面板面子命令路由(分片5 起= open/place/close/toggle/state;
     * page/form/save/status/probe/ctx 冒烟子命令改走 [panelSmokeControl])。
     */
    private fun panelControl(arg: String): String {
        val p = uiPanel ?: return "面板未装配(XR_UI_PANEL 关?)"
        return when (arg.trim().lowercase()) {
            "open" -> { p.open(); p.describe() }
            "place" -> { p.open(replace = true); p.describe() }
            "close" -> { p.close(); p.describe() }
            "toggle" -> { p.toggleOpen(); p.describe() }
            "state" -> p.describe() + pickerLine()
            else -> p.describe()
        }
    }

    /**
     * XR_CMD panel 冒烟子命令路由(分片5,评审意见6):解析正本 [PanelSmokeCmd
     * .parse]、回显构造在其 companion——page/form/save/status 走 [UiPanel] 冒烟
     * 入口(form/save 与手指编辑同一条草稿数据路径),probe 走分片2 探针实现
     * (解析并入同一对象统一收口),ctx 走 [contextAction](分片1:读走 IO 读缝、
     * 写走认领+重建链),char 走 [charAction](分片3:activate 走人物切换事务
     * 执行体,deactivate/delete/greeting 直连 SelectCharacter),lore 走
     * [loreAction](阶段3 分片5:读走书库快照缝,写走 XrCompanionHost 书操作
     * 入口=库落盘+会话热应用);同步回显只报接受,完成结果异步回显——与 save
     * 的异步提交同款口径。
     */
    private fun panelSmokeControl(arg: String): String {
        val p = uiPanel ?: return PanelSmokeCmd.notReadyEcho("面板")
        return when (val cmd = PanelSmokeCmd.parse(arg)) {
            is PanelSmokeCmd.Page -> p.smokePage(cmd.tab)
            is PanelSmokeCmd.FormGet -> p.smokeFormGet(cmd.field)
            is PanelSmokeCmd.FormSet -> p.smokeFormSet(cmd.field, cmd.value)
            PanelSmokeCmd.Save -> p.smokeSave()
            PanelSmokeCmd.Status -> p.smokeStatus()
            PanelSmokeCmd.Probe -> {
                val probe = pickerProbe
                if (probe == null) PanelSmokeCmd.notReadyEcho("探针")
                else {
                    probe.probe()
                    PanelSmokeCmd.probeEcho(probe.describeState())
                }
            }
            is PanelSmokeCmd.Ctx -> {
                mainScope.launch {
                    val echo = contextAction(cmd.op)
                    Log.i(TAG, "XR_CMD: panel: $echo")
                    brainHost?.notice(echo)
                    uiPanel?.onCtxOpCompleted()
                }
                XrPanelCtxCmd.acceptedEcho(cmd.op.op)
            }
            is PanelSmokeCmd.Char -> {
                mainScope.launch {
                    val echo = charAction(cmd.op)
                    Log.i(TAG, "XR_CMD: panel: $echo")
                    brainHost?.notice(echo)
                    // 分片4:人物页手指路径与 char 冒烟同一条执行面——冒烟操作完成
                    // 后若面板正落在人物页,行/事务/开场白快照跟着刷(ctx 同款)
                    uiPanel?.onCharOpCompleted()
                }
                XrPanelCharCmd.acceptedEcho(cmd.op.op)
            }
            // lore 世界书冒烟族(阶段3 分片5):读/写走 [loreAction](书操作入口 =
            // 库落盘+会话热应用),世界书子页随 onLoreOpCompleted 刷(ctx/char 同款)
            is PanelSmokeCmd.Lore -> {
                mainScope.launch {
                    val echo = loreAction(cmd.op)
                    Log.i(TAG, "XR_CMD: panel: $echo")
                    brainHost?.notice(echo)
                    uiPanel?.onLoreOpCompleted()
                }
                XrPanelLoreCmd.acceptedEcho(cmd.op.op)
            }
            // ── liveness/motion/expr 三族(阶段4 S5;全部同步快速,无 ctx 异步两段
            // 式):liveness 走 companion 拟人感缝(§6.1 ①热应用,不重建会话不设
            // 闸),motion/expr 走 [XrMotionControl] 同步回显——两族闸(模型加载
            // 窗口)在缝内,与动作表情页手指路径同一条执行面;完成即刷对应页
            // (onPersonaOpCompleted/onMotionOpCompleted,ctx/char/lore 同款形态)
            is PanelSmokeCmd.Liveness -> {
                val echo = personaLiveness(cmd.op)
                uiPanel?.onPersonaOpCompleted()
                echo
            }
            is PanelSmokeCmd.Motion -> {
                val echo = personaMotion(cmd.op)
                uiPanel?.onMotionOpCompleted()
                echo
            }
            is PanelSmokeCmd.Expr -> {
                val echo = personaExpr(cmd.op)
                uiPanel?.onMotionOpCompleted()
                echo
            }
            is PanelSmokeCmd.Usage -> PanelSmokeCmd.usageEcho(cmd.message)
        }
    }

    // ── 拟人感/动作/表情三族执行缝(阶段4 S5;S2 XrPanelPersonaCmd 解析正本的
    // 执行侧;与动作表情页/拟人感子页手指路径同一条执行面)────────────────────────

    /**
     * liveness 族执行(get/set 七字段;§6.1 ①热应用类):get = 当前设置单字段
     * 读回(格式与 [XrLivenessLine.valuesLine] 逐字段同款);set =
     * [XrLivenessLine.parseValue] 解析+clamp(取值域正本,非有限值拒绝)→
     * [XrCompanionHost.applyLiveness](持久+活会话热应用一体,不重建会话不设
     * busy 闸)。companion 未装配 = 如实拒绝。
     */
    private fun personaLiveness(cmd: XrPanelPersonaCmd.Liveness): String {
        val companion = companionHost
            ?: return "liveness: companion 未接线(用例装配未完成)"
        return when (cmd) {
            is XrPanelPersonaCmd.Liveness.Get ->
                XrPanelPersonaCmd.livenessGetEcho(
                    cmd.field, livenessFieldValue(companion.liveness.settings, cmd.field))
            is XrPanelPersonaCmd.Liveness.Set ->
                when (val parsed =
                    XrLivenessLine.parseValue(companion.liveness.settings, cmd.field, cmd.value)) {
                    is XrLivenessLine.ValueParse.Ok ->
                        "liveness set ${cmd.field.key}: " +
                            companion.applyLiveness(parsed.updated) +
                            " ${XrLivenessLine.valuesLine(parsed.updated)}" +
                            (if (parsed.clamped) "(原值越界已钳进取值域)" else "")
                    is XrLivenessLine.ValueParse.Fail -> "liveness set: ${parsed.reason}"
                }
        }
    }

    /** liveness get 单字段读回格式(与 [XrLivenessLine.valuesLine] 逐字段同款)。 */
    private fun livenessFieldValue(m: MotionSettings, field: XrLivenessLine.Field): String =
        when (field) {
            XrLivenessLine.Field.BREATH -> if (m.breathEnabled) "on" else "off"
            XrLivenessLine.Field.BREATH_AMP -> "%.2f".format(m.breathAmplitude)
            XrLivenessLine.Field.BREATH_RATE -> "%.1f".format(m.breathRateBpm)
            XrLivenessLine.Field.SACCADE -> if (m.saccadeEnabled) "on" else "off"
            XrLivenessLine.Field.JITTER -> "%.3f".format(m.saccadeJitter)
            XrLivenessLine.Field.BLINK -> if (m.blinkEnabled) "on" else "off"
            XrLivenessLine.Field.BLINK_IVL -> "%.1f".format(m.blinkIntervalS)
        }

    /**
     * motion 族执行(list/play/loop/stop/idle/state):执行正本 [XrMotionControl]
     * (统一前置闸/id 前缀解析/引擎三缝全在缝内,同步回显;一次动作宿主不手动补
     * 恢复——引擎 handleOneShotCompletion 自行淡入待机)。List 行文本正本
     * [XrPanelPersonaCmd.motionListRow](looping 标记恒 false:引擎无循环查询缝)。
     */
    private fun personaMotion(cmd: XrPanelPersonaCmd.Motion): String {
        val control = motionControl
            ?: return "motion: 控制面未装配(装配未完成)"
        return when (cmd) {
            XrPanelPersonaCmd.Motion.List -> XrPanelPersonaCmd.motionListEcho(
                control.animationIds().mapIndexed { i, id ->
                    XrPanelPersonaCmd.motionListRow(
                        i + 1, id,
                        looping = false,
                        idle = id == control.currentIdleAsset(),
                    )
                },
            )
            is XrPanelPersonaCmd.Motion.Play -> control.playOneShot(cmd.id)
            is XrPanelPersonaCmd.Motion.Loop -> control.playLoop(cmd.id)
            XrPanelPersonaCmd.Motion.Stop -> control.stop()
            is XrPanelPersonaCmd.Motion.SetIdle -> control.setIdle(cmd.id)
            XrPanelPersonaCmd.Motion.State -> control.describe()
        }
    }

    /**
     * expr 族执行(list/set/clear):执行正本 [XrMotionControl]——手动表情仲裁
     * 唯一入口(faceDriver.applyManualExpression/clear),两族闸同样前置(加载
     * 窗口内拒收=如实回显,不落「接受但不生效」假象);List 行文本 =
     * [exprListSeam] 同源(动作表情页与冒烟共用 [XrPanelPersonaCmd.exprListRow]
     * 正本,词表=模型词表+已知情绪并集)。
     */
    private fun personaExpr(cmd: XrPanelPersonaCmd.Expr): String {
        val control = motionControl
            ?: return "expr: 控制面未装配(装配未完成)"
        return when (cmd) {
            XrPanelPersonaCmd.Expr.List ->
                XrPanelPersonaCmd.exprListEcho(exprListSeam().map { it.text })
            is XrPanelPersonaCmd.Expr.Set -> control.setExpression(cmd.name, cmd.weight)
            XrPanelPersonaCmd.Expr.Clear -> control.clear()
        }
    }

    // ── 人物冒烟族分派缝(分片3;char 命令与分片4 人物页共用同一执行面)────────

    /**
     * char 命令执行(list/activate/deactivate/delete/greeting/model/cancel):
     * 读 = [XrCompanionHost.characterRows](内存读);activate = 人物切换事务执行体
     * (认领先行,PREPARING 段经模型装载缝等收口,见 [XrCompanionHost
     * .activateCharacter]);model = 缺失模型替代选择(事务续行);cancel 仅校验/
     * 选择阶段可达;deactivate/delete/greeting 直连 SelectCharacter。
     *
     * @return 完成 echo(多行列表/候选行含在文本内;调用方回显到 logcat/lastNotice)。
     */
    private suspend fun charAction(cmd: XrPanelCharCmd): String {
        val companion = companionHost
            ?: return "char: companion 未接线(用例装配未完成)"
        return when (cmd) {
            XrPanelCharCmd.List -> XrPanelCharCmd.listEcho(companion.characterRows())
            is XrPanelCharCmd.Activate -> companion.activateCharacter(cmd.index)
            XrPanelCharCmd.Deactivate -> companion.deactivateCharacter()
            is XrPanelCharCmd.Delete -> companion.deleteCharacter(cmd.index)
            is XrPanelCharCmd.Greeting -> companion.chooseGreeting(cmd.index)
            is XrPanelCharCmd.Model -> companion.chooseAlternativeModel(cmd.index)
            XrPanelCharCmd.Cancel -> companion.cancelCharacterTx()
            is XrPanelCharCmd.Usage -> PanelSmokeCmd.usageEcho(cmd.message)
        }
    }

    // ── 世界书冒烟族分派缝(阶段3 分片5;lore 命令与世界书页同一条执行面)────────

    /**
     * lore 命令执行(list/global/bind/unbind/enable/delete/import/active):
     * 读 = [XrCompanionHost] 书库快照缝(内存读);写 = 书操作入口(库落盘+会话
     * 热应用,见 [XrCompanionHost.setLorebookEnabled] 一族 KDoc);import 走 host
     * 导入缝 [XrCompanionHost.importInboxFile](先卡后书仲裁,与人物页导入区同一
     * 条缝);`<n>` 序号按最新书库列表解析(不缓存,越界回错误 echo 不进操作链)。
     *
     * @return 完成 echo(多行列表/生效书面含在文本内;调用方回显到 logcat/lastNotice)。
     */
    private suspend fun loreAction(cmd: XrPanelLoreCmd): String {
        val companion = companionHost
            ?: return "lore: companion 未接线(用例装配未完成)"
        return when (cmd) {
            XrPanelLoreCmd.List -> XrPanelLoreCmd.listEcho(companion.loreRows())
            is XrPanelLoreCmd.Global -> when (cmd.index) {
                null -> companion.setLorebookGlobal(null)   // null 解绑写法 = 清全局
                else -> withLoreFile(companion, cmd.index, "global") {
                    companion.setLorebookGlobal(it)
                }
            }
            is XrPanelLoreCmd.Bind ->
                withLoreFile(companion, cmd.index, "bind") { bookFile ->
                    withLoreCard(companion, cmd.cardName) { cardFile ->
                        companion.bindLorebook(bookFile, cardFile)
                    }
                }
            is XrPanelLoreCmd.Unbind -> companion.unbindLorebook(cmd.cardFile)
            is XrPanelLoreCmd.Enable -> companion.setLorebookEnabled(cmd.on)
            is XrPanelLoreCmd.Delete ->
                withLoreFile(companion, cmd.index, "delete") { companion.deleteLorebook(it) }
            is XrPanelLoreCmd.Import -> companion.importInboxFile(cmd.fileName)
            XrPanelLoreCmd.Active -> XrPanelLoreCmd.activeEcho(companion.loreActiveInfo())
            is XrPanelLoreCmd.Usage -> PanelSmokeCmd.usageEcho(cmd.message)
        }
    }

    /**
     * lore `<n>` 解析 + 转发(1 起,执行时按最新书库列表解析,不缓存;解析失败 =
     * 越界 echo,不进操作链——ctx 的 withResolvedTarget 同款口径)。
     */
    private suspend fun withLoreFile(
        companion: XrCompanionHost,
        index1: Int,
        op: String,
        action: suspend (String) -> String,
    ): String {
        val entries = companion.lorebooks.entries
        val file = entries.getOrNull(index1 - 1)?.fileName
            ?: return XrPanelLoreCmd.targetNotFoundEcho(op, index1, entries.size)
        return action(file)
    }

    /** bind 显式卡名解析 + 转发(null = 当前激活卡直通;未匹配 = 错误 echo,不进操作链)。 */
    private suspend fun withLoreCard(
        companion: XrCompanionHost,
        cardName: String?,
        action: suspend (String?) -> String,
    ): String {
        if (cardName == null) return action(null)
        val file = companion.cards.cards
            .firstOrNull { it.fileName == cardName || it.card.name == cardName }?.fileName
            ?: return XrPanelLoreCmd.cardNotFoundEcho(cardName)
        return action(file)
    }

    // ── 上下文操作缝(分片1;上下文子页手指路径与 ctx 冒烟共用同一条)──────────

    /**
     * ctx 命令执行(list/new/switch/delete/view):读 = [XrCompanionHost] IO 读缝
     * (sessions/countFor/history),写 = 认领+重建链(switchContext/newContext/
     * deleteContext);`<n|id>` 目标按最新列表序号解析([XrContextRows
     * .resolveTarget]),解析失败回错误 echo(token 经 echoSafe 脱敏)。
     *
     * @return 完成 echo(多行列表/历史行含在文本内;调用方回显到 logcat/lastNotice)。
     */
    private suspend fun contextAction(cmd: XrPanelCtxCmd): String {
        val companion = companionHost
            ?: return "ctx: companion 未接线(用例装配未完成)"
        return when (cmd) {
            XrPanelCtxCmd.List -> {
                val current = companion.contexts.contextId
                XrPanelCtxCmd.listEcho(
                    companion.contextRows().mapIndexed { i, row ->
                        XrContextRows.listRow(i + 1, row.id, row.messages, row.id == current)
                    },
                )
            }
            XrPanelCtxCmd.New -> companion.newContext()
            is XrPanelCtxCmd.Switch -> withResolvedTarget(cmd.op, cmd.target) { companion.switchContext(it) }
            is XrPanelCtxCmd.Delete -> withResolvedTarget(cmd.op, cmd.target) { companion.deleteContext(it) }
            is XrPanelCtxCmd.View -> XrPanelCtxCmd.viewEcho(
                companion.recentHistory(cmd.count).map {
                    XrContextRows.historyLine(it.role, it.content, XrContextRows.HISTORY_MAX_CHARS)
                },
                companion.contexts.contextId,
            )
            is XrPanelCtxCmd.Usage -> PanelSmokeCmd.usageEcho(cmd.message)
        }
    }

    /** `<n|id>` 解析 + 转发(解析失败 = 目标未匹配 echo,不进操作链)。 */
    private suspend fun withResolvedTarget(
        op: String,
        token: String,
        action: suspend (String) -> String,
    ): String {
        val companion = companionHost ?: return "ctx: companion 未接线(用例装配未完成)"
        val ids = companion.contextRows().map { it.id }
        val id = XrContextRows.resolveTarget(token, ids)
            ?: return XrPanelCtxCmd.targetNotFoundEcho(op, token, ids.size)
        return action(id)
    }

    /** 上下文子页列表读缝(IO 线程读,mainScope 回主线程)。 */
    private fun ctxLoadRowsSeam(onDone: (List<XrContextRows.CtxRow>) -> Unit) {
        mainScope.launch { onDone(companionHost?.contextRows() ?: emptyList()) }
    }

    /** 上下文子页操作执行缝(与 ctx 冒烟同一 [contextAction];完成 echo 回主线程)。 */
    private fun ctxRunActionSeam(cmd: XrPanelCtxCmd, onDone: (String) -> Unit) {
        mainScope.launch { onDone(contextAction(cmd)) }
    }

    /** 上下文子页历史读缝(IO 线程读,mainScope 回主线程)。 */
    private fun ctxLoadHistorySeam(max: Int, onDone: (List<XrContextRows.HistoryItem>) -> Unit) {
        mainScope.launch {
            onDone(companionHost?.recentHistory(max) ?: emptyList())
        }
    }

    // ── 人物页缝(分片4;手指路径与 char 冒烟同一条执行面)──────────────────────

    /** 人物页卡列表读缝(内存读,同步;行文本正本 XrPanelCharCmd.listRow)。 */
    private fun charPageRowsSeam(): List<XrCompanionHost.CharPageRow> =
        companionHost?.characterPageRows() ?: emptyList()

    /** 人物页 char 族操作执行缝(与 char 冒烟同一 [charAction];完成 echo 回主线程)。 */
    private fun charRunActionSeam(cmd: XrPanelCharCmd, onDone: (String) -> Unit) {
        mainScope.launch { onDone(charAction(cmd)) }
    }

    /** 人物页事务状态快照缝(同步读;companion 未装配时回 Idle 占位)。 */
    private fun charTxStateSeam(): XrCharacterTx.State =
        companionHost?.charTxState ?: XrCharacterTx.State.Idle(0L)

    /** 人物页事务状态行文案缝(正本 XrCharacterTx.describe)。 */
    private fun charTxDescribeSeam(): String =
        companionHost?.describeCharTx() ?: "companion 未接线"

    /** 开场白选择意图缝(同步读 SelectCharacter.greetingChooser)。 */
    private fun charGreetingFileSeam(): String? =
        companionHost?.selectCharacter?.greetingChooser?.value

    /** 开场白候选缝(宏展开正本,同步读)。 */
    private fun charGreetingChoicesSeam(file: String): List<String> =
        companionHost?.greetingChoices(file) ?: emptyList()

    /** 开场白选择区关闭缝(直连 SelectCharacter,与 deactivate 族同款直连)。 */
    private fun charDismissGreetingSeam() {
        companionHost?.selectCharacter?.dismissGreetingChooser()
    }

    /** 人物页收件箱清单读缝(IO 线程扫描,mainScope 回主线程)。 */
    private fun charLoadInboxSeam(onDone: (XrImportInbox.Snapshot) -> Unit) {
        mainScope.launch {
            onDone(companionHost?.inboxSnapshot() ?: XrImportInbox.Snapshot("", emptyList()))
        }
    }

    /** 人物页收件箱逐文件导入缝(host 导入缝;完成 echo 回主线程,IO 在缝内)。 */
    private fun charImportInboxSeam(name: String, onDone: (String) -> Unit) {
        mainScope.launch {
            onDone(companionHost?.importInboxFile(name) ?: "导入失败: companion 未接线")
        }
    }

    /**
     * SAF 导入发起缝(人物页/世界书页共用;XrDocumentImporter 双码
     * 4002=卡/4003=书,kind 由发起页决定;未装配 loudly 拒绝)。
     */
    private fun pickDocumentSeam(kind: XrImportKind) {
        val importer = documentImporter
        if (importer == null) {
            Log.w(TAG, "UI-PANEL: SAF 导入发起失败(导入器未装配)")
            brainHost?.notice("SAF 导入发起失败:导入器未装配")
            return
        }
        importer.launch(kind)
    }

    // ── 世界书页缝(阶段3 分片5;手指路径与 lore 冒烟同一条执行面)──────────────

    /** 世界书页列表读缝(内存读,同步;行文本正本 XrPanelLoreCmd.listRow)。 */
    private fun lorePageRowsSeam(): List<XrPanelLoreCmd.PageRow> =
        companionHost?.lorePageRows() ?: emptyList()

    /** 世界书页 lore 族操作执行缝(与 lore 冒烟同一 [loreAction];完成 echo 回主线程)。 */
    private fun loreRunActionSeam(cmd: XrPanelLoreCmd, onDone: (String) -> Unit) {
        mainScope.launch { onDone(loreAction(cmd)) }
    }

    /** 世界书页生效书快照缝(同步读;companion 未装配时回全空占位)。 */
    private fun loreActiveInfoSeam(): XrPanelLoreCmd.ActiveInfo =
        companionHost?.loreActiveInfo()
            ?: XrPanelLoreCmd.ActiveInfo(false, null, null, null, null, 0)

    // ── 动作表情页/拟人感子页缝(阶段4 S5;S4 新缝,手指路径与冒烟同一条执行面)──

    /**
     * 动作页整页快照缝(UiPanel.motionLoadRows):行清单 = [XrMotionControl
     * .animationIds] 全集按 [XrPanelPersonaCmd.motionListRow] 正本构造——looping
     * 标记恒 false(引擎无循环查询缝,簿记不提供,describe 已如实声明),idle 标记
     * = 当前生效待机([XrMotionControl.currentIdleAsset]);状态行 = describe 正本
     * (与 `panel motion state` 同源);当前手动表情 = currentManualExpression。
     * 控制面未装配 = 空列表+占位(S4 默认空实现同语义)。
     */
    private fun motionLoadRowsSeam(): UiPanelMotionPage.MotionSnapshot {
        val control = motionControl
            ?: return UiPanelMotionPage.MotionSnapshot(emptyList(), "", null)
        val idleAsset = control.currentIdleAsset()
        return UiPanelMotionPage.MotionSnapshot(
            rows = control.animationIds().mapIndexed { i, id ->
                UiPanelMotionPage.MotionRow(
                    index1 = i + 1,
                    id = id,
                    text = XrPanelPersonaCmd.motionListRow(
                        i + 1, id, looping = false, idle = id == idleAsset),
                    idle = id == idleAsset,
                )
            },
            stateLine = control.describe(),
            currentExpression = control.currentManualExpression(),
        )
    }

    /**
     * 动作族操作执行缝(UiPanel.motionRunAction):与 `panel motion` 冒烟**同一
     * 执行函数** [personaMotion](XrMotionControl 执行正本;闸/id 解析/引擎链全在
     * 缝内,同步回显,主线程)。
     */
    private fun motionRunActionSeam(cmd: XrPanelPersonaCmd.Motion, onDone: (String) -> Unit) {
        onDone(personaMotion(cmd))
    }

    /**
     * 表情词表读缝(UiPanel.exprList):行数据 = [XrMotionControl.expressionNames]
     * 词表(模型词表+已知情绪并集)按 [XrPanelPersonaCmd.exprListRow] 正本构造,
     * 来源徽标按 FaceDriver 双词表归属(availableExpressions → 模型词表,否则
     * 已知情绪;与 faceList/faceEmotions 构造缝同源,FaceDriver.kt:77/80)。
     * 控制面未装配 = 空词表(未接线语义)。
     */
    private fun exprListSeam(): List<UiPanelMotionPage.ExprRow> {
        val control = motionControl ?: return emptyList()
        val model = brainHost?.session?.faceDriver?.availableExpressions ?: emptySet()
        return control.expressionNames().map { name ->
            UiPanelMotionPage.ExprRow(
                name = name,
                text = XrPanelPersonaCmd.exprListRow(
                    name,
                    if (name in model) XrPanelPersonaCmd.ExprSource.MODEL
                    else XrPanelPersonaCmd.ExprSource.KNOWN,
                ),
            )
        }
    }

    /**
     * 表情族操作执行缝(UiPanel.exprRunAction):与 `panel expr` 冒烟**同一执行
     * 函数** [personaExpr](手动表情仲裁唯一入口在缝内,同步回显)。
     */
    private fun exprRunActionSeam(cmd: XrPanelPersonaCmd.Expr, onDone: (String) -> Unit) {
        onDone(personaExpr(cmd))
    }

    /** 拟人感七值快照缝(UiPanel.personaLoad;= companionHost.liveness.settings 现读)。 */
    private fun personaLoadSeam(): MotionSettings =
        companionHost?.liveness?.settings ?: MotionSettings()

    /**
     * 拟人感七值提交缝(UiPanel.personaApply):整份设置 → [XrCompanionHost
     * .applyLiveness](持久+热应用一体,§6.1 ①热应用类;键名/取值域正本不动,
     * 不发明新键)。companion 未装配 = 无效果(与 S4 默认空实现同语义)。
     */
    private fun personaApplySeam(settings: MotionSettings) {
        companionHost?.applyLiveness(settings)
    }

    /** SAF 回传 → host 导入缝(kind 直入;echo 上 logcat+lastNotice,人物页与世界书子页随刷新钩子刷)。 */
    private fun importSafDocument(kind: XrImportKind, uri: Uri) {
        mainScope.launch {
            val echo = companionHost?.importSafDocument(kind, uri)
                ?: "导入失败: companion 未接线"
            Log.i(TAG, "XR-IMPORT: $echo")
            brainHost?.notice(echo)
            // 人物页(卡/内嵌书变化)与世界书子页(书库变化)都挂刷新钩子:
            // 各自只在面板正落在自己页面时刷,落空为 no-op
            uiPanel?.onCharOpCompleted()
            uiPanel?.onLoreOpCompleted()
        }
    }

    /** 当前上下文 id(同步读;companion 未装配时回退种子 id,与 brain 口径一致)。 */
    private fun ctxCurrentId(): String =
        companionHost?.contexts?.contextId ?: XrBrainHost.SESSION_ID

    /** panel 状态行(XR_CMD state 快照的 panel 行;= panel state 同源,含探针结果缓存)。 */
    private fun panelStateLine(): String {
        val p = uiPanel ?: return "面板未装配(XR_UI_PANEL 关?)"
        return p.describe() + pickerLine()
    }

    /** panel state / XR_CMD state 的 panel 行追加的文件选择器探针缓存(未装配时省略)。 */
    private fun pickerLine(): String =
        pickerProbe?.let { " | " + it.describeState() } ?: ""

    /**
     * 对话页摘要行(UiPanel 进入对话页时取快照;phase/initError/lastError/
     * lastNotice 与 XR_CMD state 的 brain 行同源,面板不反依赖大脑层)。
     */
    private fun chatSummaryLines(): List<String> {
        val b = brainHost ?: return listOf("brain: 未装配")
        return listOf(
            "phase=${b.session?.phase?.value ?: "N/A"} ready=${b.brainReady}",
            "initError=${b.initError ?: "无"}",
            "lastError=${b.lastError ?: "无"}",
            "lastNotice=${b.lastNotice ?: "无"}",
        )
    }

    /** 文件选择器探针回传转发(其他请求码原样放行;分片4 增 SAF 导入双码 4002/4003)。 */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        pickerProbe?.onActivityResult(requestCode, resultCode, data)
        // SAF 导入回传(XrDocumentImporter 内按双码自筛;转发 kind+Uri,读 bytes
        // 与内容分流在 companionHost.importSafDocument 的 IO 段)
        documentImporter?.onActivityResult(requestCode, resultCode, data)
    }

    private fun toggleOpaqueLayer() {
        opaqueLayer = !opaqueLayer
        host?.setOpaqueLayer(opaqueLayer)
        Log.i(TAG, ("XR_CMD: opaque 切换为 " + opaqueLayer +
            "(true=不透明层,透视会被盖住)"))
    }

    /** RECORD_AUDIO 运行时权限(API 29 危险权限;头显 shell 会弹系统对话框)。 */
    private fun requestMicPermissionIfNeeded() {
        val granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            Log.i(TAG, "PERM: RECORD_AUDIO 已授权")
            return
        }
        Log.i(TAG, "PERM: 请求 RECORD_AUDIO(头显端会弹系统对话框)")
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC_PERM_REQUEST)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MIC_PERM_REQUEST) {
            val ok = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            Log.i(TAG, "PERM: RECORD_AUDIO " + if (ok) "已授予" else "被拒(PTT 不可用)")
            if (!ok) brainHost?.notice("RECORD_AUDIO 被拒,PTT 不可用(重新安装或授予后恢复)")
        }
    }

    override fun onDestroy() {
        Log.i(TAG, "MainActivity onDestroy")
        xrCmdReceiver?.let { unregisterReceiver(it) }
        xrCmdReceiver = null
        handler.removeCallbacks(statusTicker)
        Choreographer.getInstance().removeFrameCallback(choreoProbe)
        // 模型切换执行体先收口(分片2):置位后任何在途后台加载回调静默丢弃,
        // 不再触碰下方即将拆除的渲染对象(切到一半退出的竞态防御)
        modelPipeline?.shutdown()
        // 切换窗口开着时退出:主闸把 frameSink 摘下会让 stop() 的 Filament 半场
        // (sink.destroy)整段跳过,破坏 §10 #9「stereo 销毁先于 xrDestroySwapchain」
        // ——把窗口期保存的 sink 挂回再 stop。挂回是安全的:sink.destroy 触碰的
        // 只是 XrStereoRenderer 私有对象(views/相机/RT 池;hostScene 模式下不销
        // 毁 SoulLink 的 scene/renderer),与在途加载线程触碰的 modelViewer 资产
        // 不相交,Engine 调用本身多线程入队安全;此后 mount.destroy 仍按其合同
        // join 加载线程再清 SoulLink 资产。窗口未开 = null,frameSink 不动。
        modelPipeline?.sinkForTeardown()?.let { restored -> host?.frameSink = restored }
        modelPipeline = null
        // 大脑半场:取消录音/关闭会话(内部 interrupt),再取消协程域
        brainHost?.close()
        brainHost = null
        companionHost = null  // 无 close 面(init 装配/apply 入口;scope=mainScope 一并取消)
        // 阶段4 S5:动作/表情控制面收口(仅闭包持有 assets/prefs,无引擎资源)
        motionControl = null
        mainScope.cancel()
        // stop() 内部先主线程 sink.destroy(Filament 渲染半场)→ XR 线程退出 → nativeStop
        host?.stop()
        host = null
        stereoRenderer = null
        // §10 #9 顺序:XrStereoRenderer(经 sink.destroy)→ mount(模型资产)→ engine
        // (mount.destroy 先 join 在途后台加载线程再清 Filament 资产,XrAvatarMount
        // 合同;销毁序不被后台加载破坏)
        mount?.destroy()
        mount = null
        mapping = null
        commands = null
        interaction = null
        // 面板 POC:装配缝自清(stop() 内已 quiesce 停写;静态根不留引用链)
        OpenXrHost.uiPanelListener = null
        uiPanel = null
        pickerProbe = null
        documentImporter = null
        engine?.let { eng ->
            try {
                eng.destroy()
            } catch (t: Throwable) {
                Log.e(TAG, "engine.destroy 异常", t)
            }
        }
        engine = null
        super.onDestroy()
    }

    companion object {
        private const val DEFAULT_EYE_RENDER_SCALE = 0.9f
        private const val DEFAULT_EYE_MSAA = 2
        private const val TAG = "AvatarXR"

        /** XR_CMD 广播 action。 */
        const val ACTION_XR_CMD = "com.neethu.aiavatar_xr.XR_CMD"

        /** 从手机 demo 的同名资源打包，避免在仓库维护两份 VRM。 */
        const val VRM_ASSET = "vrms/Doubao_SideSweptBob_BlackHair_ARKit52_v4.vrm"

        /** VRMA idle 库选曲:animations/01_待机与站姿/Neutral Idle.vrma(原地中立待机)。 */
        const val IDLE_ASSET = "animations/Neutral Idle.vrma"

        /**
         * 待机动作持久化键(demo_settings;手机端正本 app LlmActionCatalog
         * .KEY_IDLE_ANIMATION:7 同名键,XR 侧常量本地声明,不 import :app)。
         * 值 = 带 animations/ 前缀的 assets 相对路径(XR 侧口径,与手机端不带
         * 前缀的 relativePath 不同;口径注见 [loadIdleAsset] KDoc)。
         */
        private const val IDLE_ANIMATION_PREF_KEY = "ai_idle_animation"

        /**
         * 走动步态(手机端默认走步正本 app SceneMetaParser.DEFAULT_WALK_CLIP:124,
         * 同一文件经 build.gradle.kts copyXrAvatar 打进 xrapp assets;无步态 =
         * walkToStage/comeToUser NO_GAIT 拒绝)。
         */
        const val WALK_GAIT_ASSET = "animations/Female Normal Walk.vrma"

        /** 步态自然速度标定(手机端 SceneMetaParser.DEFAULT_WALK_BASE_SPEED:125,m/s)。 */
        const val WALK_GAIT_BASE_SPEED = 1.22f

        /** 出生点:用户前方 1.5 m(STAGE 空间,−Z 为用户前方,地面 y=0)。 */
        const val SPAWN_METERS_X = 0f
        const val SPAWN_METERS_Z = -1.5f

        /** 状态打点周期(STATUS 行:idle/choreo 探针计数/地面快照)。 */
        const val STATUS_PERIOD_MS = 5_000L

        private const val MIC_PERM_REQUEST = 1001
    }
}
