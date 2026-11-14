package com.neethu.avatarcompanion.card

import com.neethu.avatarcompanion.ai.InMemorySharedPreferences
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 人物卡库行为等价测试(计划 §4.2「仍使用原有文件名、索引和绑定」):键名
 * ai_cards/ai_active_card、索引格式(纯文件名字符串数组)、卡字节落盘不重写、
 * 启动索引-磁盘互校自愈,以及成功/缺文件/解析失败结果类型。
 */
class CardLibraryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun prefs() = InMemorySharedPreferences()

    private fun cardsDir(): File = tmp.newFolder("cards")

    private fun cardBytes(name: String) =
        """{"name":"$name","description":"原始字节测试"}""".toByteArray()

    @Test
    fun `import bytes success - verbatim bytes, index format locked, flow updated`() {
        val prefs = prefs()
        val lib = CardLibrary(prefs, cardsDir())
        val bytes = cardBytes("测试卡")

        val result = lib.importBytes(bytes)

        val entry = (result as LibraryResult.Success).value
        assertEquals("测试卡", entry.card.name)
        // 卡字节不重写:落盘 bytes 与导入 bytes 逐位一致
        assertArrayEquals(bytes, lib.bytes(entry.fileName))
        // 索引格式锁:ai_cards = 纯文件名字符串数组(原 org.json 紧凑输出同构)
        assertEquals("""["${entry.fileName}"]""", prefs.map["ai_cards"])
        // 激活位不因导入变化
        assertNull(prefs.map["ai_active_card"])
        assertEquals(listOf(entry.fileName), lib.cardsFlow.value.map { it.fileName })
        assertNull(lib.activeFileFlow.value)
    }

    @Test
    fun `import bytes parse failure - ParseFailed and nothing persisted`() {
        val prefs = prefs()
        val dir = cardsDir()
        val lib = CardLibrary(prefs, dir)

        val result = lib.importBytes("definitely not a character card".toByteArray())

        assertEquals(LibraryResult.ParseFailed, result)
        assertTrue(lib.cards.isEmpty())
        // 启动空索引不回写(原实现语义):首次成功导入才落 ai_cards
        assertFalse(prefs.map.containsKey("ai_cards"))
        // store.save 失败不落盘
        assertTrue(dir.listFiles().isNullOrEmpty())
    }

    @Test
    fun `startup reconciles index with disk - stale names pruned and index rewritten`() {
        val prefs = prefs()
        val dir = cardsDir()
        val first = CardLibrary(prefs, dir)
        val a = first.importBytes(cardBytes("卡A")).getOrNull()!!
        val b = first.importBytes(cardBytes("卡B")).getOrNull()!!

        // 模拟文件被手动删/索引被写坏:塞一个不存在的文件名
        prefs.map["ai_cards"] = """["ghost.png","${a.fileName}","${b.fileName}"]"""
        File(dir, "ghost.png").let { /* 确实不存在 */ }

        val second = CardLibrary(prefs, dir)

        assertEquals(listOf(a.fileName, b.fileName), second.cards.map { it.fileName })
        assertEquals("""["${a.fileName}","${b.fileName}"]""", prefs.map["ai_cards"])
    }

    @Test
    fun `corrupt index json - tolerated as empty, stored files kept on disk`() {
        val prefs = prefs()
        val dir = cardsDir()
        val lib = CardLibrary(prefs, dir)
        val a = lib.importBytes(cardBytes("卡A")).getOrNull()!!

        prefs.map["ai_cards"] = "{not json"

        val second = CardLibrary(prefs, dir)
        assertTrue(second.cards.isEmpty())
        // 文件本体保留(自愈只修索引,不删用户数据)
        assertTrue(File(dir, a.fileName).exists())
    }

    @Test
    fun `setActive persists to ai_active_card and clears with null`() {
        val prefs = prefs()
        val lib = CardLibrary(prefs, cardsDir())
        val a = lib.importBytes(cardBytes("卡A")).getOrNull()!!

        lib.setActive(a.fileName)
        assertEquals(a.fileName, prefs.map["ai_active_card"])
        assertEquals(a.fileName, lib.activeFile)

        lib.setActive(null)
        assertFalse(prefs.map.containsKey("ai_active_card"))
        assertNull(lib.activeFile)
    }

    @Test
    fun `delete removes file index entry and clears active when active`() {
        val prefs = prefs()
        val dir = cardsDir()
        val lib = CardLibrary(prefs, dir)
        val a = lib.importBytes(cardBytes("卡A")).getOrNull()!!
        val b = lib.importBytes(cardBytes("卡B")).getOrNull()!!
        lib.setActive(a.fileName)

        assertTrue(lib.delete(a.fileName))
        assertFalse(File(dir, a.fileName).exists())
        assertEquals(listOf(b.fileName), lib.cards.map { it.fileName })
        assertEquals("""["${b.fileName}"]""", prefs.map["ai_cards"])
        assertNull(lib.activeFile)
        // 未知文件删除 = false,无副作用
        assertFalse(lib.delete("ghost.png"))
        assertEquals(listOf(b.fileName), lib.cards.map { it.fileName })
    }

    @Test
    fun `bytes of missing file is null`() {
        assertNull(CardLibrary(prefs(), cardsDir()).bytes("nope.png"))
    }
}
