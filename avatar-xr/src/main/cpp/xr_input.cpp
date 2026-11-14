// xr_input.cpp —— 契约 B 手柄输入:动作集 "player" + 动作
//   primary(按钮 click,PTT 用)、trigger、grip、joystick(x/y)、
//   handPose(左右手 aim pose 空间,−Z=指向;指地走射线按此语义求交)。
// P2 手部追踪(XR_EXT_hand_tracking):双手 26 关节每帧采样投 Kotlin,
//   挥手判定(抬手+掌心摆动)在 Kotlin 状态机 XrHandWaveDetector(纯 JVM 可单测);
//   三级探测失败一律降级到手柄模式,日志前缀 [XR-HAND],绝不静默。
//
// 探测与绑定(docs/xr-openxr-feasibility.md §4.3 "xr_input.cpp:动作集(扳机、握把、
// A 键、摇杆、手柄位姿)"):
//   ⚠OpenXR 核心没有"枚举全部 interaction profile"的 API——ask 里写的
//   xrEnumerateInteractionProfiles 不存在(本模块链接的 openxr_loader_for_android
//   1.1.65 头文件 grep 0 命中,已核实)。等价探测法,两条腿:
//   ① 候选 profile 逐个 xrSuggestInteractionProfileBindings(runtime 不认识的
//      profile 会报 XR_ERROR_PATH_UNSUPPORTED,每个结果都 loudly 落 logcat,
//      不许静默):先保底 khr/simple_controller,再探测 PICO 自有
//      pico/neo3_controller,再探测兼容候选 oculus/touch_controller;
//   ② xrGetCurrentInteractionProfile(session, /user/hand/left|right) dump
//      runtime 实际生效的 profile(顶层路径),手柄识别/profile 变更时打日志
//      ——按钮实体最终以这个 dump 为准(契约 B 注释)。
//
// 分工:C++ 每帧轮询(xrSyncActions → xrGetActionState*、xrLocateHandJointsEXT)
// 只取**原始状态**,经 JNI 投给 Kotlin 侧 XrInputDispatcher——按下/松开事件沿、
// 事件分发、手势状态机、监听者异常隔离都在 Kotlin(纯 JVM,可单测)。
//
// 平台坑对齐(docs/xr-s0-jitter-debug-handoff.md §3):
//   - 降级:动作集/绑定/attach 任一失败 → LOGE 明确原因 + 停用手柄输入,会话/渲染
//     照常;手部追踪三级探测任一失败 → 停用手部,手柄照常(两条路径互相独立);
//   - 枚举类调用(xrPathToString 等)一律两段式,不赌 capacity;手部关节数组的
//     XR_HAND_JOINT_COUNT_EXT 是编译期常量,非 capacity 协商型,无此坑(见 xr_common.h);
//   - 回调都发生在 XR 线程的 JNI 调用栈内(线程已 attach,env 直接可用);
//     若未来从非 JNI 线程回调,须先 AttachCurrentThread(JavaVM 在 app().vm);
//   - 监听者异常双层兜底:Kotlin dispatcher 内 try-catch + C++ 每次调用后
//     ExceptionCheck/Clear,外加轮询整体 try-catch,任何异常不进渲染主链路。
#include "xr_common.h"

#include <algorithm>
#include <cctype>
#include <cstdio>

namespace {

// 布尔动作语义索引(与 Kotlin XrInputDispatcher 的 ACTION_* 常量一一对应)
constexpr int kActionPrimary = 0;
constexpr int kActionTrigger = 1;
constexpr int kActionGrip = 2;

constexpr XrTime kWarnThrottleNs = 5'000'000'000LL;  // 同类告警最多 5 s 一条

std::string pathToString(XrPath path) {
    if (path == XR_NULL_PATH) return "(null)";
    // 两段式(铁律):capacityInput=0 查长度,再取值
    uint32_t needed = 0;
    XrResult r = xrPathToString(app().instance, path, 0, &needed, nullptr);
    if (XR_FAILED(r) || needed == 0)
        return std::string("(pathToString 失败:") + xrResultName(r) + ")";
    std::vector<char> buf(needed);
    uint32_t written = 0;
    r = xrPathToString(app().instance, path, (uint32_t)buf.size(), &written, buf.data());
    if (XR_FAILED(r))
        return std::string("(pathToString 失败:") + xrResultName(r) + ")";
    return std::string(buf.data());
}

XrPath getPath(const char* s) {
    XrPath p = XR_NULL_PATH;
    XrResult r = xrStringToPath(app().instance, s, &p);
    if (XR_FAILED(r) || p == XR_NULL_PATH) {
        LOGE("[XR-INPUT] xrStringToPath(%s) 失败:%s", s, xrResultName(r));
        return XR_NULL_PATH;
    }
    return p;
}

void warnThrottled(XrTime now, const std::string& msg) {
    XrInputState& in = app().input;
    if (in.lastWarnTime != 0 && now - in.lastWarnTime < kWarnThrottleNs) return;
    in.lastWarnTime = now;
    LOGW("[XR-INPUT] %s", msg.c_str());
}

// 每次 JNI 回调后兜底:XrInputDispatcher 内部已 try-catch 监听者异常,这里
// 只兜分发器自身抛出的(如 onError lambda 异常),绝不带异常出轮询。
void checkPending(JNIEnv* env) {
    if (env->ExceptionCheck()) {
        LOGE("[XR-INPUT] 分发回调抛出异常(已清除,渲染主链路不受影响)");
        env->ExceptionClear();
    }
}

// 每次 JNI 回调后兜底(手部通道):同 checkPending,日志区分来源
void checkPendingHand(JNIEnv* env) {
    if (env->ExceptionCheck()) {
        LOGE("[XR-HAND] 分发回调抛出异常(已清除,渲染主链路不受影响)");
        env->ExceptionClear();
    }
}

// ── 分发器引用换手(原子指针 + 退役延迟回收)────────────────────────────────
XrInputDispatcherRef* createDispatcherRef(JNIEnv* env, jobject d) {
    auto* ref = new XrInputDispatcherRef();
    ref->obj = env->NewGlobalRef(d);
    jclass cls = env->GetObjectClass(d);
    ref->mDispatchButton = env->GetMethodID(cls, "dispatchButton", "(IIZZ)V");
    ref->mDispatchJoystick = env->GetMethodID(cls, "dispatchJoystick", "(IZFF)V");
    ref->mDispatchPose = env->GetMethodID(cls, "dispatchPose", "(IZFFFFFFF)V");
    // P2 手部通道:缺方法只停手部追踪,不影响手柄(与旧分发器向后兼容)。
    // ⚠ 描述符必须与 Kotlin 实际签名逐字一致:dispatchHandJoints(Int, Boolean,
    //   Boolean, Int, FloatArray) = (IZZI[F)V——此前写成 (IIZZI[F)V 多一个 I,
    //   GetMethodID 恒失败,手部通道整段哑火(2026-11-13 真机定位)。
    ref->mDispatchHandJoints = env->GetMethodID(cls, "dispatchHandJoints", "(IZZI[F)V");
    env->DeleteLocalRef(cls);
    if (ref->mDispatchHandJoints == nullptr) {
        LOGW("[XR-HAND] XrInputDispatcher 缺少 dispatchHandJoints 方法 → "
             "手部追踪事件通道停用(手柄路径照常)");
        env->ExceptionClear();
    }
    if (ref->mDispatchButton == nullptr || ref->mDispatchJoystick == nullptr ||
        ref->mDispatchPose == nullptr) {
        LOGE("[XR-INPUT] XrInputDispatcher 缺少 dispatchButton/dispatchJoystick/"
             "dispatchPose 方法 → 输入停用(渲染不受影响)");
        env->ExceptionClear();
        env->DeleteGlobalRef(ref->obj);
        delete ref;
        return nullptr;
    }
    return ref;
}

void swapDispatcher(JNIEnv* env, XrInputDispatcherRef* next) {
    XrInputState& in = app().input;
    XrInputDispatcherRef* old = in.dispatcher.exchange(next, std::memory_order_acq_rel);
    if (old != nullptr) {
        std::lock_guard<std::mutex> lk(in.retiredMutex);
        in.retired.push_back(old);
    }
    (void)env;
}

// 退役引用只在 XR 线程(轮询开头/teardown)回收:一帧内不会有回调仍持有旧引用
void drainRetired(JNIEnv* env) {
    XrInputState& in = app().input;
    std::vector<XrInputDispatcherRef*> batch;
    {
        std::lock_guard<std::mutex> lk(in.retiredMutex);
        batch.swap(in.retired);
    }
    for (auto* r : batch) {
        if (r->obj != nullptr) env->DeleteGlobalRef(r->obj);
        delete r;
    }
}

// ── 绑定建议 ───────────────────────────────────────────────────────────────────
struct BindEntry {
    XrAction action;
    const char* inputPath;
};

// 成功返回 1,失败返回 0(每条结果都落日志,不许静默)
int suggestSingleProfile(const char* profilePathStr, const char* tag,
                         const std::vector<BindEntry>& entries) {
    XrPath profile = getPath(profilePathStr);
    if (profile == XR_NULL_PATH) {
        LOGW("[XR-INPUT] 绑定建议 %s(%s):profile 路径创建失败,跳过", tag, profilePathStr);
        return 0;
    }
    std::vector<XrActionSuggestedBinding> sb;
    sb.reserve(entries.size());
    bool pathOk = true;
    for (const auto& e : entries) {
        XrPath p = getPath(e.inputPath);
        if (p == XR_NULL_PATH) {
            pathOk = false;
            break;
        }
        sb.push_back({e.action, p});
    }
    if (!pathOk) {
        LOGW("[XR-INPUT] 绑定建议 %s(%s):某条 input 路径不存在,整组跳过", tag, profilePathStr);
        return 0;
    }
    XrInteractionProfileSuggestedBinding sugg{XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING};
    sugg.interactionProfile = profile;
    sugg.countSuggestedBindings = (uint32_t)sb.size();
    sugg.suggestedBindings = sb.data();
    XrResult r = xrSuggestInteractionProfileBindings(app().instance, &sugg);
    if (XR_FAILED(r)) {
        LOGW("[XR-INPUT] 绑定建议 %s(%s):失败 %s(%u 条整组被拒——runtime 不认识该 profile 或某路径不存在)",
             tag, profilePathStr, xrResultName(r), (unsigned)sb.size());
        return 0;
    }
    LOGI("[XR-INPUT] 绑定建议 %s(%s):OK(%u 条)", tag, profilePathStr, (unsigned)sb.size());
    return 1;
}

// 逐个候选 profile 建议绑定,返回成功挂上的 profile 数
int suggestBindings() {
    XrInputState& in = app().input;
    int bound = 0;

    // ── ① 保底:KHR simple_controller(spec 保证所有 runtime 都要认)。
    //    该 profile 只有 select/squeeze/menu/aim pose,没有 thumbstick,
    //    joystick 在它下面不绑定(PICO profile 命中后摇杆才可用)。
    std::vector<BindEntry> simple = {
            {in.triggerAction, "/user/hand/left/input/select/click"},
            {in.triggerAction, "/user/hand/right/input/select/click"},
            {in.gripAction, "/user/hand/left/input/squeeze/click"},
            {in.gripAction, "/user/hand/right/input/squeeze/click"},
            {in.primaryAction, "/user/hand/left/input/menu/click"},
            {in.primaryAction, "/user/hand/right/input/menu/click"},
            {in.poseAction, "/user/hand/left/input/aim/pose"},
            {in.poseAction, "/user/hand/right/input/aim/pose"},
    };
    bound += suggestSingleProfile("/interaction_profiles/khr/simple_controller",
                                  "KHR simple(保底)", simple);
    LOGI("[XR-INPUT] khr/simple_controller 无 thumbstick:joystick 在该 profile 下不绑定(PICO profile 命中后生效)");

    // ── ② 探测 PICO 自有 profile(契约:primary 优先右手 A/B 类,次选 X/Y)。
    //    PICO OpenXR 文档已知名 = pico/neo3_controller(Pico 4 手柄同用)。
    //    ⚠⚠ 同一 profile 多次 xrSuggestInteractionProfileBindings 是「整组替换」
    //    语义,不是按 (action,路径) 对合并!批次二曾把 B/Y 追加(2 条)与 value
    //    备用(4 条)各自独立 suggest,每次都把上一组整组换掉——最终生效的只剩
    //    最后一次的小集合,活/死动作逐会话轮换(primary 活=其余死 ↔ value 活=
    //    其余死),2026-11-14 isActive 仪表+三会话历史对拍实锤。因此 neo3 必须
    //    单次 suggest 装下全部动作(B/Y 与 value 的路径此前各自 OK 被接受过,
    //    合并 18 条的逐条路径均为 runtime 已认)。
    std::vector<BindEntry> picoFull = {
            {in.primaryAction, "/user/hand/right/input/a/click"},   // 右手 A = primary(PTT)
            {in.primaryAction, "/user/hand/right/input/b/click"},   // 右手 B(同效)
            {in.primaryAction, "/user/hand/left/input/x/click"},    // 左手 X(同效)
            {in.primaryAction, "/user/hand/left/input/y/click"},    // 左手 Y(同效)
            {in.triggerAction, "/user/hand/left/input/trigger/click"},
            {in.triggerAction, "/user/hand/right/input/trigger/click"},
            {in.gripAction, "/user/hand/left/input/squeeze/click"},
            {in.gripAction, "/user/hand/right/input/squeeze/click"},
            {in.joystickAction, "/user/hand/left/input/thumbstick/x"},
            {in.joystickAction, "/user/hand/left/input/thumbstick/y"},
            {in.joystickAction, "/user/hand/right/input/thumbstick/x"},
            {in.joystickAction, "/user/hand/right/input/thumbstick/y"},
            {in.joystickXAction, "/user/hand/left/input/thumbstick/x"},   // 标量备用:
            {in.joystickXAction, "/user/hand/right/input/thumbstick/x"},  // Vector2f 死
            {in.joystickYAction, "/user/hand/left/input/thumbstick/y"},   // 时按轴分量
            {in.joystickYAction, "/user/hand/right/input/thumbstick/y"},  // 折算(轴版 value)
            {in.poseAction, "/user/hand/left/input/aim/pose"},
            {in.poseAction, "/user/hand/right/input/aim/pose"},
            {in.triggerValueAction, "/user/hand/left/input/trigger/value"},  // value 备用:
            {in.triggerValueAction, "/user/hand/right/input/trigger/value"}, // 模拟量>0.5
            {in.gripValueAction, "/user/hand/left/input/squeeze/value"},     // 折算按下,
            {in.gripValueAction, "/user/hand/right/input/squeeze/value"},    // 与 click 取或
            {in.stickClickAction, "/user/hand/left/input/thumbstick/click"},  // 摇杆 click
            {in.stickClickAction, "/user/hand/right/input/thumbstick/click"}, // 占位(第七轮探针证实需要)
    };
    std::vector<BindEntry> picoConservative = {
            {in.primaryAction, "/user/hand/left/input/menu/click"},
            {in.primaryAction, "/user/hand/right/input/menu/click"},
            {in.triggerAction, "/user/hand/left/input/select/click"},
            {in.triggerAction, "/user/hand/right/input/select/click"},
            {in.gripAction, "/user/hand/left/input/squeeze/click"},
            {in.gripAction, "/user/hand/right/input/squeeze/click"},
            {in.poseAction, "/user/hand/left/input/aim/pose"},
            {in.poseAction, "/user/hand/right/input/aim/pose"},
    };
    // 中量档 = 保守 + 摇杆 + 摇杆 click 占位(2026-11-14 joy=0 排查):全量被拒
    // 时摇杆不必陪葬
    std::vector<BindEntry> picoMid = {
            {in.primaryAction, "/user/hand/left/input/menu/click"},
            {in.primaryAction, "/user/hand/right/input/menu/click"},
            {in.triggerAction, "/user/hand/left/input/select/click"},
            {in.triggerAction, "/user/hand/right/input/select/click"},
            {in.gripAction, "/user/hand/left/input/squeeze/click"},
            {in.gripAction, "/user/hand/right/input/squeeze/click"},
            {in.joystickAction, "/user/hand/left/input/thumbstick/x"},
            {in.joystickAction, "/user/hand/left/input/thumbstick/y"},
            {in.joystickAction, "/user/hand/right/input/thumbstick/x"},
            {in.joystickAction, "/user/hand/right/input/thumbstick/y"},
            {in.stickClickAction, "/user/hand/left/input/thumbstick/click"},
            {in.stickClickAction, "/user/hand/right/input/thumbstick/click"},
            {in.poseAction, "/user/hand/left/input/aim/pose"},
            {in.poseAction, "/user/hand/right/input/aim/pose"},
    };
    const char* picoProfile = "/interaction_profiles/pico/neo3_controller";
    if (suggestSingleProfile(picoProfile, "PICO 全量(单次合并 24 条)", picoFull) == 1) {
        bound++;
        in.bindingMode = "pico-full(24条含摇杆)";
        LOGI("[XR-INPUT] PICO 全量单次合并就位:A/B/X/Y+trigger/squeeze click+value+摇杆+aim pose");
    } else if (suggestSingleProfile(picoProfile, "PICO 中量(保守+摇杆)", picoMid) == 1) {
        // 中量档(2026-11-14 joy=0 排查引入):全量里 value/AB 等任一路径被当前
        // OS 拒会整组连带摇杆一起没——先保住摇杆,牺牲 value 备用与 AB 直绑
        bound++;
        in.bindingMode = "pico-mid(保守+摇杆)";
        LOGW("[XR-INPUT] PICO 全量被拒,中量档(保守+摇杆)就位:joystick 可用,"
             "primary=menu、trigger=select(value 备用不可用)");
    } else if (suggestSingleProfile(picoProfile, "PICO 保守(KHR 风格)", picoConservative) == 1) {
        bound++;
        in.bindingMode = "pico-conservative(无摇杆)";
        LOGW("[XR-INPUT] PICO profile 只吃保守集:joystick/A/B/value 不可用,primary=menu、trigger=select");
    } else {
        in.bindingMode = "pico-rejected";
        LOGW("[XR-INPUT] PICO 自有 profile(%s)三套绑定全被拒", picoProfile);
    }

    // ── ③ 兼容候选:oculus/touch_controller(部分 PICO OS 版本认它)。
    //    同样全量→保守两级;失败只降级。
    std::vector<BindEntry> touchFull = {
            {in.primaryAction, "/user/hand/right/input/a/click"},
            {in.primaryAction, "/user/hand/left/input/x/click"},
            {in.triggerAction, "/user/hand/left/input/trigger/click"},
            {in.triggerAction, "/user/hand/right/input/trigger/click"},
            {in.gripAction, "/user/hand/left/input/squeeze/click"},
            {in.gripAction, "/user/hand/right/input/squeeze/click"},
            {in.joystickAction, "/user/hand/left/input/thumbstick/x"},
            {in.joystickAction, "/user/hand/left/input/thumbstick/y"},
            {in.joystickAction, "/user/hand/right/input/thumbstick/x"},
            {in.joystickAction, "/user/hand/right/input/thumbstick/y"},
            {in.poseAction, "/user/hand/left/input/aim/pose"},
            {in.poseAction, "/user/hand/right/input/aim/pose"},
    };
    int touchBound = suggestSingleProfile("/interaction_profiles/oculus/touch_controller",
                                          "Touch 兼容候选", touchFull);
    bound += touchBound;
    // PICO 三档全败时的兜底归属(touch 成功=touch-full;否则仅 simple 保底)
    if (in.bindingMode == "unknown") {
        in.bindingMode = (touchBound == 1) ? "touch-full" : "simple-only";
    }

    if (bound == 0) {
        LOGE("[XR-INPUT] 所有候选 profile 绑定建议全部失败:输入不会产生任何事件"
             "(会话/渲染照常跑)。逐条失败原因见上方 [XR-INPUT] 绑定建议行");
    }
    return bound;
}

// 当前生效 profile dump(顶层路径 /user/hand/* → runtime 实际使用的 profile)。
// OpenXR 没有"枚举全部 profile"的 API,这是 runtime 给出的权威答案:按钮实体
// 最终以它为准(契约 B 注释)。非枚举调用,无两段式问题。
void dumpCurrentProfiles(JNIEnv* env) {
    XrInputState& in = app().input;
    for (int hand = 0; hand < 2; ++hand) {
        XrInteractionProfileState st{XR_TYPE_INTERACTION_PROFILE_STATE};
        XrResult r = xrGetCurrentInteractionProfile(app().session, in.handPath[hand], &st);
        if (XR_FAILED(r)) {
            LOGW("[XR-INPUT] xrGetCurrentInteractionProfile(%s) 失败:%s",
                 hand == 0 ? "left" : "right", xrResultName(r));
            continue;
        }
        LOGI("[XR-INPUT] 当前交互 profile [%s]: %s", hand == 0 ? "/user/hand/left" : "/user/hand/right",
             pathToString(st.interactionProfile).c_str());
    }
    // 绑定模式随 dump 再打一条(建议行在实例创建期,长会话可能已轮转出去)
    LOGI("[XR-INPUT] 绑定模式: %s(joystick 是否可用以此为准)", in.bindingMode.c_str());
    in.currentProfileDumped = true;
    (void)env;
}

// profile 变更监控(诊断仪表,2026-11-13 手柄输入失效排查引入):PICO 在
// 手柄/手部模式间互切会静默换 interaction profile,动作 isActive 随之整体
// 翻转——每 90 帧比对一次,只在与上次记录不同(含首次)时打一条日志。
void watchProfileChanges(JNIEnv* env) {
    XrInputState& in = app().input;
    if ((++in.profileWatchSeq % 90) != 0) return;
    for (int hand = 0; hand < 2; ++hand) {
        XrInteractionProfileState st{XR_TYPE_INTERACTION_PROFILE_STATE};
        XrResult r = xrGetCurrentInteractionProfile(app().session, in.handPath[hand], &st);
        if (XR_FAILED(r)) continue;
        if (st.interactionProfile == in.lastWatchedProfile[hand]) continue;
        LOGI("[XR-INPUT] profile 变更 [%s]: %s → %s",
             hand == 0 ? "left" : "right",
             in.lastWatchedProfile[hand] == XR_NULL_PATH ? "(首次)" : pathToString(in.lastWatchedProfile[hand]).c_str(),
             pathToString(st.interactionProfile).c_str());
        in.lastWatchedProfile[hand] = st.interactionProfile;
    }
    (void)env;
}

// ── P2 手部追踪(XR_EXT_hand_tracking)─────────────────────────────────────────
// 探测三级全过才 enabled(见 xr_common.h XrHandTrackingState 注释);任何一级
// 失败只降级停用手部,手柄路径(上面契约 B 全部逻辑)照常,绝不静默假成功。

bool extensionsContain(const std::vector<std::string>& list, const char* name) {
    return std::find(list.begin(), list.end(), std::string(name)) != list.end();
}

// 三级探测 + 双手 tracker 创建 + 复用缓冲就位
void xrHandSetup(JNIEnv* env) {
    XrInputState& in = app().input;
    XrHandTrackingState& ht = in.handTracking;
    try {
        if (ht.setupAttempted) return;
        ht.setupAttempted = true;

        // ① 实例扩展:runtime「可用」(availableExtensions)≠「已启用」
        //    (enabledExtensions 由 xrCreateInstance 的 wanted 清单决定)。
        //    未启用=该实例上调 xrCreateHandTrackerEXT 必拿 FUNCTION_UNSUPPORTED,
        //    如实说明原因,降级手柄模式——绝不静默。
        const char* kExtName = XR_EXT_HAND_TRACKING_EXTENSION_NAME;
        if (!extensionsContain(app().enabledExtensions, kExtName)) {
            if (extensionsContain(app().availableExtensions, kExtName)) {
                LOGW("[XR-HAND] XR_EXT_hand_tracking runtime 可用但实例创建未请求"
                     "(xr_instance.cpp wanted 清单未含,属集成缺口)→ 手部追踪停用,"
                     "手柄模式照常");
            } else {
                LOGW("[XR-HAND] runtime 不提供 XR_EXT_hand_tracking → 手部追踪停用,"
                     "手柄模式照常");
            }
            return;
        }

        // ② 系统能力(xrGetSystemProperties 挂扩展结构体查询,只读、可重复调)
        XrSystemHandTrackingPropertiesEXT htp{XR_TYPE_SYSTEM_HAND_TRACKING_PROPERTIES_EXT};
        XrSystemProperties props{XR_TYPE_SYSTEM_PROPERTIES};
        props.next = &htp;
        XrResult r = xrGetSystemProperties(app().instance, app().systemId, &props);
        if (XR_FAILED(r)) {
            LOGW("[XR-HAND] xrGetSystemProperties(挂 HandTrackingProperties)失败:%s → "
                 "手部追踪停用,手柄模式照常", xrResultName(r));
            return;
        }
        ht.systemSupports = htp.supportsHandTracking != XR_FALSE;
        if (!ht.systemSupports) {
            LOGW("[XR-HAND] 系统属性 supportsHandTracking=false → 手部追踪停用,手柄模式照常");
            return;
        }

        // ③ 扩展函数指针(xrGetInstanceProcAddr;扩展未启用时拿不到)
        PFN_xrVoidFunction p = nullptr;
        struct FnDef { const char* name; PFN_xrVoidFunction* out; };
        FnDef fns[3] = {
                {"xrCreateHandTrackerEXT", reinterpret_cast<PFN_xrVoidFunction*>(&ht.pfnCreateTracker)},
                {"xrDestroyHandTrackerEXT", reinterpret_cast<PFN_xrVoidFunction*>(&ht.pfnDestroyTracker)},
                {"xrLocateHandJointsEXT", reinterpret_cast<PFN_xrVoidFunction*>(&ht.pfnLocateJoints)},
        };
        for (const auto& f : fns) {
            if (XR_FAILED(xrGetInstanceProcAddr(app().instance, f.name, &p)) || p == nullptr) {
                LOGW("[XR-HAND] xrGetInstanceProcAddr(%s) 失败 → 手部追踪停用,手柄模式照常", f.name);
                return;
            }
            *f.out = p;
            p = nullptr;
        }

        // 双手 tracker(XR_HAND_JOINT_SET_DEFAULT_EXT=26 关节)
        for (int h = 0; h < 2; ++h) {
            XrHandTrackerCreateInfoEXT ci{XR_TYPE_HAND_TRACKER_CREATE_INFO_EXT};
            ci.hand = (h == 0) ? XR_HAND_LEFT_EXT : XR_HAND_RIGHT_EXT;
            ci.handJointSet = XR_HAND_JOINT_SET_DEFAULT_EXT;
            XrResult cr = ht.pfnCreateTracker(app().session, &ci, &ht.tracker[h]);
            if (XR_FAILED(cr)) {
                LOGW("[XR-HAND] xrCreateHandTrackerEXT(%s) 失败:%s → 手部追踪停用,手柄模式照常",
                     h == 0 ? "left" : "right", xrResultName(cr));
                return;
            }
        }

        // 复用缓冲:26 关节本体制 + Java 堆投递数组(GlobalRef,teardown 回收)
        for (int h = 0; h < 2; ++h) {
            ht.joints[h].assign(XR_HAND_JOINT_COUNT_EXT, XrHandJointLocationEXT{});
            jfloatArray arr = env->NewFloatArray((jsize)kHandDataFloats);
            if (arr == nullptr) {
                LOGW("[XR-HAND] NewFloatArray(%zu) 失败 → 手部追踪停用,手柄模式照常",
                     kHandDataFloats);
                env->ExceptionClear();
                return;
            }
            ht.jointDataJava[h] = static_cast<jfloatArray>(env->NewGlobalRef(arr));
            env->DeleteLocalRef(arr);
        }

        ht.enabled = true;
        LOGI("[XR-HAND] 手部追踪就绪:双手 tracker OK,关节数=%u,基准空间=%s(米制,"
             "与手柄 aim pose 同源),挥手判定(抬手+掌心摆动+防抖)在 Kotlin 状态机",
             (unsigned)XR_HAND_JOINT_COUNT_EXT, app().worldSpaceName);
    } catch (...) {
        LOGE("[XR-HAND] 手部初始化异常 → 手部追踪停用(手柄/渲染不受影响)");
        if (env->ExceptionCheck()) env->ExceptionClear();
        ht.enabled = false;
    }
}

// 每帧双手采样:头部参照(VIEW 空间原点)+ 26 关节 × [pos3+quat4+radius1]
// 打包投 Kotlin。定位失败/未跟踪照投(tracking=false)= Kotlin 状态机的
// 「手丢失」清窗信号(与手柄 isActive=false 清理卡住按下同款纪律);
// 每帧失败只告警一次/手,轮询异常整体吞掉,绝不进渲染主链路。
void xrHandPoll(JNIEnv* env, XrTime displayTime) {
    XrHandTrackingState& ht = app().input.handTracking;
    if (!ht.enabled) return;
    XrInputDispatcherRef* d = app().input.dispatcher.load(std::memory_order_acquire);
    if (d == nullptr || d->mDispatchHandJoints == nullptr) return;
    try {
        // 头部参照:抬手判定用「腕高 − 头高」,VIEW 空间原点=头,定位到
        // worldSpace(与 views/手柄位姿同一预测显示时刻,STAGE/LOCAL 米制)
        bool headValid = false;
        float head[3] = {0.0f, 0.0f, 0.0f};
        if (app().viewSpace != XR_NULL_HANDLE && app().worldSpace != XR_NULL_HANDLE) {
            XrSpaceLocation hl{XR_TYPE_SPACE_LOCATION};
            XrResult hr = xrLocateSpace(app().viewSpace, app().worldSpace, displayTime, &hl);
            constexpr XrSpaceLocationFlags kValid =
                    XR_SPACE_LOCATION_POSITION_VALID_BIT | XR_SPACE_LOCATION_ORIENTATION_VALID_BIT;
            if (XR_SUCCEEDED(hr) && (hl.locationFlags & kValid) == kValid) {
                headValid = true;
                head[0] = hl.pose.position.x;
                head[1] = hl.pose.position.y;
                head[2] = hl.pose.position.z;
            }
        }

        for (int h = 0; h < 2; ++h) {
            if (ht.tracker[h] == XR_NULL_HANDLE) continue;
            XrHandJointsLocateInfoEXT li{XR_TYPE_HAND_JOINTS_LOCATE_INFO_EXT};
            li.baseSpace = app().worldSpace;
            li.time = displayTime;
            XrHandJointLocationsEXT locs{XR_TYPE_HAND_JOINT_LOCATIONS_EXT};
            locs.isActive = XR_FALSE;
            locs.jointCount = XR_HAND_JOINT_COUNT_EXT;
            locs.jointLocations = ht.joints[h].data();
            XrResult r = ht.pfnLocateJoints(ht.tracker[h], &li, &locs);
            const bool ok = XR_SUCCEEDED(r) && locs.isActive != XR_FALSE;
            if (XR_FAILED(r) && !ht.locateWarned[h]) {
                ht.locateWarned[h] = true;
                LOGW("[XR-HAND] xrLocateHandJointsEXT(%s) 失败:%s(每手只告警一次,"
                     "降级为该手丢失,Kotlin 状态机清窗)", h == 0 ? "left" : "right",
                     xrResultName(r));
            }
            // 关节有效位:bit j = 腕/掌等第 j 关节位置+朝向均 VALID(Kotlin 状态机
            // 只读 PALM/WRIST 两位,其余仍全量投递供后续手势扩充)
            uint32_t jointFlags = 0;
            if (ok) {
                constexpr XrSpaceLocationFlags kJointValid =
                        XR_SPACE_LOCATION_POSITION_VALID_BIT | XR_SPACE_LOCATION_ORIENTATION_VALID_BIT;
                for (uint32_t j = 0; j < XR_HAND_JOINT_COUNT_EXT; ++j) {
                    if ((ht.joints[h][j].locationFlags & kJointValid) == kJointValid)
                        jointFlags |= (1u << j);
                }
            }
            // 填复用缓冲:头部 xyz + 每关节 [px,py,pz,qx,qy,qz,qw,radius]
            float* buf = ht.jointData[h];
            buf[0] = head[0]; buf[1] = head[1]; buf[2] = head[2];
            for (uint32_t j = 0; j < XR_HAND_JOINT_COUNT_EXT; ++j) {
                const XrHandJointLocationEXT& lj = ht.joints[h][j];
                float* o = buf + kHandHeadFloats + j * kHandJointFloats;
                o[0] = lj.pose.position.x; o[1] = lj.pose.position.y; o[2] = lj.pose.position.z;
                o[3] = lj.pose.orientation.x; o[4] = lj.pose.orientation.y;
                o[5] = lj.pose.orientation.z; o[6] = lj.pose.orientation.w;
                o[7] = lj.radius;
            }
            if (ok) {
                ht.framesLocated[h]++;
                if (ht.framesLocated[h] == 1) {  // 首帧 dump:关节坐标量纲一眼核对(S0 能力 dump 风格)
                    const float* w = buf + kHandHeadFloats + XR_HAND_JOINT_WRIST_EXT * kHandJointFloats;
                    const float* pm = buf + kHandHeadFloats + XR_HAND_JOINT_PALM_EXT * kHandJointFloats;
                    LOGI("[XR-HAND] %s 首帧关节样本:head=(%.2f,%.2f,%.2f) wrist=(%.2f,%.2f,%.2f) "
                         "palm=(%.2f,%.2f,%.2f) jointFlags=0x%x",
                         h == 0 ? "left" : "right",
                         head[0], head[1], head[2], w[0], w[1], w[2], pm[0], pm[1], pm[2],
                         (unsigned)jointFlags);
                }
            }
            jfloatArray arr = ht.jointDataJava[h];
            if (arr == nullptr) continue;
            env->SetFloatArrayRegion(arr, 0, (jsize)kHandDataFloats, buf);
            env->CallVoidMethod(d->obj, d->mDispatchHandJoints,
                                (jint)h,
                                (jboolean)(ok ? JNI_TRUE : JNI_FALSE),
                                (jboolean)(headValid ? JNI_TRUE : JNI_FALSE),
                                (jint)jointFlags, arr);
            checkPendingHand(env);
        }
    } catch (...) {
        LOGE("[XR-HAND] 手部轮询异常(已吞掉,渲染主链路不受影响)");
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
}

// teardown:tracker 先于 xrDestroySession 销毁 + GlobalRef 回收(不依赖 enabled
// ——setup 中途失败留下的半成品也清干净)
void xrHandShutdown(JNIEnv* env) {
    XrHandTrackingState& ht = app().input.handTracking;
    try {
        for (int h = 0; h < 2; ++h) {
            if (ht.tracker[h] != XR_NULL_HANDLE && ht.pfnDestroyTracker != nullptr) {
                ht.pfnDestroyTracker(ht.tracker[h]);
                ht.tracker[h] = XR_NULL_HANDLE;
            }
        }
        for (int h = 0; h < 2; ++h) {
            if (ht.jointDataJava[h] != nullptr) {
                env->DeleteGlobalRef(ht.jointDataJava[h]);
                ht.jointDataJava[h] = nullptr;
            }
        }
        for (int h = 0; h < 2; ++h) {
            ht.joints[h].clear();
            ht.framesLocated[h] = 0;
            ht.locateWarned[h] = false;
        }
        ht.pfnCreateTracker = nullptr;
        ht.pfnDestroyTracker = nullptr;
        ht.pfnLocateJoints = nullptr;
        ht.enabled = false;
        ht.setupAttempted = false;
        ht.systemSupports = false;
        LOGI("[XR-HAND] 手部追踪资源已销毁(hand trackers + 投递数组)");
    } catch (...) {
        LOGE("[XR-HAND] 手部 shutdown 异常(已吞)");
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
}

}  // namespace

// ── 初始化:nativeCreate 里 session 建好之后调用。任何失败只降级。────────────
// 手柄(契约 B)与手部追踪(P2)两条路径互相独立:任一失败只停自己,
// 另一条照常——「手部追踪探测失败必须降级到现状(手柄模式照常)」。
void setupControllerInput(JNIEnv* env);  // 契约 B 手柄初始化(下方定义,主体原样搬移)
void xrInputSetup(JNIEnv* env) {
    setupControllerInput(env);
    xrHandSetup(env);
}

// 契约 B 手柄初始化(原 xrInputSetup 主体原样搬移,失败语义/日志逐字不变)
void setupControllerInput(JNIEnv* env) {
    XrInputState& in = app().input;
    try {
        if (in.setupAttempted) return;
        in.setupAttempted = true;
        LOGI("[XR-INPUT] === 输入初始化(动作集 player) ===");

        // 1. 动作集
        XrActionSetCreateInfo asi{XR_TYPE_ACTION_SET_CREATE_INFO};
        snprintf(asi.actionSetName, XR_MAX_ACTION_SET_NAME_SIZE, "player");
        snprintf(asi.localizedActionSetName, XR_MAX_LOCALIZED_ACTION_SET_NAME_SIZE, "Player");
        asi.priority = 0;
        XrResult r = xrCreateActionSet(app().instance, &asi, &in.actionSet);
        if (XR_FAILED(r)) {
            LOGE("[XR-INPUT] xrCreateActionSet(player) 失败:%s → 输入停用(会话/渲染照常)",
                 xrResultName(r));
            return;
        }

        in.handPath[0] = getPath("/user/hand/left");
        in.handPath[1] = getPath("/user/hand/right");
        if (in.handPath[0] == XR_NULL_PATH || in.handPath[1] == XR_NULL_PATH) {
            LOGE("[XR-INPUT] 左右手顶层路径创建失败 → 输入停用(会话/渲染照常)");
            return;
        }

        // 2. 动作(全部挂双手 subaction;布尔 primary/trigger/grip、向量 joystick、
        //    位姿 handPose= aim pose 空间,−Z=指向——射线求交/指地走语义)
        struct ActionDef {
            XrActionType type;
            const char* name;
            const char* localized;
            XrAction* out;
        };
        const ActionDef defs[] = {
                {XR_ACTION_TYPE_BOOLEAN_INPUT, "primary", "Primary", &in.primaryAction},
                {XR_ACTION_TYPE_BOOLEAN_INPUT, "trigger", "Trigger", &in.triggerAction},
                {XR_ACTION_TYPE_BOOLEAN_INPUT, "grip", "Grip", &in.gripAction},
                {XR_ACTION_TYPE_VECTOR2F_INPUT, "joystick", "Joystick", &in.joystickAction},
                {XR_ACTION_TYPE_FLOAT_INPUT, "joystick_x", "Joystick X", &in.joystickXAction},
                {XR_ACTION_TYPE_FLOAT_INPUT, "joystick_y", "Joystick Y", &in.joystickYAction},
                {XR_ACTION_TYPE_POSE_INPUT, "hand_pose", "Hand Pose", &in.poseAction},
                {XR_ACTION_TYPE_FLOAT_INPUT, "trigger_value", "Trigger Value", &in.triggerValueAction},
                {XR_ACTION_TYPE_FLOAT_INPUT, "grip_value", "Grip Value", &in.gripValueAction},
                {XR_ACTION_TYPE_BOOLEAN_INPUT, "stick_click", "Stick Click", &in.stickClickAction},
        };
        for (const auto& def : defs) {
            XrActionCreateInfo ci{XR_TYPE_ACTION_CREATE_INFO};
            snprintf(ci.actionName, XR_MAX_ACTION_NAME_SIZE, "%s", def.name);
            snprintf(ci.localizedActionName, XR_MAX_LOCALIZED_ACTION_NAME_SIZE, "%s", def.localized);
            ci.actionType = def.type;
            ci.countSubactionPaths = 2;
            ci.subactionPaths = in.handPath;
            r = xrCreateAction(in.actionSet, &ci, def.out);
            if (XR_FAILED(r)) {
                LOGE("[XR-INPUT] xrCreateAction(%s) 失败:%s → 输入停用(会话/渲染照常)",
                     def.name, xrResultName(r));
                return;
            }
        }
        LOGI("[XR-INPUT] 动作集 player 创建 OK(7 动作 × 左右手;2 个为 value 备用)");

        // 3. 绑定建议(保底 + PICO 探测 + 兼容候选,每个结果落日志)
        const int bound = suggestBindings();

        // 4. attach 到会话
        XrSessionActionSetsAttachInfo ati{XR_TYPE_SESSION_ACTION_SETS_ATTACH_INFO};
        ati.countActionSets = 1;
        ati.actionSets = &in.actionSet;
        r = xrAttachSessionActionSets(app().session, &ati);
        if (XR_FAILED(r)) {
            LOGE("[XR-INPUT] xrAttachSessionActionSets 失败:%s → 输入停用(会话/渲染照常)",
                 xrResultName(r));
            return;
        }

        // 5. pose 的 action space(aim pose 空间,identity;每帧与 views 同一
        //    predictedDisplayTime 用 xrLocateSpace 定位,STAGE 米制直出)
        for (int hand = 0; hand < 2; ++hand) {
            XrActionSpaceCreateInfo psi{XR_TYPE_ACTION_SPACE_CREATE_INFO};
            psi.action = in.poseAction;
            psi.subactionPath = in.handPath[hand];
            psi.poseInActionSpace = {{0, 0, 0, 1}, {0, 0, 0}};
            r = xrCreateActionSpace(app().session, &psi, &in.poseSpace[hand]);
            if (XR_FAILED(r)) {
                LOGE("[XR-INPUT] xrCreateActionSpace(%s) 失败:%s(该手无位姿,按钮继续)",
                     hand == 0 ? "left" : "right", xrResultName(r));
                in.poseSpace[hand] = XR_NULL_HANDLE;
            }
        }

        in.enabled = true;
        LOGI("[XR-INPUT] 输入初始化完成:enabled=true,绑定成功的 profile 数=%d,"
             "位姿空间=%s,位姿所在参考空间=worldSpace(%s,米制)",
             bound,
             (in.poseSpace[0] != XR_NULL_HANDLE && in.poseSpace[1] != XR_NULL_HANDLE)
                     ? "左右均就绪" : "部分缺失",
             app().worldSpaceName);
    } catch (...) {
        LOGE("[XR-INPUT] 初始化异常 → 输入停用(会话/渲染照常)");
        if (env->ExceptionCheck()) env->ExceptionClear();
        in.enabled = false;
    }
}

// ── 每帧轮询(帧循环挂点,xrBeginXRFrame 调,与 views 同一 predictedDisplayTime)
void xrInputPoll(JNIEnv* env, XrTime displayTime) {
    XrInputState& in = app().input;
    try {
        drainRetired(env);
        // 手部采样(P2 挥手)放在手柄 early-return 之前:两条路径互相独立,
        // 手柄初始化失败/停用(early return)不影响手部照常采样;反之亦然。
        // xrHandPoll 内部 enabled=false 时一查即回,手部停用零开销。
        xrHandPoll(env, displayTime);
        XrInputDispatcherRef* d = in.dispatcher.load(std::memory_order_acquire);
        if (!in.enabled || d == nullptr) return;

        // 手柄识别后 dump 一次当前生效 profile(按钮实体的权威答案)
        if (!in.currentProfileDumped &&
            xrSessionState() == XR_SESSION_STATE_FOCUSED) {
            dumpCurrentProfiles(env);
        }

        // 1. 同步动作集。runtime 规定 session 未聚焦时 xrSyncActions 返回
        //    XR_SESSION_NOT_FOCUSED(注意:这是 result code 非 XR_ERROR_*,
        //    XR_FAILED 捕不到,必须显式比对;摘下头显/失焦=常态,静默跳过)
        XrActiveActionSet activeSet{in.actionSet, XR_NULL_PATH};
        XrActionsSyncInfo si{XR_TYPE_ACTIONS_SYNC_INFO};
        si.countActiveActionSets = 1;
        si.activeActionSets = &activeSet;
        XrResult r = xrSyncActions(app().session, &si);
        if (r == XR_SESSION_NOT_FOCUSED) {
            if (!in.sessionNotFocusedLogged) {
                in.sessionNotFocusedLogged = true;
                LOGI("[XR-INPUT] 会话未聚焦(未佩戴/失焦),xrSyncActions 跳过——正常");
            }
            return;
        }
        if (XR_FAILED(r)) {
            warnThrottled(displayTime, std::string("xrSyncActions 失败:") +
                                               xrResultName(r) + "(本帧无输入,渲染继续)");
            return;
        }

        // 2. 布尔动作 × 双手 → 原始状态投 Kotlin(事件沿在 XrInputDispatcher 提取)
        watchProfileChanges(env);
        const XrAction boolActions[3] = {in.primaryAction, in.triggerAction, in.gripAction};
        for (int a = 0; a < 3; ++a) {
            for (int hand = 0; hand < 2; ++hand) {
                XrActionStateGetInfo gi{XR_TYPE_ACTION_STATE_GET_INFO};
                gi.action = boolActions[a];
                gi.subactionPath = in.handPath[hand];
                XrActionStateBoolean st{XR_TYPE_ACTION_STATE_BOOLEAN};
                XrResult g = xrGetActionStateBoolean(app().session, &gi, &st);
                if (XR_FAILED(g)) {
                    warnThrottled(displayTime, std::string("xrGetActionStateBoolean(动作") +
                                               std::to_string(a) + ") 失败:" + xrResultName(g));
                    continue;
                }
                bool active = st.isActive != XR_FALSE;
                bool pressed = st.currentState != XR_FALSE;
                // value 备用来源(trigger/grip 独有,2026-11-13):PICO runtime 对
                // neo3 profile 的 click 绑定可能恒 inactive,此时从模拟量折算;
                // 与 click 来源取或——两路都活时 click 语义不变,单路活时兜底。
                // 折算带施密特迟滞(>0.6 锁存/<0.4 释放):模拟量在 0.5 附近抖动
                // 会连发假按下沿(2026-11-14 真机 5 秒 8 次 REANCHOR 实锤)。
                XrAction valueAction = XR_NULL_HANDLE;
                int valueIdx = -1;
                if (a == 1) { valueAction = in.triggerValueAction; valueIdx = 0; }
                else if (a == 2) { valueAction = in.gripValueAction; valueIdx = 1; }
                if (valueAction != XR_NULL_HANDLE) {
                    XrActionStateGetInfo vi{XR_TYPE_ACTION_STATE_GET_INFO};
                    vi.action = valueAction;
                    vi.subactionPath = in.handPath[hand];
                    XrActionStateFloat fs{XR_TYPE_ACTION_STATE_FLOAT};
                    if (XR_SUCCEEDED(xrGetActionStateFloat(app().session, &vi, &fs))) {
                        const bool fActive = fs.isActive != XR_FALSE;
                        if (fActive) active = true;
                        if (fActive) {
                            bool& latched = in.valueLatched[valueIdx][hand];
                            if (!latched && fs.currentState > 0.6f) latched = true;
                            else if (latched && fs.currentState < 0.4f) latched = false;
                            if (latched) pressed = true;
                        }
                    }
                }
                env->CallVoidMethod(d->obj, d->mDispatchButton, (jint)a, (jint)hand,
                                    (jboolean)(active ? JNI_TRUE : JNI_FALSE),
                                    (jboolean)(pressed ? JNI_TRUE : JNI_FALSE));
                checkPending(env);
            }
        }

        // 3. 摇杆 × 双手:active 才投每帧采样(-1..1);组合路径兜底见 3b
        bool joystickPerHandAlive = false;
        for (int hand = 0; hand < 2; ++hand) {
            XrActionStateGetInfo gi{XR_TYPE_ACTION_STATE_GET_INFO};
            gi.action = in.joystickAction;
            gi.subactionPath = in.handPath[hand];
            XrActionStateVector2f st{XR_TYPE_ACTION_STATE_VECTOR2F};
            XrResult g = xrGetActionStateVector2f(app().session, &gi, &st);
            if (XR_FAILED(g)) {
                warnThrottled(displayTime, std::string("xrGetActionStateVector2f 失败:") +
                                           xrResultName(g));
                continue;
            }
            if (st.isActive) {
                joystickPerHandAlive = true;
                env->CallVoidMethod(d->obj, d->mDispatchJoystick, (jint)hand, JNI_TRUE,
                                    (jfloat)st.currentState.x, (jfloat)st.currentState.y);
                checkPending(env);
            } else if (st.currentState.x != 0.0f || st.currentState.y != 0.0f) {
                // isActive=false 但值非零:照投(PICO runtime 对 neo3 profile 的
                // isActive 怪癖同款——click 恒 inactive 而 value 通道活,2026-11-13
                // value 备用路径先例;摇杆 2026-11-14 joy=0 同症状)。语义位传
                // active=false,Kotlin 侧值照收(死区过滤在消费方)。
                warnThrottled(displayTime, "摇杆 isActive=false 但值非零,照投"
                                           "(PICO isActive 怪癖,value 备用路径同款)");
                joystickPerHandAlive = true;
                env->CallVoidMethod(d->obj, d->mDispatchJoystick, (jint)hand, JNI_FALSE,
                                    (jfloat)st.currentState.x, (jfloat)st.currentState.y);
                checkPending(env);
            }
        }

        // 3b. 摇杆组合路径兜底(2026-11-14 joy=0 排查):per-hand Vector2f 全死
        //     (isActive=false 且值恒 0)时,查一次无 subaction 的组合路径——部分
        //     runtime 只在组合查询下激活。有输出按右手投递(与准星的右手优先一致)。
        if (!joystickPerHandAlive) {
            XrActionStateGetInfo gi{XR_TYPE_ACTION_STATE_GET_INFO};
            gi.action = in.joystickAction;
            gi.subactionPath = XR_NULL_PATH;
            XrActionStateVector2f st{XR_TYPE_ACTION_STATE_VECTOR2F};
            if (XR_SUCCEEDED(xrGetActionStateVector2f(app().session, &gi, &st)) &&
                (st.isActive || st.currentState.x != 0.0f || st.currentState.y != 0.0f)) {
                warnThrottled(displayTime, "摇杆组合路径(subaction=NULL)有输出而 per-hand 死"
                                           "(PICO Vector2f 怪癖),按右手投递");
                env->CallVoidMethod(d->obj, d->mDispatchJoystick, (jint)1, JNI_TRUE,
                                    (jfloat)st.currentState.x, (jfloat)st.currentState.y);
                checkPending(env);
            }
        }

        // 3c. 轴分量标量兜底(2026-11-14 第七轮后引入,第八轮真机证实有效):
        //     Vector2f 组合通道死时,从 thumbstick/x、/y 的 FLOAT 标量折算摇杆
        //     ——标量通道全活是本仓库的既证先例(trigger/value 备用路径),且
        //     22:40 实测右手滚动已通。双手各查各投(左手此前不滚=只查了右手);
        //     双 0 不投(摇杆回中即无事件)
        if (!joystickPerHandAlive) {
            for (int hand = 0; hand < 2; ++hand) {
                XrActionStateGetInfo gi{XR_TYPE_ACTION_STATE_GET_INFO};
                gi.action = in.joystickXAction;
                gi.subactionPath = in.handPath[hand];
                XrActionStateFloat sx{XR_TYPE_ACTION_STATE_FLOAT};
                const bool xQueried = XR_SUCCEEDED(xrGetActionStateFloat(app().session, &gi, &sx));
                gi.action = in.joystickYAction;
                XrActionStateFloat sy{XR_TYPE_ACTION_STATE_FLOAT};
                const bool yQueried = XR_SUCCEEDED(xrGetActionStateFloat(app().session, &gi, &sy));
                if (xQueried && yQueried &&
                    (sx.currentState != 0.0f || sy.currentState != 0.0f)) {
                    warnThrottled(displayTime, "摇杆走轴分量标量备用(Vector2f 死、标量活,"
                                               "value 备用路径同款)");
                    env->CallVoidMethod(d->obj, d->mDispatchJoystick, (jint)hand, JNI_TRUE,
                                        (jfloat)sx.currentState, (jfloat)sy.currentState);
                    checkPending(env);
                }
            }
        }

        // 3d. 摇杆 click 诊断(纯日志,不进分发器):isActive 沿触发才打一条,
        //     第七轮探针已证实 click 通道随占位激活;轴通道存活另看 3/3b/3c
        {
            XrActionStateGetInfo gi{XR_TYPE_ACTION_STATE_GET_INFO};
            gi.action = in.stickClickAction;
            gi.subactionPath = in.handPath[0];
            XrActionStateBoolean st{XR_TYPE_ACTION_STATE_BOOLEAN};
            if (XR_SUCCEEDED(xrGetActionStateBoolean(app().session, &gi, &st))) {
                const bool active = st.isActive != XR_FALSE;
                if (active != in.lastStickClickActive) {
                    in.lastStickClickActive = active;
                    LOGI("[XR-INPUT] stick_click(L) isActive=%s(摇杆通道存活诊断)",
                         active ? "true" : "false");
                }
            }
        }

        // 4. 手柄位姿 × 双手:aim pose action space(−Z=指向),与 views 同一
        //    predictedDisplayTime 的 xrLocateSpace,worldSpace(STAGE 优先)米制直出
        for (int hand = 0; hand < 2; ++hand) {
            if (in.poseSpace[hand] == XR_NULL_HANDLE) continue;
            XrActionStateGetInfo gi{XR_TYPE_ACTION_STATE_GET_INFO};
            gi.action = in.poseAction;
            gi.subactionPath = in.handPath[hand];
            XrActionStatePose st{XR_TYPE_ACTION_STATE_POSE};
            XrResult g = xrGetActionStatePose(app().session, &gi, &st);
            if (XR_FAILED(g)) {
                warnThrottled(displayTime, std::string("xrGetActionStatePose 失败:") +
                                           xrResultName(g));
                continue;
            }
            // isActive 沿打点(与按钮同款):pose 恒 inactive=组合键收不到位姿的
            // 直接原因,必须可见而不是只表现为「尚无手柄位姿」
            const bool poseActive = st.isActive != XR_FALSE;
            if (!in.poseActiveSeen[hand] || poseActive != in.lastPoseActive[hand]) {
                LOGI("[XR-INPUT] aim pose %s isActive=%s%s",
                     hand == 0 ? "L" : "R", poseActive ? "true" : "false",
                     in.poseActiveSeen[hand] ? "(翻转)" : "(首观察)");
            }
            in.lastPoseActive[hand] = poseActive;
            in.poseActiveSeen[hand] = true;
            if (!poseActive) continue;  // 手柄未连接/未跟踪:本帧无位姿
            XrSpaceLocation loc{XR_TYPE_SPACE_LOCATION};
            XrResult lr = xrLocateSpace(in.poseSpace[hand], app().worldSpace, displayTime, &loc);
            if (lr == XR_ERROR_SESSION_NOT_RUNNING || lr == XR_ERROR_TIME_INVALID) {
                warnThrottled(displayTime, std::string("手柄位姿定位跳过:") + xrResultName(lr));
                continue;
            }
            if (XR_FAILED(lr)) {
                warnThrottled(displayTime, std::string("xrLocateSpace(手柄位姿)失败:") +
                                           xrResultName(lr));
                continue;
            }
            constexpr XrSpaceLocationFlags kPoseValid =
                    XR_SPACE_LOCATION_POSITION_VALID_BIT | XR_SPACE_LOCATION_ORIENTATION_VALID_BIT;
            const bool valid = (loc.locationFlags & kPoseValid) == kPoseValid;
            const XrVector3f& p = loc.pose.position;
            const XrQuaternionf& q = loc.pose.orientation;
            env->CallVoidMethod(d->obj, d->mDispatchPose, (jint)hand, (jboolean)(valid ? JNI_TRUE : JNI_FALSE),
                                (jfloat)p.x, (jfloat)p.y, (jfloat)p.z,
                                (jfloat)q.x, (jfloat)q.y, (jfloat)q.z, (jfloat)q.w);
            checkPending(env);
        }
    } catch (...) {
        LOGE("[XR-INPUT] 轮询异常(已吞掉,渲染主链路不受影响)");
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
}

// ── Kotlin 分发器换手(OpenXrHost 在 nativeCreate 后调用一次;传 null 清除)──
void xrInputSetDispatcher(JNIEnv* env, jobject d) {
    try {
        if (d == nullptr) {
            swapDispatcher(env, nullptr);
            LOGI("[XR-INPUT] 分发器已清除");
            return;
        }
        XrInputDispatcherRef* ref = createDispatcherRef(env, d);
        if (ref == nullptr) return;  // 方法缺失:保留旧状态,输入保持停用/原样
        swapDispatcher(env, ref);
        LOGI("[XR-INPUT] 分发器已就位(GlobalRef + 3 方法 ID 缓存)");
    } catch (...) {
        LOGE("[XR-INPUT] setDispatcher 异常(已吞)");
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
}

// ── 手柄识别 / profile 变更事件时 dump(xr_session.cpp 事件泵调)─────────────
void xrInputDumpCurrentProfiles(JNIEnv* env) {
    try {
        if (!app().input.enabled) return;
        dumpCurrentProfiles(env);
    } catch (...) {
        LOGE("[XR-INPUT] profile dump 异常(已吞)");
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
}

// ── teardown(nativeStop 调,先于 xrDestroySession)──────────────────────────
void xrInputShutdown(JNIEnv* env) {
    XrInputState& in = app().input;
    try {
        // 0. 手部追踪(P2):tracker 先于 xrDestroySession 销毁 + 投递数组回收
        //    (xrHandShutdown 不依赖 enabled,setup 中途失败的半成品也清干净)
        xrHandShutdown(env);
        // 1. 分发器引用(当前 + 退役)——先停事件源再销毁 XR 资源
        XrInputDispatcherRef* cur = in.dispatcher.exchange(nullptr, std::memory_order_acq_rel);
        if (cur != nullptr) {
            if (cur->obj != nullptr) env->DeleteGlobalRef(cur->obj);
            delete cur;
        }
        drainRetired(env);
        // 2. pose action space(必须先于 xrDestroySession)
        for (int hand = 0; hand < 2; ++hand) {
            if (in.poseSpace[hand] != XR_NULL_HANDLE) {
                xrDestroySpace(in.poseSpace[hand]);
                in.poseSpace[hand] = XR_NULL_HANDLE;
            }
        }
        // 3. 动作集(xrDestroyActionSet 级联销毁其下全部动作)
        if (in.actionSet != XR_NULL_HANDLE) {
            xrDestroyActionSet(in.actionSet);
            in.actionSet = XR_NULL_HANDLE;
        }
        in.primaryAction = in.triggerAction = in.gripAction = XR_NULL_HANDLE;
        in.joystickAction = in.poseAction = XR_NULL_HANDLE;
        in.handPath[0] = in.handPath[1] = XR_NULL_PATH;
        in.enabled = false;
        in.setupAttempted = false;
        in.currentProfileDumped = false;
        in.sessionNotFocusedLogged = false;
        in.lastWarnTime = 0;
        LOGI("[XR-INPUT] 输入资源已销毁(action spaces + action set)");
    } catch (...) {
        LOGE("[XR-INPUT] shutdown 异常(已吞)");
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
}
