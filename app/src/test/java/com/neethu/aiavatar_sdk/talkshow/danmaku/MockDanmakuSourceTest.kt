package com.neethu.aiavatar_sdk.talkshow.danmaku

import com.neethu.orchestrator.talkshow.DanmakuEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [MockDanmakuSource] 纯 JVM 单测（docs/talkshow-feasibility.md §6.4 路线 C）：
 * loadJson 注入字面量脚本，runTest 虚拟时间推进断言时间轴节奏、取消与状态文案。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MockDanmakuSourceTest {

    /** 任务单/docs §6.4 的示例脚本原样。 */
    private val simJson = """
        {"events":[
          {"delayMs":0,"type":"chat","user":"小明","text":"主播好"},
          {"delayMs":3000,"type":"gift","user":"阿芳","gift":"嘉年华","count":1},
          {"type":"like","user":"阿芳","count":50},
          {"type":"follow","user":"阿芳"},
          {"type":"enter","user":"阿芳"}
        ]}
    """.trimIndent()

    private fun TestScope.collectInto(list: MutableList<DanmakuEvent>, source: DanmakuSource) {
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            source.events.collect { list += it }
        }
    }

    @Test
    fun `replays documented schema in timeline order`() = runTest {
        val source = MockDanmakuSource(backgroundScope) { simJson }
        val received = mutableListOf<DanmakuEvent>()
        collectInto(received, source)

        source.start(DanmakuOptions())
        runCurrent()
        assertEquals(
            listOf(
                DanmakuEvent.Chat("小明", "主播好"),
                DanmakuEvent.Like("阿芳", 50),
                DanmakuEvent.Follow("阿芳"),
                DanmakuEvent.Enter("阿芳"),
            ),
            received,
        )
        assertTrue(source.status.value.contains("模拟弹幕"))
        assertTrue(source.status.value.contains("回放 5 条"))

        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(5, received.size)
        assertEquals(DanmakuEvent.Gift("阿芳", "嘉年华", 1), received[4])

        advanceTimeBy(60_000)
        runCurrent()
        assertEquals("模拟弹幕：回放完成", source.status.value)
    }

    @Test
    fun `replay pacing follows delayMs offsets`() = runTest {
        val source = MockDanmakuSource(backgroundScope) {
            """{"events":[
                 {"delayMs":0,"type":"enter","user":"u"},
                 {"delayMs":1000,"type":"chat","user":"a","text":"x"},
                 {"delayMs":2500,"type":"like","user":"b","count":9},
                 {"delayMs":4000,"type":"follow","user":"c"}
               ]}"""
        }
        val received = mutableListOf<DanmakuEvent>()
        collectInto(received, source)

        source.start(DanmakuOptions())
        runCurrent()
        assertEquals(1, received.size)

        advanceTimeBy(999)
        runCurrent()
        assertEquals(1, received.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, received.size) // t = 1000

        advanceTimeBy(1_499)
        runCurrent()
        assertEquals(2, received.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(3, received.size) // t = 2500

        advanceTimeBy(1_500)
        runCurrent()
        assertEquals(4, received.size) // t = 4000
        assertEquals(DanmakuEvent.Follow("c"), received[3])
    }

    @Test
    fun `stop cancels pending replay and reports status`() = runTest {
        val source = MockDanmakuSource(backgroundScope) {
            """{"events":[
                 {"delayMs":0,"type":"enter","user":"u"},
                 {"delayMs":5000,"type":"follow","user":"v"}
               ]}"""
        }
        val received = mutableListOf<DanmakuEvent>()
        collectInto(received, source)

        source.start(DanmakuOptions())
        runCurrent()
        assertEquals(1, received.size)

        source.stop()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(1, received.size)
        assertEquals("模拟弹幕：已停止", source.status.value)
    }

    @Test
    fun `start again after completion restarts the whole timeline`() = runTest {
        val source = MockDanmakuSource(backgroundScope) {
            """{"events":[{"delayMs":0,"type":"enter","user":"u"},
                           {"delayMs":1000,"type":"follow","user":"v"}]}"""
        }
        val received = mutableListOf<DanmakuEvent>()
        collectInto(received, source)

        source.start(DanmakuOptions())
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(2, received.size)
        assertEquals("模拟弹幕：回放完成", source.status.value)

        source.start(DanmakuOptions())
        runCurrent()
        assertEquals(3, received.size)
        assertEquals(DanmakuEvent.Enter("u"), received[2])
        assertTrue(source.status.value.contains("回放 2 条"))
    }

    @Test
    fun `malformed script json reports status and emits nothing`() = runTest {
        val source = MockDanmakuSource(backgroundScope) { "{ not json" }
        val received = mutableListOf<DanmakuEvent>()
        collectInto(received, source)

        source.start(DanmakuOptions())
        runCurrent()
        assertTrue(source.status.value.startsWith("模拟弹幕：脚本无效"))
        assertTrue(received.isEmpty())
    }

    @Test
    fun `loadJson failure reports status and emits nothing`() = runTest {
        val source = MockDanmakuSource(backgroundScope) { throw IllegalStateException("boom") }
        val received = mutableListOf<DanmakuEvent>()
        collectInto(received, source)

        source.start(DanmakuOptions())
        runCurrent()
        assertTrue(source.status.value.contains("模拟弹幕：读取失败"))
        assertTrue(received.isEmpty())
    }

    @Test
    fun `invalid entries are skipped and counted in status`() = runTest {
        val source = MockDanmakuSource(backgroundScope) {
            """{"events":[{"type":"chat"},{"type":"nope","user":"u"},
                           {"type":"gift","user":"g","gift":"火箭"}]}"""
        }
        val received = mutableListOf<DanmakuEvent>()
        collectInto(received, source)

        source.start(DanmakuOptions())
        runCurrent()
        assertEquals(listOf(DanmakuEvent.Gift("g", "火箭", 1)), received)
        assertTrue(source.status.value.contains("回放 1 条"))
        assertTrue(source.status.value.contains("跳过 2 条非法条目"))
    }
}
