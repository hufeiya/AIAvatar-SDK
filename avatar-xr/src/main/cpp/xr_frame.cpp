// xr_frame.cpp —— §3.2 帧循环,S0.2 两段式握手:
//   begin(XR 线程): xrWaitFrame → xrBeginFrame → xrLocateViews → 每眼
//                   acquire/wait 图像 → 填位姿/FOV/图像索引 交主线程
//   (主线程):       tick → 设两眼相机 → Filament render 左/右 → flushAndWait
//   end(XR 线程):   填深度(清 far,若深度层启用)→ release 两眼图像 →
//                   xrEndFrame(透视层[若 FB]+投影层[+深度信息链])
// S0.1 的"帧内容=清纯色"已被主线程 Filament 渲染取代;跨上下文同步用
// 主线程 flushAndWait(§3.2 S0 同步等级 ①,超预算再按 §10 #2 升级)。
// P2 批次二:深度层(XR_KHR_composition_layer_depth,xr_depth.cpp)挂点——
// begin 段颜色图像拿稳后 acquire/wait 深度图像;end 段颜色 release 后清深度、
// release 深度、把 XrCompositionLayerDepthInfoKHR 挂进两眼 view next 链;带深度
// 层的 xrEndFrame 被 runtime 拒绝时一击停用(丢当帧,下一帧起不带深度重试)。
// end 返回口径在 xr_common.h 原三种之上新增第三种返回 3 的情形:深度层被拒
// (xr_common.h 归并行工位不改,语义以本文件与 xr_depth.cpp 注释为准)。
// P2 批次二:字幕/聊天面板(XR_KHR_android_surface_swapchain,xr_subtitle.cpp)
// quad 层挂点——end 段组层时把 XrCompositionLayerQuad 追加在投影层之后
// (passthrough 垫底 → 投影 → 字幕);被 runtime 拒绝时一击停用(丢当帧,下一帧
// 起不带 quad 重试),与深度层同款降级纪律。
#include "xr_common.h"
#include "xr_depth.h"
#include "xr_subtitle.h"
#include "xr_panel.h"

#include <cmath>

namespace {

bool stateVisible(XrSessionState s) {
    return s == XR_SESSION_STATE_VISIBLE || s == XR_SESSION_STATE_FOCUSED;
}

// 布局常量(与 OpenXrHost.kt 的 outPoseFov/outImgIdx/outTimes 契约一致):
// outPoseFov = 每眼 [px,py,pz,qx,qy,qz,qw, aL,aR,aD,aU] × 2 = 22 floats
constexpr size_t POSE_FOV_PER_EYE = 11;
constexpr size_t POSE_FOV_COUNT = POSE_FOV_PER_EYE * 2;
// outTimes = [predictedDisplayTime, predictedDisplayPeriod](XrTime 纳秒)
constexpr size_t TIMES_COUNT = 2;

}  // namespace

int xrBeginXRFrame(JNIEnv* env, jfloatArray outPoseFov, jintArray outImgIdx,
                   jlongArray outTimes) {
    // 数组尺寸契约(见文件头):先验长度,防缓冲越界
    if (env->GetArrayLength(outPoseFov) < (jsize)POSE_FOV_COUNT ||
        env->GetArrayLength(outImgIdx) < 2 ||
        env->GetArrayLength(outTimes) < (jsize)TIMES_COUNT) {
        xrThrow(env, __FILE__, __LINE__, XR_ERROR_INITIALIZATION_FAILED,
                "nativeBeginXRFrame out 数组长度不符合契约(22/2/2)");
        return -1;
    }
    xrPollEvents(env);
    if (env->ExceptionCheck()) return -1;
    if (xrExitRequested()) return 1;
    if (!xrSessionRunning()) return 2;  // IDLE/STOPPING 后:让 Kotlin 线程睡一拍

    // ── 1. 等待帧节拍(runtime 节流,XR_INFINITE_DURATION = 全信任)──────────
    XrFrameState fs{XR_TYPE_FRAME_STATE};
    CHECK_XR_RET(env, xrWaitFrame(app().session, nullptr, &fs), -1);
    app().frameCount++;

    // ── 2. xrBeginFrame ──────────────────────────────────────────────────────
    XrResult r = xrBeginFrame(app().session, nullptr);
    if (r == XR_ERROR_SESSION_NOT_RUNNING) {
        LOGW("xrBeginFrame: 会话已不在运行(竞态,下一帧重试)");
        return 2;
    }
    if (XR_FAILED(r)) {
        xrThrow(env, __FILE__, __LINE__, r, "xrBeginFrame");
        return -1;
    }

    // ── 2.5 手柄输入轮询(契约 B 挂点):与 views 同一 predictedDisplayTime
    //  定位 grip pose。xrInputPoll 内部吞掉一切失败/异常,绝不影响渲染主链路。
    xrInputPoll(env, fs.predictedDisplayTime);
    if (env->ExceptionCheck()) env->ExceptionClear();

    const bool visible = stateVisible(xrSessionState());
    if (visible && !app().refreshRequestedOnce) {
        // 首个可见帧补刀:nativeCreate 时会话未 RUNNING,刷新率请求可能被 runtime 忽略
        app().refreshRequestedOnce = true;
        xrRequestPreferredRefreshRate(env);
        env->ExceptionClear();
    }
    if (!visible || !fs.shouldRender) {
        // SYNCHRONIZED(用户未戴头显/近距传感器遮挡):提交空层保持节拍
        XrFrameEndInfo ei{XR_TYPE_FRAME_END_INFO};
        ei.displayTime = fs.predictedDisplayTime;
        ei.environmentBlendMode = app().blendMode;
        ei.layerCount = 0;
        XrResult re = xrEndFrame(app().session, &ei);
        if (XR_FAILED(re)) {
            xrThrow(env, __FILE__, __LINE__, re, "xrEndFrame(空层)");
            return -1;
        }
        app().framesSkipped++;
        return 3;
    }

    // ── 3. 定位双眼:位姿 + FOV(world 空间 = STAGE,回退 LOCAL)────────────
    XrViewLocateInfo li{XR_TYPE_VIEW_LOCATE_INFO};
    li.viewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
    li.displayTime = fs.predictedDisplayTime;
    li.space = app().worldSpace;
    XrViewState vs{XR_TYPE_VIEW_STATE};
    std::array<XrView, 2> views{};
    views[0].type = XR_TYPE_VIEW;
    views[1].type = XR_TYPE_VIEW;
    uint32_t located = 0;
    CHECK_XR_RET(env, xrLocateViews(app().session, &li, &vs, 2, &located, views.data()), -1);
    if (located != 2) {
        xrThrow(env, __FILE__, __LINE__, XR_ERROR_INITIALIZATION_FAILED,
                "xrLocateViews 返回 " + std::to_string(located) + " 个 view,应为 2");
        return -1;
    }
    const XrViewStateFlags required = XR_VIEW_STATE_ORIENTATION_VALID_BIT |
                                      XR_VIEW_STATE_POSITION_VALID_BIT;
    if ((vs.viewStateFlags & required) != required) {
        XrFrameEndInfo ei{XR_TYPE_FRAME_END_INFO};
        ei.displayTime = fs.predictedDisplayTime;
        ei.environmentBlendMode = app().blendMode;
        CHECK_XR_RET(env, xrEndFrame(app().session, &ei), -1);
        app().framesSkipped++;
        return 3;
    }
    if (app().frameCount <= 3) {
        for (uint32_t i = 0; i < 2; ++i) {
            const XrPosef& p = views[i].pose;
            LOGI("eye[%u] 首帧位姿 pos=(%.3f, %.3f, %.3f) rot=(%.4f,%.4f,%.4f,%.4f) "
                 "FOV=(L%.1f° R%.1f° D%.1f° U%.1f°) poseFlags=0x%x",
                 i, p.position.x, p.position.y, p.position.z,
                 p.orientation.x, p.orientation.y, p.orientation.z, p.orientation.w,
                 views[i].fov.angleLeft * 180.0f / M_PI,
                 views[i].fov.angleRight * 180.0f / M_PI,
                 views[i].fov.angleDown * 180.0f / M_PI,
                 views[i].fov.angleUp * 180.0f / M_PI,
                 (unsigned)vs.viewStateFlags);
        }
    }

    // ── 4. 每眼 acquire/wait(Filament 渲染在主线程,这里只拿使用权)─────────
    std::array<uint32_t, 2> imgIdx{0, 0};
    std::array<bool, 2> colorWaited{false, false};
    auto acquireAndWait = [&](XrSwapchain swapchain, uint32_t* index, bool* waited) {
        XrSwapchainImageAcquireInfo ai{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
        XrResult result = xrAcquireSwapchainImage(swapchain, &ai, index);
        if (XR_FAILED(result)) return result;
        XrSwapchainImageWaitInfo wi{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
        wi.timeout = XR_INFINITE_DURATION;
        result = xrWaitSwapchainImage(swapchain, &wi);
        if (XR_SUCCEEDED(result) && result != XR_TIMEOUT_EXPIRED) *waited = true;
        return result;
    };
    auto releaseWaited = [&]() {
        for (uint32_t i = 0; i < 2; ++i) {
            if (colorWaited[i]) xrReleaseSwapchainImage(app().eyes[i].handle, nullptr);
        }
    };
    for (uint32_t eye = 0; eye < 2; ++eye) {
        XrResult rw = acquireAndWait(app().eyes[eye].handle, &imgIdx[eye], &colorWaited[eye]);
        if (rw != XR_SUCCESS) {
            releaseWaited();
            xrThrow(env, __FILE__, __LINE__, rw, "acquire/wait 颜色图像");
            return -1;
        }
    }

    // ── 4.5 深度层 acquire/wait(P2):颜色图像拿稳后取深度图像使用权。
    // 失败只 loudly 降级停用(xr_depth.cpp 内部兜住),绝不影响颜色主链路。
    xrDepthAcquireFrame(env);
    if (env->ExceptionCheck()) env->ExceptionClear();

    // ── 5. 填握手数据交主线程(布局契约见文件头)───────────────────────────
    jfloat* pf = env->GetFloatArrayElements(outPoseFov, nullptr);
    for (uint32_t eye = 0; eye < 2; ++eye) {
        const XrPosef& p = views[eye].pose;
        const XrFovf& f = views[eye].fov;
        const size_t o = eye * POSE_FOV_PER_EYE;
        pf[o + 0] = p.position.x; pf[o + 1] = p.position.y; pf[o + 2] = p.position.z;
        pf[o + 3] = p.orientation.x; pf[o + 4] = p.orientation.y;
        pf[o + 5] = p.orientation.z; pf[o + 6] = p.orientation.w;
        pf[o + 7] = f.angleLeft; pf[o + 8] = f.angleRight;
        pf[o + 9] = f.angleDown; pf[o + 10] = f.angleUp;
    }
    env->ReleaseFloatArrayElements(outPoseFov, pf, 0);
    jint* ii = env->GetIntArrayElements(outImgIdx, nullptr);
    ii[0] = (jint)imgIdx[0];
    ii[1] = (jint)imgIdx[1];
    if (env->GetArrayLength(outImgIdx) >= 4) { ii[2] = -1; ii[3] = -1; }
    env->ReleaseIntArrayElements(outImgIdx, ii, 0);
    jlong* tt = env->GetLongArrayElements(outTimes, nullptr);
    tt[0] = (jlong)fs.predictedDisplayTime;
    tt[1] = (jlong)fs.predictedDisplayPeriod;
    env->ReleaseLongArrayElements(outTimes, tt, 0);

    // 挂起握手:end 阶段 release + endFrame
    app().handshake.active = true;
    app().handshake.imgIdx[0] = imgIdx[0];
    app().handshake.imgIdx[1] = imgIdx[1];
    app().handshake.acquired[0] = app().handshake.acquired[1] = true;
    app().handshake.locatedViews = views;
    app().handshake.displayTime = fs.predictedDisplayTime;
    app().handshake.displayPeriodMs = (double)fs.predictedDisplayPeriod / 1e6;
    return 0;
}

int xrEndXRFrame(JNIEnv* env, bool rendered) {
    if (!app().handshake.active) return 3;  // begin 未就绪/已结束:无事可做

    // ── 0. 填深度图像(P2):主线程 GPU 已完成,XR 线程上下文清深度到 far。
    // 必须发生在 xrReleaseSwapchainImage 之前(runtime 要求提交的图像先写完先
    // release),glFinish 保证写完成后才 release(xr_depth.cpp)。
    if (rendered) {
        xrDepthFillFrame(env);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }

    // ── 1. release 两眼图像(主线程已等待 Filament GPU 完成)────────────────
    //  ⚠2026-11-09 实测:release 延后到 endFrame 之后,首个提交即
    //  XR_ERROR_LAYER_INVALID——Pico runtime 强制「引用的图像必须先 release
    //  再 endFrame」,deferred-release 模式在本机不可用。
    XrResult releaseError = XR_SUCCESS;
    for (uint32_t eye = 0; eye < 2; ++eye) {
        if (app().handshake.acquired[eye]) {
            XrResult rr = xrReleaseSwapchainImage(app().eyes[eye].handle, nullptr);
            if (XR_FAILED(rr)) {
                LOGW("xrReleaseSwapchainImage(eye[%u]) 失败:%s", eye, xrResultName(rr));
                if (XR_SUCCEEDED(releaseError)) releaseError = rr;
            }
            app().handshake.acquired[eye] = false;
        }
    }
    // 深度图像无条件释放(哪怕本帧未渲染/深度已停用——acquire 过就必须 release)
    xrDepthReleaseFrame();

    // ── 2. 组层提交:透视层(FB 通路,垫底)+ 投影层 ─────────────────────────
    if (XR_FAILED(releaseError)) {
        app().handshake.active = false;
        if (releaseError == XR_ERROR_SESSION_NOT_RUNNING) return 3;
        xrThrow(env, __FILE__, __LINE__, releaseError, "xrReleaseSwapchainImage");
        return -1;
    }
    {
        std::array<XrCompositionLayerProjectionView, 2> projViews{};
        for (uint32_t i = 0; i < 2; ++i) {
            const XrView& lv = app().handshake.locatedViews[i];
            projViews[i].type = XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW;
            projViews[i].pose = lv.pose;
            projViews[i].fov = lv.fov;
            projViews[i].subImage.swapchain = app().eyes[i].handle;
            projViews[i].subImage.imageArrayIndex = 0;
            projViews[i].subImage.imageRect.offset = {0, 0};
            projViews[i].subImage.imageRect.extent = {
                    app().eyes[i].width, app().eyes[i].height};  // XrExtent2Di = int32
        }
        XrCompositionLayerProjection proj{XR_TYPE_COMPOSITION_LAYER_PROJECTION};
        proj.space = app().worldSpace;
        proj.viewCount = 2;
        proj.views = projViews.data();
        // §3.3 alpha 链路:核心 ALPHA_BLEND 通路声明纹理源 alpha;FB 透视/OPAQUE 置 0。
        // opaqueLayer 诊断旋钮:置 0(不透明)验证 Pico ATW 是否跳过 alpha 层。
        proj.layerFlags = (app().coreAlphaBlend && !app().opaqueLayer)
                                  ? XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT
                                  : 0;
        // This flag is a compositor hint on the projection layer's next chain.
        // Layer alpha and the other composition layers are controlled independently.
        const XrCompositionLayerSettingsFB layerSettings{
                XR_TYPE_COMPOSITION_LAYER_SETTINGS_FB, nullptr,
                XR_COMPOSITION_LAYER_SETTINGS_QUALITY_SHARPENING_BIT_FB};
        if (rendered && app().projectionSharpening) {
            proj.next = &layerSettings;
        }

        // P2 深度层:本帧 acquire+filled 成功才把 XrCompositionLayerDepthInfoKHR
        // 挂进两眼 view next 链(nearZ/farZ 与渲染投影一致,见 xr_depth.cpp)
        bool depthAttached = false;
        if (rendered && xrDepthFrameEnabled() && depthLayer().frame.filled) {
            xrDepthAttachViews(projViews.data());
            depthAttached = true;
        }

        XrCompositionLayerBaseHeader* layers[4] = {};
        uint32_t layerCount = 0;
        if (app().passthroughActive)
            layers[layerCount++] =
                    reinterpret_cast<XrCompositionLayerBaseHeader*>(&app().passthroughLayer);
        if (rendered)
            layers[layerCount++] = reinterpret_cast<XrCompositionLayerBaseHeader*>(&proj);

        // P2 字幕/聊天面板:quad 层挂投影层之后(扩展未启用/未创建/位姿未喂/
        // 一击停用时 xrSubtitleAttachLayer 返回 false,零影响)
        bool subtitleAttached = false;
        if (xrSubtitleAttachLayer(layers + layerCount)) {
            ++layerCount;
            subtitleAttached = true;
        }

        // 阶段0 UI 面板 POC:第二个 quad 层(xr_panel.cpp;desired=面板开/关,
        // 位姿世界锁定打开时喂一次)。挂字幕之后,一击停用同款纪律。
        bool panelAttached = false;
        if (xrPanelAttachLayer(layers + layerCount)) {
            ++layerCount;
            panelAttached = true;
        }

        XrFrameEndInfo ei{XR_TYPE_FRAME_END_INFO};
        ei.displayTime = app().handshake.displayTime;
        ei.environmentBlendMode = app().blendMode;
        ei.layerCount = layerCount;
        ei.layers = layers;
        XrResult re = xrEndFrame(app().session, &ei);
        if (XR_FAILED(re)) {
            app().handshake.active = false;
            if (re == XR_ERROR_SESSION_NOT_RUNNING) {
                LOGW("xrEndFrame: 会话已不在运行(竞态,丢弃本帧)");
                return 3;
            }
            if (proj.next == &layerSettings &&
                (re == XR_ERROR_LAYER_INVALID || re == XR_ERROR_VALIDATION_FAILURE ||
                 re == XR_ERROR_FEATURE_UNSUPPORTED)) {
                app().projectionSharpening = false;
                app().framesSkipped++;
                LOGW("[XR-SHARPEN] xrEndFrame returned %s with sharpening requested; "
                     "retrying without it on the next frame", xrResultName(re));
                return 3;
            }
            // 深度层一击停用:runtime 拒绝带深度层的提交时,丢当帧并停用深度,
            // 下一帧起不带深度重试——不升级为会话致命(P2 增强项不拖垮主链路)
            if (depthAttached && xrDepthDisableForSession("xrEndFrame 拒绝带深度层的提交")) {
                return 3;
            }
            // 字幕 quad 层一击停用(同款纪律)
            if (subtitleAttached &&
                xrSubtitleDisableForSession("xrEndFrame 拒绝带 quad 层的提交")) {
                return 3;
            }
            // UI 面板 quad 层一击停用(同款纪律)
            if (panelAttached && xrPanelDisableForSession("xrEndFrame 拒绝带 quad 层的提交")) {
                return 3;
            }
            xrThrow(env, __FILE__, __LINE__, re, "xrEndFrame");
            return -1;
        }
        if (rendered) app().framesSubmitted++;
        else app().framesSkipped++;
    }

    app().handshake.active = false;

    // ── 3. 周期统计(§10 #11:fps 以 XR 循环自己计数为准)────────────────────
    if (app().lastLogTime == 0) app().lastLogTime = app().handshake.displayTime;
    const XrTime now = app().handshake.displayTime;
    if (now - app().lastLogTime >= 10'000'000'000LL) {  // 10 s
        LOGI("帧统计:已等 %llu 帧,提交 %llu,跳过 %llu,当前 displayPeriod=%.2f ms(≈%.1f Hz)",
             (unsigned long long)app().frameCount, (unsigned long long)app().framesSubmitted,
             (unsigned long long)app().framesSkipped,
             app().handshake.displayPeriodMs,
             app().handshake.displayPeriodMs > 0.0
                     ? 1000.0 / app().handshake.displayPeriodMs : 0.0);
        app().lastLogTime = now;
    }
    return 0;
}
