package com.neethu.avatarxr

import android.content.Context
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Log
import android.view.Surface

/**
 * OpenXR 宿主(docs/xr-openxr-feasibility.md §4.3):
 * - 用 EGL14 建 GLES3 上下文(带 16x16 pbuffer,无窗口),句柄交给 C++ 作
 *   XrGraphicsBindingOpenGLESAndroidKHR;同一 EGLContext 经 [SessionInfo] 交给
 *   Filament `Engine.Builder.sharedContext()`(§2.1 共享组,swapchain 纹理互通)。
 * - 管 XR 线程生命周期:上下文在本线程创建并 current 常驻(§3.2 C1);帧循环
 *   两段式(S0.2):nativeBeginXRFrame(XR 线程,到 acquire/wait 图像为止)→
 *   同步投递 [XrFrameSink] 到主线程(tick + Filament 渲染 + flushAndWait)→
 *   nativeEndXRFrame(XR 线程,release 图像 + xrEndFrame)。只有尚未开始的
 *   主线程任务可以取消;已经开始的渲染必须等 GPU 完成后才释放图像。
 * - 失败一律经 Listener.onFatal 上抛明确原因,由调用方决定退出——绝不静默黑屏。
 */
class OpenXrHost(
    private val appContext: Context,
    private val listener: Listener? = null,
) {
    interface Listener {
        /** 纯日志通道(C++ 已打 tag=AvatarXR,这里供 app 层再留痕/上报)。 */
        fun onLog(line: String) {}

        /**
         * nativeCreate 就绪(XR 线程 EGL 上下文 + swapchain 图像信息)。
         * 已投递到主线程;实现方在此建 Filament Engine(sharedContext)与
         * XrStereoRenderer,并 set frameSink。
         */
        fun onReady(info: SessionInfo) {}

        /** 不可恢复错误(含 xr* 失败的明确原因):线程将退出。 */
        fun onFatal(error: String)
    }

    /**
     * 主线程渲染面(§3.2 帧节拍表中间列)。OpenXrHost 在 XR 线程把 XrFrame 同步
     * 投递到主线程调用 [onXrFrame];返回前 GPU 必须已完成(flushAndWait 级别,
     * S0 同步等级 ①),图像才被 release。
     */
    interface XrFrameSink {
        /**
         * 主线程调用:tick 槽 → 设两眼相机 → beginFrame → render(左/右) →
         * endFrame → flushAndWait。返回分段耗时;异常被宿主捕获记为 ok=false。
         */
        fun onXrFrame(frame: XrFrame): SinkResult

        /**
         * §10 #9 teardown 顺序的 Filament 半场:销毁 XrStereoRenderer(RT/导入
         * 纹理/View/引擎)。宿主保证本方法先于 nativeStop(xrDestroySwapchain)
         * 在主线程执行。
         */
        fun destroy()
    }

    /** [XrFrameSink.onXrFrame] 的分段耗时(G5 帧时间拆分的主线程三段)。 */
    class SinkResult(
        val tickNs: Long,
        val cpuNs: Long,      // tick 之外的 CPU 段(相机+beginFrame/render/endFrame)
        val gpuNs: Long,      // flushAndWait(GPU 完成)
        val ok: Boolean,
        val detail: String? = null,
    )

    /** nativeCreate 就绪信息:共享 EGL 上下文 + 每眼 swapchain 图像。 */
    class SessionInfo(
        /** XR 线程建的 GLES3 上下文(android.opengl.EGLContext 对象,共享组锚点)。 */
        val eglContext: Any,
        /** 选定的 swapchain 颜色格式(GL 枚举值,S0.2 实测 GL_SRGB8_ALPHA8=0x8C43)。 */
        val colorFormat: Long,
        /** 左/右眼目标信息(尺寸与图像 GL 纹理名数组)。 */
        val leftEye: EyeInfo,
        val rightEye: EyeInfo,
        /** P2 深度层:每眼深度 swapchain 信息;null=深度层未就绪(扩展未启用/
         *  创建降级/一击停用)。纹理名供后续波次导入 Filament 作 DEPTH 附着
         *  (真实逐像素位置重投影);格式低 16 位 = GL 深度格式枚举。 */
        val leftEyeDepth: EyeInfo? = null,
        val rightEyeDepth: EyeInfo? = null,
    ) {
        class EyeInfo(
            val width: Int,
            val height: Int,
            val textureIds: IntArray,
            /** GL 格式枚举低 16 位(颜色路径 0=未填;深度路径由 xr_depth.cpp 尾缀)。 */
            val formatCode: Int = 0,
        )
    }

    // nativeBeginXRFrame 返回码(与 jni_bridge.cpp 契约一致)
    private val RC_FRAME_READY = 0
    private val RC_EXIT = 1
    private val RC_IDLE = 2
    private val RC_INVISIBLE = 3

    /** 等级②打点去重(等待器身份变化才再打一条)。 */
    private var loggedGpuWaiter: CrossThreadGpuWaiter? = null

    /** 主线程渲染面;onReady 之后由 app 写入(XR 线程读,@Volatile 换手)。 */
    @Volatile var frameSink: XrFrameSink? = null

    /**
     * C++→Kotlin 输入分发桥(契约 B):C++ 每帧轮询把原始动作状态投进这里,
     * 按下/松开事件沿提取与监听者异常隔离在 [XrInputDispatcher](纯 JVM,可单测)。
     */
    private val inputDispatcher = XrInputDispatcher { line -> Log.w(LOG_TAG, line) }

    /** 手柄输入监听(契约 B):事件在 XR 线程回调,消费方自行切主线程。 */
    @Volatile var inputListener: XrInputListener? = null
        set(value) {
            field = value
            inputDispatcher.listener = value
            // P2 手势最小接线:同一监听对象若实现了 XrHandGestureListener 就自动
            // 接入手势通道(xrapp 的 XrInteraction 一处注册收两路事件,宿主侧
            // 无需第二个注册点);显式赋值 [handGestureListener] 可单独覆盖。
            handGestureListener = value as? XrHandGestureListener
        }

    /**
     * 手势事件监听(P2「挥手回应」):[XrHandWaveDetector] 状态机识别出的手势,
     * 事件在 XR 线程回调,消费方自行切主线程。默认随 [inputListener] 自动接线
     * (见其 setter),也可显式赋值覆盖/单独注册。
     */
    @Volatile var handGestureListener: XrHandGestureListener? = null

    /**
     * 手势状态机(P2 挥手,纯 JVM 可单测):C++ 每帧双手关节采样经
     * [inputDispatcher] 转发喂入,识别出的手势回给 [handGestureListener]。
     */
    private val handWaveDetector = XrHandWaveDetector { hand, gesture ->
        handGestureListener?.onHandGesture(hand, gesture)
    }

    init {
        // 手势链路装配:C++ → dispatchHandJoints → 状态机 → handGestureListener。
        // 与手柄路径(契约 B)互相独立,任何一侧未装配不影响另一侧。
        inputDispatcher.handJointsListener = handWaveDetector
    }

    /** stop() 可取消排队中的回调,不能取消已经取得图像写入权的渲染。 */
    @Volatile private var pendingRender: FrameRenderHandoff<SinkResult>? = null

    @Volatile private var running = false

    /**
     * XR 线程是否处于帧内路径(nativeBeginXRFrame 成功 → nativeEndXRFrame 完)。
     * stop() 在销毁渲染面(sink.destroy)前等它归 false:否则档位②下 XR 线程
     * 可能正在跨线程 GPU 等待(waiter → flushAndWait),与主线程的 Filament
     * 资源销毁并发(XrStereoRenderer.destroyed 的 check-then-act 窗口,未定义
     * 行为);档位①下同样保证 destroy 不与主线程 onXrFrame 渲染半场并发。
     * runLoop 帧内写、stop() 主线程读,@Volatile 换手。
     */
    @Volatile private var frameActive = false
    private var thread: Thread? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    /** nativeCreate 返回的 C++ 会话句柄(XR 线程写入,P2 旋钮经它校验)。 */
    @Volatile private var xrHandle: Long = 0L

    /**
     * P2 字幕/聊天面板(docs/xr-openxr-feasibility.md §6 P2 表;
     * XR_KHR_android_surface_swapchain)是否已接通(XR 线程写入,帧循环读):
     * surface swapchain 创建成功后 true,quad 层位姿每帧经 [feedSubtitleQuadPose]
     * 喂入只在 true 时进行。
     */
    @Volatile private var subtitleActive = false

    fun start() = start(0.8f)

    /** Uses the given fraction of the runtime's recommended eye dimensions. */
    fun start(eyeRenderScale: Float) {
        require(eyeRenderScale in 0.5f..1.5f) { "Eye render scale must be between 0.5 and 1.5" }
        check(!running) { "OpenXrHost 已在运行" }
        running = true
        thread = Thread({ runLoop(eyeRenderScale) }, "AvatarXR-XR").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        Log.i(LOG_TAG, "OpenXrHost: XR 线程已启动")
    }

    /**
     * 阻塞收尾(主线程调用,§10 #9 顺序):①quiesce 停写字幕 → ②等 XR 线程
     * 收口当前帧([frameActive] 归 false;档位②下 XR 线程可能在跨线程 GPU
     * 等待里,先销毁 Filament 资源 = 未定义并发)→ ③主线程销毁 Filament 侧
     * (sink.destroy,先于 xrDestroySwapchain)→ ④停 XR 线程 → ⑤nativeStop
     * (runLoop finally)→ ⑥装配桥自清(泄漏收口)。
     */
    fun stop() {
        running = false
        pendingRender?.cancelIfQueued()
        // P2 字幕面板:spec(XR_KHR_android_surface_swapchain)要求 STOPPING 前
        // 必须停写 Surface——主线程 quiesce 先行(同步返回后不再有 Canvas 写),
        // 再走 Filament/XR teardown;C++ 半场(surface swapchain 销毁)在
        // runLoop finally 的 nativeSubtitleShutdown(先于 nativeStop 的
        // xrEndSession)。
        subtitleListener?.let { l ->
            try {
                l.quiesceBeforeTeardown()
            } catch (t: Throwable) {
                Log.e(LOG_TAG, "SUBTITLE: quiesceBeforeTeardown 异常(继续 teardown)", t)
            }
        }
        // UI 面板同款:主线程先停写,再走 teardown(spec STOPPING 约束)
        uiPanelListener?.let { l ->
            try {
                l.quiesceBeforeTeardown()
            } catch (t: Throwable) {
                Log.e(LOG_TAG, "UI-PANEL: quiesceBeforeTeardown 异常(继续 teardown)", t)
            }
        }
        // 等 XR 线程离开帧内路径再销毁渲染面:帧内(write frameActive=true)含
        // 主线程渲染段 onXrFrame 与档位②的 XR 线程跨线程 GPU 等待——销毁与
        // 两者并发都是 Filament 资源级未定义行为(destroyed @Volatile 只挡得住
        // check-then-act 之间的缺口,挡不住等待中途销毁)。上限与 join 同款
        // 5s,超时继续 teardown(与 join 超时同口径,不永久卡收尾)。
        thread?.let { t ->
            if (t.isAlive) {
                val deadline = System.currentTimeMillis() + 5000
                while (frameActive && t.isAlive && System.currentTimeMillis() < deadline) {
                    try {
                        t.join(50)
                    } catch (_: InterruptedException) {
                    }
                }
                if (frameActive && t.isAlive) {
                    Log.w(LOG_TAG, "OpenXrHost: XR 帧 5s 未收口,继续 teardown(与销毁并发风险自担)")
                }
            }
        }
        frameSink?.let { sink ->
            try {
                sink.destroy()
            } catch (t: Throwable) {
                Log.e(LOG_TAG, "sink.destroy 异常(继续 teardown)", t)
            }
        }
        frameSink = null
        thread?.let { t ->
            try {
                t.join(5000)
                if (t.isAlive) Log.w(LOG_TAG, "OpenXrHost: XR 线程 5s 未退出")
            } catch (_: InterruptedException) {
            }
        }
        thread = null
        // 等级②装配桥自清(临时装配缝的泄漏收口):XR 线程已全停,无帧再读;
        // 下次会话 armFrameSyncLevel(bindStereoRenderer)成对重写。此前只靠
        // xrapp 装配侧覆写,Activity 销毁后静态根一直持有已销毁渲染器的引用链。
        crossThreadGpuWaiter = null
        Log.i(LOG_TAG, "OpenXrHost: 已结束")
    }

    private fun runLoop(eyeRenderScale: Float) {
        val egl = EglCore()
        if (!egl.create()) {
            listener?.onFatal("EGL GLES3 上下文创建失败(EGL14.eglCreateContext/chooseConfig)")
            return
        }
        val handle: Long = try {
            // EGL 句柄同一份给 C++(XrGraphicsBindingOpenGLESAndroidKHR)与
            // Filament sharedContext
            nativeCreate(appContext, egl.displayHandle(), egl.contextHandle(), eyeRenderScale)
        } catch (t: Throwable) {
            egl.release()
            listener?.onFatal("OpenXR 初始化失败: ${t.message}")
            return
        }
        if (handle == 0L) {  // 双保险:C++ 失败要么抛异常要么返回 0
            egl.release()
            listener?.onFatal("OpenXR 初始化失败: nativeCreate 返回 0(见 logcat tag=AvatarXR)")
            return
        }
        xrHandle = handle
        listener?.onLog("nativeCreate OK")
        // 契约 B:C++ 持分发器 GlobalRef,每帧轮询把原始动作状态投进
        // inputDispatcher(沿提取在 Kotlin),再回调 inputListener(XR 线程)。
        nativeSetInputListener(handle, inputDispatcher)
        // P2 字幕/聊天面板(XR_KHR_android_surface_swapchain,装配缝
        // companion.subtitleListener 已接才创建):XR 线程创建 surface swapchain,
        // runtime 返回的 Surface 转主线程交消费方(Canvas 绘制);失败 loudly
        // 降级([XR-SUBTITLE] 日志 + onSubtitleUnavailable),渲染主链路照常。
        subtitleAssembly()
        // 阶段0 UI 面板 POC:第二个 surface swapchain(desired=false,资源就绪
        // 等打开;失败 loudly 降级,渲染主链路照常)
        uiPanelAssembly()
        // onReady 投主线程:实现方建 Filament Engine/渲染器并 set frameSink
        val readyInfo = SessionInfo(
            eglContext = egl.contextObject(),
            colorFormat = nativeGetColorFormat(handle),
            leftEye = eyeInfo(handle, 0),
            rightEye = eyeInfo(handle, 1),
            // P2 深度层:每眼深度纹理名(null=未就绪,消费方按无深度处理);
            // 真实逐像素深度待后续波次 corelib RT 池导入
            leftEyeDepth = eyeDepthInfoOrNull(handle, 0),
            rightEyeDepth = eyeDepthInfoOrNull(handle, 1),
        )
        mainHandler.post { if (running) listener?.onReady(readyInfo) }

        // 复用缓冲(帧循环内零分配):22 = 2 眼 × (3 位姿 + 4 四元数 + 4 FOV)
        val poseFov = FloatArray(22)
        val imgIdx = IntArray(2)
        val times = LongArray(2)
        var framesReady = 0L
        var lastRc = Int.MIN_VALUE
        // 一个帧槽贯穿 wait/begin → 主线程渲染/GPU 完成 → release/end。
        // xrWaitFrame 决定节拍;XrTime 的预测视界不能当作与 nanoTime 的时钟偏置。
        val segSum = LongArray(5)
        val segMax = LongArray(5)
        var segCount = 0
        var failedFrames = 0
        var lastSegLogNs = System.nanoTime()
        try {
            while (running) {
                val beginStart = System.nanoTime()
                val rc = nativeBeginXRFrame(handle, poseFov, imgIdx, times)
                val beginNs = System.nanoTime() - beginStart
                lastRc = rc
                when (rc) {
                    RC_EXIT -> break
                    RC_IDLE -> Thread.sleep(50)
                    RC_INVISIBLE -> Unit // native 已提交空帧(不可见/不要求渲染/位姿无效)
                    RC_FRAME_READY -> {
                        frameActive = true
                        framesReady++
                        // P2 字幕 quad 位姿:双眼中点 + yaw-billboard 纯数学
                        // (XrSubtitleQuadPose),XR 线程 begin 后即喂、end 段组层
                        // 读取(同线程无竞争);失败只丢本帧位姿,层不挂。
                        feedSubtitleQuadPose(poseFov)
                        val frame = XrFrame(
                            frameIndex = framesReady,
                            predictedDisplayTime = times[0],
                            predictedDisplayPeriod = times[1],
                            leftPoses = poseFov.copyOfRange(0, 11),
                            rightPoses = poseFov.copyOfRange(11, 22),
                            fovs = floatArrayOf(
                                poseFov[7], poseFov[8], poseFov[9], poseFov[10],
                                poseFov[18], poseFov[19], poseFov[20], poseFov[21],
                            ),
                            visible = true,
                            submitted = false,
                            leftImageIndex = imgIdx[0],
                            rightImageIndex = imgIdx[1],
                        )
                        val sink = frameSink
                        val handoff = FrameRenderHandoff<SinkResult>()
                        pendingRender = handoff
                        if (sink == null || !running) {
                            handoff.cancelIfQueued()
                        } else {
                            val msg = Message.obtain(mainHandler) {
                                if (handoff.tryStart()) {
                                    val result = try {
                                        // onXrFrame 返回前必须完成 GPU 工作,即使渲染失败。
                                        sink.onXrFrame(frame)
                                    } catch (t: Throwable) {
                                        Log.e(LOG_TAG, "onXrFrame 异常", t)
                                        SinkResult(0, 0, 0, false, Log.getStackTraceString(t))
                                    }
                                    handoff.complete(result)
                                }
                            }
                            msg.isAsynchronous = true
                            if (!mainHandler.sendMessage(msg)) handoff.cancelIfQueued()
                        }

                        val renderStart = System.nanoTime()
                        awaitRenderCompletion(handoff, frame.frameIndex)
                        var renderWaitNs = System.nanoTime() - renderStart
                        val result = handoff.result
                        // 等级②(§10 #2 退路②):主线程 renderFrame 只做 CPU 段已返回
                        // (XrStereoRenderer.deferGpuWaitToXrThread=true),GPU 完成
                        // 等待改由本 XR 线程跨线程执行——filament 1.68.3 FFence::wait
                        // 为 condition_variable 机制(signalFence 由驱动线程发出),
                        // 任意线程可等;Engine.flushAndWait = 驱动线程 glFinish +
                        // CPU Fence,GPU 完成保证与第①级相同。主线程因此在 CPU 段
                        // 结束即自由,可立刻跑下一帧的 tick/CPU。
                        // 等待器与 defer 标志由同一装配决策成对写入(xrapp
                        // XrBrainHost → 本类 companion crossThreadGpuWaiter);
                        // null = 第①级(GPU 等待已在主线程 renderFrame 内完成)。
                        // 等待时长并入「主线程等待」分段(= XR 线程栅栏等待),
                        // G5 分段结构 tick/CPU/GPU/栅栏等待不变。
                        val waiter = crossThreadGpuWaiter
                        var gpuConfirmed = true
                        // 仅在本帧真的跑过渲染段(result 非 null)时才需要跨线程
                        // 等栅栏;被取消的帧(加载窗口 sink 未接)无 GPU 写入,不空等。
                        if (waiter != null && result != null) {
                            if (loggedGpuWaiter !== waiter) {
                                loggedGpuWaiter = waiter
                                Log.i(LOG_TAG, "FRAME-SYNC: 等级②生效(XR 线程等 Filament 栅栏," +
                                    "主线程先跑下一帧;默认档仍第①级,升级由佩戴态 G5 实测决定)")
                            }
                            val fenceStart = System.nanoTime()
                            gpuConfirmed = try {
                                waiter.waitForGpuCompletion()
                            } catch (t: Throwable) {
                                Log.e(LOG_TAG, "等级②跨线程 GPU 等待异常", t)
                                false
                            }
                            renderWaitNs += System.nanoTime() - fenceStart
                        }
                        // 未渲染/失败/栅栏未确认时只交透视,绝不能用新 pose 解释
                        // 旧 swapchain 图像(等级②下等待失败也不降权提前 release
                        // ——等待为 WAIT_FOR_EVER,失败即渲染器已销毁/引擎异常)。
                        nativeEndXRFrame(handle, result?.ok == true && gpuConfirmed)
                        frameActive = false
                        pendingRender = null

                        val segments = longArrayOf(
                            beginNs, result?.tickNs ?: 0, result?.cpuNs ?: 0,
                            result?.gpuNs ?: 0, renderWaitNs)
                        for (i in segments.indices) {
                            segSum[i] += segments[i]
                            segMax[i] = maxOf(segMax[i], segments[i])
                        }
                        segCount++
                        if (result?.ok != true) failedFrames++
                        val nowNs = System.nanoTime()
                        if (nowNs - lastSegLogNs >= SEG_LOG_WINDOW_NS) {
                            Log.i(LOG_TAG,
                                ("帧分段[%ds]: %d 帧,未渲染=%d | wait/begin avg=%.2f max=%.2f ms | " +
                                    "tick avg=%.2f max=%.2f ms | CPU avg=%.2f max=%.2f ms | " +
                                    "GPU完成 avg=%.2f max=%.2f ms | 主线程等待 avg=%.2f max=%.2f ms")
                                    .format(SEG_LOG_WINDOW_NS / 1_000_000_000, segCount, failedFrames,
                                        segSum[0] / segCount / 1e6, segMax[0] / 1e6,
                                        segSum[1] / segCount / 1e6, segMax[1] / 1e6,
                                        segSum[2] / segCount / 1e6, segMax[2] / 1e6,
                                        segSum[3] / segCount / 1e6, segMax[3] / 1e6,
                                        segSum[4] / segCount / 1e6, segMax[4] / 1e6))
                            if (result?.ok == false) Log.w(LOG_TAG, "本帧未渲染: ${result.detail}")
                            segSum.fill(0)
                            segMax.fill(0)
                            segCount = 0
                            failedFrames = 0
                            lastSegLogNs = nowNs
                        }
                    }
                    else -> error("nativeBeginXRFrame 返回异常状态: $rc")
                }
            }
        } catch (t: Throwable) {
            Log.e(LOG_TAG, "XR 循环异常退出", t)
            listener?.onFatal("XR 循环异常: ${t.message}")
        } finally {
            try {
                pendingRender?.let { handoff ->
                    handoff.cancelIfQueued()
                    awaitRenderCompletion(handoff, framesReady)
                }
                if (frameActive) nativeEndXRFrame(handle, false)
                // P2 字幕面板:先于 nativeStop 销毁 surface swapchain + GlobalRef
                // (spec:STOPPING 前停写 Surface 已由 stop() 的 quiesce 满足)
                try {
                    nativeSubtitleShutdown(handle)
                } catch (t: Throwable) {
                    Log.e(LOG_TAG, "SUBTITLE: nativeSubtitleShutdown 异常", t)
                }
                // UI 面板同款 teardown
                try {
                    nativeUiPanelShutdown(handle)
                } catch (t: Throwable) {
                    Log.e(LOG_TAG, "UI-PANEL: nativeUiPanelShutdown 异常", t)
                }
                pendingRender = null
                nativeStop(handle)
            } catch (t: Throwable) {
                Log.e(LOG_TAG, "nativeStop 异常", t)
            }
            egl.release()
            Log.i(LOG_TAG, "XR 循环退出,最后 rc=$lastRc,ready 帧数=$framesReady")
        }
    }

    /**
     * 超时只取消未开始的任务。正在执行的回调可能还在写 swapchain,必须等到
     * GPU 完成后返回,没有任何超时能授予 XR 线程提前 release 的权限。
     */
    private fun awaitRenderCompletion(handoff: FrameRenderHandoff<SinkResult>, frameIndex: Long) {
        var interrupted = false
        var reported = false
        try {
            while (true) {
                try {
                    if (handoff.await(SINK_TIMEOUT_MS)) return
                } catch (_: InterruptedException) {
                    interrupted = true
                }
                if (handoff.cancelIfQueued()) {
                    Log.w(LOG_TAG, "主线程尚未开始帧 #$frameIndex,已取消排队任务")
                    return
                }
                if (!reported) {
                    Log.w(LOG_TAG, "帧 #$frameIndex 渲染尚未完成,继续持有图像等待 GPU")
                    reported = true
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun eyeInfo(handle: Long, eye: Int): SessionInfo.EyeInfo {
        val info = nativeGetEyeInfo(handle, eye)
        check(info != null && info.size >= 4 && info[2] == info.size - 3) {
            "nativeGetEyeInfo($eye) 数据异常"
        }
        val w = info[0]; val h = info[1]; val count = info[2]
        val ids = IntArray(count) { info[3 + it] }
        return SessionInfo.EyeInfo(w, h, ids)
    }

    // ── P2 字幕/聊天面板(XR_KHR_android_surface_swapchain,xr_subtitle.cpp)────

    /**
     * XR 线程,nativeCreate 成功后调:装配缝([Companion.subtitleListener])已接
     * 才创建 surface swapchain——C++ 侧 xrCreateSwapchainAndroidSurfaceKHR 由
     * runtime 一次创建 XrSwapchain 与 Android Surface(1.1.65 refpage:format/
     * sampleCount/faceCount/arraySize/mipCount 必须为 0),Surface 主线程转交
     * Canvas 消费方。失败(扩展未启用/创建被拒/异常)loudly 降级,渲染主链路
     * 照常;本会话不重试(与 xr_depth 同款 setupAttempted 纪律)。
     */
    /**
     * XR 线程,nativeCreate 成功后调:装配缝([Companion.uiPanelListener])已接
     * 才创建 surface swapchain(机制与 [subtitleAssembly] 同款;desired=false,
     * 打开/关闭由消费方走 [setUiPanelDesired])。失败 loudly 降级,渲染主链路照常。
     */
    private fun uiPanelAssembly() {
        val l = uiPanelListener ?: return
        val size = try {
            l.desiredSurfaceSize()
        } catch (t: Throwable) {
            Log.w(LOG_TAG, "UI-PANEL: desiredSurfaceSize 异常,面板停用: ${t.message}")
            return
        }
        val meters = try {
            l.desiredQuadMeters()
        } catch (t: Throwable) {
            Log.w(LOG_TAG, "UI-PANEL: desiredQuadMeters 异常,面板停用: ${t.message}")
            return
        }
        val surface: Any? = try {
            nativeEnableUiPanel(xrHandle, size.first, size.second,
                meters.first, meters.second)
        } catch (t: Throwable) {
            Log.e(LOG_TAG, "UI-PANEL: nativeEnableUiPanel 异常", t)
            null
        }
        if (surface == null) {
            Log.w(LOG_TAG, "UI-PANEL: 面板层未就绪(原因见 logcat [XR-PANEL])")
            mainHandler.post { if (running) l.onPanelUnavailable("见 logcat [XR-PANEL]") }
            return
        }
        val s = surface as? Surface
        if (s == null) {
            Log.e(LOG_TAG, "UI-PANEL: 返回对象不是 android.view.Surface(${surface.javaClass}),停用")
            mainHandler.post { if (running) l.onPanelUnavailable("Surface 类型异常") }
            return
        }
        Log.i(LOG_TAG, "UI-PANEL: surface swapchain 就绪(${size.first}×${size.second}),Surface 已交装配缝(desired=false 待打开)")
        mainHandler.post { if (running) l.onPanelSurface(s, size.first, size.second) }
    }

    private fun subtitleAssembly() {
        val l = subtitleListener ?: return
        val size = try {
            l.desiredSurfaceSize()
        } catch (t: Throwable) {
            Log.w(LOG_TAG, "SUBTITLE: desiredSurfaceSize 异常,字幕面板停用: ${t.message}")
            return
        }
        val cfg = XrSubtitleQuadPose.Config.DEFAULT
        val surface: Any? = try {
            nativeEnableSubtitlePanel(xrHandle, size.first, size.second,
                cfg.widthMeters, cfg.heightMeters)
        } catch (t: Throwable) {
            Log.e(LOG_TAG, "SUBTITLE: nativeEnableSubtitlePanel 异常", t)
            null
        }
        if (surface == null) {
            Log.w(LOG_TAG, "SUBTITLE: 字幕层未就绪(几何 distance=${cfg.distanceMeters}m " +
                "size=${cfg.widthMeters}×${cfg.heightMeters}m;原因见 logcat [XR-SUBTITLE])")
            mainHandler.post { if (running) l.onSubtitleUnavailable("见 logcat [XR-SUBTITLE]") }
            return
        }
        val s = surface as? Surface
        if (s == null) {
            Log.e(LOG_TAG, "SUBTITLE: 返回对象不是 android.view.Surface(${surface.javaClass}),停用")
            mainHandler.post { if (running) l.onSubtitleUnavailable("Surface 类型异常") }
            return
        }
        subtitleActive = true
        Log.i(LOG_TAG, "SUBTITLE: surface swapchain 就绪(${size.first}×${size.second}),Surface 已交装配缝")
        mainHandler.post { if (running) l.onSubtitleSurface(s, size.first, size.second) }
    }

    /**
     * XR 线程,begin 就绪后调:双眼中点(左/右眼位姿平均)交纯数学
     * [XrSubtitleQuadPose.fromHeadPose] 算 quad 位姿喂 C++;未接通/无效位姿只跳
     * 本帧,层不挂(单测在 XrSubtitleQuadPoseTest 覆盖数学,本方法只做搬运)。
     */
    private fun feedSubtitleQuadPose(poseFov: FloatArray) {
        if (!subtitleActive) return
        // outPoseFov 布局契约(xr_frame.cpp 文件头):每眼 11 floats × 2,
        // [0..10]=左眼 [11..21]=右眼,0..2 位姿 / 3..6 四元数
        val mx = (poseFov[0] + poseFov[11]) * 0.5f
        val my = (poseFov[1] + poseFov[12]) * 0.5f
        val mz = (poseFov[2] + poseFov[13]) * 0.5f
        val q = XrSubtitleQuadPose.fromHeadPose(
            mx, my, mz, poseFov[3], poseFov[4], poseFov[5], poseFov[6],
            XrSubtitleQuadPose.Config.DEFAULT)
        if (!q.valid) return
        nativeSetSubtitleQuadPose(xrHandle, q.px, q.py, q.pz, q.qx, q.qy, q.qz, q.qw)
    }

    /**
     * P2 深度层:每眼深度 swapchain 信息([SessionInfo.EyeInfo],格式低 16 位在
     * formatCode)。布局契约与 nativeGetEyeInfo 同构再带格式尾缀:
     * [w, h, count, tex0..texN-1, formatLow16],故 count == size - 4。
     * null = 深度层未就绪(扩展未启用/创建降级/一击停用),消费方按无深度处理。
     */
    private fun eyeDepthInfoOrNull(handle: Long, eye: Int): SessionInfo.EyeInfo? =
        XrEyeDepthLayout.parseOrNull(nativeGetEyeDepthInfo(handle, eye))?.let {
            SessionInfo.EyeInfo(it.width, it.height, it.textureIds, formatCode = it.formatCode)
        }

    private external fun nativeCreate(
        appContext: Context, eglDisplay: Long, eglContext: Long, eyeRenderScale: Float): Long
    private external fun nativeBeginXRFrame(
        handle: Long, outPoseFov: FloatArray, outImgIdx: IntArray, outTimes: LongArray): Int
    private external fun nativeEndXRFrame(handle: Long, rendered: Boolean): Int
    private external fun nativeGetEyeInfo(handle: Long, eye: Int): IntArray?
    private external fun nativeGetColorFormat(handle: Long): Long
    private external fun nativeSetInputListener(handle: Long, dispatcher: XrInputDispatcher?)
    private external fun nativeStop(handle: Long)

    /** 诊断旋钮(§10 五轮):true=投影层置 0 层标志(不透明,盖住透视层)。 */
    fun setOpaqueLayer(on: Boolean) = nativeSetOpaqueLayer(on)
    private external fun nativeSetOpaqueLayer(on: Boolean)

    // ── P2 批次二旋钮(两子项互相独立;XR 线程 nativeCreate 前/后均可调)──────

    /**
     * P2「固定注视点渲染」旋钮(缺省 [XrFoveationProfile.DEFAULT] = 开/MEDIUM/0,
     * dynamic=DISABLED 固定口径)。未 start() 前调用只存配置,会话建立时生效;
     * 会话已在则重建 profile 立即生效。配置非法抛 IllegalArgumentException。
     * 扩展缺失/创建/应用失败:logcat [XR-FOV] loudly 降级停用,渲染主链路照常。
     */
    fun setFoveationProfile(profile: XrFoveationProfile = XrFoveationProfile.DEFAULT) {
        profile.validated()
        nativeSetFoveationProfile(xrHandle, profile.enabled, profile.level.code,
            profile.verticalOffset)
    }

    private external fun nativeSetFoveationProfile(
        handle: Long, enabled: Boolean, level: Int, verticalOffset: Float)

    /**
     * P2「提交深度层做位置重投影」旋钮(缺省 [XrDepthLayerConfig.DEFAULT] = 开,
     * nearZ=0.05/farZ=100,与 corelib 渲染投影 §3.4 n/f=0.05/s、100/s 对齐)。
     * 未 start() 前调用只存配置;关闭即时生效(下一帧起不带深度层)。配置非法
     * 抛 IllegalArgumentException。扩展缺失/创建失败/runtime 拒绝:logcat
     * [XR-DEPTH] loudly 降级停用(一击),渲染主链路照常。
     */
    fun setDepthLayerEnabled(config: XrDepthLayerConfig = XrDepthLayerConfig.DEFAULT) {
        config.validated()
        nativeSetDepthLayer(xrHandle, config.enabled, config.nearZ, config.farZ)
    }

    private external fun nativeSetDepthLayer(handle: Long, enabled: Boolean, nearZ: Float,
                                             farZ: Float)
    private external fun nativeGetEyeDepthInfo(handle: Long, eye: Int): IntArray?

    // ── P2 字幕/聊天面板(JNI 契约在 xr_subtitle.cpp;FeatureFlags 关时全程不触
    //    碰。assembly/runLoop 挂点见本文件 [subtitleAssembly]/[feedSubtitleQuadPose]
    //    /stop()/runLoop finally)──

    /** 置 desired=true 并创建 surface swapchain,返回 Surface jobject(null=降级)。 */
    private external fun nativeEnableSubtitlePanel(
        handle: Long, width: Int, height: Int, widthMeters: Float, heightMeters: Float): Any?

    /** 喂 quad 层位姿(STAGE 米;数学在 [XrSubtitleQuadPose],每帧 begin 后调用)。 */
    private external fun nativeSetSubtitleQuadPose(
        handle: Long, px: Float, py: Float, pz: Float, qx: Float, qy: Float, qz: Float, qw: Float)

    /** teardown(xrEndSession 之前):销毁 surface swapchain + GlobalRef。 */
    private external fun nativeSubtitleShutdown(handle: Long)

    // ── 阶段0 UI 面板 POC(JNI 契约在 xr_panel.cpp;与字幕同机制,资源装配期
    //    创建(desired=false 不抢戏),打开/关闭走 [setUiPanelDesired],位姿
    //    世界锁定由打开方一次性喂入)──

    /** 装配期创建 surface swapchain( desired=false),返回 Surface jobject(null=降级)。 */
    private external fun nativeEnableUiPanel(
        handle: Long, width: Int, height: Int, widthMeters: Float, heightMeters: Float): Any?

    /** 面板打开/关闭(主线程可调,C++ 侧 mutex 兜底;false=停挂层,资源保留)。 */
    private external fun nativeSetUiPanelDesired(handle: Long, enabled: Boolean)

    /** 面板位姿(STAGE 米;打开时一次性喂入,世界锁定不逐帧跟随)。 */
    private external fun nativeSetUiPanelQuadPose(
        handle: Long, px: Float, py: Float, pz: Float, qx: Float, qy: Float, qz: Float, qw: Float)

    /** teardown(xrEndSession 之前):销毁 surface swapchain + GlobalRef。 */
    private external fun nativeUiPanelShutdown(handle: Long)

    /**
     * 面板打开(xrapp UiPanel,主线程):喂世界锁定位姿并置 desired=true,
     * 下一帧起挂 quad 层。位姿非法时 C++ 侧 poseValid=false 不挂层。
     */
    fun setUiPanelQuadPose(
        px: Float, py: Float, pz: Float, qx: Float, qy: Float, qz: Float, qw: Float,
    ) = nativeSetUiPanelQuadPose(xrHandle, px, py, pz, qx, qy, qz, qw)

    /** 面板打开/关闭(true=挂层;false=停挂层,surface 资源留待 teardown)。 */
    fun setUiPanelDesired(on: Boolean) = nativeSetUiPanelDesired(xrHandle, on)

    /**
     * 等级②跨线程 GPU 完成等待器(§10 #2 退路②,由 corelib 渲染层
     * XrStereoRenderer.waitForGpuCompletionCrossThread 实现——本模块不依赖
     * corelib,经 xrapp 装配桥接线):XR 线程在主线程渲染段返回后、release
     * 图像前调用。语义必须与第①级的 `flushAndWait` 等价:驱动线程 glFinish +
     * CPU Fence,返回 true 才允许 release 并提交本帧。
     */
    interface CrossThreadGpuWaiter {
        /** XR 线程调用,阻塞至 GPU 完成。false = 失败(本帧按未渲染降级为透视)。 */
        fun waitForGpuCompletion(): Boolean
    }

    /**
     * P2「字幕/聊天面板」装配缝(docs/xr-openxr-feasibility.md §6 P2 表;
     * XR_KHR_android_surface_swapchain)。实现方(xrapp SubtitlePanel)用 Canvas
     * 把会话文本画进 runtime 创建的 Surface,C++(xr_subtitle.cpp)把它作为
     * XrCompositionLayerQuad 提交。回调线程:除 [quiesceBeforeTeardown] 在
     * stop() 主线程同步执行外,其余均在主线程(post 自 XR 线程)。
     */
    interface SubtitleListener {
        /** 请求的 Surface 像素尺寸(xrCreateSwapchainAndroidSurfaceKHR 的 w/h)。 */
        fun desiredSurfaceSize(): Pair<Int, Int>

        /** Surface 就绪(主线程):实现方自此可 lockCanvas 绘制。 */
        fun onSubtitleSurface(surface: Surface, width: Int, height: Int)

        /** 字幕层未就绪(扩展未启用/创建失败;主线程,消费方落 state 不静默)。 */
        fun onSubtitleUnavailable(reason: String)

        /**
         * teardown 前停写 Surface(spec:STOPPING 前必须停写;stop() 主线程同步
         * 调用,返回后不得再有 lockCanvas 写入)。
         */
        fun quiesceBeforeTeardown()
    }

    /**
     * 阶段0 UI 面板 POC 装配缝(与 [SubtitleListener] 同模式;实现方 xrapp
     * UiPanel 用 Android View 树把可交互 UI 画进 runtime Surface,xr_panel.cpp
     * 作为第二个 XrCompositionLayerQuad 提交)。回调线程:除 quiesceBeforeTeardown
     * 在 stop() 主线程同步执行外,其余均在主线程(post 自 XR 线程)。
     */
    interface UiPanelListener {
        /** 请求的 Surface 像素尺寸(xrCreateSwapchainAndroidSurfaceKHR 的 w/h)。 */
        fun desiredSurfaceSize(): Pair<Int, Int>

        /** quad 物理尺寸(米;宽高比应与像素尺寸一致防拉伸)。 */
        fun desiredQuadMeters(): Pair<Float, Float>

        /** Surface 就绪(主线程):实现方自此可 lockCanvas 绘制。 */
        fun onPanelSurface(surface: Surface, width: Int, height: Int)

        /** 面板层未就绪(扩展未启用/创建失败;主线程,消费方落 state 不静默)。 */
        fun onPanelUnavailable(reason: String)

        /** teardown 前停写 Surface(stop() 主线程同步调用,返回后不得再写入)。 */
        fun quiesceBeforeTeardown()
    }

    companion object {
        const val LOG_TAG = "AvatarXR"

        /** 等待诊断周期;只可取消尚未开始的任务,不释放正在渲染的图像。 */
        const val SINK_TIMEOUT_MS = 300L

        /** G5 帧分段日志窗口。 */
        const val SEG_LOG_WINDOW_NS = 10_000_000_000L

        /**
         * 等级②装配桥(跨模块静态,属临时装配缝;正式装配缝 = 渲染器随宿主
         * 实例注入,待 xrapp 装配波次收口):xrapp(XrBrainHost,读
         * XRFeatureFlags.XR_FENCE_PIPELINE_LEVEL)在 bindStereoRenderer 装配点
         * 与 XrStereoRenderer.deferGpuWaitToXrThread **成对**写入/清除——
         * 非 null = 当前渲染器已 defer GPU 等待,XR 线程在 release 前调用
         * [CrossThreadGpuWaiter.waitForGpuCompletion];null = 第①级(GPU 等待
         * 已在主线程 renderFrame 内完成)。会话重建时整对重写;渲染器销毁后
         * waitForGpuCompletion 返回 false(帧降级为透视,不静默带病提交)。
         * 泄漏收口:[stop] 尾部自清(XR 线程全停后;此前只靠下次装配覆写,
         * Activity 销毁后静态根持有已销毁渲染器的整条引用链)。
         */
        @Volatile var crossThreadGpuWaiter: CrossThreadGpuWaiter? = null

        /**
         * P2 字幕面板装配缝(临时装配缝,与 [crossThreadGpuWaiter] 同款模式;
         * 正式装配缝 = 宿主实例注入,归装配波次收口):xrapp(XrBrainHost,读
         * XRFeatureFlags.XR_SUBTITLE_PANEL)在装配期写入,runLoop 的
         * subtitleAssembly/feedSubtitleQuadPose/stop()/finally teardown 四个挂点
         * 消费。null = 功能关闭(FeatureFlags 关或未装配,全程零开销)。
         */
        @Volatile var subtitleListener: SubtitleListener? = null

        /**
         * 阶段0 UI 面板 POC 装配缝(与 [subtitleListener] 同款临时装配缝):
         * xrapp(MainActivity,读 XRFeatureFlags.XR_UI_PANEL)在装配期写入,
         * runLoop 的 uiPanelAssembly/stop()/finally teardown 三个挂点消费。
         * null = 功能关闭(FeatureFlags 关或未装配,全程零开销)。
         */
        @Volatile var uiPanelListener: UiPanelListener? = null

        init {
            System.loadLibrary("avatarxr")
            Log.i(LOG_TAG, "libavatarxr.so 已加载(Khronos openxr_loader_for_android 1.1.65)")
        }
    }
}

/**
 * 最小 EGL 环境:无窗口渲染(pbuffer),GLES3,共享给 OpenXR swapchain 与
 * (S0.2 起)Filament 驱动线程。
 */
private class EglCore {
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var config: EGLConfig? = null

    fun create(): Boolean {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) {
            Log.e(OpenXrHost.LOG_TAG, "eglGetDisplay 失败")
            return false
        }
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            Log.e(OpenXrHost.LOG_TAG, "eglInitialize 失败 error=0x%04x"
                .format(EGL14.eglGetError()))
            return false
        }
        // pbuffer 表面 + GLES3 + RGBA8:XR 侧渲染目标都是 swapchain FBO,
        // pbuffer 仅为了让上下文可 current。
        val attribList = intArrayOf(
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT(EGL14 未导出该常量名)
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribList, 0, configs, 0, 1, num, 0) || num[0] < 1) {
            Log.e(OpenXrHost.LOG_TAG, "eglChooseConfig 失败 error=0x%04x"
                .format(EGL14.eglGetError()))
            return false
        }
        config = configs[0]
        val pbuffer = intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE)
        surface = EGL14.eglCreatePbufferSurface(display, config, pbuffer, 0)
        if (surface == EGL14.EGL_NO_SURFACE) {
            Log.e(OpenXrHost.LOG_TAG, "eglCreatePbufferSurface 失败 error=0x%04x"
                .format(EGL14.eglGetError()))
            return false
        }
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (context == EGL14.EGL_NO_CONTEXT) {
            Log.e(OpenXrHost.LOG_TAG, "eglCreateContext(GLES3) 失败 error=0x%04x"
                .format(EGL14.eglGetError()))
            return false
        }
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
            Log.e(OpenXrHost.LOG_TAG, "eglMakeCurrent 失败 error=0x%04x"
                .format(EGL14.eglGetError()))
            return false
        }
        Log.i(OpenXrHost.LOG_TAG,
            "EGL GLES3 上下文就绪 display=0x%x context=0x%x(EGL %d.%d)".format(
                display.nativeHandle, context.nativeHandle, version[0], version[1]))
        return true
    }

    fun displayHandle(): Long = display.nativeHandle
    fun contextHandle(): Long = context.nativeHandle

    /** EGLContext 对象本体(交 Filament Engine.Builder.sharedContext(Object))。 */
    fun contextObject(): Any = context

    fun release() {
        EGL14.eglMakeCurrent(
            display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
        if (display != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(display)
        context = EGL14.EGL_NO_CONTEXT
        surface = EGL14.EGL_NO_SURFACE
        display = EGL14.EGL_NO_DISPLAY
    }
}
