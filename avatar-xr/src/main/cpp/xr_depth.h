#pragma once

// xr_depth.h —— P2「提交深度层做位置重投影」(docs/xr-openxr-feasibility.md §6 P2 表)。
// 扩展:XR_KHR_composition_layer_depth(v6,2026-11-08 S0 dump 确认可用,序号
// out/xr-s0/xr-s0-logcat.txt:44)。XrCompositionLayerDepthInfoKHR 挂进每眼
// XrCompositionLayerProjectionView::next,由 runtime 用深度做逐像素位置重投影。
// 本波口径(诚实边界):深度 swapchain 资源 + acquire/fill/提交全链路在此落地;
// 填充=每帧清到 far(1.0)——远平面深度对 compositor 等价于「全部按远平面重投影」
// (位置修正≈0,不引入伪影的安全基线)。真实逐像素深度需把深度 swapchain 图像
// 导入 Filament 作 RenderTarget 的 DEPTH 附着(corelib XrStereoRenderer,不归本
// 工位,followUps);深度图像 GL 纹理名经 nativeGetEyeDepthInfo 暴露给宿主备好。
// 纪律:与 input 子系统同款——创建/填充/提交任何失败只 loudly 落 [XR-DEPTH] 日志
// 并降级停用(渲染主链路照常),绝不抛 Java 异常拖垮会话;endFrame 拒绝带深度层
// 的提交时一击停用(只丢当帧,下一帧不带深度重试),不升级为会话致命。
#include "xr_common.h"

struct XrDepthLayerState {
    bool extEnabled{false};        // XR_KHR_composition_layer_depth 已启用
    bool setupAttempted{false};    // 本会话已尝试创建(失败不再重试)
    bool active{false};            // 深度 swapchain 创建成功
    bool sessionDisabled{false};   // 运行期一击停用(endFrame 拒绝/填充失败)
    bool desired{true};            // 期望开关(Kotlin 旋钮;默认开)
    float nearZ{0.05f};            // 提交的近/远平面(须与渲染投影一致;corelib
    float farZ{100.0f};            //   §3.4:n=0.05/s、f=100/s,STAGE 米制 s=1)
    int64_t format{0};             // 选定的深度格式(GL 枚举)
    std::array<XrSwapchain, 2> swapchains{XR_NULL_HANDLE, XR_NULL_HANDLE};
    std::array<std::vector<GLuint>, 2> images;  // GL 深度纹理名(xrEnumerateSwapchainImages)
    std::array<std::vector<GLuint>, 2> fbos;    // 每图一个 FBO(仅 DEPTH 附着,填充用)
    std::array<uint32_t, 2> widths{};
    std::array<uint32_t, 2> heights{};
    // 挂层用深度信息(end 段组层时由 xrDepthAttachViews 填,views[i].next 指向;
    // 存状态体里保证 xrEndFrame 调用期间存活——比栈分配少一层跨文件耦合)
    XrCompositionLayerDepthInfoKHR viewDepthInfo[2]{};
    // 每帧握手(begin acquire → end fill/release/attach;每帧由 xr_frame.cpp 驱动)
    struct {
        uint32_t imgIdx[2]{0, 0};
        bool acquired[2]{false, false};
        bool waited[2]{false, false};
        bool filled{false};        // 本帧已清到 far(可提交)
    } frame;
};

XrDepthLayerState& depthLayer();

// 扩展已启用?(xr_instance.cpp 的 wanted 清单决定;每次现算)
bool xrDepthExtEnabled();

// 本帧是否走深度提交(创建成功 && 期望开 && 未被一击停用)
bool xrDepthFrameEnabled();

// 生命周期(xr_swapchain.cpp 挂点):
//   xrCreateEyeSwapchains 末尾(颜色 swapchain 尺寸就绪后)→ xrDepthCreateSwapchains
//   xrDestroyEyeSwapchains 开头(先于颜色 xrDestroySwapchain,先于 xrDestroySession)
//     → xrDepthDestroySwapchains
void xrDepthCreateSwapchains(JNIEnv* env);
void xrDepthDestroySwapchains();

// 每帧(xr_frame.cpp 挂点):
//   begin 段颜色图像 acquire/wait 成功后 → xrDepthAcquireFrame(env)
//     失败只降级(loudly),返回 false,本帧/本会话不带深度
//   end 段颜色 release 前、深度 release 前 → xrDepthFillFrame(env):清到 far
//     (填充只写深度 swapchain 自己的 FBO,与颜色图像 release 无顺序耦合)
//   深度 release → xrDepthReleaseFrame():无条件释放 acquire 过的图像
//   组层提交 → xrDepthAttachViews():把 XrCompositionLayerDepthInfoKHR 挂进
//     两眼 projection view 的 next 链(仅本帧 acquire+filled 成功时)
// end 段填充与 release 的次序约束:唯一硬约束 = 填充的 GL 写(glFinish)先于
// 深度图的 xrReleaseSwapchainImage;与颜色图像的 release 互不依赖,先后皆可
// ——xr_frame.cpp 实际次序:先填充,再 release 颜色,再 release 深度。后续
// 「深度图导入 Filament RT 池」工位按此挂点接线(填充在颜色 release 前)。
bool xrDepthAcquireFrame(JNIEnv* env);
void xrDepthFillFrame(JNIEnv* env);
void xrDepthReleaseFrame();
void xrDepthAttachViews(XrCompositionLayerProjectionView views[2]);

// 运行期一击停用(endFrame 带深度层被 runtime 拒绝):loudly 落日志,本会话
// 不再带深度提交。返回 true 表示已停用(调用方按「丢当帧降级」处理)。
bool xrDepthDisableForSession(const char* why);

// Kotlin 旋钮(OpenXrHost.setDepthLayerEnabled):nativeCreate 前后均可调。
void xrDepthApplyConfig(JNIEnv* env, bool enabled, float nearZ, float farZ);
