package com.neethu.corelib.xr

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.SurfaceView
import com.google.android.filament.Engine
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.View
import com.google.android.filament.gltfio.FilamentAsset
import com.neethu.corelib.AvatarActor
import com.neethu.corelib.AvatarConfig
import com.neethu.corelib.CameraShot
import com.neethu.corelib.WalkFinished
import com.neethu.corelib.WalkPhase
import com.neethu.corelib.WalkSnapshot
import com.neethu.corelib.WalkStartResult
import com.neethu.corelib.internal.SoulLinkRenderer
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * XR 模式真渲染器挂载缝（docs/xr-openxr-feasibility.md §6 S0.3、§4.2 C1/C2）。
 *
 * [SoulLinkRenderer]（internal）是手机端 AvatarController 背后的渲染引擎；
 * XR 宿主（:xrapp）经本公共桥以 **XR 模式** 拉起它并把 VRM 挂进 OpenXR
 * 双眼渲染:
 * - C1:宿主把 `Engine.Builder().sharedContext(eglContext).build()` 的共享
 *   上下文引擎注入进来；SoulLinkRenderer 的 ModelViewer 走 (engine, uiHelper)
 *   主构造**不绑视图**（无 detach listener、无显示 SwapChain），渲染由 XR 渲染层
 *   （[XrStereoRenderer]，传 [scene] 与 [renderer]）用 modelViewer.renderer 照常渲。
 * - C2:帧驱动调 [tick]（= SoulLinkRenderer.tick，§3.2 主线程模拟位）;XR 模式
 *   不再自投递 Choreographer，一帧只算一遍。
 * - 等身（§3.4）:[loadAvatarFromAssets] 返回实测标定 k（hipsRenderScaleK，
 *   s = 1/k），宿主据此构造 [XrWorldMapping]（近远平面 n=0.05/s、f=100/s 由
 *   映射自算）。模型本体由 [loadAvatarFromAssets] 落地在 w₀=世界原点（包围盒
 *   最低点 y=0、水平中心 x/z=0）、面朝 +Z（手机端管线原样），「出生点=STAGE
 *   空间用户前方 1.5 m」由映射的放置点参数表达（a=(0,0,−1.5)、θ=0、
 *   w₀=(0,0,0)），落地之外模型不需要自己的世界变换。
 *
 * 所有权与销毁序（§10 #9）:本桥拥有 SoulLinkRenderer 及其 ModelViewer 资产，
 * **不拥有 engine**。[destroy] 只清 Filament 侧资产；宿主顺序 = 停 XR 循环 →
 * [XrStereoRenderer.destroy] → [destroy] → engine.destroy() → xrDestroySwapchain。
 *
 * 生命周期注:XR 宿主**不要**把本桥挂进 Lifecycle（startRendering 的
 * Choreographer 自投递在 XR 模式已被禁用，重复 start 也无副作用，但挂载无意义）。
 *
 * C4/C6 帧侧（docs/xr-openxr-feasibility.md §4.2、§5）：[bindStereoRenderer]
 * 把每帧双眼位姿接进头部位姿源（对视链路看用户眼睛 + 手柄相对方向头部化 +
 * reanchorToHead/comeToUser/walkToStage 的「用户在哪」数据源），并取得
 * STAGE 米↔世界单位映射；[setVirtualFloor]/[walkToStage]/[comeToUser]/
 * [reanchorToHead]/[virtualFloorYStage]/[isWalking] 为公共走动与虚拟地面
 * 面（契约 A，xrapp 宿主调用；全部主线程）。装配序：create → loadAvatar
 * → 宿主建 XrWorldMapping/XrStereoRenderer → [bindStereoRenderer] →
 * setWalkGait（走动步态）→ setVirtualFloor。
 */
class XrAvatarMount private constructor(
    /** SoulLinkRenderer 的 assets 上下文（VRM/VRMA/IBL 都从 APK assets 读）。 */
    context: Context,
    /** C1:共享 EGL 组引擎（宿主建，宿主毁）。 */
    engine: Engine,
    /** 头像配置;内部强制 enableTouch=false（XR 无触摸，且主构造 ModelViewer
     *  的 gestureDetector 未初始化）。 */
    private val config: AvatarConfig,
    animationFrameStride: Long,
    mtoonOutlinesEnabled: Boolean,
) : AvatarActor {

    /**
     * C3 正式化前的权宜:SoulLinkRenderer 构造签名要求 SurfaceView（手机端
     * 触摸/尺寸载体），XR 模式只用到 `context.assets` 与无触摸路径。这里给
     * 一个**永不挂窗**的空 SurfaceView——View 生命周期零参与（无 Surface、
     * 无 UiHelper 绑定、无 detach listener）。
     */
    private val mountSurfaceView = SurfaceView(context)

    private val soulLink = SoulLinkRenderer(
        context,
        mountSurfaceView,
        config.copy(enableTouch = false),
        engine,
        xrMode = true,
    )

    init {
        // §7 退路第 2 档(docs/xr-openxr-feasibility.md:278)。2026-11-09 五轮启用:
        // 与 renderScale 0.8 合计把 endFrame 压回 vsync 窗口(转头抖动修复,
        // 详见 xr_swapchain.cpp 注释)。当时对它的「弹簧爆轨」指控出自叠影时代,
        // 已被清屏修复洗清。仅 XR 桥生效;手机端默认 1=每帧,行为不变。
        soulLink.springStride = 2L
        soulLink.tickStride = animationFrameStride
        soulLink.xrMtoonOutlinesEnabled = mtoonOutlinesEnabled
        Log.i("AvatarXR",
            "springStride=2 tickStride=$animationFrameStride substepHz=${config.springSubstepTargetHz} " +
                "colliders=${config.springCollidersEnabled} mtoonOutlines=$mtoonOutlinesEnabled")
        // walkToStage(turnToUserAfter)/comeToUser 的「到达后面向用户」转身钩:
        // 到达事件在 tick 主线程回调,转身（LocomotionEngine.startTurnTo）同线程
        // 直接发起;host 的 onWalkFinished 在钩后照常外流(不被本桥吞掉)。
        // ⚠因此带 turnToUserAfter 的走动宿主会收到两次回调(到达瞬间=转身仅
        // 发起;转身完成=第二次 arrived=true),语义见 onWalkFinished KDoc。
        soulLink.onWalkFinished = { finished ->
            if (pendingTurnToUser) {
                pendingTurnToUser = false
                if (finished.arrived) turnToFaceUser()
            }
            onWalkFinished?.invoke(finished)
            // AvatarActor 面（orchestrator 消费：WalkArrived/WalkInterrupted 事件
            // 与 P2 续腿 relay），与宿主回调同一条到达流
            _walkFinished.tryEmit(finished)
        }
    }

    /** walkToStage/comeToUser 请求的到达转身（WalkFinished 消费一次）。 */
    private var pendingTurnToUser = false

    /** [AvatarActor.walkFinished] 背后的流（onWalkFinished 回调同源，主线程发射）。 */
    private val _walkFinished = MutableSharedFlow<WalkFinished>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * 走动完成外流（到达/被打断;[WalkFinished.arrived]=true = 到达）。主线程
     * 回调（与手机端 onWalkFinished 同线程语义）。
     *
     * ⚠[walkToStage]/[comeToUser] 带 `turnToUserAfter=true` 时,一次走动会触发
     * **两次**回调（评审 #2 定案的时序）:
     * 1. **走动到达瞬间**——此刻「面向用户」的转身只是被**发起**
     *    （soulLink.turnTo 置 TURNING）,尚未转到位;
     * 2. **转身完成**——LocomotionEngine 到达再发一次
     *    `WalkFinished(arrived=true)`（同位置,朝向已面向用户）。
     * 两次均 arrived=true,宿主按先后次序区分;要「只收一次」由宿主侧自行过滤
     * 第二次（本桥不吞不滤,两条都是真实事件）。`turnToUserAfter=false` 的普通
     * 走动恒一次回调。边沿:转身被拒（turnTo 返回 false,如定姿中）不会有第二
     * 次回调,只收到第 1 次。
     */
    var onWalkFinished: ((WalkFinished) -> Unit)? = null

    /** 等身/落地实测结果（[loadAvatarFromAssets] 返回）。 */
    class MountInfo(
        /** 实测 k（transformToUnitCube 缩放系数，hips 链口径;世界单位/米）。 */
        val hipsRenderScaleK: Float,
        /** 实测 s = 1/k（米/世界单位）。 */
        val metersPerWorldUnit: Float,
        /** 落地抬升（世界单位）:把包围盒最低点抬到世界 y=0（STAGE 地面映射位）。 */
        val rootLiftWorldUnits: Float,
        /** 根变换缩放口径的 k（交叉验证 hips 链口径;两口径通常相等）。 */
        val rootScaleK: Float,
        /** MToon 材质换装是否生效（GlbMorphPatcher 权重补丁无条件先跑）。 */
        val mtoonActive: Boolean,
    )

    /** FPS 上报（tick 驱动的滑动窗口，与手机端 onFpsUpdated 同源）。 */
    var onFpsUpdated: ((Int) -> Unit)?
        get() = soulLink.onFpsUpdated
        set(value) { soulLink.onFpsUpdated = value }

    /** ModelViewer 场景（喂 [XrStereoRenderer] 的 hostScene）。 */
    val scene: Scene get() = soulLink.xrFilamentScene

    /** ModelViewer renderer（喂 [XrStereoRenderer] 的 hostRenderer，§3.2）。 */
    val renderer: Renderer get() = soulLink.xrFilamentRenderer

    /**
     * 加载 VRM（同步，手机端 loadModel 同一条管线:GlbMorphPatcher 权重补丁 →
     * GlbBoneCuller → [autoRenderMode] 检出 MToon → GlbMToon.patchGlb +
     * MToonApplier 换装 → transformToUnitCube → 表情/弹簧骨/视线/呼吸绑定 →
     * VRM0 翻转）。随后落地:
     * - 变换 commit（hipsRenderScaleK 的「运行帧」前提）;
     * - 根变换 Y 抬升 = k·halfExtent.y，包围盒最低点落到世界 y=0（地面）;
     * - 根变换 x/z 平移把包围盒水平中心归到 w₀=(0,0,0)——transformToUnitCube
     *   用上游默认 centerPoint=(0,0,−4)（1.68.3 ModelViewer.kt:470
     *   kDefaultObjectPosition）会把 bbox 中心放在世界 (0,0,−4)，不归零则
     *   「出生点=用户前方 1.5 m」几何断裂（模型比放置点远 4 个世界单位）;
     * - 实测 k 交叉对拍（hips 链 vs 根变换）。
     *
     * @throws IllegalStateException 加载失败（宿主决定降级/退出）。
     */
    fun loadAvatarFromAssets(assetsPath: String): MountInfo {
        soulLink.loadModel(assetsPath, autoRenderMode = true)
        // manager 在 loadModel 中创建；构造期设置会因 manager=null 被静默丢弃。
        soulLink.springSubstepTargetHz = config.springSubstepTargetHz
        soulLink.springCollidersEnabled = config.springCollidersEnabled
        soulLink.commitXrLoadTransforms()

        // ── 落地:Y 抬升到地面 + x/z 锚定到 w₀ ─────────────────────────────
        // transformToUnitCube 后 world_p = T + k·p（绕 Y 旋转不改 Y；VRM0 的
        // Y-180 翻转已含在根变换现值里）。世界最低点 = T.y + k·(centerY −
        // halfExtentY)；要求其 = 0 → 抬升 L = −worldFeetY。同理 bbox 水平
        // 中心 = T.x/z + k·center[x/z] → 归到 w₀ 的 x/z（0）：上游默认
        // centerPoint=(0,0,−4) 使 bbox 中心落在世界 (0,0,−4)，只抬 Y 不锚
        // x/z 会让模型比出生点远 4 个世界单位（出生点几何断裂）。
        // 两步都直接读根变换现值反解平移（不假设 transformToUnitCube 的内部形式）。
        val asset = soulLink.xrFilamentAsset
            ?: error("loadModel 成功但 asset 为空: $assetsPath")
        val tm = engine().transformManager
        val rootInst = tm.getInstance(asset.root)
        require(rootInst != 0) { "VRM root 无 TransformManager 组件: $assetsPath" }
        val mat = FloatArray(16)
        tm.getTransform(rootInst, mat)
        val rootK = sqrt(mat[0] * mat[0] + mat[1] * mat[1] + mat[2] * mat[2])
            .takeIf { it > 1e-6f } ?: 1f
        val bbox = asset.boundingBox
        val worldFeetY = mat[13] + rootK * (bbox.center[1] - bbox.halfExtent[1])
        val lift = -worldFeetY
        val anchorX = -(mat[12] + rootK * bbox.center[0])
        val anchorZ = -(mat[14] + rootK * bbox.center[2])
        if (lift != 0f || anchorX != 0f || anchorZ != 0f) {
            mat[12] += anchorX
            mat[13] += lift
            mat[14] += anchorZ
            tm.setTransform(rootInst, mat)
        }

        // ── 等身标定实测（§3.4 s=1/k）────────────────────────────────────
        val hipsK = soulLink.hipsRenderScaleK()
        val info = MountInfo(
            hipsRenderScaleK = hipsK,
            metersPerWorldUnit = if (hipsK > 1e-6f) 1f / hipsK else 1f,
            rootLiftWorldUnits = lift,
            rootScaleK = rootK,
            mtoonActive = soulLink.isMtoonActive,
        )
        Log.i(TAG, (
            "loadAvatar OK: $assetsPath k(hips)=%.4f k(root)=%.4f s=%.4f " +
                "lift=%.4fu(=%.3fm) anchorXZ=(%.4f,%.4f)u mtoon=%s " +
                "bboxHalfY=%.4f centerY=%.4f worldFeetY=%.4f"
            ).format(
                hipsK, rootK, info.metersPerWorldUnit, lift,
                lift * info.metersPerWorldUnit, anchorX, anchorZ, info.mtoonActive,
                bbox.halfExtent[1], bbox.center[1], worldFeetY))
        return info
    }

    /** 挂 VRMA idle 循环（assets 路径;立即起播，见 VrmaAnimationEngine.setIdleAnimation）。 */
    fun setIdleAnimationFromAssets(assetsPath: String): Boolean =
        soulLink.setVrmaIdleAnimation(assetsPath).also { ok ->
            Log.i(TAG, "setIdleAnimation($assetsPath): $ok")
        }

    // ── 加载后台化（S0 遗留 13/19;XRFeatureFlags.XR_BACKGROUND_LOAD 配置位,
    //    MainActivity.setupRenderer 调用点接线归装配波次）────────────────────

    /** 主线程回调 Handler（装配/契约 A 同线程;构造于主线程）。 */
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 加载互斥门（纯 JVM 可单测;同一挂载同一时刻只允许一个加载任务）。 */
    private val loadGate = XrAvatarLoadGate()

    /** 当前后台加载线程（兼容保留,现恒 null;[destroy] 收口用）。 */
    @Volatile private var loadThread: Thread? = null

    /** [destroy] 已执行标记:主线程队列中的加载任务据此跳过（防触碰已清资产）。 */
    @Volatile private var xrDestroyed = false

    /**
     * 加载 VRM（门控 + 主线程排队执行,回调交还装配权）。管线与
     * [loadAvatarFromAssets] **同一条**（GlbMorphPatcher → GlbBoneCuller →
     * MToon 检出换装 → transformToUnitCube → 落地/标定）。
     *
     * **线程边界（本方法的合同,2026-11-15 真机 SIGABRT 修订）**:
     * - Filament 1.68.3 线程契约禁止后台线程加载:gltfio
     *   `ResourceLoader.asyncBeginLoad` 经引擎 JobSystem 提交解码任务,非引擎
     *   线程 panic「This thread has not been adopted」（FEngine getState:334,
     *   AvatarXR-Load 线程 SIGABRT 实证;同线程 destroyModel/createAsset 均
     *   通过——引擎 API 本身是命令队列,唯 JobSystem 用户不可越线程,且
     *   filament-android 公开 API 无线程收养入口）。加载段因此收口主线程:
     *   本方法立即返回（门控语义不变）,GL 段经 [mainHandler] 排队执行;
     * - 加载期主线程被 GL 段占用,XR 循环同样无法出帧 = 既有同步路径行为
     *   （1.2~10.2 s 阻塞窗口）;加载窗口旗/帧闸/桥闸照常由宿主持有至回调,
     *   语义不因执行线程变化;
     * - [onResult] 始终主线程执行;`info` 非 null = 成功,`error` 非 null =
     *   失败（宿主决定降级/退出,不静默黑屏）;
     * - 互斥:[loadGate] 保证同一挂载同时只有一个加载任务;重复调用返回
     *   false 不排队;[destroy] 置位 [xrDestroyed],已排队任务跳过不再触碰
     *   Filament 资产（§10 #9 顺序不被破坏）。
     *
     * @return false = 已有加载在进行（本次拒绝）。
     */
    fun loadAvatarFromAssetsAsync(
        assetsPath: String,
        onResult: (info: MountInfo?, error: Throwable?) -> Unit,
    ): Boolean {
        if (!loadGate.tryBegin()) {
            Log.w(TAG, "loadAvatarFromAssetsAsync refused: 已有加载在进行($assetsPath)")
            return false
        }
        Log.i(TAG, "loadAvatarFromAssetsAsync: 主线程排队加载 $assetsPath" +
            "（加载窗口 XR 保节拍交透视;Filament 线程契约禁背景 GL）")
        mainHandler.post {
            if (xrDestroyed) {
                loadGate.markFinished()
                Log.w(TAG, "loadAvatarFromAssetsAsync: 任务执行前已 destroy,跳过 $assetsPath")
                return@post
            }
            var info: MountInfo? = null
            var error: Throwable? = null
            try {
                info = loadAvatarFromAssets(assetsPath)
            } catch (t: Throwable) {
                error = t
                Log.e(TAG, "loadAvatarFromAssetsAsync: 加载失败 $assetsPath", t)
            } finally {
                loadGate.markFinished()
                // 装配序后续步——建 mapping/renderer/frameSink 等——全部移入
                // 此回调,时序与同步版逐位一致。
                onResult(info, error)
            }
        }
        return true
    }

    /** 静态隔离实验同时关闭程序化呼吸，避免 idle=0 仍有骨骼运动。 */
    override fun setBreathEnabled(enabled: Boolean) = soulLink.setBreathEnabled(enabled)

    /** idle 是否在播（真机日志判据）。 */
    val idlePlaying: Boolean get() = soulLink.vrmaIdlePlaying

    /**
     * 诊断:当前 hips 世界平移（世界单位），写入 [out]（[x,y,z]）。装配期合成
     * 帧探针用——两采样点位移 ≠ 0 = VRMA idle 真在驱动骨骼。采样前须 commit
     * （本方法内部先 commit）。
     *
     * ⚠配套探针必须走「合成帧全管线」（渲染配对）:纯 tick 无渲染的循环对本
     * 模型弹簧链会触发 Animator.updateBoneMatrices 的 native 段错误（2026-11-09
     * 真机实证，10.vrm 61 链;交付管线 tick+render 配对不受影响）。
     */
    fun hipsWorldProbe(out: FloatArray) {
        soulLink.commitXrLoadTransforms()
        soulLink.hipsWorldTranslationForXr(out)
    }

    /** C5:双眼 View（左→右）写入并重推全套观感（路线 A 的关后处理由
     *  XrStereoRenderer 置，本方法不改它）。 */
    fun attachEyeViews(views: List<View>) = soulLink.attachXrEyeViews(views, null)

    /** Overrides anti-aliasing for the eye views. One sample disables MSAA. */
    fun attachEyeViews(views: List<View>, msaaSamples: Int) =
        soulLink.attachXrEyeViews(views, msaaSamples)

    /** §3.3 透明背景:skybox (0,0,0,0)（View OPAQUE 清屏，层标志由宿主配置）。 */
    fun applyTransparentSkybox() = soulLink.applyXrTransparentSkybox()

    // ── C4 对视缝 + C6 虚拟地面/走动（契约 A + 装配缝,全部主线程）────────

    /**
     * 渲染层绑定装配点钩子（[bindStereoRenderer] 末尾、主线程回调一次）。
     * xrapp 装配波次经它在渲染器就位瞬间做档位装配（XrBrainHost.
     * armFrameSyncLevel:读 XRFeatureFlags.XR_FENCE_PIPELINE_LEVEL,成对写入
     * XrStereoRenderer.deferGpuWaitToXrThread 与 OpenXrHost.
     * crossThreadGpuWaiter——等级②两端必须同点决策,防「defer 开而等待器缺」
     * 的装配错误）。null = 无消费方（本钩子只旁路观察,不影响绑定语义）。
     */
    var onStereoBound: ((stereo: XrStereoRenderer) -> Unit)? = null

    /** C4 头部位姿源（[bindStereoRenderer] 建;null = 未绑定,走动/重锚不可用）。 */
    private var headPoseSource: XrHeadCameraPoseSource? = null

    /** STAGE 米↔世界单位映射（[bindStereoRenderer] 时从渲染层取同一实例）。 */
    private var worldMapping: XrWorldMapping? = null

    // 复用缓冲（契约 A 走动/重锚路径,主线程串行）
    private val stagePoint = FloatArray(3)
    private val headStage = FloatArray(7)
    private val headWorld = FloatArray(3)

    /**
     * 绑定 XR 立体渲染层（C4/C6 帧侧,装配期一次）：把 [XrStereoRenderer] 的
     * 每帧 [XrStereoFrame] 接进头部位姿源——
     * - 对视链路（cameraLookAt → FaceDriver GazeMode.CAMERA）在 XR 下看向
     *   用户眼睛;手柄相对方向 = 头部朝向相对;
     * - 运镜/剖切/景深/projectToScreen 停用（XRHeadCameraPoseSource 停用面）;
     * - 缓存 [XrStereoRenderer.mapping] 供 [setVirtualFloor]/[walkToStage]/
     *   [comeToUser]/[reanchorToHead] 的米↔世界单位换算。
     * 必须先于上述契约 A 方法调用（未绑定时它们安全拒绝并告警）。
     */
    fun bindStereoRenderer(stereo: XrStereoRenderer) {
        worldMapping = stereo.mapping
        // Set before the first XR tick, so disabled shadows never create the ground
        // or its directional shadow light.
        soulLink.xrShadowCatcherEnabled = stereo.shadowCatcherEnabled
        val source = XrHeadCameraPoseSource(stereo.mapping)
        headPoseSource = source
        soulLink.attachXrCameraPoseSource(source)
        stereo.onStereoFrame = { frame -> source.updateFromFrame(frame) }
        Log.i(TAG, "bindStereoRenderer: XR head pose source attached (C4), mapping k=${stereo.mapping.unitCubeScaleK}")
        // 装配点钩子（档位装配桥消费方;异常隔离——钩子故障不阻断渲染装配）。
        try {
            onStereoBound?.invoke(stereo)
        } catch (t: Throwable) {
            Log.e(TAG, "onStereoBound 装配钩子异常（继续绑定）", t)
        }
    }

    /**
     * 开/关虚拟地面（契约 A;docs/xr-openxr-feasibility.md §3.6）：放开
     * 「虚空行走」NO_SCENE 守卫 + 合成地板碰撞体（顶面=地面高）+ STAGE 安全区
     * 四面墙（WALL,把虚拟人挡在安全区内=不穿真家具）挂进 sceneCollision——
     * 走动的地面吸附/推离/墙滑/blocked 归因全复用现有链路。
     *
     * @param enabled            false = 关闭并清空碰撞世界。
     * @param boundsStageMeters  STAGE 米制 `[minX,minZ,maxX,maxZ]`;null = 无界
     *                           （Pico 常态 XR_SPACE_BOUNDS_UNAVAILABLE,只挂
     *                           地板不挂墙）。非法矩形（min≥max/非有限）等效 null。
     */
    fun setVirtualFloor(
        enabled: Boolean,
        boundsStageMeters: FloatArray?,
        floorOffsetStageMeters: Float = 0f,
    ) {
        armedFloorStageY = if (enabled) floorOffsetStageMeters else 0f
        armedBoundsStageMeters = if (enabled) boundsStageMeters?.copyOf() else null
        soulLink.setVirtualFloor(
            enabled = enabled,
            floorStageYMeters = floorOffsetStageMeters,
            boundsStageMeters = boundsStageMeters,
            mapping = worldMapping,
        )
        Log.i(TAG, "setVirtualFloor($enabled, bounds=${boundsStageMeters?.toList() ?: "null"} " +
            "floorY=${floorOffsetStageMeters}m)")
    }

    /** 当前虚拟地面 y（STAGE 米）;未开启 = null（契约 A）。STAGE 参考系地面
     *  恒 y=0,本值即开启标志。 */
    fun virtualFloorYStage(): Float? = soulLink.virtualFloorStageY

    // ── XR_CMD floor/scale 写入缝（批次一遗留 #3,全部主线程）──────────────
    //  XrCommands 的 floor ±cm / scale <f> 只记录待应用值的契约缺口在此收口;
    //  XrCommands.kt 的接线归下一波对话工位(notes 已写调用方式)。

    /** [setVirtualFloor]/[applyFloorOffsetCm] 缓存的地面高（STAGE 米,复设换算基准）。 */
    private var armedFloorStageY: Float = 0f

    /** [setVirtualFloor] 缓存的 bounds（复设沿用同一边界;null = 无界）。 */
    private var armedBoundsStageMeters: FloatArray? = null

    /**
     * 「虚拟人世界地面偏移」写入口（XR_CMD `floor ±cm` 的 corelib 收口）：
     * **只挪虚拟人,不动相机映射**——不能改 [XrWorldMapping.worldFloorY]
     * （它同时映射相机位姿,改它 = 整体平移,视觉无效,批次一遗留 #3 原结论）。
     * 两步联动:
     * 1. [setVirtualFloor] 复设:碰撞世界重挂,floorStageY = 新地面高（走动的
     *    地面吸附经 collisionFilter 跟随新碰撞地面,无第二次跳变）;
     * 2. 模型根平移 Y 按新旧地面差移动（米→世界单位经 [XrWorldMapping]）:
     *    站立态视觉即刻生效;走动帧由地面吸附接管同一高度。
     *
     * 偏移为**绝对值**（相对 STAGE 地面 y=0）,重复调用取差值移根,不叠加。
     * 主线程调用（契约 A 同线程纪律）。
     *
     * @param offsetCm 相对 STAGE 地面的偏移（厘米,正 = 抬高）。
     * @return false = 未绑映射 / 虚拟地面未开启（先用契约 A setVirtualFloor
     *         武装,见装配序）。
     */
    fun applyFloorOffsetCm(offsetCm: Float): Boolean {
        val mapping = worldMapping
        if (mapping == null) {
            Log.w(TAG, "applyFloorOffsetCm refused: bindStereoRenderer 未调用(无映射)")
            return false
        }
        if (!soulLink.virtualFloorEnabled) {
            Log.w(TAG, "applyFloorOffsetCm refused: 虚拟地面未开启(先 setVirtualFloor(true,..))")
            return false
        }
        if (!offsetCm.isFinite()) {
            Log.w(TAG, "applyFloorOffsetCm refused: 非有限偏移 $offsetCm")
            return false
        }
        val newFloorY = offsetCm / 100f
        val oldFloorY = armedFloorStageY
        setVirtualFloor(enabled = true, boundsStageMeters = armedBoundsStageMeters,
            floorOffsetStageMeters = newFloorY)
        shiftAvatarRootYWorldUnits(mapping.metersToWorldUnits(newFloorY - oldFloorY))
        Log.i(TAG, "applyFloorOffsetCm(%.1fcm): floorY=%.3fm(Δ%.3fm) 根平移 Y 已随移".format(
            offsetCm, newFloorY, newFloorY - oldFloorY))
        return true
    }

    /** 根变换平移列 Y 移动（世界单位;主线程,与 loadAvatarFromAssets 同一写点）。 */
    private fun shiftAvatarRootYWorldUnits(dyWorldUnits: Float) {
        if (dyWorldUnits == 0f) return
        val asset = soulLink.xrFilamentAsset
        if (asset == null) {
            Log.w(TAG, "shiftAvatarRootY refused: 模型未加载")
            return
        }
        val tm = engine().transformManager
        val rootInst = tm.getInstance(asset.root)
        if (rootInst == 0) {
            Log.w(TAG, "shiftAvatarRootY refused: VRM root 无 TransformManager 组件")
            return
        }
        val mat = FloatArray(16)
        tm.getTransform(rootInst, mat)
        mat[13] += dyWorldUnits
        tm.setTransform(rootInst, mat)
    }

    /**
     * 根节点水平传送回世界出生点 w₀ 并复位朝向(重新放置的传送半边,主线程):
     * 平移列 x/z 置为 [XrWorldMapping.worldOriginX/Z],Y 保持(地面/楼层偏移已
     * 烘在当前值里);3×3 旋转复位成「等比缩放 × 单位阵」(yaw 0=面向相机,与
     * 重锚后相机恒在世界 +Z 侧的出生不变量一致),已应用的 [applyAvatarScale]
     * 缩放取列向量模长保留。走动中不调用(reanchorToHead 已挡)。
     */
    private fun teleportAvatarRootToWorldOrigin() {
        val mapping = worldMapping ?: return
        val asset = soulLink.xrFilamentAsset
        if (asset == null) {
            Log.w(TAG, "teleportAvatarRoot refused: 模型未加载")
            return
        }
        val tm = engine().transformManager
        val rootInst = tm.getInstance(asset.root)
        if (rootInst == 0) {
            Log.w(TAG, "teleportAvatarRoot refused: VRM root 无 TransformManager 组件")
            return
        }
        val mat = FloatArray(16)
        tm.getTransform(rootInst, mat)
        val c0 = sqrt(mat[0] * mat[0] + mat[1] * mat[1] + mat[2] * mat[2])
        val scale = if (c0 > 1e-6f) c0 else 1f
        val keepY = mat[13]
        java.util.Arrays.fill(mat, 0f)
        mat[0] = scale; mat[5] = scale; mat[10] = scale; mat[15] = 1f
        mat[12] = mapping.worldOriginX
        mat[13] = keepY
        mat[14] = mapping.worldOriginZ
        tm.setTransform(rootInst, mat)
        Log.i(TAG, "REANCHOR: 根节点已传送回出生点 w₀=(%.2f,·,%.2f)u 并复位朝向".format(
            mapping.worldOriginX, mapping.worldOriginZ))
    }

    /**
     * 「模型根缩放」写入口（XR_CMD `scale <f>` 的 corelib 收口,1.0 = 标定
     * 等身）：根变换 3×3 等比缩放 ×[scaleFactor],并保持「包围盒脚底世界 y +
     * 水平锚点」不动（[XrAvatarRootMath.scaleKeepingFeetAndAnchor],纯数学
     * 可单测）。相机映射不动（瞳距/近远平面不变）= 纯模型视觉缩放。
     *
     * 已知口径注:走动标定速度取 setWalkGait 时的 hipsRenderScale,缩放后不
     * 复算——步态视觉步长/速度随之缩放,调试旋钮按此口径接受（日志提示）。
     * 走动中拒绝（根变换每帧被走动链覆写,中途缩放会 fighting）。
     *
     * @return false = 参数非法 / 在走 / 模型未加载。
     */
    fun applyAvatarScale(scaleFactor: Float): Boolean {
        if (!scaleFactor.isFinite() || scaleFactor <= 0f) {
            Log.w(TAG, "applyAvatarScale refused: 非法系数 $scaleFactor(须为正有限值)")
            return false
        }
        if (isWalking()) {
            Log.w(TAG, "applyAvatarScale refused: 走动中(等停下再试)")
            return false
        }
        val asset = soulLink.xrFilamentAsset
        if (asset == null) {
            Log.w(TAG, "applyAvatarScale refused: 模型未加载")
            return false
        }
        val tm = engine().transformManager
        val rootInst = tm.getInstance(asset.root)
        if (rootInst == 0) {
            Log.w(TAG, "applyAvatarScale refused: VRM root 无 TransformManager 组件")
            return false
        }
        val mat = FloatArray(16)
        tm.getTransform(rootInst, mat)
        val bbox = asset.boundingBox
        val scaled = XrAvatarRootMath.scaleKeepingFeetAndAnchor(
            mat, bbox.center, bbox.halfExtent, scaleFactor)
        tm.setTransform(rootInst, scaled)
        Log.i(TAG, ("applyAvatarScale(x%.3f): rootK %.4f -> %.4f feetY/anchor 保持 " +
            "mat12..14=(%.3f,%.3f,%.3f);步态标定速度未复算,视觉速度随缩放").format(
            scaleFactor,
            XrAvatarRootMath.columnScale(mat),
            XrAvatarRootMath.columnScale(scaled),
            scaled[12], scaled[13], scaled[14]))
        return true
    }

    /**
     * 走到 STAGE (x,z) 米制点，到达后按需转身面向用户（契约 A）。
     * 目标经 [XrWorldMapping.mapPoint] 换算成世界单位后走手机端同一条走动链
     * （soulLink.startWalk → LocomotionEngine,pose 守卫 MIMIC/POSE/NO_GAIT
     * 照常生效）;虚拟地面未开启时 NO_SCENE → false。
     *
     * @return false = 暂不可走（未 bindStereoRenderer / 未开虚拟地面 / 未配
     *         步态 / 模型未载 / 已在走）。
     */
    fun walkToStage(xStageMeters: Float, zStageMeters: Float, turnToUserAfter: Boolean): Boolean {
        val mapping = worldMapping
        if (mapping == null) {
            Log.w(TAG, "walkToStage refused: bindStereoRenderer 未调用(无映射)")
            return false
        }
        if (isWalking()) {
            Log.i(TAG, "walkToStage refused: already walking")
            return false
        }
        mapping.mapPoint(xStageMeters, 0f, zStageMeters, stagePoint)
        val result = soulLink.startWalk(stagePoint[0], stagePoint[2], WALK_SPEED_MPS)
        val started = result == WalkStartResult.STARTED
        if (started) pendingTurnToUser = turnToUserAfter
        Log.i(TAG, "walkToStage(%.2f,%.2f)m -> world(%.2f,%.2f)u turnAfter=%s: %s".format(
            xStageMeters, zStageMeters, stagePoint[0], stagePoint[2], turnToUserAfter, result))
        return started
    }

    /**
     * 「过来」：走到用户前方约 [COME_DISTANCE_METERS] 米,到达后面向用户
     * （方案 §5「过来」行）。
     *
     * 目标点读法（契约括号「用户位置沿视线水平反向退 1m」存在两种解读,本实现
     * 取前者,评审已确认更合常理;真机验收若判定应为后者,只换下面 targetX/Z
     * 两行的方向向量）:
     * - **实现:target = 用户头位 + 用户水平视线方向 × 1m**——用户「看哪,
     *   虚拟人站到哪面前 1m」,不贴脸保持社交距离;
     * - 备选:target = 用户头位 + (用户→虚拟人单位向量) × 1m（沿用户→虚拟人
     *   视线退 1m）。用户面向虚拟人的常态下两读法收敛。
     *
     * 方向提取用头四元数前向向量 (0,0,−1) 的水平投影
     * `fx = −2(y·w+z·x)、fz = −1+2(x²+y²)`（与 XrHeadCameraPoseSource.lookAt
     * 同式）——纯 yaw 时恒等于 (−sinψ,−cosψ),带 pitch/roll 不失真（yaw 提取式
     * 在 yaw+pitch 组合下偏小,yaw30°+pitch30° → 26.6°,见 [headYawRad] 注）。
     *
     * @return false = 暂不可走（同 [walkToStage] / 头部位姿未绑定）。
     */
    fun comeToUser(): Boolean {
        val source = headPoseSource
        if (source == null) {
            Log.w(TAG, "comeToUser refused: bindStereoRenderer 未调用(无头部位姿)")
            return false
        }
        source.headStagePose(headStage)
        // 水平视线方向:头四元数（位 3..6 = qx,qy,qz,qw）作用于 (0,0,−1) 的水平投影
        val qx = headStage[3]; val qy = headStage[4]
        val qz = headStage[5]; val qw = headStage[6]
        val fwdX = -2f * (qy * qw + qz * qx)
        val fwdZ = -1f + 2f * (qx * qx + qy * qy)
        val targetX = headStage[0] + fwdX * COME_DISTANCE_METERS
        val targetZ = headStage[2] + fwdZ * COME_DISTANCE_METERS
        // 等效 yaw 供日志对拍(纯 yaw 下 = atan2 提取式):由 (−sinψ,−cosψ) 反解 ψ = atan2(−fwdX, −fwdZ)
        val yawDeg = Math.toDegrees(
            atan2(-fwdX.toDouble(), -fwdZ.toDouble()),
        )
        Log.i(TAG, "comeToUser: head=(%.2f,%.2f)m fwdYaw=%.0f° -> target=(%.2f,%.2f)m".format(
            headStage[0], headStage[2], yawDeg, targetX, targetZ))
        return walkToStage(targetX, targetZ, turnToUserAfter = true)
    }

    /**
     * 重锚到当前头部前方 1.5 m、面向用户（契约 A;= XR_CMD place 广播的内部
     * 逻辑收口成方法）：头部 STAGE 位姿提 yaw 后走 [XrWorldMapping.
     * reanchorFromHead]（放置点 a = 头位 − 1.5·视线方向,θ = 头部 yaw;世界
     * 原点 w₀ 不动,虚拟人世界位不变）。未绑定头部位姿时告警忽略。
     */
    fun reanchorToHead() {
        val source = headPoseSource
        val mapping = worldMapping
        if (source == null || mapping == null) {
            Log.w(TAG, "reanchorToHead refused: bindStereoRenderer 未调用")
            return
        }
        source.headStagePose(headStage)
        val yaw = headYawRad(headStage)
        mapping.reanchorFromHead(headStage[0], headStage[2], yaw)
        // 传送回出生点(2026-11-14 佩戴反馈「怎么重置都离非常远」的修复):
        // reanchorFromHead 本身只重算 STAGE→世界映射(虚拟人世界位不变)——人物
        // 一旦走远(世界位离开 w₀),重置只改输入映射、视觉上人物仍停在走远处。
        // 批次一时人物刚出生在 w₀,重置=「回到面前 1.5m」的观感成立;走远后即
        // 破产。补齐语义:非走动态把根节点水平传送回 w₀(世界出生点)并复位
        // 朝向(yaw 0=面向相机,重锚后相机恒落世界 +Z 侧),Y 与已应用缩放保持。
        // 走动中拒绝传送(根变换每帧被走动链覆写,中途传送会 fighting),映射
        // 照常重算,等停下再按一次即可。
        if (!isWalking()) {
            teleportAvatarRootToWorldOrigin()
        } else {
            Log.i(TAG, "REANCHOR: 走动中,只重算映射不传送(等停下再按一次)")
        }
        Log.i(TAG, "REANCHOR: head=(%.3f,%.3f)m yaw=%.1f° -> a=(%.3f,%.3f)m θ=%.1f°".format(
            headStage[0], headStage[2], Math.toDegrees(yaw.toDouble()),
            mapping.placementMetersX, mapping.placementMetersZ,
            Math.toDegrees(mapping.placementYawRadians.toDouble())))
    }

    /** 是否在走/转（契约 A;LocomotionEngine 相位非 IDLE,含 TURNING）。 */
    fun isWalking(): Boolean = soulLink.walkSnapshot().phase != WalkPhase.IDLE

    /**
     * 当前相机位姿三元组（eye/target/up,世界单位;C4 收口后的 XR 口径 = 头部
     * 位姿）。XR 宿主的 FaceDriver 桥（AvatarActor.getCameraLookAt 同形状）
     * 消费——GazeMode.CAMERA 取 eye = 用户眼睛。未绑定头部位姿 = 手机默认源
     * （Manipulator,装配期过渡态）。
     */
    fun cameraLookAt(): Triple<FloatArray, FloatArray, FloatArray> = soulLink.cameraLookAt()

    // ── AvatarActor（orchestrator FaceDriver/GestureDriver/LocomotionDriver 的
    //    消费面;PICO 冒烟 R2:controller=null 使三者全部装配不出来 → 口型/对视/
    //    move 工具全灭。本桥把既有 soulLink 委托面补成正式契约,委托写法逐条
    //    对齐手机端 AvatarController 同名 override,XR 差异只在两处:
    //    getCameraLookAt = 头部位姿源(=用户眼睛,GazeMode.CAMERA 对视数据源),
    //    setCameraShot 在 XR 下被 SoulLink 的 cinematicShotsEnabled=false 闸
    //    no-op(头显无运镜概念,安全透传)。全部主线程,与 tick/契约 A 同线程。）

    override fun setExpression(name: String, weight: Float) {
        soulLink.setExpression(name, weight)
    }

    override fun clearAllExpressions() {
        soulLink.clearAllExpressions()
    }

    override fun getAvailableExpressions(): List<String> = soulLink.getAvailableExpressions()

    override fun setExpressionTransitionDuration(durationMs: Long) {
        soulLink.setExpressionTransitionDuration(durationMs)
    }

    override fun loadVrmaAnimation(assetPath: String): Boolean =
        soulLink.loadVrmaAnimation(assetPath)

    override fun loadVrmaAnimationFromFile(path: String): Boolean =
        soulLink.loadVrmaAnimationFromFile(path)

    override fun playVrmaAnimation(loop: Boolean, speed: Float, fadeSeconds: Float) =
        soulLink.playVrmaAnimation(loop, speed, fadeSeconds)

    override fun stopVrmaAnimation(fadeSeconds: Float) =
        soulLink.stopVrmaAnimation(fadeSeconds)

    override fun setVrmaIdleAnimation(assetPath: String): Boolean =
        soulLink.setVrmaIdleAnimation(assetPath)

    override fun setVrmaIdleAnimationFromFile(path: String): Boolean =
        soulLink.setVrmaIdleAnimationFromFile(path)

    override fun clearVrmaIdleAnimation() {
        soulLink.clearVrmaIdleAnimation()
    }

    override fun setLookAtTarget(x: Float, y: Float, z: Float) {
        soulLink.setLookAtTarget(x, y, z)
    }

    override fun clearLookAtTarget() {
        soulLink.clearLookAtTarget()
    }

    /** XR 口径 = 头部位姿源（XrHeadCameraPoseSource,非 null）:FaceDriver 的
     *  GazeMode.CAMERA 取 eye 看向用户眼睛。 */
    override fun getCameraLookAt(): Triple<FloatArray, FloatArray, FloatArray>? =
        cameraLookAt()

    override fun setBreathAmplitudeScale(scale: Float) {
        soulLink.setBreathAmplitudeScale(scale)
    }

    override fun setBreathRateBpm(bpm: Float) {
        soulLink.setBreathRateBpm(bpm)
    }

    override fun setBreathSpeaking(speaking: Boolean) {
        soulLink.setBreathSpeaking(speaking)
    }

    /** 走的是 soulLink 世界单位坐标(契约 A walkToStage 已先经 mapping 换算;
     *  LocomotionDriver 无锚点表 = XR 下不产调用,本签名仅为契约完备)。 */
    override fun startWalk(targetX: Float, targetZ: Float, speed: Float): WalkStartResult =
        soulLink.startWalk(targetX, targetZ, speed)

    override fun stopWalk() {
        soulLink.stopWalk()
    }

    /** 原地转向世界点(只转不挪):与 AvatarController 同式——快照位置 → 目标点
     *  的绝对 yaw 后走 soulLink.turnTo(到达照常经 [walkFinished] 外流)。 */
    override fun turnTo(targetX: Float, targetZ: Float): Boolean {
        val s = soulLink.walkSnapshot()
        val yawDeg = Math.toDegrees(
            atan2((targetX - s.x).toDouble(), (targetZ - s.z).toDouble()),
        ).toFloat()
        return soulLink.turnTo(yawDeg)
    }

    override fun getWalkState(): WalkSnapshot? = soulLink.walkSnapshot()

    override val walkFinished: SharedFlow<WalkFinished> get() = _walkFinished.asSharedFlow()

    /** XR 停用运镜:SoulLink 内 cinematicShotsEnabled=false 闸 no-op;恒 null =
     *  自由视角(get_current_view 内置工具的「无预设机位」语义)。 */
    override fun getActiveCameraShot(): CameraShot? = soulLink.getActiveCameraShot()

    override fun setCameraShot(shot: CameraShot) {
        soulLink.setCameraShot(shot)
    }

    /** 走动步态配置透传（走动链前提:[walkToStage] 无步态 = NO_GAIT;host 从
     *  assets 加载步态 VRMA,baseSpeed = 剪辑自然速度 m/s）。 */
    fun setWalkGait(assetsPath: String, baseSpeed: Float): Boolean =
        soulLink.setWalkGait(assetsPath, baseSpeed).also { ok ->
            Log.i(TAG, "setWalkGait($assetsPath, baseSpeed=$baseSpeed): $ok")
        }

    /** 到达转身：面向用户（世界 yaw = atan2(用户−虚拟人) 经 soulLink.turnTo）。 */
    private fun turnToFaceUser() {
        val source = headPoseSource ?: return
        source.headWorldPosition(headWorld)
        val snap = soulLink.walkSnapshot()
        val yawRad = atan2(headWorld[0] - snap.x, headWorld[2] - snap.z)
        val ok = soulLink.turnTo(Math.toDegrees(yawRad.toDouble()).toFloat())
        Log.i(TAG, "turnToFaceUser: avatar=(%.2f,%.2f)u user=(%.2f,%.2f)u yaw=%.0f°: %s".format(
            snap.x, snap.z, headWorld[0], headWorld[2],
            Math.toDegrees(yawRad.toDouble()), if (ok) "started" else "refused"))
    }

    /**
     * STAGE yaw 提取（与 XR_CMD place 的 XrFrameSink.reanchorNow 同式）。
     * [pose] 布局 = [x,y,z,qx,qy,qz,qw]（[XrHeadCameraPoseSource.headStagePose]
     * / [XrStereoFrame] 同布局,qw 在位 6）:
     * `yaw = atan2(2(qw·qy + qx·qz), 1 − 2(qy² + qz²))`。
     *
     * 已知近似（沿自 S0,评审已数值验证）：该式只在纯 yaw 四元数下等于真实
     * 水平朝向,yaw+pitch 组合会偏小（yaw30°+pitch30° → 26.6°）。仅
     * [reanchorToHead] 使用本式——它是「XR_CMD place 收口成方法」,保持与
     * 真机已验证的 reanchorNow 逐位一致;需要精确水平朝向的路径（[comeToUser]）
     * 用前向向量投影式,不用本函数。
     */
    private fun headYawRad(pose: FloatArray): Float =
        atan2(
            2f * (pose[6] * pose[4] + pose[3] * pose[5]),
            1f - 2f * (pose[4] * pose[4] + pose[5] * pose[5]),
        )

    /** 帧模拟位（§3.2 C2）:XR 渲染层每帧调一次，随后由它自行渲双眼。
     *  仅主线程;上一帧渲染完成后才允许进入（栅栏等待由渲染层保证）。 */
    fun tick(frameTimeNanos: Long) = soulLink.tick(frameTimeNanos)

    /**
     * 销毁 Filament 侧资产（幂等）。**不销毁 engine**——宿主在本方法之后调
     * engine.destroy()，再走 XR 侧 teardown（§10 #9 顺序）。
     *
     * 加载后台化收口:后台加载线程若仍在跑，先 join（有界）再清资产——避免
     * destroyForXr 与加载线程并发触碰 SoulLink/Filament 状态（§10 #9 顺序
     * 不被后台线程破坏）。join 超时 = 加载线程异常滞留,照常清理并打 WARN
     * （有界加载理论上 < 15 s,超时只可能是病态）。
     */
    fun destroy() {
        // 先于资产清理置位:主线程队列中尚未执行的加载任务据此跳过
        // (xrDestroyed 置位与本函数同在主线程,后续任务必然可见)。
        xrDestroyed = true
        loadThread?.let { t ->
            try {
                t.join(LOAD_THREAD_JOIN_TIMEOUT_MS)
                if (t.isAlive) {
                    Log.w(TAG, "destroy: 后台加载线程 ${LOAD_THREAD_JOIN_TIMEOUT_MS}ms 未退出,继续清理" +
                        "（destroyForXr 可能与加载并发,病态）")
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        loadThread = null
        soulLink.destroyForXr()
        Log.i(TAG, "destroy: SoulLinkRenderer XR 半场清理完成(engine 归宿主)")
    }

    private fun engine(): Engine = soulLink.engineForXr()

    companion object {
        private const val TAG = "AvatarXR"

        /** [walkToStage]/[comeToUser] 的地面速度（m/s;AvatarActor.startWalk 的
         *  默认档,DriveMath.WALK_MAX_MPS=1.2 内）。 */
        const val WALK_SPEED_MPS = 1.0f

        /** 「过来」的社交距离（米,方案 §5:用户位置沿视线水平退 1m,不贴脸）。 */
        const val COME_DISTANCE_METERS = 1.0f

        /** 后台加载线程 join 上限（毫秒;[destroy] 收口用,超过按病态处理）。 */
        const val LOAD_THREAD_JOIN_TIMEOUT_MS = 20_000L

        /**
         * 首帧前默认 eye 高（米）的只读出口:唯一事实源是本模块内部类
         * XrHeadCameraPoseSource.DEFAULT_EYE_HEIGHT_METERS（internal,宿主摸不
         * 到）。宿主若需同值做换算（如 xrapp 空间音频距离缩放的眼高假设）引用
         * 本访问器,勿手抄副本——corelib 改默认眼高后手抄处不会跟。
         */
        val defaultEyeHeightMeters: Float get() = XrHeadCameraPoseSource.DEFAULT_EYE_HEIGHT_METERS

        /** 拉起 XR 模式 SoulLinkRenderer（C1 注入 + 主构造 ModelViewer 不绑视图）。 */
        fun create(context: Context, engine: Engine, config: AvatarConfig = AvatarConfig()): XrAvatarMount =
            create(context, engine, config, animationFrameStride = 2L, mtoonOutlinesEnabled = true)

        fun create(
            context: Context,
            engine: Engine,
            config: AvatarConfig,
            animationFrameStride: Long,
            mtoonOutlinesEnabled: Boolean,
        ): XrAvatarMount = XrAvatarMount(context, engine, config, animationFrameStride, mtoonOutlinesEnabled)
    }
}
