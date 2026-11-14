package com.neethu.aiavatar_xr

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * XR 用户命名空间锚点书(docs/xr-openxr-feasibility.md §6 P2「用户命名空间锚点,
 * 进 move_to 枚举」):把**虚拟人当前位置**(STAGE 米,锚点即走动目标点,同
 * walk_to 口径)以名字存下 → 列出 → 走过去;存/删随发随更 move_to 的 enum 快照。
 *
 * **纯 JVM**(无 Android 依赖,BoundsWallsTest 同款纪律):持久化以「JSON 快照
 * 字符串」为端口——构造时传初始快照(prefs 读出,`demo_settings/xr_anchor_book_v1`,
 * [XrAiPrefs.loadAnchorBookJson]),每次变更经 [persist] 回调整体回写
 * ([XrAiPrefs.saveAnchorBookJson] → SharedPreferences.apply)。单测用内存回调
 * 验证全链,不需要 Robolectric/真机。
 *
 * 语义要点:
 * - 名字大小写不敏感唯一(重存同名字=覆盖旧值 [SaveResult.Saved.replaced]=true,
 *   展示名保留首次存入的写法);`user` 是保留名(move_to 的伪锚点「走到用户面前」,
 *   §5),不允许占用;
 * - 上限 [MAX_ANCHORS] 个、名字 ≤ [MAX_NAME_CHARS] 字(SharedPreferences 体积
 *   与 move_to enum 长度的双保险);坐标须有限值;
 * - 坏快照(手改 prefs/版本演进)解码为空书不抛异常——保存一次即重写出好快照。
 *
 * 锚点存的是**虚拟人**当前位置而不是用户头位:锚点是 move_to 的走动目标点,
 * 虚拟人要走到点上;「走到用户身边」已有伪锚点 user(comeToUser,含 1 m 社交
 * 距离语义),两者不混。要标「沙发」这类真实位置,先指地走把虚拟人挪过去再
 * `anchor save 沙发`。
 */
class XrAnchorBook(
    initialJson: String?,
    /** 每次变更后的全量快照回调(prefs 回写;纯 JVM 测试用内存收口)。 */
    private val persist: (String) -> Unit,
) {

    data class Anchor(val name: String, val xStageMeters: Float, val zStageMeters: Float)

    /** save 结果(调用方逐分支给可观察文案,不静默)。 */
    sealed interface SaveResult {
        data class Saved(val anchor: Anchor, val replaced: Boolean) : SaveResult
        data object InvalidName : SaveResult
        data object ReservedName : SaveResult
        data object BookFull : SaveResult
        data object InvalidCoords : SaveResult
    }

    /** 插入序 = state 展示序 = move_to enum 快照序(LinkedHashMap)。 */
    private val anchors = LinkedHashMap<String, Anchor>()

    val size: Int get() = anchors.size

    /** 当前锚点快照(只读副本)。 */
    val entries: List<Anchor> get() = anchors.values.toList()

    init {
        decodeInto(initialJson)
    }

    /**
     * 存/覆盖锚点([rawName] 先 trim)。返回 [SaveResult] 之一;拒绝时不改书、
     * 不回调 [persist]。
     */
    fun save(rawName: String, xStageMeters: Float, zStageMeters: Float): SaveResult {
        val name = rawName.trim()
        if (name.isEmpty() || name.length > MAX_NAME_CHARS) return SaveResult.InvalidName
        if (name.equals(RESERVED_NAME, ignoreCase = true)) return SaveResult.ReservedName
        if (!xStageMeters.isFinite() || !zStageMeters.isFinite()) return SaveResult.InvalidCoords
        // 大小写不敏感找同名(唯一性由这里保证);命中=覆盖,展示名保留原写法
        val existingKey = anchors.keys.firstOrNull { it.equals(name, ignoreCase = true) }
        if (existingKey == null && anchors.size >= MAX_ANCHORS) return SaveResult.BookFull
        val replaced = existingKey != null
        anchors[existingKey ?: name] = Anchor(existingKey ?: name, xStageMeters, zStageMeters)
        persistNow()
        return SaveResult.Saved(anchors[existingKey ?: name]!!, replaced)
    }

    /** 删除(trim + 大小写不敏感);true=删了,false=没有这个锚点。 */
    fun remove(rawName: String): Boolean {
        val key = resolve(rawName)?.name ?: return false
        anchors.remove(key) ?: return false
        persistNow()
        return true
    }

    /** 精确名优先,其次大小写不敏感(模型层参数 lowercase 有前科);null=没有。 */
    fun resolve(rawName: String): Anchor? {
        val name = rawName.trim()
        anchors[name]?.let { return it }
        return anchors.values.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    /** move_to enum 快照(插入序;不含伪锚点 user——由工具层拼在最前)。 */
    fun enumChoices(): List<String> = anchors.values.map { it.name }

    private fun persistNow() = persist(encode())

    /** 全量快照(版本字段 v=1;坐标走 double 保 float 往返精确)。 */
    fun encode(): String = buildJsonObject {
        put("v", 1)
        put("anchors", buildJsonArray {
            anchors.values.forEach { a ->
                add(buildJsonObject {
                    put("name", a.name)
                    put("x", JsonPrimitive(a.xStageMeters.toDouble()))
                    put("z", JsonPrimitive(a.zStageMeters.toDouble()))
                })
            }
        })
    }.toString()

    /** 宽松解码:坏 JSON/坏条目逐条跳过;整体抛异常=清空(调用方 state 可见)。 */
    private fun decodeInto(json: String?) {
        if (json.isNullOrBlank()) return
        try {
            val root = Json.parseToJsonElement(json) as? JsonObject ?: return
            val arr = root["anchors"] as? JsonArray ?: return
            for (el in arr) {
                val o = el as? JsonObject ?: continue
                val name = (o["name"] as? JsonPrimitive)?.contentOrNull?.trim() ?: continue
                val x = (o["x"] as? JsonPrimitive)?.doubleOrNull?.toFloat() ?: continue
                val z = (o["z"] as? JsonPrimitive)?.doubleOrNull?.toFloat() ?: continue
                if (name.isEmpty() || name.length > MAX_NAME_CHARS) continue
                if (name.equals(RESERVED_NAME, ignoreCase = true)) continue
                if (!x.isFinite() || !z.isFinite()) continue
                val existingKey = anchors.keys.firstOrNull { it.equals(name, ignoreCase = true) }
                if (existingKey == null && anchors.size >= MAX_ANCHORS) break
                anchors[existingKey ?: name] = Anchor(existingKey ?: name, x, z)
            }
        } catch (_: Exception) {
            anchors.clear()
        }
    }

    companion object {
        /** 锚点数上限(SharedPreferences 体积 + move_to enum 长度双保险)。 */
        const val MAX_ANCHORS = 24

        /** 单个锚点名上限(字符数,trim 后)。 */
        const val MAX_NAME_CHARS = 24

        /** 保留名:move_to 伪锚点「走到用户面前」(§5),不允许被命名锚点占用。 */
        const val RESERVED_NAME = "user"
    }
}
