package com.neethu.aiavatar_xr

import android.content.SharedPreferences
import com.neethu.avatarcompanion.card.CardLibrary
import com.neethu.avatarcompanion.card.LorebookLibrary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

/**
 * 导入收件箱 + host 导入缝内容分流的纯 JVM 锁(分片4,评审#7 职责边界定案):
 * - inbox 文件面(临时目录注入,零 Android 依赖):大小上限拒绝留置、成功导入
 *   移 done/、防穿越名拒绝(safeFile 同款口径)、清单快照;
 * - 内容分流(先卡后书 + 双解析重叠判书 + SAF kind 直入)对拍
 *   CardLibraryTest/LorebookLibraryTest 的注入风格(mock prefs + temp dirs),
 *   直打 [XrCompanionHost.routeImport](纯 JVM 唯一分流正本)。三事实按评审
 *   定夺锁定:①顶层 name+entries 的 ST 书正本落书库不被吞成空壳卡;②真实卡
 *   仍落卡库且内嵌书提取自动绑定;③SAF kind 直入失败如实报错不静默跨类。
 *   另锁生效落点(评审修复:独立书导入落库即定生效,手机正本
 *   importLorebookBytes 同款)——有激活卡即绑卡、无卡设全局书,回显声明落点。
 *
 * 执行体接线(importInboxFile 的 IO 编排/importSafDocument 的 Uri 读)依赖
 * Android Context,归真机冒烟;本类只锁文件面与分流裁决。
 */
class XrImportInboxTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /**
     * JVM 内存 SharedPreferences 桩(与 avatar-companion 测试同款;嵌套类——
     * XrAiPrefsCompatTest 已占用同名的文件私有顶层级,避免重声明)。
     */
    private class MemPrefs : SharedPreferences {
        val map = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, Any?> = map.toMutableMap()
        override fun getString(key: String, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        private inner class EditorImpl : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false
            override fun putString(key: String, value: String?): SharedPreferences.Editor { pending[key] = value; return this }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor { pending[key] = values; return this }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor { pending[key] = value; return this }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor { pending[key] = value; return this }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor { pending[key] = value; return this }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor { pending[key] = value; return this }
            override fun remove(key: String): SharedPreferences.Editor { removals.add(key); return this }
            override fun clear(): SharedPreferences.Editor { clearAll = true; return this }
            override fun commit(): Boolean { applyNow(); return true }
            override fun apply() { applyNow() }
            private fun applyNow() {
                if (clearAll) map.clear()
                removals.forEach { map.remove(it) }
                pending.forEach { (k, v) -> if (v != null) map[k] = v else map.remove(k) }
            }
        }
    }

    // ── inbox 文件面 ─────────────────────────────────────────────────────────

    private fun newInbox(root: File = tmp.newFolder("import")) = XrImportInbox(root)

    @Test
    fun `oversize file rejected and left in place`() {
        val root = tmp.newFolder("import")
        val inbox = newInbox(root)
        // 稀疏文件(只 setLength 不写内容)越过 25MB 上限而不占测试内存/耗时
        val big = File(root, "big.png")
        RandomAccessFile(big, "rw").use { it.setLength(XrImportInbox.MAX_FILE_BYTES + 1) }
        assertEquals(25L, XrImportInbox.MAX_FILE_MB)

        // 超限文件仍出现在待导清单(用户看得见),但读取拒绝并留置
        assertTrue(inbox.snapshot().files.contains("big.png"))
        assertNull(inbox.read("big.png"))
        assertTrue(inbox.lastError!!.contains("25MB"))
        assertTrue(big.exists())
        // 不合法名之外的原因行:上限拒绝可见
        assertEquals(1, inbox.snapshot().files.size)
    }

    @Test
    fun `read success then moveToDone archives into done and clears pending`() {
        val root = tmp.newFolder("import")
        val inbox = newInbox(root)
        val content = """{"entries":{}}"""
        File(root, "a.json").writeText(content)

        val bytes = inbox.read("a.json")
        assertEquals(content.toByteArray().toList(), bytes!!.toList())
        assertTrue(inbox.moveToDone("a.json"))
        // 清单快照不再含已导文件;归档在 done/ 且字节原样
        assertEquals(emptyList<String>(), inbox.snapshot().files)
        assertTrue(inbox.lastError == null)
        val archived = File(root, "done/a.json")
        assertTrue(archived.exists())
        assertEquals(content, archived.readText())
        assertFalse(File(root, "a.json").exists())
    }

    @Test
    fun `moveToDone same name collision gets numeric suffix`() {
        val root = tmp.newFolder("import")
        val inbox = newInbox(root)
        File(root, "a.json").writeText("first")
        inbox.read("a.json")
        assertTrue(inbox.moveToDone("a.json"))
        File(root, "a.json").writeText("second")
        inbox.read("a.json")
        assertTrue(inbox.moveToDone("a.json"))
        assertTrue(File(root, "done/a.json").exists())
        assertTrue(File(root, "done/a(1).json").exists())
        assertEquals("second", File(root, "done/a(1).json").readText())
    }

    @Test
    fun `traversal names rejected on read and archive`() {
        val root = tmp.newFolder("import")
        val inbox = newInbox(root)
        File(root, "sub").mkdirs()
        File(root, "sub/b.png").writeBytes("inside".toByteArray())

        // 名含 / \ .. 一律拒(safeFile 同款口径);子目录内容不可达
        for (bad in listOf("../evil.png", "sub/b.png", "a\\b.png", "a..b.png", "")) {
            assertNull("应拒绝: '$bad'", inbox.read(bad))
            assertTrue(inbox.lastError!!.contains("防穿越") || inbox.lastError!!.contains("不合法"))
            assertFalse(inbox.moveToDone(bad))
        }
        // 子目录里的文件本体原样(留置语义,不删用户数据)
        assertTrue(File(root, "sub/b.png").exists())
        // 顶层没有的合法名:清单无此文件
        assertNull(inbox.read("ghost.png"))
        assertTrue(inbox.lastError!!.contains("待导清单无此文件"))
    }

    @Test
    fun `extension whitelist on read`() {
        val root = tmp.newFolder("import")
        val inbox = newInbox(root)
        File(root, "model.vrm").writeBytes("binary".toByteArray())
        // 白名单外扩展名不进清单
        assertEquals(emptyList<String>(), inbox.snapshot().files)
        assertNull(inbox.read("model.vrm"))
        assertTrue(inbox.lastError!!.contains("白名单"))
    }

    @Test
    fun `snapshot lists png json sorted and excludes done and other extensions`() {
        val root = tmp.newFolder("import")
        val inbox = newInbox(root)
        File(root, "b.PNG").writeBytes("x".toByteArray())   // 扩展名大小写不敏感
        File(root, "a.json").writeText("{}")
        File(root, "c.vrm").writeBytes("x".toByteArray())
        File(root, "note.txt").writeText("x")
        File(root, "sub").mkdirs()
        File(root, "sub/d.json").writeText("{}")            // 子目录不进清单
        val done = File(root, XrImportInbox.DONE_DIR_NAME).apply { mkdirs() }
        File(done, "old.json").writeText("{}")              // done/ 归档不进清单

        val snap = inbox.snapshot()
        assertEquals(root.absolutePath, snap.dir)
        assertEquals(listOf("a.json", "b.PNG"), snap.files)
    }

    // ── host 导入缝内容分流(routeImport;mock prefs + temp dirs 注入)──────────

    private fun newLibraries(): Pair<CardLibrary, LorebookLibrary> {
        val prefs = MemPrefs()
        return Pair(
            CardLibrary(prefs, tmp.newFolder("cards")),
            LorebookLibrary(prefs, tmp.newFolder("lorebooks")),
        )
    }

    /** V2 角色卡(可带内嵌书;字段集对拍 LorebookLibraryTest 的 CCv2 形态)。 */
    private fun cardBytes(name: String, embeddedBook: Boolean = false): ByteArray = buildString {
        append("""{"spec":"chara_card_v2","data":{"name":"$name","description":"d","first_mes":"hi"""")
        if (embeddedBook) {
            append(""","character_book":{"name":"内嵌书","entries":[""" +
                """{"keys":["王冠"],"content":"王国设定","insertion_order":10}]}""")
        }
        append("}}")
    }.toByteArray()

    /** ST World Info 独立导出形态(顶层 name+entries = LorebookLibraryTest.stBytes 同款)。 */
    private fun stBookBytes(name: String?): ByteArray = buildString {
        append("{")
        if (name != null) append(""""name":"$name",""")
        append(""""entries":{"0":{"key":["雨夜"],"content":"这座城市从不晴天","order":5}}""")
        append("}")
    }.toByteArray()

    @Test
    fun `inbox arbitration sends named st book to book library not swallowed as card`() {
        val (cards, lorebooks) = newLibraries()

        val route = XrCompanionHost.routeImport(
            stBookBytes("雨夜志"), "雨夜志.json", kindHint = null, cards, lorebooks)

        // 评审定夺三事实①:双解析重叠(顶层 name+entries)判书,不被空壳卡吞
        val imported = route as XrCompanionHost.ImportRoute.BookImported
        assertEquals(0, cards.cards.size)
        assertEquals(1, lorebooks.entries.size)
        assertEquals(imported.entry.fileName, lorebooks.entries.single().fileName)
        assertTrue(route.echo.contains("已导入世界书"))
        // 无激活卡 = 设全局书(手机正本 importLorebookBytes 同款),回显声明落点
        assertNull(imported.boundCardFile)
        assertEquals(imported.entry.fileName, lorebooks.globalFile)
        assertTrue(route.echo.contains("无激活卡,已设全局书"))
    }

    @Test
    fun `inbox arbitration falls back to book when card fields absent`() {
        val (cards, lorebooks) = newLibraries()

        // 无 name 的书 JSON:卡解析(ParseFailed)→ 落书(先卡后书的回退臂)
        val route = XrCompanionHost.routeImport(
            stBookBytes(null), "book.json", kindHint = null, cards, lorebooks)

        assertTrue(route is XrCompanionHost.ImportRoute.BookImported)
        assertEquals(0, cards.cards.size)
        assertEquals(1, lorebooks.entries.size)
        // 回退臂同样落全局书(导入即生效,不留零生效窗口)
        val imported = route as XrCompanionHost.ImportRoute.BookImported
        assertNull(imported.boundCardFile)
        assertEquals(imported.entry.fileName, lorebooks.globalFile)
    }

    @Test
    fun `book import with active card binds to it instead of global`() {
        val (cards, lorebooks) = newLibraries()

        // 先导入一张卡并激活(真实卡走 cardImported 臂落卡库;内嵌书缺省不提取)
        val cardRoute = XrCompanionHost.routeImport(
            cardBytes("星野"), "card.png", kindHint = null, cards, lorebooks)
        val card = (cardRoute as XrCompanionHost.ImportRoute.CardImported).entry
        cards.setActive(card.fileName)

        // 有激活卡:独立书导入即绑激活卡(手机正本 importLorebookBytes 同款
        // bindCard 臂),不占全局位
        val bookRoute = XrCompanionHost.routeImport(
            stBookBytes("雨夜志"), "雨夜志.json", kindHint = null, cards, lorebooks)

        val imported = bookRoute as XrCompanionHost.ImportRoute.BookImported
        assertEquals(card.fileName, imported.boundCardFile)
        assertEquals(imported.entry.fileName, lorebooks.boundFile(card.fileName))
        assertNull(lorebooks.globalFile)
        assertTrue(bookRoute.echo.contains("已绑定激活卡(${card.fileName})"))
    }

    @Test
    fun `saf book direct entry sets global when no active card`() {
        val (cards, lorebooks) = newLibraries()

        // SAF 直入臂与 inbox 仲裁臂同一生效语义:无激活卡 = 设全局书
        val route = XrCompanionHost.routeImport(
            stBookBytes("雨夜志"), "雨夜志.json", kindHint = XrImportKind.BOOK, cards, lorebooks)

        val imported = route as XrCompanionHost.ImportRoute.BookImported
        assertNull(imported.boundCardFile)
        assertEquals(imported.entry.fileName, lorebooks.globalFile)
        assertTrue(route.echo.contains("无激活卡,已设全局书"))
    }

    @Test
    fun `inbox arbitration keeps real card on card library with embedded book binding`() {
        val (cards, lorebooks) = newLibraries()

        // 评审定夺三事实②:真实卡(V2)落卡库,内嵌书提取并自动绑定该卡(OMate 同款)
        val route = XrCompanionHost.routeImport(
            cardBytes("星野", embeddedBook = true), "card.png", kindHint = null, cards, lorebooks)

        val imported = route as XrCompanionHost.ImportRoute.CardImported
        assertEquals(1, cards.cards.size)
        val entry = cards.cards.single()
        assertEquals(imported.entry.fileName, entry.fileName)
        assertNotNull(imported.embeddedBookFile)
        assertEquals(1, lorebooks.entries.size)
        assertEquals("embedded", lorebooks.entries.single().source)
        assertEquals(imported.embeddedBookFile, lorebooks.boundFile(entry.fileName))
        assertTrue(route.echo.contains("内嵌世界书已提取并绑定"))
    }

    @Test
    fun `saf kind direct entry fails honestly without cross fallback`() {
        val (cards, lorebooks) = newLibraries()

        // 评审定夺三事实③:kind = 用户意图,失败如实报错,不跨类静默兜底。
        // 直入臂的输入用「目标解析器真拒收」的形态(无 name 的书 JSON 卡解析
        // ParseFailed;卡字节无顶层 entries 书解析恒 null)。注:带顶层 name 的
        // ST 书经 CARD 直入会被卡解析器按 V1 平面形态收下——那是「只试卡」的
        // 固有边界(卡解析器自身接受),与 inbox 仲裁臂的判书例外不同臂,不锁。
        val cardRoute = XrCompanionHost.routeImport(
            stBookBytes(null), "x.json", kindHint = XrImportKind.CARD, cards, lorebooks)
        assertTrue(cardRoute is XrCompanionHost.ImportRoute.Failed)
        assertTrue(cardRoute.echo.contains("不是可解析的角色卡"))
        assertEquals(0, cards.cards.size)
        assertEquals(0, lorebooks.entries.size)

        val bookRoute = XrCompanionHost.routeImport(
            cardBytes("卡"), "x.png", kindHint = XrImportKind.BOOK, cards, lorebooks)
        assertTrue(bookRoute is XrCompanionHost.ImportRoute.Failed)
        assertTrue(bookRoute.echo.contains("不是可解析的世界书"))
        assertEquals(0, cards.cards.size)
        assertEquals(0, lorebooks.entries.size)
    }

    @Test
    fun `saf kind card direct entry imports card and extracts embedded book`() {
        val (cards, lorebooks) = newLibraries()

        val route = XrCompanionHost.routeImport(
            cardBytes("星野", embeddedBook = true), "card.png",
            kindHint = XrImportKind.CARD, cards, lorebooks)

        val imported = route as XrCompanionHost.ImportRoute.CardImported
        assertEquals(1, cards.cards.size)
        assertNotNull(imported.embeddedBookFile)
        assertEquals(imported.embeddedBookFile, lorebooks.boundFile(cards.cards.single().fileName))
    }

    @Test
    fun `inbox arbitration rejects bytes that parse as neither card nor book`() {
        val (cards, lorebooks) = newLibraries()

        val route = XrCompanionHost.routeImport(
            "hello world".toByteArray(), "x.txt", kindHint = null, cards, lorebooks)

        assertTrue(route is XrCompanionHost.ImportRoute.Failed)
        assertTrue(route.echo.contains("角色卡或世界书"))
        assertEquals(0, cards.cards.size)
        assertEquals(0, lorebooks.entries.size)
    }
}
