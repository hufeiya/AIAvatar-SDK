// jni_bridge.cpp —— JNI 入口(OpenXrHost 的 native 侧)与全局状态定义。
// 启动序列(xr_instance → xr_session → xr_swapchain → xr_passthrough 逐级构建):
//   nativeCreate:  loader → instance+探测 → GLES 绑定+会话+空间 → swapchain → 透视
//   nativeBeginXRFrame: §3.2 begin 段(XR 线程):wait/begin/locate/acquire→交数据
//   nativeEndXRFrame:   §3.2 end 段(XR 线程):主线程渲完→release→endFrame
//   nativeGetEyeInfo / nativeGetColorFormat: S0.2 供宿主建 Filament RT 池
//   nativeStop:    固定 teardown 序列(§10 #9):透视层 → swapchain → 会话 → 实例
//                  (Filament 纹理/RT/引擎由宿主先于本函数销毁,顺序在 Kotlin 侧)
#include "xr_common.h"

static XrAppState g_app;
XrAppState& app() { return g_app; }

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeCreate(JNIEnv* env, jobject /*thiz*/,
                                                 jobject appContext, jlong eglDisplay,
                                                 jlong eglContext, jfloat eyeRenderScale) {
    app().eglDisplay = reinterpret_cast<EGLDisplay>(eglDisplay);
    app().eglContext = reinterpret_cast<EGLContext>(eglContext);
    xrInitLoader(env, appContext);
    if (env->ExceptionCheck()) return 0;
    xrCreateInstanceAndProbe(env);
    if (env->ExceptionCheck()) return 0;
    xrBindGraphicsGLES(env);
    if (env->ExceptionCheck()) return 0;
    xrDumpRefreshRates(env);
    env->ExceptionClear();
    // 会话此时未 RUNNING,runtime 可能暂不生效;首帧可见时 xrRequestPreferredRefreshRate 补刀
    xrRequestPreferredRefreshRate(env);
    env->ExceptionClear();
    xrCreateEyeSwapchains(env, eyeRenderScale);
    if (env->ExceptionCheck()) return 0;
    xrSetupPassthrough(env);
    env->ExceptionClear();
    // 契约 B 手柄输入:动作集+绑定建议+attach+action space。失败只降级打日志,
    // 绝不影响会话/渲染(ExceptionClear 兜底)
    xrInputSetup(env);
    env->ExceptionClear();
    LOGI("nativeCreate 完成:instance/session/spaces/swapchain/passthrough/input 全部就绪(输入可降级),handle=%p",
         (void*)&g_app);
    return reinterpret_cast<jlong>(&g_app);
}

// S0.2 begin 段。返回码:0=帧就绪(outPoseFov/outImgIdx/outTimes 已填)
// 1=退出 2=未运行(IDLE,让线程睡) 3=运行中不可见(已交空层) -1=异常
// outPoseFov = 每眼 [px,py,pz,qx,qy,qz,qw, aL,aR,aD,aU] × 2 = 22 floats(STAGE 米制)
// outImgIdx  = [左眼图像索引, 右眼图像索引]
// outTimes   = [predictedDisplayTime, predictedDisplayPeriod](纳秒)
JNIEXPORT jint JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeBeginXRFrame(JNIEnv* env, jobject /*thiz*/,
                                                       jlong handle,
                                                       jfloatArray outPoseFov,
                                                       jintArray outImgIdx,
                                                       jlongArray outTimes) {
    if (handle != reinterpret_cast<jlong>(&g_app)) {
        jclass cls = env->FindClass("java/lang/IllegalStateException");
        if (cls) env->ThrowNew(cls, "nativeBeginXRFrame: handle 无效");
        return -1;
    }
    return xrBeginXRFrame(env, outPoseFov, outImgIdx, outTimes);
}

// S0.2 end 段(XR 线程):主线程 flushAndWait 完成后调用。返回 0=已提交
// 3=无活动帧 -1=异常
JNIEXPORT jint JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeEndXRFrame(JNIEnv* env, jobject /*thiz*/,
                                                     jlong handle, jboolean rendered) {
    if (handle != reinterpret_cast<jlong>(&g_app)) {
        jclass cls = env->FindClass("java/lang/IllegalStateException");
        if (cls) env->ThrowNew(cls, "nativeEndXRFrame: handle 无效");
        return -1;
    }
    return xrEndXRFrame(env, rendered == JNI_TRUE);
}

// 诊断旋钮:切换投影层 alpha 混合标志(验证 Pico ATW 是否跳过 alpha 层)
JNIEXPORT void JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeSetOpaqueLayer(JNIEnv* /*env*/, jobject /*thiz*/,
                                                         jboolean on) {
    app().opaqueLayer = on;
    LOGI("opaqueLayer = %s(诊断:%s alpha 混合层)", on ? "true" : "false",
         on ? "已去掉" : "带");
}

// 契约 B:OpenXrHost 在 nativeCreate 成功后把 XrInputDispatcher 交给 C++
// (GlobalRef 换手,退役引用由 XR 线程下一帧轮询前回收)。传 null 清除。
// 之后每帧轮询由 C++ 调 dispatcher 的 dispatchButton/dispatchJoystick/
// dispatchPose(原始状态),事件沿提取与监听者回调都在 Kotlin 侧。
JNIEXPORT void JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeSetInputListener(JNIEnv* env, jobject /*thiz*/,
                                                           jlong handle, jobject dispatcher) {
    if (handle != reinterpret_cast<jlong>(&g_app)) {
        jclass cls = env->FindClass("java/lang/IllegalStateException");
        if (cls) env->ThrowNew(cls, "nativeSetInputListener: handle 无效");
        return;
    }
    xrInputSetDispatcher(env, dispatcher);
}

// 一眼的目标信息(S0.2 宿主建 Filament RT 池用):
// [width, height, imageCount, tex0, tex1, ..., texN-1](GL 纹理名)
JNIEXPORT jintArray JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeGetEyeInfo(JNIEnv* env, jobject /*thiz*/,
                                                     jlong handle, jint eye) {
    if (handle != reinterpret_cast<jlong>(&g_app) || eye < 0 || eye > 1) {
        jclass cls = env->FindClass("java/lang/IllegalStateException");
        if (cls) env->ThrowNew(cls, "nativeGetEyeInfo: handle/eye 无效");
        return nullptr;
    }
    const EyeSwapchain& es = app().eyes[eye];
    jintArray arr = env->NewIntArray(3 + (jsize)es.images.size());
    if (arr == nullptr) return nullptr;
    std::vector<jint> tmp;
    tmp.reserve(3 + es.images.size());
    tmp.push_back((jint)es.width);
    tmp.push_back((jint)es.height);
    tmp.push_back((jint)es.imageCount);
    for (GLuint img : es.images) tmp.push_back((jint)img);
    env->SetIntArrayRegion(arr, 0, (jsize)tmp.size(), tmp.data());
    return arr;
}

JNIEXPORT jlong JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeGetColorFormat(JNIEnv* env, jobject /*thiz*/,
                                                         jlong handle) {
    (void)env;
    if (handle != reinterpret_cast<jlong>(&g_app)) return 0;
    return (jlong)app().colorFormat;
}

JNIEXPORT void JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeStop(JNIEnv* env, jobject /*thiz*/, jlong handle) {
    if (handle != reinterpret_cast<jlong>(&g_app)) return;
    // 固定 teardown 序列(§10 #9):透视层 → swapchain/FBO → 空间 → 会话 → messenger → 实例
    // ⚠前置条件:宿主已在主线程销毁 Filament RT/导入纹理/引擎(先于 xrDestroySwapchain)
    if (app().sessionRunning) {
        XrResult r = xrEndSession(app().session);
        if (XR_FAILED(r)) LOGW("teardown xrEndSession:%s", xrResultName(r));
        app().sessionRunning = false;
    }
    xrDestroyPassthrough(env);
    env->ExceptionClear();
    xrDestroyEyeSwapchains(env);
    env->ExceptionClear();
    // 契约 B 输入资源(action spaces + action set + 分发器 GlobalRef):
    // 必须先于 xrDestroySession(xrDestroySpace/actionSet 依赖会话存活)
    xrInputShutdown(env);
    env->ExceptionClear();
    if (app().viewSpace != XR_NULL_HANDLE) xrDestroySpace(app().viewSpace);
    if (app().stageSpace != XR_NULL_HANDLE) xrDestroySpace(app().stageSpace);
    if (app().worldSpace != XR_NULL_HANDLE && app().worldSpace != app().stageSpace)
        xrDestroySpace(app().worldSpace);
    app().viewSpace = app().stageSpace = app().worldSpace = XR_NULL_HANDLE;
    if (app().session != XR_NULL_HANDLE) {
        XrResult r = xrDestroySession(app().session);
        if (XR_FAILED(r)) LOGW("teardown xrDestroySession:%s", xrResultName(r));
        app().session = XR_NULL_HANDLE;
    }
    if (app().messenger != XR_NULL_HANDLE && app().pfnDestroyMessenger) {
        app().pfnDestroyMessenger(app().messenger);
        app().messenger = XR_NULL_HANDLE;
    }
    if (app().instance != XR_NULL_HANDLE) {
        XrResult r = xrDestroyInstance(app().instance);
        if (XR_FAILED(r)) LOGW("teardown xrDestroyInstance:%s", xrResultName(r));
        app().instance = XR_NULL_HANDLE;
    }
    LOGI("nativeStop 完成:XR 资源已按序全部销毁");
}

}  // extern "C"
