#pragma once

// openxr_platform.h(XR_USE_PLATFORM_ANDROID/XR_USE_GRAPHICS_API_OPENGL_ES)要求
// jni.h 与 EGL 头先行包含,再进 OpenXR 头
#include <jni.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <android/log.h>

// XR_USE_* 必须在 openxr_platform.h 之前定义
#define XR_USE_PLATFORM_ANDROID
#define XR_USE_GRAPHICS_API_OPENGL_ES

#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>

#include <array>
#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

#define LOG_TAG "AvatarXR"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// ── 错误出口 ────────────────────────────────────────────────────────────────
// 原则(docs §8):所有 xr* 返回值逐一核对;失败打 logcat 并抛 Java
// RuntimeException 带明确原因,绝不静默吞错或黑屏。
void xrThrow(JNIEnv* env, const char* file, int line, XrResult res, const std::string& what);
const char* xrResultName(XrResult res);

// 用于返回 void 的函数
#define CHECK_XR(env, call)                                                     \
    do {                                                                        \
        XrResult _r = (call);                                                   \
        if (XR_FAILED(_r)) {                                                    \
            xrThrow(env, __FILE__, __LINE__, _r, #call);                        \
            return;                                                             \
        }                                                                       \
    } while (0)

// 用于有返回值的函数(失败时以 _ret 值返回)
#define CHECK_XR_RET(env, call, _ret)                                           \
    do {                                                                        \
        XrResult _r = (call);                                                   \
        if (XR_FAILED(_r)) {                                                    \
            xrThrow(env, __FILE__, __LINE__, _r, #call);                        \
            return (_ret);                                                      \
        }                                                                       \
    } while (0)

// ── 每眼 swapchain ──────────────────────────────────────────────────────────
struct EyeSwapchain {
    XrSwapchain handle{XR_NULL_HANDLE};
    int32_t width{0};
    int32_t height{0};
    uint32_t imageCount{0};
    std::vector<GLuint> images;  // GL 纹理名(来自 xrEnumerateSwapchainImages)
    std::vector<GLuint> fbos;    // 每图一个 FBO,创建 swapchain 后即建好

    GLuint fboForImage(uint32_t index) const {
        return (index < fbos.size()) ? fbos[index] : 0;
    }
};

// ── 输入(契约 B,xr_input.cpp)──────────────────────────────────────────────
// C++→Kotlin 分发桥:C++ 每帧轮询只取 OpenXR 动作**原始状态**,经 JNI 投给
// Kotlin 侧 XrInputDispatcher(按下/松开事件沿、事件分发、异常隔离都在那边,
// 可单测)。C++ 只持分发器的 GlobalRef;换手用原子指针,退役引用延迟到 XR
// 线程下一帧轮询前回收,避免回调进行中 DeleteGlobalRef 造成 use-after-free。
struct XrInputDispatcherRef {
    jobject obj{nullptr};
    jmethodID mDispatchButton{nullptr};   // (IIZZ)V  action,hand,active,state
    jmethodID mDispatchJoystick{nullptr}; // (IZFF)V  hand,active,x,y
    jmethodID mDispatchPose{nullptr};     // (IZFFFFFFF)V  hand,valid,px,py,pz,qx,qy,qz,qw
    // P2 手部追踪:hand,tracking,headValid,jointFlags,data(可空——旧分发器没有
    // 该方法时手柄照常,只有手部追踪停用)
    jmethodID mDispatchHandJoints{nullptr}; // (IIZZI[F)V
};

// ── 手部追踪(P2「挥手回应」,XR_EXT_hand_tracking,xr_input.cpp)──────────────
// 三级探测,任何一级失败只降级停用手部追踪,手柄路径(XrInputState 其余字段)
// 照常,且每级都 loudly 落 [XR-HAND] 日志,不静默假成功:
//   ① 实例扩展启用(查 enabledExtensions——xr_instance.cpp 的 wanted 清单决定,
//      runtime「可用」≠「已启用」);② 系统能力(XrSystemHandTrackingPropertiesEXT
//      .supportsHandTracking);③ xrCreateHandTrackerEXT 双手创建成功。
// 坑位纪律:XR_HAND_JOINT_COUNT_EXT 是编译期常量(26),joints 数组由调用方分配
// ——非 capacity 协商型枚举,无 PICO「capacity>0+null 会 SIGSEGV」坑;但本文件
// 其余 Enumerate/pathToString 类调用仍一律两段式。
// 数据布局契约(与 Kotlin XrInputDispatcher 的 HAND_* 常量一一对应):
//   jfloatArray[kHandDataFloats] = 头部 xyz(kHeadFloats)+ 每关节
//   [px,py,pz,qx,qy,qz,qw,radius](kJointFloats),头部取 VIEW 空间原点定位到
//   worldSpace(抬手判定的参照),关节经 xrLocateHandJointsEXT 定位到同一
//   worldSpace——与手柄 aim pose 同一 STAGE/LOCAL 米制。
static constexpr size_t kHandHeadFloats = 3;
static constexpr size_t kHandJointFloats = 8;  // pos3 + quat4 + radius1
static constexpr size_t kHandDataFloats =
        kHandHeadFloats + XR_HAND_JOINT_COUNT_EXT * kHandJointFloats;

struct XrHandTrackingState {
    bool setupAttempted{false};   // 本会话已尝试过手部初始化(失败也不再重试)
    bool enabled{false};          // 三级探测全过才 true;false=手柄模式照常
    bool systemSupports{false};   // ② XrSystemHandTrackingPropertiesEXT 探测结果
    XrHandTrackerEXT tracker[2]{XR_NULL_HANDLE, XR_NULL_HANDLE};  // [0]=left [1]=right
    PFN_xrCreateHandTrackerEXT pfnCreateTracker{nullptr};
    PFN_xrDestroyHandTrackerEXT pfnDestroyTracker{nullptr};
    PFN_xrLocateHandJointsEXT pfnLocateJoints{nullptr};
    // 每帧复用的关节缓冲(26 关节),免逐帧分配
    std::vector<XrHandJointLocationEXT> joints[2];
    // 投递给 Kotlin 的复用缓冲:数组本体在 Java 堆(GlobalRef),C++ 每帧只
    // SetFloatArrayRegion 后整体投递,稳态零分配
    jfloatArray jointDataJava[2]{nullptr, nullptr};
    float jointData[2][kHandDataFloats] = {};
    uint64_t framesLocated[2]{0, 0};     // 诊断:定位成功帧数
    bool locateWarned[2]{false, false};  // 定位失败告警每手只发一次(会话内)
};

struct XrInputState {
    bool setupAttempted{false};   // 本会话已尝试过初始化(失败也不再重试)
    bool enabled{false};          // 动作集创建+绑定建议+attach 全部成功才 true
    bool currentProfileDumped{false};  // 已 dump 过当前生效 profile(每个会话一次)
    XrActionSet actionSet{XR_NULL_HANDLE};
    XrAction primaryAction{XR_NULL_HANDLE};    // primary(按钮 click,PTT 用)
    XrAction triggerAction{XR_NULL_HANDLE};
    XrAction gripAction{XR_NULL_HANDLE};
    XrAction joystickAction{XR_NULL_HANDLE};   // thumbstick x/y(Vector2f)
    // 轴分量标量备用(2026-11-14 joy=0 排查,第七轮探针后引入):Vector2f 组合
    // 通道 isActive=false 且值恒 0,而标量通道全活(布尔/click/value 先例)——
    // thumbstick/x 与 /y 本就是合法的标量输入,绑成两个 FLOAT 动作,Vector2f 死
    // 时从双标量折算摇杆(value 备用路径的轴版)
    XrAction joystickXAction{XR_NULL_HANDLE};
    XrAction joystickYAction{XR_NULL_HANDLE};
    XrAction poseAction{XR_NULL_HANDLE};       // grip pose
    // value 备用动作(2026-11-13 真机排查引入):PICO runtime 对 neo3 profile 的
    // trigger/squeeze 只激活 value 组件、click 绑定恒 isActive=false 时,从模拟量
    // (>0.5=按下)折算布尔态,与 click 来源合并;两路都活时行为不变
    XrAction triggerValueAction{XR_NULL_HANDLE};
    XrAction gripValueAction{XR_NULL_HANDLE};
    // 摇杆 click 占位动作(2026-11-14 joy=0 排查→第七轮探针证实):neo3
    // thumbstick 的 Vector2f 通道 isActive=false 且值恒 0,绑上 thumbstick/click
    // 后 stick_click isActive=true(探针日志)——runtime 需要摇杆 click 在绑定组
    // 里占位;轴通道是否随之复活待真机确认,复活则本占位从诊断升级为必需
    XrAction stickClickAction{XR_NULL_HANDLE};
    bool lastStickClickActive{false};       // stick_click isActive 沿观察(只沿打日志)
    // value 折算的施密特迟滞锁存([0]=trigger,[1]=grip × 手):模拟量在 0.5 附近
    // 抖动会产生假按下沿(2026-11-14 真机:5 秒连发 8 次 REANCHOR),>0.6 锁存/
    // <0.4 释放,click 来源的瞬时沿不受影响
    bool valueLatched[2][2]{{false, false}, {false, false}};
    // 绑定模式(suggestBindings 落档;dumpCurrentProfiles 时随 profile dump 再打
    // 一条——绑定建议行发生在实例创建期,长会话下 logcat 可能已轮转出去):
    // pico-full(18条含摇杆) / pico-mid(保守+摇杆) / pico-conservative(无摇杆)
    // / touch-full / simple-only
    std::string bindingMode{"unknown"};
    XrPath handPath[2]{XR_NULL_PATH, XR_NULL_PATH};   // /user/hand/left, /user/hand/right
    XrSpace poseSpace[2]{XR_NULL_HANDLE, XR_NULL_HANDLE};  // grip pose 的 action space
    bool sessionNotFocusedLogged{false};       // SESSION_NOT_FOCUSED 只解释一次
    XrTime lastWarnTime{0};                    // 告警节流(displayTime 域,5 s 一条)
    // 交互 profile 变更监控(PICO 手部/手柄模式互切会换 profile,静默换档=
    // 动作 isActive 整体翻转的常见根因):每 90 帧比对一次,变了才打日志
    uint32_t profileWatchSeq{0};
    XrPath lastWatchedProfile[2]{XR_NULL_PATH, XR_NULL_PATH};
    // aim pose isActive 沿观察(2026-11-14 手柄位姿失效排查):与按钮同款纪律,
    // 只沿触发打日志
    bool poseActiveSeen[2]{false, false};
    bool lastPoseActive[2]{false, false};
    std::atomic<XrInputDispatcherRef*> dispatcher{nullptr};
    std::mutex retiredMutex;
    std::vector<XrInputDispatcherRef*> retired;  // 旧分发器引用,XR 线程回收
    // 手部追踪(P2 挥手):与手柄路径互相独立——手柄初始化失败不影响手部采样
    XrHandTrackingState handTracking;
};

// ── 全局会话状态(S0.1 单会话单实例,进程内唯一)──────────────────────────
struct XrAppState {
    // instance 层(xr_instance.cpp)
    JavaVM* vm{nullptr};              // XR_KHR_android_create_instance 需要两处都传
    jobject appActivity{nullptr};     // GlobalRef
    XrInstance instance{XR_NULL_HANDLE};
    XrSystemId systemId{XR_NULL_SYSTEM_ID};
    std::vector<std::string> availableExtensions;
    std::vector<std::string> enabledExtensions;
    bool extDebugUtils{false};
    bool extFbPassthrough{false};
    bool extFbRefreshRate{false};
    bool projectionSharpening{false};  // XR_FB_composition_layer_settings, until rejected
    bool refreshRequestedOnce{false};
    /** 诊断旋钮(2026-11-09):true=投影层置 0 层标志(不透明,盖住透视层)。
     *  验证「Pico ATW 是否跳过 alpha 混合层」——不透明模式下转头不抖即实锤。 */
    bool opaqueLayer{false};
    XrDebugUtilsMessengerEXT messenger{XR_NULL_HANDLE};
    PFN_xrDestroyDebugUtilsMessengerEXT pfnDestroyMessenger{nullptr};
    // system 能力(xr_instance.cpp)
    XrSystemProperties sysProps{};
    std::vector<XrEnvironmentBlendMode> blendModes;
    XrEnvironmentBlendMode blendMode{XR_ENVIRONMENT_BLEND_MODE_OPAQUE};
    bool coreAlphaBlend{false};  // §3.5 结论 1:核心 ALPHA_BLEND 直接可用
    // session 层(xr_session.cpp)
    XrSession session{XR_NULL_HANDLE};
    EGLDisplay eglDisplay{EGL_NO_DISPLAY};
    EGLContext eglContext{EGL_NO_CONTEXT};
    XrSpace viewSpace{XR_NULL_HANDLE};
    XrSpace stageSpace{XR_NULL_HANDLE};  // 不支持 STAGE 时为空
    XrSpace worldSpace{XR_NULL_HANDLE};  // 定位/提交用:优先 STAGE,回退 LOCAL
    const char* worldSpaceName{"NONE"};
    bool sessionRunning{false};
    XrSessionState sessionState{XR_SESSION_STATE_UNKNOWN};
    bool exitRequested{false};
    // swapchain 层(xr_swapchain.cpp)
    int64_t colorFormat{0};
    std::vector<int64_t> swapchainFormats;
    std::array<XrViewConfigurationView, 2> viewCfg{};
    std::array<EyeSwapchain, 2> eyes{};
    // 透视(xr_passthrough.cpp)
    bool passthroughActive{false};
    XrPassthroughFB passthrough{XR_NULL_HANDLE};
    XrPassthroughLayerFB passthroughLayer{XR_NULL_HANDLE};
    // 帧循环(xr_frame.cpp)
    uint64_t frameCount{0};
    uint64_t framesSubmitted{0};
    uint64_t framesSkipped{0};
    XrTime lastLogTime{0};
    // S0.2 两段式帧握手状态:begin 阶段 acquire 的图像与定位结果,end 阶段消费
    struct {
        bool active{false};                 // begin 成功、待 end
        uint32_t imgIdx[2]{0, 0};           // 每眼 acquire 到的图像索引
        bool acquired[2]{false, false};     // 是否已 acquire(部分失败要补 release)
        std::array<XrView, 2> locatedViews{};  // 提交层用 begin 时的位姿/FOV
        XrTime displayTime{0};              // begin 的 xrWaitFrame 预测显示时刻
        double displayPeriodMs{0.0};        // 预测帧周期(ms,统计 Hz 用)
    } handshake;
    // 输入(契约 B 手柄输入,xr_input.cpp):任何失败只降级打 logcat,不拖垮渲染
    XrInputState input;
    // 扩展函数指针(xr_instance.cpp 取,session/帧用)
    PFN_xrGetOpenGLESGraphicsRequirementsKHR pfnGlesRequirements{nullptr};
    PFN_xrEnumerateDisplayRefreshRatesFB pfnEnumerateRefreshRates{nullptr};
    PFN_xrGetDisplayRefreshRateFB pfnGetRefreshRate{nullptr};
    PFN_xrRequestDisplayRefreshRateFB pfnRequestRefreshRate{nullptr};
    PFN_xrCreatePassthroughFB pfnCreatePassthrough{nullptr};
    PFN_xrDestroyPassthroughFB pfnDestroyPassthrough{nullptr};
    PFN_xrCreatePassthroughLayerFB pfnCreatePassthroughLayer{nullptr};
    PFN_xrDestroyPassthroughLayerFB pfnDestroyPassthroughLayer{nullptr};
    PFN_xrPassthroughStartFB pfnPassthroughStart{nullptr};
    PFN_xrPassthroughPauseFB pfnPassthroughPause{nullptr};
    PFN_xrPassthroughLayerPauseFB pfnLayerPause{nullptr};
    PFN_xrPassthroughLayerResumeFB pfnLayerResume{nullptr};
};

// 定义在 jni_bridge.cpp(进程内唯一会话状态)
XrAppState& app();

// ── 各 cpp 的入口(统一在此声明)─────────────────────────────────────────────
// xr_instance.cpp
void xrInitLoader(JNIEnv* env, jobject appContext);
void xrCreateInstanceAndProbe(JNIEnv* env);
// xr_session.cpp
void xrBindGraphicsGLES(JNIEnv* env);
void xrDumpRefreshRates(JNIEnv* env);
void xrRequestPreferredRefreshRate(JNIEnv* env);
void xrPollEvents(JNIEnv* env);
bool xrSessionRunning();
bool xrExitRequested();
XrSessionState xrSessionState();
// xr_swapchain.cpp
void xrCreateEyeSwapchains(JNIEnv* env, float renderScale);
void xrDestroyEyeSwapchains(JNIEnv* env);
// xr_passthrough.cpp
void xrSetupPassthrough(JNIEnv* env);
void xrDestroyPassthrough(JNIEnv* env);
// xr_input.cpp —— 契约 B 手柄输入 + P2 手部追踪(XR_EXT_hand_tracking)。
// 原则:input 子系统任何失败/异常只打 logcat 前缀([XR-INPUT] 手柄 / [XR-HAND]
// 手部)并降级停用,绝不抛出 Java 异常拖垮渲染主链路;两条路径互相独立——
// 手柄初始化失败手部照常,手部探测失败手柄照常。
// 注:OpenXR 没有"枚举全部 interaction profile"的 API(xrEnumerateInteractionProfiles
// 不存在,openxr.h 已核实 0 命中),探测方式 = 候选 profile 逐个建议绑定(每个
// 结果 loudly 落日志)+ xrGetCurrentInteractionProfile dump 每只手当前生效 profile。
// 手部追踪三级探测见 XrHandTrackingState 注释;关节数据布局契约见 kHandDataFloats。
void xrInputSetup(JNIEnv* env);                       // 动作集+候选 profile 绑定+attach+action space + 手部追踪探测
void xrInputPoll(JNIEnv* env, XrTime displayTime);    // 每帧轮询(帧循环挂点,xr_frame.cpp 调;含手部采样)
void xrInputSetDispatcher(JNIEnv* env, jobject d);    // Kotlin 分发器换手(可 null)
void xrInputDumpCurrentProfiles(JNIEnv* env);         // 当前生效 profile(手柄识别/profile 变更时)
void xrInputShutdown(JNIEnv* env);                    // teardown(先于 xrDestroySession;含手部 tracker)

// xr_frame.cpp —— S0.2 两段式帧握手(§3.2):begin 由 XR 线程执行到
// acquire+wait 图像为止,把位姿/FOV/图像索引交给主线程渲 Filament;end 在主
// 线程画完后由 XR 线程调用,release 图像并 xrEndFrame。
// begin 返回:0=帧就绪(outPoseFov/outImgIdx/outTimes 已填) 1=退出
//            2=未运行(IDLE) 3=运行中不可见(已交空层) -1=异常
int xrBeginXRFrame(JNIEnv* env, jfloatArray outPoseFov, jintArray outImgIdx,
                   jlongArray outTimes);
// end 返回:0=已提交 3=无活动帧(begin 未就绪/已结束) -1=异常
int xrEndXRFrame(JNIEnv* env, bool rendered);
