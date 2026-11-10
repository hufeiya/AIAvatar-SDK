// xr_passthrough.cpp —— §3.5 三级透视探测与接入
// 1) 核心 ALPHA_BLEND(实例探测时已定论) 2) XR_FB_passthrough 层 3) PICO 厂商扩展。
// 探测结论全部落 logcat,S0 结束回填 docs §11 待定项 2。
#include "xr_common.h"

#include <cctype>

void xrSetupPassthrough(JNIEnv* env) {
    LOGI("=== 能力 dump 透视机制(§3.5 三级探测) ===");
    // 级别 1:xr_instance.cpp 已把 xrEnumerateEnvironmentBlendModes 的结果定论
    if (app().coreAlphaBlend) {
        LOGI("透视级别 1 命中:ALPHA_BLEND —— 应用内容直接叠在相机画面上,由 runtime 合成;"
             "本阶段纯色 alpha=1 将完全遮住透视(预期),后续阶段把背景设为 alpha=0 即透视可见");
        return;
    }

    // 级别 2:XR_FB_passthrough
    if (app().extFbPassthrough) {
        LOGI("透视级别 1 未命中,尝试级别 2:XR_FB_passthrough(扩展已启用)");
        if (!app().pfnCreatePassthrough) {
            LOGW("FB_passthrough 扩展启用但 xrCreatePassthroughFB 拿不到,放弃级别 2");
        } else {
            XrPassthroughCreateInfoFB pci{XR_TYPE_PASSTHROUGH_CREATE_INFO_FB};
            XrResult r = app().pfnCreatePassthrough(app().session, &pci, &app().passthrough);
            if (XR_FAILED(r)) {
                LOGW("xrCreatePassthroughFB 失败:%s —— Pico runtime 拒绝透视,放弃级别 2",
                     xrResultName(r));
            } else {
                XrPassthroughLayerCreateInfoFB lci{XR_TYPE_PASSTHROUGH_LAYER_CREATE_INFO_FB};
                lci.passthrough = app().passthrough;
                lci.purpose = XR_PASSTHROUGH_LAYER_PURPOSE_PROJECTED_FB;
                r = app().pfnCreatePassthroughLayer(app().session, &lci,
                                                    &app().passthroughLayer);
                if (XR_FAILED(r)) {
                    LOGW("xrCreatePassthroughLayerFB 失败:%s", xrResultName(r));
                } else {
                    r = app().pfnPassthroughStart(app().passthrough);
                    if (XR_FAILED(r)) {
                        LOGW("xrPassthroughStart 失败:%s", xrResultName(r));
                    } else {
                        app().passthroughActive = true;
                        LOGI("透视级别 2 命中:XR_FB_passthrough 已启动,投影层下垫透视层");
                        return;
                    }
                }
            }
        }
    }

    // 级别 3:PICO 厂商扩展 —— 只记录线索,不做未文档化调用
    LOGW("透视级别 2 未命中,进入级别 3 记录:可用厂商/透视相关扩展如下(纯记录)");
    bool any = false;
    for (const auto& e : app().availableExtensions) {
        std::string low = e;
        for (auto& c : low) c = (char)tolower((unsigned char)c);
        if (low.find("pico") != std::string::npos || low.find("pvr") != std::string::npos ||
            low.find("passthrough") != std::string::npos ||
            low.find("environment") != std::string::npos) {
            LOGW("  线索扩展:%s", e.c_str());
            any = true;
        }
    }
    LOGE("透视结论(最终):级别1/2/3 均不可用,%s —— S0.1 以 OPAQUE 混合模式渲染,"
         "纯色点亮仍可行,P1 换 PICO OpenXR SDK loader 再探",
         any ? "厂商线索见上行" : "runtime 未暴露任何透视类扩展");
}

void xrDestroyPassthrough(JNIEnv* env) {
    if (app().passthroughLayer != XR_NULL_HANDLE && app().pfnDestroyPassthroughLayer) {
        XrResult r = app().pfnDestroyPassthroughLayer(app().passthroughLayer);
        if (XR_FAILED(r)) LOGW("xrDestroyPassthroughLayerFB 失败:%s", xrResultName(r));
        app().passthroughLayer = XR_NULL_HANDLE;
    }
    if (app().passthrough != XR_NULL_HANDLE && app().pfnDestroyPassthrough) {
        XrResult r = app().pfnDestroyPassthrough(app().passthrough);
        if (XR_FAILED(r)) LOGW("xrDestroyPassthroughFB 失败:%s", xrResultName(r));
        app().passthrough = XR_NULL_HANDLE;
    }
    app().passthroughActive = false;
    (void)env;
}
