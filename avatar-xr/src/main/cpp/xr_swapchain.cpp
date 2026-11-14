// xr_swapchain.cpp —— 格式枚举与选择、每眼一条 swapchain、图像/FBO 枚举
// 对应 docs/xr-openxr-feasibility.md §4.3 "xr_swapchain.cpp:每眼一条、格式选择、
// 图像枚举"。S0.1 直接渲进 swapchain 图像,色彩路线 A(§3.3):优先 SRGB8_ALPHA8。
// P2 批次二:颜色 swapchain 创建链入 foveation 支持位(XR_FB_foveation 家族,见
// xr_foveation.h);创建后依次挂注视点 setup(xr_foveation.cpp)与深度 swapchain
// 构建(xr_depth.cpp),teardown 对称挂 xrDestroyEyeSwapchains 开头。
#include "xr_common.h"
#include "xr_foveation.h"
#include "xr_depth.h"

namespace {
const char* glFormatName(int64_t f) {
    switch (f) {
        case 0x8058: return "GL_RGBA8";
        case 0x8C43: return "GL_SRGB8_ALPHA8";
        case 0x8059: return "GL_RGB10_A2";
        case 0x881A: return "GL_RGBA16F";
        case 0x8D62: return "GL_RGB565";
        case 0x805B: return "GL_RGBA4";
        case 0x805A: return "GL_RGB5_A1";
        case 0x8C41: return "GL_SRGB8";
        case 0x8194: return "GL_RGBA8_SNORM? (0x8194=RGBA8_SNORM)";
        case 0x93A3: return "GL_BGRA8_EXT";
        case 0x1908: return "GL_RGBA (unsized)";
        case 0x1907: return "GL_RGB (unsized)";
        default: return "?";
    }
}

}  // namespace

void xrCreateEyeSwapchains(JNIEnv* env) {
    // ── 格式枚举 + 选择 ─────────────────────────────────────────────────────
    uint32_t fmtCount = 0;
    CHECK_XR(env, xrEnumerateSwapchainFormats(app().session, 0, &fmtCount, nullptr));
    std::vector<int64_t> formats(fmtCount, 0);
    CHECK_XR(env, xrEnumerateSwapchainFormats(app().session, fmtCount, &fmtCount,
                                              formats.data()));
    formats.resize(fmtCount);
    app().swapchainFormats = formats;
    LOGI("=== 能力 dump 7a/7:swapchain 格式(%u 个) ===", fmtCount);
    for (auto f : formats) LOGI("  fmt: 0x%04llX (%s)", (unsigned long long)f, glFormatName(f));

    int64_t chosen = 0;
    for (auto f : formats)
        if (f == 0x8C43) { chosen = f; break; }  // GL_SRGB8_ALPHA8:§3.3 路线 A
    if (chosen == 0)
        for (auto f : formats)
            if (f == 0x8058) { chosen = f; break; }  // GL_RGBA8 回退
    if (chosen == 0 && !formats.empty()) chosen = formats[0];
    if (chosen == 0) {
        xrThrow(env, __FILE__, __LINE__, XR_ERROR_INITIALIZATION_FAILED,
                "runtime 未给出任何 swapchain 颜色格式");
        return;
    }
    app().colorFormat = chosen;
    LOGI("  选定格式:0x%04llX (%s)%s", (unsigned long long)chosen,
         glFormatName(chosen),
         chosen == 0x8C43 ? " —— §3.3 路线 A:sRGB 由硬件编码" : " —— SRGB8_ALPHA8 不可用!");

    // ── 每眼推荐尺寸(xrEnumerateViewConfigurationViews)────────────────────
    // 两段式:先 capacityInput=0 查数量(PICO runtime 对 views=nullptr 且
    // capacity>0 的调用会直接 SIGSEGV,实测 2026-11-08),再取数据
    uint32_t vCount = 0;
    CHECK_XR(env, xrEnumerateViewConfigurationViews(app().instance, app().systemId,
                                                    XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO,
                                                    0, &vCount, nullptr));
    if (vCount != 2) {
        xrThrow(env, __FILE__, __LINE__, XR_ERROR_INITIALIZATION_FAILED,
                "PRIMARY_STEREO 的 view 数是 " + std::to_string(vCount) + ",应为 2");
        return;
    }
    std::array<XrViewConfigurationView, 2> views{};
    for (auto& v : views) v.type = XR_TYPE_VIEW_CONFIGURATION_VIEW;
    CHECK_XR(env, xrEnumerateViewConfigurationViews(app().instance, app().systemId,
                                                    XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO,
                                                    vCount, &vCount, views.data()));
    app().viewCfg = views;
    LOGI("=== 能力 dump 7b/7:每眼推荐渲染尺寸 ===");
    for (uint32_t i = 0; i < vCount; ++i) {
        LOGI("  eye[%u]: recommended=%ux%u max=%ux%u sampleCount=%u", i,
             views[i].recommendedImageRectWidth, views[i].recommendedImageRectHeight,
             views[i].maxImageRectWidth, views[i].maxImageRectHeight,
             views[i].recommendedSwapchainSampleCount);
    }

    // ── 每眼建 swapchain + 图像 + FBO ────────────────────────────────────────
    // 维持原有画质；0.55 真机测试仍未稳定达标且人物明显模糊。
    // CPU Fence 耗时不代表 GPU 用时，应以 GPU 完成时间判断后续优化效果。
    constexpr float kRenderScale = 0.8f;
    for (uint32_t eye = 0; eye < 2; ++eye) {
        EyeSwapchain& es = app().eyes[eye];
        const XrViewConfigurationView& v = views[eye];
        uint32_t w = (uint32_t)(v.recommendedImageRectWidth * kRenderScale + 0.5f);
        uint32_t h = (uint32_t)(v.recommendedImageRectHeight * kRenderScale + 0.5f);
        if (v.maxImageRectWidth && w > v.maxImageRectWidth) w = v.maxImageRectWidth;
        if (v.maxImageRectHeight && h > v.maxImageRectHeight) h = v.maxImageRectHeight;
        XrSwapchainCreateInfo sci{XR_TYPE_SWAPCHAIN_CREATE_INFO};
        sci.arraySize = 1;
        sci.format = app().colorFormat;
        sci.width = w;
        sci.height = h;
        LOGI("  eye[%u] renderScale=%.2f: recommended %ux%u -> swapchain %ux%u"
             " (max %ux%u)", eye, kRenderScale, v.recommendedImageRectWidth,
             v.recommendedImageRectHeight, w, h, v.maxImageRectWidth,
             v.maxImageRectHeight);
        sci.mipCount = 1;
        sci.faceCount = 1;
        sci.sampleCount = v.recommendedSwapchainSampleCount;
        sci.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT |
                         XR_SWAPCHAIN_USAGE_SAMPLED_BIT;
        // P2 固定注视点:swapchain 声明 foveation 支持位(SCALED_BIN,Pico FFR 为
        // bin 缩放实现),不带此位 swapchain 不支持 foveation,xrUpdateSwapchainFB
        // 应用 profile 会被拒。runtime 拒绝时回退不带链重建:颜色主链路绝不被
        // P2 增强项拖垮。
        bool fovChained = xrFoveationWantsSwapchainFlags();
        // sci.next 必须指向活到 xrCreateSwapchain 返回的对象。
        XrSwapchainCreateInfoFoveationFB fci{XR_TYPE_SWAPCHAIN_CREATE_INFO_FOVEATION_FB};
        if (fovChained) {
            fci.flags = XR_SWAPCHAIN_CREATE_FOVEATION_SCALED_BIN_BIT_FB;
            sci.next = &fci;
        }
        XrResult rsc = xrCreateSwapchain(app().session, &sci, &es.handle);
        if (XR_FAILED(rsc) && fovChained) {
            LOGW("[XR-FOV] eye[%u] swapchain 带 foveation 支持位创建失败(%s),回退不带链重建",
                 eye, xrResultName(rsc));
            xrFoveationSetSwapchainFlagsRejected();
            sci.next = nullptr;
            rsc = xrCreateSwapchain(app().session, &sci, &es.handle);
        }
        if (XR_FAILED(rsc)) {
            xrThrow(env, __FILE__, __LINE__, rsc, "xrCreateSwapchain(eye 颜色)");
            return;
        }
        es.width = sci.width;
        es.height = sci.height;

        uint32_t imgCount = 0;
        CHECK_XR(env, xrEnumerateSwapchainImages(es.handle, 0, &imgCount, nullptr));
        std::vector<XrSwapchainImageOpenGLESKHR> imgs(
                imgCount, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR, nullptr, 0});
        CHECK_XR(env, xrEnumerateSwapchainImages(
                              es.handle, imgCount, &imgCount,
                              reinterpret_cast<XrSwapchainImageBaseHeader*>(imgs.data())));
        es.imageCount = imgCount;
        es.images.clear();
        es.fbos.assign(imgCount, 0);
        LOGI("  eye[%u] swapchain %ux%u 格式0x%04llX 图像数=%u", eye, es.width, es.height,
             (unsigned long long)app().colorFormat, imgCount);
        for (uint32_t i = 0; i < imgCount; ++i) {
            es.images.push_back(imgs[i].image);
            GLuint fbo = 0;
            glGenFramebuffers(1, &fbo);
            glBindFramebuffer(GL_FRAMEBUFFER, fbo);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                                   imgs[i].image, 0);
            GLenum st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            if (st != GL_FRAMEBUFFER_COMPLETE) {
                xrThrow(env, __FILE__, __LINE__, XR_ERROR_INITIALIZATION_FAILED,
                        "eye[" + std::to_string(eye) + "] 图像 " + std::to_string(i) +
                                " FBO 不完整,st=0x" + std::to_string(st));
                return;
            }
            es.fbos[i] = fbo;
        }
    }
    LOGI("swapchain:两眼全部就绪");
    // P2 批次二:颜色 swapchain 就绪后挂注视点 setup 与深度 swapchain 构建。
    // 两者任何失败只 loudly 降级停用(内部已兜),不拖垮颜色主链路。
    xrFoveationSetup(env);
    env->ExceptionClear();
    xrDepthCreateSwapchains(env);
    env->ExceptionClear();
}

void xrDestroyEyeSwapchains(JNIEnv* env) {
    // P2 批次二 teardown 先行:深度 swapchain / 注视点 profile 都是会话作用域,
    // 必须先于颜色 swapchain 与 xrDestroySession 销毁
    xrDepthDestroySwapchains();
    xrFoveationTeardown();
    for (auto& es : app().eyes) {
        if (es.handle == XR_NULL_HANDLE) continue;
        if (!es.fbos.empty()) {
            glDeleteFramebuffers((GLsizei)es.fbos.size(), es.fbos.data());
            es.fbos.clear();
        }
        es.images.clear();
        XrResult r = xrDestroySwapchain(es.handle);
        if (XR_FAILED(r)) LOGW("xrDestroySwapchain 失败:%s(继续 teardown)", xrResultName(r));
        es.handle = XR_NULL_HANDLE;
    }
    (void)env;
}
