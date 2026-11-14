// xr_foveation.cpp —— P2「固定注视点渲染」实现(接口见 xr_foveation.h)。
// 固定口径:profile 由固定参数一次创建(dynamic=DISABLED),经
// xrUpdateSwapchainFB 应用到双眼颜色 swapchain;注视点由 compositor 在合成时
// 对 swapchain 图像做周边降采样,应用侧逐帧零工作。
// JNI 旋钮(nativeSetFoveationProfile)放在本文件:jni_bridge.cpp 归并行工位,
// JNI 导出按符号名导出,所在编译单元不限(与 jni_bridge 同一 .so)。
#include "xr_foveation.h"

#include <cmath>

namespace {

XrFoveationState g_fov;

bool enabledHas(const char* name) {
    for (const auto& e : app().enabledExtensions)
        if (e == name) return true;
    return false;
}

const char* foveationLevelName(int level) {
    switch (level) {
        case XR_FOVEATION_LEVEL_NONE_FB: return "NONE";
        case XR_FOVEATION_LEVEL_LOW_FB: return "LOW";
        case XR_FOVEATION_LEVEL_MEDIUM_FB: return "MEDIUM";
        case XR_FOVEATION_LEVEL_HIGH_FB: return "HIGH";
        default: return "?";
    }
}

}  // namespace

XrFoveationState& foveation() { return g_fov; }

bool xrFoveationConfigValid(int level, float verticalOffset) {
    if (level < XR_FOVEATION_LEVEL_NONE_FB || level > XR_FOVEATION_LEVEL_HIGH_FB) return false;
    return std::isfinite(verticalOffset);
}

bool xrFoveationExtEnabled() {
    return enabledHas(XR_FB_FOVEATION_EXTENSION_NAME) &&
           enabledHas(XR_FB_FOVEATION_CONFIGURATION_EXTENSION_NAME) &&
           enabledHas(XR_FB_SWAPCHAIN_UPDATE_STATE_EXTENSION_NAME);
}

bool xrFoveationWantsSwapchainFlags() {
    return xrFoveationExtEnabled() && g_fov.desired && !g_fov.setupAttempted;
}

void xrFoveationSetSwapchainFlagsRejected() {
    // 颜色 swapchain 带 foveation 支持位创建被 runtime 拒绝(回退不带链重建):
    // 记一次,本轮 setup 直接按不可用处理,不再尝试 profile。
    LOGW("[XR-FOV] swapchain 创建拒绝 foveation 支持位,注视点本轮降级停用");
    g_fov.setupAttempted = true;
}

void xrFoveationSetup(JNIEnv* env) {
    (void)env;
    if (g_fov.setupAttempted) return;
    g_fov.setupAttempted = true;
    g_fov.extEnabled = xrFoveationExtEnabled();
    if (!g_fov.extEnabled) {
        LOGW("[XR-FOV] 注视点降级停用:FB_foveation/FOVEATION_configuration/"
             "swapchain_update_state 未全部启用");
        return;
    }
    if (app().eyes[0].handle == XR_NULL_HANDLE) {
        LOGW("[XR-FOV] 注视点停用:颜色 swapchain 未就绪(setup 只应在创建后调用)");
        return;
    }
    if (!xrFoveationConfigValid(g_fov.level, g_fov.verticalOffset)) {
        LOGW("[XR-FOV] 注视点停用:配置非法 level=%d offset=%f", g_fov.level,
             g_fov.verticalOffset);
        return;
    }

    // ① 扩展函数指针(与 passthrough/refresh-rate 同款 GetProcAddr 纪律)
    PFN_xrVoidFunction p = nullptr;
    if (XR_SUCCEEDED(xrGetInstanceProcAddr(app().instance, "xrCreateFoveationProfileFB", &p)))
        g_fov.pfnCreateProfile = reinterpret_cast<PFN_xrCreateFoveationProfileFB>(p);
    if (XR_SUCCEEDED(xrGetInstanceProcAddr(app().instance, "xrDestroyFoveationProfileFB", &p)))
        g_fov.pfnDestroyProfile = reinterpret_cast<PFN_xrDestroyFoveationProfileFB>(p);
    if (XR_SUCCEEDED(xrGetInstanceProcAddr(app().instance, "xrUpdateSwapchainFB", &p)))
        g_fov.pfnUpdateSwapchain = reinterpret_cast<PFN_xrUpdateSwapchainFB>(p);
    if (g_fov.pfnCreateProfile == nullptr || g_fov.pfnUpdateSwapchain == nullptr) {
        LOGW("[XR-FOV] 注视点降级停用:xrCreateFoveationProfileFB/xrUpdateSwapchainFB "
             "取不到(扩展启用但 runtime 未导出)");
        return;
    }

    // ② 固定参数 profile(dynamic=DISABLED = 文档口径「固定注视点」)
    XrFoveationLevelProfileCreateInfoFB lp{XR_TYPE_FOVEATION_LEVEL_PROFILE_CREATE_INFO_FB};
    lp.level = static_cast<XrFoveationLevelFB>(g_fov.level);
    lp.verticalOffset = g_fov.verticalOffset;
    lp.dynamic = XR_FOVEATION_DYNAMIC_DISABLED_FB;
    XrFoveationProfileCreateInfoFB ci{XR_TYPE_FOVEATION_PROFILE_CREATE_INFO_FB};
    ci.next = &lp;
    XrResult r = g_fov.pfnCreateProfile(app().session, &ci, &g_fov.profile);
    if (XR_FAILED(r)) {
        LOGW("[XR-FOV] xrCreateFoveationProfileFB 失败:%s,注视点降级停用",
             xrResultName(r));
        g_fov.profile = XR_NULL_HANDLE;
        return;
    }

    // ③ 应用到双眼颜色 swapchain(任一眼失败 → 整体降级,不留单眼 foveated 状态)
    //   xrUpdateSwapchainFB 收 XrSwapchainStateBaseHeaderFB*:具体状态结构体
    //   (XrSwapchainStateFoveationFB)直接转基头传入——本 header 无独立的
    //   XR_TYPE_SWAPCHAIN_STATE_BASE_HEADER_FB 枚举(NDK clang++ 已核实)
    for (uint32_t eye = 0; eye < 2; ++eye) {
        XrSwapchainStateFoveationFB st{XR_TYPE_SWAPCHAIN_STATE_FOVEATION_FB};
        st.profile = g_fov.profile;
        XrResult ru = g_fov.pfnUpdateSwapchain(
                app().eyes[eye].handle,
                reinterpret_cast<const XrSwapchainStateBaseHeaderFB*>(&st));
        if (XR_FAILED(ru)) {
            LOGW("[XR-FOV] xrUpdateSwapchainFB(eye[%u]) 失败:%s,注视点降级停用", eye,
                 xrResultName(ru));
            xrFoveationTeardown();
            return;
        }
    }
    g_fov.active = true;
    LOGI("[XR-FOV] 固定注视点已启用:level=%s(%d) verticalOffset=%.3f dynamic=DISABLED "
         "已应用到双眼颜色 swapchain", foveationLevelName(g_fov.level), g_fov.level,
         g_fov.verticalOffset);
}

void xrFoveationTeardown() {
    g_fov.active = false;
    if (g_fov.profile != XR_NULL_HANDLE && g_fov.pfnDestroyProfile != nullptr) {
        XrResult r = g_fov.pfnDestroyProfile(g_fov.profile);
        if (XR_FAILED(r)) LOGW("[XR-FOV] xrDestroyFoveationProfileFB 失败:%s", xrResultName(r));
        g_fov.profile = XR_NULL_HANDLE;
    }
}

void xrFoveationApplyConfig(JNIEnv* env, bool enabled, int level, float verticalOffset) {
    (void)env;
    if (!xrFoveationConfigValid(level, verticalOffset)) {
        LOGE("[XR-FOV] 配置被拒:level=%d 越界或 verticalOffset 非有限值", level);
        return;
    }
    g_fov.desired = enabled;
    g_fov.level = level;
    g_fov.verticalOffset = verticalOffset;
    LOGI("[XR-FOV] 配置更新:desired=%s level=%s verticalOffset=%.3f", enabled ? "开" : "关",
         foveationLevelName(level), verticalOffset);
    if (app().session == XR_NULL_HANDLE || app().eyes[0].handle == XR_NULL_HANDLE) return;
    // 会话已在:重建 profile 重新应用(显式旋钮操作允许重试此前失败过的 setup)
    xrFoveationTeardown();
    g_fov.setupAttempted = false;
    xrFoveationSetup(env);
    env->ExceptionClear();
}

extern "C" {

JNIEXPORT void JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeSetFoveationProfile(JNIEnv* env, jobject /*thiz*/,
                                                              jlong handle, jboolean enabled,
                                                              jint level, jfloat verticalOffset) {
    // handle==0 = 宿主尚未 start(nativeCreate 未跑):仍只存配置到全局状态,
    // 会话建立时生效(Kotlin 旋钮契约);其余非本会话句柄一律拒绝
    if (handle != reinterpret_cast<jlong>(&app()) && handle != 0) {
        jclass cls = env->FindClass("java/lang/IllegalStateException");
        if (cls) env->ThrowNew(cls, "nativeSetFoveationProfile: handle 无效");
        return;
    }
    xrFoveationApplyConfig(env, enabled == JNI_TRUE, (int)level, (float)verticalOffset);
}

}  // extern "C"
