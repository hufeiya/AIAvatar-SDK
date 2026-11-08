package com.neethu.aiavatar_sdk.talkshow

import android.content.Context
import android.util.Log
import com.neethu.aiavatar_sdk.multiavatar.VfxCatalog
import com.neethu.corelib.CameraShot
import com.neethu.corelib.stage.AvatarHandle
import com.neethu.corelib.vfx.VfxAnchor
import com.neethu.orchestrator.talkshow.PerformCommand
import com.neethu.orchestrator.talkshow.TalkShowPerformDirector
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 礼物→才艺表演执行缝（docs/talkshow-feasibility.md §5.2「表演插幕」/ §9 gift_map）。
 *
 * 分工：礼物答谢的「口播」由引擎 GIFT_THANKS 轮完成（TalkShowEngine.fixedLineFor
 * 用规则台词模板 {user}/{gift}/{count} 填充后走发言人 TTS）；本类只负责其后的
 * GIFT_PERFORM 插幕动作段——引擎经 [TalkShowPerformDirector.onPerform] 下发
 * [PerformCommand]，此处落地：
 * 动画（一次性 vrma，loop 按规则）→ VFX（VfxCatalog：corelib 内置常量 +
 * assets/vfx/presets.json sidecar 合并目录）→ 表演者全身机位
 * （[AvatarStage.setCameraShot] + [CameraShot.FULL_SHOT]）→ 播完（一次性 =
 * vrmaFinished 翻沿；循环 = [loopPerformMs] 定时收束后 stopVrmaAnimation）→
 * 回双人同框（rig.restoreWideShot，经镜头导演下账保持签名一致）→
 * [com.neethu.orchestrator.talkshow.TalkShowEngine.notifyPerformFinished] 交还令牌。
 *
 * 失败纪律（§5.3「动画不存在时拒绝并记日志，不炸直播」）：表演者缺失/未就绪、
 * 动画路径不在 assets、vfx id 不在目录、起播异常——一律记日志跳过该动作，表演轮
 * 照常收尾（直接 notifyPerformFinished），绝不抛异常到引擎蹦床；VFX/机位缺失不
 * 阻塞动画，动画失败则后两者一并跳过。prop（灯牌/花束等配件）P0 不挂载——舞台
 * 自带桌麦（§3.1），礼物道具挂载是 P2 打磨项，此处只记日志。
 *
 * 时序护栏：完成监听必须先于 playVrmaAnimation 挂上（vrmaFinished 无 replay，
 * 倒序注册会漏掉超短动作的完成事件）；引擎侧另有 PERFORM_GUARD_MS=120s 护栏，
 * 回调丢失时强制收尾防令牌卡死。
 */
class GiftPerformer(
    /** VFX 目录查询的 assets 上下文（appContext，生命周期同宿主页面）。 */
    private val context: Context,
    private val rig: TalkShowRig,
    /**
     * loop=true 规则的表演时长（corelib 对循环剪辑不翻 vrmaFinished 翻沿，
     * AvatarRuntime.postAnimation 只在 isOneShotActive true→false 时上报；按此时长
     * stopVrmaAnimation 收束。取 10s：比引擎 120s 护栏短一个量级，观感一整段）。
     */
    private val loopPerformMs: Long = DEFAULT_LOOP_PERFORM_MS,
) : TalkShowPerformDirector {

    private val TAG = "GiftPerformer"

    /** 在途表演的完成监听任务（vrmaFinished 等待 / loop 定时收束）。 */
    private var activeJob: Job? = null

    /** 在途表演者句柄（onCancel 收束动作回 idle 用）。 */
    private var activeHandle: AvatarHandle? = null

    override fun onPerform(command: PerformCommand) {
        cancelWait()
        val epoch = rig.engine.state.value.epoch
        val part = rig.parts[command.performerId]
        val handle = part?.handle
        if (part == null || handle == null || !handle.isReady) {
            Log.e(TAG, "表演者 ${command.performerId} 缺失/未就绪，表演轮直接收尾")
            rig.engine.notifyPerformFinished(epoch, command.turnId)
            return
        }
        val animation = command.animation?.trim().orEmpty()
        if (animation.isEmpty()) {
            Log.w(TAG, "表演规则无动画（引擎只在 rule.animation != null 时进表演轮，异常配置），跳过动作")
            rig.engine.notifyPerformFinished(epoch, command.turnId)
            return
        }
        val loaded = runCatching { handle.loadVrmaAnimation(animation) }.getOrDefault(false)
        if (!loaded) {
            Log.w(TAG, "动画「$animation」加载失败（assets 缺文件/白名单校验不过），跳过动作，口播不受影响")
            rig.engine.notifyPerformFinished(epoch, command.turnId)
            return
        }
        // 先挂完成监听再起播（vrmaFinished 无 replay，倒序会漏事件）
        activeHandle = handle
        activeJob = rig.rigScope.launch {
            if (command.loop) {
                delay(loopPerformMs)
                runCatching { handle.stopVrmaAnimation(0.25f) }
            } else {
                handle.vrmaFinished.first() // 一次性剪辑播完（含淡出回 idle 的翻沿）
            }
            activeJob = null
            activeHandle = null
            rig.restoreWideShot()
            rig.engine.notifyPerformFinished(epoch, command.turnId)
        }
        val played = runCatching {
            handle.playVrmaAnimation(loop = command.loop, speed = 1f, fadeSeconds = 0.25f)
        }.isSuccess
        if (!played) {
            Log.w(TAG, "动画「$animation」起播失败，跳过动作")
            cancelWait()
            rig.engine.notifyPerformFinished(epoch, command.turnId)
            return
        }
        playVfx(command, part)
        // 表演者全身机位（§8「礼物表演」行：机位持续到表演收尾回 WIDE）
        rig.stage.setCameraShot(CameraShot.FULL_SHOT, handle)
    }

    override fun onCancel(reason: String) {
        val handle = activeHandle
        cancelWait()
        // 在途动作收束回 idle（暂停/停止/护栏超时）；令牌账目由引擎护栏处理
        if (handle != null) runCatching { handle.stopVrmaAnimation(0.25f) }
        Log.i(TAG, "表演取消（$reason）")
    }

    /** VFX 播放：id 不在目录（内置+sidecar）或起播失败只记日志跳过，不影响动画。 */
    private fun playVfx(command: PerformCommand, part: TalkShowRig.Part) {
        val vfxId = command.vfx?.trim().orEmpty()
        if (vfxId.isEmpty()) return
        val spec = runCatching { VfxCatalog.find(context, vfxId) }
            .onFailure { Log.w(TAG, "VFX 目录查询异常「$vfxId」: ${it.message}") }
            .getOrNull()
        if (spec == null) {
            Log.w(TAG, "VFX「$vfxId」不在特效目录（VfxPresets 内置 + assets/vfx/presets.json），跳过特效")
            return
        }
        // 锚点 = 表演者站位地面点（§3.1 站位世界坐标），特效随人不在舞台中心
        val anchor = VfxAnchor.World(part.spawnWorld[0], part.spawnWorld[1], part.spawnWorld[2])
        val played = runCatching { rig.stage.playVfx(spec, anchor) }
            .onFailure { Log.w(TAG, "VFX「$vfxId」起播异常: ${it.message}") }
            .getOrNull()
        if (played == null) Log.w(TAG, "VFX「$vfxId」未起播（渲染未就绪/批容量满），跳过特效")
    }

    private fun cancelWait() {
        activeJob?.cancel()
        activeJob = null
        activeHandle = null
    }

    companion object {
        /** loop=true 规则的表演收束时长（见主构造参数 KDoc）。 */
        const val DEFAULT_LOOP_PERFORM_MS = 10_000L
    }
}
