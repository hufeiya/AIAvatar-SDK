package com.neethu.aiavatar_sdk.talkshow.danmaku

import com.neethu.orchestrator.talkshow.DanmakuEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * PC sidecar 弹幕源（docs/talkshow-feasibility.md §6.3 路线 B，侦察 verdict=no_go
 * 后的默认接入路线）。
 *
 * OkHttp WebSocket 连 [DanmakuOptions.sidecarUrl]（http(s):// 自动升级 ws(s)://，
 * 见 [toWsUrl]），PC 端把 [DanmakuEvent] 按「一行一事件 JSON」推送（字段与 mock
 * schema 相同，解析见 [DanmakuCodec.parseLine]，坏行静默丢弃不断流）。断开后按
 * §6.5「连不上自动指数退避重连」重试：1s 起步逐次翻倍、30s 封顶，连接成功即归零
 * （[backoffDelayMs]）；[status] 全程播报连接状态，横幅「弹幕链路断开」即 §6.3 的
 * 断线提示要求。roomUrl/wsUrl 为路线 A 预留字段，本源不消费。
 *
 * OkHttp 经 avatar-orchestrator → avatar-ai-adapter 的 api 链透传可用，本包零新增依赖。
 */
class SidecarDanmakuSource(
    /** 重连调度宿主作用域（生产侧 = 页面生命周期作用域；stop/销毁即全停）。 */
    private val scope: CoroutineScope,
    private val client: OkHttpClient = OkHttpClient(),
    private val baseReconnectDelayMs: Long = 1_000L,
    private val maxReconnectDelayMs: Long = 30_000L,
) : DanmakuSource {

    override val events: MutableSharedFlow<DanmakuEvent> =
        MutableSharedFlow(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    override val status: MutableStateFlow<String> = MutableStateFlow("")

    @Volatile
    private var stopped = true
    private var webSocket: WebSocket? = null
    private var reconnectJob: Job? = null

    @Volatile
    private var attempts = 0
    private var sessionUrl: String? = null
    private var sessionCookie: String? = null

    override suspend fun start(options: DanmakuOptions) {
        stop()
        val url = options.sidecarUrl.trim()
        if (url.isEmpty()) {
            status.value = "弹幕链路：sidecar 地址未配置"
            return
        }
        stopped = false
        attempts = 0
        sessionUrl = toWsUrl(url)
        sessionCookie = options.cookie.trim().takeIf { it.isNotEmpty() }
        connectNow()
    }

    override fun stop() {
        val wasActive = !stopped || webSocket != null || reconnectJob != null
        stopped = true
        reconnectJob?.cancel()
        reconnectJob = null
        webSocket?.cancel()
        webSocket = null
        if (wasActive) status.value = "弹幕链路：已停止"
    }

    private fun connectNow() {
        val url = sessionUrl ?: return
        status.value = "弹幕链路：连接中…"
        val request = Request.Builder()
            .url(url)
            .apply { sessionCookie?.let { header("Cookie", it) } }
            .build()
        webSocket = client.newWebSocket(request, listener)
    }

    private fun scheduleReconnect(reason: String) {
        if (stopped) return
        attempts++
        val delayMs = backoffDelayMs(attempts, baseReconnectDelayMs, maxReconnectDelayMs)
        status.value = "弹幕链路断开：$reason，${delayMs / 1000}s 后重连"
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            if (stopped) return@launch
            connectNow()
        }
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (stopped) return
            attempts = 0
            status.value = "弹幕链路：已连接 sidecar"
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            for (event in parseSidecarLines(text)) {
                events.tryEmit(event)
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            scheduleReconnect("对端关闭（code=$code）")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            scheduleReconnect(t.message ?: t::class.java.simpleName)
        }
    }
}

/** 行协议 → 事件列表：按行拆分（sidecar 一行一事件），空行/坏行静默跳过。 */
internal fun parseSidecarLines(text: String): List<DanmakuEvent> =
    text.lineSequence().mapNotNull { DanmakuCodec.parseLine(it) }.toList()

/**
 * sidecarUrl → WebSocket URL：http:// → ws://、https:// → wss://，已是 ws(s)://
 * 原样返回，裸 host:port 补 ws://（设置面板允许用户直接粘 HTTP 地址）。
 */
internal fun toWsUrl(url: String): String = when {
    url.startsWith("ws://", ignoreCase = true) || url.startsWith("wss://", ignoreCase = true) -> url
    url.startsWith("https://", ignoreCase = true) -> "wss://" + url.substring("https://".length)
    url.startsWith("http://", ignoreCase = true) -> "ws://" + url.substring("http://".length)
    else -> "ws://$url"
}

/**
 * 第 [attempt] 次重连的等待毫秒：baseMs 起步逐次翻倍、[maxMs] 封顶
 * （§6.5 指数退避；纯函数无随机抖动，保证单测可断言）。
 */
internal fun backoffDelayMs(attempt: Int, baseMs: Long, maxMs: Long): Long {
    var delayMs = baseMs.coerceAtLeast(1L)
    repeat((attempt - 1).coerceIn(0, 20)) {
        delayMs = (delayMs * 2).coerceAtMost(maxMs)
    }
    return delayMs.coerceAtMost(maxMs)
}
