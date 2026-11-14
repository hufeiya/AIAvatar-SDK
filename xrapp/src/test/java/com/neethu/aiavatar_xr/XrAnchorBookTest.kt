package com.neethu.aiavatar_xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用户命名空间锚点书纯 JVM 锁(docs/xr-openxr-feasibility.md §6 P2「用户命名
 * 空间锚点,进 move_to 枚举」):存(覆盖/拒绝分支)、列出、解析(大小写不敏感)、
 * 删除、JSON 快照往返与坏快照容错、持久化回调时机。
 */
class XrAnchorBookTest {

    /** 内存持久化收口:记录每次回调的快照(断言时机与内容)。 */
    private class Capture {
        val snapshots = mutableListOf<String>()
        val book: XrAnchorBook = XrAnchorBook(null) { snapshots.add(it) }
    }

    // ── 存/解析/列出 ─────────────────────────────────────────────────────────

    @Test
    fun `save and resolve roundtrip with insertion order`() {
        val cap = Capture()
        assertTrue(cap.book.save("客厅", 0.5f, -1.2f) is XrAnchorBook.SaveResult.Saved)
        assertTrue(cap.book.save("书桌", -0.3f, -2.8f) is XrAnchorBook.SaveResult.Saved)
        assertEquals(2, cap.book.size)
        assertEquals(listOf("客厅", "书桌"), cap.book.enumChoices())
        val a = cap.book.resolve("客厅")!!
        assertEquals("客厅", a.name)
        assertEquals(0.5f, a.xStageMeters, 1e-6f)
        assertEquals(-1.2f, a.zStageMeters, 1e-6f)
        assertNull(cap.book.resolve("卧室"))
    }

    @Test
    fun `save rejects blank and overlong names`() {
        val cap = Capture()
        assertEquals(XrAnchorBook.SaveResult.InvalidName, cap.book.save("   ", 0f, 0f))
        assertEquals(
            XrAnchorBook.SaveResult.InvalidName,
            cap.book.save("x".repeat(XrAnchorBook.MAX_NAME_CHARS + 1), 0f, 0f),
        )
        // 边界:恰好上限长度通过(且产生唯一一次持久化回调)
        assertTrue(
            cap.book.save("x".repeat(XrAnchorBook.MAX_NAME_CHARS), 0f, 0f)
                is XrAnchorBook.SaveResult.Saved,
        )
        assertEquals(1, cap.snapshots.size)
    }

    @Test
    fun `save rejects reserved pseudo anchor user case-insensitively`() {
        val cap = Capture()
        assertEquals(XrAnchorBook.SaveResult.ReservedName, cap.book.save("user", 0f, 0f))
        assertEquals(XrAnchorBook.SaveResult.ReservedName, cap.book.save("USER", 1f, 2f))
        assertTrue(cap.snapshots.isEmpty())
    }

    @Test
    fun `save rejects non finite coords`() {
        val cap = Capture()
        assertEquals(XrAnchorBook.SaveResult.InvalidCoords, cap.book.save("a", Float.NaN, 0f))
        assertEquals(XrAnchorBook.SaveResult.InvalidCoords, cap.book.save("a", 0f, Float.POSITIVE_INFINITY))
        assertTrue(cap.snapshots.isEmpty())
    }

    @Test
    fun `overwrite same name keeps display and sets replaced`() {
        val cap = Capture()
        cap.book.save("Sofa", 1f, 2f)
        val r = cap.book.save(" sofa ", 3f, 4f) as XrAnchorBook.SaveResult.Saved
        assertTrue(r.replaced)
        assertEquals("Sofa", r.anchor.name)   // 展示名保留首次写法
        assertEquals(3f, r.anchor.xStageMeters, 1e-6f)
        assertEquals(1, cap.book.size)
        // 大小写不敏感解析落到同一锚点
        assertEquals(3f, cap.book.resolve("SOFA")!!.xStageMeters, 1e-6f)
    }

    @Test
    fun `book full rejects beyond cap and frees after remove`() {
        val cap = Capture()
        for (i in 0 until XrAnchorBook.MAX_ANCHORS) {
            assertTrue(cap.book.save("锚点$i", i.toFloat(), 0f) is XrAnchorBook.SaveResult.Saved)
        }
        assertEquals(XrAnchorBook.SaveResult.BookFull, cap.book.save("新地方", 9f, 9f))
        // 覆盖已有名字不受上限影响
        assertTrue(cap.book.save("锚点0", 99f, 0f) is XrAnchorBook.SaveResult.Saved)
        assertTrue(cap.book.remove("锚点0"))
        assertTrue(cap.book.save("新地方", 9f, 9f) is XrAnchorBook.SaveResult.Saved)
    }

    // ── 删除 ─────────────────────────────────────────────────────────────────

    @Test
    fun `remove trims and is case insensitive`() {
        val cap = Capture()
        cap.book.save("书桌", 1f, 1f)
        assertTrue(cap.book.remove("  书桌 "))
        assertFalse(cap.book.remove("书桌"))       // 已删
        assertFalse(cap.book.remove("不存在的"))
        assertEquals(2, cap.snapshots.size)   // 只有 存+删 两次变更回调
    }

    // ── 快照往返与坏快照容错 ─────────────────────────────────────────────────

    @Test
    fun `encode decode roundtrip preserves entries and order`() {
        val cap = Capture()
        cap.book.save("客厅", 0.5f, -1.2f)
        cap.book.save("Desk 2", -0.3f, -2.8f)
        val json = cap.snapshots.last()
        val reborn = XrAnchorBook(json) { }
        assertEquals(cap.book.entries, reborn.entries)
        assertEquals(cap.book.enumChoices(), reborn.enumChoices())
    }

    @Test
    fun `corrupt snapshot decodes to empty book without throwing`() {
        for (bad in listOf("not json", "{\"anchors\":", "", "  ", "{\"v\":1}", "{\"anchors\":[3]}")) {
            val b = XrAnchorBook(bad) { }
            assertEquals("bad=$bad", 0, b.size)
        }
    }

    @Test
    fun `decode skips malformed entries and keeps good ones`() {
        val tooLong = "x".repeat(XrAnchorBook.MAX_NAME_CHARS + 1)
        val json = """
            {"v":1,"anchors":[
              {"name":"好锚点","x":1.5,"z":-2.5},
              {"name":"","x":1.0,"z":1.0},
              {"name":"缺z","x":1.0},
              {"name":"NaN","x":"NaN","z":0.0},
              {"name":"user","x":0.0,"z":0.0},
              {"name":"$tooLong","x":0.0,"z":0.0},
              42
            ]}
        """.trimIndent()
        val b = XrAnchorBook(json) { }
        assertEquals(1, b.size)
        assertEquals("好锚点", b.entries.single().name)
    }

    @Test
    fun `float coords survive snapshot roundtrip exactly`() {
        val cap = Capture()
        val x = -0.1234567f
        val z = 98.76543f
        cap.book.save("精度", x, z)
        val reborn = XrAnchorBook(cap.snapshots.last()) { }
        val a = reborn.resolve("精度")!!
        assertEquals(x, a.xStageMeters, 0f)
        assertEquals(z, a.zStageMeters, 0f)
    }

    // ── 持久化回调时机 ────────────────────────────────────────────────────────

    @Test
    fun `persist fires on every mutation with parseable snapshot`() {
        val cap = Capture()
        cap.book.save("a", 0f, 0f)
        cap.book.save("b", 1f, 1f)
        cap.book.remove("a")
        assertEquals(3, cap.snapshots.size)
        assertTrue(cap.snapshots[2].contains("\"b\""))
        assertFalse(cap.snapshots[2].contains("\"a\""))
    }
}
