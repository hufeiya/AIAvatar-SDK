// xr_input.cpp —— 契约 B 手柄输入:动作集 "player" + 动作
//   primary(按钮 click,PTT 用)、trigger、grip、joystick(x/y)、
//   handPose(左右手 aim pose 空间,−Z=指向;指地走射线按此语义求交)。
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
// 分工:C++ 每帧轮询(xrSyncActions → xrGetActionState*)只取**原始状态**,
// 经 JNI 投给 Kotlin 侧 XrInputDispatcher——按下/松开事件沿、事件分发、
// 监听者异常隔离都在 Kotlin(纯 JVM,可单测)。
//
// 平台坑对齐(docs/xr-s0-jitter-debug-handoff.md §3):
//   - 降级:动作集/绑定/attach 任一失败 → LOGE 明确原因 + 停用输入,会话/渲染照常;
//   - 枚举类调用(xrPathToString 等)一律两段式,不赌 capacity;
//   - 回调都发生在 XR 线程的 JNI 调用栈内(线程已 attach,env 直接可用);
//     若未来从非 JNI 线程回调,须先 AttachCurrentThread(JavaVM 在 app().vm);
//   - 监听者异常双层兜底:Kotlin dispatcher 内 try-catch + C++ 每次调用后
//     ExceptionCheck/Clear,外加轮询整体 try-catch,任何异常不进渲染主链路。
#include "xr_common.h"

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

// ── 分发器引用换手(原子指针 + 退役延迟回收)────────────────────────────────
XrInputDispatcherRef* createDispatcherRef(JNIEnv* env, jobject d) {
    auto* ref = new XrInputDispatcherRef();
    ref->obj = env->NewGlobalRef(d);
    jclass cls = env->GetObjectClass(d);
    ref->mDispatchButton = env->GetMethodID(cls, "dispatchButton", "(IIZZ)V");
    ref->mDispatchJoystick = env->GetMethodID(cls, "dispatchJoystick", "(IZFF)V");
    ref->mDispatchPose = env->GetMethodID(cls, "dispatchPose", "(IZFFFFFFF)V");
    env->DeleteLocalRef(cls);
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
    //    全量集任何一条路径不被认就整组被拒 → 落 KHR 风格保守集再试。
    std::vector<BindEntry> picoFull = {
            {in.primaryAction, "/user/hand/right/input/a/click"},   // 右手 A = primary(PTT)
            {in.primaryAction, "/user/hand/left/input/x/click"},    // 左手 X = primary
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
    const char* picoProfile = "/interaction_profiles/pico/neo3_controller";
    if (suggestSingleProfile(picoProfile, "PICO 全量(A/X+摇杆)", picoFull) == 1) {
        bound++;
    } else if (suggestSingleProfile(picoProfile, "PICO 保守(KHR 风格)", picoConservative) == 1) {
        bound++;
        LOGW("[XR-INPUT] PICO profile 只吃保守集:joystick/A/B 不可用,primary=menu、trigger=select");
    } else {
        LOGW("[XR-INPUT] PICO 自有 profile(%s)两套绑定全被拒", picoProfile);
    }

    // ── ②b B/Y 并入 primary(真机 R3 用户反馈:只绑 A/X 时按 B/Y 无反应,
    //    「PTT 不灵」错觉)。单独一次 suggest:OpenXR 同 profile 多次 suggest
    //    按 (action,路径) 对合并,不同路径绑同一 action = 任一源激活都触发;
    //    本组若被拒不影响上面已就位的绑定,零回归。
    std::vector<BindEntry> picoAltPrimary = {
            {in.primaryAction, "/user/hand/right/input/b/click"},
            {in.primaryAction, "/user/hand/left/input/y/click"},
    };
    if (suggestSingleProfile(picoProfile, "PICO B/Y 追加 primary", picoAltPrimary) == 1) {
        LOGI("[XR-INPUT] B/Y 已并入 primary(PTT 双键:A/B、X/Y 任一触发)");
    } else {
        LOGW("[XR-INPUT] B/Y 追加被拒,PTT 保持 A/X 单键");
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
    bound += suggestSingleProfile("/interaction_profiles/oculus/touch_controller",
                                  "Touch 兼容候选", touchFull);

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
    in.currentProfileDumped = true;
    (void)env;
}

}  // namespace

// ── 初始化:nativeCreate 里 session 建好之后调用。任何失败只降级。────────────
void xrInputSetup(JNIEnv* env) {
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
                {XR_ACTION_TYPE_POSE_INPUT, "hand_pose", "Hand Pose", &in.poseAction},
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
        LOGI("[XR-INPUT] 动作集 player 创建 OK(5 动作 × 左右手)");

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
                env->CallVoidMethod(d->obj, d->mDispatchButton, (jint)a, (jint)hand,
                                    (jboolean)(st.isActive != XR_FALSE),
                                    (jboolean)(st.currentState != XR_FALSE));
                checkPending(env);
            }
        }

        // 3. 摇杆 × 双手:active 才投每帧采样(-1..1)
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
                env->CallVoidMethod(d->obj, d->mDispatchJoystick, (jint)hand, JNI_TRUE,
                                    (jfloat)st.currentState.x, (jfloat)st.currentState.y);
                checkPending(env);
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
            if (!st.isActive) continue;  // 手柄未连接/未跟踪:本帧无位姿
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
