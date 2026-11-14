// xr_depth.cpp —— P2「提交深度层做位置重投影」实现(接口见 xr_depth.h)。
// JNI 旋钮放在本文件:jni_bridge.cpp 归并行工位,JNI 导出按符号名导出,所在
// 编译单元不限(与 jni_bridge 同一 .so)。
#include "xr_depth.h"

#include <cmath>
#include <cstring>

namespace {

XrDepthLayerState g_depth;

bool enabledHas(const char* name) {
    for (const auto& e : app().enabledExtensions)
        if (e == name) return true;
    return false;
}

const char* glDepthFormatName(int64_t f) {
    switch (f) {
        case 0x81A5: return "GL_DEPTH_COMPONENT16";
        case 0x81A6: return "GL_DEPTH_COMPONENT24";
        case 0x8CAC: return "GL_DEPTH_COMPONENT32F";
        case 0x88F0: return "GL_DEPTH24_STENCIL8";
        case 0x8DAD: return "GL_DEPTH32F_STENCIL8";
        case 0x84F9: return "GL_DEPTH_COMPONENT (unsized)";
        default: return "?";
    }
}

// 深度格式优先级:首选拿 GL_DEPTH_COMPONENT24(与 corelib Filament RT 池现用
// DEPTH24 同构,后续真实深度导入零转换),其余按精度回退;必须是
// xrEnumerateSwapchainFormats 给出的格式(runtime 不认的格式 xrCreateSwapchain
// 会拒,那里还有一击降级兜底)。
int64_t pickDepthFormat(const std::vector<int64_t>& formats) {
    static const int64_t kWant[] = {0x81A6, 0x8CAC, 0x88F0, 0x81A5};
    for (int64_t want : kWant)
        for (int64_t f : formats)
            if (f == want) return f;
    return 0;
}

}  // namespace

XrDepthLayerState& depthLayer() { return g_depth; }

bool xrDepthExtEnabled() {
    return enabledHas(XR_KHR_COMPOSITION_LAYER_DEPTH_EXTENSION_NAME);
}

bool xrDepthFrameEnabled() {
    return g_depth.active && g_depth.desired && !g_depth.sessionDisabled;
}

void xrDepthCreateSwapchains(JNIEnv* env) {
    (void)env;  // 降级路径不再抛 Java 异常(FBO 不完整也 loudly 降级)
    if (g_depth.setupAttempted) return;
    g_depth.setupAttempted = true;
    g_depth.extEnabled = xrDepthExtEnabled();
    if (!g_depth.extEnabled) {
        LOGW("[XR-DEPTH] 深度层降级停用:XR_KHR_composition_layer_depth 未启用"
             "(S0 dump 确认 runtime 可用;见 xr_instance.cpp wanted 清单)");
        return;
    }
    if (app().eyes[0].handle == XR_NULL_HANDLE) {
        LOGW("[XR-DEPTH] 深度层停用:颜色 swapchain 未就绪(只应在创建后调用)");
        return;
    }

    // ① 格式:颜色 swapchain 创建时已枚举过的 app().swapchainFormats 里挑深度格式
    int64_t fmt = pickDepthFormat(app().swapchainFormats);
    if (fmt == 0) {
        LOGW("[XR-DEPTH] 深度层降级停用:swapchainFormats(%zu 个)无深度格式",
             app().swapchainFormats.size());
        return;
    }

    // ② 每眼建深度 swapchain:尺寸=颜色 swapchain(subImage 矩形逐位一致,规避
    //    rect 不匹配校验);usage=DEPTH_STENCIL_ATTACHMENT
    for (uint32_t eye = 0; eye < 2; ++eye) {
        const EyeSwapchain& es = app().eyes[eye];
        XrSwapchainCreateInfo sci{XR_TYPE_SWAPCHAIN_CREATE_INFO};
        sci.arraySize = 1;
        sci.format = fmt;
        sci.width = es.width;
        sci.height = es.height;
        sci.mipCount = 1;
        sci.faceCount = 1;
        sci.sampleCount = app().viewCfg[eye].recommendedSwapchainSampleCount;
        sci.usageFlags = XR_SWAPCHAIN_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT;
        XrResult r = xrCreateSwapchain(app().session, &sci, &g_depth.swapchains[eye]);
        if (XR_FAILED(r)) {
            LOGW("[XR-DEPTH] eye[%u] 深度 swapchain 创建失败(%s,格式 %s):深度层降级停用",
                 eye, xrResultName(r), glDepthFormatName(fmt));
            xrDepthDestroySwapchains();
            return;
        }
        uint32_t imgCount = 0;
        // 图像枚举失败只降级(loudly),不抛 setup 致命——深度层是增强项
        XrResult re = xrEnumerateSwapchainImages(g_depth.swapchains[eye], 0, &imgCount, nullptr);
        if (XR_FAILED(re)) {
            LOGW("[XR-DEPTH] eye[%u] 深度图像枚举失败:%s,深度层降级停用", eye, xrResultName(re));
            xrDepthDestroySwapchains();
            return;
        }
        std::vector<XrSwapchainImageOpenGLESKHR> imgs(
                imgCount, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR, nullptr, 0});
        re = xrEnumerateSwapchainImages(
                g_depth.swapchains[eye], imgCount, &imgCount,
                reinterpret_cast<XrSwapchainImageBaseHeader*>(imgs.data()));
        if (XR_FAILED(re)) {
            LOGW("[XR-DEPTH] eye[%u] 深度图像枚举失败:%s,深度层降级停用", eye, xrResultName(re));
            xrDepthDestroySwapchains();
            return;
        }
        g_depth.images[eye].clear();
        g_depth.fbos[eye].assign(imgCount, 0);
        g_depth.widths[eye] = (uint32_t)sci.width;
        g_depth.heights[eye] = (uint32_t)sci.height;
        for (uint32_t i = 0; i < imgCount; ++i) {
            g_depth.images[eye].push_back(imgs[i].image);
            GLuint fbo = 0;
            glGenFramebuffers(1, &fbo);
            glBindFramebuffer(GL_FRAMEBUFFER, fbo);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D,
                                   imgs[i].image, 0);
            GLenum st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            if (st != GL_FRAMEBUFFER_COMPLETE) {
                // 填充路径(FBO clear)不可用 → 深度层整体降级;颜色渲染主链路不受影响
                LOGW("[XR-DEPTH] eye[%u] 深度图像 %u FBO 不完整(st=0x%x),深度层降级停用",
                     eye, i, st);
                xrDepthDestroySwapchains();
                return;
            }
            g_depth.fbos[eye][i] = fbo;
        }
        LOGI("[XR-DEPTH] eye[%u] 深度 swapchain %ux%u 格式%s(0x%04llX)图像数=%u", eye,
             sci.width, sci.height, glDepthFormatName(fmt), (unsigned long long)fmt, imgCount);
    }
    g_depth.format = fmt;
    g_depth.active = true;
    LOGI("[XR-DEPTH] 深度层就绪:每眼独立深度 swapchain,本波填充=清到 far(1.0);"
         "真实逐像素深度待 corelib RT 池导入深度图像(nativeGetEyeDepthInfo 已暴露纹理名)");
}

void xrDepthDestroySwapchains() {
    g_depth.active = false;
    g_depth.frame = {};
    for (uint32_t eye = 0; eye < 2; ++eye) {
        if (!g_depth.fbos[eye].empty()) {
            glDeleteFramebuffers((GLsizei)g_depth.fbos[eye].size(), g_depth.fbos[eye].data());
            g_depth.fbos[eye].clear();
        }
        g_depth.images[eye].clear();
        if (g_depth.swapchains[eye] != XR_NULL_HANDLE) {
            XrResult r = xrDestroySwapchain(g_depth.swapchains[eye]);
            if (XR_FAILED(r)) LOGW("[XR-DEPTH] xrDestroySwapchain(eye[%u]) 失败:%s", eye,
                                   xrResultName(r));
            g_depth.swapchains[eye] = XR_NULL_HANDLE;
        }
    }
}

bool xrDepthAcquireFrame(JNIEnv* env) {
    if (!xrDepthFrameEnabled()) return false;
    // 防御:上一帧遗留未释放的深度图像先释放(begin 段异常路径会跳过 end 的
    // release;不先释放,泄漏的 acquire 会逐步吃满图像数直至 wait 挂死)
    xrDepthReleaseFrame();
    g_depth.frame = {};
    for (uint32_t eye = 0; eye < 2; ++eye) {
        XrSwapchainImageAcquireInfo ai{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
        XrResult r = xrAcquireSwapchainImage(g_depth.swapchains[eye], &ai,
                                             &g_depth.frame.imgIdx[eye]);
        if (XR_FAILED(r)) {
            xrDepthDisableForSession("xrAcquireSwapchainImage(深度)");
            return false;
        }
        g_depth.frame.acquired[eye] = true;
        XrSwapchainImageWaitInfo wi{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
        wi.timeout = XR_INFINITE_DURATION;
        r = xrWaitSwapchainImage(g_depth.swapchains[eye], &wi);
        if (XR_FAILED(r)) {
            xrDepthDisableForSession("xrWaitSwapchainImage(深度)");
            return false;
        }
        g_depth.frame.waited[eye] = true;
    }
    (void)env;
    return true;
}

void xrDepthFillFrame(JNIEnv* env) {
    if (!xrDepthFrameEnabled() || !g_depth.frame.acquired[0]) return;
    // 本波填充=清到 far(1.0):compositor 对全远深度做位置重投影的修正≈0,
    // 是不引入伪影的安全基线;管线/带宽代价每眼一次全幅 clear。
    glClearDepthf(1.0f);  // GLES 只有 float 版(NDK gl3.h 无 glClearDepth,clang++ 已核实)
    for (uint32_t eye = 0; eye < 2; ++eye) {
        if (!g_depth.frame.acquired[eye]) continue;
        GLuint fbo = 0;
        if (g_depth.frame.imgIdx[eye] < g_depth.fbos[eye].size())
            fbo = g_depth.fbos[eye][g_depth.frame.imgIdx[eye]];
        if (fbo == 0) continue;
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glClear(GL_DEPTH_BUFFER_BIT);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
    }
    // XR 线程上下文发出的 GL 写必须完成后才能 xrReleaseSwapchainImage
    glFinish();
    g_depth.frame.filled = true;
    (void)env;
}

void xrDepthReleaseFrame() {
    for (uint32_t eye = 0; eye < 2; ++eye) {
        if (g_depth.frame.acquired[eye]) {
            XrResult r = xrReleaseSwapchainImage(g_depth.swapchains[eye], nullptr);
            if (XR_FAILED(r))
                LOGW("[XR-DEPTH] xrReleaseSwapchainImage(eye[%u]) 失败:%s", eye,
                     xrResultName(r));
            g_depth.frame.acquired[eye] = false;
            g_depth.frame.waited[eye] = false;
        }
    }
    g_depth.frame.filled = false;
}

void xrDepthAttachViews(XrCompositionLayerProjectionView views[2]) {
    if (!xrDepthFrameEnabled() || !g_depth.frame.filled) return;
    // 两眼各一条 XrCompositionLayerDepthInfoKHR(next 链),生命周期由调用方的
    // 栈帧保证(endFrame 返回前存活)。nearZ/farZ 必须与渲染投影一致,否则
    // runtime 的逐像素重投影解释错深度。
    for (uint32_t eye = 0; eye < 2; ++eye) {
        XrCompositionLayerDepthInfoKHR* di = &g_depth.viewDepthInfo[eye];
        di->type = XR_TYPE_COMPOSITION_LAYER_DEPTH_INFO_KHR;
        di->next = nullptr;
        di->subImage.swapchain = g_depth.swapchains[eye];
        di->subImage.imageArrayIndex = 0;
        di->subImage.imageRect.offset = {0, 0};
        di->subImage.imageRect.extent = {(int32_t)g_depth.widths[eye],
                                         (int32_t)g_depth.heights[eye]};
        di->minDepth = 0.0f;
        di->maxDepth = 1.0f;
        di->nearZ = g_depth.nearZ;
        di->farZ = g_depth.farZ;
        views[eye].next = di;
    }
}

bool xrDepthDisableForSession(const char* why) {
    if (g_depth.sessionDisabled) return true;
    g_depth.sessionDisabled = true;
    LOGE("[XR-DEPTH] 深度层本会话停用(%s):不带深度继续渲染,下一帧起生效", why);
    return true;
}

void xrDepthApplyConfig(JNIEnv* env, bool enabled, float nearZ, float farZ) {
    (void)env;
    if (!std::isfinite(nearZ) || !std::isfinite(farZ) || nearZ <= 0.0f || farZ <= nearZ) {
        LOGE("[XR-DEPTH] 配置被拒:nearZ=%f farZ=%f(要求有限值且 0<nearZ<farZ)", nearZ, farZ);
        return;
    }
    g_depth.desired = enabled;
    g_depth.nearZ = nearZ;
    g_depth.farZ = farZ;
    LOGI("[XR-DEPTH] 配置更新:desired=%s nearZ=%.3f farZ=%.3f", enabled ? "开" : "关",
         nearZ, farZ);
    if (!enabled) return;                 // 关闭即时生效(下一帧起不带深度)
    if (g_depth.sessionDisabled) return;  // 一击停用后不自动重建(需会话重启)
    if (!g_depth.active && app().eyes[0].handle != XR_NULL_HANDLE) {
        // 显式旋钮开启允许重试此前失败过的创建
        g_depth.setupAttempted = false;
        xrDepthCreateSwapchains(env);
        env->ExceptionClear();
    }
}

extern "C" {

JNIEXPORT void JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeSetDepthLayer(JNIEnv* env, jobject /*thiz*/,
                                                        jlong handle, jboolean enabled,
                                                        jfloat nearZ, jfloat farZ) {
    // handle==0 = 宿主尚未 start(nativeCreate 未跑):仍只存配置到全局状态,
    // 会话建立时生效(Kotlin 旋钮契约);其余非本会话句柄一律拒绝
    if (handle != reinterpret_cast<jlong>(&app()) && handle != 0) {
        jclass cls = env->FindClass("java/lang/IllegalStateException");
        if (cls) env->ThrowNew(cls, "nativeSetDepthLayer: handle 无效");
        return;
    }
    xrDepthApplyConfig(env, enabled == JNI_TRUE, (float)nearZ, (float)farZ);
}

JNIEXPORT jintArray JNICALL
Java_com_neethu_avatarxr_OpenXrHost_nativeGetEyeDepthInfo(JNIEnv* env, jobject /*thiz*/,
                                                          jlong handle, jint eye) {
    if (handle != reinterpret_cast<jlong>(&app()) || eye < 0 || eye > 1) {
        jclass cls = env->FindClass("java/lang/IllegalStateException");
        if (cls) env->ThrowNew(cls, "nativeGetEyeDepthInfo: handle/eye 无效");
        return nullptr;
    }
    // 深度层未就绪(扩展未启用/创建降级/会话停用)→ 返回 null,消费方按无深度处理
    if (!g_depth.active) return nullptr;
    const std::vector<GLuint>& imgs = g_depth.images[eye];
    std::vector<jint> tmp;
    tmp.reserve(4 + imgs.size());
    tmp.push_back((jint)g_depth.widths[eye]);
    tmp.push_back((jint)g_depth.heights[eye]);
    tmp.push_back((jint)imgs.size());
    for (GLuint img : imgs) tmp.push_back((jint)img);
    tmp.push_back((jint)(g_depth.format & 0xFFFF));
    // 布局:[w, h, count, tex0..texN-1, formatLow16](count=tex 个数;format 尾缀,
    // 消费方按 count 切分)——与 nativeGetEyeInfo 的 [w,h,count,tex...] 契约同构
    // 分配必须按实际写入元素数(4+count;曾按 3+count 分配致 dst.length 越界崩溃)
    jintArray arr = env->NewIntArray((jsize)tmp.size());
    if (arr == nullptr) return nullptr;
    env->SetIntArrayRegion(arr, 0, (jsize)tmp.size(), tmp.data());
    return arr;
}

}  // extern "C"
