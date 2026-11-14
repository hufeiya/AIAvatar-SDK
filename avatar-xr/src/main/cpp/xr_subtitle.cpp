// xr_subtitle.cpp —— P2「字幕/聊天面板」实现(接口见 xr_subtitle.h)。
// JNI 导出放在本文件:jni_bridge.cpp 归并行工位,JNI 按符号名导出,所在编译
// 单元不限(与 jni_bridge 同一 .so,xr_depth.cpp 同款做法)。
#include "xr_subtitle.h"

#include <cmath>
#include <cstring>

namespace {

XrSubtitleLayerState g_subtitle;

bool enabledHas(const char* name) {
    for (const auto& e : app().enabledExtensions)
        if (e == name) return true;
    return false;
}

}  // namespace

XrSubtitleLayerState& subtitleLayer() { return g_subtitle; }

bool xrSubtitleExtEnabled() {
    return enabledHas(XR_KHR_ANDROID_SURFACE_SWAPCHAIN_EXTENSION_NAME);
}

bool xrSubtitleFrameEnabled() {
    return g_subtitle.active && g_subtitle.desired.load(std::memory_order_relaxed) &&
           !g_subtitle.sessionDisabled;
}

jobject xrSubtitleCreateSurface(JNIEnv* env, uint32_t width, uint32_t height,
                                float widthMeters, float heightMeters) {
    g_subtitle.width = width;
    g_subtitle.height = height;
    g_subtitle.widthMeters = widthMeters;
    g_subtitle.heightMeters = heightMeters;
    if (g_subtitle.setupAttempted) {
        // 本会话已尝试过:成功则复用既有 Surface,失败不重试(与 xr_depth 同款);
        // 存的是自持 Global,回传前包 Local(见下方引用类别说明)
        return g_subtitle.surfaceGlobal ? env->NewLocalRef(g_subtitle.surfaceGlobal) : nullptr;
    }
    g_subtitle.setupAttempted = true;
    g_subtitle.extEnabled = xrSubtitleExtEnabled();
    if (!g_subtitle.extEnabled) {
        LOGW("[XR-SUBTITLE] 字幕面板降级停用:XR_KHR_android_surface_swapchain 未启用"
             "(S0 dump 确认 runtime 可用;启用点在 xr_instance.cpp wanted 清单——非本工位"
             "文件,wave followUps)");
        return nullptr;
    }
    if (app().session == XR_NULL_HANDLE) {
        LOGW("[XR-SUBTITLE] 停用:会话未创建(只应在 nativeCreate 之后调用)");
        return nullptr;
    }
    if (width == 0 || height == 0 || !std::isfinite(widthMeters) || !std::isfinite(heightMeters) ||
        widthMeters <= 0.0f || heightMeters <= 0.0f) {
        LOGW("[XR-SUBTITLE] 停用:非法尺寸 w=%u h=%u wm=%f hm=%f(要求正有限值)",
             width, height, widthMeters, heightMeters);
        return nullptr;
    }
    PFN_xrVoidFunction p = nullptr;
    XrResult rp = xrGetInstanceProcAddr(app().instance, "xrCreateSwapchainAndroidSurfaceKHR", &p);
    if (XR_FAILED(rp) || p == nullptr) {
        LOGW("[XR-SUBTITLE] 字幕面板降级停用:xrGetInstanceProcAddr("
             "xrCreateSwapchainAndroidSurfaceKHR) 失败:%s(扩展已启用但 loader/runtime "
             "未导出——PICO 侧实现缺口,如实降级)", xrResultName(rp));
        return nullptr;
    }
    const auto pfnCreate = reinterpret_cast<PFN_xrCreateSwapchainAndroidSurfaceKHR>(p);

    // 1.1.65 refpage:format/sampleCount/faceCount/arraySize/mipCount 必须为 0;
    // usageFlags 无特殊位要求取 0;width/height = 请求的 Surface 像素尺寸。
    XrSwapchainCreateInfo sci{XR_TYPE_SWAPCHAIN_CREATE_INFO};
    sci.width = static_cast<int32_t>(width);
    sci.height = static_cast<int32_t>(height);
    sci.usageFlags = 0;
    jobject surface = nullptr;
    XrResult r = pfnCreate(app().session, &sci, &g_subtitle.swapchain, &surface);
    if (XR_FAILED(r) || surface == nullptr) {
        LOGW("[XR-SUBTITLE] 字幕面板降级停用:xrCreateSwapchainAndroidSurfaceKHR 失败:%s"
             "(w=%u h=%u)", xrResultName(r), width, height);
        g_subtitle.swapchain = XR_NULL_HANDLE;
        return nullptr;
    }
    // GlobalRef:Surface 生命周期由 C++ 自持(xrDestroySwapchain 之后 DeleteGlobalRef)。
    // ⚠ xrCreateSwapchainAndroidSurfaceKHR 返回的 jobject 引用类别 spec 未规定:
    //   PICO 实测直接回传 runtime 持有的 Global(对它调 DeleteLocalRef = CheckJNI
    //   abort→SIGABRT,2026-11-12 真机启动闪退实锤);Venture 等 runtime 参考实现
    //   则回传 NewLocalRef 包装的 Local。安全姿势 = 只 NewGlobalRef 提升自持,原
    //   引用一律不再触碰:Local 随 JNI 帧弹出自动回收;Runtime-Global 归 runtime
    //   处置(若其销毁语义遗留该 Global,泄漏 ≤1 jobject/次,可接受)。
    g_subtitle.surfaceGlobal = env->NewGlobalRef(surface);
    if (g_subtitle.surfaceGlobal == nullptr) {
        LOGW("[XR-SUBTITLE] 字幕面板降级停用:NewGlobalRef(Surface) 失败");
        xrDestroySwapchain(g_subtitle.swapchain);
        g_subtitle.swapchain = XR_NULL_HANDLE;
        return nullptr;
    }
    g_subtitle.active = true;
    LOGI("[XR-SUBTITLE] 字幕面板就绪:surface swapchain %ux%u(quad %.2f×%.2f m);"
         "Canvas 内容(xrapp SubtitlePanel)→ XrCompositionLayerQuad,合成器采样,"
         "无 acquire/wait/release(spec:该 swapchain 唯一合法调用 = xrDestroySwapchain)",
         width, height, widthMeters, heightMeters);
    // 回传 Kotlin 用新 Local 包装:CheckJNI 不喜欢 native 向 Java 直接回传 Global,
    // 且 Kotlin 侧本就自持一份 Java 引用,此处 Local 随返回即收。
    return env->NewLocalRef(g_subtitle.surfaceGlobal);
}

void xrSubtitleShutdown(JNIEnv* env) {
    g_subtitle.desired.store(false, std::memory_order_relaxed);
    g_subtitle.poseValid = false;
    if (g_subtitle.swapchain != XR_NULL_HANDLE) {
        XrResult r = xrDestroySwapchain(g_subtitle.swapchain);
        if (XR_FAILED(r)) LOGW("[XR-SUBTITLE] xrDestroySwapchain 失败:%s", xrResultName(r));
        g_subtitle.swapchain = XR_NULL_HANDLE;
    }
    g_subtitle.active = false;
    // GlobalRef 在 swapchain 销毁之后释放(spec:STOPPING 前停写已由 Kotlin 侧
    // quiesce 满足;此处只是回收引用)
    if (g_subtitle.surfaceGlobal != nullptr && env != nullptr) {
        env->DeleteGlobalRef(g_subtitle.surfaceGlobal);
        g_subtitle.surfaceGlobal = nullptr;
    }
    LOGI("[XR-SUBTITLE] teardown 完成(swapchain + GlobalRef 已销毁)");
}

void xrSubtitleApplyConfig(bool enabled) {
    g_subtitle.desired.store(enabled, std::memory_order_relaxed);
    LOGI("[XR-SUBTITLE] 配置:desired=%s%s", enabled ? "开" : "关",
         enabled ? "" : "(停挂层,surface 资源留待 teardown 统一销毁)");
}

void xrSubtitleSetQuadPose(float px, float py, float pz,
                           float qx, float qy, float qz, float qw) {
    std::lock_guard<std::mutex> lk(g_subtitle.poseMutex);
    g_subtitle.pose.position = {px, py, pz};
    g_subtitle.pose.orientation = {qx, qy, qz, qw};
    g_subtitle.poseValid = std::isfinite(px) && std::isfinite(py) && std::isfinite(pz) &&
                           std::isfinite(qx) && std::isfinite(qy) && std::isfinite(qz) &&
                           std::isfinite(qw);
}

bool xrSubtitleAttachLayer(XrCompositionLayerBaseHeader** outSlot) {
    if (!xrSubtitleFrameEnabled() || !g_subtitle.poseValid) return false;
    std::lock_guard<std::mutex> lk(g_subtitle.poseMutex);
    XrCompositionLayerQuad* q = &g_subtitle.quad;
    q->type = XR_TYPE_COMPOSITION_LAYER_QUAD;
    q->next = nullptr;
    // §3.3 alpha 链路:Canvas 内容预乘 alpha(Android 绘制管线默认),声明
    // TEXTURE_SOURCE_ALPHA 与投影层同款;PICO 对 quad 层的混合行为待真机核
    q->layerFlags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
    q->space = app().worldSpace;
    q->eyeVisibility = XR_EYE_VISIBILITY_BOTH;
    q->subImage.swapchain = g_subtitle.swapchain;
    q->subImage.imageArrayIndex = 0;
    q->subImage.imageRect.offset = {0, 0};
    q->subImage.imageRect.extent = {static_cast<int32_t>(g_subtitle.width),
                                    static_cast<int32_t>(g_subtitle.height)};
    q->pose = g_subtitle.pose;
    q->size = {g_subtitle.widthMeters, g_subtitle.heightMeters};
    *outSlot = reinterpret_cast<XrCompositionLayerBaseHeader*>(q);
    return true;
}

bool xrSubtitleDisableForSession(const char* why) {
    if (g_subtitle.sessionDisabled) return true;
    g_subtitle.sessionDisabled = true;
    LOGE("[XR-SUBTITLE] 字幕面板本会话停用(%s):下一帧起不带 quad 层,渲染主链路照常",
         why);
    return true;
}

std::string xrSubtitleStatusLine() {
    if (g_subtitle.setupAttempted && !g_subtitle.extEnabled)
        return "ext-not-enabled(xr_instance.cpp wanted 清单未含本扩展,见 wave followUps)";
    if (!g_subtitle.active)
        return g_subtitle.setupAttempted ? "create-failed(见 [XR-SUBTITLE] 日志)" : "not-setup";
    if (g_subtitle.sessionDisabled) return "session-disabled(endFrame 拒绝后一击停用)";
    return (g_subtitle.desired.load(std::memory_order_relaxed) ? "active " : "inactive ") +
           std::to_string(g_subtitle.width) + "x" + std::to_string(g_subtitle.height) +
           (g_subtitle.poseValid ? " pose=ok" : " pose=none");
}

extern "C" {

// OpenXrHost.runLoop(XR 线程,nativeCreate 成功后)调:置 desired=true 并创建
// surface swapchain,返回 Surface jobject(null=降级,原因在 [XR-SUBTITLE] 日志)。
JNIEXPORT jobject JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeEnableSubtitlePanel(JNIEnv* env, jobject /*thiz*/,
                                                              jlong handle, jint width,
                                                              jint height, jfloat widthMeters,
                                                              jfloat heightMeters) {
    if (handle == 0) return nullptr;  // 尚未 start:静默(装配缝时序兜底)
    if (handle != reinterpret_cast<jlong>(&app())) {
        jclass cls = env->FindClass("java/lang/IllegalStateException");
        if (cls) env->ThrowNew(cls, "nativeEnableSubtitlePanel: handle 无效");
        return nullptr;
    }
    xrSubtitleApplyConfig(true);
    if (env->ExceptionCheck()) return nullptr;
    return xrSubtitleCreateSurface(env, static_cast<uint32_t>(width),
                                   static_cast<uint32_t>(height),
                                   static_cast<float>(widthMeters),
                                   static_cast<float>(heightMeters));
}

// OpenXrHost.runLoop(XR 线程,begin 就绪后)调:喂 quad 层位姿(数学在 Kotlin
// XrSubtitleQuadPose,纯 JVM 单测覆盖)。非法句柄静默丢弃(不影响渲染)。
JNIEXPORT void JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeSetSubtitleQuadPose(JNIEnv* /*env*/, jobject /*thiz*/,
                                                              jlong handle, jfloat px, jfloat py,
                                                              jfloat pz, jfloat qx, jfloat qy,
                                                              jfloat qz, jfloat qw) {
    if (handle != reinterpret_cast<jlong>(&app())) return;
    xrSubtitleSetQuadPose(px, py, pz, qx, qy, qz, qw);
}

// runLoop finally(nativeStop 之前)调:先于 xrEndSession 销毁 swapchain +
// GlobalRef(spec:STOPPING 前停写 Surface,写侧 quiesce 在 OpenXrHost.stop() 更早)。
JNIEXPORT void JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeSubtitleShutdown(JNIEnv* env, jobject /*thiz*/,
                                                           jlong handle) {
    if (handle != reinterpret_cast<jlong>(&app())) return;
    xrSubtitleShutdown(env);
}

}  // extern "C"
