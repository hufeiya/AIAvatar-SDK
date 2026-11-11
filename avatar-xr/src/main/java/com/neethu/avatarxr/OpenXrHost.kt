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
    ) {
        class EyeInfo(val width: Int, val height: Int, val textureIds: IntArray)
    }

    // nativeBeginXRFrame 返回码(与 jni_bridge.cpp 契约一致)
    private val RC_FRAME_READY = 0
    private val RC_EXIT = 1
    private val RC_IDLE = 2
    private val RC_INVISIBLE = 3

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
        }

    /** stop() 可取消排队中的回调,不能取消已经取得图像写入权的渲染。 */
    @Volatile private var pendingRender: FrameRenderHandoff<SinkResult>? = null

    @Volatile private var running = false
    private var thread: Thread? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun start() {
        check(!running) { "OpenXrHost 已在运行" }
        running = true
        thread = Thread({ runLoop() }, "AvatarXR-XR").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        Log.i(LOG_TAG, "OpenXrHost: XR 线程已启动")
    }

    /**
     * 阻塞收尾(主线程调用,§10 #9 顺序):①主线程销毁 Filament 侧
     * (sink.destroy,先于 xrDestroySwapchain)→ ②停 XR 线程 → ③nativeStop。
     */
    fun stop() {
        running = false
        pendingRender?.cancelIfQueued()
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
        Log.i(LOG_TAG, "OpenXrHost: 已结束")
    }

    private fun runLoop() {
        val egl = EglCore()
        if (!egl.create()) {
            listener?.onFatal("EGL GLES3 上下文创建失败(EGL14.eglCreateContext/chooseConfig)")
            return
        }
        val handle: Long = try {
            // EGL 句柄同一份给 C++(XrGraphicsBindingOpenGLESAndroidKHR)与
            // Filament sharedContext
            nativeCreate(appContext, egl.displayHandle(), egl.contextHandle())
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
        listener?.onLog("nativeCreate OK")
        // 契约 B:C++ 持分发器 GlobalRef,每帧轮询把原始动作状态投进
        // inputDispatcher(沿提取在 Kotlin),再回调 inputListener(XR 线程)。
        nativeSetInputListener(handle, inputDispatcher)
        // onReady 投主线程:实现方建 Filament Engine/渲染器并 set frameSink
        val readyInfo = SessionInfo(
            eglContext = egl.contextObject(),
            colorFormat = nativeGetColorFormat(handle),
            leftEye = eyeInfo(handle, 0),
            rightEye = eyeInfo(handle, 1),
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
        var frameActive = false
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
                        val renderWaitNs = System.nanoTime() - renderStart
                        val result = handoff.result
                        // 未渲染/失败时只交透视,绝不能用新 pose 解释旧 swapchain 图像。
                        nativeEndXRFrame(handle, result?.ok == true)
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

    private external fun nativeCreate(appContext: Context, eglDisplay: Long, eglContext: Long): Long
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

    companion object {
        const val LOG_TAG = "AvatarXR"

        /** 等待诊断周期;只可取消尚未开始的任务,不释放正在渲染的图像。 */
        const val SINK_TIMEOUT_MS = 300L

        /** G5 帧分段日志窗口。 */
        const val SEG_LOG_WINDOW_NS = 10_000_000_000L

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
