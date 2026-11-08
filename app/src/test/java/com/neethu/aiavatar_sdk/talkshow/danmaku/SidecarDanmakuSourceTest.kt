package com.neethu.aiavatar_sdk.talkshow.danmaku

import com.neethu.orchestrator.talkshow.DanmakuEvent
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [SidecarDanmakuSource] 纯 JVM 单测（docs/talkshow-feasibility.md §6.3 路线 B）：
 * 只覆盖零副作用的纯函数（URL 升级、指数退避、行协议拆分）。
 * OkHttp WebSocket 的真实连接/断线重连属 §6.2 spike 式真机/联调验证，本轮未执行。
 */
class SidecarDanmakuSourceTest {

    @Test
    fun `toWsUrl upgrades http schemes and keeps ws schemes`() {
        assertEquals("ws://192.168.1.5:9000/stream", toWsUrl("http://192.168.1.5:9000/stream"))
        assertEquals("wss://example.com/stream", toWsUrl("https://example.com/stream"))
        assertEquals("ws://192.168.1.5:9000/stream", toWsUrl("ws://192.168.1.5:9000/stream"))
        assertEquals("wss://example.com", toWsUrl("wss://example.com"))
        assertEquals("ws://192.168.1.5:9000/stream", toWsUrl("192.168.1.5:9000/stream"))
    }

    @Test
    fun `backoff grows exponentially and caps at max`() {
        assertEquals(1_000L, backoffDelayMs(1, 1_000, 30_000))
        assertEquals(2_000L, backoffDelayMs(2, 1_000, 30_000))
        assertEquals(4_000L, backoffDelayMs(3, 1_000, 30_000))
        assertEquals(16_000L, backoffDelayMs(5, 1_000, 30_000))
        assertEquals(30_000L, backoffDelayMs(6, 1_000, 30_000))
        assertEquals(30_000L, backoffDelayMs(9, 1_000, 30_000))
        assertEquals(30_000L, backoffDelayMs(100, 1_000, 30_000))
        assertEquals(1_000L, backoffDelayMs(0, 1_000, 30_000))
    }

    @Test
    fun `parseSidecarLines splits one event per line and skips bad lines`() {
        val text = """
            {"type":"chat","user":"小明","text":"主播好"}

            {"type":"enter","user":"阿芳"}
            not json
            {"type":"follow","user":"阿芳"}
        """.trimIndent()
        assertEquals(
            listOf(
                DanmakuEvent.Chat("小明", "主播好"),
                DanmakuEvent.Enter("阿芳"),
                DanmakuEvent.Follow("阿芳"),
            ),
            parseSidecarLines(text),
        )
    }
}
