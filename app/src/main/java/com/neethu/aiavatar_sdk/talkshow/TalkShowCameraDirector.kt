package com.neethu.aiavatar_sdk.talkshow

import android.util.Log
import com.neethu.corelib.CameraShot
import com.neethu.corelib.stage.AvatarHandle
import com.neethu.corelib.stage.AvatarStage
import com.neethu.orchestrator.talkshow.TalkShowIds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 双人脱口秀镜头导演（docs/talkshow-feasibility.md §8）：直播事件 → 自动取景，
 * 手动命令可锁定（hold_ms 临时接管，到期按当下状态重算；不传 = 锁死，[auto] 解除）。
 * 优先级：手动锁定 > 特写防粘连计时 > 直播事件；目标签名相同不重复下发，避免每句甩镜头。
 *
 * 自动取景规则由 [autoSpecProvider] 注入（rig 读引擎状态快照生成；「同一人连续
 * ≤2 轮强制同框」是 rig 侧规则，不在本类），本类只管仲裁与下发——与舞台能力
 * 一一对应：WIDE（双人）/SPEAKER（单人）走视锥拟合 [AvatarStage.setGroupShotFitted]，
 * PERFORM 走预设全身机位 [AvatarStage.setCameraShot] + [CameraShot.FULL_SHOT]。
 *
 * 防粘连（§8「特写防粘连」行）：自动真正切入 SPEAKER 起计时 [maxCloseupMs]，到期
 * 即使没说完也回同框——重算 [autoSpecProvider]，引擎已换镜头（表演/收尾）则跟随
 * 新决定，仍在发言（还是特写）就替成 WIDE。签名去重命中不重置计时（单次特写整体
 * 受上限约束）；手动接管期间不计时。
 */
class TalkShowCameraDirector(
    private val stage: AvatarStage,
    private val scope: CoroutineScope,
    /** 单次特写上限 ms（§8 默认 8s，可配）；≤0 = 关闭防粘连计时。 */
    private val maxCloseupMs: Long = 8_000L,
) {
    private val TAG = "TalkShowCamera"

    data class ShotSpec(
        val kind: Kind,
        val targetId: String? = null,
    ) {
        enum class Kind { WIDE, SPEAKER, PERFORM }

        /** 去重签名：WIDE 恒为双人同框（忽略 targetId），其余按目标业务 id 区分。 */
        fun signature(): String = when (kind) {
            Kind.WIDE -> "WIDE"
            else -> "$kind:${targetId.orEmpty()}"
        }
    }

    /** 自动取景规则（rig 注入：按引擎当前轮次/阶段生成；null = 无可取景）。 */
    var autoSpecProvider: (() -> ShotSpec?)? = null

    /** 业务 ID → 句柄解析（rig 注入；舞台句柄 id 是自动分配的，不能混用）。 */
    var handleResolver: ((String) -> AvatarHandle?)? = null

    private var manualLock: ManualLock? = null
    private var holdJob: Job? = null
    private var closeupJob: Job? = null
    private var lastSignature: String = ""

    private class ManualLock(val spec: ShotSpec, val sticky: Boolean)

    /** 手动锁定镜头。不改变发言权；holdMs 非空 = 临时接管，到期回自动。 */
    fun lock(spec: ShotSpec, holdMs: Long?) {
        holdJob?.cancel()
        holdJob = null
        cancelCloseupTimer() // 手动接管优先于防粘连计时
        manualLock = ManualLock(spec, sticky = holdMs == null)
        apply(spec, force = true)
        if (holdMs != null && holdMs > 0) {
            holdJob = scope.launch {
                delay(holdMs)
                manualLock = null
                Log.i(TAG, "手动镜头 hold_ms 到期，恢复自动")
                refreshAuto(force = true)
            }
        }
    }

    /** camera_auto：解除人工接管，按当下实际状态重新计算。 */
    fun auto() {
        holdJob?.cancel()
        holdJob = null
        manualLock = null
        refreshAuto(force = true)
    }

    fun reset() {
        holdJob?.cancel()
        holdJob = null
        cancelCloseupTimer()
        manualLock = null
        lastSignature = ""
    }

    /** 直播事件入口（发言起播 / 搭档接话 / 表演开始与结束 / 话题收尾）。 */
    fun onShowEvent() {
        refreshAuto()
    }

    private fun refreshAuto(force: Boolean = false) {
        if (!force && manualLock != null) return
        val spec = autoSpecProvider?.invoke() ?: return
        if (spec.kind == ShotSpec.Kind.SPEAKER) {
            // 只有真正切进特写才起表；去重命中（同一特写进行中）不重置。
            if (apply(spec, force = force)) startCloseupTimer()
        } else {
            cancelCloseupTimer() // 非特写即撤表，即使机位没动（如把手缺失导致 WIDE 落空）
            apply(spec, force = force)
        }
    }

    /** @return true = 本次调用实际下发了机位命令（签名变化且句柄可解析）。 */
    private fun apply(spec: ShotSpec, force: Boolean = false): Boolean {
        val signature = spec.signature()
        if (!force && signature == lastSignature) return false
        lastSignature = signature
        val resolve = handleResolver
        return when (spec.kind) {
            ShotSpec.Kind.WIDE -> {
                val handles = TalkShowIds.ALL.mapNotNull { resolve?.invoke(it) }
                if (handles.size >= 2) {
                    stage.setGroupShotFitted(handles)
                    true
                } else {
                    false
                }
            }
            ShotSpec.Kind.SPEAKER -> resolve?.invoke(spec.targetId ?: return false)?.let {
                stage.setGroupShotFitted(listOf(it))
                true
            } ?: false
            ShotSpec.Kind.PERFORM -> resolve?.invoke(spec.targetId ?: return false)?.let {
                stage.setCameraShot(CameraShot.FULL_SHOT, it)
                true
            } ?: false
        }
    }

    private fun startCloseupTimer() {
        cancelCloseupTimer()
        if (maxCloseupMs <= 0) return
        closeupJob = scope.launch {
            delay(maxCloseupMs)
            closeupJob = null
            onCloseupExpired()
        }
    }

    private fun cancelCloseupTimer() {
        closeupJob?.cancel()
        closeupJob = null
    }

    /** 防粘连到期（§8）：手动接管优先；重算 [autoSpecProvider] 后落位。 */
    private fun onCloseupExpired() {
        closeupJob = null
        if (manualLock != null) return
        val spec = autoSpecProvider?.invoke()
        if (spec == null || spec.kind == ShotSpec.Kind.SPEAKER) {
            // 规则没给出新决定 / 引擎仍在同一发言（没说完）→ 按防粘连强制回同框。
            Log.i(TAG, "特写超过 ${maxCloseupMs}ms，回双人同框")
            apply(ShotSpec(ShotSpec.Kind.WIDE), force = true)
        } else {
            Log.i(TAG, "特写到期时引擎已换镜头（${spec.kind}），跟随")
            apply(spec, force = true)
        }
    }
}
