package com.neethu.aiavatar_sdk.talkshow.danmaku

import com.neethu.orchestrator.talkshow.DanmakuEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Mock 弹幕源（docs/talkshow-feasibility.md §6.4 路线 C：测试基建，P1 第一步交付）。
 *
 * 读 `assets/talkshow/danmaku_sim.json` 时间轴脚本，[start] 后按 delayMs 绝对偏移
 * 回放进 [events]（顺序 = 文件顺序，时间对齐 = 绝对偏移，慢消费不拖累节奏）；
 * [stop] 或作用域取消即中止，可再次 start 重启整个时间轴。status 全程报「模拟弹幕」
 * 前缀文案。无网真机即可验收 §7/§8/§9 全部引擎逻辑。
 *
 * 解析与 Android 解耦：脚本内容由 [loadJson] 注入——生产侧从 assets 读字符串，
 * 纯 JVM 单测直接喂字面量；本类不 import android.*（[DanmakuCodec] 同款纪律）。
 */
class MockDanmakuSource(
    /** 回放协程的宿主作用域（生产侧 = 页面生命周期作用域；单测 = TestScope.backgroundScope）。 */
    private val scope: CoroutineScope,
    /** 脚本全文提供者；抛非取消异常时 status 报「读取失败」而不是崩。 */
    private val loadJson: suspend () -> String,
) : DanmakuSource {

    override val events: MutableSharedFlow<DanmakuEvent> =
        MutableSharedFlow(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    override val status: MutableStateFlow<String> = MutableStateFlow("")

    private var job: Job? = null

    override suspend fun start(options: DanmakuOptions) {
        stop()
        val text = try {
            loadJson()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (t: Throwable) {
            status.value = "模拟弹幕：读取失败（${t.message ?: t::class.java.simpleName}）"
            return
        }
        val script = DanmakuCodec.parseScript(text)
        when {
            script == null -> status.value = "模拟弹幕：脚本无效（顶层需为 {\"events\":[…]} 数组）"
            script.events.isEmpty() ->
                status.value = "模拟弹幕：脚本为空（跳过 ${script.skipped} 条非法条目）"
            else -> job = scope.launch { replay(script) }
        }
    }

    private suspend fun replay(script: DanmakuSimScript) {
        val skipped = if (script.skipped > 0) "（跳过 ${script.skipped} 条非法条目）" else ""
        status.value = "模拟弹幕：回放 ${script.events.size} 条$skipped"
        val horizonMs = script.events.maxOf { it.delayMs }
        coroutineScope {
            // 绝对偏移逐条并行回放：同一时刻的条目按文件顺序送达（launch 顺序即
            // 调度顺序），慢消费不拖累节奏（emit 走 DROP_OLDEST 不挂起）。
            script.events.forEach { entry ->
                launch {
                    delay(entry.delayMs)
                    events.emit(entry.event)
                }
            }
            // 完成态延后一拍（horizon+1ms）：全 0 偏移等「一拍放完」的脚本，
            // 「回放 N 条」状态在同拍 runCurrent 里仍可观测，时间轴整体走完
            // 才落「回放完成」。
            delay(horizonMs + 1)
        }
        status.value = "模拟弹幕：回放完成"
    }

    override fun stop() {
        val current = job ?: return
        job = null
        current.cancel()
        status.value = "模拟弹幕：已停止"
    }
}
