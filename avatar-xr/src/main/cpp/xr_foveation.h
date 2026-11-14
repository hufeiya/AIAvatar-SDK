#pragma once

// xr_foveation.h —— P2「固定注视点渲染」(docs/xr-openxr-feasibility.md §6 P2 表)。
// 口径 = 文档的「固定注视点」:FoveationProfile 由固定参数(level/verticalOffset,
// dynamic=DISABLED)一次创建,应用到双眼颜色 swapchain,逐帧零工作。
// 扩展链(XR_FB_foveation v1 + XR_FB_foveation_configuration v1,应用侧还需
// XR_FB_swapchain_update_state v3,三者 2026-11-08 S0 dump 均确认可用):
//   xrCreateFoveationProfileFB(session, levelProfile) -> XrFoveationProfileFB
//   xrUpdateSwapchainFB(swapchain, XrSwapchainStateFoveationFB{profile})
// 纪律:与 input 子系统同款——任何失败只 loudly 落 [XR-FOV] 日志并降级停用
// (渲染/提交主链路照常),绝不抛 Java 异常拖垮会话。「可用≠已启用」:以
// app().enabledExtensions 为准,xr_instance.cpp 的 wanted 清单决定。
// 位置注:xr_common.h 归并行工位,本文件不改动它;状态经 accessors 暴露。
#include "xr_common.h"

struct XrFoveationState {
    bool extEnabled{false};       // 三扩展全部已启用(xrCreateInstanceAndProbe 后为真)
    bool setupAttempted{false};   // 本会话已尝试过 setup(失败也不再重试)
    bool active{false};           // profile 创建+双眼应用全部成功
    bool desired{true};           // 期望开关(Kotlin 旋钮;默认开,MEDIUM 档)
    int level{2};                 // XrFoveationLevelFB:0=NONE 1=LOW 2=MEDIUM 3=HIGH
    float verticalOffset{0.0f};   // 注视点垂直偏移(固定)
    XrFoveationProfileFB profile{XR_NULL_HANDLE};
    PFN_xrCreateFoveationProfileFB pfnCreateProfile{nullptr};
    PFN_xrDestroyFoveationProfileFB pfnDestroyProfile{nullptr};
    PFN_xrUpdateSwapchainFB pfnUpdateSwapchain{nullptr};
};

XrFoveationState& foveation();

// 期望开关合法性(Kotlin 侧已验证,C++ 侧再防线):level 越界/false offset 返回 false
bool xrFoveationConfigValid(int level, float verticalOffset);

// 三扩展(FB_foveation + FB_foveation_configuration + FB_swapchain_update_state)
// 是否全部已启用(以 app().enabledExtensions 为准,每次现算——setup 在 swapchain
// 创建之后才跑,创建期也要能判)
bool xrFoveationExtEnabled();

// swapchain 创建钩(xr_swapchain.cpp 的颜色 swapchain 创建循环内每眼调用):
// 返回 true 时由调用方把 XR_SWAPCHAIN_CREATE_FOVEATION_SCALED_BIN_BIT_FB 的
// XrSwapchainCreateInfoFoveationFB 链进 XrSwapchainCreateInfo(仅当扩展启用且
// 期望开启);创建失败时调用方自动回退不带链重建并调此函数关闭本轮链路
// (setupAttempted=true,后续 xrFoveationSetup 直接按降级处理)。
bool xrFoveationWantsSwapchainFlags();
void xrFoveationSetSwapchainFlagsRejected();

// 生命周期(xr_swapchain.cpp 挂点):
//   xrCreateEyeSwapchains 末尾 → xrFoveationSetup(env)
//   xrDestroyEyeSwapchains 开头(先于颜色 xrDestroySwapchain)→ xrFoveationTeardown()
void xrFoveationSetup(JNIEnv* env);
void xrFoveationTeardown();

// Kotlin 旋钮(OpenXrHost.setFoveationProfile):nativeCreate 前后均可调;
// 会话已在时重建 profile 并重新应用到双眼 swapchain。
void xrFoveationApplyConfig(JNIEnv* env, bool enabled, int level, float verticalOffset);
