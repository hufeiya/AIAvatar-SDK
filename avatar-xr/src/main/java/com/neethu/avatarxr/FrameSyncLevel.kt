package com.neethu.avatarxr

/**
 * 跨上下文同步等级(docs/xr-openxr-feasibility.md §10 风险 2 的三级退路、§11
 * 待定 #4 定案第①级)。纯逻辑(可单测),不含线程/图形调用:
 *
 * - **第①级 [MAIN_FLUSH_AND_WAIT]**(默认):主线程 `flushAndWait` 硬等 GPU,
 *   XR 线程等主线程回调整体返回才 release 图像。S0 装机口径,行为逐位不变。
 * - **第②级 [XR_FENCE_WAIT]**:主线程 renderFrame 只做 CPU 段(beginFrame →
 *   render 左/右 → endFrame)立即返回;XR 线程在 release 图像前经
 *   [OpenXrHost.crossThreadGpuWaiter] 跨线程等 Filament 栅栏
 *   (`Engine.flushAndWait` = 驱动线程 glFinish + CPU Fence 条件等待——已核实
 *   filament 1.68.3 `FFence::wait` 为 condition_variable 机制,任意线程可等,
 *   `signalFence` 由驱动线程发出;GPU 完成保证与第①级相同)。
 *   主线程因此不被 GPU 硬等,可立刻跑下一帧的 tick/CPU。
 *
 * 是否把默认档位升到第②级由佩戴态 G5 分段真值决定(方案 §11 待定 #4;本轮
 * 无佩戴数据,默认保持第①级)。第②级的装配决策在 xrapp(XRFeatureFlags.
 * XR_FENCE_PIPELINE_LEVEL → XrBrainHost 装配桥),本类只做档位判定与降级
 * 说明,不持有线程。
 */
enum class FrameSyncLevel(val level: Int, val label: String) {
    /** 第①级:主线程 flushAndWait(S0 同步等级,默认档)。 */
    MAIN_FLUSH_AND_WAIT(1, "第①级(主线程 flushAndWait)"),

    /** 第②级:XR 线程等 Filament 栅栏,主线程先跑下一帧(§10 #2 退路②)。 */
    XR_FENCE_WAIT(2, "第②级(XR 线程等栅栏,主线程先跑下一帧)");

    companion object {
        /** 默认档位:第①级(S0 装机口径;升级由佩戴态 G5 实测决定)。 */
        val DEFAULT = MAIN_FLUSH_AND_WAIT

        /** 退路②文档原文的档位号。 */
        const val LEVEL_MAIN_FLUSH_AND_WAIT = 1
        const val LEVEL_XR_FENCE_WAIT = 2

        /**
         * 配置位 → 档位。未知值如实降回 [DEFAULT] 并给出原因(不静默——调用方
         * 必须把 [Decision.reason] 打进日志)。
         */
        fun fromConfig(configured: Int): Decision = when (configured) {
            LEVEL_MAIN_FLUSH_AND_WAIT -> Decision(MAIN_FLUSH_AND_WAIT, downgraded = false, reason = null)
            LEVEL_XR_FENCE_WAIT -> Decision(XR_FENCE_WAIT, downgraded = false, reason = null)
            else -> Decision(
                DEFAULT,
                downgraded = true,
                reason = "XR_FENCE_PIPELINE_LEVEL=$configured 不是 1/2,回落第①级",
            )
        }

        /** 档位判定结果([downgraded]=true 时 [reason] 必非 null)。 */
        data class Decision(
            val level: FrameSyncLevel,
            val downgraded: Boolean,
            val reason: String?,
        )
    }
}
