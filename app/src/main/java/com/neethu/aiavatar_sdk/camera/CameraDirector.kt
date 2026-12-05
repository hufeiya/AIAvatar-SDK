package com.neethu.aiavatar_sdk.camera

import android.util.Log
import com.neethu.aiavatar_sdk.FeatureFlags
import com.neethu.corelib.AvatarController
import com.neethu.corelib.CameraShot
import com.neethu.corelib.camera.ShotSupervision
import com.neethu.corelib.camera.SupervisionHysteresis
import com.neethu.corelib.camera.ShotSolver
import com.neethu.orchestrator.session.ConversationPhase
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 单人链电影级运镜导播（docs/cinematic-camera-feasibility.md §5，P0 事件表）。
 * 三态优先级：**MANUAL（手动锁存）> LLM 标签（景别请求）> AUTO（事件规则）**，
 * 方位/距离/遮挡永远本地 [ShotSolver] 解算——上层只声明「要什么景别」。
 *
 * 仲裁骨架参考 debate/DebateCameraDirector（signature 去重 + lock/auto 两态）
 * 抽公共语义扩成三态，不直接复用该类（舞台相机与单人相机是两条驱动链）。
 *
 * | 事件 | 动作 |
 * |---|---|
 * | WalkStarted | 无锁定且本回合 LLM 未发 `<cam:>` → FOLLOW，同时撤销挂起的 FS 落定确认。实时运镜关闭时保留基本跟拍，沿用当前视角并在终点继续对准角色。 |
 * | WalkArrived | 会话 SPEAKING → CU（minHold 4s）；否则延时 1.2s 确认后回 FS 静观（防多段腿/停走抖动） |
 * | WalkInterrupted | 会话 SPEAKING → CU；正在 FOLLOW → **保持跟拍**（等重启，防边界翻飞）；其余回 FS |
 * | SentenceStarted | 会话 SPEAKING → 面向 CU（产品底线，见下；minHold 4s 防断句抖动） |
 * | TurnCompleted | 视频模式：等手势播完回面向 CU（MainActivity 旧逻辑收编，P1）；普通模式：延时 1.5s 回 MS |
 * | interact ENTERING/EXITING | （P1）ENTERING 完成 → 按 PoseKind 重解算当前景别（躺→俯拍弧，Solver 分域内建）；EXITING → 预回 FS |
 * | 相机监督 tick(0.5s) | 三查：①主体出画/裁切（逐景别锚点投视锥，ShotSupervision）；②眼→head 视线遮断（Solver 遮挡集）；③距离越档（> 档位 ×1.6；走动中 <0.9m 即时切 FOLLOW——原渲染层 approach guard 收编）。连续 2 tick 失效才动（hysteresis），重解算当前 shot |
 *
 * **walk 边界 hysteresis（真机验收 round2 新增纪律）**：被家具反复打断的停走
 * 会以 ~1s 周期交替发 WalkStarted/WalkInterrupted——直接按事件表回放会让相机
 * 在 FOLLOW↔FS 间翻飞（实测 11s 内 10 次重解算）。两道防抖：① Interrupted
 * 时若正处于 FOLLOW 则保持跟拍不切走（等下一步动作自然分叉：重启→FOLLOW 去
 * 重跳过；真到达→走 Arrived 路径）；② Arrived 的 FS 切换挂 1.2s 确认窗，
 * 窗口内新的 WalkStarted（多段腿边界）即取消——真到达的 FS 只延迟 1.2s。
 *
 * **说话特写 = 产品底线（P0 真机验收③的产品口径修订）**：主诉③「AI 说话
 * 不一定切特写」的根因之一是标签压制——强自发模型（Qwen3-VL 实测 3/3 轮
 * 开场自发 `<cam:full/medium>`）按「标签>AUTO」把说话特写整个压掉。修订：
 * SPEAKING 期间本地面向 CU 不再让位标签——SentenceStarted 无条件升级 CU
 * （manual 锁存仍最优先）；说话期到达的非特写标签同样升级 CU（特写标签
 * CU/MACRO 照常尊重）。非说话期的标签语义完全不变（§3 分工铁律原样）。
 * 方位永远本地 Solver 解算，标签/规则只声明景别——铁律的「方位本地权威」
 * 部分不受本修订影响。
 *
 * 仲裁骨架参考 debate/DebateCameraDirector（signature 去重 + lock/auto 两态）
 * 抽公共语义扩成三态，不直接复用该类（舞台相机与单人相机是两条驱动链）。
 *
 * P0 明确不做（§8 分期）：躺坐分域俯拍弧、FlipGate 单向化、监督 tick
 * （出画/遮断重取景）、interact 事件行——P1 范围。P1 落地：躺坐分域在
 * Solver 内建（导演层无需躺姿特判）、监督 tick 在本类 [tickSupervision]、
 * 视频模式 TurnCompleted→CU 自 MainActivity 收编为规则表一行（旧 UI 态
 * 同步经 [onShotApplied] 回调保持）。§5 事件表的 interact
 * ENTERING/EXITING 行本期未单独接线（不在本期范围）：坐/躺落定后的重取景
 * 由监督 tick 的出画/距离失效路径自然承接——锚点落床/落椅触发 FRAMING/
 * DISTANCE 失效 → 2 tick 重解算当前景别，Solver 按 PoseKind 分域（躺→俯
 * 拍弧）自动落位。
 *
 * 已知 P0 简化（与 §5 优先级的偏差）：LLM 标签的入口仍在 AvatarSession
 * dispatchCues（SDK 契约保留），MANUAL 锁存窗口内到达的 LLM 标签由 session
 * 先以世界角落位、导演不再重落位——严格抑制待 P1 把 session 入口收编进导演
 * 时一并处理。enableLlmCamera=false 时 session 直接拒 `<cam:>` 标签
 * （TagCapabilityRegistry DISABLED，无 CameraChanged 事件），导演构造性忽略。
 */
class CameraDirector(
    private val controller: AvatarController,
    private val scope: CoroutineScope,
) {

    init {
        // 相机监督 tick（§5：0.5s 三查 + 2-tick hysteresis）。导演生命周期
        // = 组合作用域；tick 内部自兜底（采样不可用/异常一律跳过不累积）。
        // FeatureFlags.CINEMATIC_CAMERA=false（实时运镜暂下线）：监督循环不启，
        // 走动的基本跟拍与手动镜头仍可用。
        if (FeatureFlags.CINEMATIC_CAMERA) scope.launch {
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                delay(SUPERVISION_TICK_MS)
                runCatching { tickSupervision() }
                    .onFailure { Log.w(TAG, "supervision tick failed", it) }
            }
        }
    }

    /** 会话说话态（WalkSettled 的 CU/FS 分流依据）；null = 无会话（按非说话）。 */
    var sessionPhase: () -> ConversationPhase? = { null }

    /** 视频模式探测：TurnCompleted 分流视频/普通两条回位规则。 */
    var isVideoMode: () -> Boolean = { false }

    /** 视频模式手势到点时刻（epoch ms；MainActivity 的 gestureEndsAtMs）：
     *  视频模式 TurnCompleted 要等手势播完才回特写（旧逻辑等价收编）。 */
    var videoGestureEndsAtMs: () -> Long = { 0L }

    /** 导演应用的景别回调（UI 徽标同步；MainActivity 旧视频分支的
     *  currentShot/shotLabel 双写收编后的同步缝）。 */
    var onShotApplied: ((CameraShot) -> Unit)? = null

    /** MANUAL 锁存窗口（§5：2.5s 无操作回 AUTO）。 */
    private var manualLockUntilMs = 0L

    /** 本回合 LLM 已发 `<cam:>` 标签（CameraChanged 事件账本；TurnCompleted 清零）。 */
    private var llmTagThisTurn = false

    /** 上一次自动应用的景别签名（去重，防呼吸式运镜；手动接管即作废）。 */
    private var lastSignature: String = ""

    /** AUTO 防抖窗（minHold，§9「镜头抖动」三重防抖之一；LLM/手动不受限）。 */
    private var autoHoldUntilMs = 0L

    /** TurnCompleted → 1.5s 延时回 MS 的挂起任务（手动接管即取消）。 */
    private var pendingTurnJob: Job? = null

    /** WalkArrived → 回 FS 的 1.2s 落定确认窗（多段腿边界的新 WalkStarted 即取消）。 */
    private var pendingSettleJob: Job? = null

    /** 监督 tick 的连续失效计数（§5「连续 2 tick 失效才动」；纯状态机在 corelib）。 */
    private val supervisionHysteresis = SupervisionHysteresis()

    /** 上次监督重解算动作时刻（fire 循环节流；0 = 从未）。 */
    private var lastSupervisionRefireMs = 0L

    // ── MANUAL ───────────────────────────────────────────────────────────

    /**
     * 用户/命令接管相机（触摸 DOWN、pad look 每帧、ai_cmd orbit/pan/zoom/
     * reset 经渲染层钩子；显式 camera_shot 走 [onManualShot]）。连续输入逐帧
     * 刷新窗口；窗口内 AUTO/LLM 重落位全部让位。
     */
    fun onManualCameraInput() {
        manualLockUntilMs = System.currentTimeMillis() + MANUAL_LOCK_MS
        // 用户接管后「上次自动应用的景别」失真（相机已不在该机位）——签名作废，
        // 后续 AUTO 规则可重新落位；挂起的延时切镜一并取消。
        lastSignature = ""
        autoHoldUntilMs = 0L
        pendingTurnJob?.cancel()
        pendingTurnJob = null
        pendingSettleJob?.cancel()
        pendingSettleJob = null
    }

    /** 显式景别命令（UI 视角 FAB / ai_cmd `camera_shot`）：手动锁存 + Solver 落位。 */
    fun onManualShot(shot: CameraShot) {
        onManualCameraInput()
        lastSignature = shot.name
        controller.setCameraShotSolved(shot)
        Log.i(TAG, "manual shot $shot (locked %.1fs)".format(MANUAL_LOCK_MS / 1000f))
    }

    // ── LLM 标签（景别请求）──────────────────────────────────────────────

    /**
     * `<cam:shot>` 标签落地（AvatarEvent.CameraChanged，session 已按 SDK 契约
     * 先行应用世界角机位；这里重落位为 Solver 解算方位——语义降级「景别请求」）。
     * MANUAL 锁存窗口内不重落位（偏差见类注）。说话期产品底线：非特写标签
     * 升级为面向 CU（见类注「说话特写 = 产品底线」）；特写标签照常尊重。
     */
    fun onLlmCameraTag(shot: CameraShot) {
        if (!FeatureFlags.CINEMATIC_CAMERA) return // 实时运镜暂下线（session 侧协议块已同旗标关闭，双保险）
        llmTagThisTurn = true
        if (manualLocked()) {
            Log.i(TAG, "llm tag $shot dropped: manual lock active")
            return
        }
        if (sessionPhase() == ConversationPhase.SPEAKING &&
            shot != CameraShot.CLOSE_UP && shot != CameraShot.MACRO
        ) {
            Log.i(TAG, "llm tag $shot overridden to CLOSE_UP: speaking close-up is the product baseline")
            autoHoldUntilMs = 0L
            lastSignature = CameraShot.CLOSE_UP.name
            controller.setCameraShotSolved(CameraShot.CLOSE_UP)
            return
        }
        autoHoldUntilMs = 0L
        lastSignature = shot.name
        controller.setCameraShotSolved(shot)
    }

    // ── AUTO 事件表 ──────────────────────────────────────────────────────

    /** 起步时跟拍。实时运镜关闭时，基础跟拍使用当前相机方位。 */
    fun onWalkStarted() {
        pendingSettleJob?.cancel()
        pendingSettleJob = null
        if (manualLocked() || llmTagThisTurn) return
        applyAuto(CameraShot.FOLLOW, "walk started")
    }

    /**
     * WalkArrived / WalkInterrupted（[arrived] 区分两事件）：会话 SPEAKING →
     * CU 面向解算（minHold 防抖）；否则——Interrupted 时正在 FOLLOW 保持跟拍
     * 不切走（停走边界防翻飞），Arrived 挂 1.2s 落定确认后回 FS（多段腿边界
     * 的新 WalkStarted 即取消）。
     */
    fun onWalkSettled(arrived: Boolean) {
        if (!FeatureFlags.CINEMATIC_CAMERA) return // 实时运镜暂下线
        if (manualLocked() || autoHoldActive()) return
        if (sessionPhase() == ConversationPhase.SPEAKING) {
            applyAuto(CameraShot.CLOSE_UP, "walk settled while speaking", holdMs = SPEAKING_CU_HOLD_MS)
            return
        }
        if (!arrived && controller.getActiveCameraShot() == CameraShot.FOLLOW) {
            Log.i(TAG, "walk interrupted mid-follow → keep FOLLOW (anti-flap)")
            return
        }
        if (pendingSettleJob != null) return
        pendingSettleJob = scope.launch {
            delay(SETTLE_CONFIRM_MS)
            pendingSettleJob = null
            if (manualLocked() || autoHoldActive()) return@launch
            applyAuto(CameraShot.FULL_SHOT, "walk settled idle")
        }
    }

    /**
     * SentenceStarted（本地说话事件）：会话 SPEAKING → 无条件面向 CU（产品
     * 底线，不再让位 LLM 标签与当前距离——P0 真机验收③的产品口径修订，见
     * 类注；manual 锁存仍最优先，minHold 4s 防断句抖动）。
     */
    fun onSentenceStarted() {
        if (!FeatureFlags.CINEMATIC_CAMERA) return // 实时运镜暂下线
        if (manualLocked() || autoHoldActive()) return
        val distance = distanceToHeadMeters()
        val threshold = cuTierFarThresholdMeters()
        applyAuto(
            CameraShot.CLOSE_UP,
            "speaking close-up baseline" +
                (if (distance != null && threshold != null) " (d=%.2fm, cu×1.3=%.2fm)".format(distance, threshold) else ""),
            holdMs = SPEAKING_CU_HOLD_MS,
        )
    }

    /**
     * TurnCompleted（§5 事件表，P1 收编视频模式旧逻辑）：
     * - 视频模式：等手势播完（[videoGestureEndsAtMs]，含 400ms 余量）回面向
     *   CU——原 MainActivity :1513 一带的逻辑原样搬入（含「等待期间已切走
     *   视频模式则不动」复查），落位升级为 Solver 解算。
     * - 普通模式：延时 1.5s 回 MS（对齐视频模式既有体验，推广到普通模式）。
     */
    fun onTurnCompleted() {
        if (!FeatureFlags.CINEMATIC_CAMERA) return // 实时运镜暂下线
        llmTagThisTurn = false
        if (manualLocked()) return
        pendingTurnJob?.cancel()
        pendingTurnJob = scope.launch {
            if (isVideoMode()) {
                val waitMs = videoGestureEndsAtMs() - System.currentTimeMillis()
                if (waitMs > 0) delay(waitMs)
                // 等待期间用户可能已切走视频模式/手动接管,复查再动镜头(旧逻辑同款)
                if (!isVideoMode() || manualLocked()) return@launch
                applyAuto(CameraShot.CLOSE_UP, "video turn ended → face close-up")
            } else {
                delay(TURN_COMPLETED_DELAY_MS)
                // 等待期间手动接管/新回合标签：复查再动镜头
                if (manualLocked() || llmTagThisTurn) return@launch
                applyAuto(CameraShot.MEDIUM_SHOT, "turn completed")
            }
        }
    }

    // ── 运镜 glide 到位/中断（P1 onArrive/onInterrupt，§5 配套小改）────────

    /**
     * 渲染层 glide 到位通知（[AvatarController.onCameraShotArrived]）：
     * 记录到位态供编排/诊断；挂起的 walk 落定确认窗不受影响（其计时独立）。
     */
    fun onShotArrived() {
        Log.i(TAG, "shot glide arrived (${controller.getActiveCameraShot()})")
    }

    /** 渲染层 glide 中断通知（超时/目标爆炸）：诊断缝，此前只有渲染层 Log。 */
    fun onShotInterrupted() {
        Log.w(TAG, "shot glide interrupted (${controller.getActiveCameraShot()})")
    }

    // ── 相机监督 tick（P1，§5：0.5s 三查 + 2-tick hysteresis）─────────────

    /**
     * 0.5s 一查（init 的循环驱动）：采样不可用/手动锁存期跳过；三查任一失效
     * 经 [SupervisionHysteresis] 连续 2 tick 确认后**重解算当前 shot**（景别
     * 不变，Solver 重落位——出画拉回、遮断换扇区、越档收距）；走动中主体
     * 贴近静态机位 <0.9m 走旧 approach guard 语义（即时切 FOLLOW，不经
     * hysteresis——贴脸不以 0.5s 粒度拖）。
     */
    private fun tickSupervision() {
        if (manualLocked()) {
            // 锁存期相机不归导演管；锁存结束后从零重新评估（相机状态未知）。
            supervisionHysteresis.reset()
            return
        }
        val sample = controller.cameraSupervisionSample() ?: return
        // 旧 0.9m approach guard 的收编形态（原 SoulLinkRenderer 帧回路逻辑，
        // 常数 ShotSupervision.APPROACH_GUARD_M 同值）：走动中 + 静态机位 +
        // 主体贴脸 → 切 FOLLOW（Solver 面向角跟拍）。
        if (sample.bodyMoving &&
            sample.shot != CameraShot.FOLLOW &&
            ShotSupervision.dist3(sample.eye, sample.head) < ShotSupervision.APPROACH_GUARD_M
        ) {
            supervisionHysteresis.reset()
            applyAuto(CameraShot.FOLLOW, "subject within ${ShotSupervision.APPROACH_GUARD_M}m of static camera")
            return
        }
        val failures = ShotSupervision.evaluate(sample)
        if (failures.isEmpty()) {
            supervisionHysteresis.onPass()
            return
        }
        val fire = supervisionHysteresis.onFailure()
        Log.i(
            TAG,
            "supervision fail x${supervisionHysteresis.failureStreak} $failures " +
                "(shot=${sample.shot}, fire=$fire)",
        )
        if (!fire) return
        supervisionHysteresis.reset()
        // P1 验收观察项②：重解算冷却——持续遮挡期（如相机长时间怼家具）原实现
        // 每 2 tick 必 fire 一次重解算，glide 未完成又被重注入形成 fire 循环
        // （`shot glide interrupted` 连刷）。2s 冷却内只记账不动作，glide 有
        // 一个完整窗口收敛。
        val now = System.currentTimeMillis()
        if (now - lastSupervisionRefireMs < SUPERVISION_REFIRE_COOLDOWN_MS) return
        lastSupervisionRefireMs = now
        // 重解算当前 shot：setCameraShotSolved 同景别重落位（不 signature 去
        // 重——机位可能就要动）。minHold 不拦：监督修的是「取景已坏」，不是
        // 景别切换。
        controller.setCameraShotSolved(sample.shot)
    }

    /** 测试/重建入口：清全部仲裁状态（相机本身不动）。 */
    fun reset() {
        manualLockUntilMs = 0L
        llmTagThisTurn = false
        lastSignature = ""
        autoHoldUntilMs = 0L
        supervisionHysteresis.reset()
        lastSupervisionRefireMs = 0L
        pendingTurnJob?.cancel()
        pendingTurnJob = null
        pendingSettleJob?.cancel()
        pendingSettleJob = null
    }

    // ── 内部 ─────────────────────────────────────────────────────────────

    private fun manualLocked(): Boolean = System.currentTimeMillis() < manualLockUntilMs

    private fun autoHoldActive(): Boolean = System.currentTimeMillis() < autoHoldUntilMs

    private fun applyAuto(shot: CameraShot, reason: String, holdMs: Long = 0L) {
        if (shot.name == lastSignature && controller.getActiveCameraShot() == shot) return
        lastSignature = shot.name
        if (holdMs > 0) autoHoldUntilMs = System.currentTimeMillis() + holdMs
        if (FeatureFlags.CINEMATIC_CAMERA) {
            controller.setCameraShotSolved(shot)
        } else {
            controller.setCameraShot(shot)
        }
        onShotApplied?.invoke(shot)
        Log.i(TAG, "auto → $shot ($reason)")
    }

    /** CU 档「远」阈值：CU preset 距离（1.45×span）× 1.3（§5 事件表）。 */
    private fun cuTierFarThresholdMeters(): Float? =
        controller.avatarSpanMeters()?.let { span ->
            (ShotSolver.presetFor(CameraShot.CLOSE_UP)?.distanceSpan ?: 1.45f) * span * CU_FAR_SCALE
        }

    /** 当前相机 eye → 头顶世界点的直线距离（§5「当前距离」的取法）。 */
    private fun distanceToHeadMeters(): Float? {
        val look = controller.getCameraLookAt() ?: return null
        val head = controller.getHeadWorldPosition() ?: return null
        val eye = look.first
        val dx = eye[0] - head[0]
        val dy = eye[1] - head[1]
        val dz = eye[2] - head[2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    private companion object {
        const val TAG = "CameraDirector"

        /** MANUAL 锁存窗口（§5）。 */
        const val MANUAL_LOCK_MS = 2_500L

        /** 说话特写与断句抖动的 AUTO 防抖窗（§5 minHold）。 */
        const val SPEAKING_CU_HOLD_MS = 4_000L

        /** TurnCompleted → 回 MS 的延时（对齐视频模式既有体验）。 */
        const val TURN_COMPLETED_DELAY_MS = 1_500L

        /** WalkArrived → 回 FS 的落定确认窗（多段腿边界的 WalkStarted 间隔 < 此值即不算真到达）。 */
        const val SETTLE_CONFIRM_MS = 1_200L

        /** 说话切 CU 的距离越档倍率（§5：> CU 档 ×1.3）。 */
        const val CU_FAR_SCALE = 1.3f

        /** 相机监督 tick 周期（§5 原值 0.5s）。 */
        const val SUPERVISION_TICK_MS = 500L

        /** 监督重解算的 fire 冷却（观察项②：持续遮挡期防 fire 循环重注入）。 */
        const val SUPERVISION_REFIRE_COOLDOWN_MS = 2_000L
    }
}
