package com.neethu.aiavatar_xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 字幕/聊天面板纯 JVM 文本模型单测(docs/xr-openxr-feasibility.md §6 P2 表
 * 「字幕/聊天面板」;模型供 xrapp SubtitlePanel 的 Canvas 绘制消费)。
 * 覆盖:行序列/滚出、空白忽略、trim、去重、截断、状态行、version 单调性、
 * Config 校验。纯 JVM,无 Android 依赖。
 */
class SubtitleTranscriptTest {

    @Test fun addUserProducesUserLineInOrder() {
        val t = SubtitleTranscript()
        t.addUser("你好")
        val ls = t.lines()
        assertEquals(1, ls.size)
        assertEquals(SubtitleTranscript.Speaker.USER, ls[0].speaker)
        assertEquals("你好", ls[0].text)
    }

    @Test fun interleavedSpeakersKeepChronologicalOrder() {
        val t = SubtitleTranscript()
        t.addUser("今天天气怎么样?")
        t.addAssistant("今天晴,适合出门。")
        t.addUser("那下午呢?")
        val ls = t.lines()
        assertEquals(3, ls.size)
        assertEquals(listOf(
            SubtitleTranscript.Speaker.USER,
            SubtitleTranscript.Speaker.ASSISTANT,
            SubtitleTranscript.Speaker.USER,
        ), ls.map { it.speaker })
        assertEquals("今天天气怎么样?", ls[0].text)
        assertEquals("那下午呢?", ls[2].text)
    }

    @Test fun blankTextIgnoredWithoutVersionBump() {
        val t = SubtitleTranscript()
        t.addUser("   ")
        t.addAssistant("")
        assertEquals(0, t.lines().size)
        assertEquals(0L, t.version())
    }

    @Test fun textIsTrimmed() {
        val t = SubtitleTranscript()
        t.addUser("  你好 \n")
        assertEquals("你好", t.lines().single().text)
    }

    @Test fun overflowDropsOldestKeepsNewestMaxLines() {
        val t = SubtitleTranscript(SubtitleTranscript.Config(maxLines = 3))
        for (i in 1..5) t.addAssistant("句$i")
        val ls = t.lines()
        assertEquals(3, ls.size)
        assertEquals("句3", ls[0].text)
        assertEquals("句4", ls[1].text)
        assertEquals("句5", ls[2].text)
    }

    @Test fun consecutiveDuplicateSameSpeakerSkipped() {
        val t = SubtitleTranscript()
        val v0 = t.version()
        t.addAssistant("同一句")
        val v1 = t.version()
        t.addAssistant("同一句")  // 事件重放:去重,不滚不重画
        assertEquals(1, t.lines().size)
        assertEquals(v1, t.version())
        assertTrue(v1 > v0)
    }

    @Test fun sameTextDifferentSpeakerNotSkipped() {
        val t = SubtitleTranscript()
        t.addUser("好")
        t.addAssistant("好")
        assertEquals(2, t.lines().size)
    }

    @Test fun longTextCappedWithEllipsisSuffix() {
        val t = SubtitleTranscript(SubtitleTranscript.Config(maxTextChars = 20))
        t.addAssistant("一二三四五六七八九十一二三四五六七八九十一二三四五六七八九十")
        val text = t.lines().single().text
        assertEquals(21, text.length)
        assertTrue("截断后必须以省略号收尾", text.endsWith("…"))
    }

    @Test fun shortTextNotCapped() {
        val t = SubtitleTranscript(SubtitleTranscript.Config(maxTextChars = 20))
        t.addAssistant("短句")
        assertEquals("短句", t.lines().single().text)
    }

    @Test fun statusSetClearBumpsVersionAndStaysOutOfHistory() {
        val t = SubtitleTranscript()
        t.addUser("问")
        val v0 = t.version()
        t.setStatus("正在聆听…")
        assertEquals(v0 + 1, t.version())
        assertEquals("正在聆听…", t.status())
        assertTrue(t.lines().all { it.speaker != SubtitleTranscript.Speaker.SYSTEM })
        t.setStatus("正在聆听…")  // 同值不翻 version
        assertEquals(v0 + 1, t.version())
        t.setStatus(null)
        assertNull(t.status())
        t.setStatus("   ")  // 空白等价 null,不翻 version
        assertNull(t.status())
        assertEquals(v0 + 2, t.version())
    }

    @Test fun statusBlankNormalizedToNull() {
        val t = SubtitleTranscript()
        t.setStatus("  识别中 ")
        assertEquals("识别中", t.status())
    }

    @Test fun clearEmptiesHistoryAndStatus() {
        val t = SubtitleTranscript()
        t.addUser("问")
        t.setStatus("思考中…")
        val v0 = t.version()
        t.clear()
        assertEquals(0, t.lines().size)
        assertNull(t.status())
        assertEquals(v0 + 1, t.version())
    }

    @Test fun versionStrictlyMonotonicAcrossMutations() {
        val t = SubtitleTranscript()
        var last = t.version()
        val mutations: () -> Unit = {
            t.addUser("a")
            t.addAssistant("b")
            t.setStatus("s")
            t.setStatus(null)
            t.addUser("c")
            t.clear()
        }
        mutations()
        assertTrue("version 必须单调递增", t.version() > last)
        last = t.version()
        mutations()
        assertTrue(t.version() > last)
    }

    @Test fun configValidation() {
        assertThrows(IllegalArgumentException::class.java) {
            SubtitleTranscript.Config(maxLines = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SubtitleTranscript.Config(maxLines = 13)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SubtitleTranscript.Config(maxTextChars = 19)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SubtitleTranscript.Config(maxTextChars = 4001)
        }
        // 合法边界
        SubtitleTranscript.Config(maxLines = 1, maxTextChars = 20)
        SubtitleTranscript.Config(maxLines = 12, maxTextChars = 4000)
        assertFalse(SubtitleTranscript.Config.DEFAULT.maxLines <= 0)
    }
}
