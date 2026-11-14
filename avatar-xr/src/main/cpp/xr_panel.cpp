// xr_panel.cpp —— 阶段0「UI 面板 POC」实现(接口见 xr_panel.h)。
// 与 xr_subtitle.cpp 同构(XR_KHR_android_surface_swapchain 机制完全一致,
// 含 Surface 引用类别的安全姿势:只 NewGlobalRef 提升自持,原引用一律不再
// 触碰——PICO 对该 jobject 引用类别的实测结论见 xr_subtitle.cpp 注释,
// 2026-11-12 真机闪退实锤,此处不复述)。差异见 xr_panel.h 文件头两点:
// 位姿世界锁定(打开时喂一次)+ desired=面板打开/关闭(swapchain 常驻)。
// JNI 导出按符号名放在本文件(与 jni_bridge 同一 .so,xr_subtitle.cpp 同款)。
#include "xr_panel.h"

#include <cmath>
#include <cstring>

namespace {

XrPanelLayerState g_panel;

bool enabledHas(const char* name) {
    for (const auto& e : app().enabledExtensions)
        if (e == name) return true;
    return false;
}

}  // namespace

XrPanelLayerState& panelLayer() { return g_panel; }

bool xrPanelExtEnabled() {
    return enabledHas(XR_KHR_ANDROID_SURFACE_SWAPCHAIN_EXTENSION_NAME);
}

bool xrPanelFrameEnabled() {
    return g_panel.active && g_panel.desired.load(std::memory_order_relaxed) &&
           !g_panel.sessionDisabled;
}

jobject xrPanelCreateSurface(JNIEnv* env, uint32_t width, uint32_t height,
                             float widthMeters, float heightMeters) {
    g_panel.width = width;
    g_panel.height = height;
    g_panel.widthMeters = widthMeters;
    g_panel.heightMeters = heightMeters;
    if (g_panel.setupAttempted) {
        // 本会话已尝试过:成功则复用既有 Surface,失败不重试(存的是自持
        // Global,回传前包 Local——引用类别说明见 xr_subtitle.cpp 同位注释)
        return g_panel.surfaceGlobal ? env->NewLocalRef(g_panel.surfaceGlobal) : nullptr;
    }
    g_panel.setupAttempted = true;
    g_panel.extEnabled = xrPanelExtEnabled();
    if (!g_panel.extEnabled) {
        LOGW("[XR-PANEL] UI 面板降级停用:XR_KHR_android_surface_swapchain 未启用"
             "(字幕面板同款依赖;启用点在 xr_instance.cpp wanted 清单)");
        return nullptr;
    }
    if (app().session == XR_NULL_HANDLE) {
        LOGW("[XR-PANEL] 停用:会话未创建(只应在 nativeCreate 之后调用)");
        return nullptr;
    }
    if (width == 0 || height == 0 || !std::isfinite(widthMeters) || !std::isfinite(heightMeters) ||
        widthMeters <= 0.0f || heightMeters <= 0.0f) {
        LOGW("[XR-PANEL] 停用:非法尺寸 w=%u h=%u wm=%f hm=%f(要求正有限值)",
             width, height, widthMeters, heightMeters);
        return nullptr;
    }
    PFN_xrVoidFunction p = nullptr;
    XrResult rp = xrGetInstanceProcAddr(app().instance, "xrCreateSwapchainAndroidSurfaceKHR", &p);
    if (XR_FAILED(rp) || p == nullptr) {
        LOGW("[XR-PANEL] UI 面板降级停用:xrGetInstanceProcAddr("
             "xrCreateSwapchainAndroidSurfaceKHR) 失败:%s", xrResultName(rp));
        return nullptr;
    }
    const auto pfnCreate = reinterpret_cast<PFN_xrCreateSwapchainAndroidSurfaceKHR>(p);

    // 1.1.65 refpage:format/sampleCount/faceCount/arraySize/mipCount 必须为 0
    // (xr_subtitle.cpp 同款逐条核对)
    XrSwapchainCreateInfo sci{XR_TYPE_SWAPCHAIN_CREATE_INFO};
    sci.width = static_cast<int32_t>(width);
    sci.height = static_cast<int32_t>(height);
    sci.usageFlags = 0;
    jobject surface = nullptr;
    XrResult r = pfnCreate(app().session, &sci, &g_panel.swapchain, &surface);
    if (XR_FAILED(r) || surface == nullptr) {
        LOGW("[XR-PANEL] UI 面板降级停用:xrCreateSwapchainAndroidSurfaceKHR 失败:%s"
             "(w=%u h=%u)", xrResultName(r), width, height);
        g_panel.swapchain = XR_NULL_HANDLE;
        return nullptr;
    }
    g_panel.surfaceGlobal = env->NewGlobalRef(surface);
    if (g_panel.surfaceGlobal == nullptr) {
        LOGW("[XR-PANEL] UI 面板降级停用:NewGlobalRef(Surface) 失败");
        xrDestroySwapchain(g_panel.swapchain);
        g_panel.swapchain = XR_NULL_HANDLE;
        return nullptr;
    }
    g_panel.active = true;
    // 与字幕的差异:装配期 desired 恒 false(面板不抢戏,打开时 Kotlin 置位)
    g_panel.desired.store(false, std::memory_order_relaxed);
    LOGI("[XR-PANEL] UI 面板资源就绪:surface swapchain %ux%u(quad %.2f×%.2f m,"
         "desired=false 待打开);Canvas 内容(xrapp UiPanel)→ XrCompositionLayerQuad",
         width, height, widthMeters, heightMeters);
    return env->NewLocalRef(g_panel.surfaceGlobal);
}

void xrPanelShutdown(JNIEnv* env) {
    g_panel.desired.store(false, std::memory_order_relaxed);
    g_panel.poseValid = false;
    if (g_panel.swapchain != XR_NULL_HANDLE) {
        XrResult r = xrDestroySwapchain(g_panel.swapchain);
        if (XR_FAILED(r)) LOGW("[XR-PANEL] xrDestroySwapchain 失败:%s", xrResultName(r));
        g_panel.swapchain = XR_NULL_HANDLE;
    }
    g_panel.active = false;
    // GlobalRef 在 swapchain 销毁之后释放(停写已由 OpenXrHost.stop() 的
    // quiesce 在主线程更早满足)
    if (g_panel.surfaceGlobal != nullptr && env != nullptr) {
        env->DeleteGlobalRef(g_panel.surfaceGlobal);
        g_panel.surfaceGlobal = nullptr;
    }
    LOGI("[XR-PANEL] teardown 完成(swapchain + GlobalRef 已销毁)");
}

void xrPanelApplyConfig(bool enabled) {
    g_panel.desired.store(enabled, std::memory_order_relaxed);
    LOGI("[XR-PANEL] 面板%s", enabled ? "打开(挂 quad 层)" : "关闭(停挂层,资源保留)");
}

void xrPanelSetQuadPose(float px, float py, float pz,
                        float qx, float qy, float qz, float qw) {
    std::lock_guard<std::mutex> lk(g_panel.poseMutex);
    g_panel.pose.position = {px, py, pz};
    g_panel.pose.orientation = {qx, qy, qz, qw};
    g_panel.poseValid = std::isfinite(px) && std::isfinite(py) && std::isfinite(pz) &&
                        std::isfinite(qx) && std::isfinite(qy) && std::isfinite(qz) &&
                        std::isfinite(qw);
}

bool xrPanelAttachLayer(XrCompositionLayerBaseHeader** outSlot) {
    if (!xrPanelFrameEnabled() || !g_panel.poseValid) return false;
    std::lock_guard<std::mutex> lk(g_panel.poseMutex);
    XrCompositionLayerQuad* q = &g_panel.quad;
    q->type = XR_TYPE_COMPOSITION_LAYER_QUAD;
    q->next = nullptr;
    // §3.3 alpha 链路:Canvas 内容预乘 alpha,声明 TEXTURE_SOURCE_ALPHA(同字幕)
    q->layerFlags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
    q->space = app().worldSpace;
    q->eyeVisibility = XR_EYE_VISIBILITY_BOTH;
    q->subImage.swapchain = g_panel.swapchain;
    q->subImage.imageArrayIndex = 0;
    q->subImage.imageRect.offset = {0, 0};
    q->subImage.imageRect.extent = {static_cast<int32_t>(g_panel.width),
                                    static_cast<int32_t>(g_panel.height)};
    q->pose = g_panel.pose;
    q->size = {g_panel.widthMeters, g_panel.heightMeters};
    *outSlot = reinterpret_cast<XrCompositionLayerBaseHeader*>(q);
    return true;
}

bool xrPanelDisableForSession(const char* why) {
    if (g_panel.sessionDisabled) return true;
    g_panel.sessionDisabled = true;
    LOGE("[XR-PANEL] UI 面板本会话停用(%s):下一帧起不带 quad 层,渲染主链路照常",
         why);
    return true;
}

std::string xrPanelStatusLine() {
    if (g_panel.setupAttempted && !g_panel.extEnabled)
        return "ext-not-enabled(xr_instance.cpp wanted 清单未含本扩展)";
    if (!g_panel.active)
        return g_panel.setupAttempted ? "create-failed(见 [XR-PANEL] 日志)" : "not-setup";
    if (g_panel.sessionDisabled) return "session-disabled(endFrame 拒绝后一击停用)";
    return (g_panel.desired.load(std::memory_order_relaxed) ? "open " : "closed ") +
           std::to_string(g_panel.width) + "x" + std::to_string(g_panel.height) +
           (g_panel.poseValid ? " pose=ok" : " pose=none");
}

extern "C" {

// OpenXrHost.runLoop(XR 线程,nativeCreate 成功后)调:创建 surface swapchain
// (desired=false,打开走 nativeSetUiPanelDesired),返回 Surface jobject
// (null=降级,原因在 [XR-PANEL] 日志)。
JNIEXPORT jobject JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeEnableUiPanel(JNIEnv* env, jobject /*thiz*/,
                                                        jlong handle, jint width,
                                                        jint height, jfloat widthMeters,
                                                        jfloat heightMeters) {
    if (handle == 0) return nullptr;  // 尚未 start:静默(装配缝时序兜底)
    if (handle != reinterpret_cast<jlong>(&app())) {
        jclass cls = env->FindClass("java/lang/IllegalStateException");
        if (cls) env->ThrowNew(cls, "nativeEnableUiPanel: handle 无效");
        return nullptr;
    }
    return xrPanelCreateSurface(env, static_cast<uint32_t>(width),
                                static_cast<uint32_t>(height),
                                static_cast<float>(widthMeters),
                                static_cast<float>(heightMeters));
}

// xrapp UiPanel.open/close(主线程可调,C++ 侧 mutex 兜底)。
JNIEXPORT void JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeSetUiPanelDesired(JNIEnv* /*env*/, jobject /*thiz*/,
                                                            jlong handle, jboolean enabled) {
    if (handle != reinterpret_cast<jlong>(&app())) return;
    xrPanelApplyConfig(enabled == JNI_TRUE);
}

// xrapp UiPanel.open(主线程,打开时一次性喂入世界锁定位姿;数学在 Kotlin)。
JNIEXPORT void JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeSetUiPanelQuadPose(JNIEnv* /*env*/, jobject /*thiz*/,
                                                             jlong handle, jfloat px, jfloat py,
                                                             jfloat pz, jfloat qx, jfloat qy,
                                                             jfloat qz, jfloat qw) {
    if (handle != reinterpret_cast<jlong>(&app())) return;
    xrPanelSetQuadPose(px, py, pz, qx, qy, qz, qw);
}

// runLoop finally(nativeStop 之前)调:先于 xrEndSession 销毁 swapchain +
// GlobalRef(spec:STOPPING 前停写 Surface 由 OpenXrHost.stop() quiesce 满足)。
JNIEXPORT void JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeUiPanelShutdown(JNIEnv* env, jobject /*thiz*/,
                                                          jlong handle) {
    if (handle != reinterpret_cast<jlong>(&app())) return;
    xrPanelShutdown(env);
}

}  // extern "C"
