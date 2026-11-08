package com.neethu.aiavatar_sdk.talkshow.danmaku

import com.neethu.orchestrator.talkshow.DanmakuEvent
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * 弹幕接入抽象与行协议编解码（docs/talkshow-feasibility.md §6「弹幕接入方案」）。
 *
 * [DanmakuSource] 即 §6.1「抽象先行」的契约：引擎与 Rig 只认接口，三条实现统一
 * 投递 [DanmakuEvent]（com.neethu.orchestrator.talkshow，经 TalkShowEngine.injectEvent
 * 进轮次引擎），路线切换引擎无感：
 * - 路线 A（§6.2）Android 直嵌 live-room-watcher——**未实现**。2026-11-06 依赖侦察
 *   verdict=no_go：0.5.3 坐标在 Maven Central 不存在；0.5.2 无 ofWebSocketURL 且唯一
 *   路径必触 playwright+graalvm；master 虽干净但 ScxEventWebSocketImpl 静态初始化依赖
 *   System.Logger、消息分发依赖 Thread.ofVirtual，Android 平台 jar 均缺失。
 * - 路线 B（§6.3）[SidecarDanmakuSource]，PC sidecar 推事件，当前默认路线。
 * - 路线 C（§6.4）[MockDanmakuSource]，时间轴回放测试基建。
 *
 * [status] 契约：非空 = 用户可见的横幅文案（模拟弹幕/弹幕链路两类前缀），空串 =
 * 未启动。[events] 无 replay：弹幕只投递给 start 之后收集的订阅者，慢消费者丢旧
 * 不阻塞时间轴。
 */
interface DanmakuSource {

    /** 弹幕事件流（热流，无重放；engine/Rig/UI 各自收集，互不影响）。 */
    val events: SharedFlow<DanmakuEvent>

    /** 连接/回放状态横幅文案；空串 = 未启动。 */
    val status: StateFlow<String>

    /** 启动接入（重复 start = 先停旧会话再重启）；失败不抛异常，文案落 [status]。 */
    suspend fun start(options: DanmakuOptions)

    /** 停止并释放连接/回放任务；幂等。 */
    fun stop()
}

/**
 * 接入参数（§6.1 start 注释里的「房间URL/cookie/WS地址/轮询参数」落位）。
 *
 * [roomUrl]/[cookie]/[wsUrl] 为路线 A 直嵌 watcher 预留（verdict=no_go，当前无消费者；
 * [cookie] 在 sidecar 路线下非空时透传为 Cookie 请求头供 sidecar 侧可选鉴权），
 * [sidecarUrl] 为路线 B 的 PC sidecar WebSocket 地址。
 */
data class DanmakuOptions(
    /** 直播间页面 URL（如 https://live.douyin.com/xxxx），路线 A 预留。 */
    val roomUrl: String = "",
    /** PC 浏览器复制的 cookie，路线 A 预留；sidecar 路线可选透传为 Cookie 头。 */
    val cookie: String = "",
    /** 浏览器插件抓到的 WS 地址，路线 A 预留。 */
    val wsUrl: String = "",
    /** PC sidecar 的 WS 地址（§6.3，如 http://192.168.1.5:9000/stream，自动升级 ws://）。 */
    val sidecarUrl: String = "",
)

/** 模拟脚本的时间轴条目：[delayMs] 为相对 start 的绝对偏移毫秒。 */
internal data class DanmakuSimEntry(val delayMs: Long, val event: DanmakuEvent)

/** 脚本解析结果：[events] 保留文件顺序的合法条目，[skipped] 为丢弃的非法条目数。 */
internal data class DanmakuSimScript(val events: List<DanmakuSimEntry>, val skipped: Int)

/**
 * 弹幕 JSON ⇄ [DanmakuEvent] 编解码，mock 脚本（§6.4）与 sidecar 行协议（§6.3）
 * 共用同一套字段约定：type ∈ chat/like/gift/follow/enter，字段 user/text/gift/count。
 * 不碰 android.*，纯 JVM 可测（§5.3 单测纪律同款）。
 */
internal object DanmakuCodec {

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * 单个事件 JSON 对象 → [DanmakuEvent]。多余字段忽略；type 大小写不敏感；
     * count 缺省 = 1（单次点赞/单件礼物）。缺 user、chat 缺 text、gift 缺 gift 名、
     * type 未知 → null（调用方静默丢弃，弹幕流不断在单条脏数据上）。
     */
    fun parseEvent(obj: JsonObject): DanmakuEvent? {
        val type = obj.string("type")?.lowercase() ?: return null
        val user = obj.string("user") ?: return null
        return when (type) {
            "chat" -> DanmakuEvent.Chat(user, obj.string("text")?.takeIf { it.isNotBlank() } ?: return null)
            "like" -> DanmakuEvent.Like(user, obj.int("count") ?: 1)
            "gift" -> DanmakuEvent.Gift(user, obj.string("gift") ?: return null, obj.int("count") ?: 1)
            "follow" -> DanmakuEvent.Follow(user)
            "enter" -> DanmakuEvent.Enter(user)
            else -> null
        }
    }

    /** sidecar 行协议：一行一个事件 JSON；空行/坏行返回 null。 */
    fun parseLine(line: String): DanmakuEvent? {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return null
        return runCatching { parseEvent(json.parseToJsonElement(trimmed).jsonObject) }.getOrNull()
    }

    /**
     * mock 脚本全文 → 时间轴。schema（§6.4 / 任务单）：
     * `{"events":[{"delayMs":0,"type":"chat","user":"小明","text":"…"},…]}`
     * [delayMs] 缺省 0；顶层非法（坏 JSON / 缺 events / events 非数组）返回 null，
     * 单条非法计入 [DanmakuSimScript.skipped] 不影响其余条目。
     */
    fun parseScript(text: String): DanmakuSimScript? {
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
        val array = root["events"] as? JsonArray ?: return null
        val entries = ArrayList<DanmakuSimEntry>(array.size)
        var skipped = 0
        for (element in array) {
            val obj = element as? JsonObject
            val event = obj?.let { parseEvent(it) }
            if (event == null) {
                skipped++
            } else {
                entries += DanmakuSimEntry(obj!!.long("delayMs") ?: 0L, event)
            }
        }
        return DanmakuSimScript(entries, skipped)
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
}
