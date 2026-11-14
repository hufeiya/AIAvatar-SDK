#pragma once

// xr_subtitle.h —— P2「字幕/聊天面板」(docs/xr-openxr-feasibility.md §6 P2 表)。
// 扩展:XR_KHR_android_surface_swapchain(SPEC_VERSION 4;S0 dump 确认 runtime
// 可用——54 个实例扩展之一,docs 同文 §2.1;头文件定义在
// openxr_loader_for_android 1.1.65 的 openxr_platform.h:50-64)。
// 机制(1.1.65 refpage 逐条核对,2026-11-12):
//   xrCreateSwapchainAndroidSurfaceKHR(session, info, swapchain, surface) ——
//   runtime 一次创建 XrSwapchain 与 Android Surface(jobject),App 用普通
//   Android API(本实现 = xrapp SubtitlePanel 的 Canvas)画进 Surface,合成器把
//   该 swapchain 当 quad 层采样。info 的 format/sampleCount/faceCount/arraySize/
//   mipCount 必须为 0;usageFlags 无特殊位要求,取 0;width/height 由 producer
//   控制、可能随时变化(本实现按创建尺寸画,Kotlin 侧 lockCanvas 若拿到不同
//   尺寸自适应布局并打日志——PICO 尺寸/DPI 行为待真机核,见 wave followUps)。
//   该 swapchain 唯一合法调用 = xrDestroySwapchain(acquire/wait/release/enumerate
//   一律非法);会话非 VISIBLE/FOCUSED 写 Surface 行为未定义(本实现只在文本
//   变化时写入,低频);STOPPING 前必须停写(Kotlin quiesce 在 OpenXrHost.stop()
//   先行,C++ teardown 见 xrSubtitleShutdown——先于 nativeStop 的 xrEndSession)。
// 层:XrCompositionLayerQuad 是 OpenXR 1.0 核心结构(openxr.h:1767),可见面 =
//   位姿 +Z 侧;朝向由 Kotlin 纯数学 XrSubtitleQuadPose 每帧计算(双眼中点 +
//   yaw-only billboard,可单测)经 nativeSetSubtitleQuadPose 喂入。
// 纪律:与 xr_depth.cpp 同款——创建/挂层任何失败只 loudly 落 [XR-SUBTITLE] 日志
//   并降级停用(渲染主链路照常),绝不抛 Java 异常拖垮会话;xrEndFrame 拒绝带
//   quad 层的提交时一击停用(只丢当帧,下一帧不带 quad 重试)。
// ⚠启用前提:XR_KHR_ANDROID_SURFACE_SWAPCHAIN_EXTENSION_NAME 必须进
//   xr_instance.cpp 的 wanted 清单(xr_instance.cpp 非本工位文件,见 wave
//   followUps)——未启用时本文件 loudly 降级,功能等价于关,主链路不受影响。
#include "xr_common.h"

#include <atomic>
#include <mutex>
#include <string>

struct XrSubtitleLayerState {
    bool extEnabled{false};        // XR_KHR_android_surface_swapchain 已启用
    bool setupAttempted{false};    // 本会话已尝试创建(失败不再重试)
    bool active{false};            // surface swapchain 创建成功
    bool sessionDisabled{false};   // 运行期一击停用(endFrame 拒绝)
    std::atomic<bool> desired{false};  // 期望开关(xrapp 装配期置位;FeatureFlags 关时恒 false)
    uint32_t width{0};             // 请求的 Surface 像素尺寸(create info w/h)
    uint32_t height{0};
    float widthMeters{0.8f};       // quad 物理尺寸(米;宽高比应与像素尺寸一致防拉伸)
    float heightMeters{0.25f};
    XrSwapchain swapchain{XR_NULL_HANDLE};
    jobject surfaceGlobal{nullptr};    // runtime 返回 Surface 的 GlobalRef(teardown 释放)
    // quad 层结构(状态体持有:xrEndFrame 调用期间指针必须存活)
    XrCompositionLayerQuad quad{};
    bool poseValid{false};         // Kotlin 已喂过至少一次位姿(喂前不挂层)
    // 每帧位姿(worldSpace=STAGE 米;OpenXrHost XR 线程 begin 后写、end 段读,
    // 同线程无竞争;mutex 兜底未来非 XR 线程的旋钮路径)
    std::mutex poseMutex;
    XrPosef pose{};
};

XrSubtitleLayerState& subtitleLayer();

// 扩展已启用?(xr_instance.cpp wanted 清单决定;未启用 = 子项降级停用)
bool xrSubtitleExtEnabled();

// 本帧是否挂 quad 层(active && desired && !sessionDisabled)
bool xrSubtitleFrameEnabled();

// 生命周期(挂点在 OpenXrHost.kt,本工位文件):
//   runLoop(XR 线程,nativeCreate 成功后)→ xrSubtitleCreateSurface:
//     返回 Surface jobject(GlobalRef)或 nullptr(全部失败路径 loudly 落日志)
//   runLoop finally(nativeStop 之前)→ xrSubtitleShutdown:
//     先于 xrEndSession 销毁 swapchain + GlobalRef(spec STOPPING 约束由
//     OpenXrHost.stop() 的 quiesce 更早在主线程满足)
jobject xrSubtitleCreateSurface(JNIEnv* env, uint32_t width, uint32_t height,
                                float widthMeters, float heightMeters);
void xrSubtitleShutdown(JNIEnv* env);

// 期望开关(Kotlin 旋钮;false=停挂层,surface 资源留待 shutdown 统一销毁,
// 避免「XR 帧在途时销毁 swapchain」的线程竞争)
void xrSubtitleApplyConfig(bool enabled);

// 每帧位姿(OpenXrHost XR 线程 begin 就绪后调;数学在 Kotlin XrSubtitleQuadPose)
void xrSubtitleSetQuadPose(float px, float py, float pz,
                           float qx, float qy, float qz, float qw);

// end 段组层挂接(xr_frame.cpp 调):仅 xrSubtitleFrameEnabled() && poseValid 时
// 返回 true 并把层指针写入 *outSlot(调用方 layerCount+1)。
bool xrSubtitleAttachLayer(XrCompositionLayerBaseHeader** outSlot);

// 运行期一击停用(endFrame 拒绝带 quad 层):loudly 落日志,本会话不再挂层。
// 返回 true 表示已停用(调用方按「丢当帧降级」处理)。
bool xrSubtitleDisableForSession(const char* why);

// 观测摘要(诊断日志用):ext-not-enabled / create-failed / active w×h / 等
std::string xrSubtitleStatusLine();
