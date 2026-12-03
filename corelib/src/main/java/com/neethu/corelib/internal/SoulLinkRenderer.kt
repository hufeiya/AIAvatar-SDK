package com.neethu.corelib.internal

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.util.Log
import android.os.Looper
import android.os.SystemClock
import android.view.SurfaceView
import android.view.Choreographer
import com.google.android.filament.ColorGrading
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.LightManager
import com.google.android.filament.Scene
import com.google.android.filament.RenderableManager
import com.google.android.filament.ToneMapper
import com.google.android.filament.View
import com.google.android.filament.android.UiHelper
import com.google.android.filament.gltfio.AssetLoader
import com.google.android.filament.gltfio.FilamentAsset
import com.google.android.filament.gltfio.MaterialProvider
import com.google.android.filament.gltfio.ResourceLoader
import com.google.android.filament.gltfio.UbershaderProvider
import com.google.android.filament.utils.KTX1Loader
import com.google.android.filament.utils.Manipulator
import com.google.android.filament.utils.ModelViewer
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.neethu.corelib.DriveMath
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

import com.neethu.corelib.AmbientOcclusionQuality
import com.neethu.corelib.AntiAliasingMode
import com.neethu.corelib.AvatarConfig
import com.neethu.corelib.AvatarRenderSettings
import com.neethu.corelib.BreathInfo
import com.neethu.corelib.CameraShot
import com.neethu.corelib.CollisionField
import com.neethu.corelib.ContactPoseRequest
import com.neethu.corelib.ContactPoseResult
import com.neethu.corelib.ContactPoseSnapshot
import com.neethu.corelib.LightingRig
import com.neethu.corelib.LookAtInfo
import com.neethu.corelib.MimicInfo
import com.neethu.corelib.MimicPose
import com.neethu.corelib.RenderMode
import com.neethu.corelib.SceneColliderCandidate
import com.neethu.corelib.SceneColliderHit
import com.neethu.corelib.SceneColliderKind
import com.neethu.corelib.SceneColliderSpec
import com.neethu.corelib.SceneCollidersSpec
import com.neethu.corelib.ScenePlacement
import com.neethu.corelib.ToneMappingMode
import com.neethu.corelib.WalkStartResult
import com.neethu.corelib.WalkSnapshot
import com.neethu.corelib.accessory.AccessoryManager
import com.neethu.corelib.xr.XrShadowCatcherGround
import com.neethu.corelib.xr.XrShadowFollow
import com.neethu.corelib.xr.XrWorldMapping
import com.neethu.corelib.accessory.AccessoryHost
import com.neethu.corelib.accessory.AccessorySpec
import com.neethu.corelib.accessory.AccessoryState
import com.neethu.corelib.camera.AxisLimit
import com.neethu.corelib.camera.ContactExemption
import com.neethu.corelib.camera.SoftOccluderPicker
import com.neethu.corelib.camera.PoseKind
import com.neethu.corelib.camera.ShotSolver
import com.neethu.corelib.camera.SolverInput
import com.neethu.corelib.camera.ShotPose as SolverShotPose
import com.neethu.corelib.camera.ShotSupervision
import com.neethu.corelib.camera.ShotSupervision.SupervisionSample as CameraSupervisionSample
import com.neethu.corelib.vfx.VfxAnchor
import com.neethu.corelib.vfx.VfxHandle
import com.neethu.corelib.vfx.VfxInfo
import com.neethu.corelib.vfx.VfxSpec
import com.neethu.corelib.vfx.internal.VfxHost
import com.neethu.corelib.vfx.internal.VfxManager

/**
 * Internal rendering engine backed by Filament [ModelViewer].
 *
 * This class is an implementation detail of the SDK and is NOT part of the
 * public API. External consumers should use [com.neethu.corelib.AvatarController]
 * to interact with the avatar.
 */
internal class SoulLinkRenderer(
    context: Context,
    private val surfaceView: SurfaceView,
    private val config: AvatarConfig = AvatarConfig(),
    injectedEngine: Engine? = null,
    /**
     * XR 模式（docs/xr-openxr-feasibility.md §4.2 C1、§6 S0.3）：ModelViewer 走
     * (engine, uiHelper) 主构造**不绑视图**（上游 1.68.3 ModelViewer.kt:65-68，
     * 绕开 SurfaceView 的 detach listener 与 UiHelper 显示 SwapChain——引擎归
     * 宿主共享组管理）；[tick] 不再由 Choreographer 自投递（§3.2，改由 XR 帧
     * 驱动，见 XrAvatarMount）。手机端默认 false，路径逐位不变。
     */
    private val xrMode: Boolean = false,
    /**
     * C3 RenderSurface 注入（docs/xr-openxr-feasibility.md §4.2 C3、§2.3
     * 「surfaceView 24 处引用」行）：渲染面抽象——触摸、尺寸/宽高比、销毁守卫
     * 全走此接口。null（默认）= [SurfaceViewRenderSurface]，逐位转发
     * [surfaceView] 读取面，手机路径行为零变化；XR 装配传 XrEyeRenderSurface
     * （眼 RT 尺寸、无触摸、不绑 View 生命周期，见 internal/RenderSurface.kt）。
     */
    renderSurfaceOverride: RenderSurface? = null,
) : DefaultLifecycleObserver {

    // ── XR 接缝 C3:RenderSurface + 资产读取收口 ─────────────────────────
    // 10 处「只取 context.assets」的资产读取全部改走构造参数 context
    // （方案 C3 行原话「10 处 assets 改用构造参数里的 context」）。逐位等价
    // 论证：三处装配（AvatarSurfaceView:59 / AvatarView:49 / XrAvatarMount:81）
    // 传给本类的 context 与 SurfaceView 构造 context 是同一实例
    // （View.getContext() 原样返回构造传入 context），Context.getAssets()
    // 每次返回同一缓存的 AssetManager——构造期持引用与原先逐次
    // surfaceView.context.assets 取到同一对象，字节流逐位一致。
    private val surfaceAssets: AssetManager = context.assets

    /** C3 渲染面：override（XR 眼 RT）优先，缺省逐位委托 surfaceView（手机）。 */
    private val renderSurface: RenderSurface =
        renderSurfaceOverride ?: SurfaceViewRenderSurface(surfaceView)

    // Owned camera manipulator. Constructing it ourselves (instead of letting
    // ModelViewer build its default) exposes programmatic camera control —
    // zoom/pan/orbit/reset use the exact same manipulator calls that
    // GestureDetector drives with real touch input, so the behavior matches
    // the on-screen gestures. Constructor args replicate ModelViewer's own
    // defaults (Engine.create(), UiHelper DONT_CHECK, ORBIT mode targeting
    // MODEL_CENTER; the viewport is set later by ModelViewer on surface resize).
    //
    // The zoom/orbit/fov/far values are pinned to camutils' defaults on
    // purpose: the camera-shot driver below converts world-space corrections
    // into scroll/grab deltas using these exact constants, so the conversions
    // must not silently drift if the library defaults ever change.
    private val cameraManipulator: Manipulator = Manipulator.Builder()
        .targetPosition(MODEL_CENTER[0], MODEL_CENTER[1], MODEL_CENTER[2])
        .zoomSpeed(MANIP_ZOOM_SPEED)
        .orbitSpeed(MANIP_ORBIT_SPEED, MANIP_ORBIT_SPEED)
        .fovDegrees(MANIP_FOV_DEGREES)
        .farPlane(MANIP_FAR_PLANE)
        .build(Manipulator.Mode.ORBIT)

    // ── XR 接缝 C1:引擎注入（docs/xr-openxr-feasibility.md §4.2）────────
    // XR 模式传入 Engine.Builder().sharedContext(eglCtx).build() 的共享上下文
    // 引擎（EGL 共享组，swapchain 图像才能导入为渲染目标）；默认 null →
    // Engine.create()，手机路径行为完全不变。
    // 所有权:手机路径 ModelViewer 的视图 detach listener 仍在 SurfaceView
    // 拆窗时 engine.destroy()（上游 1.68.3 ModelViewer.kt:392）；XR 模式走
    // (engine, uiHelper) 主构造**不绑视图**（无 detach listener、无显示
    // SwapChain、cameraManipulator/gestureDetector 保持未初始化——render()/
    // onTouchEvent 不可调，renderFrame 由 XR 渲染层用 modelViewer.renderer
    // 照常渲），engine.destroy() 归 XR 宿主（XrAvatarMount 销毁序）。
    private var modelViewer: ModelViewer = if (xrMode) {
        ModelViewer(
            injectedEngine ?: Engine.create(),
            UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK),
        )
    } else {
        ModelViewer(
            surfaceView,
            injectedEngine ?: Engine.create(),
            UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK),
            cameraManipulator
        )
    }

    // ── XR 接缝 C4:相机位姿来源（docs/xr-openxr-feasibility.md §4.2、§2.3
    //    「9 处读相机位姿」收口）────────────────────────────────────────
    // 手机默认 = 逐位委托既有读取面（cameraManipulator.getLookAt /
    // modelViewer.camera 矩阵与曝光）;XR 模式（attachXrCameraPoseSource）换成
    // XRHeadCameraPoseSource——从每帧 XrStereoFrame 双眼位姿合成头部位姿,
    // 对视链路自然看向用户眼睛;运镜/剖切/景深/projectToScreen 停用。
    private val phoneCameraPoseSource = ManipulatorCameraPoseSource(
        getLookAt = { eye, target, up -> cameraManipulator.getLookAt(eye, target, up) },
        project = { x, y, z -> projectToScreenViaCamera(x, y, z) },
        depthOfFieldFocus = { applyDepthOfFieldFocusViaCamera() },
        exposure = { out ->
            out[0] = modelViewer.camera.aperture
            out[1] = modelViewer.camera.shutterSpeed
            out[2] = modelViewer.camera.sensitivity
        },
    )
    private var cameraPoseSource: CameraPoseSource = phoneCameraPoseSource

    /** C4:换装相机位姿来源（XR 宿主经 XrAvatarMount.bindStereoRenderer 调;
     *  主线程装配期一次）。null 不允许——手机默认源常驻。 */
    internal fun attachXrCameraPoseSource(source: CameraPoseSource) {
        cameraPoseSource = source
        android.util.Log.i(
            "SoulLinkRenderer",
            "camera pose source attached: ${source.javaClass.simpleName} " +
                "(cinematicShots=${source.cinematicShotsEnabled})",
        )
    }

    /** 手机默认 projectToScreen 的原实现体（[phoneCameraPoseSource] 委托目标;
     *  与收口前逐位一致:modelViewer.camera 视图/投影矩阵每帧现取）。 */
    private fun projectToScreenViaCamera(x: Float, y: Float, z: Float): FloatArray? {
        if (modelViewer.asset == null) return null
        val viewD = DoubleArray(16)
        modelViewer.camera.getViewMatrix(viewD)
        val view = FloatArray(16) { viewD[it].toFloat() }
        val proj = DoubleArray(16)
        modelViewer.camera.getProjectionMatrix(proj)
        val projF = FloatArray(16) { proj[it].toFloat() }
        return ScreenProjector.project(x, y, z, view, projF)
    }

    /** 手机默认景深对焦的原实现体（[phoneCameraPoseSource] 委托目标;调用方
     *  保留 settings.depthOfFieldEnabled 外层闸）。 */
    private fun applyDepthOfFieldFocusViaCamera() {
        val eye = DoubleArray(3)
        modelViewer.camera.getPosition(eye)
        val dx = eye[0].toFloat() - MODEL_CENTER[0]
        val dy = eye[1].toFloat() - MODEL_CENTER[1]
        val dz = eye[2].toFloat() - MODEL_CENTER[2]
        modelViewer.camera.setFocusDistance(sqrt(dx * dx + dy * dy + dz * dz))
    }

    private var animator: com.google.android.filament.gltfio.Animator? = null
    private var startTime = System.nanoTime()

    // Built-in animation state
    private var currentAnimationIndex: Int = -1
    private var isAnimationLooping: Boolean = true

    // VRMA animation support
    private var vrmaParser: VrmaParser = VrmaParser()
    private var vrmaEngine: VrmaAnimationEngine? = null
    private var vrmaStartTime: Long = 0L

    /**
     * 当前已挂载 idle 的来源（assets 路径或文件绝对路径）；null = 无。
     * 用于同源去重——produceState/LaunchedEffect 在重组时会反复用同一来源
     * 调 setVrmaIdleAnimation，不去重会每次重新解析并从头起播（待机莫名词跳）。
     * 模型重载时随引擎一并清空（引擎重建，idle 槽丢失）。
     */
    private var idleSource: String? = null

    // Expression (morph target / blend shape) support
    private var expressionManager: VrmExpressionManager? = null

    // Gaze (look-at) bone overlay support
    private var lookAtEngine: VrmLookAtEngine? = null

    // Breath (chest/shoulder) bone overlay support（方案一呼吸）。开关与说话
    // 标志跨模型重载保留——引擎随模型重建时把两者重新套用。
    private var breathEngine: VrmBreathEngine? = null
    private var breathEnabled = true
    private var breathSpeaking = false
    private var breathAmplitudeScale = 1f
    private var breathRateBpm = -1f  // <0 = 引擎默认

    // Pose mimic (「模仿我」) bone overlay support——方向绝对驱动，数据由 app
    // 相机车道经 AvatarController.setMimicPose 原子换手喂入（不经 orchestrator）
    private var mimicEngine: VrmPoseMimicEngine? = null

    // Spring bone physics support
    internal var springBoneManager: VrmSpringBoneManager? = null
    private var lastFrameTimeNanos: Long = 0L

    // ── 配饰（P1.5 单人路径桥接，docs/accessory-feasibility.md §5.7）──────
    // 专用 loader 对（ModelViewer 内部 loader 不公开；场景 GLB 已有同款先例）。
    // 管理器随模型重载重建（骨骼实体失效）；规格解析器/观测回调跨模型保留。

    private var accessoryMaterialProvider: UbershaderProvider? = null
    private var accessoryAssetLoader: AssetLoader? = null
    private var accessoryResourceLoader: ResourceLoader? = null
    private var accessoryManager: AccessoryManager? = null

    /** 语义骨骼名（小写）→ 实体（bind 时一次解析；配饰挂点查询共用）。 */
    private var boneSemantics: Map<String, Int> = emptyMap()

    /** 当前已加载的 VRMA 剪辑路径（VrmaStarted/Finished 载荷；idle 不在此列）。 */
    private var currentVrmaPath: String? = null

    /** one-shot 激活沿（VrmaFinished 边沿检测；与团播 AvatarRuntime 同款）。 */
    private var prevOneShotActive = false

    /**
     * 配饰挂载规格解析（动画联动自动挂载用）：配饰 ID → spec（app 层注入
     * sidecar 默认+per-model 校准合并结果）；null = 未注入，绑定命中只显隐
     * 已挂载件、无法自动挂载。
     */
    var accessorySpecResolver: ((accessoryId: String) -> AccessorySpec?)? = null

    /** 配饰列表变化（挂/卸/显隐）→ AvatarController 的稳定 StateFlow 中继。 */
    var onAccessoriesUpdated: ((List<AccessoryState>) -> Unit)? = null

    /** 配饰宿主缝：引擎/场景取自 ModelViewer，loader 对专用，字节双通道。 */
    private val accessoryHost = object : AccessoryHost {
        override val accEngine: Engine get() = modelViewer.engine
        override val accScene: Scene get() = modelViewer.scene
        override val accAssetLoader: AssetLoader? get() = accessoryAssetLoader
        override val accResourceLoader: ResourceLoader? get() = accessoryResourceLoader
        override fun accReadSourceBytes(source: String): ByteArray {
            val file = java.io.File(source)
            if (file.isFile) return file.inputStream().use { it.readBytes() }
            return surfaceAssets.open(source).use { it.readBytes() }
        }
    }

    // Set when the model pose is about to snap (animation / VRMA start-stop); the
    // spring bone tails are re-anchored after the first frame of the new pose.
    private var pendingSpringReset: Boolean = false

    // ── VFX 特效库（世界系，与模型生命周期解耦；docs/vfx-feasibility.md）──

    /**
     * 特效管理器：首次 playVfx 惰性创建（材质运行时编译 ~百毫秒级，不用
     * 特效的消费者零启动开销）；destroy 走 [onDestroy] 护栏块（引擎 shutdown
     * 前必须跑完，坑 13 顺序）。
     */
    private var vfxManager: VfxManager? = null

    /** 特效列表变化（play/stop/播完自停）→ AvatarController 稳定 StateFlow 中继。 */
    var onEffectsUpdated: ((List<VfxInfo>) -> Unit)? = null

    /** 特效宿主缝：引擎/场景取自 ModelViewer，相机三元组来自 C4 位姿来源。 */
    private val vfxHost = object : VfxHost {
        override val vfxEngine: Engine get() = modelViewer.engine
        override val vfxScene: Scene get() = modelViewer.scene
        override fun vfxCameraLookAt(outEye: FloatArray, outTarget: FloatArray, outUp: FloatArray) {
            cameraPoseSource.lookAt(outEye, outTarget, outUp)
        }

        override fun vfxResolveBone(avatarId: String?, boneName: String, out: FloatArray): Boolean =
            resolveBonePosition(boneName, out)

        override fun vfxReadAssetBytes(path: String): ByteArray? = runCatching {
            surfaceAssets.open(path).use { it.readBytes() }
        }.getOrNull()

        override fun vfxPushMToonStageLight(
            pos: FloatArray,
            dir: FloatArray,
            colorRGB: FloatArray,
            cosInner: Float,
            cosOuter: Float,
            rangeM: Float,
        ) {
            stageLightConeScratch[0] = cosInner
            stageLightConeScratch[1] = cosOuter
            mtoonApplier?.setStageLight(pos, dir, colorRGB, stageLightConeScratch, rangeM)
        }
    }

    /** VfxHost → MToonApplier.setStageLight 的 cone 打包 scratch（主线程唯一）。 */
    private val stageLightConeScratch = FloatArray(2)

    private val vfxBoneMat = FloatArray(16)

    /**
     * 语义骨世界位置（VfxAnchor.Bone 数据源）：boneSemantics 查实体 →
     * TransformManager 读世界变换平移列。false = 无模型/语义骨缺失/实体已
     * 失效（模型重载后 boneSemantics 被置空/重建，陈旧实体 getInstance=0）。
     */
    private fun resolveBonePosition(boneName: String, out: FloatArray): Boolean {
        val entity = boneSemantics[boneName.lowercase()] ?: return false
        if (entity == 0) return false
        val tm = modelViewer.engine.transformManager
        val instance = tm.getInstance(entity)
        if (instance == 0) return false
        tm.getWorldTransform(instance, vfxBoneMat)
        out[0] = vfxBoneMat[12]
        out[1] = vfxBoneMat[13]
        out[2] = vfxBoneMat[14]
        return true
    }

    // Drag mode translates the humanoid hips bone (three-vrm mouse.html semantics)
    // instead of the asset root, so spring bones react to the body motion.
    private var dragMovesHips: Boolean = true
    private var hipsEntity: Int = 0
    private var isVrm0: Boolean = false

    // Hips-drag persistent offset（挪动人物 bug 修复）：VRMA/内置动画每帧重写
    // hips 局部平移，触摸时一次性写入的位移下一帧就被冲掉——只有 T-pose 能拖。
    // 触摸只把位移累加进 [hipsDragOffset]（VRM0 的 X 翻转在累加时处理），真正
    // 落盘在每帧动画覆写之后，由 [HipsDragOffsetSolver] 以动画新写出的平移为
    // 基线再叠加。
    private val hipsDragOffset = FloatArray(3)
    private var hipsDragState = HipsDragOffsetSolver.initial()

    // Humanoid bones used by the camera-shot driver to frame the model
    // (0 = unresolved → proportional fallback).
    private var headEntity: Int = 0
    private var chestEntity: Int = 0
    private var spineEntity: Int = 0
    private var neckEntity: Int = 0

    // Camera-shot framing. `activeShot` stays set until cleared or replaced —
    // switching models re-frames the new character to the same shot.
    // `shotSteering` is true only while a transition is gliding toward the
    // shot pose; any camera touch/call cancels the glide but keeps the mode.
    private var activeShot: CameraShot? = null
    private var shotSteering = false
    private var shotDeadlineNanos = 0L
    // FOLLOW 跟拍的激活瞬间快照：yaw/pitch 固定为激活时的相机角度（每帧从
    // 当前 gaze 重取会自参照固化漂移——实测收成低机位仰拍）；距离取
    // max(激活时距离, 2.5×span)，跟拍=保持当前取景只跟随，不拉近。
    // ⚠距离必须**激活时快照**（followDistanceMeters）：真机 R2 锚点/相机爆炸
    // 事故（eye 冲到 1e12 且持续增长）的根因是旧实现每帧回读 currentDist 作
    // 目标距离——快照方向与实际眼位方向不一致时，单帧误差幅度 ~D 可把眼甩到
    // ~2D，下一帧目标距离随之翻倍（正反馈，~40 帧到 1e12）。原 0.9m
    // approach guard 的 plain setCameraShot(FOLLOW)（会清注入进入本路径）P1
    // 起由导播监督 tick 的 setCameraShotSolved(FOLLOW)（Solver 注入路径）
    // 承担——相机摆 Solver 面向角，不再回落世界角快照。
    private var followYawPitch: Pair<Float, Float>? = null
    private var followDistanceMeters: Float? = null

    // 电影级运镜 P0（docs/cinematic-camera-feasibility.md §6.1）：Solver 位姿
    // 注入——yaw/pitch/distance 用解算值，pivot 仍每帧收骨骼锚（呼吸/微动不
    // 脱框）。单参 setCameraShot / clearCameraShot 清注入（旧调用全兼容回落
    // shotPose 世界角）。
    private var injectedShotPose: SolverShotPose? = null

    /** 爆炸锚点中止追踪的告警节流（2s）。 */
    private var lastSteerAbortLogNanos = 0L

    /**
     * 手动相机钩子（导演层的 MANUAL 锁存源）：任何「用户接管相机」的入口
     * （触摸 DOWN、pad look 每帧 orbit、ai_cmd orbit/pan/zoom/reset——全部
     * 走 [cancelShotTransition]）触发一次。触摸/pad look 的连续输入会逐帧
     * 刷新，2.5s 无操作回 AUTO 的计时由消费方（CameraDirector）自持。
     */
    var onManualCameraGrab: (() -> Unit)? = null

    /**
     * 运镜 glide 到位回调（cinematic-camera-feasibility §5 配套小改，P1）：
     * 静态 shot 的闭环收敛（距离+角度双阈值，[updateCameraShot] Arrived 判定）
     * 时触发一次。导演层据此编排「到了再说话」一类时序。主线程回调；FOLLOW
     * 跟拍永远在途，不触发。
     */
    var onCameraShotArrived: (() -> Unit)? = null

    /**
     * 运镜 glide 中断回调（P1）：超时（[SHOT_TIMEOUT_NANOS] 未收敛）或目标
     * pivot 爆炸中止时触发——之前这两路只打 Log，导演编排不了失败分支。
     * 手动接管取消 glide 走 [onManualCameraGrab]（语义是「接管」不是失败），
     * 不触发本回调。主线程回调。
     */
    var onCameraShotInterrupted: (() -> Unit)? = null

    /**
     * faceYaw 逐模型校准键（[ShotSolver.FaceYaw] 表 key；模型文件名）。由
     * AvatarController 装载模型时写入。null/未标定 = faceYaw 走根节点
     * heading 直读（引擎权威，免标定即正确）；P2 真机标定后按名填表才切
     * 骨 yaw + 轴向校准（head 转头增益）。
     */
    internal var faceYawModelKey: String? = null

    // Scene (environment/background GLB) support
    private var sceneAsset: FilamentAsset? = null
    private var sceneAssetLoader: AssetLoader? = null
    private var sceneResourceLoader: ResourceLoader? = null
    private val sceneReadyRenderables = IntArray(128)
    // Scene placement（对位标定）：一次性把房间对齐到角色世界（ Rotation+平移，
    // 基于 load 时抓拍的场景根矩阵），并携带可走区域（walk clamp 用）。
    private var scenePlacement: ScenePlacement? = null
    private var sceneBaseMatrix: FloatArray? = null

    // 防遮挡（场景墙体自动剖切）：相机在房间外时，挡住角色视线的墙/玻璃/
    // 天花板自动隐藏（layerMask bit0 清零），移开后 0.25s 恢复。闭室 GLB
    // （如 dream_bedroom）远距离环视的解法，docs/dream-bedroom-occlusion。
    private val sceneOcclusion: SceneOcclusionController by lazy {
        SceneOcclusionController(modelViewer.engine)
    }

    // 防穿模碰撞（docs/collision-feasibility.md §4.2，纯数据注入）：sidecar
    // <场景>.colliders.json 经 [loadScene] attach（app 侧 SceneMetaParser 解析，
    // 缺省 = 禁用），updateLocomotion 双写入点（引擎产出 + 方案 C 提取回灌）
    // 经共用过滤组件逐帧 resolve，定姿/hips 拖拽豁免喂入（坑 3/坑 4）。
    // 数学在 SceneCollisionMath。
    private val collisionFilter = SceneCollisionFilter()

    /** 数据/调试半（attach/invalidate/hitsAt/快照族按 world 口径，坑 12 抽取后别名）。 */
    private val sceneCollision: SceneCollisionWorld get() = collisionFilter.world

    /** 碰撞推离日志节流（照 driveRefusalLogNanos 惯例，摇杆贴墙不刷屏）。 */
    private var collisionBlockedLogNanos = 0L

    /**
     * §4.3 步骤 3 的 N 帧位移比窗口（数学在 [SceneCollisionMath.BlockedWalkWindow]）：
     * WALKING 中实际位移/指令位移连续 20 帧 < 0.1 = 被场景棱柱顶死 → stopWalk，
     * WalkFinished(arrived=false, blockerId) 走既有事件流，AvatarSession 转
     * WalkInterrupted(BLOCKED)。坑 8 的正解：就位链 awaitStandstill（轮询
     * walkState IDLE，45s 超时）收到停步即提前返回，不再整链静默 abort。
     */
    private val blockedWalkWindow = BlockedWalkWindow()
    // 遮挡更新的抓拍缓冲（每帧零分配）
    private val occlusionEye = FloatArray(3)
    private val occlusionTarget = FloatArray(3)
    private val occlusionUp = FloatArray(3)
    private val occlusionBodyPoints = listOf(FloatArray(3), FloatArray(3), FloatArray(3))

    // 场景交互定姿（坐/躺接触对齐）：走位到接近点后 hips 吸附到家具接触面。
    private val contactPose: ContactPoseController by lazy {
        ContactPoseController(
            getRootMatrix = {
                val asset = modelViewer.asset ?: return@ContactPoseController null
                val tm = modelViewer.engine.transformManager
                val instance = tm.getInstance(asset.root)
                if (instance == 0) return@ContactPoseController null
                tm.getTransform(instance, FloatArray(16))
            },
            getHipsWorld = {
                val hips = boneAnchor(hipsEntity, HIPS_FALLBACK_Y)
                floatArrayOf(hips[0], hips[1], hips[2])
            },
            playClip = { path, loop, fade ->
                if (loadVrmaAnimation(path)) {
                    playVrmaAnimationInternal(loop = loop, speed = 1f, fadeSeconds = fade, extractor = null)
                    true
                } else {
                    false
                }
            },
            isOneShotActive = { vrmaEngine?.isOneShotActive() == true },
            headingOf = { rootHeadingRad(it) },
            onReturnToStand = { standMat ->
                locomotionEngine.resyncHeadingRad(rootHeadingRad(standMat))
            },
            onLog = { android.util.Log.i("SoulLinkRenderer", it) },
        )
    }

    // Locomotion（自由走动，P0）：纯数学状态机 + 走路步态，见
    // docs/locomotion-feasibility.md §4.2/§5 —— 原地步态素材继续播，
    // 引擎每帧推 root（合成 root motion），与 hips 局部动画正交。
    private val locomotionEngine = LocomotionEngine()
    private var walkGait: WalkGait? = null

    // P2 增强（docs/locomotion-feasibility.md §11）：跑步/侧移步态槽、
    // 走动 crossfade 时长、走动中手势 overlay 开关、当前生效步态。
    private var walkRunGait: WalkGait? = null
    private var strafeLeftGait: WalkGait? = null
    private var strafeRightGait: WalkGait? = null

    /** 本次走动正在驱动的步态（mode C 判定 externalGait + 速度换算都用它）。 */
    private var activeGait: WalkGait? = null

    /**
     * 起步/停步 crossfade 时长（秒，P2 §5.2 档 2）：0 = 关（硬切回 P1 行为）。
     * ai_cmd `walk_fade` 真机 A/B 入口。
     */
    private var walkFadeSeconds = 0.25f

    /**
     * 走动中 `<act:>` 手势以「上半身 mask + 淡入淡出 overlay」叠加（P2 §5.3
     * 边走边比划）；false = 回 P1 行为（停步比划）。ai_cmd `walk_overlay` 开关。
     */
    private var gestureOverlayEnabled = true

    // （P1 收编）原 0.9m approach guard（含其 getLookAt 复用缓冲）已删除，
    // 职责并入导播监督 tick 的距离近档规则（CameraDirector.tickSupervision，
    // 常数 ShotSupervision.APPROACH_GUARD_M 同值 0.9f）——渲染帧回路不再
    // 自护切 FOLLOW，避免双写。

    /**
     * 方案 C 总开关（P2）：false = 强制程序位移（A/B 对拍用，ai_cmd
     * `walk_extract`）。默认开——默认步态 Female Normal Walk 实测带 1.49m/
     * 循环烘焙位移，提取模式消除循环回弹且步频与地面速度天然同步。
     */
    private var extractionEnabled = true

    // 过渡素材（P1 档 1，§5.2）：起步/停步剪辑可选配置；起步剪辑播放期间
    // 程序位移冻结（引擎 start-hold），播完切回步态循环。⚠库内候选素材的
    // 位移测量与取舍见 docs/locomotion-feasibility.md §5.2 标定项——默认关，
    // ai_cmd `walk_transit` 真机 A/B 后再定默认。P2 起步剪辑可带方案 C 提取
    // （烘焙位移积分进 root，双重位移+回弹消除）。
    private var walkStartClip: WalkGait? = null
    private var walkStopClip: WalkGait? = null
    /** >0 = 起步剪辑播放中（墙钟到期切步态循环）；stopWalk 清零。 */
    private var startClipDeadlineNanos = 0L
    /** 本次起步请求的速度（m/s）——起步剪辑播完切步态循环时换算 timeScale 用。 */
    private var walkSpeed = 1.0f

    // Drag mode support
    var isDragMode: Boolean = false
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    // Hot-swappable PBR render settings, driven by applyRenderSettings()
    private var renderSettings: AvatarRenderSettings = config.renderSettings
    private var colorGrading: ColorGrading? = null
    private var appliedToneMapping: ToneMappingMode? = null

    // MToon (cel shading) active state — built per model load when
    // [AvatarRenderSettings.renderMode] is MTOON. Owns its GPU resources;
    // destroyed before the next model load / on engine teardown.
    private var mtoonFactory: MToonMaterialFactory? = null
    private var mtoonApplier: MToonApplier? = null
    /** Controls outline primitive creation on the next model load in XR mode. */
    internal var xrMtoonOutlinesEnabled = true
    /** True when the current model actually got MToon materials (drives the LinearToneMapper override). */
    private var mtoonActive = false

    // Studio light rig entities (0 = not built)
    private var keyLightEntity: Int = 0
    private var fillLightEntity: Int = 0
    private var rimLightEntity: Int = 0

    // FPS measurement (reported via onFpsUpdated every FPS_WINDOW_NANOS)
    var onFpsUpdated: ((Int) -> Unit)? = null
    var onFrameTiming: ((frameTimeNanos: Long, workTimeNanos: Long) -> Unit)? = null

    /**
     * Fired when a fresh model load auto-switched the render mode to match the
     * model's materials (fresh switches follow the model: MToon materials →
     * MTOON, otherwise PBR — regardless of the pushed setting). Carries the
     * mode the model was actually loaded with; the controller relays it so the
     * app can sync its settings UI/persistence. Manual reloads (pushed mode)
     * never fire this.
     */
    var onRenderModeAutoDetected: ((RenderMode) -> Unit)? = null

    /**
     * Fired once per walk when it ends: [com.neethu.corelib.WalkFinished.arrived]=true
     * = the state machine reached the target; false = the walk was cancelled
     * (user/LLM stop). AvatarController relays this to its [walkFinished] flow
     * (AvatarSession turns it into UI events).
     */
    var onWalkFinished: ((com.neethu.corelib.WalkFinished) -> Unit)? = null

    /**
     * Fired once per walk when it **starts from standstill** ([startWalk] 的
     * wasIdle 分支)——走动中 retarget(摇杆逐帧/LLM 续腿/看门狗重发)不触发。
     * 电影运镜导演层的跟拍事件源(cinematic-camera-feasibility §5 WalkStarted
     * 行):ai_cmd/普通 walk_to 不经 `<move>` cue、不发 AvatarEvent.WalkStarted,
     * 导演直接吃本控制器级流。
     */
    var onWalkStarted: ((com.neethu.corelib.WalkStarted) -> Unit)? = null

    /** 回调投递主线程（walkStarted 的线程亲和；见 startWalk 内注释）。 */
    private val mainHandler = Handler(Looper.getMainLooper())
    private var fpsFrameCount = 0
    private var fpsWindowStartNanos = 0L

    companion object {
        init {
            com.google.android.filament.utils.Utils.init()
        }

        // Camera side of the scene: ModelViewer places the model at MODEL_CENTER
        // and the default orbit manipulator looks at it from +Z.
        private val MODEL_CENTER = floatArrayOf(0f, 0f, -4f)

        // camutils internal constants, pinned via the Manipulator.Builder so the
        // camera-shot driver's world→gesture conversions are exact:
        // - zoomSpeed: scroll(delta) moves eye+target along the gaze by
        //   zoomSpeed × (−delta) meters (linear).
        // - orbitSpeed: grabUpdate moves yaw/pitch by pixels × orbitSpeed radians
        //   (yaw from (grabX − x), pitch from (grabY − y)).
        // - fovDegrees/farPlane: only feed the strafe-pan raycast math; the
        //   render camera itself is a 28 mm lens set by ModelViewer.
        private const val MANIP_ZOOM_SPEED = 0.01f
        private const val MANIP_ORBIT_SPEED = 0.01f
        private const val MANIP_FOV_DEGREES = 33f
        private const val MANIP_FAR_PLANE = 5000f

        // Camera-shot transition tuning: exponential approach rate (1/s) toward
        // the shot pose, error thresholds for "arrived", and a hard timeout so
        // a pathological pose can never wedge the driver on. FOLLOW never
        // "arrives" (it tracks a moving body) — it uses a softer rate and
        // skips the timeout/arrival gates.
        private const val SHOT_APPROACH_RATE = 7f
        private const val FOLLOW_APPROACH_RATE = 5f
        private const val SHOT_ARRIVE_DIST = 0.012f
        private const val SHOT_ARRIVE_ANGLE_RAD = 0.02f
        private const val SHOT_TIMEOUT_NANOS = 4_000_000_000L

        /**
         * 运镜闭环单帧 pan 手势的像素上限（P1 验收修复「相机飞出世界」）：
         * camutils pan 按像素差平移 eye+target，巨量 err 的 roundToInt 溢出
         * （±2^31 px）会瞬移 pivot 形成正反馈天文数——单帧步长钉在 2000px
         * （≈数米），朝目标方向定步长收敛，不再放大。
         */
        private const val MAX_STEER_PAN_PIXELS = 2000f

        /**
         * FOLLOW 跟拍距离的物理上限（米，爆炸自愈护栏）：正常取景（激活快照
         * ≥2.5×span，guard 就近激活）远低于此；相机被异常帧甩远时，本上限把
         * 目标距离拉回 ≤25m，闭环数秒内自我归位而非自锁在天边（真机 R2 事故）。
         */
        private const val FOLLOW_MAX_DISTANCE_M = 25f

        /**
         * LYING 床面估计的回退余量（米，§4.2「拿不到用 floorY+0.6」）：接触
         * 豁免反查不命中 collider 时，床面 = 地板 + 此值。
         */
        private const val LYING_SURFACE_FALLBACK_M = 0.6f

        /**
         * LYING 头侧轴向限位的端面内收余量（米，P1-R2 验收⑤）：眼位退离床头
         * 板端平面的安全距离（网格与 AABB 端面同位）。
         */
        private const val LYING_PLANE_MARGIN_M = 0.05f

        /**
         * 躺/仰判别的骨盆 up 竖直分量阈值（§4.4）：hips up 列归一后 |y| 低于
         * 此值 ≈ 骨盆离竖直 >60°，判躺平。
         */
        private const val LYING_UP_Y_MAX = 0.5f

        // tan(fovDegrees/2) — feeds the pan world-per-pixel conversion.
        private val MANIP_FOV_TAN = tan(Math.toRadians((MANIP_FOV_DEGREES / 2f).toDouble())).toFloat()

        private val WORLD_UP = floatArrayOf(0f, 1f, 0f)

        // Proportional bone anchors for models without a humanoid rig. The
        // unit-cube normalization puts feet at y ≈ −1 and the head top at
        // y ≈ +1 around MODEL_CENTER; these match typical VRM bone heights.
        private const val HEAD_FALLBACK_Y = 0.8f
        private const val CHEST_FALLBACK_Y = 0.35f
        private const val HIPS_FALLBACK_Y = 0.0f

        // Three-point studio rig, built around MODEL_CENTER (the model sits at
        // (0, 0, -4)). Direction = the way the light travels. Every light in the
        // rig is a SPOT light — including the "sun": Filament composes a
        // directional light's direction with the camera/world transform in
        // FScene::prepare, and in practice that path lit this scene as if the
        // key were rotated 180° around Y (bright floor/backs, black faces and
        // front walls) no matter what transform the light entity carried. The
        // punctual (spot) path proved position- and direction-correct, so the
        // key is a wide-cone shadow-casting spot — a studio softbox in effect.
        // Spot intensity is candela; illuminance ≈ cd / distance².
        private val KEY_COLOR = floatArrayOf(1.0f, 0.98f, 0.95f)
        private const val KEY_CANDELA = 2_250_000f
        private val KEY_POSITION = floatArrayOf(2.0f, 5.0f, -2.0f)
        private val KEY_TARGET = floatArrayOf(0.0f, 0.9f, -4.0f)
        private const val KEY_CONE_INNER = 0.35f
        private const val KEY_CONE_OUTER = 0.7f

        // Fill: cool spot from up-front-left, aimed at the model's chest.
        // ~29000 lux at the subject ≈ a 1:2~1:3 key-to-fill ratio.
        private val FILL_COLOR = floatArrayOf(0.8f, 0.85f, 1.0f)
        private const val FILL_CANDELA = 300_000f
        private val FILL_POSITION = floatArrayOf(-2.0f, 2.6f, -2.0f)
        private val FILL_TARGET = floatArrayOf(0.0f, 1.1f, -4.0f)
        private const val FILL_CONE_INNER = 0.55f
        private const val FILL_CONE_OUTER = 1.0f

        // Rim: cool-white spot from up-behind, aimed past the model's head.
        // ~70000 lux on the model's back, outlining hair and shoulders.
        private val RIM_COLOR = floatArrayOf(0.95f, 0.97f, 1.0f)
        private const val RIM_CANDELA = 350_000f
        private val RIM_POSITION = floatArrayOf(0.0f, 2.7f, -6.0f)
        private val RIM_TARGET = floatArrayOf(0.0f, 1.3f, -4.0f)
        private const val RIM_CONE_INNER = 0.5f
        private const val RIM_CONE_OUTER = 0.9f

        private const val SPOT_FALLOFF_METERS = 15f

        /**
         * C7 接影地面半边长（米）：覆盖虚拟人最大姿态投影（臂展 ~0.5 m 半径）
         * × 1.2 余量；PCF 阴影只在此面片内可见，走动后跟随补位。
         */
        private const val SHADOW_GROUND_RADIUS_M = 0.6f

        /** C7 接影最大不透明度：全阴影处透视世界变暗到 1−此值（晴天满影观感）。 */
        private const val SHADOW_MAX_OPACITY = 0.85f

        /** 头发风外力：风速→加速度增益与安全限幅（模型单位/秒²；Verlet 稳定优先）。 */
        private const val SPRINGBONE_WIND_GAIN = 1.1f
        private const val SPRINGBONE_WIND_MAX = 1.3f

        private const val CONTACT_SHADOW_STEPS = 8
        private const val AO_RADIUS = 0.15f

        private const val FPS_WINDOW_NANOS = 500_000_000L

        // Pinch-pixels → manipulator scroll delta, matching GestureDetector's
        // private kZoomSpeed so programmatic zoom scales identically to fingers.
        private const val ZOOM_SPEED_PER_PIXEL = 0.1f

        // 走动停滞看门狗：WALKING 相位 5s 净位移 <0.15m 即判停滞
        private const val WALK_STALL_TIMEOUT_MS = 5_000L
        private const val WALK_STALL_MAX_RETRIES = 2

        /** 同目标持续 WALKING 的强停上限（ms）：正常腿 ≤10s,40s = 4× 余量。 */
        private const val WALK_NON_CONVERGENCE_MS = 40_000L

        // Material name hints for applyMaterialEnhancements (VRM/glTF conventions)
        private val EYE_NAME_HINTS = listOf("eye", "目", "瞳")
        private val SKIN_NAME_HINTS = listOf("skin", "face", "body", "顔", "脸", "肌")
        private val HAIR_NAME_HINTS = listOf("hair", "髪", "发")
    }

    private val choreoCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val observer = onFrameTiming
            val startedAt = if (observer == null) 0L else System.nanoTime()
            tick(frameTimeNanos)
            modelViewer.render(frameTimeNanos)
            if (observer != null && surfaceView.holder.surface.isValid) {
                observer(frameTimeNanos, System.nanoTime() - startedAt)
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    /**
     * 一帧的模拟步：doFrame 中除渲染与 Choreographer 自投递之外的全部逻辑
     * （docs/xr-openxr-feasibility.md §4.2 C2、§3.2）。顺序即原 doFrame 顺序：
     * 动画/VRMA → hips 拖拽 → 走动/接触定姿/遮挡 → 呼吸/视线/模仿 → 变换提交
     * → 表情/弹簧骨 → 运镜 → VFX → FPS/渐进进场。
     *
     * 手机端行为不变：doFrame = tick + render + 自投递。XR 模式（§3.2）不再
     * 投递 Choreographer 回调，改由 XR 帧驱动调用本方法后自行渲染双眼，
     * 免得一帧算两遍；重复进入前必须保证上一帧已渲染完（XR 线程栅栏等待）。
     */
    /**
     * §7 退路第 2 档旋钮(docs/xr-openxr-feasibility.md:278):弹簧骨隔帧步进
     * 节拍,1=每帧(默认,手机端行为不变);XR 桥(XrAvatarMount)设 2=每 2 帧
     * 步进一次。机制与 Stage 泵同款(Stage.kt:508-530):步进帧 dt=自上次步进
     * 累计的帧间隔(Verlet 一步≈两小步,视觉无损),轮空帧完全跳过弹簧工作。
     */
    @Volatile var springStride: Long = 1L
    private var springFrameSeq = 0L
    private var springAccumNanos = 0L

    /**
     * XR 帧预算旋钮(2026-11-09 六轮):tick 隔帧执行,1=每帧(默认,手机端不变)。
     * 动机:Pico xrWaitFrame 不吸收渲染溢出(waitFrame 立即返回),帧相位对
     * vsync 网格滑移=迟/准帧交替=ATW 基准横跳=转头剧烈抖动;主渲染须压进
     * 「槽距 13.9ms − 相位余量 3ms」。skip 帧不更新 lastFrameTimeNanos,执行帧
     * dt=两帧间隔(<0.05s 钳制上限)，动画采样率减半。XR 宿主可通过
     * XrAvatarMount 选择该诊断档，默认每帧更新姿态。
     */
    @Volatile var tickStride: Long = 1L
    private var tickFrameSeq = 0L

    /** XR 调优透传(七轮b):弹簧子步目标 Hz 与碰撞体开关(详见 VrmSpringBoneManager)。 */
    var springSubstepTargetHz: Float
        get() = springBoneManager?.substepTargetHz ?: 120f
        set(value) { springBoneManager?.substepTargetHz = value }
    var springCollidersEnabled: Boolean
        get() = springBoneManager?.collidersEnabled ?: true
        set(value) { springBoneManager?.collidersEnabled = value }

    // ── tick 分段剖析(七轮b):动画段/蒙皮传播/弹簧段 耗时累计,每 144 次执行
    //    打一条 XR tick profile(定位 72Hz 动画预算缺口)。仅 XR 桥在用 tickStride,
    //    手机端 stride=1 时剖析照跑但日志低频,开销可忽略。
    private var profTotalNs = 0L
    private var profAnimNs = 0L
    private var profSkinNs = 0L
    private var profSpringNs = 0L
    private var profExprNs = 0L
    private var profCount = 0L

    internal fun tick(frameTimeNanos: Long) {
        if (tickStride > 1L) {
            tickFrameSeq++
            if (tickFrameSeq % tickStride != 0L) return
        }
        val profT0 = System.nanoTime()
        // 拖拽位移的覆写检测基线：本帧动画分支若改写 hips 平移，写入值与
        // 之不同（基线里还带着上一帧叠加的拖拽位移）
        val hipsBefore = captureHipsTranslation()
        // 呼吸层双信号判定的快照：必须在动画分支之前拍（BreathBaseResolver
        // 用「动画前 vs 动画后」判定动画是否重写过，防 strip 误判锁死）
        breathEngine?.capturePreAnimation()
        // 视线层同款快照（头/颈被动画重写→全量写防顿挫；眼骨保留 strip）
        lookAtEngine?.capturePreAnimation()
        // VRMA animation takes priority over built-in animations
        val vrma = vrmaEngine
        if (vrma != null && vrma.isActive()) {
            if (vrma.consumeIdleSwap()) pendingSpringReset = true
            val elapsed = (frameTimeNanos - vrmaStartTime).toDouble() / 1_000_000_000.0
            vrma.update(elapsed.toFloat())
        } else {
            animator?.let { anim ->
                if (currentAnimationIndex >= 0 && currentAnimationIndex < anim.animationCount) {
                    val elapsedTimeSeconds = (frameTimeNanos - startTime).toDouble() / 1_000_000_000.0
                    val animDuration = anim.getAnimationDuration(currentAnimationIndex)

                    val time = if (isAnimationLooping) {
                        (elapsedTimeSeconds % animDuration).toFloat()
                    } else {
                        elapsedTimeSeconds.toFloat().coerceAtMost(animDuration)
                    }

                    anim.applyAnimation(currentAnimationIndex, time)
                }
            }
        }

        // Hips drag offset re-application: runs after the animation pass
        // (which rewrites the hips local transform every frame) and before
        // the gaze overlay / bone matrices read the pose — see
        // [applyHipsDragOffset].
        applyHipsDragOffset(hipsBefore)

        val gazeDt = if (lastFrameTimeNanos == 0L) 0.016f
        else ((frameTimeNanos - lastFrameTimeNanos).coerceAtLeast(0L)) / 1_000_000_000.0f

        // Locomotion root motion（自由走动）：root 是骨骼层级的父节点，
        // 写 root 变换与骨骼局部写入正交；放在动画/drag 钉层之后、蒙皮
        // 传播之前（程序化层的统一落点）。到达时由引擎切回 idle。
        updateLocomotion(gazeDt.coerceIn(0.001f, 0.05f))

        // 场景交互定姿（坐/躺接触对齐）：root 动画与走动层互斥
        // （applyContactPose 拒绝 WALKING），放在走动层之后的统一落点。
        updateContactPose(gazeDt.coerceIn(0.001f, 0.05f))

        // 防遮挡（墙体自动剖切）：相机→身体检测线，命中即隐藏（layerMask）。
        // 放 updateCameraShot 之前——本帧运镜基向量刚写入 Manipulator，
        // 遮挡判定用最新机位；TransformManager 已在本帧 commit。
        updateSceneOcclusion(gazeDt.coerceIn(0.001f, 0.05f))

        // Breath overlay（呼吸）: spine/shoulder micro-rotation rides on
        // the animated pose — runs after the animation wrote bone locals
        // (its strip-and-overlay bookkeeping re-anchors on the fresh pose)
        // and before the gaze overlay reads the head world pose, so the
        // gaze follows the breath lift naturally. All bone-programmatic
        // layers must land before updateBoneMatrices() propagates skin
        // matrices.
        breathEngine?.update(gazeDt.coerceIn(0.001f, 0.05f))

        // Gaze overlay: rides on top of the animated pose — reads the
        // post-animation head world transform and adds clamped head/neck/
        // eye rotation toward the look-at target — so it must run after
        // the animation has written bone locals and before skin matrices
        // propagate. (The single updateBoneMatrices below covers both
        // animation branches; the spring-bone block re-runs it later.)
        lookAtEngine?.update(gazeDt.coerceIn(0.001f, 0.05f))

        // Mimic overlay（「模仿我」）：neck/head + 双臂的**绝对方向**驱动，
        // 排在视线之后（头/颈 mimic 赢=跟用户转头，眼睛保持注视相机），
        // 蒙皮传播之前（骨骼程序化层的统一落点）。一次性 VRMA 播放期间挂起
        // （`<act:>` 手势完整播完，播完自动续上）；断供 >600ms 引擎自愈还原。
        val animationWrote = (vrma != null && vrma.isActive()) ||
            (animator != null && currentAnimationIndex >= 0)
        val oneShotActive = (vrma?.isOneShotActive() == true) ||
            (animator != null && currentAnimationIndex >= 0 && !isAnimationLooping)
        mimicEngine?.update(
            gazeDt.coerceIn(0.001f, 0.05f),
            SystemClock.elapsedRealtime(),
            animationWrote,
            oneShotActive,
        )
        // VrmaFinished 边沿（one-shot 激活沿下降 = 播完/被打断/被顶替淡出）：
        // 喂配饰状态机延迟隐藏（对齐团播 AvatarRuntime.postAnimation）
        if (prevOneShotActive && !oneShotActive) {
            currentVrmaPath?.let { accessoryManager?.onVrmaFinished(it) }
        }
        prevOneShotActive = oneShotActive
        // 显式提交本帧全部局部变换写入（idle/呼吸/视线）：TransformManager
        // 惰性求值，commit 前所有 getWorldTransform/蒙皮都读旧世界变换。
        // gti 依赖 lookAt 内部的 commit——gaze off（target=null 提前 return）
        // 时无人提交，本帧呼吸写入全部丢失（头部方波抽搐根因）。
        modelViewer.engine.transformManager.commitLocalTransformTransaction()
        val profT1 = System.nanoTime()
        animator?.updateBoneMatrices()
        val profT2 = System.nanoTime()

        // Update expression morph weights each frame (with smooth transitions)
        val profT2a = System.nanoTime()
        expressionManager?.update(frameTimeNanos)
        val profT2b = System.nanoTime()

        // Re-anchor spring bone tails after a pose snap (animation / VRMA start-stop).
        // Runs once, after the first frame of the new pose has been applied.
        if (pendingSpringReset && springBoneManager != null) {
            springBoneManager?.reset()
            pendingSpringReset = false
        }

        // Spring bone physics — runs after animation, before render.
        // §7 退路第 2 档:隔帧步进([springStride]),机制与 Stage 泵同款
        // (Stage.kt:508-530,Verlet 一步≈两小步):seq % stride == 0 的帧才
        // 步进,dt=自上次步进累计的帧间隔(一次钳制 0.001~0.05s);轮空帧完全
        // 跳过弹簧工作与二次骨骼传播(蒙皮传播 :829 每帧照常)。
        // stride=1 时逐帧累积即刻步进并清零,与原每帧路径等价。
        if (lastFrameTimeNanos > 0L) {
            springAccumNanos += (frameTimeNanos - lastFrameTimeNanos).coerceAtLeast(0L)
            springFrameSeq++
            if (springFrameSeq % springStride.coerceAtLeast(1) == 0L) {
                val dt = (springAccumNanos / 1_000_000_000.0f).coerceIn(0.001f, 0.05f)
                springBoneManager?.update(dt)
                // Re-propagate bone matrices after spring bone modifies transforms
                if (springBoneManager != null) {
                    animator?.updateBoneMatrices()
                }
                springAccumNanos = 0L
            }
        }
        val profT3 = System.nanoTime()
        profTotalNs += profT3 - profT0
        profAnimNs += profT1 - profT0
        profSkinNs += profT2 - profT1
        profSpringNs += profT3 - profT2b
        profExprNs += profT2b - profT2a
        profCount++
        if (profCount >= 144L) {
            val n = profCount.toFloat()
            Log.i("AvatarXR", String.format(
                "XR tick profile(144 帧): total=%.2f anim=%.2f skin=%.2f expr=%.2f spring=%.2f ms",
                profTotalNs / n / 1e6, profAnimNs / n / 1e6,
                profSkinNs / n / 1e6, profExprNs / n / 1e6, profSpringNs / n / 1e6))
            profTotalNs = 0; profAnimNs = 0; profSkinNs = 0
            profSpringNs = 0; profExprNs = 0; profCount = 0
        }
        // Camera-shot framing: steer the manipulator toward the shot pose
        // (bones may have moved this very frame, so this runs after the
        // animation/spring-bone updates, right before render).
        updateCameraShot(frameTimeNanos)
        // VFX 泵：updateCameraShot 之后（同帧相机基向量刚写入 Manipulator，
        // Billboard 无一帧滞后）、render 之前（docs/vfx-feasibility.md §4.4）。
        vfxManager?.update(frameTimeNanos)
        feedSpringBoneWind()
        lastFrameTimeNanos = frameTimeNanos

        updateFps(frameTimeNanos)

        // Progressively populate scene entities as textures become ready
        populateSceneEntities()

        // XR（§3.2）:render() 不跑，avatar 资源泵由本 tick 收口（位于 XR 渲染层
        // beginFrame 之前，本帧新就绪的 renderable 当帧入景）
        if (xrMode) pumpAvatarLoadXr()

        // XR C7 完整版（§3.6）：接影地面跟随 + 三盏 SPOT 灯 rig 刚性平移。
        // 放在 tick 最尾（本帧 root 平移/转身已写入并 commit，跟随读到位姿真值；
        // 位于渲染层 beginFrame 之前，当帧生效）。手机端 xrMode=false 不可达，
        // 行为逐位不变。
        if (xrMode) xrShadowFollowTick()

    }

    private fun updateFps(frameTimeNanos: Long) {
        if (fpsWindowStartNanos == 0L) {
            fpsWindowStartNanos = frameTimeNanos
            fpsFrameCount = 0
        }
        fpsFrameCount++
        val elapsed = frameTimeNanos - fpsWindowStartNanos
        if (elapsed >= FPS_WINDOW_NANOS) {
            onFpsUpdated?.invoke(((fpsFrameCount * 1_000_000_000L) / elapsed).toInt())
            fpsFrameCount = 0
            fpsWindowStartNanos = frameTimeNanos
        }
    }

    init {
        setupSkybox()
        applyRenderSettings(config.renderSettings)
        if (config.enableTouch) {
            // C3:触摸注册走 RenderSurface 接口(手机=SurfaceView 原样转发,
            // 监听器语义/分发不变;XR=XrEyeRenderSurface no-op,不提供触摸)。
            renderSurface.setTouchListener(android.view.View.OnTouchListener { _, event ->
                if (isDragMode) {
                    when (event.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            lastTouchX = event.x
                            lastTouchY = event.y
                        }
                        android.view.MotionEvent.ACTION_MOVE -> {
                            val dx = event.x - lastTouchX
                            val dy = event.y - lastTouchY
                            lastTouchX = event.x
                            lastTouchY = event.y
                            if (dragMovesHips && hipsEntity != 0) {
                                // VRM 0.x models carry a 180° Y root rotation: the hips
                                // local frame is flipped relative to the world.
                                val sign = if (isVrm0) -1f else 1f
                                // 只累加；落盘在每帧动画覆写之后（applyHipsDragOffset），
                                // 否则直接写 hips 下一帧就被动画冲掉（T-pose 才能拖的 bug）
                                hipsDragOffset[0] += dx * 0.005f * sign
                                hipsDragOffset[1] -= dy * 0.005f
                                hipsDragState = HipsDragOffsetSolver.State(hipsDragState.base, true)
                            } else {
                                modelViewer.asset?.let { asset ->
                                    val tm = modelViewer.engine.transformManager
                                    val instance = tm.getInstance(asset.root)
                                    if (instance != 0) {
                                        val mat = FloatArray(16)
                                        tm.getTransform(instance, mat)
                                        mat[12] += dx * 0.005f
                                        mat[13] -= dy * 0.005f
                                        tm.setTransform(instance, mat)
                                    }
                                }
                            }
                        }
                    }
                    true
                } else {
                    // Any camera-touch cancels the shot transition — the user
                    // takes over from wherever the camera currently is.
                    if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN ||
                        event.actionMasked == android.view.MotionEvent.ACTION_POINTER_DOWN
                    ) {
                        cancelShotTransition()
                    }
                    modelViewer.onTouchEvent(event)
                    true
                }
            })
        }
    }

    // ── Render Settings API ──────────────────────────────────────────────

    /**
     * Apply a full set of PBR render settings. Every part is hot-swappable;
     * safe to call repeatedly with unchanged values (the shadow-casting key
     * light is only rebuilt when its shadow options change, and fill/rim are
     * only touched when the rig actually changes).
     */
    fun applyRenderSettings(settings: AvatarRenderSettings) {
        renderSettings = settings
        applyLighting()
        applyIblSettings()
        applyViewSettings()
        applyMaterialEnhancements()
        skyboxManager?.setBrightness(settings.skyboxBrightness)
    }

    /** Shadow-related key-light options; changing them requires a light rebuild. */
    private data class ShadowSignature(
        val shadowMapSize: Int,
        val contactShadows: Boolean,
    )

    private var keyShadowSignature: ShadowSignature? = null

    private fun applyLighting() {
        // The key light entity is kept across rig switches (only its shadow
        // options force a rebuild): destroying it would drop the shadow map
        // and re-trigger shadow shader variants, which shows up as a visible
        // hitch every time the user changes the lighting rig.
        val shadowSignature = ShadowSignature(
            shadowMapSize = renderSettings.shadowMapSize,
            contactShadows = renderSettings.contactShadows,
        )
        if (keyLightEntity == 0 || shadowSignature != keyShadowSignature) {
            keyShadowSignature = shadowSignature
            destroyLight(keyLightEntity)
            keyLightEntity = 0
            keyLightEntity = createSpotLight(
                color = KEY_COLOR,
                candela = KEY_CANDELA,
                position = KEY_POSITION,
                target = KEY_TARGET,
                coneInner = KEY_CONE_INNER,
                coneOuter = KEY_CONE_OUTER,
                castShadows = true,
                shadowMapSize = renderSettings.shadowMapSize,
                contactShadows = renderSettings.contactShadows,
            )
        }

        // Fill / rim are punctual (spot) lights, so they can be added and
        // removed freely without touching the shadow-casting key.
        when (renderSettings.lightingRig) {
            LightingRig.KEY_ONLY -> {
                destroyLight(fillLightEntity); fillLightEntity = 0
                destroyLight(rimLightEntity); rimLightEntity = 0
            }
            LightingRig.KEY_FILL -> {
                destroyLight(rimLightEntity); rimLightEntity = 0
                if (fillLightEntity == 0) {
                    fillLightEntity = createSpotLight(
                        color = FILL_COLOR,
                        candela = FILL_CANDELA,
                        position = FILL_POSITION,
                        target = FILL_TARGET,
                        coneInner = FILL_CONE_INNER,
                        coneOuter = FILL_CONE_OUTER,
                    )
                }
            }
            LightingRig.STUDIO -> {
                if (fillLightEntity == 0) {
                    fillLightEntity = createSpotLight(
                        color = FILL_COLOR,
                        candela = FILL_CANDELA,
                        position = FILL_POSITION,
                        target = FILL_TARGET,
                        coneInner = FILL_CONE_INNER,
                        coneOuter = FILL_CONE_OUTER,
                    )
                }
                if (rimLightEntity == 0) {
                    rimLightEntity = createSpotLight(
                        color = RIM_COLOR,
                        candela = RIM_CANDELA,
                        position = RIM_POSITION,
                        target = RIM_TARGET,
                        coneInner = RIM_CONE_INNER,
                        coneOuter = RIM_CONE_OUTER,
                    )
                }
            }
        }

        // The MToon math ignores scene lights; it takes the key light as a
        // material parameter instead (direction TOWARD the light).
        applyMToonKeyLight()

        // XR C7 灯随：本方法会按 authored 平移重建 key（shadow 档位变化）或新建
        // fill/rim（rig 档位切换），刚跟随过的平移偏移会被写回原点——在此回放
        // 当前偏移。xrLightRigOffset 恒 null（手机端/未锚定）= no-op，行为不变。
        xrReapplyLightRigOffset()
    }

    /** Push the studio key light into the MToon materials (no-op when inactive). */
    private fun applyMToonKeyLight() {
        val applier = mtoonApplier ?: return
        val dir = normalize(
            floatArrayOf(
                KEY_POSITION[0] - KEY_TARGET[0],
                KEY_POSITION[1] - KEY_TARGET[1],
                KEY_POSITION[2] - KEY_TARGET[2],
            )
        )
        applier.setKeyLight(dir, MToonApplier.defaultLightColor(KEY_COLOR))
    }

    /**
     * Build a light entity and add it to the scene. Every light gets a
     * TransformManager component: Filament composes a light's world direction
     * and position with its entity transform, and a light without one falls
     * back to transform instance 0 (whatever component happens to live there),
     * which mangles the authored direction.
     */
    private fun createLightEntity(builder: LightManager.Builder, position: FloatArray): Int {
        val engine = modelViewer.engine
        val entity = EntityManager.get().create()
        builder.build(engine, entity)
        val tm = engine.transformManager
        tm.create(entity)
        val instance = tm.getInstance(entity)
        val transform = FloatArray(16).apply {
            this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f
            this[12] = position[0]; this[13] = position[1]; this[14] = position[2]
        }
        tm.setTransform(instance, transform)
        modelViewer.scene.addEntity(entity)
        return entity
    }

    /** Spot light at [position] aimed at [target]; intensity in candela. */
    private fun createSpotLight(
        color: FloatArray,
        candela: Float,
        position: FloatArray,
        target: FloatArray,
        coneInner: Float,
        coneOuter: Float,
        castShadows: Boolean = false,
        shadowMapSize: Int = 1024,
        contactShadows: Boolean = false,
    ): Int {
        val aim = normalize(
            floatArrayOf(
                target[0] - position[0],
                target[1] - position[1],
                target[2] - position[2],
            )
        )
        val builder = LightManager.Builder(LightManager.Type.SPOT)
            .color(color[0], color[1], color[2])
            .intensity(candela)
            .direction(aim[0], aim[1], aim[2])
            .spotLightCone(coneInner, coneOuter)
            .falloff(SPOT_FALLOFF_METERS)
            .castShadows(castShadows)
        if (castShadows) {
            builder.shadowOptions(
                LightManager.ShadowOptions().apply {
                    mapSize = shadowMapSize
                    screenSpaceContactShadows = contactShadows
                    stepCount = CONTACT_SHADOW_STEPS
                }
            )
        }
        return createLightEntity(builder, position)
    }

    private fun destroyLight(entity: Int) {
        if (entity == 0) return
        val engine = modelViewer.engine
        modelViewer.scene.remove(entity)
        engine.destroyEntity(entity)
    }

    private fun normalize(v: FloatArray): FloatArray {
        val length = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        // P1 验收修复（相机飞出世界的 1/eps 特征防线）：eps 下限——亚正规浮点
        // 模长（eye≈target 退化态）除出 1e19+ 天文方向向量喂进闭环；模长不足
        // 返回稳定 +Z 兜底（ShotSolver.normalize 同口径）。
        return if (length > 1e-8f) {
            floatArrayOf(v[0] / length, v[1] / length, v[2] / length)
        } else {
            floatArrayOf(0f, 0f, 1f)
        }
    }

    private fun applyIblSettings() {
        val ibl = modelViewer.scene.indirectLight ?: return
        ibl.setIntensity(renderSettings.iblIntensity)
        val radians = Math.toRadians(renderSettings.iblRotationDegrees.toDouble())
        val c = cos(radians).toFloat()
        val s = sin(radians).toFloat()
        ibl.setRotation(floatArrayOf(c, 0f, -s, 0f, 1f, 0f, s, 0f, c))
        skyboxManager?.setEnvironmentLuminance(currentSkyboxEnvLuminance())
    }

    // ── XR 接缝 C5:多 View 观感设置（docs/xr-openxr-feasibility.md §4.2）──

    /**
     * [applyViewSettings]/[applyToneMapping] 的目标 View 列表。null（默认）
     * = 手机路径，回落 ModelViewer 的单一主 View；XR 立体模式（§3.1 双 View
     * 多遍）由同模块的 XR 渲染层写入两眼的 View（左→右），全部观感设置对
     * 列表内每个 View 同步应用，保证两眼一致（§3.3）。写入后须重推一次观感
     * （applyViewSettings 所在的调用路径）。
     */
    internal var xrTargetViews: List<View>? = null
    private var xrMsaaSamples: Int? = null

    private fun targetViews(): List<View> = xrTargetViews ?: listOf(modelViewer.view)

    // ── XR 接缝 C7 完整版:接影地面 + 三盏 SPOT 灯 rig 跟随（§3.6）─────────
    // 手机端（xrMode=false）以下字段恒空、方法不可达（唯一驱动点 tick 尾的
    // xrShadowFollowTick 带 xrMode 门），行为逐位不变。纯数学半边在
    // XrShadowFollow（JVM 单测），Filament 半边在 XrShadowCatcherGround。
    //
    // 灯随口径（§3.6「保持原相对偏移、跟着虚拟人平移」）：三盏灯 rig 围绕
    // MODEL_CENTER 排布（手机端 = bbox 中心），XR 端刚性平移使其参考点始终
    // 对准虚拟人 bbox 中心——各灯 position/target 相对偏移逐位不变（纯平移
    // 不改方向，MToon key light 方向天然一致），照度不缩放（candela/d² 按
    // 世界单位，保持手机端同款）。顺带修复批次一遗留错位：XR 模型锚在世界
    // 原点而 rig 仍瞄准 z=−4（MODEL_CENTER），跟随首次锚定即把 rig 拉回
    // 虚拟人身边。

    /** 接影地面（C7；创建失败/被关 = null——双眼照常渲，只是没有接触阴影）。 */
    private var xrShadowGround: XrShadowCatcherGround? = null

    /**
     * 接影地面开关，由 XrAvatarMount 绑定立体渲染器时同步。关闭时销毁已有
     * 地面和影灯，也防止后续 tick 再创建。
     */
    internal var xrShadowCatcherEnabled: Boolean = true
        set(value) {
            field = value
            if (!value) {
                xrShadowGround?.destroy()
                xrShadowGround = null
            }
        }

    /** 灯 rig 当前平移偏移（世界单位；null = 尚未锚定到虚拟人，全部 no-op）。 */
    private var xrLightRigOffset: FloatArray? = null

    /** 米↔世界单位映射（setVirtualFloor 时存；地面高/面片半径换算用）。 */
    private var xrShadowMapping: XrWorldMapping? = null

    // 复用缓冲（tick 尾路径零分配；主线程串行）
    private val xrRootMatrix = FloatArray(16)
    private val xrCenterScratch = FloatArray(3)
    private val xrOffsetScratch = FloatArray(3)
    private val xrLightTranslationScratch = FloatArray(3)
    private val xrLightMatrixScratch = FloatArray(16)
    private val xrSunDirectionScratch = FloatArray(3)

    /**
     * XR 帧尾（tick 最尾、本帧 root 写入已 commit）：读虚拟人 bbox 中心
     * （root 矩阵作用于资产 bbox 中心，含 VRM0 Y-180 翻转与 turnTo 转身），
     * 接影地面跟随 + 灯 rig 刚性平移。tickStride 门之上（随 tick 节拍，
     * XR 现值 36Hz——位移是慢变量，足够）。灯随不受 [xrShadowCatcherEnabled]
     * 门控（两盏独立开关：双眼阴影/接影归 XrStereoRenderer.shadowCatcherEnabled
     * + 本开关，灯随是 §3.6 独立交付项，XR 模式恒开）。
     */
    private fun xrShadowFollowTick() {
        val asset = modelViewer.asset ?: return
        val engine = modelViewer.engine
        val rootInstance = engine.transformManager.getInstance(asset.root)
        if (rootInstance == 0) return
        engine.transformManager.getTransform(rootInstance, xrRootMatrix)
        val bbox = asset.boundingBox
        XrShadowFollow.transformPoint(
            xrRootMatrix, bbox.center[0], bbox.center[1], bbox.center[2], xrCenterScratch)
        val centerX = xrCenterScratch[0]
        val centerY = xrCenterScratch[1]
        val centerZ = xrCenterScratch[2]
        val mapping = xrShadowMapping
        val metersPerUnit = mapping?.metersPerWorldUnit ?: 1f
        // 地面高（世界单位）= **当前虚拟地面**（setVirtualFloor/applyFloorOffsetCm
        // 维护的 virtualFloorStageY;未开 = STAGE y=0）的映射位——与模型根/
        // 碰撞地面同一基准（SoulLinkRenderer.kt setVirtualFloor 的
        // metersToWorldUnits(floorStageYMeters) + worldFloorY 同式），`floor ±cm`
        // 抬/降地面后面片跟着走,不再钉在 STAGE 0。面片再下沉 ~5mm 杀 z-fighting
        val floorWorldY =
            (mapping?.metersToWorldUnits(virtualFloorStageY ?: 0f) ?: 0f) +
                (mapping?.worldFloorY ?: 0f)
        val planeY = floorWorldY - XrShadowFollow.PLANE_DROP_METERS * metersPerUnit

        // 接影地面首 tick 创建（§3.6 接触阴影）：半边长 0.6 m（虚拟人臂展余量），
        // 影灯方向 = key 灯行进方向（接触阴影与 MToon 主光一致），PCF 1024 在
        // XrShadowCatcherGround 内落实
        if (xrShadowCatcherEnabled && xrShadowGround == null) {
            XrShadowFollow.sunDirection(
                KEY_POSITION[0], KEY_POSITION[1], KEY_POSITION[2],
                KEY_TARGET[0], KEY_TARGET[1], KEY_TARGET[2], xrSunDirectionScratch)
            xrShadowGround = XrShadowCatcherGround.create(
                engine,
                modelViewer.scene,
                halfExtentWorldUnits = SHADOW_GROUND_RADIUS_M / metersPerUnit,
                maxOpacity = SHADOW_MAX_OPACITY,
                sunDirectionXYZ = xrSunDirectionScratch,
            )
        }
        if (xrShadowCatcherEnabled) {
            xrShadowGround?.updateAt(centerX, planeY, centerZ)
        }

        // 灯 rig 刚性平移：offset = 虚拟人中心 − 手机端 rig 参考点（MODEL_CENTER，
        // = bbox 中心）。与上次应用值差超死区才写 TransformManager（3 盏灯）。
        XrShadowFollow.rigOffset(centerX, centerY, centerZ, MODEL_CENTER, xrOffsetScratch)
        val previous = xrLightRigOffset
        val moved = previous == null || XrShadowFollow.movedBeyondEpsilon(
            previous[0], previous[1], previous[2],
            xrOffsetScratch[0], xrOffsetScratch[1], xrOffsetScratch[2],
            XrShadowFollow.MOVE_EPSILON_WORLD_UNITS)
        if (moved) {
            xrApplyLightRigOffset(xrOffsetScratch)
            if (previous == null) {
                xrLightRigOffset = floatArrayOf(
                    xrOffsetScratch[0], xrOffsetScratch[1], xrOffsetScratch[2])
            } else {
                previous[0] = xrOffsetScratch[0]
                previous[1] = xrOffsetScratch[1]
                previous[2] = xrOffsetScratch[2]
            }
        }

        // 本尾段写过的变换（面片 + 三盏灯）立即 commit：tick 主体的 commit 在
        // 本段之前已跑，不补一刀则这些写入要拖到下个 stride 帧才生效（面片
        // 跟随滞后一个 stride ≈ 28ms，快速走动时影子脱脚）。commit 幂等，
        // 蒙皮早在 updateBoneMatrices 读过，不受影响。
        engine.transformManager.commitLocalTransformTransaction()
    }

    /**
     * applyLighting 尾钩：灯 rig 重建（key 的 shadow 档位变化重建 key、rig 档位
     * 切换重建 fill/rim）会把灯平移写回 authored 原点——回放当前跟随偏移。
     * 偏移未锚定（null，含手机端恒态）= no-op。
     */
    private fun xrReapplyLightRigOffset() {
        val offset = xrLightRigOffset ?: return
        xrApplyLightRigOffset(offset)
    }

    /**
     * 把 [offset] 应用到三盏灯实体的平移列（= authored + offset）。灯实体的
     * 变换由 [createLightEntity] 写为单位旋转 + authored 平移，且无人改旋转——
     * 这里直接重写完整矩阵（免读回），耦合点即本类内这两处。
     */
    private fun xrApplyLightRigOffset(offset: FloatArray) {
        xrApplyLightRigOffsetTo(keyLightEntity, KEY_POSITION, offset)
        xrApplyLightRigOffsetTo(fillLightEntity, FILL_POSITION, offset)
        xrApplyLightRigOffsetTo(rimLightEntity, RIM_POSITION, offset)
    }

    private fun xrApplyLightRigOffsetTo(entity: Int, authored: FloatArray, offset: FloatArray) {
        if (entity == 0) return
        val tm = modelViewer.engine.transformManager
        val instance = tm.getInstance(entity)
        if (instance == 0) return
        for (k in 0..15) xrLightMatrixScratch[k] = 0f
        xrLightMatrixScratch[0] = 1f
        xrLightMatrixScratch[5] = 1f
        xrLightMatrixScratch[10] = 1f
        xrLightMatrixScratch[15] = 1f
        XrShadowFollow.lightTranslation(authored, offset, xrLightTranslationScratch)
        xrLightMatrixScratch[12] = xrLightTranslationScratch[0]
        xrLightMatrixScratch[13] = xrLightTranslationScratch[1]
        xrLightMatrixScratch[14] = xrLightTranslationScratch[2]
        tm.setTransform(instance, xrLightMatrixScratch)
    }

    private fun applyViewSettings() {
        val settings = renderSettings
        val samples = xrMsaaSamples

        // 手机端 1 个 View；XR 两眼各 1 个（同一套设置逐眼应用，C5）。
        for (view in targetViews()) {
            // Ambient occlusion
            view.setAmbientOcclusionOptions(
                View.AmbientOcclusionOptions().apply {
                    enabled = settings.ambientOcclusion != AmbientOcclusionQuality.OFF
                    aoType = if (settings.ambientOcclusion == AmbientOcclusionQuality.STANDARD) {
                        View.AmbientOcclusionOptions.AmbientOcclusionType.SAO
                    } else {
                        View.AmbientOcclusionOptions.AmbientOcclusionType.GTAO
                    }
                    quality = if (settings.ambientOcclusion == AmbientOcclusionQuality.HIGH) {
                        View.QualityLevel.HIGH
                    } else {
                        View.QualityLevel.MEDIUM
                    }
                    radius = AO_RADIUS
                }
            )

            // Bloom
            view.setBloomOptions(
                View.BloomOptions().apply {
                    enabled = settings.bloomEnabled
                    strength = settings.bloomStrength.coerceIn(0f, 0.5f)
                    quality = View.QualityLevel.MEDIUM
                }
            )

            // Anti-aliasing (the three strategies are mutually exclusive)
            val msaa = View.MultiSampleAntiAliasingOptions()
            val taa = View.TemporalAntiAliasingOptions()
            when (if (samples == null) settings.antiAliasing else AntiAliasingMode.NONE) {
                AntiAliasingMode.NONE -> view.antiAliasing = View.AntiAliasing.NONE
                AntiAliasingMode.FXAA -> view.antiAliasing = View.AntiAliasing.FXAA
                AntiAliasingMode.MSAA_4X -> {
                    view.antiAliasing = View.AntiAliasing.NONE
                    msaa.enabled = true
                    msaa.sampleCount = 4
                }
                AntiAliasingMode.TAA -> {
                    view.antiAliasing = View.AntiAliasing.NONE
                    taa.enabled = true
                    taa.sharpness = 0.25f
                }
            }
            if (samples != null) {
                // Geometric MSAA runs without post-processing on the XR views.
                msaa.enabled = samples > 1
                msaa.sampleCount = samples
            }
            view.setMultiSampleAntiAliasingOptions(msaa)
            view.setTemporalAntiAliasingOptions(taa)

            // Shadow look (map size / contact shadows live on the key light entity)
            view.setShadowType(if (settings.softShadows) View.ShadowType.PCSS else View.ShadowType.PCF)

            // Depth of field, focused on the model
            view.setDepthOfFieldOptions(
                View.DepthOfFieldOptions().apply {
                    enabled = settings.depthOfFieldEnabled
                    maxApertureDiameter = 0.01f
                }
            )
            if (settings.depthOfFieldEnabled) {
                // 对焦距离是 Camera 级属性：手机端唯一相机，循环内重复执行幂等。
                // C4 收口：手机委托主相机读写（行为逐位不变）；XR 源 no-op
                // （路线 A §3.3 关后处理，DOF 本就不生效，双眼相机位姿归 C7）。
                cameraPoseSource.applyDepthOfFieldFocus()
            }

            // HDR color buffer is required for bloom/tone mapping to behave
            view.renderQuality = view.renderQuality.apply {
                hdrColorBuffer = View.QualityLevel.HIGH
            }
            view.dynamicResolutionOptions = view.dynamicResolutionOptions.apply {
                enabled = false
            }
        }

        // MToon materials output linear color and count on the grading pass
        // for the sRGB encode (parity with the desktop viewer's Linear setup +
        // three's NoToneMapping); only applied when the model actually has
        // MToon materials, so PBR models keep the user's tone mapping.
        applyToneMapping(if (mtoonActive) ToneMappingMode.LINEAR else settings.toneMapping)
    }

    private fun applyToneMapping(mode: ToneMappingMode) {
        // Building the color grading LUT is not free — skip when unchanged
        if (mode == appliedToneMapping && colorGrading != null) return
        appliedToneMapping = mode
        val engine = modelViewer.engine
        val toneMapper: ToneMapper = when (mode) {
            ToneMappingMode.LINEAR -> ToneMapper.Linear()
            ToneMappingMode.FILMIC -> ToneMapper.Filmic()
            ToneMappingMode.ACES -> ToneMapper.ACES()
        }
        val grading = ColorGrading.Builder()
            .quality(ColorGrading.QualityLevel.HIGH)
            .toneMapper(toneMapper)
            .build(engine)
        // LUT 只建一次，逐 View 挂载（手机 1 个；XR 两眼共享同一实例，C5）
        for (view in targetViews()) view.setColorGrading(grading)
        colorGrading?.let { engine.destroyColorGrading(it) }
        colorGrading = grading
    }

    // ── XR 模式挂载缝（docs/xr-openxr-feasibility.md §6 S0.3；C8 正式化在 P1）──
    // SoulLinkRenderer 是 internal 类，XR 宿主经同模块的 XrAvatarMount（corelib.xr
    // 公共桥）驱动本节 API。全部为 xrMode=true 路径，手机端不触及。

    /** 等身标定 k（§3.4）：transformToUnitCube 的缩放系数（hips 链实测口径，
     *  :2685 hipsRenderScale）。须在模型加载 + 变换 commit 之后读（该方法
     *  注释的「运行帧」前提）。s = 1/k。 */
    internal fun hipsRenderScaleK(): Float = hipsRenderScale()

    /** MToon 材质换装是否已生效（GlbMToon.patchGlb + MToonApplier，表情/描边
     *  渲染正确的前提之一；morph 权重补丁 GlbMorphPatcher 在 loadModelBytes
     *  无条件先跑）。 */
    internal val isMtoonActive: Boolean get() = mtoonActive

    /** VRMA idle 循环是否在播（真机日志判据:模型加载后 idle 拉起）。 */
    internal val vrmaIdlePlaying: Boolean get() = vrmaEngine?.isActive() == true

    /** 装配期变换提交（ hipsRenderScaleK 读取前提；与 tick :809 同一 API）。 */
    internal fun commitXrLoadTransforms() {
        modelViewer.engine.transformManager.commitLocalTransformTransaction()
    }

    /**
     * 诊断:hips 世界平移（XR 装配期「idle 播放」探针——两采样点位移 ≠ 0 即
     * VRMA idle 确实在驱动骨骼）。须在 tick/commit 之后读（已 commit 口径）。
     */
    internal fun hipsWorldTranslationForXr(out: FloatArray) {
        out[0] = 0f; out[1] = 0f; out[2] = 0f
        val hips = vrmaEngine?.let { engineHipsEntity(it) } ?: return
        val inst = modelViewer.engine.transformManager.getInstance(hips)
        if (inst == 0) return
        val m = FloatArray(16)
        modelViewer.engine.transformManager.getWorldTransform(inst, m)
        out[0] = m[12]; out[1] = m[13]; out[2] = m[14]
    }

    /** §3.3 透明背景:skybox (0,0,0,0)。View 侧 TRANSLUCENT 由 XrStereoRenderer
     *  置；层标志 BLEND_TEXTURE_SOURCE_ALPHA 由 XR 宿主置。 */
    internal fun applyXrTransparentSkybox() {
        skyboxManager?.setColor(floatArrayOf(0f, 0f, 0f, 0f))
    }

    /** C5:写入双眼 View（左→右）并重推全套观感（applyRenderSettings 内部对
     *  xrTargetViews 列表逐 View 应用）。路线 A 的 View.isPostProcessingEnabled
     *  =false 由 XrStereoRenderer 置好，本类观感设置不改它。 */
    internal fun attachXrEyeViews(views: List<View>, msaaSamples: Int?) {
        require(msaaSamples == null || msaaSamples == 1 || msaaSamples == 2 || msaaSamples == 4)
        xrMsaaSamples = msaaSamples
        xrTargetViews = views
        applyRenderSettings(renderSettings)
    }

    // ── XR 接缝 C6:虚拟地面（docs/xr-openxr-feasibility.md §3.6）─────────
    // AR 无场景 GLB:开启后放开坑 4「虚空行走」NO_SCENE 守卫（startWalk/
    // startStrafe 走 BoundsWalls.walkSceneGuardPassed），并把合成碰撞体
    // （地板薄板 + STAGE 安全区四面墙，BoundsWalls 纯数学）挂进碰撞世界——
    // 地面吸附/登阶/推离/墙滑/blocked 归因全复用现有机器。手机路径永不
    // 开启（本节入口只由 XR 桥 XrAvatarMount.setVirtualFloor 调），守卫与
    // 碰撞行为逐位不变。

    /** 虚拟地面是否开启（XR 专用;[virtualFloorStageY] 非 null = 开启）。 */
    internal var virtualFloorEnabled: Boolean = false
        private set

    /** 虚拟地面 STAGE 地面 y（米）;未开启 = null（契约 A virtualFloorYStage 数据源）。 */
    internal var virtualFloorStageY: Float? = null
        private set

    /**
     * 开/关虚拟地面（§3.6，主线程装配/调试期）。
     *
     * @param enabled            false = 关闭并清空碰撞世界（回到未挂 sidecar
     *                           的空态，守卫恢复拒绝虚空行走）。
     * @param floorStageYMeters  STAGE 地面高（STAGE 参考系地面 y=0）；世界系
     *                           地面 = metersToWorldUnits(y) + mapping.worldFloorY
     *                           （米↔世界单位换算 s=1/k，§3.4）。
     * @param boundsStageMeters  STAGE 安全区矩形 `[minX,minZ,maxX,maxZ]`（米）；
     *                           null = 无界（Pico 常态 XR_SPACE_BOUNDS_UNAVAILABLE，
     *                           只挂地板不挂墙）。
     * @param mapping            米↔世界单位映射；关闭路径不用（可为 null）。
     */
    internal fun setVirtualFloor(
        enabled: Boolean,
        floorStageYMeters: Float = 0f,
        boundsStageMeters: FloatArray?,
        mapping: XrWorldMapping?,
    ) {
        if (!enabled) {
            virtualFloorEnabled = false
            virtualFloorStageY = null
            sceneCollision.attach(emptyList(), floorY = 0f)
            android.util.Log.i("SoulLinkRenderer", "virtual floor OFF (collision world cleared)")
            return
        }
        if (mapping == null) {
            android.util.Log.w(
                "SoulLinkRenderer",
                "virtual floor ON ignored: mapping is null (bindStereoRenderer first)",
            )
            return
        }
        val colliders = BoundsWalls.virtualFloorColliders(boundsStageMeters, mapping, floorStageYMeters)
        val floorWorldY = mapping.metersToWorldUnits(floorStageYMeters) + mapping.worldFloorY
        sceneCollision.attach(colliders, floorWorldY)
        virtualFloorEnabled = true
        virtualFloorStageY = floorStageYMeters
        // C7 接影/灯随缓存（换算地面高与面片半径;同一条装配序先于首帧）
        xrShadowMapping = mapping
        android.util.Log.i(
            "SoulLinkRenderer",
            "virtual floor ON: floorY=%.3fm(=%.3fu) bounds=%s colliders=%s".format(
                floorStageYMeters, floorWorldY,
                boundsStageMeters?.let { "[%.2f,%.2f,%.2f,%.2f]".format(it[0], it[1], it[2], it[3]) } ?: "unbounded",
                colliders.map { it.id },
            ),
        )
    }

    /** XR 渲染层用的场景与 renderer（§3.2:XR 模式不调 ModelViewer.render()，
     *  用 modelViewer.renderer 照常渲双眼）。 */
    internal val xrFilamentScene: Scene get() = modelViewer.scene
    internal val xrFilamentRenderer: com.google.android.filament.Renderer get() = modelViewer.renderer

    /** 当前资产（XrAvatarMount 落地计算用;null = 未加载）。 */
    internal val xrFilamentAsset: FilamentAsset? get() = modelViewer.asset

    /** 引擎（XrAvatarMount 落地/标定计算用）。 */
    internal fun engineForXr(): Engine = modelViewer.engine

    /** avatar 异步资源进度 [0,1]（XR 资源泵诊断;-1 = 未绑定）。 */
    internal val xrAvatarLoadProgress: Float
        get() = xrResourceLoader?.asyncGetLoadProgress() ?: -1f

    /**
     * XR 资源泵（C1 主构造的必要补丁，S0 spike 权宜）。ModelViewer 的
     * `resourceLoader.asyncUpdateLoad()` + `populateScene()` 都是 private 且
     * 只由 render() 驱动；XR 模式不调 render()，故反射取内部 ResourceLoader
     * 逐帧泵（进度 100% 后按 ResourceLoader 文档是无害空操作），renderable
     * 经公开 API popRenderables 自行收编进 scene（ModelViewer.populateScene
     * 同款循环，略去 setScreenSpaceContactShadows——那是手机端 DOF 接触阴影，
     * 路线 A 无后处理不适用）。字段按 1.68.3 源码锁定（pin 版本），C3/C8
     * 正式化时改为自有加载对（Stage 同款）即可整体删除。
     */
    private var xrResourceLoader: ResourceLoader? = null
    private var xrResourceLoaderBound = false

    private fun pumpAvatarLoadXr() {
        if (!xrResourceLoaderBound) {
            xrResourceLoaderBound = true
            xrResourceLoader = try {
                val field = ModelViewer::class.java.getDeclaredField("resourceLoader")
                field.isAccessible = true
                field.get(modelViewer) as? ResourceLoader
            } catch (t: Throwable) {
                android.util.Log.e("SoulLinkRenderer", "XR 资源泵绑定失败(模型将不可见)", t)
                null
            }
        }
        xrResourceLoader?.asyncUpdateLoad()
        val asset = modelViewer.asset ?: return
        var count: Int
        do {
            count = asset.popRenderables(sceneReadyRenderables)
            if (count > 0) {
                modelViewer.scene.addEntities(sceneReadyRenderables.take(count).toIntArray())
            }
        } while (count > 0)
        // ModelViewer.populateScene 同款:灯实体随泵收编
        modelViewer.scene.addEntities(asset.lightEntities)
    }

    /**
     * Best-effort material upgrades applied to the loaded model:
     * clear coat on eye-named materials, lower roughness on skin/hair-named
     * materials. Only parameters actually declared by the model's material
     * are touched, so unsupported models are left untouched.
     */
    private fun applyMaterialEnhancements() {
        if (!renderSettings.enhanceMaterials) return
        val asset: FilamentAsset = modelViewer.asset ?: return
        val instances = asset.getInstance()?.materialInstances ?: return
        instances.forEach { instance ->
            val name = instance.name?.lowercase() ?: return@forEach
            val material = instance.material
            when {
                EYE_NAME_HINTS.any { name.contains(it) } -> {
                    if (material.hasParameter("clearCoat")) {
                        instance.setParameter("clearCoat", 1.0f)
                        if (material.hasParameter("clearCoatRoughness")) {
                            instance.setParameter("clearCoatRoughness", 0.08f)
                        }
                    }
                }
                SKIN_NAME_HINTS.any { name.contains(it) } -> {
                    if (material.hasParameter("roughnessFactor")) {
                        instance.setParameter("roughnessFactor", 0.5f)
                    }
                }
                HAIR_NAME_HINTS.any { name.contains(it) } -> {
                    if (material.hasParameter("roughnessFactor")) {
                        instance.setParameter("roughnessFactor", 0.4f)
                    }
                }
            }
        }
    }

    // ── Skybox（360° 全景壁纸 → cubemap；docs/skybox.md）────────────────

    private var skyboxManager: SkyboxManager? = null

    /** 当前天空盒来源（全景 assets 路径或绝对文件路径；null = 纯色背景）。 */
    var skyboxSource: String? = null
        private set

    private fun setupSkybox() {
        val manager = SkyboxManager(modelViewer.engine, modelViewer.scene)
        manager.setEnvironmentLuminance(currentSkyboxEnvLuminance())
        manager.setBrightness(renderSettings.skyboxBrightness)
        skyboxManager = manager
        val path = config.skyboxPath
        val loaded = path != null && runCatching { loadSkybox(path) }.getOrDefault(false)
        if (!loaded) {
            skyboxSource = null
            manager.setColor(config.backgroundColor)
        }
    }

    /**
     * 天空盒亮度补偿基准：IBL 强度(lux) × 相机曝光。filament 天空盒着色器乘的
     * 就是这个乘积（iblLuminance，docs/skybox.md 坑 9），管理器据此反推上传增益。
     * C4 收口：曝光三元组走位姿来源（手机=主相机现读逐位一致；XR=双眼相机
     * 同款曝光常量，§3.4 曝光同步——XR 背景本就是透明 skybox，值仅保一致性）。
     */
    private fun currentSkyboxEnvLuminance(): Float {
        val exposure = FloatArray(3)
        cameraPoseSource.cameraExposure(exposure)
        return renderSettings.iblIntensity * SkyboxTexturePacker.cameraExposure(
            exposure[0], exposure[1], exposure[2],
        )
    }

    /**
     * 360° 全景壁纸（equirect，约 2:1 的 JPG/PNG/WebP）→ GPU 转 cubemap →
     * 天空盒。失败（路径不存在/解码/转换异常）保留旧背景返回 false。
     *
     * @param yawDeg 水平循环偏移（度）：正 = 原画面右侧内容转到正前方。
     */
    fun loadSkybox(assetsPath: String, yawDeg: Float = 0f): Boolean {
        val manager = skyboxManager ?: return false
        val bitmap = runCatching {
            surfaceAssets.open(assetsPath).use { input ->
                decodePanoramaBitmap(input.readBytes())
            }
        }.getOrNull() ?: return false
        if (!manager.setPanorama(bitmap, yawDeg)) return false
        skyboxSource = assetsPath
        return true
    }

    /** 同 [loadSkybox]，但读本地存储的绝对路径（运行时导入的全景）。 */
    fun loadSkyboxFromFile(path: String, yawDeg: Float = 0f): Boolean {
        val manager = skyboxManager ?: return false
        val file = java.io.File(path)
        if (!file.isFile) return false
        val bitmap = runCatching { decodePanoramaBitmap(file.readBytes()) }.getOrNull() ?: return false
        if (!manager.setPanorama(bitmap, yawDeg)) return false
        skyboxSource = path
        return true
    }

    /** 只调水平偏移（重派生自驻留位图，不重新解码；纯色模式下返回 false）。 */
    fun setSkyboxYaw(yawDeg: Float): Boolean = skyboxManager?.setYaw(yawDeg) ?: false

    /**
     * 全景亮度倍率（线性乘子，1.0 = 与原图逐像素一致）。全景激活时后台重派生
     * （约 0.7s 后下一帧生效）；纯色模式下只记参数，返回 false。
     */
    fun setSkyboxBrightness(factor: Float): Boolean = skyboxManager?.setBrightness(factor) ?: false

    /** 当前亮度倍率（渲染器未就绪时回落到设置值）。 */
    val skyboxBrightness: Float
        get() = skyboxManager?.brightness ?: renderSettings.skyboxBrightness

    /** 恢复纯色背景（config.backgroundColor）。 */
    fun clearSkybox() {
        skyboxSource = null
        skyboxManager?.setColor(config.backgroundColor)
    }

    fun setBackgroundColor(red: Float, green: Float, blue: Float) {
        skyboxSource = null
        skyboxManager?.setColor(floatArrayOf(red, green, blue, 1f))
    }

    private fun decodePanoramaBitmap(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > SkyboxManager.MAX_SOURCE_WIDTH) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    // ── Public API (for AvatarController only, internal) ─────────────────

    /**
     * Load a VRM/GLB model from assets.
     *
     * With [autoRenderMode] (fresh model switches) the render mode is decided
     * by the model's own materials — MToon materials load as MTOON, anything
     * else as PBR — overriding the pushed setting and reporting the choice via
     * [onRenderModeAutoDetected]. Without it (explicit reloads) the pushed
     * setting wins unchanged.
     *
     * @throws Exception if the model cannot be loaded.
     */
    fun loadModel(assetsPath: String, autoRenderMode: Boolean = false) {
        val assets = surfaceAssets
        assets.open(assetsPath).use { input ->
            loadModelBytes(input.readBytes(), autoRenderMode)
        }
    }

    /**
     * Load a VRM/GLB model from a file on local storage — the entry point for
     * models imported at runtime into the app data dir (filesDir/vrms). Same
     * pipeline as [loadModel]; imported models behave exactly like built-ins.
     * @throws Exception if the model cannot be loaded.
     */
    fun loadModelFromFile(path: String, autoRenderMode: Boolean = false) {
        val file = java.io.File(path)
        if (!file.isFile) throw java.io.FileNotFoundException("model file not found: $path")
        file.inputStream().use { input ->
            loadModelBytes(input.readBytes(), autoRenderMode)
        }
    }

    /**
     * Everything after the GLB bytes are in hand: morph patcher, bone culling,
     * engine teardown/rebuild, VRM 0.x root flip, expression/springbone/gaze/
     * breath/mimic binding. Shared by [loadModel] and [loadModelFromFile].
     */
    fun loadModelBytes(bytes: ByteArray, autoRenderMode: Boolean) {
        val buffer = ByteBuffer.wrap(bytes)

        // Pre-process: inject default morph weights so gltfio uploads morph target
        // normals (gltfio skips that upload when mesh.weights_count == 0, which
        // corrupts shading as soon as an expression drives a weight non-zero).
        buffer.rewind()
        val morphPatched = GlbMorphPatcher.injectMorphDefaultWeights(buffer)

        // Pre-process: cull unused bones to stay within Filament's 256 bone limit
        val loadBuffer = GlbBoneCuller.cullUnusedBones(morphPatched)
            ?: morphPatched.also { it.rewind() }

        // Pre-process: parse the VRM material extensions. The parse decides two
        // things: with [autoRenderMode], whether this fresh load switches the
        // render mode to match the model (MToon materials → MTOON, else PBR —
        // the model's own look wins over the pushed setting on every model
        // switch; manual mode changes reload with autoRenderMode=false and
        // keep the pushed mode); and — in the effective MTOON mode — which
        // primitives get duplicated as outline pass slots.
        // Runs AFTER the bone culler — the culler rewrites joint accessors
        // shared by primitives, and duplicating first would make it process
        // the shared accessors twice.
        var mtoonParse: GlbMToon.ParseResult? = null
        var finalBuffer = loadBuffer
        try {
            // readJson on a duplicate: leaves loadBuffer's position untouched
            val gltfJson = GlbMToon.readJson(loadBuffer.duplicate())
            if (autoRenderMode) {
                val detected = GlbMToon.detectRenderMode(gltfJson)
                if (detected != renderSettings.renderMode) {
                    renderSettings = renderSettings.copy(renderMode = detected)
                    onRenderModeAutoDetected?.invoke(detected)
                }
            }
            val materials = gltfJson?.let { GlbMToon.parseMaterials(it) }
            if (renderSettings.renderMode == RenderMode.MTOON && !materials.isNullOrEmpty()) {
                val json = gltfJson ?: error("GLB json unreadable for MToon patch")
                val (patched, layouts) = GlbMToon.patchGlb(
                    loadBuffer, json, materials,
                    outlinesEnabled = !xrMode || xrMtoonOutlinesEnabled,
                )
                if (layouts.isNotEmpty()) {
                    finalBuffer = patched
                    mtoonParse = GlbMToon.ParseResult(
                        isVrm0 = parseVrmMetaVersion(bytes) == "0",
                        materials = materials,
                        meshLayouts = layouts,
                    )
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("SoulLinkRenderer", "MToon GLB patch failed, falling back to PBR", e)
            mtoonParse = null
            finalBuffer = loadBuffer
        }

        clearModel()

        // Load model into Filament
        modelViewer.loadModelGlb(finalBuffer)
        checkNotNull(modelViewer.asset) { "Model has no renderable asset" }
        modelViewer.transformToUnitCube()

        // Get animation controller
        animator = modelViewer.animator

        // Default: play first animation if available
        if ((animator?.animationCount ?: 0) > 0) {
            playAnimation(0, loop = true)
        }

        // Initialize VRMA engine and bind to model
        vrmaEngine = VrmaAnimationEngine(modelViewer.engine)
        modelViewer.asset?.let { asset ->
            vrmaEngine?.bindToModel(asset, bytes)

            // VRM 0.x models face the opposite direction from VRM 1.0.
            // Apply a 180° Y rotation to the root so the character faces the camera.
            if (vrmaEngine?.getVrmMetaVersion() == "0") {
                val rootEntity = asset.root
                val tm = modelViewer.engine.transformManager
                val rootInstance = tm.getInstance(rootEntity)
                if (rootInstance != 0) {
                    val rootMat = FloatArray(16)
                    tm.getTransform(rootInstance, rootMat)
                    // 180° Y rotation matrix (cos180=-1, sin180=0):
                    //   [-1  0  0]     flips X and Z
                    //   [ 0  1  0]
                    //   [ 0  0 -1]
                    val rot180 = floatArrayOf(
                        -1f, 0f, 0f, 0f,
                         0f, 1f, 0f, 0f,
                         0f, 0f,-1f, 0f,
                         0f, 0f, 0f, 1f
                    )
                    // Multiply: newTransform = rootMat * rot180
                    val result = FloatArray(16)
                    for (row in 0..3) {
                        for (col in 0..3) {
                            var sum = 0f
                            for (k in 0..3) sum += rootMat[row + k * 4] * rot180[k + col * 4]
                            result[row + col * 4] = sum
                        }
                    }
                    tm.setTransform(rootInstance, result)
                    android.util.Log.i("SoulLinkRenderer", "Applied 180° Y rotation for VRM 0.x model")
                }
            }

            // Initialize expression (morph target / blend shape) manager
            expressionManager = VrmExpressionManager(modelViewer.engine).also { exprMgr ->
                exprMgr.parseFromGlb(bytes)
                exprMgr.bindToAsset(asset, bytes)
            }

            // Initialize spring bone physics manager
            if (config.enableSpringBone) {
                springBoneManager = VrmSpringBoneManager(modelViewer.engine).also { mgr ->
                    mgr.parseFromGlb(bytes)
                    mgr.bindToAsset(asset, bytes)
                }
            }

            // Resolve the humanoid hips bone for hips-drag (mouse.html semantics)
            isVrm0 = parseVrmMetaVersion(bytes) == "0"
            hipsEntity = resolveHipsEntity(asset, bytes)
            // 换模型丢弃上一个角色的拖拽位移，基线重新捕获
            hipsDragOffset.fill(0f)
            hipsDragState = HipsDragOffsetSolver.initial()

            // Resolve the bones the camera-shot driver frames against
            // (chest falls back spine → upperChest is tried first).
            headEntity = resolveHumanoidEntity(asset, bytes, "head")
            chestEntity = resolveHumanoidEntity(asset, bytes, "upperChest", "chest", "spine")
            spineEntity = resolveHumanoidEntity(asset, bytes, "spine")
            neckEntity = resolveHumanoidEntity(asset, bytes, "neck")

            // 配饰管理器（P1.5 单人桥接）：与团播同构——一次解析全语义表供挂点
            // 查询（HumanoidBoneResolver 与 AvatarRuntime 共用），管理器随骨架
            // 重建；spec 解析器/碰撞缝经回调注入，跨模型保留。
            boneSemantics = com.neethu.corelib.stage.internal.HumanoidBoneResolver
                .resolveAll(asset, bytes)
            ensureAccessoryLoaders()
            accessoryManager = AccessoryManager(
                host = accessoryHost,
                ownerTag = "single",
                resolveBone = { semantic -> boneSemantics[semantic.lowercase()] ?: 0 },
                resolveSpec = { accId -> accessorySpecResolver?.invoke(accId) },
                springCollider = { spec, boneEntity, register ->
                    val mgr = springBoneManager
                    if (mgr != null && boneEntity != 0) {
                        if (register) {
                            mgr.addExternalCollider(boneEntity, spec.position, spec.springColliderRadius)
                        } else {
                            mgr.removeExternalCollider(boneEntity)
                        }
                    }
                },
            ).also { mgr ->
                mgr.onChange = { onAccessoriesUpdated?.invoke(mgr.accessories.value) }
            }
            onAccessoriesUpdated?.invoke(emptyList())

            // Gaze overlay engine — bound after the VRM 0.x root flip so the
            // captured rest orientation already faces the camera (+Z).
            lookAtEngine = VrmLookAtEngine(modelViewer.engine).also { gaze ->
                gaze.bind(
                    headEntity,
                    resolveHumanoidEntity(asset, bytes, "neck"),
                    resolveHumanoidEntity(asset, bytes, "leftEye"),
                    resolveHumanoidEntity(asset, bytes, "rightEye"),
                )
            }

            // Breath overlay engine — spine/shoulder chain on the same
            // strip-then-overlay paradigm, bound after the VRM 0.x root
            // flip like the gaze engine (world-axis offsets assume the
            // model faces +Z).
            breathEngine = VrmBreathEngine(modelViewer.engine).also { breath ->
                breath.bind(
                    resolveHumanoidEntity(asset, bytes, "spine"),
                    resolveHumanoidEntity(asset, bytes, "chest"),
                    resolveHumanoidEntity(asset, bytes, "upperChest"),
                    resolveHumanoidEntity(asset, bytes, "leftShoulder"),
                    resolveHumanoidEntity(asset, bytes, "rightShoulder"),
                )
                breath.setEnabled(breathEnabled)
                breath.setSpeaking(breathSpeaking)
                breath.setAmplitudeScale(breathAmplitudeScale)
                if (breathRateBpm > 0) breath.setRateHz(breathRateBpm / 60f)
            }

            // Mimic overlay engine（「模仿我」）——P1 头/颈+双臂 + P2 躯干三段
            // 与双锁骨的绝对方向驱动，与视线引擎一样在 VRM 0.x root 翻转之后
            // 绑定（faceLocalDir 假设模型面向 +Z）。缺骨优雅降级：缺头=头部
            // 不驱，缺手骨=小臂不驱，缺脊柱段=该段不参与分摊。
            mimicEngine = VrmPoseMimicEngine(modelViewer.engine).also { mimic ->
                mimic.bind(
                    neckEntity,
                    headEntity,
                    resolveHumanoidEntity(asset, bytes, "leftUpperArm"),
                    resolveHumanoidEntity(asset, bytes, "leftLowerArm"),
                    resolveHumanoidEntity(asset, bytes, "leftHand"),
                    resolveHumanoidEntity(asset, bytes, "rightUpperArm"),
                    resolveHumanoidEntity(asset, bytes, "rightLowerArm"),
                    resolveHumanoidEntity(asset, bytes, "rightHand"),
                    resolveHumanoidEntity(asset, bytes, "spine"),
                    resolveHumanoidEntity(asset, bytes, "chest"),
                    resolveHumanoidEntity(asset, bytes, "upperChest"),
                    resolveHumanoidEntity(asset, bytes, "leftShoulder"),
                    resolveHumanoidEntity(asset, bytes, "rightShoulder"),
                )
            }

            // A pending shot re-frames the freshly loaded character to the
            // same framing (shot survives model switches until cancelled).
            // 上一具模型的 Solver 注入位姿（旧 span/朝向）一并作废——新模型
            // 先回落世界角，下一次解算按新骨骼重解。
            injectedShotPose = null
            activeShot?.let { shot ->
                shotSteering = true
                shotDeadlineNanos = System.nanoTime() + SHOT_TIMEOUT_NANOS
                android.util.Log.i("SoulLinkRenderer", "Re-framing camera shot: $shot")
            }
        }

        // Load IBL: explicit asset path > built-in default > IBL_NONE disables
        // (AvatarConfig() 零资产开箱即得环境光，见 AvatarConfig.BUILT_IN_IBL)
        when (config.iblPath) {
            AvatarConfig.IBL_NONE -> Unit
            null -> loadEnvironment(AvatarConfig.BUILT_IN_IBL)
            else -> loadEnvironment(config.iblPath)
        }

        applyMaterialEnhancements()
        // 蒙皮/morph 顶点会离开 gltfio 的绑定姿态静态 culling 盒（眼球丢失
        // 根因，见 [avatarCullingEnabled] 注释）——按当前开关重新应用
        applyAvatarCulling()

        // MToon material swap — must run after the gltfio renderables exist.
        // The applier parses textures/materials from the ORIGINAL GLB bytes
        // (identical material JSON; the patched buffer only adds primitives).
        val parse = mtoonParse
        if (parse != null) {
            val factory = mtoonFactory ?: MToonMaterialFactory.create(modelViewer.engine)
                ?.also { mtoonFactory = it }
            if (factory != null) {
                val applier = MToonApplier(modelViewer.engine, modelViewer.asset!!, bytes, parse, factory)
                applier.apply()
                mtoonApplier = applier
                mtoonActive = true
                applyMToonKeyLight()
                // The applyViewSettings inside loadEnvironment ran while
                // mtoonActive was still false, so the MToon LINEAR tone mapping
                // (mtoonActive drives it, see applyViewSettings) was not yet in
                // effect — re-apply now that the swap actually happened.
                applyViewSettings()
            }
        }
    }

    /** Detects the VRM meta version ("0" or "1") from GLB bytes. */
    private fun parseVrmMetaVersion(glbBytes: ByteArray): String {
        return try {
            val json = parseGlbJson(glbBytes) ?: return "1"
            val ext = json.getAsJsonObject("extensions") ?: return "1"
            if (ext.has("VRMC_vrm")) "1" else if (ext.has("VRM")) "0" else "1"
        } catch (e: Exception) {
            "1"
        }
    }

    /**
     * Resolves a humanoid bone node entity by its VRM semantic name(s), trying
     * each in order (VRM 1.0: `VRMC_vrm.humanoid.humanBones.<name>.node`;
     * VRM 0.x: `VRM.humanoid.humanBones[]` with `bone == <name>`).
     * Returns 0 when none of [semantics] resolve.
     */
    private fun resolveHumanoidEntity(asset: FilamentAsset, glbBytes: ByteArray, vararg semantics: String): Int {
        return try {
            val json = parseGlbJson(glbBytes) ?: return 0
            val ext = json.getAsJsonObject("extensions") ?: return 0
            val nodes = json.getAsJsonArray("nodes")

            for (semantic in semantics) {
                var nodeIndex = -1

                // VRM 1.0
                ext.getAsJsonObject("VRMC_vrm")?.getAsJsonObject("humanoid")
                    ?.getAsJsonObject("humanBones")?.getAsJsonObject(semantic)
                    ?.get("node")?.asInt?.let { nodeIndex = it }

                // VRM 0.x
                if (nodeIndex < 0) {
                    ext.getAsJsonObject("VRM")?.getAsJsonObject("humanoid")
                        ?.getAsJsonArray("humanBones")?.forEach { el ->
                            val obj = el.asJsonObject
                            if (obj.get("bone")?.asString == semantic) {
                                nodeIndex = obj.get("node")?.asInt ?: -1
                            }
                        }
                }
                if (nodeIndex < 0 || nodes == null) continue

                val nodeName = nodes[nodeIndex].asJsonObject.get("name")?.asString ?: continue
                asset.getFirstEntityByName(nodeName)?.let { return it }
            }
            0
        } catch (e: Exception) {
            android.util.Log.w("SoulLinkRenderer", "Failed to resolve humanoid entity", e)
            0
        }
    }

    /** Resolves the humanoid hips node entity for hips-drag (three-vrm mouse.html semantics). */
    private fun resolveHipsEntity(asset: FilamentAsset, glbBytes: ByteArray): Int {
        return resolveHumanoidEntity(asset, glbBytes, "hips")
    }

    private fun parseGlbJson(glbBytes: ByteArray): JsonObject? {
        val buf = ByteBuffer.wrap(glbBytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.remaining() < 12) return null
        buf.int; buf.int; buf.int // magic, version, length
        if (buf.remaining() < 8) return null
        val chunkLen = buf.int
        val chunkType = buf.int
        if (chunkType != 0x4E4F534A) return null
        val jsonBytes = ByteArray(chunkLen)
        buf.get(jsonBytes)
        return Gson().fromJson(String(jsonBytes, Charsets.UTF_8), JsonObject::class.java)
    }

    fun loadEnvironment(iblPath: String) {
        try {
            val assets = surfaceAssets
            assets.open(iblPath).use { input ->
                val bytes = input.readBytes()
                val buffer = ByteBuffer.wrap(bytes)
                val engine = modelViewer.engine

                val iblBundle = KTX1Loader.createIndirectLight(engine, buffer)
                val ibl = iblBundle.indirectLight
                if (ibl != null) {
                    modelViewer.scene.indirectLight = ibl
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("SoulLinkRenderer", "Failed to load IBL from $iblPath", e)
        }
        applyIblSettings()
        applyViewSettings()
    }

    /**
     * Play animation at [index].
     */
    fun playAnimation(index: Int, loop: Boolean = true) {
        currentAnimationIndex = index
        isAnimationLooping = loop
        startTime = System.nanoTime()
        pendingSpringReset = true
    }

    /**
     * Stop all animations.
     */
    fun stopAnimation() {
        currentAnimationIndex = -1
    }

    // ── Expression (Blend Shape / Morph Target) API ──────────────────────

    /**
     * Set expression weight.
     * @param name Expression name (e.g. "happy", "sad", "blink")
     * @param weight Weight value 0.0–1.0
     */
    fun setExpression(name: String, weight: Float) {
        expressionManager?.setExpression(name, weight)
    }

    /**
     * Clear all active expressions (return to neutral face).
     */
    fun clearAllExpressions() {
        expressionManager?.clearAllExpressions()
    }

    /**
     * Get list of available expression names from the loaded model.
     */
    fun getAvailableExpressions(): List<String> {
        return expressionManager?.getAvailableExpressions() ?: emptyList()
    }

    /**
     * Set the duration for expression transitions.
     * @param durationMs Transition duration in milliseconds. Use 0 for instant.
     */
    fun setExpressionTransitionDuration(durationMs: Long) {
        expressionManager?.setTransitionDuration(durationMs)
    }

    // ── Gaze (Look-At) API ───────────────────────────────────────────────

    /**
     * Track a world-space gaze target (typically the camera eye — where the
     * user's face is). The gaze overlay adds clamped, smoothed head/neck
     * rotation and snappy eye-bone rotation toward the target on top of
     * whatever animation is playing.
     */
    fun setLookAtTarget(x: Float, y: Float, z: Float) {
        lookAtEngine?.setTarget(x, y, z)
    }

    /** Stop tracking; the driven bones return to their rest locals. */
    fun clearLookAtTarget() {
        lookAtEngine?.clearTarget()
    }

    /** Last-frame gaze state for diagnostics. */
    fun lookAtInfo(): LookAtInfo? = lookAtEngine?.info()

    // ── Mimic API（「模仿我」）────────────────────────────────────────────

    /**
     * Feed one frame of mimic pose targets (avatar-world unit directions,
     * mirror semantics already baked in by the app lane). Thread-safe atomic
     * handoff — the render thread consumes the latest frame. `null` starts the
     * ease-back to the animated pose; a frame older than
     * [VrmPoseMimicEngine.HOLD_MS] triggers the same restore automatically.
     */
    fun setMimicPose(pose: MimicPose?) {
        mimicEngine?.setPose(pose)
    }

    /** Last-frame mimic state for diagnostics (`ai_cmd mimic_status`). */
    fun mimicInfo(): MimicInfo? = mimicEngine?.info()

    // ── Breath API ───────────────────────────────────────────────────────

    /**
     * Toggle the procedural breath overlay (chest/shoulder motion on top of
     * whatever animation plays). Default on; the setting survives model
     * switches.
     */
    fun setBreathEnabled(enabled: Boolean) {
        breathEnabled = enabled
        breathEngine?.setEnabled(enabled)
    }

    /**
     * Mark the avatar as speaking — breath turns shallower and faster while
     * talking (one-shot flags, no per-frame calls needed; the amplitude eases
     * over ~0.5 s). The session's FaceDriver feeds this automatically on
     * playback start/end.
     */
    fun setBreathSpeaking(speaking: Boolean) {
        breathSpeaking = speaking
        breathEngine?.setSpeaking(speaking)
    }

    /** 呼吸幅度倍率（0~3，1 = 设计幅度）；跨模型重载保留。 */
    fun setBreathAmplitudeScale(scale: Float) {
        breathAmplitudeScale = scale
        breathEngine?.setAmplitudeScale(scale)
    }

    /** 呼吸频率（次/分）；≤0 = 引擎默认；跨模型重载保留。 */
    fun setBreathRateBpm(bpm: Float) {
        breathRateBpm = bpm
        breathEngine?.setRateHz(bpm / 60f)
    }

    /** Last-frame breath state for diagnostics. */
    fun breathInfo(): BreathInfo? = breathEngine?.info()

    /**
     * @return the number of animations in the current model, or 0 if no model is loaded.
     */
    fun getAnimationCount(): Int = animator?.animationCount ?: 0

    // ── VRMA Animation API ───────────────────────────────────────────────

    /**
     * Load a VRMA animation from assets.
     * @param assetsPath Path to the .vrma file in assets.
     * @return true if loaded successfully.
     */
    fun loadVrmaAnimation(assetsPath: String): Boolean {
        return try {
            val assets = surfaceAssets
            assets.open(assetsPath).use { input ->
                val bytes = input.readBytes()
                parseVrmaBytes(bytes, assetsPath)
            }
        } catch (e: Exception) {
            android.util.Log.e("SoulLinkRenderer", "Failed to load VRMA: $assetsPath", e)
            false
        }
    }

    /**
     * Load a VRMA animation from a file on local storage (e.g. the app's
     * external files dir), so large animation libraries don't have to ship
     * inside the APK.
     * @param path Absolute path to the .vrma file on the filesystem.
     * @return true if loaded successfully.
     */
    fun loadVrmaAnimationFromFile(path: String): Boolean {
        return try {
            val file = java.io.File(path)
            if (!file.isFile) {
                android.util.Log.e("SoulLinkRenderer", "VRMA file not found: $path")
                false
            } else {
                file.inputStream().use { input ->
                    parseVrmaBytes(input.readBytes(), path)
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("SoulLinkRenderer", "Failed to load VRMA file: $path", e)
            false
        }
    }

    fun loadVrmaAnimationBytes(animationId: String, bytes: ByteArray): Boolean =
        vrmaEngine != null && parseVrmaBytes(bytes, animationId)

    fun setVrmaIdleAnimationBytes(animationId: String, bytes: ByteArray): Boolean =
        vrmaEngine != null && (idleSource == animationId || parseVrmaIdleBytes(bytes, animationId))

    fun clearModel() {
        // Clear old physics and animation state before loading the new model.
        // This prevents the Choreographer from trying to access destroyed entities
        // if the ensuing initialization crashes or throws an exception.
        stopAnimation()
        stopVrmaAnimation()
        vrmaEngine = null
        idleSource = null
        currentVrmaPath = null
        prevOneShotActive = false
        expressionManager = null
        lookAtEngine = null
        breathEngine = null
        mimicEngine = null
        springBoneManager = null
        animator = null
        activeGait = null
        locomotionEngine.stopWalk()
        hipsEntity = 0
        headEntity = 0
        neckEntity = 0
        chestEntity = 0
        spineEntity = 0
        contactPose.reset()

        // 配饰先于旧资产销毁：配饰 re-parent 在骨骼层级内，旧骨骼实体随
        // destroyModel 失效（对齐 AvatarRuntime 的换装顺序）。
        accessoryManager?.destroyAll()
        accessoryManager = null
        boneSemantics = emptyMap()
        onAccessoriesUpdated?.invoke(emptyList())

        // Free the outgoing model BEFORE the MToon applier: filament refuses
        // Engine.destroyMaterialInstance while any live renderable still holds
        // the instance (PreconditionPanic "still in use by Renderable"), and
        // the MToon instances live on the outgoing asset's renderables.
        // loadModelGlb destroys the old asset only inside itself — one step
        // too late (SIGABRT on every MToon→MToon model switch, 2026-10-09).
        modelViewer.destroyModel()
        mtoonApplier?.destroy()
        mtoonApplier = null
        mtoonActive = false
    }

    private fun parseVrmaBytes(bytes: ByteArray, source: String): Boolean {
        val animation = vrmaParser.parse(ByteBuffer.wrap(bytes))
        return if (animation != null) {
            vrmaEngine?.setAnimation(animation)
            // 记录当前剪辑路径（VrmaStarted/Finished 载荷；idle 走独立解析入口）
            currentVrmaPath = source
            android.util.Log.i("SoulLinkRenderer",
                "Loaded VRMA: ${animation.duration}s, ${animation.humanoidTracks.size} bone tracks")
            true
        } else {
            android.util.Log.e("SoulLinkRenderer", "Failed to parse VRMA: $source")
            false
        }
    }

    /**
     * Set the looping idle animation from assets — what the model returns to
     * after a one-shot VRMA (LLM gesture) or a manual stop. Without an idle
     * the model falls back to its rest pose. Does not interrupt playback.
     */
    fun setVrmaIdleAnimation(assetsPath: String): Boolean {
        if (idleSource == assetsPath) return true
        return try {
            val assets = surfaceAssets
            assets.open(assetsPath).use { input ->
                parseVrmaIdleBytes(input.readBytes(), assetsPath)
            }
        } catch (e: Exception) {
            android.util.Log.e("SoulLinkRenderer", "Failed to load idle VRMA: $assetsPath", e)
            false
        }
    }

    /** Same as [setVrmaIdleAnimation] but from an absolute file path. */
    fun setVrmaIdleAnimationFromFile(path: String): Boolean {
        if (idleSource == path) return true
        return try {
            val file = java.io.File(path)
            if (!file.isFile) {
                android.util.Log.e("SoulLinkRenderer", "Idle VRMA file not found: $path")
                false
            } else {
                file.inputStream().use { input ->
                    parseVrmaIdleBytes(input.readBytes(), path)
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("SoulLinkRenderer", "Failed to load idle VRMA file: $path", e)
            false
        }
    }

    /** Drop the idle; one-shots and stops return to the rest pose again. */
    fun clearVrmaIdleAnimation() {
        idleSource = null
        vrmaEngine?.setIdleAnimation(null)
    }

    private fun parseVrmaIdleBytes(bytes: ByteArray, source: String): Boolean {
        val animation = vrmaParser.parse(ByteBuffer.wrap(bytes))
        return if (animation != null) {
            vrmaEngine?.setIdleAnimation(animation)
            idleSource = source
            android.util.Log.i("SoulLinkRenderer",
                "Loaded idle VRMA: ${animation.duration}s, ${animation.humanoidTracks.size} bone tracks")
            true
        } else {
            android.util.Log.e("SoulLinkRenderer", "Failed to parse idle VRMA: $source")
            false
        }
    }

    /**
     * Start playing the loaded VRMA animation.
     * Stops any built-in animation that's playing. [speed] scales the clip
     * clock (walk locomotion passes groundSpeed/baseSpeed so footsteps match
     * the actual travel); the default keeps gesture behavior unchanged.
     *
     * P2 走动中手势 overlay（边走边比划，§5.3）：走动中收到 one-shot 手势
     * （[loop]=false 且无显式掩码）时自动以「上半身 mask + 淡入」叠加在步态
     * 上——腿继续走，上半身比划，播完引擎自动淡出回纯步态。[allowWalkOverlay]
     * =false 退出该判定（走动内部分播走 [playVrmaAnimationInternal]）。
     */
    fun playVrmaAnimation(
        loop: Boolean = true,
        speed: Float = 1f,
        fadeSeconds: Float = 0f,
        boneMask: Set<String>? = null,
        allowWalkOverlay: Boolean = true,
    ) {
        // Stop built-in animation
        currentAnimationIndex = -1
        // Start VRMA
        vrmaStartTime = System.nanoTime()
        val overlayGesture = allowWalkOverlay && !loop && boneMask == null &&
            gestureOverlayEnabled &&
            locomotionEngine.snapshot().phase != com.neethu.corelib.WalkPhase.IDLE
        val mask = if (overlayGesture) VrmaAnimationEngine.UPPER_BODY_BONES else boneMask
        val fade = if (overlayGesture && fadeSeconds <= 0f) 0.2f else fadeSeconds
        if (overlayGesture) {
            android.util.Log.i("SoulLinkRenderer", "gesture overlay while walking (upper-body mask, fade=$fade s)")
        }
        vrmaEngine?.play(loop, speed, fade, mask, null)
        pendingSpringReset = true
        notifyVrmaStarted()
    }

    /**
     * VrmaStarted 统一发射点（公开播放入口与走动内部播放共用，对齐团播
     * AvatarRuntime）：引擎确有剪辑在播才发；先同步喂配饰状态机（动画联动
     * 同帧出道具）。
     */
    private fun notifyVrmaStarted() {
        if (vrmaEngine?.isActive() != true) return
        val path = currentVrmaPath ?: return
        accessoryManager?.onVrmaStarted(path)
    }

    /**
     * Stop the VRMA animation. With an idle configured the engine resumes the
     * idle loop, so restart the playback clock for a clean phase.
     * P2：[fadeSeconds] > 0 时淡入淡出（步态淡回 idle / 手势 overlay 淡出）。
     */
    fun stopVrmaAnimation(fadeSeconds: Float = 0f) {
        vrmaEngine?.stop(fadeSeconds)
        vrmaStartTime = System.nanoTime()
        pendingSpringReset = true
    }

    /**
     * Duration of the currently loaded VRMA animation in seconds
     * (0 when none is loaded).
     */
    fun getVrmaDuration(): Float = vrmaEngine?.getDuration() ?: 0f

    // ── Scene (Environment/Background) API ────────────────────────────────

    /**
     * Load a GLB scene (environment/background) from assets.
     * The scene is rendered alongside the current model in the same Filament scene.
     *
     * [placement] composes a one-time rigid alignment (Y rotation + offset,
     * calibrated once via the `scene_offset`/`scene_rot` ai_cmd probes and
     * persisted as `assets/scene/<scene>.meta.json`) on top of the scene's own
     * root transform, and carries the walkable bounds used by locomotion.
     * `null` keeps the previous behavior (scene loaded as-is).
     *
     * [colliders] is the parsed `<场景>.colliders.json` sidecar（防穿模 P0，
     * §4.2；app 侧 SceneMetaParser.parseSceneColliders 读取+解析后传入，与
     * meta.json 同款读法）——`null` = 缺 sidecar/坏文件，碰撞禁用（空世界，
     * 位移原样通过）。数值是世界系（已含 placement）。
     *
     * @param assetsPath Path to the .glb scene file in assets.
     */
    fun loadScene(
        assetsPath: String,
        placement: ScenePlacement? = null,
        colliders: SceneCollidersSpec? = null,
    ) {
        // Remove any existing scene first
        removeScene()
        scenePlacement = placement
        sceneBaseMatrix = null

        val engine = modelViewer.engine

        // Create dedicated loaders for scene if needed
        if (sceneAssetLoader == null) {
            val materialProvider = UbershaderProvider(engine)
            sceneAssetLoader = AssetLoader(engine, materialProvider, EntityManager.get())
        }
        if (sceneResourceLoader == null) {
            sceneResourceLoader = ResourceLoader(engine, true)
        }

        try {
            val assets = surfaceAssets
            assets.open(assetsPath).use { input ->
                val bytes = input.readBytes()
                val buffer = ByteBuffer.wrap(bytes)

                val asset = sceneAssetLoader?.createAsset(buffer)
                if (asset != null) {
                    sceneResourceLoader?.asyncBeginLoad(asset)
                    asset.releaseSourceData()
                    sceneAsset = asset
                    // 防遮挡候选：优先剖切 sidecar（<场景>.cutaway.json 声明组），
                    // 缺失回退节点名前缀发现（墙体/玻璃/天花板/背景）
                    val cutaway = runCatching {
                        surfaceAssets.open(
                            assetsPath.substringBeforeLast('.') + ".cutaway.json",
                        ).use { it.readBytes().toString(Charsets.UTF_8) }
                    }.getOrNull()
                    sceneOcclusion.attach(asset, cutaway)
                    // 防穿模碰撞体（坑 3 前置）：app 解析好的 sidecar 挂进碰撞
                    // 世界；null = 缺文件/坏文件 → 禁用（碰撞世界保持 removeScene
                    // 清空后的空态，resolve 恒等）。
                    if (colliders != null) {
                        sceneCollision.attach(
                            colliders.colliders.map { it.toSceneCollider() },
                            colliders.floorY,
                            colliders.stepHeightM,
                        )
                    }
                    applyScenePlacement()
                    android.util.Log.i("SoulLinkRenderer",
                        "Scene loaded: $assetsPath (${asset.entities.size} entities)" +
                            ", occluders=${sceneOcclusion.occluderCount}" +
                            ", colliders=${sceneCollision.colliderCount}" +
                            (placement?.let { ", placement(yaw=${it.yawDeg}, off=${it.offsetX}/${it.offsetY}/${it.offsetZ})" } ?: "")
                    )
                } else {
                    android.util.Log.e("SoulLinkRenderer", "Failed to create scene asset: $assetsPath")
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("SoulLinkRenderer", "Failed to load scene: $assetsPath", e)
        }
    }

    /** Live-adjust the scene placement (calibration probes); re-applies from base. */
    fun setScenePlacement(placement: ScenePlacement?) {
        scenePlacement = placement
        applyScenePlacement()
    }

    fun getScenePlacement(): ScenePlacement? = scenePlacement

    /**
     * Compose the placement onto the captured scene-root base matrix:
     * `world = T(offset) · Ry(yaw) · base`. The base matrix is snapshotted
     * once per load (identity for plain GLBs, or the glTF scene transform) so
     * repeated adjustments never accumulate.
     */
    private fun applyScenePlacement() {
        val asset = sceneAsset ?: return
        val tm = modelViewer.engine.transformManager
        val instance = tm.getInstance(asset.root)
        if (instance == 0) return
        if (sceneBaseMatrix == null) {
            val base = FloatArray(16)
            tm.getTransform(instance, base)
            sceneBaseMatrix = base
        }
        val mat = sceneBaseMatrix!!.clone()
        scenePlacement?.let { p ->
            if (p.yawDeg != 0f) {
                val yaw = toRadians(p.yawDeg)
                val c = cos(yaw)
                val s = sin(yaw)
                for (col in 0..2) {
                    val i = col * 4
                    val x = mat[i]
                    val z = mat[i + 2]
                    mat[i] = c * x + s * z
                    mat[i + 2] = -s * x + c * z
                }
            }
            mat[12] += p.offsetX
            mat[13] += p.offsetY
            mat[14] += p.offsetZ
        }
        tm.setTransform(instance, mat)
        // 场景根动了 → 遮挡候选的世界 AABB 缓存全部失效
        sceneOcclusion.invalidateWorldAabbs()
        // 碰撞派生缓存同步失效（照 occlusion 模式，T1 世界层头注）。⚠collider
        // 数值是世界系标定数据、不随 placement 重投影——运行时 scene_offset/
        // scene_rot 重标定 placement 后，colliders.json 要按新对位重标。
        sceneCollision.invalidate()
    }

    /**
     * Remove the currently loaded scene from the Filament scene.
     */
    fun removeScene() {
        sceneAsset?.let { asset ->
            // 先还原仍被隐藏的墙（layerMask/阴影），再摘实体销毁资产
            sceneOcclusion.detach()
            // 旧房间的碰撞体不许泄漏进下一个场景（换场景 = 摘干净等新 sidecar）
            sceneCollision.attach(emptyList(), floorY = 0f)
            sceneResourceLoader?.asyncCancelLoad()
            sceneResourceLoader?.evictResourceData()
            modelViewer.scene.removeEntities(asset.entities)
            sceneAssetLoader?.destroyAsset(asset)
            android.util.Log.i("SoulLinkRenderer", "Scene removed")
        }
        sceneAsset = null
        sceneBaseMatrix = null
    }

    /**
     * Progressively add scene entity renderables to the Filament scene
     * as their textures/resources become ready.
     */
    private fun populateSceneEntities() {
        sceneResourceLoader?.asyncUpdateLoad()
        sceneAsset?.let { asset ->
            var count: Int
            do {
                count = asset.popRenderables(sceneReadyRenderables)
                if (count > 0) {
                    modelViewer.scene.addEntities(sceneReadyRenderables.take(count).toIntArray())
                }
            } while (count > 0)
        }
    }

    // ── Lifecycle ────────────────────────────────────────────────────────

    private var isRendering = false

    private fun startRendering() {
        isRendering = true
        // §3.2:XR 模式不自投递 Choreographer——由 XR 帧驱动 tick()（XrAvatarMount.tick），
        // 免得一帧算两遍；手机路径不变。
        if (!xrMode) {
            Choreographer.getInstance().postFrameCallback(choreoCallback)
        }
    }

    private fun stopRendering() {
        isRendering = false
        Choreographer.getInstance().removeFrameCallback(choreoCallback)
    }

    override fun onResume(owner: LifecycleOwner) {
        startRendering()
    }

    override fun onPause(owner: LifecycleOwner) {
        stopRendering()
    }

    /**
     * onDestroy 的护栏（幂等 + 视图已拆除即跳过）。销毁会从两条路径各到一次：
     * lifecycle ON_DESTROY 先清一遍；随后 SurfaceView 从窗口拆除触发
     * filament-utils ModelViewer 的内建 detach listener（addDetachListener，
     * 1.68.3 ModelViewer.kt:392）执行全套销毁并 engine.destroy()；最后
     * AvatarView 的 onRelease 还会再调一次 [onDestroy]——此时引擎已
     * shutdown，destroyModel → ResourceLoader asyncCancelLoad → flushAndWait
     * 直接 SIGABRT（gltfio 1.68.3 ResourceLoader.cpp:488，真机实证）。
     * PreconditionPanic 是 native abort，Java 层捕获不了，只能保证不再进去：
     * - destroyed：本次 renderer 已清理过，重复调用直接跳过；
     * - !renderSurface.isAlive（C3，手机端=SurfaceView.isAttachedToWindow）：
     *   view 已拆 ⇒ ModelViewer 内建 listener 必已把引擎销毁（两路径谁先谁后
     *   都成立），同样不能碰任何引擎调用。
     */
    private var destroyed = false

    override fun onDestroy(owner: LifecycleOwner) {
        if (destroyed || !renderSurface.isAlive) return
        destroyed = true
        teardownRenderingState()
    }

    /**
     * XR 模式销毁（XrAvatarMount.destroy 调用）：XR 的 SurfaceView 是未挂窗的
     * assets 载体（C1 主构造无 detach listener、无人替我们 engine.destroy），
     * [onDestroy] 的 isAttachedToWindow 护栏在此不适用。幂等；只清 Filament
     * 侧资产，**engine 归 XR 宿主销毁**（§10 #9:停 XR 循环 → 本方法 → 宿主
     * engine.destroy() → xrDestroySwapchain）。
     */
    internal fun destroyForXr() {
        if (destroyed) return
        destroyed = true
        teardownRenderingState()
    }

    private fun teardownRenderingState() {
        stopRendering()
        shotSteering = false
        activeShot = null
        injectedShotPose = null
        followYawPitch = null
        followDistanceMeters = null
        onManualCameraGrab = null
        // 配饰先走（renderable 持材质实例 + 挂在骨骼层级内，先于模型销毁）
        accessoryManager?.destroyAll()
        accessoryManager = null
        // 特效批渲染：摘 renderable → 毁 VB/IB → 毁材质实例 → 毁材质/纹理
        // （坑 13 顺序；引擎随 ModelViewer detach listener shutdown 前必须跑完）
        vfxManager?.destroy()
        vfxManager = null
        // C7 接影地面：摘实体 → 毁 VB/IB → 毁 MI → 毁材质（同款顺序；手机端
        // 恒 null = no-op）。灯随偏移一并复位（下次会话重新锚定）。
        xrShadowGround?.destroy()
        xrShadowGround = null
        xrLightRigOffset = null
        xrShadowMapping = null
        // 天空盒（skybox/cubemap/位图/转换器；同样要求引擎在位）
        skyboxManager?.destroy()
        skyboxManager = null
        skyboxSource = null
        onEffectsUpdated?.invoke(emptyList())
        // Same in-use precondition as in loadModelBytes: the avatar's
        // renderables still hold the MToon material instances, so the model
        // must go first or destroyMaterialInstance aborts.
        modelViewer.destroyModel()
        mtoonApplier?.destroy()
        mtoonApplier = null
        mtoonFactory?.destroy()
        mtoonFactory = null
        mtoonActive = false
        removeScene()
        sceneResourceLoader?.destroy()
        sceneResourceLoader = null
        sceneAssetLoader?.destroy()
        sceneAssetLoader = null
        accessoryResourceLoader?.destroy()
        accessoryResourceLoader = null
        accessoryAssetLoader?.destroy()
        accessoryAssetLoader = null
        accessoryMaterialProvider = null
        springBoneManager = null

        val engine = modelViewer.engine
        listOf(keyLightEntity, fillLightEntity, rimLightEntity)
            .filter { it != 0 }
            .forEach { entity ->
                modelViewer.scene.remove(entity)
                engine.destroyEntity(entity)
            }
        keyLightEntity = 0
        fillLightEntity = 0
        rimLightEntity = 0
        keyShadowSignature = null
        colorGrading?.let { engine.destroyColorGrading(it) }
        colorGrading = null
        appliedToneMapping = null
        if (xrMode) {
            destroyModelViewerInternalsForXr()
        }
    }

    /**
     * XR 模式 ModelViewer 内部资产的兜底销毁(docs/xr-openxr-feasibility.md
     * §10 #9「无视图的 ModelViewer 没有 detach 监听兜底」)。手机端这些对象由
     * SurfaceView detach listener 销毁(上游 1.68.3 ModelViewer.kt:361-395);
     * XR 模式走 (engine, uiHelper) 主构造**不绑视图**(无 detach listener),
     * 不在此销毁则每次 XR 会话进出(Activity onDestroy→重建)泄漏一批 gltfio
     * native 对象——ResourceLoader/AssetLoader/MaterialProvider 均无 finalize,
     * destroy() 是释放 native peer 的唯一途径——以及 renderer/view/scene/
     * camera/light。销毁序镜像上游 detach listener(gltfio loader 对为 private
     * 字段,反射取,与 xrResourceLoader 泵同款权宜;字段名按 pin 的 1.68.3 源码
     * 锁定)。**不含 engine.destroy()**——引擎归 XR 宿主(§10 #9:停 XR 循环 →
     * XrStereoRenderer.destroy → 本方法 → 宿主 engine.destroy() →
     * xrDestroySwapchain)。
     */
    private fun destroyModelViewerInternalsForXr() {
        val mv = modelViewer
        mv.indirectLightCubemap?.let { mv.engine.destroyTexture(it) }
        mv.indirectLightCubemap = null
        mv.skyboxCubemap?.let { mv.engine.destroyTexture(it) }
        mv.skyboxCubemap = null
        try {
            val mvClass = ModelViewer::class.java
            val assetLoaderField = mvClass.getDeclaredField("assetLoader")
            assetLoaderField.isAccessible = true
            val providerField = mvClass.getDeclaredField("materialProvider")
            providerField.isAccessible = true
            val resourceLoaderField = mvClass.getDeclaredField("resourceLoader")
            resourceLoaderField.isAccessible = true
            (assetLoaderField.get(mv) as? AssetLoader)?.destroy()
            (providerField.get(mv) as? MaterialProvider)?.destroyMaterials()
            (providerField.get(mv) as? MaterialProvider)?.destroy()
            (resourceLoaderField.get(mv) as? ResourceLoader)?.destroy()
        } catch (t: Throwable) {
            android.util.Log.e("SoulLinkRenderer", "XR ModelViewer 内部 loader 销毁失败", t)
        }
        // 泵持有的正是上面销毁的 ResourceLoader,置空防 teardown 后误用
        xrResourceLoader = null
        val engine = mv.engine
        engine.destroyEntity(mv.light)
        engine.destroyRenderer(mv.renderer)
        engine.destroyView(mv.view)
        engine.destroyScene(mv.scene)
        engine.destroyCameraComponent(mv.camera.entity)
        EntityManager.get().destroy(mv.camera.entity)
        EntityManager.get().destroy(mv.light)
    }

    // ── Spring Bone API ──────────────────────────────────────────────────

    fun setSpringBoneEnabled(enabled: Boolean) {
        springBoneManager?.setEnabled(enabled)
    }

    // ── Accessory API（P1.5 单人桥接；语义与团播 AvatarHandle 同面）──────

    private fun ensureAccessoryLoaders() {
        if (accessoryAssetLoader == null) {
            val provider = UbershaderProvider(modelViewer.engine)
            accessoryMaterialProvider = provider
            accessoryAssetLoader = AssetLoader(modelViewer.engine, provider, EntityManager.get())
        }
        if (accessoryResourceLoader == null) {
            accessoryResourceLoader = ResourceLoader(modelViewer.engine, true)
        }
    }

    fun attachAccessory(spec: AccessorySpec): Result<Unit> {
        val mgr = accessoryManager
            ?: return Result.failure(IllegalStateException("no model loaded"))
        return mgr.attach(spec)
    }

    fun detachAccessory(id: String): Boolean = accessoryManager?.detach(id) ?: false

    fun setAccessoryVisible(id: String, visible: Boolean): Boolean =
        accessoryManager?.setVisible(id, visible) ?: false

    fun bindAccessoryToAnimation(accessoryId: String, animationClipPath: String): Boolean =
        accessoryManager?.bindToAnimation(accessoryId, animationClipPath) ?: false

    fun unbindAccessoryFromAnimation(accessoryId: String, animationClipPath: String): Boolean =
        accessoryManager?.unbindFromAnimation(accessoryId, animationClipPath) ?: false

    val accessoryAnimationBindings: Map<String, String>
        get() = accessoryManager?.animationBindings ?: emptyMap()

    fun accessoryStates(): List<AccessoryState> =
        accessoryManager?.accessories?.value ?: emptyList()

    // ── VFX 特效（世界系；播放/停止/快照，docs/vfx-feasibility.md）──────

    /**
     * 播放一个特效。首次调用惰性初始化渲染器（材质编译 + 批缓冲）。
     * @return 句柄；null = 渲染未就绪或对应混合档批容量已满。
     */
    fun playVfx(spec: VfxSpec, anchor: VfxAnchor): VfxHandle? {
        val mgr = vfxManager ?: VfxManager(vfxHost).also { mgr ->
            mgr.onChange = { onEffectsUpdated?.invoke(mgr.effects.value) }
            vfxManager = mgr
        }
        return mgr.play(spec, anchor)
    }

    /** 停止一个特效（凭 [VfxHandle.id]）。 */
    fun stopVfx(id: String): Boolean = vfxManager?.stop(id) ?: false

    /** 停止全部特效。 */
    fun stopAllVfx() {
        vfxManager?.stopAll()
    }

    /** 活跃特效实时快照（调试用；稳定观察走 [onEffectsUpdated] 中继）。 */
    fun vfxSnapshot(): List<VfxInfo> = vfxManager?.snapshot() ?: emptyList()

    private val avatarWorldMat = FloatArray(16)

    /**
     * 角色实时世界位置（脚底，米；asset.root 世界变换平移列）。fx play 的
     * 缺省锚点数据源——自由走动/换模型后角色不在原点，锚原点 = 生成在取景框
     * 外（2026-10-17 真机首验教训）。false = 无模型。
     */
    fun avatarWorldPos(out: FloatArray): Boolean {
        val asset = modelViewer.asset ?: return false
        val tm = modelViewer.engine.transformManager
        val instance = tm.getInstance(asset.root)
        if (instance == 0) return false
        tm.getWorldTransform(instance, avatarWorldMat)
        out[0] = avatarWorldMat[12]
        out[1] = avatarWorldMat[13]
        out[2] = avatarWorldMat[14]
        return true
    }

    // ── 头发弹簧骨骼风场馈送（画质升级 2026-10-17）──────────────────────

    private val windSample = FloatArray(2)

    /**
     * 环境风 → 弹簧骨骼外力：有活跃带风特效时取 VfxManager 全局风时钟的同源
     * 采样（阵风与雪/花瓣同相），按头发链长折算为安全小加速度馈送；无活跃
     * 风特效清零。限幅防 Verlet 失稳（docs/vfx-quality-upgrade.md §3.4）。
     */
    private fun feedSpringBoneWind() {
        val mgr = springBoneManager ?: return
        val fed = if (avatarWorldPos(windPosScratch) &&
            vfxManager?.ambientWind(windPosScratch[0], windPosScratch[2], windSample) == true
        ) {
            val k = SPRINGBONE_WIND_GAIN
            mgr.setWindAccel(
                (windSample[0] * k).coerceIn(-SPRINGBONE_WIND_MAX, SPRINGBONE_WIND_MAX),
                0f,
                (windSample[1] * k).coerceIn(-SPRINGBONE_WIND_MAX, SPRINGBONE_WIND_MAX),
            )
            true
        } else {
            false
        }
        if (!fed) mgr.setWindAccel(0f, 0f, 0f)
    }

    private val windPosScratch = FloatArray(3)

    // ── Frustum Culling (avatar) ─────────────────────────────────────────

    /**
     * 角色自身 renderable 的视锥剔除开关，默认**关闭**。
     *
     * 根因（真机复现「多轮对话后眼球丢失、透过眼窝看到后脑勺内壁」）：
     * gltfio 给蒙皮 mesh 的 culling 包围盒是绑定姿态的静态盒（POSITION
     * min/max），而 RenderableManager.Builder 的合同是蒙皮/morph 下该盒
     * "should encompass all possible vertex positions"。眼球顶点蒙皮到眼骨
     * （注视旋转/头部动画驱动），与静态盒最多差几厘米；特写/宏距机位视锥
     * 很窄，运镜 steering 追头部枢轴+注视转头让相机在目标位姿附近摆动，
     * 某些位姿下眼球 renderable 的静态盒整体落到锥外→整个 mesh 被剔除
     * ——脸其余部分（包围盒大）仍在，于是眼窝变空。眼球是最小的蒙皮
     * mesh（SK_Sun 独立眼球 mesh，盒仅 ~2.5cm），所以最先消失。
     *
     * 角色常驻画面中央、体量小（数万三角面），关掉剔除没有可观测代价；
     * 静态环境 scene 资产走独立 loader，保留自身剔除不受影响。
     * `ai_cmd culling on/off` 可在真机上 A/B 复现/验证。
     */
    private var avatarCullingEnabled = false

    /**
     * Toggle frustum culling for every renderable of the loaded avatar
     * (default off — see [avatarCullingEnabled]). Applies immediately and to
     * subsequently loaded models.
     */
    fun setAvatarCulling(enabled: Boolean) {
        avatarCullingEnabled = enabled
        applyAvatarCulling()
    }

    private fun applyAvatarCulling() {
        val asset = modelViewer.asset ?: return
        val rm = modelViewer.engine.renderableManager
        var toggled = 0
        for (entity in asset.entities) {
            val instance = rm.getInstance(entity)
            if (instance == 0) continue
            rm.setCulling(instance, avatarCullingEnabled)
            toggled++
        }
        android.util.Log.i(
            "SoulLinkRenderer",
            "Avatar frustum culling ${if (avatarCullingEnabled) "enabled" else "disabled"} ($toggled renderables)",
        )
    }

    /**
     * When true (default), drag mode translates the humanoid hips bone instead of
     * the asset root — three-vrm mouse.html semantics. The spring bones see real
     * body motion and react with full swings; works for models with or without
     * spring `center` nodes. When false, drag mode translates the asset root
     * (models with a `center` node will show little to no reaction, per VRM spec).
     */
    fun setDragMovesHips(enabled: Boolean) {
        if (dragMovesHips == enabled) return
        dragMovesHips = enabled
        // 切换拖拽目标（hips/root）丢弃 hips 拖拽状态与已累计位移，
        // 避免重新启用时把位移重复计进基线
        clearHipsDragOffset()
    }

    private fun clearHipsDragOffset() {
        hipsDragOffset.fill(0f)
        hipsDragState = HipsDragOffsetSolver.initial()
    }

    /**
     * 本帧动画分支前的 hips 局部平移快照，供 [applyHipsDragOffset] 判定
     * 「动画是否在本帧改写了 hips 平移」。`dragMovesHips` 关闭或无 hips 时
     * 返回 null（此时走 asset-root 拖拽，动画从不写 root，无需检测）。
     */
    private fun captureHipsTranslation(): FloatArray? {
        if (!dragMovesHips || hipsEntity == 0) return null
        val tm = modelViewer.engine.transformManager
        val instance = tm.getInstance(hipsEntity)
        if (instance == 0) return null
        val mat = FloatArray(16)
        tm.getTransform(instance, mat)
        return floatArrayOf(mat[12], mat[13], mat[14])
    }

    /**
     * 每帧在动画覆写之后重钉拖拽位移（挪动人物 bug 的修复本体，判定逻辑在
     * [HipsDragOffsetSolver]）：以本帧动画刚写出的 hips 平移为基线叠加位移
     * 再落盘，基线与位移都没变时不重复写（不逐帧累加）。必须在动画分支之后、
     * 注视/骨骼矩阵传播之前调用。
     */
    private fun applyHipsDragOffset(hipsBefore: FloatArray?) {
        if (!dragMovesHips || hipsEntity == 0) {
            hipsDragState = HipsDragOffsetSolver.initial()
            return
        }
        val engineRewrote = vrmaEngine?.consumeHipsRewritten() == true
        val tm = modelViewer.engine.transformManager
        val instance = tm.getInstance(hipsEntity)
        if (instance == 0) return
        val mat = FloatArray(16)
        tm.getTransform(instance, mat)
        val (newState, target) = HipsDragOffsetSolver.solve(
            before = hipsBefore,
            current = floatArrayOf(mat[12], mat[13], mat[14]),
            rewritten = engineRewrote,
            offset = hipsDragOffset,
            state = hipsDragState,
        )
        hipsDragState = newState
        if (target != null) {
            mat[12] = target[0]
            mat[13] = target[1]
            mat[14] = target[2]
            tm.setTransform(instance, mat)
        }
    }

    // ── Programmatic Avatar & Camera Control (AI debugging) ──────────────
    // These mirror the touch-driven behaviors: moveAvatar replicates drag-mode
    // translation, and the camera calls replicate the gestures that
    // GestureDetector feeds into the manipulator (single-finger drag → orbit,
    // two-finger midpoint drag → pan, pinch spread → dolly zoom).

    /**
     * Translate the avatar root in world space (meters).
     * +X right, +Y up, +Z toward the camera.
     */
    fun moveAvatar(dx: Float, dy: Float, dz: Float) {
        val asset = modelViewer.asset ?: return
        val tm = modelViewer.engine.transformManager
        val instance = tm.getInstance(asset.root)
        if (instance == 0) return
        val mat = FloatArray(16)
        tm.getTransform(instance, mat)
        mat[12] += dx
        mat[13] += dy
        mat[14] += dz
        tm.setTransform(instance, mat)
    }

    // ── Locomotion（自由走动，P0，docs/locomotion-feasibility.md）─────────

    /**
     * Parse a gait clip and build its [WalkGait] (方案 C 提取分析在内)。
     *
     * [baseSpeed] ≤ 0 时自动标定：带烘焙位移的素材（非原地）用
     * 净前向/周期求速度（提取器副产品，无需 walk-calib）；原地素材无
     * 提取器时必须显式给速度。烘焙位移低于阈值的素材按原地处理。
     */
    private fun parseWalkGait(assetPath: String, baseSpeed: Float, kind: WalkGaitKind): WalkGait? {
        val bytes = surfaceAssets.open(assetPath).use { it.readBytes() }
        val animation = vrmaParser.parse(ByteBuffer.wrap(bytes))
        if (animation == null || animation.duration <= 0f) {
            android.util.Log.e("SoulLinkRenderer", "Walk gait parse failed: $assetPath")
            return null
        }
        val vrmFlip = vrmaEngine?.getVrmMetaVersion() == "0"
        val modelHipsY = vrmaEngine?.modelHipsHeight() ?: 1f
        val animHipsY = animation.restHipsPosition[1]
        val heightScale = if (animHipsY > 0.01f) modelHipsY / animHipsY else 1f
        val renderScale = hipsRenderScale()
        val hipsTrack = animation.humanoidTracks.firstOrNull {
            it.boneName == "hips" && it.path == "translation"
        }
        val extractor = LocomotionExtractor.analyze(
            hipsTrack, animation.restHipsPosition, vrmFlip, heightScale, animation.duration
        )
        // 方案 C 标定（P0 道具验收②r2）：播放速比的分母必须用**提取口径**——
        // 回灌位移来自素材烘焙（提取单位×渲染尺度），显式 walk-calib 数值是
        // 程序位移时代的脚步口径,两者在跨比例重定向的模型上会差 ~25%（r2 实测
        // treadmill 1.22 vs 提取 1.5@1×,实际步速 1.25×commanded）→ 刹车曲线
        // 失配,末段绕目标振荡不收敛。有提取器一律用提取速率（actual=commanded,
        // 刹车/转弯封顶的引擎模型与真实执行一致）;原地素材（无提取器,程序位移）
        // 仍用显式标定。
        val extractedSpeed = extractor?.let { it.netForwardMeters * renderScale / it.duration } ?: 0f
        val speed = if (extractedSpeed > 0f) extractedSpeed else baseSpeed
        if (speed <= 0f) {
            android.util.Log.e(
                "SoulLinkRenderer",
                "Walk gait '$assetPath' needs an explicit baseSpeed (in-place clip, no calibration given)"
            )
            return null
        }
        if (extractor != null) {
            android.util.Log.i(
                "SoulLinkRenderer",
                "Gait '$assetPath' has baked motion: net=%.2f units/loop → extraction-calibrated %.2f m/s@1x (explicit %.2f, renderScale=%.2f) → 方案C extraction on"
                    .format(extractor.netForwardMeters, extractedSpeed, baseSpeed, renderScale)
            )
        }
        return WalkGait(assetPath, animation.duration, speed, kind, extractor, renderScale)
    }

    /**
     * hips 局部 1 单位的世界渲染尺度（root→hips 链路缩放积，root 自身缩放
     * 除掉——root 平移列不在骨骼放大链上）。⚠bindToModel 时 TransformManager
     * 未 commit、世界矩阵陈旧（已知陷阱），本方法在运行帧读取（已 commit）：
     * world col0 / local col0 的长度比，hips 自身无缩放时即链路积。
     */
    private fun hipsRenderScale(): Float {
        val hipsEntity = vrmaEngine?.let { engine -> engineHipsEntity(engine) } ?: return 1f
        val tm = modelViewer.engine.transformManager
        val inst = tm.getInstance(hipsEntity)
        if (inst == 0) return 1f
        val world = FloatArray(16)
        val local = FloatArray(16)
        tm.getWorldTransform(inst, world)
        tm.getTransform(inst, local)
        fun len(m: FloatArray, c: Int) =
            kotlin.math.sqrt(m[c] * m[c] + m[c + 1] * m[c + 1] + m[c + 2] * m[c + 2])
        val wl = len(world, 0)
        val ll = len(local, 0)
        if (wl < 1e-6f || ll < 1e-6f) return 1f
        return wl / ll
    }

    /** hips 的 Filament entity（经引擎已绑定的骨骼映射反查）。 */
    private fun engineHipsEntity(engine: VrmaAnimationEngine): Int = engine.hipsEntity()

    /**
     * Configure the looping walk gait used by [startWalk]. Parses the clip
     * once for validation but does NOT touch current playback.
     *
     * @param assetPath VRMA clip inside `assets/` (an in-place walk; the
     *   travel comes from the locomotion layer itself).
     * @param baseSpeed the gait's natural ground speed in m/s at playback
     *   speed 1 — calibrate with `tools/walk-calib`; ≤0 and the clip carries
     *   baked root motion, the speed is auto-derived (方案 C). [startWalk]
     *   plays the clip at speed/baseSpeed so footsteps match the travel.
     */
    fun setWalkGait(assetPath: String, baseSpeed: Float): Boolean =
        setWalkGait(assetPath, baseSpeed, WalkGaitKind.WALK)

    /** [setWalkGait] 的种类扩展版（跑步/侧移槽共用）。 */
    fun setWalkGait(assetPath: String, baseSpeed: Float, kind: WalkGaitKind): Boolean {
        return try {
            val gait = parseWalkGait(assetPath, baseSpeed, kind) ?: return false
            when (kind) {
                WalkGaitKind.WALK -> walkGait = gait
                WalkGaitKind.RUN -> walkRunGait = gait
                WalkGaitKind.STRAFE_LEFT -> strafeLeftGait = gait
                WalkGaitKind.STRAFE_RIGHT -> strafeRightGait = gait
            }
            android.util.Log.i(
                "SoulLinkRenderer",
                "Gait set [$kind]: ${gait.clipAssetPath} (${gait.durationSeconds}s, base=${gait.baseSpeed} m/s)"
            )
            true
        } catch (e: Exception) {
            android.util.Log.e("SoulLinkRenderer", "Walk gait load failed: $assetPath", e)
            false
        }
    }

    /** Configure the run gait (P2 跑步)：speed ≥ [RUN_SPEED_MPS] 时 [startWalk] 自动选用。 */
    fun setRunGait(assetPath: String, baseSpeed: Float = 0f): Boolean =
        setWalkGait(assetPath, baseSpeed, WalkGaitKind.RUN)

    /** Configure both strafe gaits (P2 侧移)；任一失败返回 false（已成功的槽保留）。 */
    fun setStrafeGaits(leftAssetPath: String, rightAssetPath: String, baseSpeed: Float = 0f): Boolean {
        val left = try {
            parseWalkGait(leftAssetPath, baseSpeed, WalkGaitKind.STRAFE_LEFT)
        } catch (e: Exception) {
            android.util.Log.e("SoulLinkRenderer", "Strafe gait load failed: $leftAssetPath", e)
            null
        }
        val right = try {
            parseWalkGait(rightAssetPath, baseSpeed, WalkGaitKind.STRAFE_RIGHT)
        } catch (e: Exception) {
            android.util.Log.e("SoulLinkRenderer", "Strafe gait load failed: $rightAssetPath", e)
            null
        }
        if (left != null) strafeLeftGait = left
        if (right != null) strafeRightGait = right
        return left != null && right != null
    }

    fun hasWalkGait(): Boolean = walkGait != null

    /** 走动步态配置一览（ai_cmd walk_gait / walk_state 诊断输出）。 */
    fun walkGaitsSummary(): String {
        fun fmt(g: WalkGait?) = g?.let {
            "${it.clipAssetPath}(base=%.2f%s)".format(
                it.baseSpeed, if (it.extractor != null) ", baked" else ""
            )
        } ?: "off"
        return "walk=${fmt(walkGait)} run=${fmt(walkRunGait)} " +
            "strafeL=${fmt(strafeLeftGait)} strafeR=${fmt(strafeRightGait)}"
    }

    /** 走动 crossfade 时长（秒）：0 = 关（硬切）；`walk_fade` ai_cmd 调节。 */
    fun getWalkFadeSeconds(): Float = walkFadeSeconds

    fun setWalkFadeSeconds(seconds: Float) {
        walkFadeSeconds = seconds.coerceIn(0f, 2f)
        android.util.Log.i("SoulLinkRenderer", "walk fade = $walkFadeSeconds s")
    }

    /** 走动中手势 overlay（边走边比划）开关；`walk_overlay` ai_cmd 调节。 */
    fun isGestureOverlayEnabled(): Boolean = gestureOverlayEnabled

    fun setGestureOverlayEnabled(enabled: Boolean) {
        gestureOverlayEnabled = enabled
        android.util.Log.i("SoulLinkRenderer", "gesture overlay = $enabled")
    }

    /**
     * Configure optional walk transition clips (P1 档 1, §5.2): [startAssetPath]
     * plays once at walk start (program motion held while it runs, then the
     * gait loop takes over), [stopAssetPath] plays once on arrival/stop and
     * the idle takeover returns to the idle loop at its end. `null` clears a
     * slot. Defaults to both-off — the curated candidates carry root motion
     * (measured: docs/locomotion-feasibility.md §5.2) and need on-device A/B
     * (ai_cmd `walk_transit`) before any clip becomes the shipped default.
     *
     * P2 方案 C：带烘焙位移的起步剪辑在播放期把前向分量剥离积分进 root
     * （不再「冻结程序位移+凭空滑步」），双重位移与播完回弹同时消除。
     *
     * @return false when any provided path fails to load/parse (config kept).
     */
    fun setWalkTransitions(startAssetPath: String?, stopAssetPath: String?): Boolean {
        fun parseOrNull(path: String?): WalkGait? {
            if (path == null) return null
            return try {
                parseWalkGait(path, baseSpeed = 1f, kind = WalkGaitKind.WALK)
            } catch (e: Exception) {
                android.util.Log.e("SoulLinkRenderer", "Walk transition load failed: $path", e)
                null
            }
        }
        val start = parseOrNull(startAssetPath)
        if (startAssetPath != null && start == null) return false
        val stop = parseOrNull(stopAssetPath)
        if (stopAssetPath != null && stop == null) return false
        walkStartClip = start
        walkStopClip = stop
        android.util.Log.i(
            "SoulLinkRenderer",
            "walk transitions: start=${start?.clipAssetPath ?: "off"}" +
                (if (start?.extractor != null) " [extract]" else "") +
                " stop=${stop?.clipAssetPath ?: "off"}",
        )
        return true
    }

    fun hasWalkTransitions(): Boolean = walkStartClip != null || walkStopClip != null

    /** Current transition clip config (asset paths, null = off) — diagnostics/ai_cmd dump. */
    fun getWalkTransitions(): Pair<String?, String?> =
        walkStartClip?.clipAssetPath to walkStopClip?.clipAssetPath

    /**
     * 走动内部分播入口：绕过公开 [playVrmaAnimation] 的手势 overlay 自动
     * 判定（起步/步态/停步剪辑绝不能被误判成手势 overlay）。
     */
    private fun playVrmaAnimationInternal(
        loop: Boolean,
        speed: Float,
        fadeSeconds: Float,
        extractor: LocomotionExtractor?,
        boneMask: Set<String>? = null,
    ) {
        currentAnimationIndex = -1
        vrmaStartTime = System.nanoTime()
        vrmaEngine?.play(loop, speed, fadeSeconds, boneMask, extractor)
        pendingSpringReset = true
        notifyVrmaStarted()
    }

    /** 速度 ≥ 此值（m/s）且配置了跑步步态时自动选用跑步（P2 跑步）。 */
    private val RUN_SPEED_MPS = 1.9f

    /**
     * Start walking toward a world-space XZ point: play the configured gait
     * on loop (timeScale = speed/baseSpeed), clear the drag offset so stale
     * hips displacement can't skew the straight line, and engage the
     * locomotion state machine. Mimic owns the bones while engaged — walking
     * under it would fight the pose lanes, so it's refused. Walking with no
     * scene loaded is refused ("walking on air" guard, 坑 4).
     *
     * P2：speed ≥ [RUN_SPEED_MPS] 且配置了跑步步态时自动换跑步步态；起步
     * crossfade（[walkFadeSeconds] > 0 且有剪辑在播）把 idle→步态的硬切变
     * 淡入淡出；带烘焙位移的步态（方案 C）由提取回灌驱动位移（externalGait）。
     *
     * P1 楼梯限速（§8.2-2）：入口速度先钳到引擎 speedCap（updateLocomotion
     * 按地面斜率逐帧刷新，超阈 = walk 档）——≥[RUN_SPEED_MPS] 的跑步步态在
     * 楼梯上选不中（禁跑步），引擎逐帧 commanded 同样被钳。
     */
    fun startWalk(targetX: Float, targetZ: Float, speed: Float): WalkStartResult {
        if (modelViewer.asset == null) return WalkStartResult.NO_MODEL
        // 坑 4「虚空行走」守卫 + C6 虚拟地面放行（BoundsWalls.walkSceneGuardPassed:
        // 场景已载或虚拟地面开启;手机路径 virtualFloorEnabled 恒 false,行为不变——
        // 合成地板/边界墙已挂进碰撞世界,落地吸附与边界推离照常生效）
        if (!BoundsWalls.walkSceneGuardPassed(sceneAsset != null, virtualFloorEnabled)) {
            return WalkStartResult.NO_SCENE
        }
        if (mimicInfo()?.engaged == true) return WalkStartResult.MIMIC_ACTIVE
        if (contactPose.isActive) return WalkStartResult.POSE_ACTIVE
        val effective = speed.coerceAtMost(locomotionEngine.speedCapMps)
        val gait = (if (effective >= RUN_SPEED_MPS) walkRunGait else null) ?: walkGait
        ?: return WalkStartResult.NO_GAIT
        val prevGait = activeGait
        val prevSpeed = walkSpeed
        val wasIdle = locomotionEngine.snapshot().phase == com.neethu.corelib.WalkPhase.IDLE
        clearHipsDragOffset()
        walkSpeed = effective
        activeGait = gait
        val external = gait.extractor != null && extractionEnabled
        // 起步剪辑只在「从静止起步」时播：走动中改目标 = 步态循环继续，不重播。
        // ⚠external 步态不用起步剪辑——提取位移与 hold 冻结互相打架，crossfade
        // 已覆盖起步衔接（§5.2 档 2 取代档 1 的场景）。
        val startClip = walkStartClip?.takeIf {
            !external && locomotionEngine.snapshot().phase == com.neethu.corelib.WalkPhase.IDLE
        }
        if (startClip != null && loadVrmaAnimation(startClip.clipAssetPath)) {
            // 起步剪辑先行（one-shot）：程序位移在引擎 start-hold 里冻结，
            // 剪辑自带位移（带提取器时）由回灌驱动，播完切回步态循环。
            playVrmaAnimationInternal(loop = false, speed = 1f, fadeSeconds = 0f,
                extractor = if (extractionEnabled) startClip.extractor else null)
            startClipDeadlineNanos = System.nanoTime() + (startClip.durationSeconds * 1_000_000_000L).toLong()
            locomotionEngine.startWalk(targetX, targetZ, effective, scenePlacement?.bounds, startClip.durationSeconds)
        } else {
            startClipDeadlineNanos = 0L
            // 走动中 retarget 且就是当前步态：步态循环继续，不重载不重播
            // （重播=步态周期跳回第 0 帧，视觉顿挫）。⚠速度差异不进本判定——
            // 摇杆连续控制逐帧微调速度，等值判定会退回慢路径每帧重播
            // （docs/gamepad-control-feasibility.md §4.3①）；程序位移步态在
            // 下面补设播速，外部步态本就由 updateLocomotion 每帧按
            // commandedSpeed 设（设了也白设，跳过）。
            val sameGaitPlaying = prevGait == gait &&
                locomotionEngine.snapshot().phase != com.neethu.corelib.WalkPhase.IDLE &&
                vrmaEngine?.isActive() == true
            if (!sameGaitPlaying) {
                if (!loadVrmaAnimation(gait.clipAssetPath)) return WalkStartResult.LOAD_FAILED
                playVrmaAnimationInternal(
                    loop = true,
                    speed = effective / gait.baseSpeed,
                    fadeSeconds = walkFadeSeconds,
                    extractor = if (extractionEnabled) gait.extractor else null,
                )
            } else if (effective != prevSpeed && gait.extractor == null) {
                // 程序位移步态的播速只在播放时设定——retarget 变速要补
                vrmaEngine?.setPlaybackSpeed(effective / gait.baseSpeed)
            }
            locomotionEngine.startWalk(targetX, targetZ, effective, scenePlacement?.bounds)
        }
        // 从静止起步必打日志（新走动事件）；走动中 retarget 摇杆会逐帧刷，
        // 500ms 节流（正常单发 walk_to 不受影响——那是新起步）。
        val nowNanos = System.nanoTime()
        if (wasIdle || nowNanos - lastStartWalkLogNanos > 500_000_000L) {
            lastStartWalkLogNanos = nowNanos
            android.util.Log.i(
                "SoulLinkRenderer",
                "startWalk target=(%.2f, %.2f) speed=%.2f gait=%s%s startClip=%s fade=%.2f bounds=%s".format(
                    targetX, targetZ, effective,
                    gait.kind, if (external) "/extract" else "",
                    if (startClipDeadlineNanos != 0L) "on" else "off",
                    walkFadeSeconds,
                    scenePlacement?.bounds?.toString() ?: "none"
                )
            )
        }
        // 新起步（wasIdle）外流一次：AvatarEvent.WalkStarted 只覆盖 `<move>` cue
        // 路径，ai_cmd/普通 walk_to 的导演跟拍源走本回调（走动中 retarget 不触发）。
        // ⚠线程亲和：startWalk 可能在 doFrame（pad 驱动路径）里被调——回调投递
        // 主线程，消费链（导演→Solver）读 transformManager 统一钉在主线程，
        // 且不与 doFrame 重入。
        if (wasIdle) {
            mainHandler.post {
                onWalkStarted?.invoke(com.neethu.corelib.WalkStarted(targetX, targetZ, effective))
            }
        }
        return WalkStartResult.STARTED
    }

    /**
     * P2 侧移：朝向锁死横步挪 [meters] 米（[left]=true 向角色左侧）。
     * 目标 = 当前位置 ± 角色局部 X 轴方向 × meters（投到水平面）；
     * 步态用侧移剪辑（带烘焙位移的提取回灌驱动，原地素材程序位移直指目标）。
     */
    fun startStrafe(left: Boolean, meters: Float, speed: Float): WalkStartResult {
        if (modelViewer.asset == null) return WalkStartResult.NO_MODEL
        // 坑 4 守卫 + C6 放行（同 startWalk;手机路径行为不变）
        if (!BoundsWalls.walkSceneGuardPassed(sceneAsset != null, virtualFloorEnabled)) {
            return WalkStartResult.NO_SCENE
        }
        if (mimicInfo()?.engaged == true) return WalkStartResult.MIMIC_ACTIVE
        if (contactPose.isActive) return WalkStartResult.POSE_ACTIVE
        val gait = (if (left) strafeLeftGait else strafeRightGait) ?: return WalkStartResult.NO_GAIT
        clearHipsDragOffset()
        walkSpeed = speed
        activeGait = gait
        val external = gait.extractor != null && extractionEnabled

        val tm = modelViewer.engine.transformManager
        val instance = tm.getInstance(modelViewer.asset!!.root)
        if (instance == 0) return WalkStartResult.NO_MODEL
        val mat = FloatArray(16)
        tm.getTransform(instance, mat)
        // 角色局部 X 轴（root 3×3 第 0 列）投到水平面并归一化——含
        // transformToUnitCube 的缩放与 VRM0 的 Y-180 翻转，取方向即可
        var lx = mat[0]
        var lz = mat[2]
        val len = kotlin.math.sqrt(lx * lx + lz * lz)
        if (len < 1e-5f) {
            // 退化（纯俯仰矩阵）：按 heading 推右侧向量
            val h = locomotionEngine.snapshot().headingDeg.toDouble() * Math.PI / 180.0
            lx = kotlin.math.cos(h).toFloat()
            lz = -kotlin.math.sin(h).toFloat()
        } else {
            lx /= len
            lz /= len
        }
        val sign = if (left) -1f else 1f
        val distance = meters.coerceIn(0.2f, 5f)
        val targetX = mat[12] + sign * lx * distance
        val targetZ = mat[14] + sign * lz * distance

        if (!loadVrmaAnimation(gait.clipAssetPath)) return WalkStartResult.LOAD_FAILED
        playVrmaAnimationInternal(
            loop = true,
            speed = speed / gait.baseSpeed,
            fadeSeconds = walkFadeSeconds,
            extractor = if (extractionEnabled) gait.extractor else null,
        )
        locomotionEngine.startWalk(
            targetX, targetZ, speed, scenePlacement?.bounds,
            startHoldSeconds = 0f, headingLocked = true,
        )
        android.util.Log.i(
            "SoulLinkRenderer",
            "startStrafe %s %.1fm target=(%.2f, %.2f) gait=%s%s fade=%.2f".format(
                if (left) "left" else "right", distance, targetX, targetZ,
                gait.kind, if (external) "/extract" else "", walkFadeSeconds
            )
        )
        return WalkStartResult.STARTED
    }

    /**
     * Stop walking and return to the idle loop (optionally via the stop clip).
     * [blockerId] 非空 = blocked 检测（§4.3 步骤 3）判定的碰撞挡路强制停步，
     * 归因随 WalkFinished(arrived=false) 外流；外部主动停步（AvatarController
     * .stopWalk / 摇杆归零 / 停步剪辑）不传，保持无归因。
     */
    fun stopWalk(blockerId: String? = null) {
        val s = locomotionEngine.snapshot()
        val wasWalking = s.phase != com.neethu.corelib.WalkPhase.IDLE
        if (wasWalking) {
            android.util.Log.i("SoulLinkRenderer", "stopWalk at (%.2f, %.2f)".format(s.x, s.z))
        }
        // 起步剪辑还没播完就停步：跳过停步剪辑（身体还没真正起步，播
        // "走→停"剪辑会凭空走出两步）
        val skippedStartClip = startClipDeadlineNanos != 0L
        startClipDeadlineNanos = 0L
        // 方案 C：先冻结步态步速再淡出——提取步态的步进带真实位移，淡出期
        // 继续步进=原地滑步（程序位移已停）；冻结帧→idle 的淡入无滑步。
        if (activeGait?.extractor != null && extractionEnabled) {
            vrmaEngine?.setPlaybackSpeed(0f)
        }
        activeGait = null
        locomotionEngine.stopWalk()
        stopVrmaAnimation(walkFadeSeconds)
        val stopClip = walkStopClip
        if (wasWalking && !skippedStartClip && stopClip != null &&
            loadVrmaAnimation(stopClip.clipAssetPath)
        ) {
            // one-shot：播完引擎自动接管 idle 循环
            playVrmaAnimationInternal(loop = false, speed = 1f, fadeSeconds = 0f, extractor = null)
        }
        if (wasWalking) {
            onWalkFinished?.invoke(
                com.neethu.corelib.WalkFinished(arrived = false, x = s.x, z = s.z, blockerId = blockerId),
            )
        }
    }

    fun walkSnapshot(): WalkSnapshot = locomotionEngine.snapshot()

    /**
     * Turn in place to an absolute world yaw (stand anchors of interaction
     * anchors: arrival should end facing the furniture/TV/window). Uses the
     * engine's turn-only mode against a synthetic target 1 m ahead of the
     * body along the desired heading; arrival flows out via the regular
     * walk-finished path (idle resumes).
     */
    fun turnTo(yawDeg: Float): Boolean {
        if (contactPose.isActive) return false
        val s = locomotionEngine.snapshot()
        val rad = Math.toRadians(yawDeg.toDouble()).toFloat()
        val tx = s.x + sin(rad) * 1f
        val tz = s.z + cos(rad) * 1f
        return locomotionEngine.startTurnTo(tx, tz, scenePlacement?.bounds)
    }

    // ── 模拟量驱动/视角通道（手柄与 ai_cmd pad 共用，docs/gamepad-control-feasibility.md）──

    /** 满杆视角速率（px/s）：orbit 0.01 rad/px → 满杆 ~9 rad/s，实测微调。 */
    private val LOOK_RATE_PX_PER_S = 900f

    private var driveForward = 0f
    private var driveStrafe = 0f
    private var driveRun = false
    private var lookYaw = 0f
    private var lookPitch = 0f
    private var lookResidualX = 0f
    private var lookResidualY = 0f

    /** 驱动通道自己起步的走动在进行中（归零时由它负责停步，AI 走动不受影响）。 */
    private var driveWalking = false
    private var driveRefusalLogNanos = 0L
    private var lastStartWalkLogNanos = 0L
    private val driveEye = FloatArray(3)
    private val driveTarget = FloatArray(3)
    private val driveUp = FloatArray(3)

    /**
     * 模拟量驱动通道：手柄左摇杆与 ai_cmd pad 命令族写同一份轴。
     * [forward]/[strafe] ∈ -1..1，**相机相对**语义（前=远离相机，右=屏幕右）。
     * 主线程写入（与其它 controller API 同契约），下一帧起生效——非零轴在
     * updateLocomotion 里逐帧 retarget 步态目标（lookahead 恒在制动半径外，
     * 恒速平滑），归零停步 crossfade 回待机。走动中 AI walk_to 目标被摇杆
     * 接管（人 > AI）；松手后 AI 可再下指令（LocomotionDriver 防抖照常）。
     */
    fun setDriveAxis(forward: Float, strafe: Float) {
        driveForward = forward.coerceIn(-1f, 1f)
        driveStrafe = strafe.coerceIn(-1f, 1f)
    }

    /**
     * 模拟量视角通道：右摇杆 -1..1，逐帧 orbitCamera（速率按 dt 缩放，
     * 亚像素残差累积防慢杆整帧取整归零卡顿）。非零即取消预设机位
     * steering（orbitCamera 自带 cancel——摇杆接管相机）；机位记录保留，
     * R3/`camera_shot follow` 可召回。
     */
    fun setLookAxis(yaw: Float, pitch: Float) {
        lookYaw = yaw.coerceIn(-1f, 1f)
        lookPitch = pitch.coerceIn(-1f, 1f)
    }

    /** 跑步增益开关（满杆 1.2→2.16 m/s，越 RUN_SPEED_MPS 自动换跑步步态）。 */
    fun setDriveRun(enabled: Boolean) {
        driveRun = enabled
    }

    /** 归零双通道；驱动通道自己起步的走动立即停步（AI walk_to 不受影响）。 */
    fun clearDrive() {
        driveForward = 0f
        driveStrafe = 0f
        lookYaw = 0f
        lookPitch = 0f
        lookResidualX = 0f
        lookResidualY = 0f
        if (driveWalking) {
            driveWalking = false
            stopWalk()
        }
    }

    /** 驱动通道是否正持有一次走动（ai_cmd pad_state 诊断用）。 */
    fun isDriveWalking(): Boolean = driveWalking

    /** 每帧消费视角轴（doFrame → updateLocomotion 调用）。 */
    private fun updateLookAxis(dtSeconds: Float) {
        if (lookYaw == 0f && lookPitch == 0f) return
        val dyaw = lookYaw * LOOK_RATE_PX_PER_S * dtSeconds + lookResidualX
        val dpitch = lookPitch * LOOK_RATE_PX_PER_S * dtSeconds + lookResidualY
        val appliedX = dyaw.roundToInt()
        val appliedY = dpitch.roundToInt()
        lookResidualX = dyaw - appliedX
        lookResidualY = dpitch - appliedY
        if (appliedX != 0 || appliedY != 0) {
            orbitCamera(appliedX.toFloat(), appliedY.toFloat())
        }
    }

    /**
     * 每帧消费驱动轴：目标 = 当前位置 + 相机相对方向 × lookahead（
     * [DriveMath.lookaheadMeters] 保证制动半径外恒速），逐帧 retarget 走
     * startWalk 同款步态快速路径（不重载剪辑）。拒绝态（NO_SCENE 虚空行走
     * 守卫/MIMIC/POSE）按 2s 节流告警，不呛帧。
     */
    private fun updateDriveAxes(mat: FloatArray) {
        val forward = driveForward
        val strafe = driveStrafe
        if (forward == 0f && strafe == 0f) {
            if (driveWalking) {
                driveWalking = false
                stopWalk()
            }
            return
        }
        // C4 收口:手机=Manipulator 原读取(逐位一致);XR=头部位姿(「相机相对」
        // 变「头部朝向相对」,方案 §5 摇杆行自动生效)
        cameraPoseSource.lookAt(driveEye, driveTarget, driveUp)
        // 俯视相机（gaze 近垂直）退化：沿角色当前朝向走
        val snap = locomotionEngine.snapshot()
        val fallbackX = sin(Math.toRadians(snap.headingDeg.toDouble())).toFloat()
        val fallbackZ = cos(Math.toRadians(snap.headingDeg.toDouble())).toFloat()
        val dir = DriveMath.cameraRelativeDir(
            driveTarget[0] - driveEye[0], driveTarget[2] - driveEye[2],
            forward, strafe, fallbackX, fallbackZ,
        ) ?: return
        val speed = DriveMath.speedMps(kotlin.math.hypot(forward, strafe), driveRun)
        val lookahead = DriveMath.lookaheadMeters(speed)
        val result = startWalk(
            mat[12] + dir.first * lookahead,
            mat[14] + dir.second * lookahead,
            speed,
        )
        driveWalking = result == WalkStartResult.STARTED
        if (result != WalkStartResult.STARTED &&
            System.nanoTime() - driveRefusalLogNanos > 2_000_000_000L
        ) {
            driveRefusalLogNanos = System.nanoTime()
            android.util.Log.w("SoulLinkRenderer", "drive axis refused: $result (throttled 2s)")
        }
    }

    // ── 场景交互定姿（坐/躺接触对齐）────────────────────────────────

    /**
     * Engage a contact pose (sit / lie) at a furniture contact point. The
     * caller walks the avatar to the anchor's approach point first — walking
     * mid-pose is refused ([ContactPoseResult.WALKING]); clear the pose to
     * stand back up ([clearContactPose]).
     */
    fun applyContactPose(request: ContactPoseRequest): ContactPoseResult {
        if (modelViewer.asset == null) return ContactPoseResult.NO_MODEL
        if (mimicInfo()?.engaged == true) return ContactPoseResult.BUSY
        if (locomotionEngine.snapshot().phase != com.neethu.corelib.WalkPhase.IDLE) {
            return ContactPoseResult.WALKING
        }
        // 残留的 hips 拖拽偏移会把定姿整体带偏——定姿前清账（起步清偏移同款）
        clearHipsDragOffset()
        return contactPose.apply(request)
    }

    /** Stand back up (play the stand-up clip / roll upright, return to the
     *  stand matrix captured at pose start). False when no pose is active. */
    fun clearContactPose(): Boolean = contactPose.clear()

    fun contactPoseSnapshot(): ContactPoseSnapshot = contactPose.snapshot()

    /**
     * Teleport the avatar root to a world position + absolute yaw (scene
     * spawn placement / calibration probes). Stops any walk, clears hips
     * drag offsets and resyncs the locomotion heading from the new matrix.
     */
    fun setAvatarWorldPosition(x: Float, y: Float, z: Float, yawDeg: Float): Boolean {
        val asset = modelViewer.asset ?: return false
        val tm = modelViewer.engine.transformManager
        val instance = tm.getInstance(asset.root)
        if (instance == 0) return false
        contactPose.reset()
        stopWalk()
        val mat = tm.getTransform(instance, FloatArray(16))
        clearHipsDragOffset()
        mat[12] = x
        mat[13] = y
        mat[14] = z
        val yawRad = Math.toRadians(yawDeg.toDouble()).toFloat()
        ContactPoseMath.rotateAroundY(mat, yawRad - rootHeadingRad(mat))
        tm.setTransform(instance, mat)
        locomotionEngine.resyncHeadingRad(rootHeadingRad(mat))
        android.util.Log.i(
            "SoulLinkRenderer",
            "setAvatarWorldPosition (%.2f, %.2f, %.2f) yaw=%.0f".format(x, y, z, yawDeg),
        )
        return true
    }

    // ── 防遮挡（墙体自动剖切）开关 ──────────────────────────────────

    fun setOcclusionEnabled(enabled: Boolean) {
        sceneOcclusion.enabled = enabled
        android.util.Log.i("SoulLinkRenderer", "scene occlusion = $enabled")
    }

    fun isOcclusionEnabled(): Boolean = sceneOcclusion.enabled

    fun occlusionDebugString(): String {
        cameraPoseSource.lookAt(occlusionEye, occlusionTarget, occlusionUp)
        return "eye=(%.1f, %.1f, %.1f) target=(%.1f, %.1f, %.1f) occluders=%d hidden=%d%s".format(
            occlusionEye[0], occlusionEye[1], occlusionEye[2],
            occlusionTarget[0], occlusionTarget[1], occlusionTarget[2],
            sceneOcclusion.occluderCount, sceneOcclusion.hiddenCount,
            sceneOcclusion.hiddenNames().joinToString(prefix = " [", postfix = "]"),
        )
    }

    // ── 防穿模碰撞（开关/调试族,§6 T4）──────────────────────────────

    fun setSceneCollisionEnabled(enabled: Boolean) {
        sceneCollision.enabled = enabled
        android.util.Log.i("SoulLinkRenderer", "scene collision = $enabled")
    }

    fun isSceneCollisionEnabled(): Boolean = sceneCollision.enabled

    /** Attached sidecar's floorY（colliders_scan 导出的标定提示）；未挂载 = null。 */
    fun sceneCollisionFloorY(): Float? =
        if (sceneCollision.colliderCount == 0) null else sceneCollision.floorY

    /**
     * 纯数据碰撞场快照（期 P1《楼梯+寻路》跨模块缝，AvatarController.
     * getCollisionField 门面的落点）：bounds 取当前场景 placement 的标定值。
     * 未挂 colliders sidecar（缺文件/坏文件/场景未载）= null——寻路层据此
     * 回落两点直线走。主线程读（与 facade 其余方法同契约），渲染线程不消费
     * 本快照（坑 7：寻路在调用方算，渲染线程只读 startWalk 指令）。
     */
    fun collisionFieldSnapshot(): CollisionField? {
        if (sceneCollision.colliderCount == 0) return null
        return sceneCollision.collisionFieldSnapshot(scenePlacement?.bounds)
    }

    /**
     * ai_cmd colliders 列表行：开关/floorY/stepHeight + 逐棱柱
     * `id [kind] x,z hx,hz h yaw`。无碰撞体挂载返回 null（缺 sidecar/场景未载）。
     */
    fun sceneCollisionDebugString(): String? {
        if (sceneCollision.colliderCount == 0) return null
        return buildString {
            append(
                "collision=%s colliders=%d floorY=%.2f stepH=%.2f".format(
                    if (sceneCollision.enabled) "on" else "off",
                    sceneCollision.colliderCount, sceneCollision.floorY, sceneCollision.stepHeightM,
                ),
            )
            for (c in sceneCollision.colliderSnapshot()) {
                append(
                    "\n  %s [%s] x=%.2f z=%.2f hx=%.2f hz=%.2f h=%.2f yaw=%.0f°".format(
                        c.id, c.kind.name.lowercase(), c.x, c.z, c.hx, c.hz, c.h, c.yawDeg,
                    ),
                )
            }
        }
    }

    /**
     * T4 autogen（§4.2 路线 B）：当前场景全部渲染实体 → 世界 AABB（复用
     * occlusion 的 [SceneOcclusionController.scanRenderableWorldAabbs] 机器）
     * → 竖直棱柱化 → 启发式过滤（SceneCollisionMath 豁免规则：房间级大板/
     * 微体积）。坑 2：id 用 entity id（getName 恒 null），人类可读名靠人工修。
     */
    fun scanSceneColliderCandidates(): List<SceneColliderCandidate> {
        val asset = sceneAsset ?: return emptyList()
        val scanned = sceneOcclusion.scanRenderableWorldAabbs(asset)
        val out = mutableListOf<SceneColliderCandidate>()
        for (s in scanned) {
            val hx = (s.wMax[0] - s.wMin[0]) / 2f
            val hz = (s.wMax[2] - s.wMin[2]) / 2f
            val h = s.wMax[1] - s.wMin[1]
            if (!SceneCollisionMath.isColliderCandidate(hx, hz, h)) continue
            out.add(
                SceneColliderCandidate(
                    id = "entity_${s.entity}",
                    x = s.wMin[0] + hx,
                    y = s.wMin[1],
                    z = s.wMin[2] + hz,
                    hx = hx, hz = hz, h = h,
                    yawDeg = 0f,
                    sourceEntity = s.entity,
                ),
            )
        }
        android.util.Log.i(
            "SoulLinkRenderer",
            "colliders_scan: ${scanned.size} renderables → ${out.size} candidates " +
                "(slab/backdrop/tiny filtered, §4.2 route B)",
        )
        return out
    }

    /**
     * colliders_debug 命中查询：默认点 = 角色当前位置（feetY 取 root 矩阵读数,
     * 与逐帧 resolve 同源）。返回 null = 无模型/无碰撞体挂载；空列表 = 挂载了
     * 但这点不碰任何棱柱。
     */
    fun sceneCollisionHitsAt(x: Float?, z: Float?): List<SceneColliderHit>? {
        if (sceneCollision.colliderCount == 0) return null
        val asset = modelViewer.asset ?: return null
        val tm = modelViewer.engine.transformManager
        val instance = tm.getInstance(asset.root)
        if (instance == 0) return null
        val mat = tm.getTransform(instance, FloatArray(16))
        val px = x ?: mat[12]
        val pz = z ?: mat[14]
        return sceneCollision.hitsAt(px, pz, mat[13], collisionFilter.bodyHeightM).map {
            SceneColliderHit(it.colliderId, it.depthM)
        }
    }

    /** 方案 C 提取总开关（ai_cmd `walk_extract` A/B 用）。 */
    fun isExtractionEnabled(): Boolean = extractionEnabled

    fun setExtractionEnabled(enabled: Boolean) {
        extractionEnabled = enabled
        android.util.Log.i("SoulLinkRenderer", "walk extraction = $enabled")
    }

    /**
     * Per-frame root motion: read the authoritative root translation, ask the
     * state machine for this frame's motion, apply translation + world-Y
     * rotation. Root is the parent of the whole bone hierarchy, so this is
     * orthogonal to the bone-local writes above; arrival switches back to the
     * idle loop (or plays the stop clip first). Also orchestrates the start
     * clip → gait loop handoff.
     *
     * P2 新增三条：方案 C 提取位移回灌进 root（externalGait 时程序位移由
     * 引擎置 0，素材步进顶上）；mode C 每帧以 commandedSpeed 设步态变速
     * （制动/ease 自动生效，起步剪辑期除外——剪辑按自然速度播）；角色逼近
     * 静态机位时自动切 FOLLOW（P1 遗留「走进相机粉屏」形态的自护）。
     */
    private fun updateLocomotion(dtSeconds: Float) {
        val asset = modelViewer.asset ?: return
        val tm = modelViewer.engine.transformManager
        val instance = tm.getInstance(asset.root)
        if (instance == 0) return

        // 起步剪辑到期 → 切步态循环（引擎 start-hold 同帧到期，程序位移恢复）
        if (startClipDeadlineNanos != 0L) {
            val gait = activeGait
            if (System.nanoTime() >= startClipDeadlineNanos) {
                startClipDeadlineNanos = 0L
                if (gait != null && locomotionEngine.snapshot().phase != com.neethu.corelib.WalkPhase.IDLE &&
                    loadVrmaAnimation(gait.clipAssetPath)
                ) {
                    playVrmaAnimationInternal(
                        loop = true,
                        speed = walkSpeed / gait.baseSpeed,
                        fadeSeconds = walkFadeSeconds,
                        extractor = if (extractionEnabled) gait.extractor else null,
                    )
                }
            }
        }

        val mat = FloatArray(16)
        tm.getTransform(instance, mat)
        // §8.2-2 楼梯限速：地面斜率（沿朝向前方 STAIR_PROBE_M 两点采样高度差）
        // 超阈 → speed cap 到 walk 档、禁跑步（跑步上楼滑步露馅）；平地/未挂
        // sidecar 不限。逐帧刷新且先于驱动通道消费——同帧 startWalk 即按钳后
        // 速度选步态（walk/run 档位切换随斜率自动跟手）。
        locomotionEngine.speedCapMps =
            if (sceneCollision.isOnStairs(mat[12], mat[14], rootHeadingRad(mat), mat[13])) {
                DriveMath.WALK_MAX_MPS
            } else {
                Float.MAX_VALUE
            }
        // 模拟量通道（手柄/ai_cmd pad）：先消费轴（可能 retarget/停步，
        // 改写 engine 目标），再做本帧状态机更新——同帧生效
        updateLookAxis(dtSeconds)
        updateDriveAxes(mat)
        val external = activeGait?.extractor != null
        // 方案 C 每帧自愈：走动中步态槽的提取链断供（base 被手势/待机/停步
        // 淡入时序顶掉成无提取器剪辑，或播放被停）= 提取位移恒 0 而状态机
        // 照常 WALKING → 原地冻结（真机 2026-10-24 遥测实锤）。起步 crossfade
        // 的 0.25s 是合法窗口（isExtractionHealthy 放行步态 overlay 淡入）。
        // 同帧重载步态（fade=0 直切，姿态已是行走无需混合）。
        if (external && locomotionEngine.snapshot().phase != com.neethu.corelib.WalkPhase.IDLE &&
            vrmaEngine?.isExtractionHealthy() != true
        ) {
            val gait = activeGait
            android.util.Log.w(
                "SoulLinkRenderer",
                "gait extraction dead mid-walk (vrma[${vrmaEngine?.debugState() ?: "n/a"}]) — reloading gait",
            )
            if (gait != null && loadVrmaAnimation(gait.clipAssetPath)) {
                playVrmaAnimationInternal(
                    loop = true,
                    speed = walkSpeed / gait.baseSpeed,
                    fadeSeconds = 0f,
                    extractor = gait.extractor,
                )
            }
        }
        val motion = locomotionEngine.update(
            dtSeconds, mat[12], mat[13], mat[14], external, rootHeadingRad(mat),
        )
        // 坑 4 豁免：定姿/hips 拖拽是合法瞬移，resolve 挂起——否则会把躺平在
        // 床上的人推下床。判定源与 startWalk/applyContactPose 的拒绝条件同源
        // （contactPose.isActive）；hips 拖拽中（起步会清账，offset 非零 = 走动
        // 中正在拖）。spawn 落点（setAvatarWorldPosition）与根拖拽直写 root、
        // 不经过下面两个写入点，天然豁免。
        val collisionSuspended = contactPose.isActive || hipsDragOffset.any { it != 0f }
        // §4.3 步骤 3 blocked 检测的本帧账本：两个写入点的指令/实际水平位移
        // 各记一份（外部 gait 模式指令全在写入点②，程序位移模式全在①，合起来
        // 才是全量），提取回灌后一次性喂 blocked 窗口（updateBlockedWalkDetection）。
        var commandedX = 0f
        var commandedZ = 0f
        var actualX = 0f
        var actualZ = 0f
        var frameBlockerId: String? = null
        if (motion != null) {
            rotateRootAroundY(mat, motion.dHeadingRad)
            // ★写入点①（引擎产出位移，坑 3）：setTransform 前过共用过滤组件
            // （坑 12 抽出，多人 AvatarRuntime 同一份）——水平推离+墙滑改写位
            // 移；P1 起同缝产出地面吸附 dy（§4.3 步骤 2/3a/3b，采样点 = 水平
            // 修正后 XZ，feetY 用回灌 dy 后的提议高度）。引擎每帧从 root 矩阵
            // 权威回读（§3.1），修正后下一帧无 desync。
            commandedX = motion.dx
            commandedZ = motion.dz
            val filtered = collisionFilter.filterRootMotion(
                mat, motion.dx, motion.dy, motion.dz,
                suspended = collisionSuspended, grounded = true, dtSeconds = dtSeconds,
            )
            mat[12] = filtered.x
            mat[13] = filtered.y
            mat[14] = filtered.z
            actualX = filtered.actualDx
            actualZ = filtered.actualDz
            if (filtered.blocked) frameBlockerId = filtered.colliderId
            logCollisionBlocked(filtered.blocked, filtered.colliderId, filtered.x, filtered.z)
            tm.setTransform(instance, mat)
            // mode C：起步剪辑播完后步态变速跟随指令速度（提取步长随之缩放）
            if (external && startClipDeadlineNanos == 0L) {
                vrmaEngine?.setPlaybackSpeed(motion.commandedSpeedMps / (activeGait?.baseSpeed ?: 1f))
            }
            updateWalkStallWatchdog(mat)
        } else {
            resetWalkStallWatchdog()
        }
        // 方案 C 回灌：步态/起步剪辑提取的前向位移映到世界。⚠骨骼写入的
        // 位移被 root→hips 链路缩放（renderScale）放大，root 平移列不在放大
        // 链上——补回同样的倍数，剥离与回灌才严格抵消（否则 unit-cube 大
        // 缩放模型上走动速度差一个数量级，真机实测 0.13 m/s 爬行即此因）。
        // 方向用 root 旋转（归一化，剔除 mat 自带缩放/翻转），乘 renderScale。
        val extracted = vrmaEngine?.consumeExtractedForwardDelta() ?: 0f
        if (extracted != 0f && extractionEnabled) {
            vrmaEngine?.extractorForwardDir()?.let { dir ->
                val scale = activeGait?.renderScale ?: 1f
                val step = extracted * scale
                val c0x = mat[0]; val c0z = mat[2]
                val c2x = mat[8]; val c2z = mat[10]
                val l0 = kotlin.math.sqrt(c0x * c0x + c0z * c0z).coerceAtLeast(1e-6f)
                val l2 = kotlin.math.sqrt(c2x * c2x + c2z * c2z).coerceAtLeast(1e-6f)
                val wx = (c0x / l0) * dir[0] * step + (c2x / l2) * dir[2] * step
                val wz = (c0z / l0) * dir[0] * step + (c2z / l2) * dir[2] * step
                // ★写入点②（方案 C 提取回灌，坑 3 原文物化）：跑步/默认步态就是
                // 提取模式，只滤写入点①的话提取位移照样穿模——必须同样过坑 12
                // 共用过滤组件。P1 地面吸附只走写入点①：本写入点 grounded=false
                // 只动 x/z 不动 y——提取步进的落点 y 由下一帧①在同点采样补齐
                // （一帧滞后，被 9Hz 吸附平滑吸收）；悬崖归零同理只护程序位移
                // 路径（现行场景无悬崖，楼梯级差 0.16 ≪ snapDown 0.35 恒在吸附窗内）。
                commandedX += wx
                commandedZ += wz
                val filtered = collisionFilter.filterRootMotion(
                    mat, wx, 0f, wz,
                    suspended = collisionSuspended, grounded = false,
                )
                mat[12] = filtered.x
                mat[14] = filtered.z
                actualX += filtered.actualDx
                actualZ += filtered.actualDz
                if (filtered.blocked) frameBlockerId = filtered.colliderId
                logCollisionBlocked(filtered.blocked, filtered.colliderId, filtered.x, filtered.z)
                tm.setTransform(instance, mat)
            }
        }
        // §4.3 步骤 3（坑 8）：WALKING 中实际位移/指令位移连续 N 帧 < 0.1 =
        // 被场景棱柱顶死 → stopWalk + BLOCKED 归因。碰撞全发生在上面两个
        // 写入点的 resolve 里，账本到齐此刻已完整。
        updateBlockedWalkDetection(commandedX, commandedZ, actualX, actualZ, frameBlockerId)
        // （P1 收编）原「0.9m approach guard：走动中角色逼近静态机位 → 切
        // FOLLOW」已并入导播监督 tick 的距离近档规则（cinematic-camera-
        // feasibility §5 配套小改，CameraDirector.tickSupervision）——此处
        // 不再判，避免双写。Stage 侧 AvatarRuntime 的孪生守卫是另一条驱动
        // 链，本期不动。
        if (locomotionEngine.consumeArrived()) {
            val s = locomotionEngine.snapshot()
            activeGait = null
            // 到达：配置了停步剪辑就播（one-shot 播完自动接管 idle），否则
            // crossfade 淡回 idle（fade=0 时硬切，P1 行为）
            val stopClip = walkStopClip
            if (stopClip != null && loadVrmaAnimation(stopClip.clipAssetPath)) {
                playVrmaAnimationInternal(loop = false, speed = 1f, fadeSeconds = 0f, extractor = null)
            } else {
                stopVrmaAnimation(walkFadeSeconds)
            }
            onWalkFinished?.invoke(com.neethu.corelib.WalkFinished(arrived = true, x = s.x, z = s.z))
        }
    }

    /** 公共 sidecar 条目 → 碰撞世界内部模型（字段一一对应，§4.1 schema）。 */
    private fun SceneColliderSpec.toSceneCollider() = SceneCollider(
        id = id,
        kind = when (kind) {
            SceneColliderKind.WALL -> ColliderKind.WALL
            SceneColliderKind.FURNITURE -> ColliderKind.FURNITURE
            SceneColliderKind.STEP -> ColliderKind.STEP
            SceneColliderKind.PROP -> ColliderKind.PROP
        },
        x = x, y = y, z = z, hx = hx, hz = hz, h = h, yawDeg = yawDeg,
    )

    /** 推离发生时打点（2s 节流）：真机验收「撞床/桌/墙零穿模」的观测缝。 */
    private fun logCollisionBlocked(blocked: Boolean, colliderId: String?, x: Float, z: Float) {
        if (!blocked) return
        val now = System.nanoTime()
        if (now - collisionBlockedLogNanos < 2_000_000_000L) return
        collisionBlockedLogNanos = now
        android.util.Log.i(
            "SoulLinkRenderer",
            "collision blocked by $colliderId at (%.2f, %.2f)".format(x, z),
        )
    }

    /**
     * World-Y rotation composed onto the root: the 3×3 block is left-multiplied
     * by Ry(θ) (column-major, per column), translation column untouched —
     * a turn about the body axis that preserves the unit-cube scale baked
     * into the root matrix. Works identically for VRM 0.x (whose Y-180 flip
     * lives inside the matrix) and VRM 1.0.
     */
    private fun rotateRootAroundY(mat: FloatArray, theta: Float) {
        if (theta == 0f) return
        val c = cos(theta)
        val s = sin(theta)
        for (col in 0..2) {
            val i = col * 4
            val x = mat[i]
            val z = mat[i + 2]
            mat[i] = c * x + s * z
            mat[i + 2] = -s * x + c * z
        }
    }

    // ── 场景交互定姿（坐/躺接触对齐）─────────────────────────────────

    private fun updateContactPose(dtSeconds: Float) {
        val controller = contactPose
        if (!controller.isActive) return
        val asset = modelViewer.asset ?: return
        val tm = modelViewer.engine.transformManager
        val instance = tm.getInstance(asset.root)
        if (instance == 0) return
        val mat = controller.update(dtSeconds) ?: return
        tm.setTransform(instance, mat)
    }

    // ── 防遮挡（墙体自动剖切）────────────────────────────────────────

    /**
     * 翻转闸门（P2 真机验收 3/3 Filament 崩溃修复；P1 单向化 §6.2）：
     * unhide（layerMask/castShadows 位写回显）只允许在「角色静止 + 相机静止」
     * 的稳态发生；hide（消除遮挡方向）经每帧 ≤1 组预算即时放行。崩溃归因与
     * 单向化机理见 OcclusionFlipGate 头注。
     */
    private val occlusionFlipGate = OcclusionFlipGate()

    private fun updateSceneOcclusion(dtSeconds: Float) {
        if (sceneAsset == null || !sceneOcclusion.enabled) return
        // C4 收口:XR 无场景在上一行已短路返回(剖切停用);若未来 XR 挂场景,
        // 检测线自动改用头部位姿
        cameraPoseSource.lookAt(occlusionEye, occlusionTarget, occlusionUp)
        val head = boneAnchor(headEntity, HEAD_FALLBACK_Y)
        val chest = boneAnchor(chestEntity, CHEST_FALLBACK_Y)
        val hips = boneAnchor(hipsEntity, HIPS_FALLBACK_Y)
        occlusionBodyPoints[0][0] = head[0]; occlusionBodyPoints[0][1] = head[1]; occlusionBodyPoints[0][2] = head[2]
        occlusionBodyPoints[1][0] = chest[0]; occlusionBodyPoints[1][1] = chest[1]; occlusionBodyPoints[1][2] = chest[2]
        occlusionBodyPoints[2][0] = hips[0]; occlusionBodyPoints[2][1] = hips[1]; occlusionBodyPoints[2][2] = hips[2]
        // 运动判定：走动中 / 接触定姿过渡中（坐躺 ENTERING）/ 相机 glide 在飞。
        // 定姿 HOLDING（坐着不动）不算运动——稳态坐姿下剖切照常服务。
        val bodyMoving = locomotionEngine.snapshot().phase != com.neethu.corelib.WalkPhase.IDLE ||
            contactPose.snapshot().phase == com.neethu.corelib.ContactPosePhase.ENTERING
        occlusionFlipGate.update(bodyMoving, shotSteering, dtSeconds)
        // P1 单向化接线：gate 挂进控制器——hide 即时放行（运动窗口照常），
        // unhide 仍受稳态闸；每帧 ≤1 组翻转预算在 gate.update 逐帧重置。
        sceneOcclusion.flipGate = occlusionFlipGate
        sceneOcclusion.update(occlusionEye, occlusionBodyPoints, dtSeconds, occlusionFlipGate.flipsAllowed)
    }

    /**
     * Root matrix → locomotion heading (radians). Column 2 IS the belly
     * direction for VRM 1.0, but VRM 0.x's baked Y-180 flip negates it — the
     * engine tracks the belly heading ("heading 0 = +Z toward camera"), so
     * extract with the flip sign.
     */
    private fun rootHeadingRad(mat: FloatArray): Float {
        val sign = if (isVrm0) -1f else 1f
        return atan2(sign * mat[8], sign * mat[10])
    }

    // ── 走动停滞看门狗 ────────────────────────────────────────────────
    // WALKING 相位而净位移≈0（蛇形极限环/提取回灌失效的兜底）：5s 无进展
    // 重发同腿起步（重新对齐朝向 + ease 重爬，即「重发即可」的自动化），
    // 两次重发仍停滞 = 强制到步（walk_state 恢复 IDLE，交互链的
    // awaitStandstill 45s 超时不再整链静默 abort）。位移每帧以 root 矩阵
    // 为权威，看门狗只读不动矩阵，force-arrive 走引擎的 stopWalk 语义。
    //
    // 与 blocked 检测（updateBlockedWalkDetection）的协同（坑 8）：碰撞挡路
    // 走 blocked 的 N 帧位移比，~0.33s 内触发并归因 BLOCKED——远快于本看门狗
    // 的 5s 停滞超时，碰撞场景 gait reload 重试（假重试）恒轮不到；blocked
    // 停步即 walk 结束，本看门狗状态随下一帧 IDLE 自然重置。双重停步不存在：
    // 两路各自只调一次 stopWalk，谁先触发谁停。

    private var stallCheckX = Float.NaN
    private var stallCheckZ = Float.NaN
    private var stallSinceMs = 0L
    private var stallRetries = 0

    // 非收敛断路器（P0 道具验收②r2）：同目标 WALKING 超时强停。看门狗只抓
    // 「原地不动」——围目标振荡（一直在动但到不了）两路都不管,r2 实测 12min
    // 卡死把 FSM pending 拖死。目标一变即重计（摇杆逐帧 re-pin 目标 = 天然
    // 豁免,不影响模拟量持续行走）。
    private var breakerTargetX = Float.NaN
    private var breakerTargetZ = Float.NaN
    private var breakerSinceMs = 0L

    private fun updateWalkStallWatchdog(mat: FloatArray) {
        val snap = locomotionEngine.snapshot()
        if (snap.phase != com.neethu.corelib.WalkPhase.WALKING) {
            resetWalkStallWatchdog()
            return
        }
        val nowMs = SystemClock.elapsedRealtime()
        // 断路器先于停滞判定：目标没变且超时 → 强停（arrived=false 走
        // walkFinished,driver 清腿/FSM 观望解除,自主循环自愈）
        if (breakerSinceMs == 0L || snap.targetX != breakerTargetX || snap.targetZ != breakerTargetZ) {
            breakerTargetX = snap.targetX; breakerTargetZ = snap.targetZ
            breakerSinceMs = nowMs
        } else if (nowMs - breakerSinceMs > WALK_NON_CONVERGENCE_MS) {
            android.util.Log.w(
                "SoulLinkRenderer",
                "walk to (%.2f, %.2f) not converged in %dms — force stop (breaker)"
                    .format(snap.targetX, snap.targetZ, WALK_NON_CONVERGENCE_MS),
            )
            stallCheckX = mat[12]; stallCheckZ = mat[14]; stallSinceMs = nowMs
            stopWalk()
            return
        }
        if (stallCheckX.isNaN()) {
            stallCheckX = mat[12]; stallCheckZ = mat[14]; stallSinceMs = nowMs
            return
        }
        val moved = kotlin.math.hypot((mat[12] - stallCheckX).toDouble(), (mat[14] - stallCheckZ).toDouble())
        if (moved >= 0.15) {
            stallCheckX = mat[12]; stallCheckZ = mat[14]; stallSinceMs = nowMs
            return
        }
        if (nowMs - stallSinceMs < WALK_STALL_TIMEOUT_MS) return
        val target = kotlin.math.hypot(
            (snap.targetX - snap.x).toDouble(), (snap.targetZ - snap.z).toDouble(),
        )
        if (stallRetries < WALK_STALL_MAX_RETRIES && target > LocomotionEngine.ARRIVE_EPS * 2) {
            stallRetries++
            android.util.Log.w(
                "SoulLinkRenderer",
                "walk stalled %.2fm from target for %dms — forcing gait reload (retry %d, vrma[%s])"
                    .format(target, WALK_STALL_TIMEOUT_MS, stallRetries, vrmaEngine?.debugState() ?: "n/a"),
            )
            // 确定性重载（不走 startWalk——它的 sameGaitPlaying 短路会跳过重载，
            // stop 后 idle 自动续播反而掩护死链）：直载步态挂回提取器 + 引擎级
            // 重起步（重对齐朝向）。每帧自愈是第一道防线，这里是保险丝。
            val gait = activeGait ?: walkGait
            if (gait != null && loadVrmaAnimation(gait.clipAssetPath)) {
                playVrmaAnimationInternal(
                    loop = true,
                    speed = walkSpeed / gait.baseSpeed,
                    fadeSeconds = 0f,
                    extractor = gait.extractor,
                )
            }
            locomotionEngine.startWalk(snap.targetX, snap.targetZ, walkSpeed, scenePlacement?.bounds)
        } else {
            android.util.Log.w(
                "SoulLinkRenderer",
                "walk stalled %.2fm from target after %d retries — forcing stop (vrma[%s])"
                    .format(target, stallRetries, vrmaEngine?.debugState() ?: "n/a"),
            )
            stopWalk()
        }
        stallCheckX = mat[12]; stallCheckZ = mat[14]; stallSinceMs = nowMs
    }

    private fun resetWalkStallWatchdog() {
        stallCheckX = Float.NaN
        stallCheckZ = Float.NaN
        stallRetries = 0
        // 相位离场重挂断路器：下一轮 WALKING 首帧经目标比对重新起算（同目标
        // 立即再走不会秒杀——breakerSinceMs=0 视为未武装）
        breakerSinceMs = 0L
    }

    // ── blocked 检测（§4.3 步骤 3，坑 8）──────────────────────────────

    /**
     * 逐帧喂 blocked 窗口（账本来自本帧两个写入点，见 updateLocomotion）：
     * 非 WALKING（TURNING 起步对齐/到达/被门狗重试重启）或手柄/ai_cmd pad
     * 持有走动（driveWalking）都不判定并清窗。触发即 stopWalk(blockerId)——
     * 归因外流走 stopWalk 的 WalkFinished，这里不再另发事件。
     */
    private fun updateBlockedWalkDetection(
        commandedX: Float,
        commandedZ: Float,
        actualX: Float,
        actualZ: Float,
        frameBlockerId: String?,
    ) {
        val snap = locomotionEngine.snapshot()
        // 手柄/ai_cmd pad 豁免（§7.2「玩家就要顶着墙走」）：轴还顶着时 blocked
        // 停步会造成停-走抖动，AI/ai_cmd walk_to 通道才归因。摇杆接管瞬间清窗，
        // 松手 stopWalk 走主动停步语义，无残留误触发。
        if (snap.phase != com.neethu.corelib.WalkPhase.WALKING || driveWalking) {
            blockedWalkWindow.reset()
            return
        }
        blockedWalkWindow.feed(
            kotlin.math.hypot(commandedX, commandedZ),
            kotlin.math.hypot(actualX, actualZ),
            frameBlockerId,
        )?.let { blockerId ->
            android.util.Log.i(
                "SoulLinkRenderer",
                "walk blocked by $blockerId (N-frame displacement ratio) — stop + BLOCKED attribution",
            )
            stopWalk(blockerId = blockerId)
        }
    }

    /**
     * Dolly the camera toward/away from the model.
     * [spreadPx] is expressed in the same units as a two-finger pinch:
     * positive = fingers spread apart = zoom in, negative = zoom out.
     * The scale factor matches GestureDetector's pinch handling
     * (scroll delta = separation change × 0.1).
     */
    fun zoomCamera(spreadPx: Float) {
        cancelShotTransition()
        cameraManipulator.scroll(
            renderSurface.widthPx / 2,
            renderSurface.heightPx / 2,
            -spreadPx * ZOOM_SPEED_PER_PIXEL
        )
    }

    /** Pan the camera laterally, like a two-finger drag of [dxPx]/[dyPx] pixels. */
    fun panCamera(dxPx: Float, dyPx: Float) {
        cancelShotTransition()
        grabCamera(dxPx, dyPx, strafe = true)
    }

    /** Orbit the camera, like a single-finger drag of [yawPx]/[pitchPx] pixels. */
    fun orbitCamera(yawPx: Float, pitchPx: Float) {
        cancelShotTransition()
        grabCamera(yawPx, pitchPx, strafe = false)
    }

    private fun grabCamera(dxPx: Float, dyPx: Float, strafe: Boolean) {
        val cx = renderSurface.widthPx / 2
        val cy = renderSurface.heightPx / 2
        cameraManipulator.grabBegin(cx, cy, strafe)
        cameraManipulator.grabUpdate(cx + dxPx.roundToInt(), cy + dyPx.roundToInt())
        cameraManipulator.grabEnd()
    }

    /** Restore the camera to its initial pose (as when the model was loaded). */
    fun resetCamera() {
        cancelShotTransition()
        cameraManipulator.jumpToBookmark(cameraManipulator.homeBookmark)
    }

    /**
     * Current camera pose: eye position, target position and up vector
     * (each a 3-element array).
     *
     * C4 收口（对视链的根:AvatarController.getCameraLookAt → orchestrator
     * FaceDriver.kt:347 GazeMode.CAMERA 取 eye 看向用户）:手机=Manipulator
     * 原读取（逐位一致）;XR=头部位姿（双眼映射后中点,即看向用户眼睛）。
     */
    fun cameraLookAt(): Triple<FloatArray, FloatArray, FloatArray> {
        val eye = FloatArray(3)
        val target = FloatArray(3)
        val up = FloatArray(3)
        cameraPoseSource.lookAt(eye, target, up)
        return Triple(eye, target, up)
    }

    // ── 头顶锚点与屏幕投影（思考气泡跟随，docs/autonomy-feasibility.md §6.2/§6.3）──

    /**
     * 头顶世界坐标（头骨实体推导，缺骨按比例兜底）；无模型 null。
     * 气泡跟随的世界坐标源——坐/躺姿势变化天然正确（头骨随姿势动）。
     */
    fun headWorldPosition(): FloatArray? {
        if (modelViewer.asset == null) return null
        return boneAnchor(headEntity, HEAD_FALLBACK_Y)
    }

    /**
     * 世界坐标 → 归一化屏幕坐标 `[u, v]`（u 左→右、v 上→下，各 0..1）；
     * 背对相机或视锥外 null（调用方隐藏）。矩阵每帧从 Filament camera 现取
     * （分辨率变化/运镜中天然正确，不缓存）；线程语义同 [cameraLookAt]。
     *
     * C4 收口：手机委托主相机路径（逐位一致）；XR 停用恒 null（头显无 2D
     * 屏幕投影，方案 §5「停用项」，调用方按「视锥外」隐藏，绝不崩）。
     */
    fun projectToScreen(x: Float, y: Float, z: Float): FloatArray? =
        cameraPoseSource.projectToScreen(x, y, z)

    // ── Camera Shots (smooth preset framing) ─────────────────────────────

    /**
     * Glide the camera to a preset [shot] with an exponential smooth-damp —
     * never a hard cut. The look-at point is derived from the model's humanoid
     * bones (head for [CameraShot.CLOSE_UP], chest/hips for the wider shots),
     * so framing adapts to any model and its current animation pose.
     *
     * The shot also acts as a mode: it survives model switches (the freshly
     * loaded character is re-framed) until [clearCameraShot] or a new
     * [setCameraShot]. Any camera touch or programmatic camera call
     * (zoom/pan/orbit/reset) cancels only the in-flight glide.
     */
    fun setCameraShot(shot: CameraShot) {
        // C4 收口:XR 停用为 no-op(头显无 2D 取景概念,方案 §5「停用项」;
        // 手机路径 cinematicShotsEnabled 恒 true,行为逐位不变)
        if (!cameraPoseSource.cinematicShotsEnabled) return
        injectedShotPose = null
        activeShot = shot
        shotSteering = true
        shotDeadlineNanos = System.nanoTime() + SHOT_TIMEOUT_NANOS
        if (shot == CameraShot.FOLLOW) {
            followYawPitch = currentYawPitch()
            // 距离=激活时快照（≥2.5×span 防贴脸）——见 followDistanceMeters 头注
            // 的正反馈事故；每帧回读 currentDist 会把任何一次甩远自锁成永久目标。
            followDistanceMeters = if (modelViewer.asset == null) null else {
                val head = boneAnchor(headEntity, HEAD_FALLBACK_Y)
                val chest = boneAnchor(chestEntity, CHEST_FALLBACK_Y)
                val hips = boneAnchor(hipsEntity, HIPS_FALLBACK_Y)
                val span = dist3(head, hips).coerceIn(0.25f, 1.5f)
                val pivot = ShotSolver.pivotFor(shot, head, chest, hips)
                val (eyeNow, _, _) = cameraLookAt()
                val currentDist = pivot?.let { dist3(eyeNow, it) } ?: 0f
                maxOf(currentDist, 2.5f * span)
            }
        } else {
            followYawPitch = null
            followDistanceMeters = null
        }
    }

    /**
     * 位姿注入重载（cinematic-camera-feasibility §6.1）：steering 目标用
     * [pose] 的 yaw/pitch/distance；pivot 仍每帧收骨骼锚（[updateCameraShot]
     * 里逐帧 [shotPose] 的 pivot 与注入三值合成）。单参重载的旧调用全兼容
     * （回落 shotPose 世界角）。
     */
    fun setCameraShot(shot: CameraShot, pose: SolverShotPose) {
        if (!cameraPoseSource.cinematicShotsEnabled) return
        setCameraShot(shot)
        injectedShotPose = pose
        if (shot == CameraShot.FOLLOW) {
            // 注入接管 FOLLOW 的 yaw/pitch：激活快照不再参与（§4.2 面向角跟拍）。
            followYawPitch = null
        }
    }

    /**
     * Solver 落位入口（导演层/LLM 标签/显式命令共用）：现场收集 SolverInput
     * （骨骼锚、遮挡体集合、bounds/floor/ceiling、faceYaw 权威链）跑
     * [ShotSolver.solve]，成功则注入位姿；无模型/解算失败回落 [setCameraShot]
     * 世界角旧行为。
     */
    fun setCameraShotSolved(shot: CameraShot, followSpeedMps: Float? = null) {
        if (!cameraPoseSource.cinematicShotsEnabled) return
        val pose = solveShotPose(shot, followSpeedMps)
        if (pose != null) setCameraShot(shot, pose) else setCameraShot(shot)
    }

    /** Release the camera-shot mode; the camera stays where it is. */
    fun clearCameraShot() {
        activeShot = null
        shotSteering = false
        followYawPitch = null
        followDistanceMeters = null
        injectedShotPose = null
    }

    /** The last requested shot (camera mode), or `null` when released. */
    fun getActiveCameraShot(): CameraShot? = activeShot

    /** Stops steering toward the shot; keeps it as the current mode. */
    private fun cancelShotTransition() {
        shotSteering = false
        // 手动接管信号（触摸 DOWN / pad look / ai_cmd orbit·pan·zoom·reset 都
        // 收敛到本函数）——导演层 MANUAL 锁存的事件源，见 onManualCameraGrab。
        onManualCameraGrab?.invoke()
    }

    /** Goal pose of a shot, in world space. */
    private class ShotPose(
        val pivot: FloatArray, // look-at point (3)
        val distance: Float,   // eye distance from the pivot
        val yaw: Float,        // orbit angle around Y; 0 = in front of the avatar (rad)
        val pitch: Float,      // eye elevation above the pivot (rad)
    )

    /**
     * Per-frame steering toward the active shot. The manipulator only exposes
     * gesture primitives, so the glide is a closed loop: measure eye/gaze,
     * then burn off a damped fraction (`step`) of the remaining error through
     * those primitives —
     *  1. strafe-pan: translates eye+pivot laterally (⊥ gaze), carrying the
     *     pivot to the shot's look-at bone;
     *  2. orbit: rotates the gaze (yaw/pitch) around the pivot;
     *  3. scroll: dollies along the gaze to the shot distance.
     * The world→pixel conversions mirror camutils' OrbitManipulator math
     * (see the MANIP_* constants); whatever conversion error remains is
     * cleaned up by the feedback over the following frames.
     */
    private fun updateCameraShot(nowNanos: Long) {
        // C4 收口双保险:XR 源 cinematicShotsEnabled=false 时 setCameraShot* 已
        // 不可能置 steering,此处再闸一道(停用态绝不进 Manipulator 闭环)
        if (!cameraPoseSource.cinematicShotsEnabled) return
        if (!shotSteering) return
        val shot = activeShot ?: return
        val follow = shot == CameraShot.FOLLOW
        // 注入合成（§6.1）：pivot 每帧收骨骼锚（shotPose 内现取），yaw/pitch/
        // distance 用 Solver 解算值覆盖——呼吸/微动不脱框，方位不回世界角。
        // P1 验收修复（相机飞出世界，2/2 确定性）：注入三值先过有限性/量级
        // 校验——非法注入（非有限、distance≤0 或 >50m）回落世界角 base，天文
        // 目标不得进闭环。
        val pose = shotPose(shot)?.let { base ->
            val inj = injectedShotPose
            val injSane = inj != null &&
                inj.yawRad.isFinite() && inj.pitchRad.isFinite() &&
                inj.distance.isFinite() && inj.distance > 0f && inj.distance <= 50f
            if (injSane) ShotPose(base.pivot, inj!!.distance, inj.yawRad, inj.pitchRad) else base
        } ?: run { shotSteering = false; return }
        // 爆炸锚点护栏（真机 R2 containment）：目标 pivot 异常（非有限/房间尺度
        // 外 ≥100m）时中止追踪——相机不得被拖去天涯海角；锚点恢复正常后下一帧
        // steering 已停,由后续切镜/重新激活自愈（节流告警定位种子帧）。
        if (pose.pivot.any { !it.isFinite() || abs(it) > 100f }) {
            if (nowNanos - lastSteerAbortLogNanos > 2_000_000_000L) {
                lastSteerAbortLogNanos = nowNanos
                android.util.Log.w(
                    "SoulLinkRenderer",
                    "camera steering aborted: exploded shot pivot %s".format(pose.pivot.toList()),
                )
            }
            shotSteering = false
            onCameraShotInterrupted?.invoke()
            return
        }
        // FOLLOW 跟拍永远"未到位"（主体在动）：跳过超时与到位判定，闭环
        // 持续把 pivot 收向移动中的锚点；阻尼更软防跟随抖动。
        if (!follow && nowNanos > shotDeadlineNanos) {
            android.util.Log.w("SoulLinkRenderer", "Camera shot transition timed out")
            shotSteering = false
            onCameraShotInterrupted?.invoke()
            return
        }
        val w = renderSurface.widthPx
        val h = renderSurface.heightPx
        if (w <= 0 || h <= 0) return
        val dt = ((nowNanos - lastFrameTimeNanos) / 1_000_000_000.0f).coerceIn(0.001f, 0.05f)
        val step = 1f - exp(-dt * (if (follow) FOLLOW_APPROACH_RATE else SHOT_APPROACH_RATE))

        // P1 验收修复（相机飞出世界）：goalEye 终态校验——非有限或越房间尺度
        // （分量 >100m）的目标不进闭环（防病态注入把 eye 带出世界）。
        val goalDir = orbitDirection(pose.yaw, pose.pitch)
        val goalEye = floatArrayOf(
            pose.pivot[0] + goalDir[0] * pose.distance,
            pose.pivot[1] + goalDir[1] * pose.distance,
            pose.pivot[2] + goalDir[2] * pose.distance,
        )
        if (goalEye.any { !it.isFinite() || abs(it) > 100f }) {
            if (nowNanos - lastSteerAbortLogNanos > 2_000_000_000L) {
                lastSteerAbortLogNanos = nowNanos
                android.util.Log.w(
                    "SoulLinkRenderer",
                    "camera steering aborted: exploded goal eye %s".format(goalEye.toList()),
                )
            }
            shotSteering = false
            onCameraShotInterrupted?.invoke()
            return
        }

        // Measure #1 — current eye and gaze.
        val eye = FloatArray(3)
        val target = FloatArray(3)
        val up = FloatArray(3)
        cameraPoseSource.lookAt(eye, target, up)
        // P1-R1 验收修订（逃逸残余）：当前相机态出界（|eye|>100m）时**不再冻结
        // steering**——上轮冻结导致逃逸后自锁死需人工 reset（烤机 940m 滞留）。
        // pan/orbit/scroll 步长均已逐帧 clamp（≤2000px / ±π / ±500），闭环有界
        // 且朝 Solver 合法目标（pivot 周围）定步收敛=自愈；此处仅节流留痕。
        // 重度异常（非有限）同理交闭环处理（normalize 兜底 + clamp 步长有界）。
        if (eye.any { !it.isFinite() || abs(it) > 100f } ||
            target.any { !it.isFinite() || abs(it) > 100f }
        ) {
            if (nowNanos - lastSteerAbortLogNanos > 2_000_000_000L) {
                lastSteerAbortLogNanos = nowNanos
                android.util.Log.w(
                    "SoulLinkRenderer",
                    "camera steering self-heal: camera state out of world eye=%s target=%s — bounded loop recovering".format(
                        eye.toList(), target.toList(),
                    ),
                )
            }
        }
        val gaze = normalize(floatArrayOf(target[0] - eye[0], target[1] - eye[1], target[2] - eye[2]))

        // 1) Strafe pan: lateral (⊥ gaze) correction. camutils moves eye+pivot
        //    by (2·fovTan·D/h) world units per dragged pixel, D = eye→pivot.
        val err = floatArrayOf(goalEye[0] - eye[0], goalEye[1] - eye[1], goalEye[2] - eye[2])
        val along = dot(err, gaze)
        val right = normalize(cross(gaze, WORLD_UP))
        val upward = cross(right, gaze)
        val panD = dist3(eye, pose.pivot).coerceIn(0.3f, 20f)
        val worldPerPixel = 2f * MANIP_FOV_TAN * panD / h
        val panX = -dot(err, right) * step / worldPerPixel
        val panY = -dot(err, upward) * step / worldPerPixel
        if (abs(panX) >= 1f || abs(panY) >= 1f) {
            // 像素 clamp（P1 验收修复）：单帧手势步长有界（≤2000px ≈ 数米），
            // 巨量 err 不得 roundToInt 溢出（Int.MIN/MAX 反向瞬移正反馈）——
            // clamp 后朝目标方向的定步长收敛,天边相机数帧内拉回。
            cameraManipulator.grabBegin(w / 2, h / 2, true)
            cameraManipulator.grabUpdate(
                w / 2 + panX.coerceIn(-MAX_STEER_PAN_PIXELS, MAX_STEER_PAN_PIXELS).roundToInt(),
                h / 2 + panY.coerceIn(-MAX_STEER_PAN_PIXELS, MAX_STEER_PAN_PIXELS).roundToInt()
            )
            cameraManipulator.grabEnd()
        }

        // 2) Orbit: rotate the gaze toward the shot direction. camutils applies
        //    (grabX − x)·orbitSpeed to yaw and (grabY − y)·orbitSpeed to pitch.
        val dTheta = wrapAngle(pose.yaw - atan2(-gaze[0], -gaze[2])) * step
        val dPhi = (pose.pitch - asin((-gaze[1]).coerceIn(-1f, 1f))) * step
        if (abs(dTheta) > 1e-4f || abs(dPhi) > 1e-4f) {
            cameraManipulator.grabBegin(w / 2, h / 2, false)
            cameraManipulator.grabUpdate(
                w / 2 - (dTheta / MANIP_ORBIT_SPEED).roundToInt(),
                h / 2 - (dPhi / MANIP_ORBIT_SPEED).roundToInt()
            )
            cameraManipulator.grabEnd()
        }

        // 3) Scroll: dolly along the (post-orbit) gaze. camutils moves the eye
        //    by gaze·zoomSpeed·(−delta) meters.
        cameraPoseSource.lookAt(eye, target, up)
        val newGaze = normalize(floatArrayOf(target[0] - eye[0], target[1] - eye[1], target[2] - eye[2]))
        val s = dot(
            floatArrayOf(goalEye[0] - eye[0], goalEye[1] - eye[1], goalEye[2] - eye[2]),
            newGaze
        ) * step
        val delta = (-s / MANIP_ZOOM_SPEED).coerceIn(-500f, 500f)
        if (abs(delta) > 1e-3f) {
            cameraManipulator.scroll(w / 2, h / 2, delta)
        }

        // Arrival: every component decays geometrically; stop once the whole
        // pose is within thresholds so gestures work normally again. FOLLOW
        // keeps steering — its subject keeps moving.
        cameraPoseSource.lookAt(eye, target, up)
        val gazeDot = dot(normalize(floatArrayOf(target[0] - eye[0], target[1] - eye[1], target[2] - eye[2])), goalDir)
        if (!follow && dist3(eye, goalEye) < SHOT_ARRIVE_DIST && gazeDot > cos(SHOT_ARRIVE_ANGLE_RAD)) {
            shotSteering = false
            // 到位通知（P1 onArrive）：导演编排「到了再说话」时序的感知缝。
            onCameraShotArrived?.invoke()
        }
    }

    /**
     * World-space pose for [shot], built from the humanoid bones. Distances
     * scale with the head→hips span so any model proportion frames correctly.
     * Bones that fail to resolve fall back to proportional anchors of the
     * normalized rig (feet ≈ −1, head top ≈ +1 around MODEL_CENTER).
     *
     * preset 数值（pivot 插值权重/距离 span/pitch）与 [ShotSolver.presetFor]
     * 同源单点——Solver 注入位姿与本回落路径永不漂移。OVER_SHOULDER 的
     * yaw=38° 是旧世界角语义（注入前行为），只留在本回落路径（Solver 域内
     * OS 走面向弧，不再有固定 38° 偏置）。
     */
    private fun shotPose(shot: CameraShot): ShotPose? {
        if (modelViewer.asset == null) return null
        val head = boneAnchor(headEntity, HEAD_FALLBACK_Y)
        val chest = boneAnchor(chestEntity, CHEST_FALLBACK_Y)
        val hips = boneAnchor(hipsEntity, HIPS_FALLBACK_Y)
        val span = dist3(head, hips).coerceIn(0.25f, 1.5f)
        return when (shot) {
            CameraShot.FOLLOW -> {
                // 跟拍：pivot 骑在移动的身体上（hips 为主）；yaw/pitch 用
                // 激活瞬间的快照（orbit 修正≈0，闭环只做 pan+dolly，相机
                // 不随角色转向甩动）；距离用**激活时快照**（followDistanceMeters
                // ，下限 2.5×span 防贴脸、上限 FOLLOW_MAX_DISTANCE_M 是爆炸
                // 自愈护栏——被异常帧甩远的相机会被拉回主体），从远拉近的
                // 构图突变不存在——只跟随。⚠不得每帧回读 currentDist 作目标
                // 距离（正反馈翻倍失稳，见 followDistanceMeters 头注）。
                val pivot = ShotSolver.pivotFor(shot, head, chest, hips) ?: return null
                val yawPitch = followYawPitch ?: currentYawPitch().also { followYawPitch = it }
                val distance = (followDistanceMeters ?: run {
                    val (eyeNow, _, _) = cameraLookAt()
                    maxOf(dist3(eyeNow, pivot), 2.5f * span)
                }).coerceAtMost(FOLLOW_MAX_DISTANCE_M)
                ShotPose(
                    pivot = pivot,
                    distance = distance,
                    yaw = yawPitch.first,
                    pitch = yawPitch.second.coerceIn(toRadians(-60f), toRadians(60f)),
                )
            }
            else -> {
                val preset = ShotSolver.presetFor(shot) ?: return null
                ShotPose(
                    pivot = ShotSolver.pivotFor(shot, head, chest, hips) ?: return null,
                    distance = preset.distanceSpan * span,
                    yaw = if (shot == CameraShot.OVER_SHOULDER) toRadians(38f) else 0f,
                    pitch = toRadians(preset.pitchDeg),
                )
            }
        }
    }

    /** Current camera orbit angles (yaw around Y, pitch) derived from the gaze. */
    private fun currentYawPitch(): Pair<Float, Float> {
        val (eye, target, _) = cameraLookAt()
        val gaze = normalize(
            floatArrayOf(
                target[0] - eye[0],
                target[1] - eye[1],
                target[2] - eye[2],
            )
        )
        return atan2(-gaze[0], -gaze[2]) to asin((-gaze[1]).coerceIn(-1f, 1f))
    }

    // ── ShotSolver 装配（cinematic-camera-feasibility §4.1/§4.3）──────────

    /**
     * 现场收集 [SolverInput] 跑 [ShotSolver.solve]：骨骼锚 + 相机当前角 +
     * 遮挡体集合（场景 colliders 棱柱保守包世界 AABB + 剖切组 AABB 按显隐态
     * 过滤）+ bounds/floorY/ceilingY + faceYaw 权威链。无模型返回 null。
     */
    private fun solveShotPose(shot: CameraShot, followSpeedMps: Float?): SolverShotPose? {
        if (modelViewer.asset == null) return null
        val head = boneAnchor(headEntity, HEAD_FALLBACK_Y)
        val chest = boneAnchor(chestEntity, CHEST_FALLBACK_Y)
        val hips = boneAnchor(hipsEntity, HIPS_FALLBACK_Y)
        val (camYaw, camPitch) = currentYawPitch()
        // faceYaw 三级权威取值埋点（验收官要求的诊断口）：背半球类故障（面向
        // 半球变背向半球）先看这里——head/hips 骨原始 yaw vs 根 heading 的差
        // 即逐模型轴向常数（±180° 前科），P2 校准表按此填。
        val headYaw = boneWorldYawRad(headEntity)
        val hipsYaw = boneWorldYawRad(hipsEntity)
        val rootHeading = rootHeadingNow()
        var faceYaw = ShotSolver.FaceYaw.resolve(headYaw, hipsYaw, rootHeading, faceYawModelKey)
        val poseKind = solverPoseKind()
        // LYING 的 faceYaw 特源（§4.4 躺姿口径）：水平「面向」无意义，权威取
        // ContactPoseRequest.yawDeg 的脚→头轴（接触契约明文「head points along
        // forward(yawDeg)」，场景资产约定 0=+Z 正转 +X——与 orbit yaw 同约定）。
        // 骨 yaw/根 heading 在躺平矩阵下语义漂移，不作躺姿权威。
        val lieRequest = if (poseKind == PoseKind.LYING) contactPose.activeRequest() else null
        lieRequest?.let { faceYaw = toRadians(it.yawDeg) }
        val bounds = scenePlacement?.bounds
        // LYING 头侧轴向限位（P1-R2 验收⑤，验收官建议 a）：从豁免命中 collider
        // 推床轴（faceYaw 方向）端面——床头板网格高于 collider 盒顶（实测盒顶
        // 0.42、网格更高），眼位「几何出盒」仍被网格物理遮挡；头侧（+faceYaw）
        // 候选 eye 的轴向投影必须留在床垫侧（端面内收 5cm 余量）。
        val lyingExemption = if (poseKind == PoseKind.LYING) contactExemption() else null
        val lyingHeadPlane = if (poseKind == PoseKind.LYING && lieRequest != null &&
            lyingExemption?.colliderId != null
        ) {
            val dirX = sin(faceYaw)
            val dirZ = cos(faceYaw)
            val maxOffset = abs(dirX) * lyingExemption.hx + abs(dirZ) * lyingExemption.hz -
                LYING_PLANE_MARGIN_M
            if (maxOffset > 0f) {
                AxisLimit(dirX, dirZ, lyingExemption.centerX, lyingExemption.centerZ, maxOffset)
            } else {
                null
            }
        } else {
            null
        }
        android.util.Log.i(
            "SoulLinkRenderer",
            "camera solve %s faceYaw=%.1f° (headYaw=%s, hipsYaw=%s, rootHeading=%.1f°, model=%s, calibrated=%s) pivot=(%.2f,%.2f,%.2f) span=%.2f bounds=%s".format(
                shot,
                ShotSolver.toDegrees(ShotSolver.wrapAngle(faceYaw)),
                headYaw?.let { "%.1f°".format(ShotSolver.toDegrees(ShotSolver.wrapAngle(it))) } ?: "none",
                hipsYaw?.let { "%.1f°".format(ShotSolver.toDegrees(ShotSolver.wrapAngle(it))) } ?: "none",
                ShotSolver.toDegrees(ShotSolver.wrapAngle(rootHeading)),
                faceYawModelKey ?: "none",
                (ShotSolver.FaceYaw.calibrationRad(faceYawModelKey) != null).toString(),
                head[0], head[1], head[2],
                dist3(head, hips),
                bounds?.let { "[%.1f,%.1f,%.1f,%.1f]".format(it.minX, it.maxX, it.minZ, it.maxZ) } ?: "none",
            )
        )
        // 锚点量级护栏（真机 R2 锚点/相机爆炸的终端 containment）：锚点读数
        // 非有限或房间尺度外（>100m）时跳过 Solver，回落世界角旧行为——注入
        // 位姿/闭环目标不得被爆炸锚点带飞；埋点已先行落盘供定位种子。
        fun sane(v: FloatArray) = v.all { it.isFinite() && abs(it) < 100f }
        if (!sane(head) || !sane(chest) || !sane(hips)) {
            android.util.Log.w(
                "SoulLinkRenderer",
                "camera solve skipped: exploded bone anchor head=%s chest=%s hips=%s".format(
                    head.toList(), chest.toList(), hips.toList(),
                ),
            )
            return null
        }
        val input = SolverInput(
            shot = shot,
            head = head,
            chest = chest,
            hips = hips,
            poseKind = poseKind,
            faceYawRad = faceYaw,
            // 三拆（P1 验收⑤）：occluders=豁免集（视线遮断）；scoringOccluders=
            // 全量（eye 不进任何 collider 盒 + 打分对床品侵入知情）。
            occluders = solverOccluders(exemptContact = true),
            scoringOccluders = solverOccluders(exemptContact = false),
            roomBounds = scenePlacement?.bounds,
            floorY = sceneCollision.floorY.takeIf { sceneCollision.colliderCount > 0 },
            ceilingY = solverCeilingY(),
            // LYING 的床面估计（§4.2「床面=接触 collider 顶面，拿不到用
            // floorY+0.6」——P1-R1 验收修订：bed 类 collider 常把床头板并入
            // 同一 AABB（dream_bedroom bed 顶 0.42=床头板，床垫面=接触点
            // y=-0.288），「collider 顶」比真实床垫面高 0.7m，把躺姿相机全部
            // 抬到床头板之上（验收 eye y=0.87 高位脚侧的成因）。权威改用
            // **接触点 y**（资产契约即床垫面），collider 顶退为兜底。
            contactSurfaceY = if (poseKind == PoseKind.LYING) {
                lieRequest?.y
                    ?: lyingExemption?.surfaceTopY
                    ?: sceneCollision.floorY.takeIf { sceneCollision.colliderCount > 0 }
                        ?.plus(LYING_SURFACE_FALLBACK_M)
            } else null,
            lyingHeadPlane = lyingHeadPlane,
            currentCameraYawRad = camYaw,
            currentCameraPitchRad = camPitch,
            followSpeedMps = followSpeedMps ?: locomotionEngine.snapshot().speed,
            spanMeters = dist3(head, hips).coerceIn(0.25f, 1.5f),
            viewAspect = if (renderSurface.heightPx > 0) {
                renderSurface.widthPx.toFloat() / renderSurface.heightPx.toFloat()
            } else 16f / 9f,
            face = faceAnchor(),
        )
        return ShotSolver.solve(input)
    }

    /**
     * 姿态分域（ContactPose 快照 → SolverInput.poseKind）：HOLDING/ALIGNING
     * 的 LIE→LYING、SIT HOLDING→SITTING，其余（含过渡相）STANDING。
     *
     * P1 躺/仰判别按骨盆 up 向量（§4.4）：LIE 相位之外再验髋骨 up 列的竖直
     * 分量——躺平（含 ENTERING 翻转过半）才进 LYING 域，防接触状态与实际
     * 体态脱节（根矩阵被外部直写等）时俯拍弧误入。
     */
    private fun solverPoseKind(): PoseKind {
        val snap = contactPose.snapshot()
        return when {
            snap.kind == com.neethu.corelib.ContactKind.LIE &&
                snap.phase in listOf(
                    com.neethu.corelib.ContactPosePhase.ENTERING,
                    com.neethu.corelib.ContactPosePhase.ALIGNING,
                    com.neethu.corelib.ContactPosePhase.HOLDING,
                ) &&
                pelvisLyingFlat() -> PoseKind.LYING
            snap.kind == com.neethu.corelib.ContactKind.SIT &&
                snap.phase == com.neethu.corelib.ContactPosePhase.HOLDING -> PoseKind.SITTING
            else -> PoseKind.STANDING
        }
    }

    /**
     * 骨盆是否躺平：hips 骨世界矩阵 up 列（第 1 列）归一后的竖直分量 <
     * [LYING_UP_Y_MAX]（≈ 离竖直 >60°）。按列自身长度归一，对 renderScale
     * 缩放不敏感。无髋骨（实体未解析）返回 true（按接触状态口径放行）。
     */
    private fun pelvisLyingFlat(): Boolean {
        if (hipsEntity == 0) return true
        val tm = modelViewer.engine.transformManager
        val instance = tm.getInstance(hipsEntity)
        if (instance == 0) return true
        val m = FloatArray(16)
        tm.getWorldTransform(instance, m)
        val len = sqrt(m[1] * m[1] + m[5] * m[5] + m[9] * m[9])
        if (len < 1e-8f) return true
        return abs(m[9] / len) < LYING_UP_Y_MAX
    }

    /** 骨骼世界矩阵的水平 yaw（3 列 x/z 分量，与 orbit/heading 同约定）；无骨 null。 */
    private fun boneWorldYawRad(entity: Int): Float? {
        if (entity == 0) return null
        val tm = modelViewer.engine.transformManager
        val instance = tm.getInstance(entity)
        if (instance == 0) return null
        val m = FloatArray(16)
        tm.getWorldTransform(instance, m)
        return atan2(m[8], m[10])
    }

    /** 根节点当前 heading（[rootHeadingRad] 同式，VRM0 翻转带符号）。 */
    private fun rootHeadingNow(): Float {
        val asset = modelViewer.asset ?: return 0f
        val tm = modelViewer.engine.transformManager
        val instance = tm.getInstance(asset.root)
        if (instance == 0) return 0f
        val m = FloatArray(16)
        tm.getWorldTransform(instance, m)
        return rootHeadingRad(m)
    }

    /**
     * 遮挡体集合（§4.3）：场景 colliders（WALL/FURNITURE/PROP 棱柱，yaw 保守
     * 包成世界 AABB——宁过度避让不穿帮；STEP 楼梯不进集合）+ 剖切组 AABB
     * （已隐藏的墙不算遮挡）。地板不进集合。
     *
     * P1 验收⑤三拆（接触家具豁免的口径细化）：[exemptContact]=true 剔除接触
     * 家具（**视线遮断**用——坐椅不被自椅判挡）；false 为全量（**eye 合法性
     * 与打分可见面积**用——eye 不得进自椅/自床盒，打分对床品侵入知情）。
     */
    private fun solverOccluders(exemptContact: Boolean): List<com.neethu.corelib.camera.Aabb> {
        val out = mutableListOf<com.neethu.corelib.camera.Aabb>()
        val exemptId = if (exemptContact) contactExemption().colliderId else null
        for (c in sceneCollision.colliderSnapshot()) {
            if (c.kind == ColliderKind.STEP) continue
            if (c.id == exemptId) continue
            val yaw = toRadians(c.yawDeg)
            val cosY = abs(cos(yaw))
            val sinY = abs(sin(yaw))
            val halfX = cosY * c.hx + sinY * c.hz
            val halfZ = sinY * c.hx + cosY * c.hz
            out.add(
                com.neethu.corelib.camera.Aabb(
                    min = floatArrayOf(c.x - halfX, c.y, c.z - halfZ),
                    max = floatArrayOf(c.x + halfX, c.y + c.h, c.z + halfZ),
                )
            )
        }
        for ((wMin, wMax) in sceneOcclusion.visibleOccluderAabbs()) {
            out.add(com.neethu.corelib.camera.Aabb(wMin, wMax))
        }
        // 软遮挡体（P1-R2 吊灯缺陷）：未被 collider 覆盖的中等尺寸场景网格
        // （吊灯/壁挂/垂饰）补进 eye 合法性与打分全量集。
        out.addAll(softOccluders())
        return out
    }

    /** 软遮挡体缓存（按场景 asset 代际惰性重建——扫描一次性，解算期只读）。 */
    private var softOccludersCache: List<com.neethu.corelib.camera.Aabb> = emptyList()
    private var softOccludersFor: FilamentAsset? = null

    private fun softOccluders(): List<com.neethu.corelib.camera.Aabb> {
        val asset = sceneAsset ?: return emptyList()
        if (softOccludersFor === asset) return softOccludersCache
        val meshes = sceneOcclusion.scanRenderableWorldAabbs(asset).map {
            com.neethu.corelib.camera.Aabb(it.wMin, it.wMax)
        }
        val colliders = sceneCollision.colliderSnapshot().map { c ->
            val yaw = toRadians(c.yawDeg)
            val cosY = abs(cos(yaw))
            val sinY = abs(sin(yaw))
            val hx = cosY * c.hx + sinY * c.hz
            val hz = sinY * c.hx + cosY * c.hz
            com.neethu.corelib.camera.Aabb(
                min = floatArrayOf(c.x - hx, c.y, c.z - hz),
                max = floatArrayOf(c.x + hx, c.y + c.h, c.z + hz),
            )
        }
        softOccludersCache = SoftOccluderPicker.pick(
            meshes = meshes,
            colliders = colliders,
            managedGroups = sceneOcclusion.allOccluderAabbs().map {
                com.neethu.corelib.camera.Aabb(it.first, it.second)
            },
        )
        softOccludersFor = asset
        android.util.Log.i(
            "SoulLinkRenderer",
            "soft occluders: ${softOccludersCache.size}/${meshes.size} scene meshes",
        )
        return softOccludersCache
    }

    /**
     * 接触家具豁免的反查（[ContactExemption.nearestColliderId]）：坐/躺定姿中
     * 以 ContactPose 锚为锚，从场景 colliders 反查最近的可豁免体 id；非坐躺
     * 或反查不到返回 null（不豁免）。同时把该 collider 顶面作为 LYING 的床面
     * 估计来源（[solveShotPose] 的 contactSurfaceY）。
     */
    private data class ContactExemptionHit(
        val colliderId: String?,
        val surfaceTopY: Float?,
        val centerX: Float = 0f,
        val centerZ: Float = 0f,
        val hx: Float = 0f,
        val hz: Float = 0f,
    )

    private fun contactExemption(): ContactExemptionHit {
        val req = contactPose.activeRequest() ?: return ContactExemptionHit(null, null)
        val colliders = sceneCollision.colliderSnapshot()
        val probes = colliders.map { c ->
            val yaw = toRadians(c.yawDeg)
            val cosY = abs(cos(yaw))
            val sinY = abs(sin(yaw))
            ContactExemption.ColliderProbe(
                id = c.id,
                exemptible = c.kind == ColliderKind.FURNITURE || c.kind == ColliderKind.PROP,
                centerX = c.x,
                centerZ = c.z,
                halfX = cosY * c.hx + sinY * c.hz,
                halfZ = sinY * c.hx + cosY * c.hz,
                topY = c.y + c.h,
            )
        }
        val id = ContactExemption.nearestColliderId(probes, floatArrayOf(req.x, req.y, req.z))
        val hit = id?.let { exempt -> colliders.firstOrNull { it.id == exempt } }
        return ContactExemptionHit(
            colliderId = id,
            surfaceTopY = hit?.let { it.y + it.h },
            centerX = hit?.x ?: 0f,
            centerZ = hit?.z ?: 0f,
            hx = hit?.hx ?: 0f,
            hz = hit?.hz ?: 0f,
        )
    }

    /**
     * 天花板下限来源：墙棱柱顶面的最大值（dream_bedroom 墙顶 2.4m）。没有
     * colliders sidecar 的场景返回 null（不 clamp 天花板，与遮挡集同退化）。
     * 刻意不用剖切 CEILING 组的 AABB 下沿——吊灯装饰会把可用高度压到头部。
     */
    private fun solverCeilingY(): Float? = sceneCollision.colliderSnapshot()
        .filter { it.kind == ColliderKind.WALL }
        .maxOfOrNull { it.y + it.h }

    /** 头→髋 span（渲染层取景同款夹取）；无模型 null。导演层的距离越档判定用。 */
    fun avatarSpanMeters(): Float? {
        if (modelViewer.asset == null) return null
        val head = boneAnchor(headEntity, HEAD_FALLBACK_Y)
        val hips = boneAnchor(hipsEntity, HIPS_FALLBACK_Y)
        return dist3(head, hips).coerceIn(0.25f, 1.5f)
    }

    /** 眼骨查询复用缓冲（faceAnchor 用，避免逐 tick 分配）。 */
    private val faceEyeBuffer = FloatArray(3)

    /**
     * 脸锚点 = 双眼骨中点（P1-R1 验收官建议 a：头心不代表「见脸」，双眼中点
     * 才是）。经 boneSemantics 查 leftEye/rightEye 语义实体（VRM humanoid 映
     * 射，随骨架重建）；单眼缺失退另一眼，双眼缺失 null（调用方退 head）。
     */
    private fun faceAnchor(): FloatArray? {
        val lx = boneSemantics["lefteye"] ?: 0
        val rx = boneSemantics["righteye"] ?: 0
        var got = false
        var fx = 0f; var fy = 0f; var fz = 0f
        if (lx != 0 && resolveBonePosition("lefteye", faceEyeBuffer)) {
            fx = faceEyeBuffer[0]; fy = faceEyeBuffer[1]; fz = faceEyeBuffer[2]; got = true
        }
        if (rx != 0 && resolveBonePosition("righteye", faceEyeBuffer)) {
            if (got) {
                fx = (fx + faceEyeBuffer[0]) / 2f
                fy = (fy + faceEyeBuffer[1]) / 2f
                fz = (fz + faceEyeBuffer[2]) / 2f
            } else {
                fx = faceEyeBuffer[0]; fy = faceEyeBuffer[1]; fz = faceEyeBuffer[2]; got = true
            }
        }
        return if (got) floatArrayOf(fx, fy, fz) else null
    }

    /**
     * 监督 tick 采样帧（cinematic-camera-feasibility §5「相机监督 tick」行，
     * P1）：骨骼锚 + 相机 lookAt + Solver 遮挡集 + 档位距离的现场纯数据快照。
     * 判定纯函数在 [ShotSupervision.evaluate]（JVM 可测），节奏（0.5s tick、
     * 2-tick hysteresis、动作执行）在导演层。无模型/无激活 shot/锚点爆炸
     * 返回 null（本 tick 跳过）。
     */
    fun supervisionSample(): CameraSupervisionSample? {
        val asset = modelViewer.asset ?: return null
        val shot = activeShot ?: return null
        val head = boneAnchor(headEntity, HEAD_FALLBACK_Y)
        val chest = boneAnchor(chestEntity, CHEST_FALLBACK_Y)
        val (eye, target, _) = cameraLookAt()
        val gaze = normalize(
            floatArrayOf(target[0] - eye[0], target[1] - eye[1], target[2] - eye[2]),
        )
        // 脚部世界点 = 根矩阵平移（站姿即地面点；躺姿作代理——全身景别才用）。
        val tm = modelViewer.engine.transformManager
        val rootInstance = tm.getInstance(asset.root)
        if (rootInstance == 0) return null
        val rootMat = FloatArray(16)
        tm.getWorldTransform(rootInstance, rootMat)
        val feet = floatArrayOf(rootMat[12], rootMat[13], rootMat[14])
        val span = avatarSpanMeters() ?: return null
        val tier = if (shot == CameraShot.FOLLOW) {
            ShotSolver.followDistanceSpan(locomotionEngine.snapshot().speed) * span
        } else {
            ShotSolver.presetFor(shot)?.distanceSpan?.times(span) ?: return null
        }
        fun sane(v: FloatArray) = v.all { it.isFinite() && abs(it) < 100f }
        if (!sane(head) || !sane(chest) || !sane(feet) || !sane(eye) ||
            gaze.any { !it.isFinite() }
        ) {
            return null
        }
        val bodyMoving = locomotionEngine.snapshot().phase != com.neethu.corelib.WalkPhase.IDLE ||
            contactPose.snapshot().phase == com.neethu.corelib.ContactPosePhase.ENTERING
        return CameraSupervisionSample(
            shot = shot,
            head = head,
            chest = chest,
            feet = feet,
            eye = eye,
            gaze = gaze,
            aspect = if (renderSurface.heightPx > 0) {
                renderSurface.widthPx.toFloat() / renderSurface.heightPx.toFloat()
            } else 16f / 9f,
            tierDistanceMeters = tier,
            bodyMoving = bodyMoving,
            // 监督 SIGHT 查与 Solver 同口径：接触豁免集（坐椅不被自椅判挡）。
            occluders = solverOccluders(exemptContact = true),
            face = faceAnchor(),
        )
    }

    /**
     * 接触定姿锚点诊断（ai_cmd pose_state 附带，P1-R2 躺姿对位标定数据源）：
     * root/hips/face 世界坐标 + 生效接触目标。无模型 null。
     */
    fun contactAnchorDebug(): String? {
        val asset = modelViewer.asset ?: return null
        val tm = modelViewer.engine.transformManager
        val rootInstance = tm.getInstance(asset.root)
        val root = if (rootInstance != 0) {
            val m = FloatArray(16)
            tm.getWorldTransform(rootInstance, m)
            "%.2f,%.2f,%.2f".format(m[12], m[13], m[14])
        } else {
            "n/a"
        }
        val hips = boneAnchor(hipsEntity, HIPS_FALLBACK_Y)
        val face = faceAnchor()
        val req = contactPose.activeRequest()
        return "anchor_debug: root=($root) hips=(%.2f,%.2f,%.2f) face=%s lieTarget=%s".format(
            hips[0], hips[1], hips[2],
            face?.let { "(%.2f,%.2f,%.2f)".format(it[0], it[1], it[2]) } ?: "none",
            req?.let { "(%.2f,%.2f,%.2f) yaw=%.0f".format(it.x, it.y, it.z, it.yawDeg) } ?: "none",
        )
    }

    /** World position of a bone entity, or a proportional fallback anchor. */
    private fun boneAnchor(entity: Int, fallbackY: Float): FloatArray {
        if (entity != 0) {
            val tm = modelViewer.engine.transformManager
            val instance = tm.getInstance(entity)
            if (instance != 0) {
                val m = FloatArray(16)
                tm.getWorldTransform(instance, m)
                return floatArrayOf(m[12], m[13], m[14])
            }
        }
        return floatArrayOf(MODEL_CENTER[0], MODEL_CENTER[1] + fallbackY, MODEL_CENTER[2])
    }

    // ── Small vector helpers (camera shot driver) ────────────────────────

    private fun dot(a: FloatArray, b: FloatArray): Float =
        a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    private fun cross(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
        a[1] * b[2] - a[2] * b[1],
        a[2] * b[0] - a[0] * b[2],
        a[0] * b[1] - a[1] * b[0],
    )

    private fun dist3(a: FloatArray, b: FloatArray): Float =
        sqrt(
            (a[0] - b[0]) * (a[0] - b[0]) +
                (a[1] - b[1]) * (a[1] - b[1]) +
                (a[2] - b[2]) * (a[2] - b[2])
        )

    /** Unit vector from the pivot toward the eye for orbit angles (θ, φ). */
    private fun orbitDirection(theta: Float, phi: Float): FloatArray =
        floatArrayOf(sin(theta) * cos(phi), sin(phi), cos(theta) * cos(phi))

    /** Wrap [x] into (−π, π]. */
    private fun wrapAngle(x: Float): Float {
        val twoPi = (2.0 * Math.PI).toFloat()
        return ((x + Math.PI.toFloat()) % twoPi + twoPi) % twoPi - Math.PI.toFloat()
    }

    private fun toRadians(deg: Float): Float = (deg * Math.PI / 180.0).toFloat()

    /**
     * Capture the next rendered frame as a [Bitmap]. The callback fires on the
     * render (main) thread once the frame completes; return `false` if no
     * frame is being rendered.
     */
    fun captureNextFrame(onCaptured: (Bitmap) -> Unit): Boolean {
        return if (!isRendering) false else {
            modelViewer.debugGetNextFrameCallback(onCaptured)
            true
        }
    }
}
