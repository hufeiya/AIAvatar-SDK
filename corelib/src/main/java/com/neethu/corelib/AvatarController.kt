package com.neethu.corelib

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.neethu.corelib.internal.SoulLinkRenderer
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.atan2

/**
 * Primary API surface for controlling a 3D avatar.
 *
 * `AvatarController` acts as the bridge between your UI layer and the
 * underlying Filament rendering engine. It exposes:
 * - **[state]** — an observable [StateFlow] of [AvatarState] for reactive UI.
 * - **[loadModel]** — to load a VRM/GLB model from assets.
 * - **[applyBehavior]** — to trigger animations and blend shapes.
 * - **[playAnimation]** / **[stopAnimation]** — convenience animation controls.
 *
 * ## Usage
 * ```kotlin
 * val controller = rememberAvatarController()
 * val state by controller.state.collectAsState()
 *
 * AvatarView(
 *     controller = controller,
 *     config = AvatarConfig(iblPath = "studio.ktx")
 * )
 *
 * // Load a model after the view is attached
 * LaunchedEffect(Unit) {
 *     controller.loadModel("avatar.vrm")
 * }
 *
 * // Later, play an animation
 * controller.playAnimation(index = 0, loop = true)
 * ```
 *
 * Obtain an instance via [rememberAvatarController] inside a Composable scope.
 */
class AvatarController : AvatarActor {

    // ── Observable State ─────────────────────────────────────────────────

    private val _state = MutableStateFlow<AvatarState>(AvatarState.Idle)

    /**
     * The current state of the avatar.
     *
     * Collect this in Compose via `controller.state.collectAsState()` to
     * build reactive UI that responds to loading, ready, or error states.
     */
    val state: StateFlow<AvatarState> = _state.asStateFlow()

    private val _fps = MutableStateFlow(0)

    /**
     * Live frame rate measured by the renderer, updated twice a second.
     * `0` while no view is attached or rendering has not started yet.
     * Whether the UI displays it is controlled by
     * [AvatarRenderSettings.showFps].
     */
    val fps: StateFlow<Int> = _fps.asStateFlow()

    /** Observe mobile renderer ticks with a valid surface. Call from the main thread. */
    fun setFrameTimingListener(listener: ((frameTimeNanos: Long, workTimeNanos: Long) -> Unit)?) {
        renderer?.onFrameTiming = listener
    }

    private val _detectedRenderMode = MutableStateFlow<RenderMode?>(null)

    /** 已挂载配饰的稳定观测流（渲染器回调中继；模型重载清空）。 */
    private val _accessories =
        MutableStateFlow<List<com.neethu.corelib.accessory.AccessoryState>>(emptyList())

    /** Walk-finished events relayed from the renderer (see [walkFinished]). */
    private val _walkFinished = MutableSharedFlow<WalkFinished>(
        extraBufferCapacity = 8,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    /** Walk-started events relayed from the renderer (see [walkStarted]). */
    private val _walkStarted = MutableSharedFlow<com.neethu.corelib.WalkStarted>(
        extraBufferCapacity = 8,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    /**
     * Render mode auto-detected from the currently loaded model's materials,
     * or `null` before the first auto-detected load.
     *
     * Fresh model switches ([loadModel] / [loadModelFromFile] without
     * [forceReload]) follow the model: a model with MToon materials loads as
     * [RenderMode.MTOON], a model without as [RenderMode.PBR] — regardless of
     * the mode pushed via [updateRenderSettings] (a manual override applies to
     * the current model only; the next switch re-detects from materials).
     * Collect this to keep a settings UI / persistence layer in sync with what
     * the renderer actually did.
     */
    val detectedRenderMode: StateFlow<RenderMode?> = _detectedRenderMode.asStateFlow()

    // ── Internal Renderer Binding ────────────────────────────────────────

    internal var renderer: SoulLinkRenderer? = null
        private set

    private val _rendererAttached = MutableStateFlow(false)

    /** Whether a native renderer is currently available for model loading. */
    val rendererAttached: StateFlow<Boolean> = _rendererAttached.asStateFlow()

    private var currentModelBytes: ByteArray? = null

    /** Tracks the path currently loaded (or being loaded) to avoid re-loading. */
    private var currentModelPath: String? = null

    /** How [currentModelPath] was loaded (assets vs filesystem), for mode-switch reloads. */
    private var currentModelIsFile: Boolean = false

    /** Render mode of the currently loaded model (drives the reload on switch). */
    private var appliedRenderMode: RenderMode = RenderMode.PBR

    /**
     * 最近一次经 [updateRenderSettings] 推入的渲染设置;null = 尚未推送过。
     * 供「基于当前设置做增量变更」的调用方(如氛围预设 set_ambience)取正本
     * copy——updateRenderSettings 只进不出,没有它就只能全量构造,把用户调过
     * 的字段打回默认。
     */
    var currentRenderSettings: AvatarRenderSettings? = null
        private set

    /**
     * Attach the renderer. Called internally by [AvatarView] during factory.
     */
    internal fun attach(renderer: SoulLinkRenderer) {
        this.renderer = renderer
        renderer.onFpsUpdated = { value -> _fps.value = value }
        renderer.onWalkFinished = { finished -> _walkFinished.tryEmit(finished) }
        renderer.onWalkStarted = { started -> _walkStarted.tryEmit(started) }
        renderer.onAccessoriesUpdated = { list -> _accessories.value = list }
        renderer.onEffectsUpdated = { list -> _effects.value = list }
        // 手动相机钩子随视图重建转发（视图闪断重建后导演层的 MANUAL 锁存不断）
        renderer.onManualCameraGrab = manualGrabHook
        // 运镜到位/中断回调随视图重建转发（P1 onArrive/onInterrupt）
        renderer.onCameraShotArrived = shotArrivedHook
        renderer.onCameraShotInterrupted = shotInterruptedHook
        // A material-driven mode switch happens mid-load (the model is already
        // rendered in the detected mode), so bookkeeping only: keep the reload
        // trigger in sync and expose the value — no reload, no settings push.
        renderer.onRenderModeAutoDetected = { mode ->
            appliedRenderMode = mode
            _detectedRenderMode.value = mode
        }
        _rendererAttached.value = true
    }

    /**
     * Detach the renderer. Called internally by [AvatarView] during release.
     */
    internal fun detach() {
        renderer?.onFpsUpdated = null
        renderer?.onFrameTiming = null
        renderer?.onWalkFinished = null
        renderer?.onWalkStarted = null
        renderer?.onAccessoriesUpdated = null
        renderer?.onEffectsUpdated = null
        this.renderer = null
        if (currentModelBytes != null) {
            currentModelBytes = null
            currentModelPath = null
            _state.value = AvatarState.Idle
        }
        _rendererAttached.value = false
        _fps.value = 0
        // Don't reset state — the controller can outlive the view
    }

    // ── Public API: Model Loading ────────────────────────────────────────

    /**
     * Load a VRM or GLB model from the app's `assets/` directory.
     *
     * This is idempotent — calling with the same [assetPath] while the model
     * is already loaded (or loading) is a no-op.
     *
     * The [state] flow will transition:
     * `Idle → Loading → Ready` (or `Error`).
     *
     * Unless [forceReload] is set (explicit reloads keep the pushed render
     * mode), the render mode is decided by the model's own materials — see
     * [detectedRenderMode].
     *
     * @param assetPath Relative path inside `assets/`, e.g. `"models/avatar.vrm"`.
     * @param forceReload If `true`, re-load even if the same path is already loaded.
     */
    fun loadModel(assetPath: String, forceReload: Boolean = false) {
        loadModelInternal(assetPath, forceReload) {
            currentModelIsFile = false
            currentModelBytes = null
            it.loadModel(assetPath, autoRenderMode = !forceReload)
        }
    }

    /**
     * Load a VRM/GLB model from a file on local storage — for models imported
     * at runtime (app data dir) instead of shipped in `assets/`. Same state
     * transitions and idempotency rules as [loadModel]; the idempotency key is
     * the absolute file path. Render-mode auto-detection behaves like in
     * [loadModel] (file loads via [forceReload] keep the pushed mode).
     *
     * @param filePath Absolute path to the `.vrm`/`.glb` file on the filesystem.
     * @param forceReload If `true`, re-load even if the same path is already loaded.
     */
    fun loadModelFromFile(filePath: String, forceReload: Boolean = false) {
        loadModelInternal(filePath, forceReload) {
            currentModelIsFile = true
            currentModelBytes = null
            it.loadModelFromFile(filePath, autoRenderMode = !forceReload)
        }
    }

    /**
     * Load a self-contained model directly from memory. Call on the main thread.
     * Keep [bytes] valid until [clearModel] or view detachment.
     */
    fun loadModelBytes(modelId: String, bytes: ByteArray, forceReload: Boolean = false) {
        loadModelInternal("memory/$modelId", forceReload) {
            currentModelBytes = bytes
            currentModelIsFile = false
            it.loadModelBytes(bytes, autoRenderMode = !forceReload)
        }
    }

    /** Release the rendered model and its in-memory source. Call on the main thread. */
    fun clearModel() {
        if (currentModelPath != null) renderer?.clearModel()
        currentModelBytes = null
        currentModelPath = null
        _detectedRenderMode.value = null
        _state.value = AvatarState.Idle
    }

    private fun loadModelInternal(
        pathKey: String,
        forceReload: Boolean,
        load: (SoulLinkRenderer) -> Unit,
    ) {
        if (!forceReload && pathKey == currentModelPath && _state.value is AvatarState.Ready) {
            return // already loaded
        }

        val r = renderer
        if (r == null) {
            _state.value = AvatarState.Error("Renderer not attached. Is AvatarView in the composition?")
            return
        }

        currentModelPath = pathKey
        // faceYaw 逐模型校准键（cinematic-camera-feasibility §4.4）：文件名作
        // key（AvatarRuntime.modelKey 同语义），P2 真机标定后按名填表。
        r.faceYawModelKey = pathKey.substringAfterLast('/')
        _state.value = AvatarState.Loading(pathKey)

        try {
            load(r)
            val animCount = r.getAnimationCount()
            val expressionNames = r.getAvailableExpressions()
            _state.value = AvatarState.Ready(
                animationCount = animCount,
                expressions = expressionNames
            )
        } catch (e: Exception) {
            _state.value = AvatarState.Error(
                message = "Failed to load model: ${e.message}",
                cause = e
            )
        }
    }

    // ── Public API: Behavior Commands ────────────────────────────────────

    /**
     * Apply a [AvatarBehavior] bundle to the avatar.
     *
     * This is the primary way to drive animations and expressions.
     *
     * @see AvatarBehavior
     */
    fun applyBehavior(behavior: AvatarBehavior) {
        val r = renderer ?: return

        behavior.animationIndex?.let { index ->
            r.playAnimation(index, behavior.isLoop)
        }

        // BlendShape support — future extension point
        // behavior.blendShapes?.forEach { (name, weight) ->
        //     r.setBlendShape(name, weight)
        // }
    }

    /**
     * Play the animation at [index].
     *
     * @param index Zero-based animation index (see [AvatarState.Ready.animationCount]).
     * @param loop Whether the animation should loop. Defaults to `true`.
     */
    fun playAnimation(index: Int, loop: Boolean = true) {
        renderer?.playAnimation(index, loop)
    }

    /**
     * Stop all animations and reset the avatar to its bind pose.
     */
    fun stopAnimation() {
        renderer?.stopAnimation()
    }

    // ── Public API: Expression (Blend Shape) ─────────────────────────────

    /**
     * Set expression weight on the current model.
     *
     * @param name Expression name (e.g. "happy", "sad", "blink").
     * @param weight Weight value 0.0–1.0. Defaults to 1.0 (full expression).
     */
    override fun setExpression(name: String, weight: Float) {
        renderer?.setExpression(name, weight)
    }

    /**
     * Clear all active expressions, returning the model to a neutral face.
     */
    override fun clearAllExpressions() {
        renderer?.clearAllExpressions()
    }

    /**
     * Get the list of available expression names from the currently loaded model.
     */
    override fun getAvailableExpressions(): List<String> {
        return renderer?.getAvailableExpressions() ?: emptyList()
    }

    /**
     * Set the transition duration for expression blending.
     *
     * When switching expressions, the morph weights will smoothly interpolate
     * over this duration instead of changing instantly.
     *
     * @param durationMs Duration in milliseconds. Default is 300ms. Use 0 for instant.
     */
    override fun setExpressionTransitionDuration(durationMs: Long) {
        renderer?.setExpressionTransitionDuration(durationMs)
    }

    // ── Public API: VRMA Animation ───────────────────────────────────────

    /**
     * Load a VRMA animation file from the app's `assets/` directory.
     *
     * @param assetPath Relative path inside `assets/`, e.g. `"animations/Angry.vrma"`.
     * @return `true` if the animation was loaded successfully.
     */
    override fun loadVrmaAnimation(assetPath: String): Boolean {
        return renderer?.loadVrmaAnimation(assetPath) ?: false
    }

    /**
     * Load a VRMA animation file from local storage (e.g. the app's external
     * files dir), for animation libraries downloaded or pushed at runtime
     * instead of being packaged in the APK.
     *
     * @param path Absolute path to the `.vrma` file on the filesystem.
     * @return `true` if the animation was loaded successfully.
     */
    override fun loadVrmaAnimationFromFile(path: String): Boolean {
        return renderer?.loadVrmaAnimationFromFile(path) ?: false
    }

    /** Load a motion clip directly from memory on the main thread. */
    fun loadVrmaAnimationBytes(animationId: String, bytes: ByteArray): Boolean =
        renderer?.loadVrmaAnimationBytes(animationId, bytes) ?: false

    /** Configure a looping idle clip directly from memory on the main thread. */
    fun setVrmaIdleAnimationBytes(animationId: String, bytes: ByteArray): Boolean =
        renderer?.setVrmaIdleAnimationBytes(animationId, bytes) ?: false

    /**
     * Start playing the previously loaded VRMA animation.
     * This stops any built-in animation that is currently playing.
     *
     * @param loop Whether the animation should loop. Defaults to `true`.
     * @param speed Clip clock scale (walk gait passes groundSpeed/baseSpeed).
     * @param fadeSeconds P2 crossfade: > 0 blends from whatever is currently
     *   playing over this many seconds (three.js `crossFadeTo` semantics).
     *   While walking, a one-shot gesture automatically becomes an
     *   upper-body-masked overlay (walk + gesture at the same time).
     */
    override fun playVrmaAnimation(loop: Boolean, speed: Float, fadeSeconds: Float) {
        renderer?.playVrmaAnimation(loop, speed, fadeSeconds)
    }

    /**
     * Stop the VRMA animation and restore the model's rest pose (or the idle
     * loop when configured). [fadeSeconds] > 0 fades out instead of cutting.
     */
    override fun stopVrmaAnimation(fadeSeconds: Float) {
        renderer?.stopVrmaAnimation(fadeSeconds)
    }

    /**
     * Duration of the currently loaded VRMA animation in seconds
     * (0 when none is loaded). Useful for progress UI and tests.
     */
    fun getVrmaAnimationDuration(): Float {
        return renderer?.getVrmaDuration() ?: 0f
    }

    // ── Public API: VRMA Idle ─────────────────────────────────────────────

    /**
     * Set the looping idle animation (from assets) the model returns to after
     * a one-shot VRMA or a manual stop. Without an idle the model falls back
     * to its rest pose. Does not interrupt current playback.
     *
     * @return `true` if the animation was loaded successfully.
     */
    override fun setVrmaIdleAnimation(assetPath: String): Boolean {
        return renderer?.setVrmaIdleAnimation(assetPath) ?: false
    }

    /** Same as [setVrmaIdleAnimation] but from an absolute file path. */
    override fun setVrmaIdleAnimationFromFile(path: String): Boolean {
        return renderer?.setVrmaIdleAnimationFromFile(path) ?: false
    }

    /** Drop the idle; one-shots and stops return to the rest pose again. */
    override fun clearVrmaIdleAnimation() {
        renderer?.clearVrmaIdleAnimation()
    }

    // ── Public API: Accessories（P1.5 单人路径桥接）───────────────────────

    /**
     * 当前模型文件名（per-model 校准 preset 的 key；未加载 = null）。与团播
     * AvatarRuntime.modelKey 同语义。
     */
    val currentModelId: String?
        get() = currentModelPath?.substringAfterLast('/')

    /**
     * 配饰挂载规格解析器（动画联动自动挂载用）：配饰 ID → spec。app 层注入
     * sidecar 默认 + per-model 校准的合并结果（demo 见 AiDebugExecutor 的
     * accessory 命令族装配）；未注入时绑定命中只显隐已挂载件。
     */
    var accessorySpecResolver: ((accessoryId: String) -> com.neethu.corelib.accessory.AccessorySpec?)?
        get() = renderer?.accessorySpecResolver
        set(value) {
            renderer?.accessorySpecResolver = value
        }

    /** 当前已挂载配饰（挂/卸/显隐都会发布；模型重载清空）。 */
    val accessories: StateFlow<List<com.neethu.corelib.accessory.AccessoryState>> =
        _accessories.asStateFlow()

    /**
     * 挂载配饰到语义骨骼（加载 GLB → setParent 骨骼实体 → 入场景；挂载后
     * 自动跟随骨骼动画，零每帧代码）。同一 id 重复挂载返回失败。
     */
    fun attachAccessory(spec: com.neethu.corelib.accessory.AccessorySpec): Result<Unit> {
        val r = renderer
            ?: return Result.failure(IllegalStateException("no renderer attached"))
        return r.attachAccessory(spec)
    }

    /** 卸载并销毁（true = 确有此配饰）。 */
    fun detachAccessory(id: String): Boolean = renderer?.detachAccessory(id) ?: false

    /** 不卸载只显隐（true = 确有此配饰）。 */
    fun setAccessoryVisible(id: String, visible: Boolean): Boolean =
        renderer?.setAccessoryVisible(id, visible) ?: false

    /**
     * 动画联动：播 [animationClipPath] 期间 [accessoryId] 自动在场（显式
     * 白名单，路径剥 `animations/` 前缀归一）。命中 VrmaStarted 自动挂载
     * （规格走 [accessorySpecResolver]）并显示；播完/被打断/被顶替经 0.25s
     * crossfade 窗口隐藏。
     */
    fun bindAccessoryToAnimation(accessoryId: String, animationClipPath: String): Boolean =
        renderer?.bindAccessoryToAnimation(accessoryId, animationClipPath) ?: false

    /** 解除动画绑定（剪辑与配饰都匹配才解除）。 */
    fun unbindAccessoryFromAnimation(accessoryId: String, animationClipPath: String): Boolean =
        renderer?.unbindAccessoryFromAnimation(accessoryId, animationClipPath) ?: false

    /** 当前动画绑定表快照（归一化 clipPath → accessoryId）。 */
    val accessoryAnimationBindings: Map<String, String>
        get() = renderer?.accessoryAnimationBindings ?: emptyMap()

    // ── Public API: VFX 特效 ─────────────────────────────────────────────

    private val _effects =
        MutableStateFlow<List<com.neethu.corelib.vfx.VfxInfo>>(emptyList())

    /** 活跃特效列表（play/stop/播完自停发布；世界系，模型重载不清空）。 */
    val effects: StateFlow<List<com.neethu.corelib.vfx.VfxInfo>> = _effects.asStateFlow()

    /**
     * 播放一个特效（docs/vfx-feasibility.md）：世界系粒子系统，首次调用
     * 惰性初始化渲染后端（材质运行时编译）。模型重载/场景切换不影响在播特效。
     *
     * @param spec 特效规格（内置见 [com.neethu.corelib.vfx.VfxPresets]）
     * @param anchor 锚点（P0 世界点；默认模型脚底原点）
     * @return 句柄（凭 `.id` 可 [stopVfx]）；null = 渲染未就绪或批容量已满
     */
    fun playVfx(
        spec: com.neethu.corelib.vfx.VfxSpec,
        anchor: com.neethu.corelib.vfx.VfxAnchor = com.neethu.corelib.vfx.VfxAnchor.World(0f, 0f, 0f),
    ): com.neethu.corelib.vfx.VfxHandle? {
        val r = renderer ?: return null
        return r.playVfx(spec, anchor)
    }

    /** 停止一个特效（true = 确有此特效）。 */
    fun stopVfx(id: String): Boolean = renderer?.stopVfx(id) ?: false

    /** 停止全部特效。 */
    fun stopAllVfx() {
        renderer?.stopAllVfx()
    }

    /** 活跃特效实时快照（调试用；稳定观察走 [effects]）。 */
    fun vfxSnapshot(): List<com.neethu.corelib.vfx.VfxInfo> =
        renderer?.vfxSnapshot() ?: emptyList()

    /**
     * 角色实时世界位置（脚底，米；out 3 float）。fx 缺省锚点数据源；
     * false = 无模型（out 内容未定义）。
     */
    fun avatarWorldPos(out: FloatArray): Boolean =
        renderer?.avatarWorldPos(out) ?: false

    // ── Public API: Gaze / Look-At ───────────────────────────────────────

    /**
     * Track a world-space gaze target. The avatar turns its head/neck (smooth,
     * clamped to a natural range) and darts its eyes toward [x,y,z] on top of
     * whatever animation is playing — feed it the camera eye to have the
     * avatar look at the user, or a face position from a camera tracker.
     *
     * ```kotlin
     * val (eye, _, _) = controller.getCameraLookAt()!!
     * controller.setLookAtTarget(eye[0], eye[1], eye[2])
     * ```
     */
    override fun setLookAtTarget(x: Float, y: Float, z: Float) {
        renderer?.setLookAtTarget(x, y, z)
    }

    /** Stop gaze tracking; the head returns to its animated pose. */
    override fun clearLookAtTarget() {
        renderer?.clearLookAtTarget()
    }

    /**
     * Last-frame gaze state (target, applied yaw/pitch offsets, bound bones),
     * or `null` when no view is attached. Diagnostics surface.
     */
    fun getLookAtInfo(): LookAtInfo? {
        return renderer?.lookAtInfo()
    }

    // ── Public API: Mimic（「模仿我」）────────────────────────────────────

    /**
     * Feed one frame of mimic pose targets — the "imitate me" pipeline (user's
     * body from the camera → avatar's bones, mirror semantics baked in by the
     * app lane). All directions are unit vectors in avatar world space
     * (+X screen right, +Y up, +Z toward the viewer). Thread-safe: call from
     * any thread; the render thread consumes the latest frame each tick.
     *
     * Pass `null` to ease the avatar back to its animated pose (a frame older
     * than ~600 ms triggers the same restore automatically — the renderer
     * self-heals when the camera lane stops feeding).
     */
    fun setMimicPose(pose: MimicPose?) {
        renderer?.setMimicPose(pose)
    }

    /** Stop mimicking: ease back to the animated pose over ~300 ms. */
    fun clearMimicPose() {
        renderer?.setMimicPose(null)
    }

    /**
     * Last-frame mimic state (engaged/restoring, pose age, smoothed head
     * angles), or `null` when no view is attached. Diagnostics surface.
     */
    fun getMimicInfo(): MimicInfo? {
        return renderer?.mimicInfo()
    }

    // ── Public API: Breath ───────────────────────────────────────────────

    /**
     * Enable or disable the procedural breath overlay — a subtle chest rise
     * + shoulder shrug driven on the spine/shoulder bones on top of whatever
     * animation plays (the default idle is a static single-frame pose, so
     * this is what keeps the avatar from looking frozen). On by default; the
     * setting survives model switches.
     */
    override fun setBreathEnabled(enabled: Boolean) {
        renderer?.setBreathEnabled(enabled)
    }

    /** 呼吸幅度倍率（0~3，1 = 设计幅度），实时生效、跨模型重载保留。 */
    override fun setBreathAmplitudeScale(scale: Float) {
        renderer?.setBreathAmplitudeScale(scale)
    }

    /** 呼吸频率（次/分），实时生效、跨模型重载保留；≤0 恢复引擎默认。 */
    override fun setBreathRateBpm(bpm: Float) {
        renderer?.setBreathRateBpm(bpm)
    }

    /**
     * Tell the breath system whether the avatar is currently speaking: while
     * talking, breath turns shallower (×0.6 amplitude) and slightly faster
     * (×1.15 rate), easing over ~0.5 s. One-shot flags — call on playback
     * start/end, not per frame. The session's FaceDriver feeds this
     * automatically; SDK integrators only need this when driving playback
     * themselves.
     */
    override fun setBreathSpeaking(speaking: Boolean) {
        renderer?.setBreathSpeaking(speaking)
    }

    /**
     * Last-frame breath state (rate/amplitude/phase, bound bones), or `null`
     * when no view is attached. Diagnostics surface.
     */
    fun getBreathInfo(): BreathInfo? {
        return renderer?.breathInfo()
    }

    // ── Public API: Spring Bone ──────────────────────────────────────────

    /**
     * Enable or disable spring bone physics simulation.
     * When disabled, hair and clothing will remain static.
     *
     * @param enabled `true` to enable spring bone simulation, `false` to disable.
     */
    fun setSpringBoneEnabled(enabled: Boolean) {
        renderer?.setSpringBoneEnabled(enabled)
    }

    /**
     * When true (default), drag mode moves the humanoid hips bone (three-vrm
     * mouse.html semantics) so spring bones react with full swings. When false,
     * drag mode moves the asset root instead.
     */
    fun setDragMovesHips(enabled: Boolean) {
        renderer?.setDragMovesHips(enabled)
    }

    /** Enables once-per-second spring bone diagnostics in logcat (tag "SpringBone"). */
    fun setSpringBoneDebugLog(enabled: Boolean) {
        renderer?.springBoneManager?.setDebugLogEnabled(enabled)
    }

    /**
     * Toggle frustum culling for the avatar's own renderables. Default is OFF
     * (see SoulLinkRenderer — gltfio's static bind-pose culling boxes make
     * skinned meshes like the eyeballs vanish at close range once the head
     * turns); turn ON only for debugging.
     */
    fun setAvatarCulling(enabled: Boolean) {
        renderer?.setAvatarCulling(enabled)
    }

    // ── Public API: Scene (Environment/Background) ───────────────────────

    /**
     * Load a GLB scene (environment/background) from the app's `assets/` directory.
     *
     * The scene is rendered alongside the current model in the same Filament scene.
     * Loading a new scene automatically removes the previously loaded scene.
     *
     * [placement] is an optional one-time rigid alignment (Y rotation + offset)
     * for the room, plus the walkable bounds used by [startWalk] — typically
     * parsed from `assets/scene/<scene>.meta.json` after a one-time
     * calibration (see the `scene_offset` / `scene_rot` ai_cmd probes).
     * `null` keeps the previous behavior (scene loaded as-is).
     *
     * [colliders] is the parsed `<scene>.colliders.json` sidecar (防穿模 P0,
     * docs/collision-feasibility.md §4.2 — app 侧 SceneMetaParser 解析,世界系
     * 数值)。`null` = 缺 sidecar/坏文件,碰撞禁用(位移原样通过)。
     *
     * @param assetPath Relative path inside `assets/`, e.g. `"scene/living_room.glb"`.
     */
    fun loadScene(
        assetPath: String,
        placement: ScenePlacement? = null,
        colliders: SceneCollidersSpec? = null,
    ) {
        val r = renderer ?: return
        r.loadScene(assetPath, placement, colliders)
        // Update state to include scene path
        val current = _state.value
        if (current is AvatarState.Ready) {
            _state.value = current.copy(scenePath = assetPath)
        }
    }

    /**
     * Live-adjust the loaded scene's placement (calibration probes) without
     * reloading it; re-applies from the placement captured at load time.
     */
    fun setScenePlacement(placement: ScenePlacement?) {
        renderer?.setScenePlacement(placement)
    }

    /** The current scene placement, or `null` when none was set. */
    fun getScenePlacement(): ScenePlacement? = renderer?.getScenePlacement()

    /**
     * Remove the currently loaded scene (environment/background).
     */
    fun removeScene() {
        val r = renderer ?: return
        r.removeScene()
        // Update state to clear scene path
        val current = _state.value
        if (current is AvatarState.Ready) {
            _state.value = current.copy(scenePath = null)
        }
    }

    // ── Public API: Skybox (360° panorama backdrop) ──────────────────────

    /**
     * Set a 360° equirectangular panorama image (JPG/PNG/WebP, aspect ≈ 2:1)
     * from the app's `assets/` as the skybox backdrop — the room's windows and
     * any empty background show the panorama.
     *
     * GPU-converted to a cubemap (filament-utils channel, source capped at
     * 4096 px wide); lighting stays on the configured IBL — the skybox is
     * purely visual. On failure (missing path / decode / conversion) the
     * previous backdrop is kept and `false` returned.
     *
     * @param assetPath Relative path inside `assets/`, e.g. `"skybox/beach.jpg"`.
     * @param yawDeg Horizontal wrap-around offset in degrees; positive rotates
     *   the panorama so content previously on the right moves to the front.
     * @return `true` if the panorama is now the backdrop.
     */
    fun setSkybox(assetPath: String, yawDeg: Float = 0f): Boolean =
        renderer?.loadSkybox(assetPath, yawDeg) ?: false

    /**
     * Same as [setSkybox] but reads an absolute filesystem path — for
     * panoramas imported at runtime into the app data dir.
     */
    fun setSkyboxFromFile(filePath: String, yawDeg: Float = 0f): Boolean =
        renderer?.loadSkyboxFromFile(filePath, yawDeg) ?: false

    /**
     * Re-derive the current panorama with a new horizontal offset (no
     * re-decode; the downsampled source bitmap stays resident while a
     * panorama is active). `false` when the backdrop is solid color.
     */
    fun setSkyboxYaw(yawDeg: Float): Boolean = renderer?.setSkyboxYaw(yawDeg) ?: false

    /**
     * Linear brightness multiplier for the panorama skybox: `1f` (default)
     * displays the source image pixel-for-pixel — the renderer automatically
     * compensates filament's IBL-coupled skybox attenuation (see
     * `docs/skybox.md`). Values >1 brighten beyond the source, <1 darken;
     * clamped to 0.1–4. Re-derives the panorama in the background (~0.7 s)
     * when one is active; on a solid-color backdrop the value is only stored
     * for the next panorama (`false` returned).
     */
    fun setSkyboxBrightness(factor: Float): Boolean = renderer?.setSkyboxBrightness(factor) ?: false

    /** Current skybox brightness multiplier (see [setSkyboxBrightness]). */
    fun getSkyboxBrightness(): Float = renderer?.skyboxBrightness ?: 1f

    /** Restore the solid-color backdrop ([AvatarConfig.backgroundColor]). */
    fun clearSkybox() {
        renderer?.clearSkybox()
    }

    /** Set a solid-color backdrop on the main thread. */
    fun setBackgroundColor(red: Float, green: Float, blue: Float) {
        renderer?.setBackgroundColor(red, green, blue)
    }

    /** Current skybox source path (assets or file), or `null` for solid color. */
    fun getSkyboxSource(): String? = renderer?.skyboxSource

    // ── Public API: Locomotion（自由走动）────────────────────────────────

    /**
     * Configure the looping walk gait used by [startWalk]. Must succeed once
     * before walking; re-calling it swaps the gait (also mid-walk, taking
     * effect on the next [startWalk]).
     *
     * @param assetPath In-place walk VRMA inside `assets/` — the travel comes
     *   from the locomotion layer itself (synthetic root motion), so any
     *   in-place clip from the animation library works.
     * @param baseSpeed The gait's natural ground speed in m/s at playback
     *   speed 1 (calibrate with `tools/walk-calib`). Walking at [speed] m/s
     *   plays the clip at speed/baseSpeed so footsteps match the actual
     *   travel and the feet don't slide.
     * @return `false` when the clip can't be read/parsed (renderer missing).
     */
    fun setWalkGait(assetPath: String, baseSpeed: Float): Boolean {
        return renderer?.setWalkGait(assetPath, baseSpeed) ?: false
    }

    /** Whether a walk gait is configured (see [setWalkGait]). */
    fun isWalkGaitConfigured(): Boolean = renderer?.hasWalkGait() ?: false

    /**
     * P2 跑步步态：[startWalk] 的 speed ≥ 1.9 m/s 且配置了跑步步态时自动
     * 选用。[baseSpeed] ≤ 0 且素材带烘焙位移时自动标定（方案 C）。
     */
    fun setRunGait(assetPath: String, baseSpeed: Float = 0f): Boolean {
        return renderer?.setRunGait(assetPath, baseSpeed) ?: false
    }

    /**
     * P2 侧移步态对（左/右）：[startStrafe] 按方向选用。[baseSpeed] 同上。
     */
    fun setStrafeGaits(leftAssetPath: String, rightAssetPath: String, baseSpeed: Float = 0f): Boolean {
        return renderer?.setStrafeGaits(leftAssetPath, rightAssetPath, baseSpeed) ?: false
    }

    /**
     * P2 侧移：朝向不变横步挪 [meters] 米（[left]=true 向角色左手边）。
     * 返回值语义同 [startWalk]（NO_GAIT = 侧移步态未配置）。
     */
    fun startStrafe(left: Boolean, meters: Float, speed: Float = 1.0f): WalkStartResult {
        return renderer?.startStrafe(left, meters, speed) ?: WalkStartResult.NO_RENDERER
    }

    /** P2 走动起步/停步 crossfade 时长（秒）；0 = 关（硬切）。 */
    fun setWalkFadeSeconds(seconds: Float) {
        renderer?.setWalkFadeSeconds(seconds)
    }

    fun getWalkFadeSeconds(): Float = renderer?.getWalkFadeSeconds() ?: 0f

    /** P2 走动中手势 overlay（边走边比划）开关。 */
    fun setGestureOverlayEnabled(enabled: Boolean) {
        renderer?.setGestureOverlayEnabled(enabled)
    }

    fun isGestureOverlayEnabled(): Boolean = renderer?.isGestureOverlayEnabled() ?: false

    /** P2 方案 C 位移提取总开关（A/B 对拍用；默认开）。 */
    fun setExtractionEnabled(enabled: Boolean) {
        renderer?.setExtractionEnabled(enabled)
    }

    fun isExtractionEnabled(): Boolean = renderer?.isExtractionEnabled() ?: true

    /** 走动步态配置一览（诊断/ai_cmd）。 */
    fun walkGaitsSummary(): String = renderer?.walkGaitsSummary() ?: "no renderer"

    /**
     * Configure optional walk transition clips (P1 档 1, docs/locomotion-feasibility.md
     * §5.2): a one-shot [startAssetPath] plays at walk start (program motion
     * held while it runs), a one-shot [stopAssetPath] plays on arrival/stop
     * before the idle loop resumes. `null` disables a slot; both-off by
     * default. Re-calling swaps the config (also mid-walk, next walk).
     *
     * @return `false` when any provided path fails to load/parse (config kept).
     */
    fun setWalkTransitions(startAssetPath: String?, stopAssetPath: String?): Boolean {
        return renderer?.setWalkTransitions(startAssetPath, stopAssetPath) ?: false
    }

    /** Whether transition clips are configured (see [setWalkTransitions]). */
    fun hasWalkTransitions(): Boolean = renderer?.hasWalkTransitions() ?: false

    /** Current transition clip config (asset paths, null = off) — diagnostics/ai_cmd dump. */
    fun getWalkTransitions(): Pair<String?, String?> =
        renderer?.getWalkTransitions() ?: (null to null)

    /**
     * One event per finished walk: [WalkFinished.arrived]=true when the state
     * machine reached the target, false when cancelled ([stopWalk]). Collect
     * to surface arrival in UI or feed dialogue logic (AvatarSession emits
     * [com.neethu.orchestrator.session.AvatarEvent.WalkArrived] from this).
     */
    override val walkFinished: SharedFlow<WalkFinished> = _walkFinished.asSharedFlow()

    /**
     * One event per walk **started from standstill**（[WalkStarted.targetX/Z] =
     * 目标点，[WalkStarted.speedMps] = 钳制后有效速度）；走动中 retarget（摇杆
     * 逐帧/LLM 续腿/看门狗重发）不触发。`AvatarEvent.WalkStarted`（带锚点名）
     * 只覆盖 LLM `<move>` cue 路径（AvatarSession dispatchCues），ai_cmd/普通
     * walk_to 的起步信号走本流——消费方：电影运镜导演层的 FOLLOW 跟拍规则
     * （cinematic-camera-feasibility §5）。
     */
    val walkStarted: SharedFlow<com.neethu.corelib.WalkStarted> = _walkStarted.asSharedFlow()

    /**
     * Walk toward a world-space XZ point (meters): plays the configured gait
     * on loop while the locomotion layer turns the avatar toward the target
     * (in place first, ~20° gate) and advances along its facing direction,
     * clamping the target into the loaded scene's [ScenePlacement.bounds].
     * Arrival (≤6 cm) hard-stops and returns to the idle loop; [stopWalk]
     * interrupts at any time. Refused while the mimic engine owns the bones.
     *
     * ```kotlin
     * controller.setWalkGait("animations/Female Normal Walk.vrma", baseSpeed = 1.1f)
     * controller.setCameraShot(CameraShot.FOLLOW) // optional tracking camera
     * controller.startWalk(targetX = 1.5f, targetZ = -3f, speed = 1.0f)
     * ```
     */
    override fun startWalk(targetX: Float, targetZ: Float, speed: Float): WalkStartResult {
        return renderer?.startWalk(targetX, targetZ, speed) ?: WalkStartResult.NO_RENDERER
    }

    /** Stop walking immediately and return to the idle loop. */
    override fun stopWalk() {
        renderer?.stopWalk()
    }

    /**
     * Turn in place to an absolute world yaw in degrees (0 = +Z, toward the
     * camera; scene asset convention). Arrival flows out through
     * [walkFinished]. Refused while a contact pose is engaged.
     */
    fun turnTo(yawDeg: Float): Boolean = renderer?.turnTo(yawDeg) ?: false

    /**
     * 原地转向世界点（[AvatarActor.turnTo]）：换算成「当前根位姿 → 目标点」
     * 的绝对朝向后走 [turnTo(yawDeg)]（渲染层再按同一位姿综合 1m 前方目标
     * 点，往返换算同一帧内无漂移）。无渲染层 = false。到达照常经
     * [walkFinished] 外流（arrived=true）。
     */
    override fun turnTo(targetX: Float, targetZ: Float): Boolean {
        val s = renderer?.walkSnapshot() ?: return false
        val yawDeg =
            Math.toDegrees(atan2((targetX - s.x).toDouble(), (targetZ - s.z).toDouble())).toFloat()
        return turnTo(yawDeg)
    }

    /**
     * Locomotion state snapshot (phase / position / heading / target / speed),
     * for diagnostics and UI.
     */
    override fun getWalkState(): WalkSnapshot? = renderer?.walkSnapshot()

    // ── Public API: Analog drive / look channels（模拟量驱动通道）────────

    /**
     * Analog drive axis for continuous walking (gamepad left stick, virtual
     * joystick, any analog source): **camera-relative** semantics, values in
     * -1..1. While non-zero the renderer re-pins the walk target ahead of the
     * avatar every frame (constant pace, bounds-clamped); zeroing stops with
     * the regular crossfade back to idle. Overrides an in-flight AI
     * [startWalk] target (human > AI); released axes let AI command again.
     *
     * Requires a loaded scene (same guards as [startWalk] — the refusal is
     * logged, the axis stays parked). Main-thread call, same contract as the
     * rest of this facade.
     */
    fun setDriveAxis(forward: Float, strafe: Float) {
        renderer?.setDriveAxis(forward, strafe)
    }

    /**
     * Analog look axis (gamepad right stick): per-frame orbit of the camera,
     * rate-scaled. Non-zero input releases the active [CameraShot] steering
     * (manual camera wins); the shot stays recorded and can be re-issued.
     */
    fun setLookAxis(yaw: Float, pitch: Float) {
        renderer?.setLookAxis(yaw, pitch)
    }

    /**
     * Run gain for the drive channel (default walk max 1.2 m/s × 1.8 = 2.16
     * m/s, which auto-selects the run gait when configured).
     */
    fun setDriveRun(enabled: Boolean) {
        renderer?.setDriveRun(enabled)
    }

    /**
     * Zero both analog channels; a walk the drive channel started stops
     * immediately (an AI-initiated [startWalk] is left alone).
     */
    fun clearDrive() {
        renderer?.clearDrive()
    }

    /** True while the drive channel owns the current walk (diagnostics). */
    fun isDriveWalking(): Boolean = renderer?.isDriveWalking() ?: false

    // ── Public API: Scene Interaction（场景交互定姿）─────────────────────

    /**
     * Engage a furniture contact pose (sit on a chair/bed edge, lie on a bed)
     * at an interaction anchor's contact point. Walk the avatar to the
     * anchor's approach point first ([startWalk] or the locomotion driver) —
     * this layer then turns the body into the contact orientation, plays the
     * requested transition/loop clips and aligns the hips bone onto the
     * contact surface.
     *
     * Refused while walking ([ContactPoseResult.WALKING]) or when a pose is
     * already engaged ([ContactPoseResult.BUSY]); stand back up with
     * [clearContactPose].
     */
    fun applyContactPose(request: ContactPoseRequest): ContactPoseResult {
        return renderer?.applyContactPose(request) ?: ContactPoseResult.NO_MODEL
    }

    /** Stand back up from the current contact pose (see [applyContactPose]). */
    fun clearContactPose(): Boolean = renderer?.clearContactPose() ?: false

    /** Current contact pose state (phase / kind / aligned), for diagnostics. */
    fun getContactPoseState(): ContactPoseSnapshot? =
        renderer?.contactPoseSnapshot()?.takeIf { it.phase != ContactPosePhase.NONE }

    /**
     * Teleport the avatar root to a world position + absolute yaw (scene
     * spawn placement / calibration probes). Stops any walk, clears hips
     * drag offsets and resyncs the locomotion heading.
     */
    fun setAvatarWorldPosition(x: Float, y: Float, z: Float, yawDeg: Float): Boolean {
        return renderer?.setAvatarWorldPosition(x, y, z, yawDeg) ?: false
    }

    // ── Public API: Scene Occlusion（墙体自动剖切）───────────────────────

    /**
     * Toggle the scene occlusion auto-hide: when the orbit camera sits
     * outside a closed room, walls (and glass/ceiling/backdrop) blocking the
     * sight line to the avatar hide automatically and restore ~0.25 s after
     * the camera moves clear. Discovered per scene from node-name prefixes
     * (WALL_/GLASS_/CUTAWAY_/CEILING/FOREST_); furniture never hides.
     * Default: enabled (inert for scenes without those node names).
     */
    fun setOcclusionEnabled(enabled: Boolean) {
        renderer?.setOcclusionEnabled(enabled)
    }

    /** Whether scene occlusion auto-hide is on (default true). */
    fun isOcclusionEnabled(): Boolean = renderer?.isOcclusionEnabled() ?: false

    /** Occlusion diagnostics (candidate/hidden counts + hidden node names). */
    fun getOcclusionDebugInfo(): String? = renderer?.occlusionDebugString()

    // ── Public API: Scene Collision（防穿模碰撞,docs/collision-feasibility.md §6 T4）──

    /**
     * Toggle the scene collision layer (碰撞主开关,ai_cmd `colliders on|off` 落点):
     * off = 两个位移写入点的水平推离退化为恒等（位移原样通过）。默认 on;
     * 未挂 colliders sidecar 的场景本就无碰撞体,开关无观测差异。
     */
    fun setSceneCollisionEnabled(enabled: Boolean) {
        renderer?.setSceneCollisionEnabled(enabled)
    }

    /** Whether the scene collision layer is on (default true). */
    fun isSceneCollisionEnabled(): Boolean = renderer?.isSceneCollisionEnabled() ?: false

    /** Attached colliders sidecar's floorY (scan-export calibration hint); null = none attached. */
    fun getSceneCollisionFloorY(): Float? = renderer?.sceneCollisionFloorY()

    /**
     * Collision diagnostics: switch/floorY/stepHeight + one line per collider
     * (id/kind/footprint). `null` = 当前场景未挂 colliders sidecar。
     */
    fun getSceneCollisionDebugInfo(): String? = renderer?.sceneCollisionDebugString()

    /**
     * autogen colliders_scan（§4.2 路线 B）:扫当前场景全部渲染实体的世界
     * AABB → 竖直棱柱化 → 启发式过滤,返回候选棱柱（世界系）。空场景/全被
     * 过滤 = 空列表;id 是 entity id(坑 2),人类可读名靠人工修。
     */
    fun scanSceneColliderCandidates(): List<SceneColliderCandidate> =
        renderer?.scanSceneColliderCandidates() ?: emptyList()

    /**
     * colliders_debug 命中查询:点 XZ 圆与哪些碰撞棱柱相碰。x/z 缺省 = 角色
     * 当前位置。返回 `null` = 无模型或当前场景未挂 colliders sidecar;空列表
     * = 挂载了但该点无命中。
     */
    fun getSceneCollisionHitsAt(x: Float? = null, z: Float? = null): List<SceneColliderHit>? =
        renderer?.sceneCollisionHitsAt(x, z)

    /**
     * 碰撞世界的纯数据快照（期 P1《楼梯+寻路》§7.1 跨模块缝）：棱柱 XZ 足迹
     * （含垂直区间与楼梯 climbable 标记）+ floorY/stepHeight + 行走边界，给
     * 纯 JVM 寻路层（avatar-orchestrator 的 NavigationGrid/PathPlanner）消费
     * ——collider 算法本体是 internal，跨模块只见这份数据。`null` = 无渲染器
     * 或当前场景未挂 colliders sidecar（调用方回落两点直线走：bounds clamp +
     * P0 碰撞层兜底，P0 行为不变）。
     */
    fun getCollisionField(): CollisionField? = renderer?.collisionFieldSnapshot()

    // ── Public API: Render Settings ──────────────────────────────────────

    /**
     * Apply PBR render settings to the avatar view at runtime.
     *
     * Every part of [AvatarRenderSettings] is hot-swappable — lighting rig,
     * shadows, SSAO/GTAO, tone mapping, bloom, anti-aliasing and depth of
     * field take effect immediately without reloading the model — except
     * [AvatarRenderSettings.renderMode]: switching between [RenderMode.PBR]
     * and [RenderMode.MTOON] reloads the currently loaded model, because the
     * MToon outline pass needs its duplicated GLB primitives and the material
     * swap happens at load time.
     *
     * A mode pushed here is a manual override: it applies to the currently
     * loaded model, and the next fresh model switch re-detects the mode from
     * the new model's materials (see [detectedRenderMode]).
     *
     * [QualityPreset] offers one-click bundles:
     *
     * ```kotlin
     * controller.updateRenderSettings(QualityPreset.ULTRA.toRenderSettings())
     * ```
     */
    fun updateRenderSettings(settings: AvatarRenderSettings) {
        currentRenderSettings = settings
        renderer?.applyRenderSettings(settings)
        val modeChanged = settings.renderMode != appliedRenderMode
        appliedRenderMode = settings.renderMode
        val path = currentModelPath
        if (modeChanged && path != null) {
            val bytes = currentModelBytes
            if (bytes != null) {
                loadModelBytes(path.removePrefix("memory/"), bytes, forceReload = true)
            } else if (currentModelIsFile) {
                loadModelFromFile(path, forceReload = true)
            } else {
                loadModel(path, forceReload = true)
            }
        }
    }

    // ── Public API: Interaction ──────────────────────────────────────────

    /**
     * Enable or disable drag mode. When enabled, touching the screen translates
     * the avatar in world space instead of rotating the camera.
     */
    fun setDragMode(enabled: Boolean) {
        renderer?.isDragMode = enabled
    }

    // ── Public API: Programmatic Avatar & Camera Control ─────────────────

    /**
     * Translate the avatar root in world space (meters) without touch input.
     * +X right, +Y up, +Z toward the camera. Mirrors drag-mode translation.
     */
    fun moveAvatar(dx: Float, dy: Float, dz: Float = 0f) {
        renderer?.moveAvatar(dx, dy, dz)
    }

    /**
     * Dolly the camera toward/away from the model.
     * [spreadPx] uses pinch semantics: positive = spread fingers = zoom in,
     * negative = pinch together = zoom out.
     */
    fun zoomCamera(spreadPx: Float) {
        renderer?.zoomCamera(spreadPx)
    }

    /**
     * Pan the camera laterally, equivalent to a two-finger drag of
     * [dxPx]/[dyPx] screen pixels.
     */
    fun panCamera(dxPx: Float, dyPx: Float) {
        renderer?.panCamera(dxPx, dyPx)
    }

    /**
     * Orbit the camera around the model, equivalent to a single-finger drag of
     * [yawPx]/[pitchPx] screen pixels.
     */
    fun orbitCamera(yawPx: Float, pitchPx: Float) {
        renderer?.orbitCamera(yawPx, pitchPx)
    }

    /**
     * Restore the camera to its initial pose (as when the model was loaded).
     */
    fun resetCamera() {
        renderer?.resetCamera()
    }

    /**
     * Current camera pose: `Triple(eye, target, up)`, each a 3-element
     * array, or `null` while no view is attached.
     */
    override fun getCameraLookAt(): Triple<FloatArray, FloatArray, FloatArray>? {
        return renderer?.cameraLookAt()
    }

    // ── Public API: Head Anchor & Screen Projection（思考气泡跟随）───────

    /**
     * 头顶世界坐标（米，头骨推导，缺骨比例兜底）；无模型/无视图 null。
     * 思考气泡锚点源（docs/autonomy-feasibility.md §6.3 API①）——与
     * [projectToScreen] 配对逐帧取用，坐/躺姿势变化天然正确。
     */
    fun getHeadWorldPosition(): FloatArray? = renderer?.headWorldPosition()

    /**
     * 世界坐标 → 归一化屏幕坐标 `[u, v]`（u 左→右、v 上→下，各 0..1）；
     * 点在相机背后或视锥外返回 null（调用方应隐藏）。每帧现取，线程语义同
     * [getCameraLookAt]（主线程）。docs/autonomy-feasibility.md §6.3 API②。
     */
    fun projectToScreen(x: Float, y: Float, z: Float): FloatArray? =
        renderer?.projectToScreen(x, y, z)

    // ── Public API: Camera Shots (preset framing) ────────────────────────

    /**
     * Glide the camera to a preset [shot] with a smooth transition — never a
     * hard cut. Available shots:
     *
     *  - [CameraShot.CLOSE_UP] — 面部特写, chest-up to head (look-at on the head bone)
     *  - [CameraShot.MACRO] — 面部微距, face-filling close-up (~0.6× of close-up distance)
     *  - [CameraShot.MEDIUM_SHOT] — 中景半身, waist-up (standard streamer framing)
     *  - [CameraShot.FULL_SHOT] — 全景全身, head to feet
     *  - [CameraShot.LONG_SHOT] — 远景, full body with wide margin for big dance moves
     *  - [CameraShot.OVER_SHOULDER] — 反应侧景, half-body from ~38° side-front
     *
     * Framing is derived from the model's humanoid bones at call time, so it
     * adapts to any model and animation pose. The shot stays as the camera
     * "mode": switching models re-frames the new character with the same
     * shot, until [clearCameraShot] or another [setCameraShot]. Manual camera
     * input (touch or [zoomCamera]/[panCamera]/[orbitCamera]/[resetCamera])
     * cancels only the in-flight glide.
     *
     * ```kotlin
     * controller.setCameraShot(CameraShot.MEDIUM_SHOT)
     * ```
     */
    override fun setCameraShot(shot: CameraShot) {
        renderer?.setCameraShot(shot)
    }

    /**
     * Solver 落位切镜（cinematic-camera-feasibility §4/§6.1）：现场解算无遮挡
     * 合法机位（面向半球候选弧 + 线段-AABB 遮断 + 通用 clamp），yaw/pitch/
     * distance 注入渲染闭环，pivot 仍每帧收骨骼锚。无模型/解算失败回落
     * [setCameraShot] 世界角旧行为。消费方：LLM `<cam:>` 标签的 Solver 落位、
     * 导播事件表、ai_cmd `camera_shot`（验收①：背对角色 closeup 仍见脸）。
     *
     * @param followSpeedMps FOLLOW 速度档依据（walk≥2.2×span、run≥3.2×span）；
     *   null = 读引擎当前快照速度。
     */
    fun setCameraShotSolved(shot: CameraShot, followSpeedMps: Float? = null) {
        renderer?.setCameraShotSolved(shot, followSpeedMps)
    }

    /**
     * 手动相机接管通知（导演层 MANUAL 锁存源之二）：显式相机命令
     * （ai_cmd `camera_shot` / UI 视角 FAB）不经 [cancelShotTransition]，
     * 由命令侧调用。触摸/pad look/orbit·pan·zoom·reset 走渲染层
     * [onManualCameraGrab] 钩子自动触发，无需手动调。
     */
    fun notifyManualCameraGrab() {
        renderer?.onManualCameraGrab?.invoke()
    }

    /**
     * 手动相机接管钩子：任何用户/命令接管相机的动作（触摸、pad look、
     * ai_cmd orbit/pan/zoom/reset、显式 camera_shot 经 [notifyManualCameraGrab]）
     * 触发一次。主线程回调。钩子由本类持有并在 [attach] 时转发给渲染器——
     * 视图重建（Activity 闪断重建）后仍有效。
     */
    var onManualCameraGrab: (() -> Unit)?
        get() = manualGrabHook
        set(value) {
            manualGrabHook = value
            renderer?.onManualCameraGrab = value
        }

    private var manualGrabHook: (() -> Unit)? = null

    /**
     * 运镜 glide 到位钩子（渲染层 [SoulLinkRenderer.onCameraShotArrived] 的
     * 转发，P1）：静态 shot 闭环收敛时触发一次，导演层编排「到了再说话」
     * 时序的感知缝。主线程回调；视图重建后仍有效（attach 转发）。
     */
    var onCameraShotArrived: (() -> Unit)?
        get() = shotArrivedHook
        set(value) {
            shotArrivedHook = value
            renderer?.onCameraShotArrived = value
        }

    private var shotArrivedHook: (() -> Unit)? = null

    /**
     * 运镜 glide 中断钩子（渲染层 [SoulLinkRenderer.onCameraShotInterrupted]
     * 的转发，P1）：超时/目标 pivot 爆炸中止时触发；手动接管走
     * [onManualCameraGrab] 不触发本钩子。主线程回调；视图重建后仍有效。
     */
    var onCameraShotInterrupted: (() -> Unit)?
        get() = shotInterruptedHook
        set(value) {
            shotInterruptedHook = value
            renderer?.onCameraShotInterrupted = value
        }

    private var shotInterruptedHook: (() -> Unit)? = null

    /**
     * 头→髋 span（米，渲染层取景同款 [0.25,1.5] 夹取）；无模型/无视图 null。
     * 导演层「距离越档」判定的档位基准（CU 档 = 1.45×span，ShotSolver preset）。
     */
    fun avatarSpanMeters(): Float? = renderer?.avatarSpanMeters()

    /**
     * 监督 tick 采样帧（P1，cinematic-camera-feasibility §5）：骨骼锚 + 相机
     * lookAt + Solver 遮挡集 + 档位距离的纯数据快照，判定纯函数在
     * ShotSupervision.evaluate。无模型/无激活 shot/锚点爆炸 null（本 tick 跳过）。
     * 线程语义同 [getCameraLookAt]（主线程）。
     */
    fun cameraSupervisionSample(): com.neethu.corelib.camera.ShotSupervision.SupervisionSample? =
        renderer?.supervisionSample()

    /**
     * 接触定姿锚点诊断（P1-R2 躺姿对位标定数据源）：root/hips/face 世界坐标
     * + 生效接触目标；ai_cmd `pose_state` 附带。无模型 null。主线程。
     */
    fun getContactAnchorDebugInfo(): String? = renderer?.contactAnchorDebug()

    /**
     * Release the camera-shot mode. The camera stays where it is; gestures
     * behave exactly as before.
     */
    fun clearCameraShot() {
        renderer?.clearCameraShot()
    }

    /**
     * The last requested [CameraShot] (camera mode), or `null` when released
     * or no view is attached. Note: manual camera control cancels the glide
     * but keeps the mode.
     */
    override fun getActiveCameraShot(): CameraShot? {
        return renderer?.getActiveCameraShot()
    }

    /**
     * Capture the next rendered frame as a [android.graphics.Bitmap] and pass
     * it to [onCaptured] (on the main thread). Fails (returns `false`) when no
     * view is attached or rendering is paused.
     */
    fun captureFrame(onCaptured: (Bitmap?) -> Unit): Boolean {
        val r = renderer ?: return false
        return r.captureNextFrame(onCaptured)
    }
}

/**
 * Create and remember an [AvatarController] across recompositions.
 *
 * ```kotlin
 * val controller = rememberAvatarController()
 * ```
 */
@Composable
fun rememberAvatarController(): AvatarController {
    return remember { AvatarController() }
}
