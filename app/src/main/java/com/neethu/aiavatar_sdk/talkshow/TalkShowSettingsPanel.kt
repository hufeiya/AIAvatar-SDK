package com.neethu.aiavatar_sdk.talkshow

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neethu.aiavatar_sdk.AiProvider
import com.neethu.orchestrator.talkshow.ShowState
import com.neethu.orchestrator.talkshow.TalkShowIds

/**
 * 脱口秀半屏设置面板（docs/talkshow-feasibility.md §10.2「UI 形态」）。TalkShowActivity
 * 底部控制栏「⚙ 设置」弹出：三个 Tab（主持人 A / 主持人 B / 直播间），只读写
 * talkshow_* 键（[TalkShowHostSlot]/[TalkShowLivePrefs]/特写上限），独立于主界面
 * 全局设置 ui/SettingsScreen.kt——控件全部面板内自绘（OutlinedTextField +
 * DropdownMenu），不引用任何全局设置组件。
 *
 * 写回纪律（§10.2「改动即时落盘，重启生效」）：每个控件 onValueChange 即写
 * SharedPreferences（save 同步 apply），面板底部常驻「重启直播生效」提示与
 * 「重载舞台」按钮——重载走 TalkShowControlRouter 的 load 命令通道（同构辩论
 * 「重新载入」），直播中（RUNNING/PAUSED）由路由拒绝，避免热重建舞台。
 *
 * 字段（§10.1 键表 / §10.3 目录约束）：主持人页 = 名字、模型路径（asset:/file:）、
 * LLM 服务商下拉（[AiProvider] 全目录）、模型名（留空 = 服务商默认）、音色下拉
 * （[TalkShowSettings.VOLCANO_VOICES]，目录外音色会被 SDK 静默换默认，故下拉
 * 限制可选集）、persona/context 多行；直播间页 = mode 下拉（mock/watcher/sidecar）、
 * 连接参数按 mode 显隐（watcher → 房间URL/cookie/ws地址；sidecar → sidecar地址
 * +cookie 可选鉴权；mock → 无）、特写上限秒数（存毫秒，非正不落盘）。
 */

private enum class PanelTab(val label: String) { HOST_A("主持人 A"), HOST_B("主持人 B"), LIVE("直播间") }

@Composable
fun TalkShowSettingsPanel(
    visible: Boolean,
    /** 重载按钮门控：直播中/装配中禁用（路由 load 会拒绝，按钮先行反馈）。 */
    showState: ShowState,
    onDismiss: () -> Unit,
    /** 「重载舞台」→ Activity 的命令通道 load（重启直播使改动生效）。 */
    onReload: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!visible) return
    val context = LocalContext.current
    val sp = remember(visible) { TalkShowSettings.prefs(context) }
    // 每次打开重读 prefs（remember(visible)）：外部改动/上次写盘都能取到最新值
    var hostA by remember(visible) { mutableStateOf(TalkShowHostSlot.load(sp, TalkShowIds.A)) }
    var hostB by remember(visible) { mutableStateOf(TalkShowHostSlot.load(sp, TalkShowIds.B)) }
    var live by remember(visible) { mutableStateOf(TalkShowLivePrefs.load(sp)) }
    var tab by rememberSaveable { mutableStateOf(PanelTab.HOST_A.name) }
    val currentTab = runCatching { PanelTab.valueOf(tab) }.getOrDefault(PanelTab.HOST_A)

    Surface(
        color = Color(0xF50F141B),
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
            .padding(10.dp)
            .fillMaxWidth(0.82f)
            .fillMaxHeight(0.66f),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            // ── 标题行 ──────────────────────────────────────────────────
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("脱口秀设置", color = Color(0xFFE6EDF3), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                Text(
                    "关闭 ✕",
                    color = Color(0xFF8B949E), fontSize = 12.sp,
                    modifier = Modifier.clickable { onDismiss() }.padding(4.dp),
                )
            }
            // ── Tab 行 ─────────────────────────────────────────────────
            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PanelTab.entries.forEach { t ->
                    FilledTonalButton(
                        onClick = { tab = t.name },
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = if (t == currentTab) Color(0xFF2EA043) else Color(0x99415465),
                            contentColor = Color.White,
                        ),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) {
                        Text(t.label, fontSize = 12.sp)
                    }
                }
            }
            // ── 字段区 ─────────────────────────────────────────────────
            Column(
                Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(top = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (currentTab) {
                    PanelTab.HOST_A -> HostFields(
                        slot = hostA,
                        title = "主持人 A（开场主讲）",
                        onUpdate = { next ->
                            hostA = next
                            TalkShowHostSlot.save(sp, TalkShowIds.A, next)
                        },
                    )
                    PanelTab.HOST_B -> HostFields(
                        slot = hostB,
                        title = "主持人 B",
                        onUpdate = { next ->
                            hostB = next
                            TalkShowHostSlot.save(sp, TalkShowIds.B, next)
                        },
                    )
                    PanelTab.LIVE -> LiveFields(
                        live = live,
                        onUpdate = { next ->
                            live = next
                            TalkShowLivePrefs.save(sp, next)
                        },
                    )
                }
            }
            // ── 底部：生效提示 + 重载 ──────────────────────────────────
            Row(
                Modifier.padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "改动已即时保存 · 重启直播生效（重载舞台，或退出本页重进自动载入）",
                    color = Color(0xFFF2CC60), fontSize = 11.sp, modifier = Modifier.weight(1f),
                )
                val reloadEnabled = showState == ShowState.READY ||
                    showState == ShowState.STOPPED || showState == ShowState.IDLE
                FilledTonalButton(
                    onClick = onReload,
                    enabled = reloadEnabled,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = Color(0x99415465), contentColor = Color.White,
                        disabledContainerColor = Color(0x55415465), disabledContentColor = Color(0x99FFFFFF),
                    ),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                ) {
                    Text(if (reloadEnabled) "重载舞台" else "直播中不可重载", fontSize = 11.sp)
                }
            }
        }
    }
}

// ── 主持人 Tab ─────────────────────────────────────────────────────────

@Composable
private fun HostFields(
    slot: TalkShowHostSlot,
    title: String,
    onUpdate: (TalkShowHostSlot) -> Unit,
) {
    Text(title, color = Color(0xFF79C0FF), fontSize = 13.sp, fontWeight = FontWeight.Bold)
    LabeledTextField(
        label = "名字",
        value = slot.name,
        onValue = { onUpdate(slot.copy(name = it)) },
    )
    LabeledTextField(
        label = "模型路径（asset:… / file:…）",
        value = slot.model,
        onValue = { onUpdate(slot.copy(model = it)) },
        supportingText = "asset: 走内置资产；file: 相对路径落在 files/talkshow/ 下",
    )
    DropdownField(
        label = "LLM 服务商",
        value = slot.provider.label,
        options = AiProvider.entries.map { it.label },
        onSelect = { label ->
            AiProvider.entries.firstOrNull { it.label == label }?.let { onUpdate(slot.copy(provider = it)) }
        },
    )
    LabeledTextField(
        label = "模型名（留空 = 服务商默认）",
        value = slot.llmModel,
        onValue = { onUpdate(slot.copy(llmModel = it)) },
    )
    DropdownField(
        label = "火山音色（目录外会被静默换默认）",
        value = slot.voice,
        options = TalkShowSettings.VOLCANO_VOICES,
        onSelect = { onUpdate(slot.copy(voice = it)) },
    )
    LabeledTextField(
        label = "人设 persona（system prompt）",
        value = slot.persona,
        onValue = { onUpdate(slot.copy(persona = it)) },
        minLines = 3,
        maxLines = 6,
    )
    LabeledTextField(
        label = "开场语境 context（OPENING 首轮注入）",
        value = slot.context,
        onValue = { onUpdate(slot.copy(context = it)) },
        minLines = 3,
        maxLines = 6,
    )
}

// ── 直播间 Tab ─────────────────────────────────────────────────────────

@Composable
private fun LiveFields(
    live: TalkShowLivePrefs,
    onUpdate: (TalkShowLivePrefs) -> Unit,
) {
    Text("直播间", color = Color(0xFF79C0FF), fontSize = 13.sp, fontWeight = FontWeight.Bold)
    DropdownField(
        label = "弹幕源模式",
        value = live.mode.stored,
        options = TalkShowLiveMode.entries.map { it.stored },
        optionLabel = { mode ->
            when (TalkShowLiveMode.fromStored(mode)) {
                TalkShowLiveMode.MOCK -> "mock（内置模拟弹幕，无网演示）"
                TalkShowLiveMode.WATCHER -> "watcher（直嵌直播间，依赖未实现）"
                TalkShowLiveMode.SIDECAR -> "sidecar（PC 程序推事件）"
                null -> mode
            }
        },
        onSelect = { mode ->
            TalkShowLiveMode.fromStored(mode)?.let { onUpdate(live.copy(mode = it)) }
        },
    )
    when (live.mode) {
        TalkShowLiveMode.MOCK ->
            Text("模拟弹幕按 assets/talkshow/danmaku_sim.json 时间轴回放，无需连接参数。", color = Color(0xFF8B949E), fontSize = 11.sp)
        TalkShowLiveMode.WATCHER -> {
            LabeledTextField("房间 URL", live.roomUrl, { onUpdate(live.copy(roomUrl = it)) })
            LabeledTextField("Cookie（抓包复制，风控敏感）", live.cookie, { onUpdate(live.copy(cookie = it)) })
            LabeledTextField("WS 地址（可选覆盖）", live.wsUrl, { onUpdate(live.copy(wsUrl = it)) })
        }
        TalkShowLiveMode.SIDECAR -> {
            LabeledTextField("Sidecar 地址（如 http://192.168.1.5:9000/stream）", live.sidecarUrl, { onUpdate(live.copy(sidecarUrl = it)) })
            LabeledTextField("Cookie（可选，透传给 sidecar 鉴权）", live.cookie, { onUpdate(live.copy(cookie = it)) })
        }
    }
    MaxCloseupField()
}

/** 特写上限（秒 → 毫秒落盘）；非法/非正输入不写盘，保持旧值（§8 防特写粘连）。 */
@Composable
private fun MaxCloseupField() {
    val context = LocalContext.current
    val sp = remember { TalkShowSettings.prefs(context) }
    var text by remember { mutableStateOf((TalkShowSettings.loadMaxCloseupMs(sp) / 1000L).toString()) }
    LabeledTextField(
        label = "特写上限（秒）",
        value = text,
        onValue = { raw ->
            text = raw
            raw.trim().toLongOrNull()?.takeIf { it > 0 }?.let { sec ->
                TalkShowSettings.saveMaxCloseupMs(sp, sec * 1000L)
            }
        },
        keyboardType = KeyboardType.Number,
        supportingText = "单次特写最长时长，超时强制回双人同框（默认 8 秒）",
    )
}

// ── 通用控件（面板内自绘，不引用 ui/SettingsScreen.kt）─────────────────

@Composable
private fun LabeledTextField(
    label: String,
    value: String,
    onValue: (String) -> Unit,
    modifier: Modifier = Modifier,
    minLines: Int = 1,
    maxLines: Int = 1,
    keyboardType: KeyboardType = KeyboardType.Text,
    supportingText: String? = null,
) {
    Column(modifier) {
        OutlinedTextField(
            value = value,
            onValueChange = onValue,
            label = { Text(label) },
            minLines = minLines,
            maxLines = maxLines,
            singleLine = maxLines == 1,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            colors = PanelFieldColors,
            modifier = Modifier.fillMaxWidth(),
        )
        supportingText?.let {
            Text(it, color = Color(0xFF6E7681), fontSize = 10.sp, modifier = Modifier.padding(start = 4.dp, top = 2.dp))
        }
    }
}

@Composable
private fun DropdownField(
    label: String,
    value: String,
    options: List<String>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    optionLabel: (String) -> String = { it },
) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier) {
        Box {
            OutlinedTextField(
                value = value,
                onValueChange = {},
                readOnly = true,
                label = { Text(label) },
                trailingIcon = { Text(if (expanded) "▲" else "▼", color = Color(0xFF8B949E), fontSize = 11.sp) },
                colors = PanelFieldColors,
                modifier = Modifier.fillMaxWidth(),
            )
            // 透明点击层盖在只读输入框上，整框可点开下拉
            Box(
                Modifier
                    .matchParentSize()
                    .clickable { expanded = true },
            )
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier.widthIn(max = 420.dp).background(Color(0xFF161B22)),
            ) {
                options.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(optionLabel(option), color = Color(0xFFE6EDF3), fontSize = 12.sp) },
                        onClick = {
                            expanded = false
                            onSelect(option)
                        },
                    )
                }
            }
        }
    }
}

/** 深色面板上的输入框配色（面板自绘，脱离全局主题）。 */
private val PanelFieldColors
    @Composable get() = OutlinedTextFieldDefaults.colors(
        focusedTextColor = Color.White,
        unfocusedTextColor = Color(0xFFE6EDF3),
        cursorColor = Color(0xFF79C0FF),
        focusedBorderColor = Color(0xFF79C0FF),
        unfocusedBorderColor = Color(0x668B949E),
        focusedLabelColor = Color(0xFF79C0FF),
        unfocusedLabelColor = Color(0xFF8B949E),
    )
