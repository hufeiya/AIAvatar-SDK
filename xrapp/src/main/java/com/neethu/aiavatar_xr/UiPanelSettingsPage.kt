package com.neethu.aiavatar_xr

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.neethu.avatarcompanion.ai.AiChatPrefs

/**
 * 设置页 AI 表单(阶段2 分片3;docs/xr-app-feature-port-plan.md §3「AI 配置」
 * 行):服务商/模型/自定义地址/Key/音色 五字段,草稿读写只经
 * [SettingsFormState],不直接碰 prefs;打开设置页时由 [onEnter] 从
 * loadAiPrefs 快照载入(UiPanel 注入 [loadDraft])。
 *
 * 控件纪律(POC §3 坑清单,docs/xr-ui-panel-poc.md):
 * - 无 Spinner/弹窗——分离视图没有可靠弹层路径,「下拉」一律 ‹ › 循环按钮
 *   (Button + [clickWhenDetached] UP 直调,POC §3-3),标签回显当前值;
 * - 文本输入=面板内置键盘(系统 IME 不可达,POC §1 实证):编辑框经 UiPanel
 *   注入的 [makeEditor] 工厂创建(焦点/键盘按需显隐/光标心跳统一接线),
 *   文本变化经回调回写草稿;
 * - Key 编辑框套 PasswordTransformationMethod(POC 已验遮罩),回显一律
 *   [SettingsFormState.maskSecret],明文不进日志/state(计划 §6.3);
 * - 配色沿用 POC §3-5:控件亮底 #E6E6E6/#F2F2F2 + 深字 #161616(与
 *   UiPanel.lightStyle/makeEditor 同款)。
 *
 * 保存按钮本片为占位禁用态(分片4 接线:整份提交 XrCompanionHost.apply);
 * 本片独立提交后行为=可浏览可编辑草稿,不落盘。显式决策(评审意见9)见
 * [SettingsFormState] 类 KDoc:本阶段表单不做前置校验。
 */
class UiPanelSettingsPage(
    private val themed: Context,
    /** 打开设置页时的草稿源(UiPanel 注入:loadAiPrefs 快照)。 */
    private val loadDraft: () -> AiChatPrefs,
    /** UiPanel 编辑框工厂(内置键盘焦点链;onChanged=文本回写草稿钩子)。 */
    private val makeEditor: (hint: String, onChanged: () -> Unit) -> EditText,
    /** 变化驱动绘制的重画触发(UiPanel.markDirty)。 */
    private val markDirty: () -> Unit,
    private val log: (String) -> Unit,
) {

    private var state: SettingsFormState? = null

    // 回显/行引用(refresh 更新;build 建树期一次性赋值)
    private var providerEcho: TextView? = null
    private var modelEcho: TextView? = null
    private var voiceEcho: TextView? = null
    private var modelCycleRow: View? = null
    private var customModelRow: View? = null
    private var baseUrlRow: View? = null
    private var keyLabelView: TextView? = null
    private var keyEchoView: TextView? = null
    private var baseUrlEditor: EditText? = null
    private var customModelEditor: EditText? = null
    private var keyEditor: EditText? = null

    /**
     * 进入设置页(切页/开面板):重载草稿快照并刷新回显。每次进入都重载
     * (本片草稿不持久,切页/关板即丢弃未保存编辑;分片4 接保存链时一并
     * 定稿语义)。
     */
    fun onEnter() {
        state = SettingsFormState.from(loadDraft())
        log("UI-PANEL-SETTINGS: 草稿载入 ${state?.toLogSummary()}")
        refresh()
    }

    /** 建树期调用一次:整页表单。行显隐/回显/编辑框内容由 [refresh] 随草稿刷。 */
    fun build(): View {
        val list = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(4, 0, 4, 0)
        }

        // ── 服务商(‹ › 循环;切商 Key 行随新商重载既有值)────────────────────
        list.addView(sectionTitle("服务商"))
        val providerRow = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val providerEchoView = echoView()
        providerEcho = providerEchoView
        providerRow.addView(providerEchoView, echoParams())
        providerRow.addView(cycleButton("‹") { mutate { state?.cycleProvider(-1) } })
        providerRow.addView(cycleButton("›") { mutate { state?.cycleProvider(1) } })
        list.addView(providerRow, rowParams())
        list.addView(hint("‹ › 循环选择服务商;切换后 Key 行按新服务商重载既有值" +
            "(未保存的旧商输入不跟随)"))

        // ── 大模型(目录商 ‹ › 循环;CUSTOM 换键盘手输,两行互斥显隐)──────────
        val cycleBlock = LinearLayout(themed).apply { orientation = LinearLayout.VERTICAL }
        cycleBlock.addView(sectionTitle("大模型"))
        val modelRow = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val modelEchoView = echoView()
        modelEcho = modelEchoView
        modelRow.addView(modelEchoView, echoParams())
        modelRow.addView(cycleButton("‹") { mutate { state?.cycleLlmModel(-1) } })
        modelRow.addView(cycleButton("›") { mutate { state?.cycleLlmModel(1) } })
        cycleBlock.addView(modelRow, rowParams())
        cycleBlock.addView(hint("‹ › 循环模型清单;留空=服务商默认(resolveLlmModel 解析)"))
        modelCycleRow = cycleBlock

        val customModelBlock = LinearLayout(themed).apply { orientation = LinearLayout.VERTICAL }
        customModelBlock.addView(sectionTitle("模型名(自定义端点)"))
        val customModelInput = makeEditor("手填模型 id(透传不走目录)") {
            state?.setLlmModel(customModelEditor?.text?.toString().orEmpty())
        }
        customModelEditor = customModelInput
        customModelBlock.addView(customModelInput, editorParams())
        customModelBlock.addView(hint("自定义端点模型名原样透传,不走目录校验"))
        customModelRow = customModelBlock

        list.addView(cycleBlock)
        list.addView(customModelBlock)

        // ── 自定义地址(仅 CUSTOM 显示)───────────────────────────────────────
        val baseUrlBlock = LinearLayout(themed).apply { orientation = LinearLayout.VERTICAL }
        baseUrlBlock.addView(sectionTitle("自定义地址"))
        val baseUrlInput = makeEditor("https://…(OpenAI 兼容)") {
            state?.setCustomBaseUrl(baseUrlEditor?.text?.toString().orEmpty())
        }
        baseUrlEditor = baseUrlInput
        baseUrlBlock.addView(baseUrlInput, editorParams())
        baseUrlBlock.addView(hint("仅自定义端点显示:中转站/本地 ollama 的 OpenAI 兼容 baseUrl"))
        baseUrlRow = baseUrlBlock
        list.addView(baseUrlBlock)

        // ── API Key(按商路由;PasswordTransformation 遮罩,POC 已验)──────────
        val keyTitle = sectionTitle("")
        keyLabelView = keyTitle
        list.addView(keyTitle)
        val keyInput = makeEditor("") {
            state?.setApiKey(keyEditor?.text?.toString().orEmpty())
        }.apply { transformationMethod = PasswordTransformationMethod.getInstance() }
        keyEditor = keyInput
        list.addView(keyInput, editorParams())
        val keyEcho = hint("")
        keyEchoView = keyEcho
        list.addView(keyEcho)

        // ── 音色(‹ › 循环;留空=默认)───────────────────────────────────────
        list.addView(sectionTitle("音色"))
        val voiceRow = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val voiceEchoView = echoView()
        voiceEcho = voiceEchoView
        voiceRow.addView(voiceEchoView, echoParams())
        voiceRow.addView(cycleButton("‹") { mutate { state?.cycleVoice(-1) } })
        voiceRow.addView(cycleButton("›") { mutate { state?.cycleVoice(1) } })
        list.addView(voiceRow, rowParams())
        list.addView(hint("‹ › 循环音色清单(存储值带服务商前缀);留空=默认音色"))

        // ── 保存(占位禁用态;分片4 接线)──────────────────────────────────────
        val save = Button(themed).apply {
            text = "保存并应用"
            textSize = 28f
            setPadding(0, 14, 0, 14)
            isEnabled = false  // 分片4 接线:整份提交草稿 → XrCompanionHost.apply
            alpha = 0.55f
            lightBackground()
            setTextColor(COLOR_CONTROL_TEXT)
        }
        list.addView(save, rowParams())
        list.addView(hint(
            "保存链(分片4 接线):整份提交草稿→UpdateAiSettings 全量落盘→重建会话生效;" +
                "失败回显原因或恢复旧配置。显式决策(评审9):本阶段表单不做前置校验——" +
                "未填 Key/空 baseUrl 均可保存,装配失败走 FAILED 回显或纯 TTS 会话兜底。"))
        return list
    }

    // ── 草稿变化 → 回显刷新(变化驱动绘制由 mutate 末尾 markDirty 触发)────────

    /** 每次草稿变更后刷新回显/显隐/编辑框内容(编辑框 setText 只在值变化时)。 */
    private fun refresh() {
        val s = state ?: return
        providerEcho?.text = s.providerDisplay
        modelEcho?.text = s.llmModelDisplay
        voiceEcho?.text = s.voiceDisplay
        modelCycleRow?.visibility = if (s.llmModelKeyboardInput) View.GONE else View.VISIBLE
        customModelRow?.visibility = if (s.llmModelKeyboardInput) View.VISIBLE else View.GONE
        baseUrlRow?.visibility = if (s.customBaseUrlVisible) View.VISIBLE else View.GONE
        keyLabelView?.text = s.keyLabel
        keyEchoView?.text = "占位:${s.keyHint} · 当前:${s.maskSecret()}"
        baseUrlEditor?.let { setTextIfChanged(it, s.customBaseUrl) }
        customModelEditor?.let { setTextIfChanged(it, s.llmModel) }
        keyEditor?.let {
            it.hint = s.keyHint
            setTextIfChanged(it, s.apiKey)
        }
    }

    /** 循环按钮的统一变更路径:改草稿 → 刷回显 → 触发重画。 */
    private inline fun mutate(block: () -> Unit) {
        block()
        refresh()
        markDirty()
    }

    /** 编辑框内容只在值变化时 setText(避免重载草稿时打掉光标/重复触发监听)。 */
    private fun setTextIfChanged(ed: EditText, value: String) {
        if (ed.text?.toString() == value) return
        ed.setText(value)
    }

    // ── 控件样式(POC §3-5:亮底深字;常量与 UiPanel 同值,页内自持)────────────

    private fun sectionTitle(s: String): TextView = TextView(themed).apply {
        text = s
        textSize = 26f
        setTextColor(COLOR_TITLE)
        setPadding(0, 14, 0, 4)
        paint.isFakeBoldText = true
    }

    private fun echoView(): TextView = TextView(themed).apply {
        textSize = 26f
        setTextColor(COLOR_TEXT)
        setPadding(8, 8, 8, 8)
    }

    private fun hint(s: String): TextView = TextView(themed).apply {
        text = s
        textSize = 22f
        setTextColor(COLOR_SUBTLE)
        setPadding(0, 2, 0, 8)
    }

    /** ‹ › 循环按钮(UP 时直调 performClick,分离视图 post 永不执行的 POC §3-3 坑)。 */
    private fun cycleButton(label: String, onClick: () -> Unit): Button = Button(themed).apply {
        text = label
        textSize = 26f
        setPadding(0, 8, 0, 8)
        lightBackground()
        setTextColor(COLOR_CONTROL_TEXT)
        clickWhenDetached(onClick)
    }

    /** 显式亮底(POC §3-5:主题默认按钮蓝黑难分;与 UiPanel.lightStyle 同款)。 */
    private fun Button.lightBackground() {
        background = GradientDrawable().apply {
            setColor(COLOR_CONTROL_BG)
            cornerRadius = 14f
        }
    }

    private fun rowParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    private fun echoParams() = LinearLayout.LayoutParams(
        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    private fun editorParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        setMargins(0, 4, 0, 4)
    }

    private companion object {
        /** 页面文字色(与 UiPanel.COLOR_ACCENT/COLOR_TEXT/COLOR_SUBTLE 同值)。 */
        val COLOR_TITLE = 0xFF7FDBFF.toInt()
        val COLOR_TEXT = 0xFFE8EAF0.toInt()
        val COLOR_SUBTLE = 0xFFB0B6C2.toInt()

        /** 控件亮底深字(POC §3-5)。 */
        val COLOR_CONTROL_BG = 0xFFE6E6E6.toInt()
        val COLOR_CONTROL_TEXT = 0xFF161616.toInt()
    }
}
