package com.neethu.aiavatar_sdk.talkshow.danmaku

import com.neethu.orchestrator.talkshow.DanmakuEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [DanmakuCodec] 纯 JVM 单测：mock 脚本 schema 与 sidecar 行协议共用的事件映射（docs §6.1 契约）。 */
class DanmakuCodecTest {

    /** 任务单/docs §6.4 给出的示例脚本原样：like/follow/enter 无 delayMs（缺省 0）。 */
    private val simJson = """
        {"events":[
          {"delayMs":0,"type":"chat","user":"小明","text":"主播好"},
          {"delayMs":3000,"type":"gift","user":"阿芳","gift":"嘉年华","count":1},
          {"type":"like","user":"阿芳","count":50},
          {"type":"follow","user":"阿芳"},
          {"type":"enter","user":"阿芳"}
        ]}
    """.trimIndent()

    @Test
    fun `maps all five documented event types`() {
        assertEquals(
            DanmakuEvent.Chat("小明", "主播好"),
            DanmakuCodec.parseLine("""{"type":"chat","user":"小明","text":"主播好"}"""),
        )
        assertEquals(
            DanmakuEvent.Like("阿芳", 50),
            DanmakuCodec.parseLine("""{"type":"like","user":"阿芳","count":50}"""),
        )
        assertEquals(
            DanmakuEvent.Gift("阿芳", "嘉年华", 1),
            DanmakuCodec.parseLine("""{"type":"gift","user":"阿芳","gift":"嘉年华","count":1}"""),
        )
        assertEquals(DanmakuEvent.Follow("阿芳"), DanmakuCodec.parseLine("""{"type":"follow","user":"阿芳"}"""))
        assertEquals(DanmakuEvent.Enter("阿芳"), DanmakuCodec.parseLine("""{"type":"enter","user":"阿芳"}"""))
    }

    @Test
    fun `count defaults to 1 and extra fields are ignored`() {
        assertEquals(
            DanmakuEvent.Gift("g", "火箭", 1),
            DanmakuCodec.parseLine("""{"type":"gift","user":"g","gift":"火箭","delayMs":123}"""),
        )
        assertEquals(DanmakuEvent.Like("l", 1), DanmakuCodec.parseLine("""{"type":"like","user":"l"}"""))
    }

    @Test
    fun `type matching is case insensitive`() {
        assertEquals(DanmakuEvent.Enter("u"), DanmakuCodec.parseLine("""{"type":"ENTER","user":"u"}"""))
    }

    @Test
    fun `drops blank malformed unknown and incomplete lines`() {
        assertNull(DanmakuCodec.parseLine("   "))
        assertNull(DanmakuCodec.parseLine("not json"))
        assertNull(DanmakuCodec.parseLine("[1,2]"))
        assertNull(DanmakuCodec.parseLine("""{"type":"unknown","user":"u"}"""))
        assertNull(DanmakuCodec.parseLine("""{"type":"chat","user":"u"}""")) // 缺 text
        assertNull(DanmakuCodec.parseLine("""{"type":"chat","text":"hi"}""")) // 缺 user
        assertNull(DanmakuCodec.parseLine("""{"type":"gift","user":"g"}""")) // 缺 gift 名
    }

    @Test
    fun `parseScript keeps file order and defaults delayMs to zero`() {
        val script = DanmakuCodec.parseScript(simJson)!!
        assertEquals(5, script.events.size)
        assertEquals(0, script.skipped)
        assertEquals(0L, script.events[0].delayMs)
        assertEquals(3000L, script.events[1].delayMs)
        assertEquals(0L, script.events[2].delayMs)
        assertEquals(DanmakuEvent.Chat("小明", "主播好"), script.events[0].event)
        assertEquals(DanmakuEvent.Gift("阿芳", "嘉年华", 1), script.events[1].event)
        assertEquals(DanmakuEvent.Enter("阿芳"), script.events[4].event)
    }

    @Test
    fun `parseScript counts skipped entries without dropping the rest`() {
        val script = DanmakuCodec.parseScript(
            """{"events":[
                 {"type":"chat"},
                 {"type":"nope","user":"u"},
                 "not-an-object",
                 {"type":"gift","user":"g","gift":"火箭"}
               ]}""",
        )!!
        assertEquals(1, script.events.size)
        assertEquals(3, script.skipped)
        assertEquals(DanmakuEvent.Gift("g", "火箭", 1), script.events[0].event)
    }

    @Test
    fun `parseScript returns null for non object or missing events array`() {
        assertNull(DanmakuCodec.parseScript("not json"))
        assertNull(DanmakuCodec.parseScript("""{"foo":1}"""))
        assertNull(DanmakuCodec.parseScript("""{"events":{"a":1}}"""))
    }

    @Test
    fun `parseScript with only invalid entries yields empty script`() {
        val script = DanmakuCodec.parseScript("""{"events":[{"type":"chat"}]}""")!!
        assertTrue(script.events.isEmpty())
        assertEquals(1, script.skipped)
    }
}
