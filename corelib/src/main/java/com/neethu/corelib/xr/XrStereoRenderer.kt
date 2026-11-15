package com.neethu.corelib.xr

import android.content.Context
import com.google.android.filament.Camera
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.Fence
import com.google.android.filament.IndirectLight
import com.google.android.filament.LightManager
import com.google.android.filament.RenderTarget
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.Skybox
import com.google.android.filament.SwapChain
import com.google.android.filament.SwapChainFlags
import com.google.android.filament.Texture
import com.google.android.filament.View
import com.google.android.filament.Viewport
import com.google.android.filament.gltfio.AssetLoader
import com.google.android.filament.gltfio.FilamentAsset
import com.google.android.filament.gltfio.ResourceLoader
import com.google.android.filament.gltfio.UbershaderProvider
import com.google.android.filament.utils.KTX1Loader
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.tan

/**
 * XR 立体渲染骨架（docs/xr-openxr-feasibility.md §4.2 C7、§3.1 双 View 多遍、
 * §3.3 路线 A）。corelib 不依赖 OpenXR：宿主（:avatar-xr/:xrapp）把共享 EGL
 * 上下文建出的 [Engine] 与每眼 swapchain 图像的 GL 纹理名喂进来，本类负责
 * 「给我 GL 纹理和位姿，我画进去」。
 *
 * 结构（§3.1 方案 A）：
 * - 两个普通 [View] 共用同一个 [Scene]（灯光/IBL/资产只建一份），各配一台
 *   [Camera]（各自 `setProjection` 非对称 FOV + `setModelMatrix` 眼位姿）；
 * - [Texture.Builder.importTexture] 把 OpenXR swapchain 图像包成 Filament
 *   Texture，配每眼一张共享 DEPTH24 深度纹理组成 [RenderTarget] 池
 *   （眼数 × 每眼图像数，帧间按 acquire 的图像索引取用）；
 * - 色彩路线 A（§3.3）：View 关后处理，线性输出由 sRGB 类 swapchain
 *   （GL_SRGB8_ALPHA8）硬件编码——导入格式跟随协商出的
 *   [swapchainColorFormat]（GL_RGBA8 回退无硬件编码，显式告警）；背景
 *   Skybox (0,0,0,0) + `View.setBlendMode(OPAQUE)`，
 *   预乘 alpha 叠到透视层（层标志由 XR 宿主置 TEXTURE_SOURCE_ALPHA）；
 * - 曝光同步：两眼相机都抄 ModelViewer 默认 `setExposure(16, 1/125, 100)`
 *   （§3.4，与手机端亮度一致；已核实三处同源——上游 1.68.3
 *   filament-utils ModelViewer.kt kAperture/kShutterSpeed/kSensitivity
 *   = 16/1/125/100 于 :131 setExposure，本类 [EXPOSURE_*] 常量 :641-643 用于
 *   :202 双眼相机，C4 的 XrHeadCameraPoseSource.cameraExposure :156-159 返回
 *   同一组值）；
 * - 接影/阴影（C7 完整版，§3.6）：双眼 View 阴影默认**开**
 *   （[shadowCatcherEnabled]，filament View 阴影本就默认开，这里显式钉住为
 *   corelib 口径），接影地面 + 定向影灯由 SoulLinkRenderer 的 XR 帧尾挂进
 *   hostScene（XrShadowCatcherGround，PCF 1024 / 禁 PCSS）；绑定时该开关
 *   同步给地面与影灯，xrapp 可通过启动参数选择开关。
 * - 坐标映射：STAGE 米制 → 世界单位走 [XrWorldMapping]（s=1/k），FOV →
 *   投影走 [XrProjection]（tan(angle)·n），位姿 → 矩阵走 [XrPoseMatrix]。
 *
 * 帧管线（§3.2，主线程）：renderFrame = tick 槽 → 设两眼相机 → beginFrame
 * → render(左) → render(右) → endFrame → flushAndWait（S0 同步等级 ①，GPU
 * 完成才返回，宿主随后才 release swapchain 图像——§3.2 跨上下文同步）。
 *
 * 所有权：本类**不拥有** [Engine]（宿主注入，destroy 引擎由宿主在
 * [destroy] 之后执行）；§10 #9 固定 teardown 序列在 [destroy] 落实——
 * 宿主必须保证本类销毁先于 xrDestroySwapchain。
 */
class XrStereoRenderer(
    private val engine: Engine,
    /** assets 读取上下文（GLB 与内置 IBL 都从 assets 拿）。 */
    private val assetContext: Context,
    /** STAGE 米制 → 世界单位映射（s = 1/k 等身还原；换引用走 [remap]，见属性注）。 */
    mapping: XrWorldMapping,
    /** 日志出口（宿主接 logcat tag=AvatarXR）。 */
    private val log: (String) -> Unit = {},
    /**
     * S0.3（§6）:宿主渲染面（SoulLinkRenderer/ModelViewer 的 Scene，经
     * XrAvatarMount.xrFilamentScene）。非 null = 「真渲染器模式」:双眼 View
     * 渲宿主场景，本类不再自建 Scene/Skybox/IBL/平行光，也不再自建静态 GLB；
     * null = S0.2 自建静态场景。宿主拥有场景生命周期（先 destroy 宿主挂载，
     * 再本类 destroy）。
     */
    val hostScene: Scene? = null,
    /**
     * S0.3:宿主 renderer（XrAvatarMount.xrFilamentRenderer = modelViewer.renderer，
     * §3.2「XR 模式不调 ModelViewer.render()，用 modelViewer.renderer 照常渲」）。
     * beginFrame/render/endFrame 全走它；非 null 时本类不 createRenderer。
     */
    val hostRenderer: Renderer? = null,
    /**
     * 协商出的 swapchain 颜色格式（GL 枚举，宿主经 SessionInfo.colorFormat 传入；
     * xr_swapchain.cpp 选格链 SRGB8_ALPHA8 → RGBA8 → formats[0]）。
     * [attachEyeTargets] 据此选导入内部格式：GL_SRGB8_ALPHA8→SRGB8_A8、
     * GL_RGBA8→RGBA8，其余格式明确 fatal（§3.3 路线 A 色彩链路前提）。
     */
    val swapchainColorFormat: Long = GL_SRGB8_ALPHA8,
    /**
     * C7 完整版（§3.6）：双眼 View 阴影开关 = 接影地面能否显影的总闸（默认
     * **开**——「接触阴影默认改开」的 corelib 落位，对应 xrapp XRFeatureFlags.
     * XR_SHADOW_CATCHER=true）。false = 两眼 setShadowingEnabled(false)（旧
     * 「关双眼阴影」诊断态；影灯 shadow map 一并跳过，接影面片安全隐形）。
     * xrapp 装配侧仍可在 initialize 之后逐 View 后置改写（KNOB 旋钮位）。
     */
    val shadowCatcherEnabled: Boolean = true,
) {

    /** 一只眼的目标池：每张 swapchain 图像一个 importTexture + RenderTarget。 */
    class EyeTargets {
        var width: Int = 0
        var height: Int = 0
        val textures = ArrayList<Texture>()
        val renderTargets = ArrayList<RenderTarget>()
    }

    /**
     * STAGE 米制 → 世界单位映射（s = 1/k 等身还原）。**换引用走 [remap]**（切
     * 模型 k 变化，xrapp 分片2 缝）——帧内所有读点（renderFrame 的
     * mapPoint/mapOrientation/near/far 与数值自检）都是帧内现读本属性，无构造
     * 期固化，整体换引用即全帧生效；不重建 View/RT 池（避免帧内销毁竞态）。
     */
    var mapping: XrWorldMapping = mapping
        private set

    /** 左右眼目标池（attachEyeTargets 填充）。 */
    val eyes: Array<EyeTargets> = arrayOf(EyeTargets(), EyeTargets())

    /**
     * 帧模拟槽（§3.2 主线程 tick 位）：每帧在相机设置之前调用。S0.2 静态
     * GLB 无模拟；S0.3 接 SoulLinkRenderer.tick(frameTimeNanos)。
     */
    var tickHandler: ((frameTimeNanos: Long) -> Unit)? = null

    /**
     * C4 对视缝（docs/xr-openxr-feasibility.md §4.2）：每帧位姿观察者——
     * renderFrame 开头（分段计时 t0 之前，不进 tick/CPU/GPU 任何分段，G5
     * 口径不变）、tick 槽之前调用（主线程）。宿主经 XrAvatarMount.
     * bindStereoRenderer 把它接到 XR 头部位姿源（XRHeadCameraPoseSource），
     * 对视链路/手柄相对方向读到的头部位姿与本帧双眼相机同源同步。
     */
    var onStereoFrame: ((frame: XrStereoFrame) -> Unit)? = null

    /**
     * 跨上下文同步档位（docs/xr-openxr-feasibility.md §10 风险 2 退路②；默认
     * false = 第①级「主线程 flushAndWait」，本类行为逐位不变）。true =
     * renderFrame 不在主线程做 GPU 等待（CPU 段结束即返回，主线程可立刻跑
     * 下一帧的 tick/CPU），GPU 完成等待移交宿主 XR 线程跨线程执行——经
     * [waitForGpuCompletionCrossThread]（`Engine.flushAndWait` = 驱动线程
     * glFinish + CPU Fence；filament 1.68.3 FFence::wait 为 condition_variable
     * 机制，任意线程可等，GPU 完成保证与第①级相同）。
     *
     * 必须与等待器**成对**装配：xrapp XrBrainHost 读
     * XRFeatureFlags.XR_FENCE_PIPELINE_LEVEL 一处决策，同点写入本开关与
     * OpenXrHost.crossThreadGpuWaiter（avatar-xr 装配桥）。只置 true 而等待器
     * 缺失 = GPU 无人等待，属装配错误，装配侧不得出现该组合。
     *
     * teardown 时序约束（档位②硬性）：宿主销毁本类（[destroy]）必须先等 XR
     * 线程离开帧内路径（OpenXrHost.frameActive 归 false，即跨线程 GPU 等待已
     * 出栈）——等待中途销毁 = Filament 资源级未定义并发；[destroyed] @Volatile
     * 只收窄 check-then-act 窗口，挡不住等待中途销毁。OpenXrHost.stop() 已按
     * 「等帧收口 → sink.destroy → join」落实（§10 #9 的 destroy 先于
     * xrDestroySwapchain 不变）。
     */
    @Volatile var deferGpuWaitToXrThread: Boolean = false

    // ── Filament 对象（全部 engine 侧，destroy 按建序逆序释放）──────────────
    private var renderer: Renderer? = null
    private var scene: Scene? = null
    private var skybox: Skybox? = null
    private var indirectLight: IndirectLight? = null
    private var sunEntity: Int = 0
    private var views: Array<View>? = null
    private var cameraEntities: IntArray = IntArray(0)
    private var cameras: Array<Camera>? = null
    private var noWindowSwapChain: SwapChain? = null
    private var depthTextures: Array<Texture?> = arrayOfNulls(2)
    private var assetLoader: AssetLoader? = null
    private var resourceLoader: ResourceLoader? = null
    private var materialProvider: UbershaderProvider? = null
    private var asset: FilamentAsset? = null

    @Volatile private var destroyed = false
    private var numericChecksLogged = 0
    private var poseLogCounter = 0L
    private var renderRequests = 0L
    private var renderedFrames = 0L
    private var beginFrameSkips = 0L
    private var renderStatsStartNanos = 0L
    private var gpuWaitNanos = 0L
    private var gpuWaitFrames = 0L

    // 复用缓冲（帧循环内零分配）
    private val mappedPos = FloatArray(3)
    private val mappedQuat = FloatArray(4)
    private val modelMatrix = DoubleArray(16)
    private val modelMatrixBack = DoubleArray(16)
    private val unmapped = FloatArray(3)

    // ── 构建 ─────────────────────────────────────────────────────────────────

    /**
     * 初始化渲染面（一次）：Renderer、无窗口 SwapChain（beginFrame 锚点，
     * §2.1）、Scene、透明 Skybox、双眼 View/Camera、内置 IBL + 平行光。
     * 必须在 attachEyeTargets 之前调用。
     */
    fun initialize(eyeWidth: Int, eyeHeight: Int) {
        check(!destroyed) { "XrStereoRenderer 已销毁" }
        // S0.3:宿主 renderer 在位（modelViewer.renderer）→ 不再自建
        renderer = (hostRenderer ?: engine.createRenderer()).also {
            // 这里的 SwapChain 只用于离屏绘制；显示节拍由 OpenXR 管理。
            it.displayInfo = Renderer.DisplayInfo().apply { refreshRate = 0f }
        }
        noWindowSwapChain = engine.createSwapChain(
            eyeWidth, eyeHeight, SwapChainFlags.CONFIG_TRANSPARENT)

        scene = if (hostScene != null) {
            log("XrStereoRenderer.initialize(S0.3): 宿主场景接管(不建 Skybox/IBL/灯)")
            hostScene
        } else {
            engine.createScene().also { s ->
                // §3.3 alpha 链路：背景 alpha=0，叠到透视层
                skybox = Skybox.Builder().color(0f, 0f, 0f, 0f).build(engine)
                s.skybox = skybox
                loadBuiltInIbl()?.let {
                    indirectLight = it
                    s.indirectLight = it
                }
                s.addEntity(createSunLight())
            }
        }

        val builtViews = arrayOfNulls<View>(2)
        val builtCameras = arrayOfNulls<Camera>(2)
        cameraEntities = IntArray(2)
        for (eye in 0..1) {
            val view = engine.createView()
            view.scene = scene
            // §3.3 路线 A：关后处理（无 FXAA/TAA/泛光/DOF/AO；MToon 本就 Linear）
            view.isPostProcessingEnabled = false
            // 清屏语义(2026-11-09 修正):View.BlendMode.TRANSLUCENT 在 Filament
            // 里的含义是「不清目标、直接叠画」(为透明覆盖层设计)——用在自定义
            // RT 上导致历史帧永不擦除=叠影(多虚拟人/抖动/无 3dof)与背景被垃圾
            // 盖黑。换 OPAQUE:Filament 每帧用 skybox 色 (0,0,0,0) 覆盖写入
            // (alpha=0 画布),与透视层的合成由 OpenXR 层标志
            // BLEND_TEXTURE_SOURCE_ALPHA 负责,不经过 View blendMode。
            view.blendMode = View.BlendMode.OPAQUE
            view.viewport = Viewport(0, 0, eyeWidth, eyeHeight)
            // C7 完整版（§3.6）：双眼阴影默认开（filament View 默认即开，这里
            // 显式钉住 corelib 口径并受 shadowCatcherEnabled 门控）——接影地面
            // （XrShadowCatcherGround，挂在 hostScene）依赖 View 级阴影开关；
            // false = 影灯不产 shadow map、面片变体回落全透明（安全隐形）。
            view.setShadowingEnabled(shadowCatcherEnabled)
            builtViews[eye] = view

            cameraEntities[eye] = EntityManager.get().create()
            val camera = engine.createCamera(cameraEntities[eye])
            // §3.4 曝光同步：抄 ModelViewer 默认（sunny-16 对齐平行光 100k lux）
            camera.setExposure(EXPOSURE_APERTURE, EXPOSURE_SHUTTER_SPEED_S, EXPOSURE_SENSITIVITY_ISO)
            view.camera = camera
            builtCameras[eye] = camera
        }
        views = builtViews.requireNoNulls()
        cameras = builtCameras.requireNoNulls()
        log("XrStereoRenderer.initialize OK: swapchain=${eyeWidth}x$eyeHeight " +
            "IBL=${indirectLight != null} s=${mapping.metersPerWorldUnit} " +
            "hostScene=${hostScene != null} hostRenderer=${hostRenderer != null} " +
            "eyeShadows=$shadowCatcherEnabled")
    }

    /** 双眼 View（C5 观感设置挂载用:左→右；initialize 之后有效）。 */
    val eyeViews: List<View>
        get() = views?.toList() ?: emptyList()

    /**
     * 挂一眼的 swapchain 图像（C7 RT 池）：每张图像 importTexture →
     * RenderTarget（COLOR=导入纹理，DEPTH=本眼共享 DEPTH24）。图像数 = 池深。
     */
    fun attachEyeTargets(eye: Int, width: Int, height: Int, textureIds: IntArray) {
        check(!destroyed) { "XrStereoRenderer 已销毁" }
        require(eye in 0..1) { "eye 必须是 0/1" }
        check(textureIds.isNotEmpty()) { "textureIds 为空" }
        // 导入格式跟随协商出的 swapchain 颜色格式(§3.3):OpenXR runtime 只对
        // SRGB8_ALPHA8 做 sRGB 解码/编码;回退 GL_RGBA8 时恒用 SRGB8_A8 导入会让
        // 线性写入落进非 sRGB 附件(无硬件编码→画面发暗)。未知格式明确拒绝。
        val importFormat = when (swapchainColorFormat) {
            GL_SRGB8_ALPHA8 -> Texture.InternalFormat.SRGB8_A8
            GL_RGBA8 -> Texture.InternalFormat.RGBA8
            else -> throw IllegalStateException(
                "swapchain 颜色格式 0x${swapchainColorFormat.toString(16)} 不受支持" +
                    "(仅 GL_SRGB8_ALPHA8=0x8C43 / GL_RGBA8=0x8058);拒绝按错误色彩链路导入(§3.3)")
        }
        if (swapchainColorFormat == GL_RGBA8) {
            log("WARN: swapchain 回退 GL_RGBA8(非 sRGB)——线性输出无硬件 sRGB 编码," +
                "画面将偏暗,§3.3 路线 A 前提失效")
        }
        val targets = eyes[eye]
        targets.width = width
        targets.height = height
        // 图像逐帧串行使用，眼内共享一张深度纹理。
        depthTextures[eye] = Texture.Builder()
            .width(width).height(height).levels(1)
            .sampler(Texture.Sampler.SAMPLER_2D)
            .format(Texture.InternalFormat.DEPTH24)
            .usage(Texture.Usage.DEPTH_ATTACHMENT).build(engine)
        for (id in textureIds) {
            val tex = Texture.Builder()
                .width(width).height(height).levels(1)
                .sampler(Texture.Sampler.SAMPLER_2D)
                // 路线 A：sRGB swapchain → 线性写入、硬件 sRGB 编码
                .format(importFormat)
                .usage(Texture.Usage.COLOR_ATTACHMENT or Texture.Usage.SAMPLEABLE)
                .importTexture(id.toLong())
                .build(engine)
            targets.textures.add(tex)
            targets.renderTargets.add(RenderTarget.Builder()
                .texture(RenderTarget.AttachmentPoint.COLOR, tex)
                .texture(RenderTarget.AttachmentPoint.DEPTH, depthTextures[eye]!!)
                .build(engine))
        }
        log("attachEyeTargets[$eye] ${width}x${height} 图像=${textureIds.size} " +
            "swapchain=0x${swapchainColorFormat.toString(16)} import=$importFormat " +
            "RT 池就绪(深度共享 DEPTH24)")
    }

    /**
     * 加载静态 GLB 并放到目标位置（世界单位=米当 s=1）。按包围盒把模型整体
     * 缩放到 [targetHeightMeters] 高、中心移到 [centerXMeters/Y/Z]（面向用户，
     * glTF 模型 +Z 为正面，用户在 +Z 方向看向 −Z）。
     */
    fun loadGlb(
        assetPath: String,
        centerXMeters: Float = 0f,
        centerYMeters: Float = 1.4f,
        centerZMeters: Float = -1.0f,
        targetHeightMeters: Float = 0.5f,
    ) {
        check(!destroyed) { "XrStereoRenderer 已销毁" }
        if (assetLoader == null) {
            val provider = UbershaderProvider(engine)
            materialProvider = provider
            assetLoader = AssetLoader(engine, provider, EntityManager.get())
            resourceLoader = ResourceLoader(engine)
        }
        val buffer = assetContext.assets.open(assetPath).use { input ->
            java.nio.ByteBuffer.wrap(input.readBytes())
        }
        val loaded = assetLoader?.createAsset(buffer)
            ?: throw IllegalStateException("createAsset failed: $assetPath")
        resourceLoader?.loadResources(loaded)
        loaded.releaseSourceData()
        asset = loaded
        scene?.addEntities(loaded.entities)
        scene?.addEntities(loaded.lightEntities)

        // 包围盒 → 等比缩放到目标高度，中心平移到目标点（s=1 时即米制位置）
        val bbox = loaded.boundingBox
        val half = bbox.halfExtent
        val maxHalf = max(max(abs(half[0]), abs(half[1])), abs(half[2]))
        val scale = if (maxHalf > 1e-6f) targetHeightMeters / (2f * maxHalf) else 1f
        val center = bbox.center
        val tm = engine.transformManager
        val rootInst = tm.getInstance(loaded.root)
        require(rootInst != 0) { "GLB root 无 TransformManager 组件: $assetPath" }
        val mat = FloatArray(16).apply {
            this[0] = scale; this[5] = scale; this[10] = scale; this[15] = 1f
            this[12] = centerXMeters - center[0] * scale
            this[13] = centerYMeters - center[1] * scale
            this[14] = centerZMeters - center[2] * scale
        }
        tm.setTransform(rootInst, mat)
        log("loadGlb OK: $assetPath entities=${loaded.entities.size} " +
            "bbox=[%.2f,%.2f,%.2f] scale=%.3f → 中心(%.2f,%.2f,%.2f)m".format(
                half[0], half[1], half[2], scale, centerXMeters, centerYMeters, centerZMeters))
    }

    // ── 切模型映射重算（xrapp 分片2 缝;主线程,加载窗口帧闸关闭期调用）────────

    /**
     * 整体换引用重算映射（切模型 k 变化）:宿主新建 [XrWorldMapping]（继承旧
     * placement/world 原点,k=新模型实测 hipsRenderScaleK）传入,本方法只换
     * [mapping] 引用——帧内读点全部现读该属性,下一帧即按新 s 取近远平面与
     * 位姿映射;**不重建** View/RT 池（View/RenderTarget 与 swapchain 图像绑定,
     * 帧内销毁重建 = 竞态面）。调用纪律:主线程,且加载窗口帧闸关闭期
     * （sink==null,renderFrame 不在跑）;换引用后宿主负责重绑头部位姿源
     * （XrAvatarMount.bindStereoRenderer,位姿源持旧 mapping 引用）。
     */
    fun remap(newMapping: XrWorldMapping) {
        check(!destroyed) { "XrStereoRenderer 已销毁" }
        mapping = newMapping
        log("XrStereoRenderer.remap: k=${newMapping.unitCubeScaleK} " +
            "s=${newMapping.metersPerWorldUnit} (切换模型映射重算,引用已换)")
    }

    // ── 帧管线（主线程）─────────────────────────────────────────────────────

    /**
     * 渲一帧（§3.2 主线程段）：tick 槽 → 两眼相机（映射+投影）→ beginFrame
     * → render(左) → render(右) → endFrame → flushAndWait（第①级，默认）。
     * 返回分段耗时；调用方（XR 线程）拿到返回后才能 release swapchain 图像。
     * 第②级（[deferGpuWaitToXrThread]=true）：endFrame 即返回（GPU 等待移交
     * XR 线程，[waitForGpuCompletionCrossThread]），返回的 gpuNs=0（主线程侧
     * 无 GPU 等待），栅栏等待记入宿主「主线程等待」分段——G5 分段结构不变。
     */
    fun renderFrame(frame: XrStereoFrame): XrRenderTimings {
        if (destroyed) return XrRenderTimings(0, 0, 0, 0)
        val cams = cameras ?: return XrRenderTimings(0, 0, 0, 0)
        val rend = renderer ?: return XrRenderTimings(0, 0, 0, 0)
        val swapChain = noWindowSwapChain ?: return XrRenderTimings(0, 0, 0, 0)
        val vs = views ?: return XrRenderTimings(0, 0, 0, 0)
        val leftTargets = eyes[0].renderTargets
        val rightTargets = eyes[1].renderTargets
        require(frame.leftImageIndex in leftTargets.indices &&
            frame.rightImageIndex in rightTargets.indices) {
            "XR 图像索引越界: ${frame.leftImageIndex}/${frame.rightImageIndex}, " +
                "池大小=${leftTargets.size}/${rightTargets.size}"
        }
        // C4:头部位姿喂入先于 tick 槽(tick 内的驱动轴消费与对视链路读到的
        // 是本帧位姿);放在 t0 之前,不进任何分段(G5 口径不变)
        onStereoFrame?.invoke(frame)
        val t0 = System.nanoTime()
        tickHandler?.invoke(frame.frameTimeNanos)
        val t1 = System.nanoTime()

        for (eye in 0..1) {
            val pose = if (eye == 0) frame.leftPose else frame.rightPose
            val fBase = eye * 4
            // fovs 布局 [aL, aR, aD, aU]；XrFov 构造序 (L, R, U, D)
            val fov = XrFov(
                frame.fovs[fBase + 0], frame.fovs[fBase + 1],
                frame.fovs[fBase + 3], frame.fovs[fBase + 2],
            )
            // §3.4 映射：STAGE 米制 → 世界单位
            mapping.mapPoint(pose[0], pose[1], pose[2], mappedPos)
            mapping.mapOrientation(pose[3], pose[4], pose[5], pose[6], mappedQuat)
            XrPoseMatrix.poseToColumnMajor(
                mappedPos[0], mappedPos[1], mappedPos[2],
                mappedQuat[0], mappedQuat[1], mappedQuat[2], mappedQuat[3], modelMatrix)
            cams[eye].setModelMatrix(modelMatrix)
            // §3.1 非对称投影：tan(angle)·n；近远平面按 s 换算（§3.4）
            val near = mapping.nearPlaneWorldUnits()
            val far = mapping.farPlaneWorldUnits()
            val frustum = XrProjection.frustumAtNear(fov, near)
            cams[eye].setProjection(
                Camera.Projection.PERSPECTIVE,
                frustum.left.toDouble(), frustum.right.toDouble(),
                frustum.bottom.toDouble(), frustum.top.toDouble(),
                near.toDouble(), far.toDouble())
            // 位姿跟踪判别打点(约每秒 1 条,左眼):STAGE 原始位姿 → 映射后世界位姿 →
            // 实际写入相机的平移列。用户前后移动时这三段都应随之变化;
            // 「近大远小消失」定位用(2026-11-09)。
            if (eye == 0) {
                poseLogCounter++
                if (poseLogCounter % 72 == 1L) {
                    android.util.Log.i("AvatarXR",
                        "EYEPOSE #%d: stage=(%.3f,%.3f,%.3f) world=(%.3f,%.3f,%.3f) camT=(%.3f,%.3f,%.3f)"
                            .format(poseLogCounter, pose[0], pose[1], pose[2],
                                mappedPos[0], mappedPos[1], mappedPos[2],
                                modelMatrix[12], modelMatrix[13], modelMatrix[14]))
                }
            }
        }
        val t2 = System.nanoTime()

        renderRequests++
        vs[0].renderTarget = leftTargets[frame.leftImageIndex]
        vs[1].renderTarget = rightTargets[frame.rightImageIndex]
        var t3 = t2
        try {
            // Filament 1.68.3 允许忽略 beginFrame 的跳帧建议并继续 render/endFrame。
            // acquired 图像必须用当前位姿重绘；跳过绘制却提交新的 projection pose
            // 会把旧图像错配到新位姿，即使 OpenXR 自己报满帧也会抖动。
            if (!rend.beginFrame(swapChain, frame.frameTimeNanos)) {
                beginFrameSkips++
                if (beginFrameSkips <= 3L) {
                    log("XR_RENDER_FORCED: frame=${frame.frameIndex} " +
                        "images=${frame.leftImageIndex}/${frame.rightImageIndex} " +
                        "beginFrame=false (drawing both acquired images)")
                }
            }
            try {
                rend.render(vs[0])
                rend.render(vs[1])
            } finally {
                rend.endFrame()
            }
        } finally {
            t3 = System.nanoTime()
            // Filament 的 Fence 只同步主线程与驱动线程（CPU 命令已发出），不等
            // GPU。共享 EGLContext 的 OpenXR release 无法补上另一上下文的等待。
            // 第①级（默认）：flushAndWait 先在 Filament 驱动线程执行 finish
            // （OpenGL=glFinish），再等待 CPU Fence；返回成功才允许宿主 release
            // 并提交本帧。渲染异常时也先排空可能已写入一只眼的 GPU 命令，再向
            // 宿主报失败。
            // 第②级（§10 #2 退路②，deferGpuWaitToXrThread=true）：此处不做 GPU
            // 等待——CPU 段（endFrame）结束即返回，主线程让给下一帧；GPU 完成
            // 等待由宿主 XR 线程经 waitForGpuCompletionCrossThread 执行（等待
            // 失败/渲染异常都由宿主把该帧按未渲染降级为透视，等待本身在宿主
            // release 之前，GPU 完成保证不变）。
            if (!deferGpuWaitToXrThread) {
                check(engine.flushAndWait(Fence.WAIT_FOR_EVER)) {
                    "Filament GPU completion failed; XR projection must not be submitted"
                }
            }
        }
        val t4 = System.nanoTime()
        renderedFrames++
        gpuWaitNanos += t4 - t3
        gpuWaitFrames++
        if (renderStatsStartNanos == 0L) renderStatsStartNanos = t0
        if (t4 - renderStatsStartNanos >= 5_000_000_000L) {
            log("XR_RENDER_STATS: requested=$renderRequests rendered=$renderedFrames " +
                "beginFrameFalse=$beginFrameSkips frame=${frame.frameIndex} " +
                "gpuFinishAvgMs=%.2f".format(gpuWaitNanos.toDouble() / gpuWaitFrames / 1e6))
            renderStatsStartNanos = t4
            gpuWaitNanos = 0L
            gpuWaitFrames = 0L
        }

        if (numericChecksLogged < NUMERIC_CHECK_FRAMES) {
            numericChecksLogged++
            runNumericChecks(frame, runIndex = numericChecksLogged)
        }
        return XrRenderTimings(t1 - t0, t2 - t1, t3 - t2, t4 - t3, rendered = true)
    }

    /**
     * 等级②（§10 #2 退路②）：宿主 **XR 线程** 调用的跨线程 GPU 完成等待。
     * `Engine.flushAndWait` = 先向命令流排入驱动线程 finish（glFinish），再等
     * CPU Fence——filament 1.68.3 的 FFence::wait 是 condition_variable 机制
     * （FEngine::signalFence 由驱动线程在命令流中发出、waitFence 在
     * mFenceLock/mFenceCondition 上等待），等待与发出分离，任意线程可等；
     * 第①级的 flushAndWait 本就从无 GL 上下文的 Android 主线程调用（S0 真机
     * +三轮冒烟验证同一机制），本方法只是把等待线程换成持有 C1 上下文的 XR
     * 线程，GL 层无新调用。
     *
     * 返回 false = 渲染器已销毁（teardown 竞态）或引擎报错——宿主必须把该帧
     * 按未渲染处理（只交透视），绝不带病提交投影层。
     */
    fun waitForGpuCompletionCrossThread(): Boolean {
        if (destroyed) return false
        return try {
            engine.flushAndWait(Fence.WAIT_FOR_EVER)
        } catch (t: Throwable) {
            log("等级②跨线程 GPU 等待异常（本帧按未渲染降级）: ${t.message}")
            false
        }
    }

    // ── 数值断言（§7 G3 的数值面：位姿/投影/映射正确性）────────────────────
    // 首帧起跑 NUMERIC_CHECK_FRAMES 帧，每帧左右眼各查 5 项，PASS/FAIL 全量
    // 打到宿主日志（tag=AvatarXR）。主观「无游泳感」不在此列（用户判）。

    /**
     * 装配期自检（不依赖会话 VISIBLE）：用合成帧（代表性格对称 FOV ±48°、
     * 瞳距 0.064m 的两眼位姿）跑同一套数值断言并打日志。宿主在
     * attachEyeTargets/loadGlb 之后调用；真机未佩戴时也能取得数值证据。
     * 返回全部断言是否通过。
     */
    fun selfTest(): Boolean {
        check(!destroyed) { "XrStereoRenderer 已销毁" }
        val half = kotlin.math.PI.toFloat() / 180f * 48f
        val fovs = floatArrayOf(-half, half, -half, half, -half, half, -half, half)
        val synthetic = XrStereoFrame(
            frameIndex = 0,
            frameTimeNanos = 0L,
            leftPose = floatArrayOf(-0.032f, 1.5f, 0f, 0f, 0f, 0f, 1f),
            rightPose = floatArrayOf(0.032f, 1.5f, 0f, 0f, 0f, 0f, 1f),
            fovs = fovs,
            leftImageIndex = 0,
            rightImageIndex = 0,
        )
        runNumericChecks(synthetic, runIndex = 0)
        return lastChecksAllPassed
    }

    private var lastChecksAllPassed = true

    private var currentRunIndex = 0

    private fun runNumericChecks(frame: XrStereoFrame, runIndex: Int) {
        val cams = cameras
        if (cams == null) {
            log("NUMERIC-CHECK f=$runIndex 跳过:相机未初始化")
            return
        }
        currentRunIndex = runIndex
        lastChecksAllPassed = true
        val near = mapping.nearPlaneWorldUnits()
        val far = mapping.farPlaneWorldUnits()
        for (eye in 0..1) {
            val pose = if (eye == 0) frame.leftPose else frame.rightPose
            val fBase = eye * 4
            val aL = frame.fovs[fBase + 0]; val aR = frame.fovs[fBase + 1]
            val aD = frame.fovs[fBase + 2]; val aU = frame.fovs[fBase + 3]

            // ① 投影：frustumAtNear 必须 == tan(angle)·n（独立重算对拍）
            val l = tan(aL) * near; val r = tan(aR) * near
            val b = tan(aD) * near; val t = tan(aU) * near
            val fr = XrProjection.frustumAtNear(XrFov(aL, aR, aU, aD), near)
            check(eye, "投影 tan·n",
                abs(fr.left - l) < 1e-5 && abs(fr.right - r) < 1e-5 &&
                    abs(fr.bottom - b) < 1e-5 && abs(fr.top - t) < 1e-5,
                "l=%.4f r=%.4f b=%.4f t=%.4f (n=%.3f)".format(l, r, b, t, near))

            // ② 近远平面：n=0.05/s、f=100/s（§3.4）
            check(eye, "近平面 0.05/s",
                abs(near - 0.05f / mapping.metersPerWorldUnit) < 1e-6, "n=%.4f".format(near))
            check(eye, "远平面 100/s",
                abs(far - 100f / mapping.metersPerWorldUnit) < 1e-4, "f=%.3f".format(far))

            // ③ 映射往返：unmap(map(p)) ≈ p（米）
            mapping.mapPoint(pose[0], pose[1], pose[2], mappedPos)
            mapping.unmapPoint(mappedPos[0], mappedPos[1], mappedPos[2], unmapped)
            check(eye, "映射往返",
                abs(unmapped[0] - pose[0]) < 1e-4 && abs(unmapped[1] - pose[1]) < 1e-4 &&
                    abs(unmapped[2] - pose[2]) < 1e-4,
                "(%.3f,%.3f,%.3f)m→(%.3f,%.3f,%.3f)u→往返Δ(%.2e,%.2e,%.2e)m".format(
                    pose[0], pose[1], pose[2], mappedPos[0], mappedPos[1], mappedPos[2],
                    unmapped[0] - pose[0], unmapped[1] - pose[1], unmapped[2] - pose[2]))

            // ④ 相机模型矩阵 set→get 回读：平移列 == 映射后位置（world-from-eye 落位）
            val cam = cams[eye]
            mapping.mapOrientation(pose[3], pose[4], pose[5], pose[6], mappedQuat)
            XrPoseMatrix.poseToColumnMajor(
                mappedPos[0], mappedPos[1], mappedPos[2],
                mappedQuat[0], mappedQuat[1], mappedQuat[2], mappedQuat[3], modelMatrix)
            cam.setModelMatrix(modelMatrix)
            cam.getModelMatrix(modelMatrixBack)
            check(eye, "相机矩阵平移列",
                abs(modelMatrixBack[12] - mappedPos[0]) < 1e-3 &&
                    abs(modelMatrixBack[13] - mappedPos[1]) < 1e-3 &&
                    abs(modelMatrixBack[14] - mappedPos[2]) < 1e-3,
                "set=(%.3f,%.3f,%.3f)u get=(%.3f,%.3f,%.3f)u".format(
                    mappedPos[0], mappedPos[1], mappedPos[2],
                    modelMatrixBack[12], modelMatrixBack[13], modelMatrixBack[14]))

            // ⑤ 视口/混合模式/RT 池（渲染面状态；RT 逐帧挂载,这里查池非空）
            val vs = views!!
            val viewportOk = vs[eye].viewport.width == eyes[eye].width &&
                vs[eye].viewport.height == eyes[eye].height
            val blendOk = vs[eye].blendMode == View.BlendMode.OPAQUE
            val rtOk = vs[eye].renderTarget != null || eyes[eye].renderTargets.isNotEmpty()
            check(eye, "视口/混合/RT", viewportOk && blendOk && rtOk,
                "viewport=%dx%d blend=%s rt=%s(池=%d)".format(
                    vs[eye].viewport.width, vs[eye].viewport.height,
                    vs[eye].blendMode, if (rtOk) "就绪" else "空",
                    eyes[eye].renderTargets.size))
        }
        // ⑥ 瞳距（世界单位→米，×s）：两眼位置距离应落人眼范围
        mapping.mapPoint(frame.leftPose[0], frame.leftPose[1], frame.leftPose[2], mappedPos)
        val lx = mappedPos[0]; val ly = mappedPos[1]; val lz = mappedPos[2]
        mapping.mapPoint(frame.rightPose[0], frame.rightPose[1], frame.rightPose[2], mappedPos)
        val dx = mappedPos[0] - lx; val dy = mappedPos[1] - ly; val dz = mappedPos[2] - lz
        val ipdWorld = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
        val ipdMeters = mapping.worldUnitsToMeters(ipdWorld)
        check(2, "瞳距 1/s", ipdMeters in 0.05f..0.09f,
            "世界=%.4fu 米=%.4fm".format(ipdWorld, ipdMeters))
    }

    private fun check(eye: Int, name: String, pass: Boolean, detail: String) {
        if (!pass) lastChecksAllPassed = false
        log("NUMERIC-CHECK f=%d eye=%s %s: %s (%s)".format(
            currentRunIndex, if (eye == 2) "双" else eye.toString(),
            if (pass) "PASS" else "FAIL", name, detail))
    }

    // ── 灯光/IBL ─────────────────────────────────────────────────────────────

    /** 平行光（sunny-16：100k lux 对齐曝光 16/1/125/100）。S0.2 不开投影。 */
    private fun createSunLight(): Int {
        sunEntity = EntityManager.get().create()
        LightManager.Builder(LightManager.Type.DIRECTIONAL)
            .color(1.0f, 0.98f, 0.95f)
            .intensity(SUN_INTENSITY_LUX)
            .direction(0.4f, -0.7f, 0.6f)  // 右上前方打向模型
            .castShadows(false)            // S0.2 无接影地面；S0.3 开
            .build(engine, sunEntity)
        return sunEntity
    }

    /** corelib 内置 IBL（与手机端同款 default_env.ktx）；失败仅降级为平行光。 */
    private fun loadBuiltInIbl(): IndirectLight? = try {
        val buffer = assetContext.assets.open(BUILT_IN_IBL).use { input ->
            java.nio.ByteBuffer.wrap(input.readBytes())
        }
        val bundle = KTX1Loader.createIndirectLight(engine, buffer)
        val light = bundle.indirectLight ?: return null
        light.intensity = IBL_INTENSITY
        light
    } catch (t: Throwable) {
        log("内置 IBL 加载失败（降级平行光）: ${t.message}")
        null
    }

    // ── 销毁（§10 #9 固定顺序）──────────────────────────────────────────────
    // 宿主（:avatar-xr OpenXrHost.stop）必须在 xrDestroySwapchain 之前先调本方法。

    fun destroy() {
        if (destroyed) return
        destroyed = true
        asset?.let { assetLoader?.destroyAsset(it) }
        asset = null
        assetLoader?.destroy(); assetLoader = null
        // destroy() 是释放 ResourceLoader native peer 的唯一途径(无 finalize),
        // 只置空不销毁则 S0.2 静态路径每次 teardown 泄漏 loader
        resourceLoader?.destroy(); resourceLoader = null
        materialProvider?.destroy(); materialProvider = null
        for (eye in 0..1) {
            for (rt in eyes[eye].renderTargets) engine.destroyRenderTarget(rt)
            eyes[eye].renderTargets.clear()
            for (tex in eyes[eye].textures) engine.destroyTexture(tex)
            eyes[eye].textures.clear()
            depthTextures[eye]?.let { engine.destroyTexture(it) }
            depthTextures[eye] = null
        }
        views?.let { for (v in it) engine.destroyView(v) }
        views = null
        for (e in cameraEntities) if (e != 0) engine.destroyCameraComponent(e)
        cameraEntities = IntArray(0)
        cameras = null
        sunEntity.let { if (it != 0) EntityManager.get().destroy(it) }
        sunEntity = 0
        indirectLight?.let { engine.destroyIndirectLight(it) }
        indirectLight = null
        skybox?.let { engine.destroySkybox(it) }
        skybox = null
        // S0.3:宿主场景/renderer 归宿主（XrAvatarMount.destroy 先于本方法）
        if (hostScene == null) {
            scene?.let { engine.destroyScene(it) }
        }
        scene = null
        noWindowSwapChain?.let { engine.destroySwapChain(it) }
        noWindowSwapChain = null
        if (hostRenderer == null) {
            renderer?.let { engine.destroyRenderer(it) }
        }
        renderer = null
        log("XrStereoRenderer.destroy 完成(Filament 侧先于 XR swapchain 销毁)")
    }

    companion object {
        /** GL_SRGB8_ALPHA8:xr_swapchain.cpp 选格链第一顺位(§3.3 路线 A 硬件 sRGB 编码前提)。 */
        const val GL_SRGB8_ALPHA8 = 0x8C43L

        /** GL_RGBA8:runtime 回退的非 sRGB 格式(无硬件 sRGB 编码,导入走 RGBA8)。 */
        const val GL_RGBA8 = 0x8058L

        /** §3.4 曝光同步常量:两眼相机抄 ModelViewer 默认(sunny-16 对齐 100k lux;
         *  C4 的 XR 头部位姿源 cameraExposure 返回同一组值,与手机端亮度一致)。 */
        const val EXPOSURE_APERTURE = 16f
        const val EXPOSURE_SHUTTER_SPEED_S = 1f / 125f
        const val EXPOSURE_SENSITIVITY_ISO = 100f

        /** corelib 内置 IBL（与手机端 AvatarConfig.BUILT_IN_IBL 同源同文件）。 */
        const val BUILT_IN_IBL = "corelib/default_env.ktx"

        /** sunny-16：f/16 + 1/125s + ISO100 下太阳直射 ≈ 100k lux（§3.4 曝光对齐）。 */
        const val SUN_INTENSITY_LUX = 100_000f

        /** IBL 强度（ModelViewer 默认口径 100k/π）。 */
        const val IBL_INTENSITY = 100_000f / 3.14159265f

        /** 数值断言连跑帧数（首 3 帧，覆盖首帧位姿/FOV 全形态）。 */
        const val NUMERIC_CHECK_FRAMES = 3
    }
}
