package com.neethu.aiavatar_xr

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.widget.TextView
import com.google.android.filament.Engine
import com.google.android.filament.utils.Utils
import com.neethu.avatarxr.OpenXrHost
import com.neethu.avatarxr.XrFrame
import com.neethu.corelib.AvatarConfig
import com.neethu.corelib.xr.XrAvatarMount
import com.neethu.corelib.xr.XrRenderTimings
import com.neethu.corelib.xr.XrStereoFrame
import com.neethu.corelib.xr.XrStereoRenderer
import com.neethu.corelib.xr.XrWorldMapping

/**
 * S0.3 宿主(docs/xr-openxr-feasibility.md §6 S0.3:挂真渲染器):
 * - C1:onReady(主线程)用 XR 线程 EGLContext 建共享组引擎
 *   (`Engine.Builder.sharedContext`)→ [XrAvatarMount.create] 以 XR 模式拉起
 *   SoulLinkRenderer(ModelViewer 主构造不绑视图,§3.2);
 * - 挂 VRM(豆包人物+弹簧骨+表情)+ VRMA idle(Neutral Idle),同步加载;
 * - 等身(§3.4):k=mount.loadAvatarFromAssets 实测(hipsRenderScaleK),
 *   s=1/k 构造 [XrWorldMapping];出生点=STAGE 空间用户前方 1.5 m(a=(0,0,−1.5)、
 *   θ=0、w₀=(0,0,0)、地面 y=0),模型面朝 +Z=面向用户;近远平面 n=0.05/s、
 *   f=100/s 由映射自算;
 * - 透明背景(§3.3 路线 A):mount.applyTransparentSkybox(skybox 0,0,0,0)+
 *   XrStereoRenderer 的 View OPAQUE 清屏+关后处理;层标志
 *   XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT 由 :avatar-xr 置
 *   (不置 UNPREMULTIPLIED);
 * - 帧管线(§3.2):XR 线程 begin → 主线程 [MainSink](tick 槽=XrAvatarMount.tick
 *   → 双眼相机 → modelViewer.renderer 渲左/右 → flushAndWait)→ XR 线程
 *   release+endFrame;
 * - 风险 #8 探针:[choreoProbe] 用与 FaceDriver 完全相同的机制
 *   (Choreographer.getInstance().postFrameCallback 自循环,FaceDriver.kt:92-104)
 *   在沉浸会话期间计数,验证沉浸态 Choreographer 是否照常回调(口型驱动前提)。
 */
class MainActivity : Activity() {

    private var host: OpenXrHost? = null
    private var stereoRenderer: XrStereoRenderer? = null
    private var mount: XrAvatarMount? = null
    private var engine: Engine? = null
    private var statusView: TextView? = null
    private var mapping: XrWorldMapping? = null

    /** XR_CMD 调试通道(§4.4):place=把虚拟人重新放到「当前头部前方 1.5 m」。
     *  @Volatile:broadcast receiver(UI 线程)写,MainSink 消费。 */
    @Volatile private var pendingPlace = false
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
            Log.i(
                "AvatarXR",
                "STATUS: idlePlaying=${m?.idlePlaying} choreoFrames(5s)=$choreoFrames"
            )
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
            text = "AIAvatarXR S0.3\nSoulLinkRenderer+VRM(MToon),状态见 logcat tag=AvatarXR"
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

        host = OpenXrHost(this, object : OpenXrHost.Listener {
            override fun onLog(line: String) {
                Log.i("AvatarXR", "host: $line")
            }

            override fun onReady(info: OpenXrHost.SessionInfo) {
                // 已在主线程(OpenXrHost 经 mainHandler 投递)
                try {
                    setupRenderer(info)
                } catch (t: Throwable) {
                    Log.e("AvatarXR", "渲染器初始化失败", t)
                    statusView?.text = "S0.3 渲染器初始化失败:\n${t.message}\n详见 logcat"
                }
            }

            override fun onFatal(error: String) {
                // 失败给明确原因再退出(docs §8:不要静默黑屏)
                Log.e("AvatarXR", "FATAL: $error")
                runOnUiThread {
                    statusView?.text = "XR 启动失败:\n$error\n详见 logcat tag=AvatarXR"
                }
                // 不立即 finish():保留失败原因在屏幕上便于头显现场查看
            }
        })
        host?.start()

        // §4.4 XR_CMD 广播调试通道(am start 会闪断沉浸会话,一律走广播):
        //   adb shell am broadcast -a com.neethu.aiavatar_xr.XR_CMD --es cmd place
        xrCmdReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.getStringExtra("cmd")) {
                    "place" -> { pendingPlace = true; Log.i("AvatarXR", "XR_CMD: place 收到") }
                    "opaque" -> {
                        // 诊断 A/B:切换 alpha 混合层 ↔ 不透明层,验证 ATW 行为
                        opaqueLayer = !opaqueLayer
                        host?.setOpaqueLayer(opaqueLayer)
                        Log.i("AvatarXR", "XR_CMD: opaque 切换为 $opaqueLayer" +
                            "(true=不透明层,透视会被盖住)")
                    }
                    else -> Log.i("AvatarXR", "XR_CMD: 未知命令 ${intent?.getStringExtra("cmd")}")
                }
            }
        }
        registerReceiver(xrCmdReceiver, IntentFilter("com.neethu.aiavatar_xr.XR_CMD"))
    }

    /**
     * S0.3 接线(主线程):共享上下文引擎 → XrAvatarMount(VRM+idle+等身标定) →
     * XrStereoRenderer(hostScene/hostRenderer 注入)→ RT 池 → 数值自检 → 交帧。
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

        // 真渲染器挂载(GlbMorphPatcher/MToon/弹簧骨/表情绑定在 loadModel 管线内):
        // 返回实测 k/s(§3.4 等身链),据此构造映射
        val tSetup0 = System.nanoTime()
        // 诊断旋钮(intent extra,S0.3 实验矩阵;默认全开=交付形态):
        //   spring=0/1 弹簧骨, idle=0/1 VRMA idle+呼吸, frames=真实帧探针数
        val springOn = intent.getIntExtra("spring", 1) == 1
        val idleOn = intent.getIntExtra("idle", 1) == 1
        val collidersOn = intent.getIntExtra("colliders", 1) == 1
        val subHz = intent.getFloatExtra("subhz", 45f)
        Log.i("AvatarXR", "KNOBS: spring=$springOn idle=$idleOn breath=$idleOn colliders=$collidersOn subhz=$subHz sharedEngine=$sharedEngine")
        val avatarMount = XrAvatarMount.create(
            applicationContext, eng, AvatarConfig(
                enableSpringBone = springOn,
                springSubstepTargetHz = subHz,
                springCollidersEnabled = collidersOn,
            ))
        mount = avatarMount
        val avatarInfo = avatarMount.loadAvatarFromAssets(VRM_ASSET)
        avatarMount.setBreathEnabled(idleOn)
        val tLoaded = System.nanoTime()
        val idleOk = idleOn && avatarMount.setIdleAnimationFromAssets(IDLE_ASSET)
        avatarMount.applyTransparentSkybox()
        Log.i("AvatarXR", "TIMING: mount.create+loadModel=%.1fs".format(
            (tLoaded - tSetup0) / 1e9))

        // 探针只观察正常 acquire/wait 后的真实帧，不能在装配期直接写 image 0。
        val probeFrames = intent.getIntExtra("frames", 0).coerceAtLeast(0)
        avatarMount.onFpsUpdated = { fps -> Log.i("AvatarXR", "AVATAR-FPS: $fps") }

        // §3.4 等身映射:s=1/k;出生点=用户前方 1.5 m、面向用户(模型面 +Z,
        // STAGE −Z 为用户前方 → 放置点 a=(0,0,−1.5)、θ=0,落在世界原点 w₀);
        // STAGE 地面 y=0 → worldFloorY=0;近远平面 n=0.05/s、f=100/s 映射自算
        val worldMapping = XrWorldMapping(
            unitCubeScaleK = avatarInfo.hipsRenderScaleK,
            placementMetersX = SPAWN_METERS_X,
            placementMetersZ = SPAWN_METERS_Z,
            placementYawRadians = 0f,
            worldOriginX = 0f, worldFloorY = 0f, worldOriginZ = 0f,
        )
        mapping = worldMapping
        Log.i("AvatarXR", (
            "MAPPING: k=%.4f s=%.4f spawn=(%.1f,%.1f)m " +
                "near=%.4fu far=%.2fu"
            ).format(
                avatarInfo.hipsRenderScaleK, worldMapping.metersPerWorldUnit,
                SPAWN_METERS_X, SPAWN_METERS_Z,
                worldMapping.nearPlaneWorldUnits(), worldMapping.farPlaneWorldUnits()))

        val renderer = XrStereoRenderer(
            engine = eng,
            assetContext = applicationContext,
            mapping = worldMapping,
            log = { line -> Log.i("AvatarXR", line) },
            hostScene = avatarMount.scene,        // S0.3:双眼渲 SoulLink 场景
            hostRenderer = avatarMount.renderer,  // §3.2:modelViewer.renderer 照常渲
            swapchainColorFormat = info.colorFormat,  // 导入格式跟随协商结果(§3.3)
        )
        stereoRenderer = renderer
        renderer.initialize(info.leftEye.width, info.leftEye.height)
        renderer.attachEyeTargets(0, info.leftEye.width, info.leftEye.height, info.leftEye.textureIds)
        renderer.attachEyeTargets(1, info.rightEye.width, info.rightEye.height, info.rightEye.textureIds)

        // C5:双眼 View 挂进 SoulLinkRenderer(观感设置对两眼同步应用)
        avatarMount.attachEyeViews(renderer.eyeViews)
        // Pico 双眼阴影会增加渲染负载；默认关闭，可用 --ei shadow 1 对照。
        if (intent.getIntExtra("shadow", 0) == 0) {
            renderer.eyeViews.forEach { it.setShadowingEnabled(false) }
            Log.i("AvatarXR", "KNOBS: eye shadows disabled")
        }

        // C2:tick 槽 = XrAvatarMount.tick(= SoulLinkRenderer.tick,含动画/idle/
        // 弹簧骨/表情;XR 模式无 Choreographer 自投递,一帧只算一遍)
        renderer.tickHandler = { t -> avatarMount.tick(t) }

        // 数值断言(装配期自检,不依赖佩戴):合成帧跑位姿/投影/映射/渲染面状态
        val selfTestPass = renderer.selfTest()
        Log.i("AvatarXR", "SELF-TEST: ${if (selfTestPass) "PASS" else "FAIL"}")

        host?.frameSink = MainSink(
            renderer, avatarMount, probeFrames, avatarInfo.metersPerWorldUnit)
        Log.i("AvatarXR", "S0.3 渲染器就绪:格式=0x${info.colorFormat.toString(16)} " +
            "眼=${info.leftEye.width}x${info.leftEye.height} 图像数=${info.leftEye.textureIds.size} " +
            "idle=$idleOk mtoon=${avatarInfo.mtoonActive}")
        statusView?.text = "S0.3 就绪\nk=${avatarInfo.hipsRenderScaleK} s=${avatarInfo.metersPerWorldUnit}"
    }

    /**
     * 主线程渲染面(§3.2):XrFrame → corelib XrStereoFrame → renderFrame。
     * renderFrame 内部已含 flushAndWait(返回即 GPU 完成),满足 S0 同步等级 ①。
     */
    private inner class MainSink(
        private val renderer: XrStereoRenderer,
        private val avatarMount: XrAvatarMount,
        private val probeFrames: Int,
        private val metersPerWorldUnit: Float,
    ) : OpenXrHost.XrFrameSink {

        // 首帧重锚(2026-11-09):STAGE 原点是 guardian 中心而非用户所在位,固定
        // 出生点会落到桌后/家具里。以头部实测位姿把虚拟人生在「用户前方 1.5 m、
        // 面向用户」。sink 接上时 XR 循环已跑过若干帧(模型加载期 frameSink 未接,
        // 帧序号远大于 1),故用标志位而非 frameIndex 判首帧。
        private var reanchored = false
        private var renderedOnce = false
        private var probeFrameCount = 0
        private var probeStartNanos = 0L
        private val probeHipsStart = FloatArray(3)
        private var probeTickNs = 0L
        private var probeCpuNs = 0L
        private var probeGpuNs = 0L

        override fun onXrFrame(frame: XrFrame): OpenXrHost.SinkResult {
            if (!reanchored || pendingPlace) {
                reanchored = true
                pendingPlace = false
                reanchorNow(frame.leftPoses)
            }
            val stereo = XrStereoFrame(
                frameIndex = frame.frameIndex,
                frameTimeNanos = System.nanoTime(),  // 主线程时钟基(tick 槽用)
                leftPose = frame.leftPoses,
                rightPose = frame.rightPoses,
                fovs = frame.fovs,
                leftImageIndex = frame.leftImageIndex,
                rightImageIndex = frame.rightImageIndex,
            )
            if (probeFrames > 0 && probeFrameCount == 0) {
                avatarMount.hipsWorldProbe(probeHipsStart)
                probeStartNanos = stereo.frameTimeNanos
            }
            val timings = renderer.renderFrame(stereo)
            if (timings.rendered && !renderedOnce) {
                renderedOnce = true
                Log.i("AvatarXR", "FIRST-FRAME: idlePlaying=${avatarMount.idlePlaying}")
            }
            recordFrameProbe(timings)
            return OpenXrHost.SinkResult(
                tickNs = timings.tickNs,
                cpuNs = timings.cameraNs + timings.cpuNs,
                gpuNs = timings.gpuNs,
                ok = timings.rendered,
                detail = if (timings.rendered) null else "双眼图像未完成渲染，不提交投影层",
            )
        }

        /** 只累计已 acquire、渲染并完成 GPU 同步的帧；不另行生成或写入眼图像。 */
        private fun recordFrameProbe(timings: XrRenderTimings) {
            if (!timings.rendered || probeFrameCount >= probeFrames) return
            probeFrameCount++
            probeTickNs += timings.tickNs
            probeCpuNs += timings.cameraNs + timings.cpuNs
            probeGpuNs += timings.gpuNs
            if (probeFrameCount != probeFrames) return
            val hips = FloatArray(3)
            avatarMount.hipsWorldProbe(hips)
            val dx = hips[0] - probeHipsStart[0]
            val dy = hips[1] - probeHipsStart[1]
            val dz = hips[2] - probeHipsStart[2]
            val distanceMeters = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz) * metersPerWorldUnit
            Log.i("AvatarXR", (
                "FRAME-PROBE: liveFrames=%d elapsed=%.2fs idlePlaying=%s " +
                    "hipsΔ=(%.4f,%.4f,%.4f)u(=%.4fm) " +
                    "avg tick=%.2fms cpu=%.2fms gpu=%.2fms"
                ).format(
                    probeFrameCount, (System.nanoTime() - probeStartNanos) / 1e9,
                    avatarMount.idlePlaying, dx, dy, dz, distanceMeters,
                    probeTickNs / probeFrameCount / 1e6,
                    probeCpuNs / probeFrameCount / 1e6,
                    probeGpuNs / probeFrameCount / 1e6))
        }

        /** 用当前左眼位姿重锚(首帧自动一次;之后经 XR_CMD place 随时触发)。 */
        private fun reanchorNow(lp: FloatArray) {
            val qx = lp[3]; val qy = lp[4]; val qz = lp[5]; val qw = lp[6]
            val yaw = Math.atan2(
                2.0 * (qw * qy + qx * qz), 1.0 - 2.0 * (qy * qy + qz * qz))
            mapping?.reanchorFromHead(lp[0], lp[2], yaw.toFloat())
            Log.i("AvatarXR", String.format(
                "REANCHOR: head=(%.3f,%.3f)m yaw=%.1f° -> a=(%.3f,%.3f)m θ=%.1f°",
                lp[0], lp[2], Math.toDegrees(yaw),
                mapping?.placementMetersX ?: 0f, mapping?.placementMetersZ ?: 0f,
                Math.toDegrees((mapping?.placementYawRadians ?: 0f).toDouble())))
        }

        override fun destroy() {
            // §10 #9 Filament 半场:RT/导入纹理/View 先于 XR 侧 xrDestroySwapchain
            renderer.destroy()
        }
    }

    override fun onDestroy() {
        Log.i("AvatarXR", "MainActivity onDestroy")
        xrCmdReceiver?.let { unregisterReceiver(it) }
        xrCmdReceiver = null
        handler.removeCallbacks(statusTicker)
        Choreographer.getInstance().removeFrameCallback(choreoProbe)
        // stop() 内部先主线程 sink.destroy(Filament 渲染半场)→ XR 线程退出 → nativeStop
        host?.stop()
        host = null
        stereoRenderer = null
        // §10 #9 顺序:XrStereoRenderer(经 sink.destroy)→ mount(模型资产)→ engine
        mount?.destroy()
        mount = null
        mapping = null
        engine?.let { eng ->
            try {
                eng.destroy()
            } catch (t: Throwable) {
                Log.e("AvatarXR", "engine.destroy 异常", t)
            }
        }
        engine = null
        super.onDestroy()
    }

    companion object {
        /** 从手机 demo 的同名资源打包，避免在仓库维护两份 VRM。 */
        const val VRM_ASSET = "vrms/Doubao_SideSweptBob_BlackHair_ARKit52_v4.vrm"

        /** VRMA idle 库选曲:animations/01_待机与站姿/Neutral Idle.vrma(原地中立待机)。 */
        const val IDLE_ASSET = "animations/Neutral Idle.vrma"

        /** 出生点:用户前方 1.5 m(STAGE 空间,−Z 为用户前方,地面 y=0)。 */
        const val SPAWN_METERS_X = 0f
        const val SPAWN_METERS_Z = -1.5f

        /** 状态打点周期(STATUS 行:idle/choreo 探针计数)。 */
        const val STATUS_PERIOD_MS = 5_000L
    }
}
