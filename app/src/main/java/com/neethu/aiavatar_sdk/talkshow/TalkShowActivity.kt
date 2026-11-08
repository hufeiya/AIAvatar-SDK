package com.neethu.aiavatar_sdk.talkshow

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neethu.aiavatar_sdk.loadAiPrefs
import com.neethu.corelib.stage.AvatarStageView
import com.neethu.corelib.stage.rememberAvatarStage
import com.neethu.orchestrator.talkshow.ShowState
import com.neethu.orchestrator.talkshow.TalkShowEvent
import com.neethu.orchestrator.talkshow.TurnKind
import kotlinx.coroutines.flow.first
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 双人脱口秀直播间页面（docs/talkshow-feasibility.md §10.2 UI 形态 / §11 控制协议）。
 * DebateActivity 的同构范式：固定横屏、edge-to-edge 隐藏系统栏 + FLAG_KEEP_SCREEN_ON
 * （沉浸直播）、AvatarStageView 舞台为主体、Compose 覆盖层四件——顶部状态条
 * （直播状态 / 当前发言人 / 弹幕链路状态）、左下字幕气泡（rig.subtitle，
 * SentenceStarted 驱动）、右侧直播事件横幅（engine.events 最近 8 条，可折叠）、
 * 底部控制栏（开始/暂停/恢复/结束/镜头/设置/隐藏按钮，隐藏后只留字幕）。
 *
 * 首次进入自动 load（无 cmd extra 时提交 load 命令）：TalkShowSettings.buildConfig
 * → rig.rebuild 上台，停 READY 待 start。Intent 控制协议见 [TalkShowControlRouter]
 * （onCreate/onNewIntent 同一入口；UI 按钮与 adb 同一条命令通道）。
 *
 * 右侧横幅的事实源说明：TalkShowRig 的真实公开面不暴露原始弹幕流（DanmakuSource
 * 是 rig 私有，仅透出 danmakuStatus 状态文案），故横幅呈现引擎事件流
 * [TalkShowEvent]（开播/换轮/表演/拒绝等直播事件），弹幕链路状态由顶部条承担。
 */
class TalkShowActivity : ComponentActivity() {

    private var rigRef: TalkShowRig? = null
    private lateinit var router: TalkShowControlRouter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        router = TalkShowControlRouter(this) { rigRef }
        router.start()
        setContent { TalkShowScreen(onRigReady = { rigRef = it }) }
        val hasCmd = !intent.getStringExtra(TalkShowControlRouter.EXTRA_CMD).isNullOrBlank() ||
            !intent.getStringExtra(TalkShowControlRouter.EXTRA_CMD_LEGACY).isNullOrBlank()
        router.submit(if (hasCmd) intent else buildIntent("load"))
    }

    /** UI 控制按钮与 Intent 协议同一条命令通道（§11）。 */
    fun submitControl(intent: Intent) {
        router.submit(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        router.submit(intent)
    }

    override fun onStop() {
        // 退后台自动暂停（DebateActivity 同款）：非 RUNNING 态引擎会拒绝 pause，先行判断
        rigRef?.engine?.let { engine ->
            if (engine.state.value.showState == ShowState.RUNNING) {
                engine.pause("background")
            }
        }
        super.onStop()
    }

    override fun onDestroy() {
        router.dispose()
        runCatching { rigRef?.close() }
        rigRef = null
        super.onDestroy()
    }
}

@Composable
private fun TalkShowScreen(onRigReady: (TalkShowRig) -> Unit) {
    val stage = rememberAvatarStage()
    var rig by remember { mutableStateOf<TalkShowRig?>(null) }
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext

    Box(Modifier.fillMaxSize().background(Color(0xFF0D1117))) {
        AvatarStageView(
            modifier = Modifier.fillMaxSize(),
            stage = stage,
        )

        LaunchedEffect(stage) {
            if (rig == null) {
                stage.attached.first { it }
                val prefsStore = appContext.getSharedPreferences("demo_settings", android.content.Context.MODE_PRIVATE)
                val newRig = TalkShowRig(
                    appContext = appContext,
                    stage = stage,
                    globalPrefs = { prefsStore.loadAiPrefs() },
                )
                rig = newRig
                onRigReady(newRig)
            }
        }

        rig?.let { r -> TalkShowOverlay(r) }
    }
}

@Composable
private fun TalkShowOverlay(rig: TalkShowRig) {
    val state by rig.engine.state.collectAsState()
    val subtitle by rig.subtitle.collectAsState()
    val speechError by rig.speechError.collectAsState()
    val danmakuStatus by rig.danmakuStatus.collectAsState()
    val activity = androidx.compose.ui.platform.LocalContext.current as TalkShowActivity

    var buttonsVisible by rememberSaveable { mutableStateOf(true) }
    var settingsVisible by rememberSaveable { mutableStateOf(false) }
    var dmExpanded by rememberSaveable { mutableStateOf(true) }

    // 右侧直播事件横幅：引擎事件流最近 8 条（rig 公开面无原始弹幕流，见类注释）
    val eventLines = remember { mutableStateListOf<String>() }
    LaunchedEffect(rig) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US)
        rig.engine.events.collect { event ->
            formatEvent(rig, event)?.let { line ->
                eventLines.add("${time.format(Date())} $line")
                while (eventLines.size > 8) eventLines.removeAt(0)
            }
        }
    }

    Box(Modifier.fillMaxSize().systemBarsPadding().padding(6.dp)) {
        if (buttonsVisible) {
            Column(Modifier.fillMaxSize()) {
                // ── 顶部状态条：直播状态 / 当前发言人 / 弹幕链路 ────────────
                Surface(color = Color(0x88101820), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 4.dp).horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("脱口秀直播间", color = Color(0xFFE6EDF3), fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        Text("[${state.showState}]", color = Color(0xFF7EE787), fontSize = 12.sp)
                        val turn = state.currentTurn
                        Text(
                            if (turn != null) "▶ ${rig.parts[turn.speakerId]?.dto?.name ?: turn.speakerId}·${kindLabel(turn.kind)}" else "当前发言人：—",
                            color = Color(0xFFFFD700), fontSize = 12.sp,
                        )
                        Text(
                            danmakuStatus.ifBlank { "弹幕链路：未启动" },
                            color = Color(0xFF79C0FF), fontSize = 11.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Row(Modifier.weight(1f)) {
                    // ── 左下字幕气泡 + 错误行 ──────────────────────────────
                    Column(
                        Modifier.weight(1f).padding(10.dp).fillMaxHeight(),
                        verticalArrangement = Arrangement.Bottom,
                    ) {
                        subtitle?.let { (speaker, text) ->
                            Surface(color = Color(0xCC0D1117), shape = RoundedCornerShape(12.dp)) {
                                Text(
                                    "${rig.parts[speaker]?.dto?.name ?: speaker}：$text",
                                    color = Color.White, fontSize = 14.sp,
                                    modifier = Modifier.padding(10.dp),
                                )
                            }
                        }
                        speechError?.let {
                            Text(it, color = Color(0xFFFF7B72), fontSize = 11.sp)
                        }
                        state.lastError?.let {
                            Text(it, color = Color(0xFFFF7B72), fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }

                    // ── 右侧直播事件横幅（最近 8 条，可折叠）────────────────
                    Column(Modifier.width(220.dp).fillMaxHeight().padding(4.dp)) {
                        Surface(
                            onClick = { dmExpanded = !dmExpanded },
                            color = Color(0x88101820),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(
                                if (dmExpanded) "直播事件 ▾" else "直播事件 ▸（${eventLines.size}）",
                                color = Color(0xFFE6EDF3), fontSize = 11.sp,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                        if (dmExpanded) {
                            Surface(
                                color = Color(0x88101820),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.padding(top = 4.dp).fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    if (eventLines.isEmpty()) {
                                        Text("（暂无事件）", color = Color(0xFF6E7681), fontSize = 10.sp)
                                    }
                                    eventLines.forEach { line ->
                                        Text(
                                            line,
                                            color = Color(0xFFB0BEC5), fontSize = 10.sp,
                                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // ── 底部控制栏 ──────────────────────────────────────────────
                Surface(color = Color(0x88101820), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (state.showState == ShowState.READY) {
                                ControlButton("开始直播", enabled = speechError == null) { submitCommand(activity, buildIntent("start")) }
                            }
                            if (state.showState == ShowState.RUNNING) {
                                ControlButton("暂停") { submitCommand(activity, buildIntent("pause")) }
                            }
                            if (state.showState == ShowState.PAUSED) {
                                ControlButton("恢复") { submitCommand(activity, buildIntent("resume")) }
                            }
                            if (state.showState == ShowState.RUNNING || state.showState == ShowState.PAUSED) {
                                ControlButton("结束") { submitCommand(activity, buildIntent("stop")) }
                            }
                            ControlButton("⚙ 设置") { settingsVisible = true }
                            ControlButton("隐藏按钮") { buttonsVisible = false }
                        }
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            val cameraEnabled = state.showState != ShowState.IDLE && state.showState != ShowState.LOADING
                            ControlButton("镜头·同框", enabled = cameraEnabled) { submitCommand(activity, cameraIntent("wide")) }
                            ControlButton("镜头·A", enabled = cameraEnabled) { submitCommand(activity, cameraIntent("a")) }
                            ControlButton("镜头·B", enabled = cameraEnabled) { submitCommand(activity, cameraIntent("b")) }
                            ControlButton("镜头·表演", enabled = cameraEnabled) { submitCommand(activity, cameraIntent("perform")) }
                            ControlButton("镜头·自动", enabled = cameraEnabled) { submitCommand(activity, cameraIntent("auto")) }
                        }
                    }
                }
            }
        } else {
            // 隐藏后只留字幕（§11「演示时一键隐藏按钮只留字幕」）
            subtitle?.let { (speaker, text) ->
                Surface(
                    color = Color(0xAA0D1117),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp).fillMaxWidth(0.75f),
                ) {
                    Text(
                        "${rig.parts[speaker]?.dto?.name ?: speaker}：$text", color = Color.White,
                        fontSize = 14.sp, modifier = Modifier.padding(10.dp),
                    )
                }
            }
            Surface(
                onClick = { buttonsVisible = true },
                color = Color.Black.copy(alpha = 0.45f),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
            ) {
                Text("显示按钮", color = Color.White, fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
            }
        }

        // ── 半屏设置面板（§10.2）───────────────────────────────────────────
        TalkShowSettingsPanel(
            visible = settingsVisible,
            showState = state.showState,
            onDismiss = { settingsVisible = false },
            onReload = {
                settingsVisible = false
                submitCommand(activity, buildIntent("load"))
            },
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

// ── 命令通道小件 ───────────────────────────────────────────────────────

private fun submitCommand(activity: TalkShowActivity, intent: Intent) {
    activity.submitControl(intent)
}

private fun buildIntent(cmd: String, extra: Intent.() -> Unit = {}): Intent =
    Intent(TalkShowControlRouter.ACTION_TALKSHOW_CONTROL)
        .putExtra(TalkShowControlRouter.EXTRA_CMD, cmd)
        .putExtra(TalkShowControlRouter.EXTRA_REQUEST_ID, "ui-$cmd-${System.nanoTime()}")
        .apply(extra)

private fun cameraIntent(shot: String): Intent = buildIntent("camera") {
    putExtra(TalkShowControlRouter.EXTRA_SHOT, shot)
}

@Composable
private fun ControlButton(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, enabled = enabled,
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = Color(0x99415465), contentColor = Color.White,
            disabledContainerColor = Color(0x55415465), disabledContentColor = Color(0x99FFFFFF),
        ), contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 2.dp)) {
        Text(label, fontSize = 11.sp)
    }
}

// ── 展示格式化 ─────────────────────────────────────────────────────────

/** 引擎事件 → 横幅一行；null = 不上横幅（高频/噪声事件）。 */
private fun formatEvent(rig: TalkShowRig, event: TalkShowEvent): String? = when (event) {
    is TalkShowEvent.ShowStateChanged -> "状态 → ${event.state.name}（${event.reason}）"
    is TalkShowEvent.TurnStarted ->
        "▶ ${rig.parts[event.turn.speakerId]?.dto?.name ?: event.turn.speakerId}·${kindLabel(event.turn.kind)}开讲"
    is TalkShowEvent.TurnEnded ->
        if (event.reason == com.neethu.orchestrator.talkshow.TalkShowTurnEndReason.COMPLETED) null
        else "⚠ ${rig.parts[event.speakerId]?.dto?.name ?: event.speakerId} 发言${event.reason.name}"
    is TalkShowEvent.RoundCompleted -> "话题 ${event.roundIndex} 收尾"
    is TalkShowEvent.PerformStarted ->
        "🎁 ${rig.parts[event.performerId]?.dto?.name ?: event.performerId} 才艺表演"
    is TalkShowEvent.Rejected -> "⚠ 拒绝 ${event.command}：${event.reason}"
    is TalkShowEvent.SpeechAudioStarted, is TalkShowEvent.TranscriptAppended -> null
}

private fun kindLabel(kind: TurnKind): String = when (kind) {
    TurnKind.OPENING -> "开场白"
    TurnKind.CHAT -> "唠嗑"
    TurnKind.GIFT_THANKS -> "礼物答谢"
    TurnKind.FOLLOW_THANKS -> "关注答谢"
    TurnKind.LIKE_MILESTONE -> "点赞播报"
    TurnKind.IDLE_CHAT -> "寒暄"
    TurnKind.GIFT_PERFORM -> "才艺表演"
}
