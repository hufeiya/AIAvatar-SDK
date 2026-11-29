// xr_session.cpp —— GLES 图形绑定、参考空间、会话创建与状态机
// 对应 docs/xr-openxr-feasibility.md §4.3 "xr_session.cpp:GLES 绑定、STAGE/VIEW
// 空间、会话状态机"与"调用顺序坑:创建会话前必须先调
// xrGetOpenGLESGraphicsRequirementsKHR"。
#include "xr_common.h"

#include <algorithm>
#include <cmath>
#include <unistd.h>

// ── GLES 绑定:创建会话前必须先取图形要求(§4.3 调用顺序坑)────────────────
void xrBindGraphicsGLES(JNIEnv* env) {
    XrGraphicsRequirementsOpenGLESKHR req{XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR};
    CHECK_XR(env, app().pfnGlesRequirements(app().instance, app().systemId, &req));
    LOGI("=== 能力 dump 5/7:GLES 图形要求 ===");
    LOGI("  GLES 版本要求:min=%llu.%llu max=%llu.%llu(本进程 EGL 上下文为 GLES3)",
         (unsigned long long)XR_VERSION_MAJOR(req.minApiVersionSupported),
         (unsigned long long)XR_VERSION_MINOR(req.minApiVersionSupported),
         (unsigned long long)XR_VERSION_MAJOR(req.maxApiVersionSupported),
         (unsigned long long)XR_VERSION_MINOR(req.maxApiVersionSupported));
    if (XR_VERSION_MAJOR(req.minApiVersionSupported) > 3) {
        xrThrow(env, __FILE__, __LINE__, XR_ERROR_INITIALIZATION_FAILED,
                "runtime 要求 GLES 主版本 >3,而本项目创建的是 GLES3 上下文");
        return;
    }

    XrGraphicsBindingOpenGLESAndroidKHR bind{XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR};
    bind.next = nullptr;
    bind.display = app().eglDisplay;
    bind.context = app().eglContext;
    if (bind.display == EGL_NO_DISPLAY || bind.context == EGL_NO_CONTEXT) {
        xrThrow(env, __FILE__, __LINE__, XR_ERROR_INITIALIZATION_FAILED,
                "EGLDisplay/EGLContext 句柄为空,Kotlin 侧 EGL14 初始化失败");
        return;
    }
    XrSessionCreateInfo si{XR_TYPE_SESSION_CREATE_INFO};
    si.next = &bind;
    si.systemId = app().systemId;
    CHECK_XR(env, xrCreateSession(app().instance, &si, &app().session));
    LOGI("  xrCreateSession OK(GLES 绑定 display=%p context=%p)",
         (void*)bind.display, (void*)bind.context);

    // ── 参考空间:dump 全部支持的,建 VIEW + STAGE(回退 LOCAL)─────────────
    uint32_t rsCount = 0;
    std::vector<XrReferenceSpaceType> rss(8);
    XrResult r = xrEnumerateReferenceSpaces(app().session, (uint32_t)rss.size(), &rsCount,
                                            rss.data());
    if (XR_SUCCEEDED(r)) {
        LOGI("=== 能力 dump 6/7:参考空间(%u 个) ===", rsCount);
        for (uint32_t i = 0; i < rsCount && i < rss.size(); ++i) {
            const char* n = rss[i] == XR_REFERENCE_SPACE_TYPE_VIEW ? "VIEW"
                            : rss[i] == XR_REFERENCE_SPACE_TYPE_LOCAL ? "LOCAL"
                            : rss[i] == XR_REFERENCE_SPACE_TYPE_STAGE ? "STAGE"
                            : rss[i] == XR_REFERENCE_SPACE_TYPE_LOCAL_FLOOR ? "LOCAL_FLOOR"
                            : rss[i] == XR_REFERENCE_SPACE_TYPE_UNBOUNDED_MSFT ? "UNBOUNDED_MSFT"
                                                                               : "OTHER";
            LOGI("  refSpace: %s (%d)", n, (int)rss[i]);
        }
    } else {
        LOGW("xrEnumerateReferenceSpaces 失败:%s,继续按 VIEW+LOCAL 建空间",
             xrResultName(r));
    }

    XrReferenceSpaceCreateInfo sp{XR_TYPE_REFERENCE_SPACE_CREATE_INFO};
    sp.poseInReferenceSpace = {{0, 0, 0, 1}, {0, 0, 0}};  // identity

    sp.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_VIEW;
    CHECK_XR(env, xrCreateReferenceSpace(app().session, &sp, &app().viewSpace));
    LOGI("  VIEW 空间创建 OK");

    sp.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_STAGE;
    r = xrCreateReferenceSpace(app().session, &sp, &app().stageSpace);
    if (XR_SUCCEEDED(r)) {
        app().worldSpace = app().stageSpace;
        app().worldSpaceName = "STAGE";
        LOGI("  STAGE 空间创建 OK(作为 world 空间:地面 y=0)");
        XrExtent2Df bounds{0, 0};
        XrResult rb = xrGetReferenceSpaceBoundsRect(app().session,
                                                    XR_REFERENCE_SPACE_TYPE_STAGE, &bounds);
        if (rb == XR_SUCCESS)
            LOGI("  安全区矩形:%.2f x %.2f m", bounds.width, bounds.height);
        else if (rb == XR_SPACE_BOUNDS_UNAVAILABLE)
            LOGI("  安全区矩形:未设置(XR_SPACE_BOUNDS_UNAVAILABLE)");
        else
            LOGW("  xrGetReferenceSpaceBoundsRect 失败:%s", xrResultName(rb));
    } else {
        LOGW("STAGE 空间不支持(%s),回退 LOCAL 作为 world 空间", xrResultName(r));
        sp.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_LOCAL;
        CHECK_XR(env, xrCreateReferenceSpace(app().session, &sp, &app().worldSpace));
        app().worldSpaceName = "LOCAL";
    }
}

// ── 会话状态机:事件泵 ────────────────────────────────────────────────────────
namespace {
const char* sessionStateName(XrSessionState s) {
    switch (s) {
        case XR_SESSION_STATE_UNKNOWN: return "UNKNOWN";
        case XR_SESSION_STATE_IDLE: return "IDLE";
        case XR_SESSION_STATE_READY: return "READY";
        case XR_SESSION_STATE_SYNCHRONIZED: return "SYNCHRONIZED";
        case XR_SESSION_STATE_VISIBLE: return "VISIBLE";
        case XR_SESSION_STATE_FOCUSED: return "FOCUSED";
        case XR_SESSION_STATE_STOPPING: return "STOPPING";
        case XR_SESSION_STATE_LOSS_PENDING: return "LOSS_PENDING";
        case XR_SESSION_STATE_EXITING: return "EXITING";
        default: return "OTHER";
    }
}

void xrHintFocusedGpuPerformance() {
    const auto& extensions = app().enabledExtensions;
    if (std::find(extensions.begin(), extensions.end(),
                  XR_EXT_PERFORMANCE_SETTINGS_EXTENSION_NAME) == extensions.end()) return;

    PFN_xrVoidFunction proc = nullptr;
    XrResult r = xrGetInstanceProcAddr(app().instance,
                                      "xrPerfSettingsSetPerformanceLevelEXT", &proc);
    if (XR_FAILED(r) || !proc) {
        LOGW("[XR-PERF] GPU 性能提示函数不可用:%s", xrResultName(r));
        return;
    }

    // Sustained high is already OpenXR's default hint. Make it explicit for
    // runtimes that only apply the GPU hint after the app gains focus.
    auto setLevel = reinterpret_cast<PFN_xrPerfSettingsSetPerformanceLevelEXT>(proc);
    r = setLevel(app().session, XR_PERF_SETTINGS_DOMAIN_GPU_EXT,
                 XR_PERF_SETTINGS_LEVEL_SUSTAINED_HIGH_EXT);
    if (r == XR_SUCCESS) {
        LOGI("[XR-PERF] runtime 接受 GPU SUSTAINED_HIGH 提示");
    } else {
        LOGW("[XR-PERF] GPU SUSTAINED_HIGH 提示返回:%s", xrResultName(r));
    }
}
}  // namespace

void xrPollEvents(JNIEnv* env) {
    XrEventDataBuffer ev{XR_TYPE_EVENT_DATA_BUFFER};
    while (true) {
        ev = XrEventDataBuffer{XR_TYPE_EVENT_DATA_BUFFER};
        XrResult r = xrPollEvent(app().instance, &ev);
        if (r == XR_EVENT_UNAVAILABLE) return;  // 队列空
        CHECK_XR(env, r);

        switch (ev.type) {
            case XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED: {
                auto* e = reinterpret_cast<XrEventDataSessionStateChanged*>(&ev);
                const XrSessionState previousState = app().sessionState;
                app().sessionState = e->state;
                LOGI("session state -> %s (session=%p time=%lld)",
                     sessionStateName(e->state), (void*)e->session,
                     (long long)e->time);
                switch (e->state) {
                    case XR_SESSION_STATE_READY:
                        if (!app().sessionRunning) {
                            XrSessionBeginInfo bi{XR_TYPE_SESSION_BEGIN_INFO};
                            bi.primaryViewConfigurationType =
                                    XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
                            CHECK_XR(env, xrBeginSession(app().session, &bi));
                            app().sessionRunning = true;
                            LOGI("xrBeginSession OK(PRIMARY_STEREO)");
                        }
                        break;
                    case XR_SESSION_STATE_FOCUSED:
                        if (previousState != XR_SESSION_STATE_FOCUSED) {
                            xrHintFocusedGpuPerformance();
                        }
                        break;
                    case XR_SESSION_STATE_STOPPING:
                        if (app().sessionRunning) {
                            CHECK_XR(env, xrEndSession(app().session));
                            app().sessionRunning = false;
                            LOGI("xrEndSession OK");
                        }
                        break;
                    case XR_SESSION_STATE_EXITING:
                    case XR_SESSION_STATE_LOSS_PENDING:
                        app().exitRequested = true;
                        break;
                    default:
                        break;
                }
                break;
            }
            case XR_TYPE_EVENT_DATA_INSTANCE_LOSS_PENDING:
                LOGE("instance loss pending,退出 XR 循环");
                app().exitRequested = true;
                break;
            case XR_TYPE_EVENT_DATA_REFERENCE_SPACE_CHANGE_PENDING: {
                auto* e = reinterpret_cast<XrEventDataReferenceSpaceChangePending*>(&ev);
                LOGW("reference space change pending: space=%d poseValid=%d",
                     (int)e->referenceSpaceType, (int)e->poseValid);
                break;
            }
            case XR_TYPE_EVENT_DATA_INTERACTION_PROFILE_CHANGED:
                LOGI("interaction profile changed");
                // 手柄识别/profile 变更:dump 左右手当前生效的 interaction profile
                // (契约 B:按钮实体以运行时 dump 为准)
                xrInputDumpCurrentProfiles(env);
                env->ExceptionClear();
                break;
            default:
                // PICO 厂商事件(S0 不解析):打类型号继续,不当致命
                LOGI("未处理事件 type=%d,继续", (int)ev.type);
                break;
        }
    }
}

// ── 可用刷新率 dump(XR_FB_display_refresh_rate)────────────────────────────
void xrDumpRefreshRates(JNIEnv* env) {
    if (!app().extFbRefreshRate || !app().pfnEnumerateRefreshRates) {
        LOGW("=== 能力 dump 刷新率:XR_FB_display_refresh_rate 不可用,跳过 ===");
        return;
    }
    uint32_t count = 0;
    XrResult r = app().pfnEnumerateRefreshRates(app().session, 0, &count, nullptr);
    if (XR_FAILED(r)) {
        LOGW("xrEnumerateDisplayRefreshRatesFB(查数量)失败:%s", xrResultName(r));
        return;
    }
    std::vector<float> rates(count > 0 && count < 64 ? count : 0, 0.f);
    if (rates.empty()) {
        LOGI("=== 能力 dump 刷新率:runtime 未提供可选列表 ===");
        return;
    }
    r = app().pfnEnumerateRefreshRates(app().session, count, &count, rates.data());
    if (XR_FAILED(r)) {
        LOGW("xrEnumerateDisplayRefreshRatesFB(取值)失败:%s", xrResultName(r));
        return;
    }
    LOGI("=== 能力 dump 刷新率(%u 个) ===", count);
    std::string line = "  rates:";
    char buf[32];
    for (float f : rates) {
        snprintf(buf, sizeof(buf), " %.1f", f);
        line += buf;
    }
    LOGI("%s", line.c_str());
    if (app().pfnGetRefreshRate) {
        float cur = -1.f;
        if (XR_SUCCEEDED(app().pfnGetRefreshRate(app().session, &cur)))
            LOGI("  当前刷新率:%.1f Hz", cur);
    }
}

// ── 锁定 72Hz(XR_FB_display_refresh_rate)─────────────────────────────────
// 动机(2026-11-09 真机):90Hz 档下 GPU 99%/77°C、FrmLate 1~5/秒(迟到帧劣化
// ATW 重投影=转头抖动/漂移);72Hz 档预算 13.9ms,实测该档 0 丢帧。
// 请求 72.0,不在列表则取 ≤72 的最近档。
void xrRequestPreferredRefreshRate(JNIEnv* env) {
    if (!app().extFbRefreshRate || !app().pfnRequestRefreshRate) {
        LOGW("请求 72Hz:XR_FB_display_refresh_rate 不可用,保持 runtime 默认");
        return;
    }
    float target = 72.0f;
    if (app().pfnEnumerateRefreshRates) {
        uint32_t count = 0;
        if (XR_SUCCEEDED(app().pfnEnumerateRefreshRates(app().session, 0, &count, nullptr)) &&
            count > 0 && count < 64) {
            std::vector<float> rates(count, 0.f);
            if (XR_SUCCEEDED(app().pfnEnumerateRefreshRates(app().session, count, &count,
                                                            rates.data()))) {
                bool exact = false;
                float best = -1.f;
                for (float f : rates) {
                    if (fabsf(f - 72.0f) < 0.01f) { exact = true; break; }
                    if (f <= 72.0f && f > best) best = f;
                }
                if (!exact && best > 0.f) target = best;
            }
        }
    }
    XrResult r = app().pfnRequestRefreshRate(app().session, target);
    if (XR_SUCCEEDED(r)) {
        float cur = -1.f;
        if (app().pfnGetRefreshRate &&
            XR_SUCCEEDED(app().pfnGetRefreshRate(app().session, &cur)))
            LOGI("已请求 %.1f Hz,runtime 当前 %.1f Hz", target, cur);
        else
            LOGI("已请求 %.1f Hz", target);
    } else {
        LOGW("xrRequestDisplayRefreshRateFB(%.1f Hz)失败:%s", target, xrResultName(r));
    }
}

bool xrSessionRunning() { return app().sessionRunning; }
bool xrExitRequested() { return app().exitRequested; }
XrSessionState xrSessionState() { return app().sessionState; }
