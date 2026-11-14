#pragma once

// xr_panel.h —— 阶段0「UI 面板 POC」(docs/xr-app-feature-port-plan.md §5.1):
// 第二个 XR_KHR_android_surface_swapchain quad 层,承载可交互 Android View 树
// (xrapp UiPanel:按钮/滑杆/滚动/文本框/焦点/内置键盘)。与 xr_subtitle.cpp
// 同机制、同纪律(扩展未启用/创建失败 loudly 降级;endFrame 拒绝一击停用;
// STOPPING 前停写 Surface 由 OpenXrHost.stop() 的 quiesce 满足),两点差异:
//   1. 位姿=世界锁定:面板打开时由 Kotlin 一次性喂入(头部前方布置),
//      不逐帧跟随(射线求交的命中目标不能随头动);
//   2. desired = 面板打开/关闭(swapchain 常驻;关闭只停挂层,内容保留)。
#include "xr_common.h"

#include <atomic>
#include <mutex>
#include <string>

struct XrPanelLayerState {
    bool extEnabled{false};        // XR_KHR_android_surface_swapchain 已启用
    bool setupAttempted{false};    // 本会话已尝试创建(失败不再重试)
    bool active{false};            // surface swapchain 创建成功
    bool sessionDisabled{false};   // 运行期一击停用(endFrame 拒绝)
    std::atomic<bool> desired{false};  // 面板打开标志(开启时 Kotlin 置位;装配期为 false 不抢戏)
    uint32_t width{0};             // 请求的 Surface 像素尺寸(create info w/h)
    uint32_t height{0};
    float widthMeters{0.72f};      // quad 物理尺寸(米;宽高比与像素尺寸一致防拉伸)
    float heightMeters{0.45f};
    XrSwapchain swapchain{XR_NULL_HANDLE};
    jobject surfaceGlobal{nullptr};    // runtime 返回 Surface 的 GlobalRef(teardown 释放)
    // quad 层结构(状态体持有:xrEndFrame 调用期间指针必须存活)
    XrCompositionLayerQuad quad{};
    bool poseValid{false};         // Kotlin 已喂过位姿(喂前不挂层)
    // 位姿(worldSpace=STAGE 米;打开时主线程喂一次、end 段 XR 线程读,
    // mutex 与 xr_subtitle 同款兜底)
    std::mutex poseMutex;
    XrPosef pose{};
};

XrPanelLayerState& panelLayer();

// 扩展已启用?(xr_instance.cpp wanted 清单决定;未启用 = 子项降级停用)
bool xrPanelExtEnabled();

// 本帧是否挂 quad 层(active && desired && !sessionDisabled)
bool xrPanelFrameEnabled();

// 生命周期(挂点在 OpenXrHost.kt,同 xr_subtitle):
jobject xrPanelCreateSurface(JNIEnv* env, uint32_t width, uint32_t height,
                             float widthMeters, float heightMeters);
void xrPanelShutdown(JNIEnv* env);

// 面板打开/关闭(关闭只停挂层,swapchain 与 Surface 资源留待 shutdown 统一销毁)
void xrPanelApplyConfig(bool enabled);

// 面板位姿(打开时一次性喂入;数学在 xrapp UiPanel)
void xrPanelSetQuadPose(float px, float py, float pz,
                        float qx, float qy, float qz, float qw);

// end 段组层挂接(xr_frame.cpp 调):仅 xrPanelFrameEnabled() && poseValid 时返回 true
bool xrPanelAttachLayer(XrCompositionLayerBaseHeader** outSlot);

// 运行期一击停用(endFrame 拒绝带 quad 层):loudly 落日志,本会话不再挂层
bool xrPanelDisableForSession(const char* why);

// 观测摘要(诊断日志用)
std::string xrPanelStatusLine();
