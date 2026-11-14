package com.neethu.avatarcompanion.card

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * 卡级绑定(酒馆 P2-3,docs/tavern-companion-feasibility.md §5 P2-3,自 :app
 * CardBindings.kt 迁入,docs/xr-app-feature-port-plan.md §4.2):卡片关联
 * 「音色 + VRM 模型 + 开场白选择」,切卡即整体换人。数据挂库索引
 * (demo_settings 的 `ai_card_bindings`),**不入卡本体**——卡文件保持与
 * SillyTavern 逐字节一致(CharacterCardStore 的铁律)。
 *
 * 绑定语义 = 隐式记忆:卡激活期间用户改的音色/模型/开场白自动写回绑定,
 * 重新激活该卡时整体恢复(OMate 的「换卡=换人」手感)。单字段允许为空
 * (用户没动过的维度不绑定,激活时保持全局设置——生效值口径见 [boundOrGlobal])。
 *
 * 状态暴露:[bindingsFlow] 以 StateFlow 给出绑定表(同步读写语义与原
 * var map 一致)。
 */
data class CardBinding(
    /** 存储值口径同 AiChatPrefs.voice(完整引用或服务商短名;Edge 音色为目录 id)。 */
    val voice: String? = null,
    /** VRM/GLB 文件名(内置或导入同名空间)。 */
    val modelFile: String? = null,
    /** 开场白选择:0=默认 first_mes,1..n=alternateGreetings 下标;null=未选过。 */
    val greetingIndex: Int? = null,
) {
    val isBlank: Boolean get() = voice == null && modelFile == null && greetingIndex == null
}

/**
 * 卡绑定生效值(纯规则):绑定字段非空 → 用绑定值;为空/空白 → 沿用全局值。
 * 「换卡=换人」激活事务的口径正本——原 :app DemoUiState.activateEntry 内联
 * 同语义(绑定 voice 为空就不动全局音色),SelectCharacter 用例上移
 * (计划 §4.3)前的规则面。UI 侧对 modelFile 还要再做一次「文件存在」校验,
 * 那是宿主能力,不在本规则内。
 */
fun boundOrGlobal(bound: String?, global: String?): String? =
    bound?.takeIf { it.isNotBlank() } ?: global

/** [CardBinding] 与 prefs JSON 的互转(纯函数,JVM 可测;kotlinx.serialization
 *  与卡域先例 PresetCardImport 同款——org.json 在 JVM 单测不可用)。 */
object CardBindingsJson {

    private const val KEY_VOICE = "voice"
    private const val KEY_MODEL = "modelFile"
    private const val KEY_GREETING = "greetingIndex"

    fun toJson(bindings: Map<String, CardBinding>): String = buildJsonObject {
        for ((file, b) in bindings) {
            if (b.isBlank) continue
            put(file, buildJsonObject {
                b.voice?.let { put(KEY_VOICE, it) }
                b.modelFile?.let { put(KEY_MODEL, it) }
                b.greetingIndex?.let { put(KEY_GREETING, it) }
            })
        }
    }.toString()

    fun fromJson(raw: String?): Map<String, CardBinding> {
        if (raw.isNullOrBlank()) return emptyMap()
        return try {
            val root = Json.parseToJsonElement(raw).jsonObject
            val out = LinkedHashMap<String, CardBinding>()
            for ((file, value) in root) {
                val o = value.jsonObject
                fun str(key: String): String? =
                    (o[key] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() }?.content
                out[file] = CardBinding(
                    voice = str(KEY_VOICE),
                    modelFile = str(KEY_MODEL),
                    greetingIndex = o[KEY_GREETING]?.jsonPrimitive?.content?.toIntOrNull(),
                )
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }
}

/** 绑定表的可变门面(宿主状态宿主持有;写穿 prefs,键 `ai_card_bindings`)。 */
class CardBindings(private val prefs: SharedPreferences) {

    private val _bindings = MutableStateFlow(CardBindingsJson.fromJson(prefs.getString(PREFS_KEY, null)))

    /** 绑定表(卡文件名 → 绑定)的状态流。 */
    val bindingsFlow: StateFlow<Map<String, CardBinding>> = _bindings.asStateFlow()

    /** 绑定表快照(卡文件名 → 绑定)。 */
    val bindings: Map<String, CardBinding> get() = _bindings.value

    fun forCard(fileName: String?): CardBinding? = fileName?.let { _bindings.value[it] }

    /** 写回单卡绑定(字段级合并: null 字段保留原值);[binding] 全空 = 清除。 */
    fun update(fileName: String, binding: CardBinding) {
        val merged = _bindings.value[fileName]?.let { old ->
            CardBinding(
                voice = binding.voice ?: old.voice,
                modelFile = binding.modelFile ?: old.modelFile,
                greetingIndex = binding.greetingIndex ?: old.greetingIndex,
            )
        } ?: binding
        val map = _bindings.value.toMutableMap()
        if (merged.isBlank) {
            map.remove(fileName)
        } else {
            map[fileName] = merged
        }
        _bindings.value = map
        persist(map)
    }

    fun remove(fileName: String) {
        if (_bindings.value.containsKey(fileName)) {
            val map = _bindings.value.toMutableMap()
            map.remove(fileName)
            _bindings.value = map
            persist(map)
        }
    }

    private fun persist(map: Map<String, CardBinding>) {
        prefs.edit().putString(PREFS_KEY, CardBindingsJson.toJson(map)).apply()
    }

    companion object {
        private const val PREFS_KEY = "ai_card_bindings"
    }
}
