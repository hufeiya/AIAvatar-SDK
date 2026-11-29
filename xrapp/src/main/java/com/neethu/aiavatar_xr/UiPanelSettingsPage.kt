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
 * 保存按钮(分片4 接线):整份提交草稿(五字段 mergeInto base)→ [onSave]
 * → XrCompanionHost.apply(next, previous) → rebuildSession;状态行随
 * [onApplyStatus] 直显四态(已保存/正在应用…/已生效/失败:<原因>;渲染经
 * [XrStatusOwner.settingsStatusLine] 正本——阶段3 遗留 #8 收口:人物事务认领
 * 共享状态机期间 AI 四态行隐藏,见该方法 KDoc 与残留声明),busy(SAVED/
 * APPLYING)期间按钮禁用。显式决策(评审意见9)见 [SettingsFormState] 类 KDoc:
 * 本阶段表单不做前置校验。
 */
class UiPanelSettingsPage(
    private val themed: Context,
    /** 打开设置页时的草稿源(UiPanel 注入:loadAiPrefs 快照)。 */
    private val loadDraft: () -> AiChatPrefs,
    /**
     * 保存提交(UiPanel 注入 → MainActivity → XrCompanionHost.apply):next =
     * [SettingsFormState.mergeInto] 合并后的整份配置,previous = 草稿 base
     * (进设置页时的 loadAiPrefs 快照;音色写回检测基准/失败臂恢复源)。
     */
    private val onSave: (next: AiChatPrefs, previous: AiChatPrefs) -> Unit,
    /** UiPanel 编辑框工厂(内置键盘焦点链;onChanged=文本回写草稿钩子)。 */
    private val makeEditor: (hint: String, onChanged: () -> Unit) -> EditText,
    /** 变化驱动绘制的重画触发(UiPanel.markDirty)。 */
    private val markDirty: () -> Unit,
    private val log: (String) -> Unit,
) {

    private var state: SettingsFormState? = null

    /** 保存按钮(busy 期间禁用,[onApplyStatus] 统一刷新)。 */
    private var saveButton: Button? = null

    /** 应用状态行(四态直显;IDLE 隐藏)。 */
    private var statusView: TextView? = null

    // 回显/行引用(refresh 更新;build 建树期一次性赋值)
    private var providerEcho: TextView? = null
    private var modelEcho: TextView? = null
    private var voiceEcho: TextView? = null
    private var voiceHintView: TextView? = null
    private var modelCycleRow: View? = null
    private var customModelRow: View? = null
    private var baseUrlRow: View? = null
    private var keyLabelView: TextView? = null
    private var keyEchoView: TextView? = null
    private var baseUrlEditor: EditText? = null
    private var customModelEditor: EditText? = null
    private var keyEditor: EditText? = null

    /**
     * 进入设置页(切页/开面板):首次进入载入草稿快照;已载入则**保留草稿**
     * (分片4 定稿语义:切页/关板不再丢弃未保存编辑,APPLYING 期间切页回来
     * 草稿仍在)。草稿重载只发生在 [onApplyStatus] 的 APPLIED 后(与落盘配置
     * 对齐);FAILED 不重载——保留用户提交稿,「重试 = 再按保存」才有效。
     */
    fun onEnter() {
        if (state == null) reloadDraft()
        refresh()
    }

    /** 草稿重载(loadAiPrefs 快照;回显经 toLogSummary,Key 明文不进日志)。 */
    private fun reloadDraft() {
        state = SettingsFormState.from(loadDraft())
        log("UI-PANEL-SETTINGS: 草稿载入 ${state?.toLogSummary()}")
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

        // ── 音色(‹ › 循环;留空=默认;清单按解析后 TTS 服务商出,与手机正本同口径)──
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
        // 提示行内容随草稿的 TTS 服务商/引擎变(refresh 统一刷;建树期占位)
        val voiceHintRow = hint("")
        voiceHintView = voiceHintRow
        list.addView(voiceHintRow)

        // ── 保存并生效(分片4 接线):整份提交草稿 → [onSave] → XrCompanionHost
        //    .apply(next, previous);busy(SAVED/APPLYING)期间禁用([onApplyStatus])──
        val save = Button(themed).apply {
            text = "保存并生效"
            textSize = 28f
            setPadding(0, 14, 0, 14)
            // 首次进设置页载入草稿后由 onApplyStatus 启用(双保险:state 未载/在途禁用)
            isEnabled = false
            alpha = 0.55f
            lightBackground()
            setTextColor(COLOR_CONTROL_TEXT)
            clickWhenDetached { submitDraft() }
        }
        saveButton = save
        list.addView(save, rowParams())

        // 状态行(计划 §6.1 四态直显:已保存/正在应用…/已生效/失败:<原因>;
        // 文案正本 XrApplyStatus.statusLine,纯 JVM 锁定;IDLE 隐藏本行)
        val status = TextView(themed).apply {
            textSize = 26f
            setTextColor(COLOR_TEXT)
            setPadding(0, 4, 0, 4)
            visibility = View.GONE
        }
        statusView = status
        list.addView(status, rowParams())

        list.addView(hint(
            "保存 = 整份提交草稿→UpdateAiSettings 全量落盘→重建会话生效;失败直显原因," +
                "重试=再按保存。显式决策(评审9):本阶段表单不做前置校验——" +
                "未填 Key/空 baseUrl 均可保存,装配失败走 FAILED 回显或纯 TTS 会话兜底。"))
        return list
    }

    // ── 应用状态回推 / 保存提交(分片4;UiPanel.onApplyStatus 主线程转发)──────

    /**
     * 应用状态回推(UiPanel.onApplyStatus 转发,主线程):状态行渲染经
     * [XrStatusOwner.settingsStatusLine] 正本(阶段3 遗留 #8 收口)+ busy
     * (SAVED/APPLYING)期间保存按钮禁用;APPLIED 后草稿重载一次(与落盘
     * 配置对齐,后续编辑的 base 不落旧值)。重画由调用方 markDirty 统一触发。
     *
     * @param charTxInFlight 人物事务在途旗(UiPanel 读 charTxState 缝现判,带默认
     *   false 保既有调用点编译):true = 人物事务正认领共享状态机,本页状态行
     *   隐藏(机器上的 SAVED/APPLYING/APPLIED/FAILED 描述的是人物事务推进,
     *   AI 四态文案不渗到设置页——「已生效」不属于没保存过 AI 配置的用户)。
     *   false = [XrApplyStatus.statusLine] 原文直显(IDLE 隐藏该行)。
     *
     * 已知残留(如实声明,不扩):**ctx 操作(上下文切换/新建/删除)认领共享
     * 状态机期间的四态渗漏仍在**——状态机无 owner 字段,UiPanel 无法判别
     * 「机器上的在途态属于谁」,扩 owner 字段 = 状态机 API 面变更,归后续分片;
     * 本收口只解决人物事务一族的张冠李戴,缺陷范围与收口前相同,不劣化。
     */
    fun onApplyStatus(status: XrApplyStatus, charTxInFlight: Boolean = false) {
        val line = XrStatusOwner.settingsStatusLine(status, charTxInFlight)
        statusView?.text = line.orEmpty()
        statusView?.visibility = if (line == null) View.GONE else View.VISIBLE
        saveButton?.let { b ->
            val enabled = !status.busy && state != null
            b.isEnabled = enabled
            b.alpha = if (enabled) 1f else 0.55f
        }
        if (status.phase == ApplyPhase.APPLIED) {
            reloadDraft()
            refresh()
        }
    }

    /**
     * 保存提交(「保存并生效」按钮):五字段覆盖 base 产出整份配置交 [onSave]
     * → XrCompanionHost.apply。回显只走 [SettingsFormState.toLogSummary],
     * Key 明文不进日志/状态行(计划 §6.3);连按由 apply 入口 busy 闸拒绝。
     */
    private fun submitDraft() {
        val s = state ?: return
        log("UI-PANEL-SETTINGS: 提交保存 ${s.toLogSummary()}")
        onSave(s.mergeInto(s.base), s.base)
    }

    // ── XR_CMD panel 冒烟缝(分片5;UiPanel 经此读写草稿,与手指编辑同一条数据路径)──

    /**
     * 当前草稿(null=尚未载入,UiPanel 冒烟侧先经 [onEnter] 载入)。暴露的是
     * [SettingsFormState] 本体——冒烟 form get/set 与手指编辑操作同一个对象,
     * 不另设第二份草稿(口径:同一条数据路径)。
     */
    fun smokeDraft(): SettingsFormState? = state

    /** 冒烟写入后的回显刷新(与 [mutate] 同款:刷回显+触发重画;编辑框内容随稿同步)。 */
    fun smokeAfterWrite() {
        refresh()
        markDirty()
    }

    // ── 草稿变化 → 回显刷新(变化驱动绘制由 mutate 末尾 markDirty 触发)────────

    /** 每次草稿变更后刷新回显/显隐/编辑框内容(编辑框 setText 只在值变化时)。 */
    private fun refresh() {
        val s = state ?: return
        providerEcho?.text = s.providerDisplay
        modelEcho?.text = s.llmModelDisplay
        voiceEcho?.text = s.voiceDisplay
        voiceHintView?.text = s.voiceHint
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
