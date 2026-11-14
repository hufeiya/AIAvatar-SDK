package com.neethu.avatarcompanion.card

import com.neethu.avatarcompanion.ai.InMemorySharedPreferences
import com.neethu.orchestrator.card.Lorebook
import com.neethu.orchestrator.card.LorebookEntry
import com.neethu.orchestrator.card.LorebookParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 世界书库行为等价测试(计划 §4.2 四条语义中的三条,第四条见
 * CardBindingsTest.boundOrGlobal):
 * 1. 卡绑定 > 全局书优先级,且受总开关控制;
 * 2. 导入卡提取内嵌世界书并绑定;
 * 3. 删除关联书清理引用。
 * 另锁键名/索引格式(对象数组与旧版纯文件名数组兼容)与落盘回读。
 */
class LorebookLibraryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun prefs() = InMemorySharedPreferences()

    private fun dir(): File = tmp.newFolder("lorebooks")

    private fun library(prefs: InMemorySharedPreferences = prefs(), d: File = dir()) =
        LorebookLibrary(prefs, d)

    private fun entry(key: String, content: String = "「$key」的设定") =
        LorebookEntry(keys = listOf(key), content = content)

    /** ST World Info 独立导出形态的导入字节(entries 为 {id: {...}} 映射)。 */
    private fun stBytes(name: String, vararg entries: LorebookEntry): ByteArray =
        buildJsonObject {
            put("name", name)
            put("entries", buildJsonObject {
                entries.forEachIndexed { i, e ->
                    put(i.toString(), buildJsonObject {
                        put("key", buildJsonArray { e.keys.forEach { add(it) } })
                        put("content", e.content)
                        put("order", e.insertionOrder)
                    })
                }
            })
        }.toString().toByteArray()

    @Test
    fun `import - valid ST json persists with locked index format and readable file`() {
        val prefs = prefs()
        val d = dir()
        val lib = LorebookLibrary(prefs, d)

        val result = lib.import(stBytes("王国设定", entry("王冠"), entry("旧神")), "mybook.json")

        val e = (result as LibraryResult.Success).value
        assertEquals("mybook.json", e.fileName)
        assertEquals("imported", e.source)
        assertEquals(2, e.book.entries.size)
        // 索引格式锁:[{"file":..,"source":..}] 紧凑对象数组(原 org.json 同构)
        assertEquals("""[{"file":"mybook.json","source":"imported"}]""", prefs.map["lorebook_index"])
        // 落盘 schema 锁:name + entries(条目数组,CC 规范字段名),可被解析正本回读
        val root = Json.parseToJsonElement(File(d, e.fileName).readText()).jsonObject
        assertEquals(setOf("name", "entries"), root.keys)
        val item = (root["entries"] as JsonArray)[0].jsonObject
        assertEquals(
            setOf("keys", "secondary_keys", "content", "insertion_order", "constant",
                "selective", "case_sensitive", "enabled", "position", "comment"),
            item.keys,
        )
        val back = LorebookParser.parse(File(d, e.fileName).readText())
        assertNotNull(back)
        assertEquals("王国设定", back!!.name)
        assertEquals(2, back.entries.size)
    }

    @Test
    fun `import - garbage is ParseFailed and nothing persisted`() {
        val prefs = prefs()
        val d = dir()
        val lib = LorebookLibrary(prefs, d)

        assertEquals(LibraryResult.ParseFailed, lib.import("not json at all".toByteArray(), "x.json"))

        assertTrue(lib.entries.isEmpty())
        assertFalse(prefs.map.containsKey("lorebook_index"))
        assertTrue(d.listFiles().isNullOrEmpty())
    }

    @Test
    fun `importFromCard - extracts embedded book, saves with embedded source and binds card`() {
        val prefs = prefs()
        val lib = library(prefs = prefs)

        val e = lib.importFromCard("人物卡_ab12cd34.png", Lorebook("内嵌书", listOf(entry("王冠"))))

        // 语义 2:提取内嵌书并绑定;书文件名 = 卡文件名经旧 sanitize 正则(点号
        // 归下划线)+ .json 后缀,与原 save() 逐位一致
        assertNotNull(e)
        assertEquals("人物卡_ab12cd34_png.json", e!!.fileName)
        assertEquals("embedded", e.source)
        // 绑定持久化(键 lorebook_bindings,JSON = {卡文件名: 书文件名})
        assertEquals(
            """{"人物卡_ab12cd34.png":"人物卡_ab12cd34_png.json"}""",
            prefs.map["lorebook_bindings"],
        )
        assertEquals("人物卡_ab12cd34_png.json", lib.boundFile("人物卡_ab12cd34.png"))
        assertNull(lib.boundFile(null))
    }

    @Test
    fun `importFromCard - empty book returns null and saves nothing`() {
        val prefs = prefs()
        val lib = library(prefs = prefs)

        assertNull(lib.importFromCard("c.png", Lorebook("空书", emptyList())))
        assertTrue(lib.entries.isEmpty())
        assertFalse(prefs.map.containsKey("lorebook_bindings"))
    }

    @Test
    fun `card binding outranks global book`() {
        val lib = library()
        val globalBook = lib.import(stBytes("全局书", entry("大陆")), "global.json").getOrNull()!!.book
        val boundBook = lib.import(stBytes("卡书", entry("王冠")), "bound.json").getOrNull()!!.book
        lib.setGlobal("global.json")
        lib.bindCard("hero.png", "bound.json")

        // 语义 1:当前卡绑定 > 全局书
        assertEquals(boundBook, lib.activeBookFor("hero.png"))
        // 无绑定/别的卡 → 全局书;cardFile=null 只看全局
        assertEquals(globalBook, lib.activeBookFor("other.png"))
        assertEquals(globalBook, lib.activeBookFor(null))
    }

    @Test
    fun `stale binding pointing to missing book falls back to global`() {
        val prefs = prefs()
        val lib = library(prefs = prefs)
        val global = lib.import(stBytes("全局书", entry("大陆")), "global.json").getOrNull()!!
        lib.setGlobal("global.json")
        // 直接 seed 一个指向已消失文件的绑定
        prefs.map["lorebook_bindings"] = """{"hero.png":"ghost.json"}"""

        assertEquals(global.book, lib.activeBookFor("hero.png"))
        assertEquals(global.book, lib.injectionFor("hero.png", enabled = true))
    }

    @Test
    fun `master switch gates injection but not resolution`() {
        val prefs = prefs()
        val lib = library(prefs = prefs)
        val book = lib.import(stBytes("卡书", entry("王冠")), "b.json").getOrNull()!!.book
        lib.bindCard("hero.png", "b.json")

        // 开:生效书;关:注入决策为 null(解析本身不受开关影响)
        assertEquals(book, lib.injectionFor("hero.png", enabled = true))
        assertNull(lib.injectionFor("hero.png", enabled = false))
        assertTrue(lib.enabled)
        assertFalse(prefs.map.containsKey("lorebook_enabled")) // 初始值不落盘(默认开)

        lib.setEnabled(false)
        assertFalse(lib.enabled)
        assertEquals(false, prefs.map["lorebook_enabled"])
        assertNull(lib.injectionFor("hero.png"))
        // 总开关只关注入,不倒掉生效书解析
        assertEquals(book, lib.activeBookFor("hero.png"))
    }

    @Test
    fun `delete removes book and cleans binding and global references`() {
        val prefs = prefs()
        val d = dir()
        val lib = LorebookLibrary(prefs, d)
        lib.import(stBytes("共享书", entry("王冠")), "shared.json")
        lib.import(stBytes("其他书", entry("大陆")), "other.json")
        lib.bindCard("hero.png", "other.json")
        lib.bindCard("side.png", "shared.json")
        lib.setGlobal("shared.json")

        assertTrue(lib.delete("shared.json"))

        // 语义 4:文件删除 + 索引剔除 + 指向该书的绑定全部清理 + 全局位清除
        assertFalse(File(d, "shared.json").exists())
        assertEquals(listOf("other.json"), lib.entries.map { it.fileName })
        assertEquals("""[{"file":"other.json","source":"imported"}]""", prefs.map["lorebook_index"])
        assertEquals("""{"hero.png":"other.json"}""", prefs.map["lorebook_bindings"])
        assertNull(lib.boundFile("side.png"))
        assertNull(lib.globalFile)
        assertNull(lib.globalFileFlow.value)
        // 未知书删除 = false
        assertFalse(lib.delete("ghost.json"))
    }

    @Test
    fun `legacy index format - pure filename array reads with imported source`() {
        val prefs = prefs()
        val d = dir()
        File(d, "old.json").writeText(
            """{"name":"旧书","entries":[{"keys":["旧神"],"content":"旧神设定"}]}""",
        )
        prefs.map["lorebook_index"] = """["old.json"]"""

        val lib = LorebookLibrary(prefs, d)

        assertEquals(listOf("old.json"), lib.entries.map { it.fileName })
        assertEquals("imported", lib.entries.single().source)
        // 读路径不主动改写(等下一次 save/delete 时才落对象数组格式)
        assertEquals("""["old.json"]""", prefs.map["lorebook_index"])
    }

    @Test
    fun `cardBindingsFlow mirrors bind and unbind`() {
        val lib = library()
        lib.import(stBytes("书", entry("王冠")), "b.json").getOrNull()!!
        lib.bindCard("hero.png", "b.json")
        assertEquals(mapOf("hero.png" to "b.json"), lib.cardBindingsFlow.value)
        lib.bindCard("hero.png", null)
        assertTrue(lib.cardBindingsFlow.value.isEmpty())
    }
}
