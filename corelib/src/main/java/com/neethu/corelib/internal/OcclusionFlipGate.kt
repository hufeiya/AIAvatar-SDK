package com.neethu.corelib.internal

/**
 * 防遮挡翻转闸门（P2 真机验收修复，docs/prop-system-feasibility.md §7-P2 修复记录；
 * P1 单向化，docs/cinematic-camera-feasibility.md §6.2）：
 * 墙体 hide/show 翻转（RenderableManager layerMask/castShadows 位写）在「角色移动 +
 * 相机移动」窗口内会形成连续翻转风暴，而翻转是 P2 真机验收 3/3 崩溃（FEngine::loop
 * 线程 Filament PostconditionPanic→abort，签名指向 handle 生命周期检查）的唯一新增
 * 渲染突变——此前的所有验收（无翻转）零崩溃。
 *
 * P1 机理（单向化 + 每帧限流）：[flipsAllowed]=false（身体/相机运动窗口）不再冻结
 * 全部翻转，只冻结 **unhide**（含消抖计时）；**hide（消除遮挡方向）即时放行**——
 * 运动中挡住视线的墙立刻消失仍是正确观感，且单向化把翻转量砍半。另加每帧 ≤1 组
 * 翻转限流（[tryTakeFlip]，[update] 逐帧重置预算）防同帧多组翻转（P2 前科是
 * 「身体动+相机动窗口的双向翻转风暴」，限流把最坏情况从 N 组/帧压到 1 组/帧）。
 * unhide 仍只在视线几何完全静止的稳态发生（运动停止后再稳定 [settleSeconds]），
 * 观感等价（稳态机位才是剖切功能的服务对象）。
 *
 * 纯状态机，JVM 可测；dt 由调用方（渲染帧回调）喂入。
 */
internal class OcclusionFlipGate(private val settleSeconds: Float = DEFAULT_SETTLE_SECONDS) {

    companion object {
        /** 运动停止后到放行翻转的稳定窗（与 unhide 消抖同量级）。 */
        const val DEFAULT_SETTLE_SECONDS = 0.25f

        /** 每帧 ≤1 组翻转限流（§6.2；hide+unhide 合计，防同帧多组位写）。 */
        const val MAX_FLIPS_PER_FRAME = 1
    }

    /** 已连续静止的秒数；初始 = 已稳定（冷启动静态机位立即可用）。 */
    private var settledForSeconds: Float = Float.MAX_VALUE

    /** 当前帧剩余翻转预算（[update] 时重置）。 */
    private var frameFlipBudget: Int = MAX_FLIPS_PER_FRAME

    /** 当前是否放行 unhide（hide 不看此位，见头注单向化机理）。 */
    val flipsAllowed: Boolean get() = settledForSeconds >= settleSeconds

    /**
     * 每帧推进。[bodyMoving]=角色在动（走动/接触定姿过渡）；[cameraGliding]=相机
     * 过渡在飞（camera_shot glide steering）。任一为真即回到未稳定态（冻结 unhide）。
     * 同时重置本帧翻转预算。
     */
    fun update(bodyMoving: Boolean, cameraGliding: Boolean, dtSeconds: Float) {
        settledForSeconds = if (bodyMoving || cameraGliding) {
            0f
        } else {
            (settledForSeconds + dtSeconds.coerceAtLeast(0f)).coerceAtMost(settleSeconds)
        }
        frameFlipBudget = MAX_FLIPS_PER_FRAME
    }

    /**
     * 领取一次翻转额度（hide/unhide 通用）：预算尽返回 false（调用方跳过本次
     * 位写，留到下一帧）。每帧 ≤[MAX_FLIPS_PER_FRAME] 组。
     */
    fun tryTakeFlip(): Boolean {
        if (frameFlipBudget <= 0) return false
        frameFlipBudget--
        return true
    }

    /** 显式回到未稳定态（遮挡开关/场景切换等状态突变后调用）。 */
    fun reset() {
        settledForSeconds = 0f
    }
}
