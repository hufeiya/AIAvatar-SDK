package com.neethu.aiavatar_sdk.talkshow

import android.content.Intent
import android.util.Log
import com.neethu.orchestrator.talkshow.DanmakuEvent
import com.neethu.orchestrator.talkshow.ShowState
import com.neethu.orchestrator.talkshow.TalkShowIds
import com.neethu.orchestrator.talkshow.TurnKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 脱口秀 Intent 控制协议（docs/talkshow-feasibility.md §11「adb Intent 控制协议」）。
 * DebateControlRouter 的同构骨架：命令主线程串行入队、request_id 去重（LRU 256）、
 * 每条命令落 `files/talkshow/control/<request_id>.json` 结构化结果并刷新
 * `files/talkshow/state.json` 快照——`am start` 送达 ≠ 执行完成，验收以结果文件为准。
 *
 * 命令集（§11）：load（设置构建配置上台，停 READY）/ start / pause / resume / stop /
 * dm(user,text) / gift(user,gift,count) / like(count) / follow(user) /
 * camera(shot: wide|a|b|perform|auto) / state。
 * 注入命令只被引擎 RUNNING 态消费（TalkShowEngine.injectEvent 其余状态静默丢弃），
 * 路由先行拦截并把当下状态写进拒绝理由，避免 adb 侧"发了没反应"不可诊断。
 *
 * UI 控制按钮与 Intent 走同一条命令通道（TalkShowActivity.submitControl），§11
 * 「演示时一键隐藏按钮只留字幕」即页面把全部控制交给本协议。
 */
class TalkShowControlRouter(
    private val context: androidx.activity.ComponentActivity,
    private val rigProvider: () -> TalkShowRig?,
) {
    private val TAG = "TalkShowControl"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val queue = Channel<Command>(Channel.UNLIMITED)

    /** request_id 去重（LRU）。 */
    private val handledIds = LinkedHashSet<String>()

    @Volatile
    private var loading = false

    private class Command(
        val requestId: String,
        val name: String,
        val run: suspend () -> Outcome,
    )

    private data class Outcome(
        val status: String, // completed / rejected
        val detail: String,
        val extra: JSONObject? = null,
    )

    /** Activity 调：onCreate(intent) 与 onNewIntent(intent) 都进这里。 */
    fun submit(intent: Intent?) {
        val extras = intent ?: return
        // 主键 talkshow_cmd（与辩论 debate_cmd 同构）；回落计划 §11 字面示例的 "cmd"
        val cmd = (extras.getStringExtra(EXTRA_CMD) ?: extras.getStringExtra(EXTRA_CMD_LEGACY))
            ?.trim().orEmpty()
        if (cmd.isEmpty()) return
        val requestId = sanitizeRequestId(extras.getStringExtra(EXTRA_REQUEST_ID))
        val params = mapOf(
            "user" to extras.getStringExtra(EXTRA_USER),
            "text" to extras.getStringExtra(EXTRA_TEXT),
            "gift" to extras.getStringExtra(EXTRA_GIFT),
            "count" to (extras.getIntExtra(EXTRA_COUNT, -1).takeIf { it >= 0 }?.toString()
                ?: extras.getStringExtra(EXTRA_COUNT)),
            "shot" to extras.getStringExtra(EXTRA_SHOT),
            "target_id" to extras.getStringExtra(EXTRA_TARGET_ID),
            "hold_ms" to (extras.getStringExtra(EXTRA_HOLD_MS)
                ?: extras.getLongExtra(EXTRA_HOLD_MS, -1L).takeIf { it >= 0 }?.toString()),
        )
        scope.launch { queue.send(buildCommand(requestId, cmd, params)) }
    }

    /** 启动消费循环（Activity onCreate 一次）。 */
    fun start() {
        scope.launch {
            for (command in queue) {
                execute(command)
            }
        }
    }

    fun dispose() {
        scope.cancel()
    }

    private suspend fun execute(command: Command) {
        if (command.requestId in handledIds) {
            Log.i(TAG, "重复 request_id 忽略: ${command.requestId} (${command.name})")
            writeResult(command.requestId, command.name, "duplicate", "重复 request_id，未再次执行")
            return
        }
        handledIds += command.requestId
        while (handledIds.size > 256) {
            handledIds.remove(handledIds.first())
        }
        val outcome = runCatching { command.run() }
            .getOrElse { Outcome("rejected", "异常: ${it.javaClass.simpleName}: ${it.message}") }
        Log.i(TAG, "[${command.requestId}] ${command.name} → ${outcome.status}: ${outcome.detail}")
        writeResult(command.requestId, command.name, outcome.status, outcome.detail, outcome.extra)
        writeStateSnapshot()
    }

    // ── 命令构建 ────────────────────────────────────────────────────────

    private fun buildCommand(requestId: String, cmd: String, params: Map<String, String?>): Command {
        fun text(key: String): String = params[key]?.trim().orEmpty()
        val run: suspend () -> Outcome = when (cmd) {
            "load" -> {{ loadCommand() }}
            "start" -> {{
                withRig("start") { rig ->
                    rig.speechError.value?.let { return@withRig Outcome("rejected", it) }
                    if (rig.engine.state.value.showState != ShowState.READY) {
                        return@withRig Outcome(
                            "rejected",
                            "start 需 READY（当前=${rig.engine.state.value.showState}），先 load",
                        )
                    }
                    rig.start()
                    Outcome("completed", "开播（OPENING 轮 A 先 B 后），状态=${rig.engine.state.value.showState}")
                }
            }}
            "pause" -> {{
                withRig("pause") { rig ->
                    if (rig.engine.state.value.showState != ShowState.RUNNING) {
                        return@withRig Outcome("rejected", "状态 ${rig.engine.state.value.showState} 不在直播中")
                    }
                    rig.pause()
                    Outcome("completed", "已暂停（弹幕源保持在线，事件由引擎丢弃）")
                }
            }}
            "resume" -> {{
                withRig("resume") { rig ->
                    if (rig.engine.state.value.showState != ShowState.PAUSED) {
                        return@withRig Outcome("rejected", "状态 ${rig.engine.state.value.showState} 不在暂停中")
                    }
                    rig.resume()
                    Outcome("completed", "已恢复直播")
                }
            }}
            "stop" -> {{
                withRig("stop") { rig ->
                    if (rig.engine.state.value.showState == ShowState.IDLE) {
                        return@withRig Outcome("rejected", "尚未加载任何直播")
                    }
                    rig.stop()
                    Outcome("completed", "已停播（形象留在台上，重开需 load 重新上台）")
                }
            }}
            "dm" -> {{
                injectCommand("dm") { TalkShowEventFactory.chat(text("user"), text("text")) }
            }}
            "gift" -> {{
                injectCommand("gift") { TalkShowEventFactory.gift(text("user"), text("gift"), countParam(params)) }
            }}
            "like" -> {{
                injectCommand("like") { TalkShowEventFactory.like(text("user"), countParam(params)) }
            }}
            "follow" -> {{
                injectCommand("follow") { TalkShowEventFactory.follow(text("user")) }
            }}
            "camera" -> {{ cameraCommand(params) }}
            "state" -> {{ Outcome("completed", "状态快照", extra = stateSnapshotJson()) }}
            else -> {{ Outcome("rejected", "未知命令 $cmd") }}
        }
        return Command(requestId, cmd, run)
    }

    private inline fun withRig(
        name: String,
        block: (TalkShowRig) -> Outcome,
    ): Outcome {
        val rig = rigProvider() ?: return Outcome("rejected", "$name: 舞台尚未就绪（页面未装配）")
        return block(rig)
    }

    // ── load / 注入 / camera ───────────────────────────────────────────

    /**
     * load：[TalkShowSettings.buildConfig] 从设置存储 + 内置资产拼 DTO（不抛异常），
     * [TalkShowRig.rebuild] 整体重建舞台（挂起至两人 Ready/失败），成功停 READY。
     */
    private suspend fun loadCommand(): Outcome {
        if (loading) return Outcome("rejected", "上一次装配仍在进行，拒绝并发 load")
        val rig = withTimeoutOrNull(10_000L) {
            while (rigProvider() == null) delay(50L)
            rigProvider()
        } ?: return Outcome("rejected", "load: 等待舞台就绪超时")
        if (rig.engine.state.value.showState == ShowState.RUNNING ||
            rig.engine.state.value.showState == ShowState.PAUSED
        ) {
            return Outcome("rejected", "直播中禁止重载，请先 结束（stop）")
        }
        val dto = TalkShowSettings.buildConfig(context)
        loading = true
        try {
            val ok = rig.rebuild(dto)
            return if (ok) {
                Outcome("completed", "装配完成，READY（showId=${dto.showId}）；start 开播")
            } else {
                Outcome("rejected", "模型加载失败（见 TalkShowRig 日志，检查模型路径与 TTS Key）")
            }
        } finally {
            loading = false
        }
    }

    /**
     * 弹幕注入命令（§6.4 mock/adb 同款）：引擎只消费 RUNNING 态，其余状态先行
     * 拒绝并附当前状态，避免静默丢弃造成「注入无反应」不可诊断。
     */
    private fun injectCommand(name: String, event: () -> DanmakuEvent?): Outcome {
        val rig = rigProvider() ?: return Outcome("rejected", "$name: 舞台尚未就绪（页面未装配）")
        if (rig.engine.state.value.showState != ShowState.RUNNING) {
            return Outcome("rejected", "$name: 引擎只消费 RUNNING 态（当前=${rig.engine.state.value.showState}）")
        }
        val value = event() ?: return Outcome("rejected", "$name: 缺必填参数（user/text/gift/count 见 §11）")
        rig.engine.injectEvent(value)
        return Outcome("completed", "$name 已注入（弹幕池=${rig.engine.state.value.danmakuPoolSize}）")
    }

    private suspend fun cameraCommand(extras: Map<String, String?>): Outcome {
        val rig = rigProvider() ?: return Outcome("rejected", "camera: 舞台尚未就绪")
        val shot = extras["shot"]?.trim()?.lowercase().orEmpty()
        val holdMs = extras["hold_ms"]?.toLongOrNull()
        when (shot) {
            "auto" -> {
                rig.camera.auto()
                return Outcome("completed", "已恢复自动镜头")
            }
            "wide" -> rig.camera.lock(TalkShowCameraDirector.ShotSpec(TalkShowCameraDirector.ShotSpec.Kind.WIDE), holdMs)
            "a" -> rig.camera.lock(speakerSpec(TalkShowIds.A), holdMs)
            "b" -> rig.camera.lock(speakerSpec(TalkShowIds.B), holdMs)
            "perform" -> rig.camera.lock(
                TalkShowCameraDirector.ShotSpec(
                    TalkShowCameraDirector.ShotSpec.Kind.PERFORM,
                    targetId = extras["target_id"]?.trim()?.takeIf { it.isNotEmpty() }
                        ?: rig.engine.state.value.currentTurn
                            ?.takeIf { it.kind == TurnKind.GIFT_PERFORM }
                            ?.speakerId
                        ?: TalkShowIds.A,
                ),
                holdMs,
            )
            else -> return Outcome("rejected", "未知 shot=$shot（wide/a/b/perform/auto）")
        }
        return Outcome("completed", "镜头 $shot${holdMs?.let { "（hold ${it}ms）" } ?: "（锁定，auto 解除）"}")
    }

    private fun speakerSpec(id: String) =
        TalkShowCameraDirector.ShotSpec(TalkShowCameraDirector.ShotSpec.Kind.SPEAKER, targetId = id)

    private fun countParam(params: Map<String, String?>): Int? = params["count"]?.trim()?.toIntOrNull()

    // ── 状态快照（state 命令 + 每命令执行后落 state.json）───────────────

    fun stateSnapshotJson(): JSONObject {
        val rig = rigProvider()
        val json = JSONObject()
        json.put("timestamp", System.currentTimeMillis())
        if (rig == null) {
            json.put("showState", "NO_RIG")
            return json
        }
        val s = rig.engine.state.value
        json.put("showState", s.showState.name)
        json.put("epoch", s.epoch)
        json.put("showId", s.showId ?: JSONObject.NULL)
        json.put("roundIndex", s.roundIndex)
        json.put("currentRoundKind", s.currentRoundKind?.name ?: JSONObject.NULL)
        s.currentTurn?.let { turn ->
            json.put(
                "currentTurn",
                JSONObject()
                    .put("turnId", turn.turnId)
                    .put("speaker", turn.speakerId)
                    .put("kind", turn.kind.name)
                    .put("role", turn.role.name)
                    .put("stage", turn.stage.name)
                    .put("frozen", turn.frozen),
            )
        }
        json.put("danmakuPoolSize", s.danmakuPoolSize)
        json.put("pendingEventCount", s.pendingEventCount)
        json.put("likeTotal", s.likeTotal)
        json.put("nextLikeMilestone", s.nextLikeMilestone ?: JSONObject.NULL)
        json.put("lastError", s.lastError ?: JSONObject.NULL)
        json.put("danmakuStatus", rig.danmakuStatus.value.ifEmpty { JSONObject.NULL })
        val hosts = JSONArray()
        for (status in rig.loadStatus.value) {
            hosts.put(
                JSONObject()
                    .put("id", status.id)
                    .put("name", status.name)
                    .put("ready", status.ready)
                    .put("failed", status.failed)
            )
        }
        json.put("hosts", hosts)
        return json
    }

    private fun writeStateSnapshot() {
        runCatching {
            File(rootDir(), "state.json").writeText(stateSnapshotJson().toString(2))
        }.onFailure { Log.w(TAG, "state.json 写入失败: ${it.message}") }
    }

    private fun writeResult(
        requestId: String,
        cmd: String,
        status: String,
        detail: String,
        extra: JSONObject? = null,
    ) {
        val json = JSONObject()
            .put("requestId", requestId)
            .put("cmd", cmd)
            .put("status", status)
            .put("detail", detail)
            .put("at", SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()))
        extra?.let { json.put("extra", it) }
        runCatching {
            val dir = File(rootDir(), "control").apply { mkdirs() }
            val safe = requestId.ifBlank { "cmd-${System.currentTimeMillis()}" }
            File(dir, "$safe.json").writeText(json.toString(2))
        }.onFailure { Log.w(TAG, "命令结果写入失败: ${it.message}") }
    }

    private fun rootDir(): File = File(context.filesDir, "talkshow")

    /** 白名单字符（防路径穿越），空/全非法回落时间戳 id（DebateFiles.sanitizeRequestId 同语义）。 */
    private fun sanitizeRequestId(raw: String?): String {
        val cleaned = raw?.trim()?.filter { it.isLetterOrDigit() || it in "._-" }.orEmpty()
        return cleaned.ifBlank { "cmd-${System.currentTimeMillis()}" }
    }

    /** 注入命令参数 → [DanmakuEvent]（缺必填返回 null，由路由统一拒绝）。 */
    private object TalkShowEventFactory {
        fun chat(user: String, text: String): DanmakuEvent? =
            DanmakuEvent.Chat(user, text).takeIf { user.isNotEmpty() && text.isNotEmpty() }

        fun gift(user: String, gift: String, count: Int?): DanmakuEvent? =
            DanmakuEvent.Gift(user, gift, count ?: 1).takeIf { user.isNotEmpty() && gift.isNotEmpty() }

        /** like 无 user 语义（§11 `like --ei count 50`）：计入总数，里程碑播报不点名。 */
        fun like(user: String, count: Int?): DanmakuEvent? =
            DanmakuEvent.Like(user.ifEmpty { "观众" }, count ?: 1).takeIf { count == null || count > 0 }

        fun follow(user: String): DanmakuEvent? = DanmakuEvent.Follow(user).takeIf { user.isNotEmpty() }
    }

    companion object {
        const val ACTION_TALKSHOW_CONTROL = "com.neethu.aiavatar_sdk.TALKSHOW_CONTROL"
        const val EXTRA_CMD = "talkshow_cmd"

        /** 计划 §11 adb 示例的字面键名（`--es cmd …`），作为回落兼容。 */
        const val EXTRA_CMD_LEGACY = "cmd"
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_USER = "user"
        const val EXTRA_TEXT = "text"
        const val EXTRA_GIFT = "gift"
        const val EXTRA_COUNT = "count"
        const val EXTRA_SHOT = "shot"
        const val EXTRA_TARGET_ID = "target_id"
        const val EXTRA_HOLD_MS = "hold_ms"
    }
}
