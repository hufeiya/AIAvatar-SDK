// xr_instance.cpp —— loader 初始化、实例创建、扩展探测、system/blend mode/刷新率
// 对应 docs/xr-openxr-feasibility.md §4.3 "xr_instance.cpp:实例、系统、扩展探测、
// xrInitializeLoaderKHR" 与 §3.5 "S0 第一件事:把实例扩展、blend mode、swapchain
// 格式、推荐渲染尺寸、可选刷新率全部 dump 到 logcat"。
#include "xr_common.h"

#include <algorithm>
#include <cstdio>
#include <string_view>
#include <sys/system_properties.h>

// ── XrResult 名字表(实例函数 xrResultToString 之外的可读化)────────────────
const char* xrResultName(XrResult res) {
    switch (res) {
        case XR_SUCCESS: return "XR_SUCCESS";
        case XR_TIMEOUT_EXPIRED: return "XR_TIMEOUT_EXPIRED";
        case XR_SESSION_LOSS_PENDING: return "XR_SESSION_LOSS_PENDING";
        case XR_EVENT_UNAVAILABLE: return "XR_EVENT_UNAVAILABLE";
        case XR_SPACE_BOUNDS_UNAVAILABLE: return "XR_SPACE_BOUNDS_UNAVAILABLE";
        case XR_SESSION_NOT_FOCUSED: return "XR_SESSION_NOT_FOCUSED";
        case XR_FRAME_DISCARDED: return "XR_FRAME_DISCARDED";
        case XR_ERROR_VALIDATION_FAILURE: return "XR_ERROR_VALIDATION_FAILURE";
        case XR_ERROR_RUNTIME_FAILURE: return "XR_ERROR_RUNTIME_FAILURE";
        case XR_ERROR_OUT_OF_MEMORY: return "XR_ERROR_OUT_OF_MEMORY";
        case XR_ERROR_API_VERSION_UNSUPPORTED: return "XR_ERROR_API_VERSION_UNSUPPORTED";
        case XR_ERROR_INITIALIZATION_FAILED: return "XR_ERROR_INITIALIZATION_FAILED";
        case XR_ERROR_FUNCTION_UNSUPPORTED: return "XR_ERROR_FUNCTION_UNSUPPORTED";
        case XR_ERROR_FEATURE_UNSUPPORTED: return "XR_ERROR_FEATURE_UNSUPPORTED";
        case XR_ERROR_EXTENSION_NOT_PRESENT: return "XR_ERROR_EXTENSION_NOT_PRESENT";
        case XR_ERROR_LIMIT_REACHED: return "XR_ERROR_LIMIT_REACHED";
        case XR_ERROR_SIZE_INSUFFICIENT: return "XR_ERROR_SIZE_INSUFFICIENT";
        case XR_ERROR_HANDLE_INVALID: return "XR_ERROR_HANDLE_INVALID";
        case XR_ERROR_INSTANCE_LOST: return "XR_ERROR_INSTANCE_LOST";
        case XR_ERROR_SESSION_RUNNING: return "XR_ERROR_SESSION_RUNNING";
        case XR_ERROR_SESSION_NOT_RUNNING: return "XR_ERROR_SESSION_NOT_RUNNING";
        case XR_ERROR_SESSION_LOST: return "XR_ERROR_SESSION_LOST";
        case XR_ERROR_SESSION_NOT_READY: return "XR_ERROR_SESSION_NOT_READY";
        case XR_ERROR_SESSION_NOT_STOPPING: return "XR_ERROR_SESSION_NOT_STOPPING";
        case XR_ERROR_TIME_INVALID: return "XR_ERROR_TIME_INVALID";
        case XR_ERROR_REFERENCE_SPACE_UNSUPPORTED: return "XR_ERROR_REFERENCE_SPACE_UNSUPPORTED";
        case XR_ERROR_FORM_FACTOR_UNSUPPORTED: return "XR_ERROR_FORM_FACTOR_UNSUPPORTED";
        case XR_ERROR_FORM_FACTOR_UNAVAILABLE: return "XR_ERROR_FORM_FACTOR_UNAVAILABLE";
        case XR_ERROR_CALL_ORDER_INVALID: return "XR_ERROR_CALL_ORDER_INVALID";
        case XR_ERROR_GRAPHICS_DEVICE_INVALID: return "XR_ERROR_GRAPHICS_DEVICE_INVALID";
        case XR_ERROR_SWAPCHAIN_FORMAT_UNSUPPORTED: return "XR_ERROR_SWAPCHAIN_FORMAT_UNSUPPORTED";
        case XR_ERROR_LAYER_INVALID: return "XR_ERROR_LAYER_INVALID";
        case XR_ERROR_LAYER_LIMIT_EXCEEDED: return "XR_ERROR_LAYER_LIMIT_EXCEEDED";
        case XR_ERROR_ACTIONSET_NOT_ATTACHED: return "XR_ERROR_ACTIONSET_NOT_ATTACHED";
        case XR_ERROR_GRAPHICS_REQUIREMENTS_CALL_MISSING: return "XR_ERROR_GRAPHICS_REQUIREMENTS_CALL_MISSING";
        case XR_ERROR_RUNTIME_UNAVAILABLE: return "XR_ERROR_RUNTIME_UNAVAILABLE";
        case XR_ERROR_ENVIRONMENT_BLEND_MODE_UNSUPPORTED: return "XR_ERROR_ENVIRONMENT_BLEND_MODE_UNSUPPORTED";
        case XR_ERROR_VIEW_CONFIGURATION_TYPE_UNSUPPORTED: return "XR_ERROR_VIEW_CONFIGURATION_TYPE_UNSUPPORTED";
        default: return "XR_RESULT(unknown)";
    }
}

void xrThrow(JNIEnv* env, const char* file, int line, XrResult res, const std::string& what) {
    char msg[512];
    snprintf(msg, sizeof(msg), "%s:%d %s -> %s (%d)", file, line, what.c_str(),
             xrResultName(res), (int)res);
    LOGE("XR FAILED: %s", msg);
    if (env && env->ExceptionCheck()) return;  // 已有异常在抛,不覆盖
    jclass cls = env->FindClass("java/lang/RuntimeException");
    if (cls) env->ThrowNew(cls, msg);
}

// ── debug messenger 回调:runtime/layer 的诊断也进 logcat ───────────────────
static XrBool32 xrDebugCallback(
        XrDebugUtilsMessageSeverityFlagsEXT severity,
        XrDebugUtilsMessageTypeFlagsEXT /*types*/,
        const XrDebugUtilsMessengerCallbackDataEXT* data, void* /*user*/) {
    const char* sev = (severity & XR_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT) ? "E" :
                      (severity & XR_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT) ? "W" : "I";
    if (severity & XR_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)
        LOGE("[runtime %s] %s", sev, data->message ? data->message : "");
    else if (severity & XR_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT)
        LOGW("[runtime %s] %s", sev, data->message ? data->message : "");
    else
        LOGI("[runtime %s] %s", sev, data->message ? data->message : "");
    return XR_FALSE;
}

// ── loader 初始化(XR_KHR_loader_init_android)──────────────────────────────
// 必须在任何 xrCreateInstance 之前;VM/Context 由 JNI 桥传入。
void xrInitLoader(JNIEnv* env, jobject appContext) {
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK || vm == nullptr) {
        xrThrow(env, __FILE__, __LINE__, XR_ERROR_INITIALIZATION_FAILED,
                "GetJavaVM");
        return;
    }
    // loader 需要在后续(可能在别的线程)继续用 context 查询 runtime,
    // 交一个 GlobalRef 保住引用;VM/Activity 同时留给 xrCreateInstance 的
    // XrInstanceCreateInfoAndroidKHR(PICO runtime 缺它会报
    // "inst->applicationVM or inst->applicationActivity is NULL")
    jobject ctxGlobal = env->NewGlobalRef(appContext);
    app().vm = vm;
    app().appActivity = ctxGlobal;

    PFN_xrInitializeLoaderKHR pfnInitializeLoader = nullptr;
    XrResult r = xrGetInstanceProcAddr(XR_NULL_HANDLE, "xrInitializeLoaderKHR",
                                       reinterpret_cast<PFN_xrVoidFunction*>(&pfnInitializeLoader));
    if (XR_FAILED(r) || pfnInitializeLoader == nullptr) {
        xrThrow(env, __FILE__, __LINE__, r,
                "xrGetInstanceProcAddr(xrInitializeLoaderKHR) —— Khronos loader 未链接成功?");
        return;
    }
    XrLoaderInitInfoAndroidKHR initInfo{XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR};
    initInfo.applicationVM = vm;
    initInfo.applicationContext = ctxGlobal;
    CHECK_XR(env, pfnInitializeLoader(reinterpret_cast<const XrLoaderInitInfoBaseHeaderKHR*>(&initInfo)));
    LOGI("loader: xrInitializeLoaderKHR OK (Khronos openxr_loader_for_android 1.1.65)");
}

namespace {
void dumpExtensions(JNIEnv* env) {
    app().availableExtensions.clear();
    app().enabledExtensions.clear();
    uint32_t count = 0;
    CHECK_XR(env, xrEnumerateInstanceExtensionProperties(nullptr, 0, &count, nullptr));
    std::vector<XrExtensionProperties> props(count,
                                             {XR_TYPE_EXTENSION_PROPERTIES, nullptr});
    CHECK_XR(env, xrEnumerateInstanceExtensionProperties(nullptr, count, &count, props.data()));
    LOGI("=== 能力 dump 1/7:实例扩展(%u 个可用) ===", count);
    for (const auto& p : props) {
        LOGI("  ext: %s (v%u)", p.extensionName, p.extensionVersion);
        app().availableExtensions.emplace_back(p.extensionName);
    }
}

bool hasExtension(const char* name) {
    for (const auto& e : app().availableExtensions)
        if (e == name) return true;
    return false;
}
}  // namespace

// ── 实例创建 + 能力探测 ──────────────────────────────────────────────────────
void xrCreateInstanceAndProbe(JNIEnv* env) {
    dumpExtensions(env);
    // Read once per instance so the same APK can be used for compositor A/B.
    char sharpenProp[PROP_VALUE_MAX]{};
    __system_property_get("debug.aiavatar.xr_sharpen", sharpenProp);
    const bool sharpeningRequested = std::string_view(sharpenProp) != "0";
    app().projectionSharpening = false;

    // 请求清单:两个 KHR 是 Android+GLES 渲染的硬前提;其余按可用性选。
    // PICO 厂商扩展:凡可用的全部启用(不调用,只为让 blend mode/能力枚举
    // 反映完整状态,并把结论记录下来)。
    // P2 批次二新增(均非必需,未启用时对应子项 loudly 降级停用):
    //   注视点 = FB_foveation + FB_foveation_configuration + FB_swapchain_update_state
    //   深度层 = KHR_composition_layer_depth(S0 dump:44 行确认 runtime 可用)
    //   挥手   = EXT_hand_tracking(xr_input.cpp xrHandSetup 探测①;手势波检测全链路)
    //   字幕   = KHR_android_surface_swapchain(xr_subtitle.cpp;XR_SUBTITLE_PANEL)
    std::vector<const char*> enabled;
    // ⚠ 手部追踪(2026-11-14 重新启用):此前 A/B「启用=手柄点击全灭」的结论
    //   是在 multi-suggest 替换 bug(绑定只剩 4 条 value)的坏状态下测的,被
    //   污染不可信。绑定改为单次全量合并后重测互斥假设;若真机确认互斥,再
    //   摘除并以 FeatureFlags 定去留(挥手手势依赖本扩展)。
    struct WantedExtension {
        const char* name;
        bool required;
    };
    const WantedExtension wanted[] = {
            {XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME, true},
            {XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME, true},
            {XR_EXT_DEBUG_UTILS_EXTENSION_NAME, false},
            {XR_FB_DISPLAY_REFRESH_RATE_EXTENSION_NAME, false},
            {XR_FB_PASSTHROUGH_EXTENSION_NAME, false},
            {XR_FB_FOVEATION_EXTENSION_NAME, false},
            {XR_FB_FOVEATION_CONFIGURATION_EXTENSION_NAME, false},
            {XR_FB_SWAPCHAIN_UPDATE_STATE_EXTENSION_NAME, false},
            {XR_KHR_COMPOSITION_LAYER_DEPTH_EXTENSION_NAME, false},
            {XR_EXT_HAND_TRACKING_EXTENSION_NAME, false},
            {XR_KHR_ANDROID_SURFACE_SWAPCHAIN_EXTENSION_NAME, false},
            {XR_FB_COMPOSITION_LAYER_SETTINGS_EXTENSION_NAME, false},
            {XR_EXT_PERFORMANCE_SETTINGS_EXTENSION_NAME, false},
    };
    for (const auto& extension : wanted) {
        if (hasExtension(extension.name)) {
            enabled.push_back(extension.name);
        } else if (extension.required) {
            xrThrow(env, __FILE__, __LINE__, XR_ERROR_EXTENSION_NOT_PRESENT,
                    std::string("runtime 不提供必需扩展 ") + extension.name);
            return;
        } else {
            LOGW("  ext 请求跳过(不可用):%s", extension.name);
        }
    }
    for (const auto& e : app().availableExtensions) {
        if (e.rfind("XR_PICO_", 0) == 0) {  // 厂商扩展按名启用
            enabled.push_back(e.c_str());
            LOGI("  ext 附加启用(PICO 厂商):%s", e.c_str());
        }
    }

    XrInstanceCreateInfo ci{XR_TYPE_INSTANCE_CREATE_INFO};
    snprintf(ci.applicationInfo.applicationName, XR_MAX_APPLICATION_NAME_SIZE, "AIAvatarXR");
    snprintf(ci.applicationInfo.engineName, XR_MAX_ENGINE_NAME_SIZE, "AIAvatar-SDK avatar-xr");
    ci.applicationInfo.applicationVersion = 1;
    ci.applicationInfo.engineVersion = 1;
    // S0 定案:请求 API 1.0 匹配 Pico runtime(1.1 只有新 loader/runtime 才有)
    ci.applicationInfo.apiVersion = XR_API_VERSION_1_0;
    ci.enabledExtensionCount = static_cast<uint32_t>(enabled.size());
    ci.enabledExtensionNames = enabled.data();
    // XR_KHR_android_create_instance 第二半:VM+Activity 挂进 next 链,
    // PICO runtime 在 xrCreateInstance 里强校验(实测缺了报 VALIDATION_FAILURE)
    XrInstanceCreateInfoAndroidKHR androidCi{XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR};
    androidCi.applicationVM = app().vm;
    androidCi.applicationActivity = app().appActivity;
    ci.next = &androidCi;
    CHECK_XR(env, xrCreateInstance(&ci, &app().instance));
    LOGI("=== 能力 dump 2/7:实例 ===");
    LOGI("  xrCreateInstance OK,请求 API 版本 XR_API_VERSION_1_0");

    XrInstanceProperties ip{XR_TYPE_INSTANCE_PROPERTIES};
    CHECK_XR(env, xrGetInstanceProperties(app().instance, &ip));
    LOGI("  runtimeName=%s runtimeVersion=%llu(impl %u.%u.%u)",
         ip.runtimeName,
         (unsigned long long)ip.runtimeVersion,
         XR_VERSION_MAJOR(ip.runtimeVersion), XR_VERSION_MINOR(ip.runtimeVersion),
         XR_VERSION_PATCH(ip.runtimeVersion));

    for (const char* n : enabled) app().enabledExtensions.emplace_back(n);
    app().extDebugUtils = hasExtension(XR_EXT_DEBUG_UTILS_EXTENSION_NAME) &&
                          std::find(enabled.begin(), enabled.end(),
                                    XR_EXT_DEBUG_UTILS_EXTENSION_NAME) != enabled.end();
    app().extFbPassthrough = hasExtension(XR_FB_PASSTHROUGH_EXTENSION_NAME) &&
                             std::find(enabled.begin(), enabled.end(),
                                       XR_FB_PASSTHROUGH_EXTENSION_NAME) != enabled.end();
    app().extFbRefreshRate =
            hasExtension(XR_FB_DISPLAY_REFRESH_RATE_EXTENSION_NAME) &&
            std::find(enabled.begin(), enabled.end(),
                      XR_FB_DISPLAY_REFRESH_RATE_EXTENSION_NAME) != enabled.end();
    const auto& enabledExtensions = app().enabledExtensions;
    const bool layerSettingsEnabled = std::find(enabledExtensions.begin(), enabledExtensions.end(),
            XR_FB_COMPOSITION_LAYER_SETTINGS_EXTENSION_NAME) != enabledExtensions.end();
    app().projectionSharpening = sharpeningRequested && layerSettingsEnabled;
    LOGI("[XR-SHARPEN] projection quality sharpening requested=%d extension=%d active=%d",
         sharpeningRequested, layerSettingsEnabled, app().projectionSharpening);

    // P2 批次二:注视点/深度层扩展启用状态落日志(可用≠已启用,以 enabled 为准)
    {
        auto isEnabled = [&enabled](const char* n) {
            return std::find(enabled.begin(), enabled.end(), n) != enabled.end();
        };
        const bool f = isEnabled(XR_FB_FOVEATION_EXTENSION_NAME);
        const bool fc = isEnabled(XR_FB_FOVEATION_CONFIGURATION_EXTENSION_NAME);
        const bool fu = isEnabled(XR_FB_SWAPCHAIN_UPDATE_STATE_EXTENSION_NAME);
        const bool d = isEnabled(XR_KHR_COMPOSITION_LAYER_DEPTH_EXTENSION_NAME);
        const bool h = isEnabled(XR_EXT_HAND_TRACKING_EXTENSION_NAME);
        const bool s = isEnabled(XR_KHR_ANDROID_SURFACE_SWAPCHAIN_EXTENSION_NAME);
        LOGI("  P2 扩展启用状态:固定注视点=%s(FB_foveation=%d foveation_configuration=%d "
             "swapchain_update_state=%d)深度层=%s(composition_layer_depth=%d)挥手=%s"
             "(hand_tracking=%d)字幕=%s(surface_swapchain=%d;0=未启用子项降级)",
             (f && fc && fu) ? "✓" : "✗", (int)f, (int)fc, (int)fu, d ? "✓" : "✗", (int)d,
             h ? "✓" : "✗", (int)h, s ? "✓" : "✗", (int)s);
    }


    // debug messenger:能拿到 runtime 的校验/告警信息(EXT 函数走 GetProcAddr)
    if (app().extDebugUtils) {
        PFN_xrVoidFunction p = nullptr;
        PFN_xrCreateDebugUtilsMessengerEXT pfnCreate = nullptr;
        if (XR_SUCCEEDED(xrGetInstanceProcAddr(app().instance,
                                               "xrCreateDebugUtilsMessengerEXT", &p)))
            pfnCreate = reinterpret_cast<PFN_xrCreateDebugUtilsMessengerEXT>(p);
        if (XR_SUCCEEDED(xrGetInstanceProcAddr(app().instance,
                                               "xrDestroyDebugUtilsMessengerEXT", &p)))
            app().pfnDestroyMessenger =
                    reinterpret_cast<PFN_xrDestroyDebugUtilsMessengerEXT>(p);
        if (pfnCreate) {
            XrDebugUtilsMessengerCreateInfoEXT mi{
                    XR_TYPE_DEBUG_UTILS_MESSENGER_CREATE_INFO_EXT};
            mi.messageSeverities = XR_DEBUG_UTILS_MESSAGE_SEVERITY_VERBOSE_BIT_EXT |
                                   XR_DEBUG_UTILS_MESSAGE_SEVERITY_INFO_BIT_EXT |
                                   XR_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT |
                                   XR_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT;
            mi.messageTypes = XR_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT |
                              XR_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT |
                              XR_DEBUG_UTILS_MESSAGE_TYPE_PERFORMANCE_BIT_EXT |
                              XR_DEBUG_UTILS_MESSAGE_TYPE_CONFORMANCE_BIT_EXT;
            mi.userCallback = xrDebugCallback;
            XrResult r = pfnCreate(app().instance, &mi, &app().messenger);
            if (XR_FAILED(r)) LOGW("debug messenger 创建失败:%s,继续", xrResultName(r));
        }
    }

    // system
    XrSystemGetInfo gi{XR_TYPE_SYSTEM_GET_INFO};
    gi.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
    CHECK_XR(env, xrGetSystem(app().instance, &gi, &app().systemId));
    LOGI("  systemId=%llu (HMD)", (unsigned long long)app().systemId);

    app().sysProps = XrSystemProperties{XR_TYPE_SYSTEM_PROPERTIES};
    CHECK_XR(env, xrGetSystemProperties(app().instance, app().systemId, &app().sysProps));
    const XrSystemTrackingProperties& tr = app().sysProps.trackingProperties;
    const XrSystemGraphicsProperties& gr = app().sysProps.graphicsProperties;
    LOGI("=== 能力 dump 3/7:系统属性 ===");
    LOGI("  vendorId=%u model=%s maxLayerCount=%u maxSwapchainW=%u maxSwapchainH=%u",
         app().sysProps.vendorId, app().sysProps.systemName, gr.maxLayerCount,
         gr.maxSwapchainImageWidth, gr.maxSwapchainImageHeight);
    LOGI("  tracking: orientationTracking=%d positionTracking=%d",
         (int)tr.orientationTracking, (int)tr.positionTracking);

    // view configurations
    uint32_t vcCount = 0;
    std::vector<XrViewConfigurationType> vcs(16);
    if (XR_SUCCEEDED(xrEnumerateViewConfigurations(app().instance, app().systemId,
                                                   (uint32_t)vcs.size(), &vcCount, vcs.data()))) {
        for (uint32_t i = 0; i < vcCount && i < vcs.size(); ++i) {
            XrViewConfigurationProperties vp{XR_TYPE_VIEW_CONFIGURATION_PROPERTIES};
            if (XR_SUCCEEDED(xrGetViewConfigurationProperties(
                        app().instance, app().systemId, vcs[i], &vp))) {
                LOGI("  viewConfig[%u]: type=%d fovMutable=%d", i, (int)vp.viewConfigurationType,
                     (int)vp.fovMutable);
            }
        }
    }

    // blend modes(§3.5 第一优先级:PRIMARY_STEREO 下有没有 ALPHA_BLEND)
    uint32_t bmCount = 0;
    std::vector<XrEnvironmentBlendMode> bms(8);
    CHECK_XR(env, xrEnumerateEnvironmentBlendModes(app().instance, app().systemId,
                                                   XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO,
                                                   (uint32_t)bms.size(), &bmCount, bms.data()));
    bms.resize(bmCount);
    app().blendModes = bms;
    LOGI("=== 能力 dump 4/7:environment blend modes(PRIMARY_STEREO,%u 个) ===", bmCount);
    for (auto m : bms) {
        const char* n = m == XR_ENVIRONMENT_BLEND_MODE_OPAQUE ? "OPAQUE"
                        : m == XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND ? "ALPHA_BLEND"
                        : m == XR_ENVIRONMENT_BLEND_MODE_ADDITIVE ? "ADDITIVE"
                                                                  : "UNKNOWN";
        LOGI("  blend: %s (%d)", n, (int)m);
    }
    // §3.5 优先级 1:ALPHA_BLEND 就走核心 API 透视
    for (auto m : bms) {
        if (m == XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND) {
            app().blendMode = m;
            app().coreAlphaBlend = true;
            break;
        }
    }
    if (app().coreAlphaBlend) {
        LOGI("  透视结论(§3.5-1):ALPHA_BLEND 可用,核心 API 透视,无需 passthrough 层");
    } else {
        LOGW("  透视结论(§3.5-1):无 ALPHA_BLEND,blendModes 里最高档=%d,转候选 2(XR_FB_passthrough)",
             (int)bms.empty() ? -1 : (int)bms[0]);
        app().blendMode = bms.empty() ? XR_ENVIRONMENT_BLEND_MODE_OPAQUE : bms[0];
    }

    // 刷新率(XR_FB_display_refresh_rate)
    if (app().extFbRefreshRate) {
        PFN_xrVoidFunction p = nullptr;
        if (XR_SUCCEEDED(xrGetInstanceProcAddr(app().instance, "xrEnumerateDisplayRefreshRatesFB", &p)))
            app().pfnEnumerateRefreshRates = reinterpret_cast<PFN_xrEnumerateDisplayRefreshRatesFB>(p);
        if (XR_SUCCEEDED(xrGetInstanceProcAddr(app().instance, "xrGetDisplayRefreshRateFB", &p)))
            app().pfnGetRefreshRate = reinterpret_cast<PFN_xrGetDisplayRefreshRateFB>(p);
        if (XR_SUCCEEDED(xrGetInstanceProcAddr(app().instance, "xrRequestDisplayRefreshRateFB", &p)))
            app().pfnRequestRefreshRate = reinterpret_cast<PFN_xrRequestDisplayRefreshRateFB>(p);
        if (!app().pfnEnumerateRefreshRates) LOGW("FB_display_refresh_rate 启用但 xrEnumerateDisplayRefreshRatesFB 取不到");
    }

    // GLES 图形要求函数(创建会话前必须先调 xrGetOpenGLESGraphicsRequirementsKHR,
    // 否则 xrCreateSession 报 XR_ERROR_GRAPHICS_REQUIREMENTS_CALL_MISSING)
    PFN_xrVoidFunction p = nullptr;
    CHECK_XR(env, xrGetInstanceProcAddr(app().instance, "xrGetOpenGLESGraphicsRequirementsKHR", &p));
    app().pfnGlesRequirements = reinterpret_cast<PFN_xrGetOpenGLESGraphicsRequirementsKHR>(p);
    LOGI("instance: 扩展函数指针就绪(GLES requirements%s%s)",
         app().extFbRefreshRate ? " + refreshRate" : "",
         app().extFbPassthrough ? " + FB_passthrough" : "");
}
