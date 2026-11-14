package com.neethu.avatarcompanion.card

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import com.neethu.orchestrator.card.CharacterCardStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.jsonArray
import java.io.File

/**
 * 两端共用的 prefs 文件名(跨端契约):手机 :app 与 :xrapp 的 AI 配置、卡/书
 * 索引都存各自的 `demo_settings`——同名但分属各应用沙箱,永不自动共享
 * (计划 §6.3;.agents/skills/push-api-keys 按包名+prefs 名向两端写同一套键)。
 */
const val DEMO_PREFS_FILE = "demo_settings"

private const val KEY_AI_CARDS = "ai_cards"
private const val KEY_AI_ACTIVE_CARD = "ai_active_card"

/**
 * 人物卡库(docs/xr-app-feature-port-plan.md §4.2,自 :app CardLibrary 迁入):
 * 原始 bytes 落在 `filesDir/cards`([CharacterCardStore],**永不序列化/重写卡
 * 字节**),导入顺序的文件名索引与当前激活卡片持久化到 demo_settings
 * (`ai_cards` / `ai_active_card`,键名与索引格式 = 纯文件名字符串数组,不变)。
 *
 * 索引与磁盘互为校对:启动时逐个重解析索引里的文件,缺失/损坏的条目自动
 * 剔除并回写,这样偏好被清或文件被手动删都不至于卡死 UI。
 *
 * 状态暴露: observable 状态经 [cardsFlow] / [activeFileFlow] 以 StateFlow
 * 给出(同步读写语义与原属性一致——所有变更立即反映在 `value` 上);导入
 * 操作返回 [LibraryResult](成功/缺文件/解析失败)。
 */
class CardLibrary(
    /** 存储缝:直接给 prefs + 卡目录(JVM 单测可注入);宿主用 [ secondary] 构造。 */
    private val prefs: SharedPreferences,
    cardsDir: File,
) {

    /** 宿主构造:`CardLibrary(context)`,prefs 文件 = [DEMO_PREFS_FILE]。 */
    constructor(context: Context, prefsName: String = DEMO_PREFS_FILE) : this(
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE),
        File(context.filesDir, "cards"),
    )

    private val store = CharacterCardStore(cardsDir)

    private val _cards = MutableStateFlow(loadCards())

    /** 已导入卡片的状态流(按导入顺序;启动自校已剔除损坏条目)。 */
    val cardsFlow: StateFlow<List<CharacterCardStore.Entry>> = _cards.asStateFlow()

    /** 已导入的卡片,按导入顺序。 */
    val cards: List<CharacterCardStore.Entry> get() = _cards.value

    private val _activeFile = MutableStateFlow(prefs.getString(KEY_AI_ACTIVE_CARD, null))

    /** 当前激活卡片文件名的状态流;null = 未激活。 */
    val activeFileFlow: StateFlow<String?> = _activeFile.asStateFlow()

    /** 当前激活卡片的文件名;null = 未激活。 */
    val activeFile: String? get() = _activeFile.value

    /**
     * 从 SAF [Uri] 导入:读 bytes → parse → 落盘 → 追加索引。
     * [LibraryResult.FileMissing] = 流不可读;[LibraryResult.ParseFailed] =
     * 不是可解析的角色卡(含落盘写失败这一罕见路径,原实现同归 null)。
     */
    fun import(context: Context, uri: Uri): LibraryResult<CharacterCardStore.Entry> {
        val bytes = try {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (_: Exception) {
            null
        } ?: return LibraryResult.FileMissing
        return importBytes(bytes)
    }

    /** [import] 的字节级入口,供 adb 调试命令/宿主复用同一条导入路径。 */
    fun importBytes(bytes: ByteArray): LibraryResult<CharacterCardStore.Entry> {
        val entry = store.save(bytes) ?: return LibraryResult.ParseFailed
        _cards.value = _cards.value + entry
        saveIndex()
        return LibraryResult.Success(entry)
    }

    /** 原始卡 bytes(PNG 头像解码用,P2-2);null = 缺失。 */
    fun bytes(fileName: String): ByteArray? = store.bytes(fileName)

    /** 激活/取消激活(传 null)卡片;持久化到 ai_active_card。 */
    fun setActive(fileName: String?) {
        _activeFile.value = fileName
        prefs.edit().putString(KEY_AI_ACTIVE_CARD, fileName).apply()
    }

    /** 删除卡片文件并移出索引;若删的是激活卡则同时取消激活。 */
    fun delete(fileName: String): Boolean {
        val removed = store.delete(fileName)
        _cards.value = _cards.value.filter { it.fileName != fileName }
        saveIndex()
        if (activeFile == fileName) setActive(null)
        return removed
    }

    /** 逐个重解析索引中的文件;与磁盘不一致时回写索引。 */
    private fun loadCards(): List<CharacterCardStore.Entry> {
        val names = mutableListOf<String>()
        try {
            val arr = Json.parseToJsonElement(
                prefs.getString(KEY_AI_CARDS, "[]") ?: "[]",
            ).jsonArray
            for (el in arr) {
                // 非字符串条目按原 org.json getString 语义:整轮中止(保留已读部分)
                val name = (el as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
                    ?: throw IllegalArgumentException("bad card index entry")
                names += name
            }
        } catch (_: Exception) {
        }
        val entries = names.mapNotNull { name ->
            store.read(name)?.let { CharacterCardStore.Entry(name, it) }
        }
        if (entries.map { it.fileName } != names) saveIndex(entries)
        return entries
    }

    private fun saveIndex(entries: List<CharacterCardStore.Entry> = cards) {
        prefs.edit()
            .putString(
                KEY_AI_CARDS,
                // 纯文件名字符串数组,与原 org.json 输出逐字节同构
                buildJsonArray { entries.forEach { add(it.fileName) } }.toString(),
            )
            .apply()
    }
}
