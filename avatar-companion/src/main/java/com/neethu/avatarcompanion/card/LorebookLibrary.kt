package com.neethu.avatarcompanion.card

import android.content.Context
import android.content.SharedPreferences
import com.neethu.orchestrator.card.Lorebook
import com.neethu.orchestrator.card.LorebookParser
import com.neethu.orchestrator.session.AvatarSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File

private const val KEY_LOREBOOK_INDEX = "lorebook_index"
private const val KEY_LOREBOOK_BINDINGS = "lorebook_bindings"
private const val KEY_LOREBOOK_GLOBAL = "lorebook_global"
private const val KEY_LOREBOOK_ENABLED = "lorebook_enabled"

/**
 * 世界书库(酒馆 P1-1,docs/tavern-companion-feasibility.md;自 :app
 * LorebookLibrary.kt 迁入,docs/xr-app-feature-port-plan.md §4.2):书 JSON
 * 落盘 `filesDir/lorebooks/`,索引/卡绑定/全局书/开关持久化到 demo_settings
 * (`lorebook_index` / `lorebook_bindings` / `lorebook_global` /
 * `lorebook_enabled`,键名与存储格式不变)。
 *
 * 生效优先级([activeBookFor]):**当前卡绑定 > 全局书**。卡导入时自动提取
 * 内嵌 `character_book`(OMate 同款行为,[importFromCard])并落库绑定该卡;
 * 独立 ST World Info JSON 经 [import] 落库,可设全局或绑定当前卡。总开关
 * 闸门在注入侧(规则面 [injectionFor];AvatarSession.kt 的 lorebookEnabled
 * 分支为会话侧落点)。
 *
 * 索引与磁盘互为校对(与 [CardLibrary] 同语义):启动时逐个重解析,缺失/
 * 损坏条目自动剔除并回写。
 *
 * 状态暴露:[entriesFlow] / [cardBindingsFlow] / [globalFileFlow] /
 * [enabledFlow] 以 StateFlow 给出(同步读写语义与原属性一致)。
 */
class LorebookLibrary(
    /** 存储缝:直接给 prefs + 书目录(JVM 单测可注入);宿主用 secondary 构造。 */
    private val prefs: SharedPreferences,
    private val dir: File,
) {

    /** 宿主构造:`LorebookLibrary(context)`,prefs 文件 = [DEMO_PREFS_FILE]。 */
    constructor(context: Context, prefsName: String = DEMO_PREFS_FILE) : this(
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE),
        File(context.filesDir, "lorebooks"),
    )

    /** 世界书库的一个条目:落盘文件名 + 解析产物 + 来源。 */
    data class Entry(
        val fileName: String,
        val book: Lorebook,
        /** 来源:`embedded`(卡导入自动提取)或 `imported`(用户 SAF 导入)。 */
        val source: String,
    )

    // ⚠ 声明顺序即初始化顺序:_entries 的 loadEntries() 反推书来源时要读
    // bindings,必须先于 entries 初始化(真机踩过:顺序颠倒=启动 NPE 闪退)。
    private val _cardBindings = MutableStateFlow(loadBindings())

    /** 当前卡文件名 → 书文件名 的状态流。 */
    val cardBindingsFlow: StateFlow<Map<String, String>> = _cardBindings.asStateFlow()

    private val _entries = MutableStateFlow(loadEntries())

    /** 已导入世界书的状态流。 */
    val entriesFlow: StateFlow<List<Entry>> = _entries.asStateFlow()

    /** 已导入的世界书。 */
    val entries: List<Entry> get() = _entries.value

    private val _globalFile = MutableStateFlow(prefs.getString(KEY_LOREBOOK_GLOBAL, null))

    /** 全局书文件名的状态流;null = 未设。 */
    val globalFileFlow: StateFlow<String?> = _globalFile.asStateFlow()

    /** 全局书文件名;null = 未设。 */
    val globalFile: String? get() = _globalFile.value

    private val _enabled = MutableStateFlow(prefs.getBoolean(KEY_LOREBOOK_ENABLED, true))

    /** 世界书总开关的状态流(默认开)。 */
    val enabledFlow: StateFlow<Boolean> = _enabled.asStateFlow()

    /** 世界书总开关(默认开)。 */
    val enabled: Boolean get() = _enabled.value

    fun setEnabled(value: Boolean) {
        _enabled.value = value
        prefs.edit().putBoolean(KEY_LOREBOOK_ENABLED, value).apply()
    }

    /**
     * 导入一份独立世界书 JSON(ST World Info 导出格式)。
     * [LibraryResult.ParseFailed] = 不可解析/不是世界书(含落盘写失败这一
     * 罕见路径,原实现同归 null)。
     */
    fun import(bytes: ByteArray, suggestedName: String?): LibraryResult<Entry> {
        val book = LorebookParser.parse(String(bytes, Charsets.UTF_8))
            ?: return LibraryResult.ParseFailed
        val entry = save(book, source = "imported", suggestedName)
            ?: return LibraryResult.ParseFailed
        return LibraryResult.Success(entry)
    }

    /**
     * 卡导入自动提取内嵌书(OMate 同款行为):书落库并绑定该卡。
     * @return 条目;null = 卡不带书(空书不算失败,不落库)。
     */
    fun importFromCard(cardFile: String, book: Lorebook): Entry? {
        if (book.entries.isEmpty()) return null
        val entry = save(book, source = "embedded", suggestedName = cardFile) ?: return null
        bindCard(cardFile, entry.fileName)
        return entry
    }

    /** 当前卡绑定书(null = 未绑定)。 */
    fun boundFile(cardFile: String?): String? = cardFile?.let { _cardBindings.value[it] }

    /** 设置当前卡的书绑定;null = 解绑。 */
    fun bindCard(cardFile: String, bookFile: String?) {
        val map = _cardBindings.value.toMutableMap()
        if (bookFile == null) map.remove(cardFile) else map[cardFile] = bookFile
        _cardBindings.value = map
        saveBindings()
    }

    /** 设全局书(null = 清除)。 */
    fun setGlobal(bookFile: String?) {
        _globalFile.value = bookFile
        prefs.edit().putString(KEY_LOREBOOK_GLOBAL, bookFile).apply()
    }

    /** 生效书:当前卡绑定 > 全局书;[cardFile] 传 null 时只看全局。 */
    fun activeBookFor(cardFile: String?): Lorebook? {
        val bound = boundFile(cardFile)?.let { f -> _entries.value.firstOrNull { it.fileName == f }?.book }
        if (bound != null) return bound
        val global = _globalFile.value?.let { f -> _entries.value.firstOrNull { it.fileName == f }?.book }
        return global
    }

    /**
     * 注入决策(纯规则面):总开关关闭 = 不注入(null);开 = 生效书
     * (卡绑定 > 全局)。会话侧落点是 AvatarSession 的 lorebookEnabled 闸门
     * ([applyTo] 把书与开关一起写入会话,会话按开关决定是否注入)。
     */
    fun injectionFor(cardFile: String?, enabled: Boolean = this.enabled): Lorebook? =
        if (enabled) activeBookFor(cardFile) else null

    /** 把生效书应用到会话(激活卡/取消激活/会话重建后调用)。 */
    fun applyTo(session: AvatarSession, cardFile: String?) {
        session.lorebook = activeBookFor(cardFile)
        session.lorebookEnabled = enabled
    }

    /** 删除书文件并移出索引/绑定/全局位。 */
    fun delete(bookFile: String): Boolean {
        val removed = File(dir, bookFile).delete()
        _entries.value = _entries.value.filter { it.fileName != bookFile }
        val map = _cardBindings.value.toMutableMap()
        map.values.removeAll { it == bookFile }
        _cardBindings.value = map
        saveBindings()
        if (_globalFile.value == bookFile) setGlobal(null)
        saveIndex()
        return removed
    }

    // ── 落盘与索引 ────────────────────────────────────────────────────────

    private fun save(book: Lorebook, source: String, suggestedName: String?): Entry? {
        dir.mkdirs()
        val base = (suggestedName?.substringAfterLast('/')?.removeSuffix(".json")
            ?.ifBlank { null } ?: "lorebook")
            .replace(Regex("[^A-Za-z0-9_\\-\\u4e00-\\u9fa5]+"), "_")
        var file = File(dir, "$base.json")
        var n = 1
        while (file.exists()) file = File(dir, "${base}_${n++}.json")
        // 落盘原始可读 JSON(条目数组形式),损坏时用户可直接查看/手修。
        // 字段集与原 org.json 版逐字段一致(name+entries[keys/secondary_keys/
        // content/insertion_order/constant/selective/case_sensitive/enabled/
        // position/comment]);LorebookParser 对空白不敏感,缩进风格仅影响可读性。
        val ok = runCatching {
            file.writeText(bookToJson(book))
        }.isSuccess
        if (!ok) return null
        val entry = Entry(file.name, book, source)
        _entries.value = _entries.value + entry
        saveIndex()
        return entry
    }

    private fun bookToJson(book: Lorebook): String =
        prettyJson.encodeToString(JsonElement.serializer(), bookJson(book))

    private fun bookJson(book: Lorebook): JsonObject = buildJsonObject {
        put("name", book.name)
        put("entries", buildJsonArray {
            for (e in book.entries) {
                addJsonObject {
                    put("keys", buildJsonArray { e.keys.forEach { add(it) } })
                    put("secondary_keys", buildJsonArray { e.secondaryKeys.forEach { add(it) } })
                    put("content", e.content)
                    put("insertion_order", e.insertionOrder)
                    put("constant", e.constant)
                    put("selective", e.selective)
                    put("case_sensitive", e.caseSensitive)
                    put("enabled", e.enabled)
                    put("position", e.position)
                    put("comment", e.name)
                }
            }
        })
    }

    private fun loadEntries(): List<Entry> {
        // 索引为 [{"file":..,"source":..}] 对象数组;旧版纯文件名数组兼容读取
        //(source 按导入来源缺省 imported)。embedded/imported 是 UI 徽标,
        // 不参与注入。
        val items = mutableListOf<Pair<String, String>>() // (fileName, source)
        try {
            val arr = Json.parseToJsonElement(
                prefs.getString(KEY_LOREBOOK_INDEX, "[]") ?: "[]",
            ).jsonArray
            for (el in arr) {
                when (el) {
                    is JsonObject -> items += str(el, "file") to
                        (str(el, "source") ?: "imported")
                    is JsonPrimitive -> if (el.isString) items += el.content to "imported"
                    else -> {} // 与原 org.json 分支语义一致:未知形态跳过
                }
            }
        } catch (_: Exception) {
        }
        val loaded = items.mapNotNull { (name, source) ->
            val book = runCatching {
                LorebookParser.parse(File(dir, name).readText())
            }.getOrNull() ?: return@mapNotNull null
            Entry(name, book, source)
        }
        if (loaded.map { it.fileName } != items.map { it.first }) saveIndex(loaded)
        return loaded
    }

    /** [JSONObject.getString] 等价:值缺失/非字符串抛错(整轮中止,保留已读部分)。 */
    private fun str(obj: JsonObject, key: String): String =
        (obj[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
            ?: throw IllegalArgumentException("missing string field $key")

    private fun saveIndex(list: List<Entry> = entries) {
        prefs.edit()
            .putString(
                KEY_LOREBOOK_INDEX,
                // [{"file":..,"source":..}] 紧凑对象数组,与原 org.json 输出同构
                buildJsonArray {
                    list.forEach {
                        addJsonObject {
                            put("file", it.fileName)
                            put("source", it.source)
                        }
                    }
                }.toString(),
            )
            .apply()
    }

    private fun loadBindings(): MutableMap<String, String> {
        val map = mutableMapOf<String, String>()
        try {
            val obj = Json.parseToJsonElement(
                prefs.getString(KEY_LOREBOOK_BINDINGS, "{}") ?: "{}",
            ).jsonObject
            for (key in obj.keys) map[key] = str(obj, key)
        } catch (_: Exception) {
        }
        return map
    }

    private fun saveBindings() {
        prefs.edit()
            .putString(
                KEY_LOREBOOK_BINDINGS,
                buildJsonObject { _cardBindings.value.forEach { (k, v) -> put(k, v) } }.toString(),
            )
            .apply()
    }

    private companion object {
        /** 书落盘用(可读性;缩进对齐原版 org.json toString(2) 的两空格风格)。 */
        val prettyJson = Json { prettyPrint = true; prettyPrintIndent = "  " }
    }
}
