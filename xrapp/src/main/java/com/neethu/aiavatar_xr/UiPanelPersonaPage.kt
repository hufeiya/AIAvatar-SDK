package com.neethu.aiavatar_xr

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.neethu.avatarcompanion.liveness.MotionSettings
import kotlin.math.roundToInt

/**
 * 设置子页·拟人感(阶段4 分片「s4-panel-pages」;计划 §7 阶段4「实时设置:呼吸/
 * 视线/眨眼/表情参数」面板面,替换阶段2 PERSONA 占位 UiPanel.kt 原 :605-606):
 * - 三组开关 呼吸/视线微动/眨眼:点按**现读现翻转**(现值经 [load] 快照缝现读,
 *   建树快照不参与判定,lore 总开关同款)+ 立即持久热应用(经 [apply] 缝);
 * - 四滑杆 幅度/频率/抖动/间隔:SeekBar 天然可拖(不经 View.post,POC §3-3 实证
 *   ——SeekBar 不受「未 attach 的 View post 永不执行」坑影响),拖动中回显随动,
 *   **StopTracking 时提交**(松手才落,拖动过程零写动零应用);
 * - 七值回显行 + 「已生效(热应用)」瞬时状态行。
 *
 * 生效类定位(计划 §6.1 ①热应用类,**不走共享 XrApplyStatusMachine**):写键 +
 * applyLivenessSettings 即时生效,不重建会话、不设 busy 闸(与 lore 操作同款,
 * KDoc 载明);本页状态行 = 页面自带轻状态(进页重读快照即隐),与 AI 表单四态行
 * ([UiPanelSettingsPage],XrStatusOwner 仲裁)**物理隔离**——落实 stage3 §7
 * 「状态行归属届时理清」:拟人感生效不冒用 AI 配置的四态状态机,也不被 AI/人物
 * 事务的在途态污染。瞬时行文案 = [XrLivenessLine.APPLIED_ECHO] 正本(分片1
 * 「UI 行只消费不改写」纪律,不另造第二份「已生效」措辞)。
 *
 * 持久化正本(键名/默认值/取值域逐位兼容,禁发明新键、禁迁移旧数据):
 * 七键 motion_breath_enabled / motion_breath_amplitude / motion_breath_rate_bpm /
 * motion_saccade_enabled / motion_saccade_jitter / motion_blink_enabled /
 * motion_blink_interval_s,正本 = avatar-companion liveness/MotionSettings.kt
 * (:32-49;XR 用同一 demo_settings 文件同键读写,落盘在 [apply] 宿主缝内,
 * 本页不直接碰 prefs)。**七值快照类型 = [MotionSettings] 正本本体**(与
 * [XrLivenessLine] 解析/clamp/文案同源;页面不自造第二套七值结构)。
 *
 * 全部写路径收口 [XrLivenessLine.parseValue] 正本(与 `panel liveness set` 冒烟
 * 同一条解析/clamp 路径):开关翻转 = 翻转值按 on/off 串过 parseValue,滑杆提交 =
 * 步长取整值按字符串过 parseValue——页面不做第二套取值域判定,域常量直接取自
 * [XrLivenessLine.Field](幅度 0~2、频率 8~30、抖动 0~0.25、眨眼间隔 1~8);
 * 滑杆粒度(0.05/0.5/0.01/0.1)字符串化后 roundtrip 无损,parseValue 的 clamp
 * 对页内合法值恒为 no-op(域已按步长夹住)。
 *
 * 存续缝(宿主职责,本页不实现):会话(重)建后由 XrBrainHost 在 onSessionAvailable
 * 同位重放(UpdateLiveness.applyTo 正本);模型重载后呼吸经 XrAvatarPipeline
 * .breathSettings 重挂(loadModelBytes 清 breathEngine);视线/眨眼属 FaceDriver
 * 会话态(模型重载存活、会话重建靠重放)。XR 相机注视覆盖结论 = 呼吸/视线/眨眼
 * 三项全支持(FaceDriver GazeMode.CAMERA 基准 = XR 头部位姿 =「看向用户」语义
 * 天然成立),本页无需标注不支持项。
 *
 * 数据纪律:读 = 同步快照缝([load],onEnter 整页回显);写 = [apply] 缝
 * (持久 + 热应用一体,宿主内收口,主线程);无 busy 耦合,按钮/滑杆恒可用,
 * 连按 = 幂等覆写。
 */
class UiPanelPersonaPage(
    private val themed: Context,
    /**
     * 七值快照读缝(同步内存读;UiPanel 注入,S5 接线 = UpdateLiveness 快照:
     * 当前生效七值现读,demo_settings 同键集 loadMotionSettings 口径)。默认空
     * 实现 = 未接线语义(回显 [MotionSettings] 正本默认值)。
     */
    private val load: () -> MotionSettings,
    /**
     * 七值提交缝(持久落盘 saveMotionSettings + applyLivenessSettings 即时热应用
     * 一体;UiPanel 注入,S5 接线;主线程)。本页只交整份 [MotionSettings]
     * (现读 + 单字段覆写经 XrLivenessLine.parseValue),不拆分键写。默认空实现 =
     * 未接线语义(点击/提交无效果,S5 接线后生效)。
     */
    private val apply: (MotionSettings) -> Unit,
    /** 变化驱动绘制的重画触发(UiPanel.markDirty)。 */
    private val markDirty: () -> Unit,
    private val log: (String) -> Unit,
) {

    /** 滑杆规格(值域正本 = [XrLivenessLine.Field] 的 min/max + 页面步长)。 */
    private class SliderSpec(
        val min: Float,
        val max: Float,
        val step: Float,
    ) {
        /** 步数上界((max-min)/step;构造期整好,避免浮点尾差出界)。 */
        val maxProgress: Int = ((max - min) / step).roundToInt()

        /** 回显小数位(步长 ≥0.1 一位小数,更细则两位;roundtrip 无损口径)。 */
        val decimals: Int get() = if (step >= 0.1f) 1 else 2

        /** progress → 取值(min + n×step;四舍五入到步长,浮点尾差收口)。 */
        fun valueOf(progress: Int): Float {
            val v = min + progress.coerceIn(0, maxProgress) * step
            return "%.${decimals}f".format(v).toFloat()
        }

        /** 取值 → progress(按步长取整 + 夹界;浮点容差用 roundToInt)。 */
        fun progressOf(value: Float): Int =
            ((value - min) / step).roundToInt().coerceIn(0, maxProgress)
    }

    /** 四滑杆规格(域常量取自 XrLivenessLine.Field 正本;步长=页面编辑粒度)。 */
    private val ampSpec = SliderSpec(
        XrLivenessLine.Field.BREATH_AMP.min, XrLivenessLine.Field.BREATH_AMP.max, 0.05f)
    private val rateSpec = SliderSpec(
        XrLivenessLine.Field.BREATH_RATE.min, XrLivenessLine.Field.BREATH_RATE.max, 0.5f)
    private val jitterSpec = SliderSpec(
        XrLivenessLine.Field.JITTER.min, XrLivenessLine.Field.JITTER.max, 0.01f)
    private val intervalSpec = SliderSpec(
        XrLivenessLine.Field.BLINK_IVL.min, XrLivenessLine.Field.BLINK_IVL.max, 0.1f)

    // ── 回显/控件引用(build 建树期一次性赋值;refresh 随快照刷)────────────────

    private var breathToggle: Button? = null
    private var saccadeToggle: Button? = null
    private var blinkToggle: Button? = null
    private var ampSeekBar: SeekBar? = null
    private var rateSeekBar: SeekBar? = null
    private var jitterSeekBar: SeekBar? = null
    private var intervalSeekBar: SeekBar? = null
    private var ampEcho: TextView? = null
    private var rateEcho: TextView? = null
    private var jitterEcho: TextView? = null
    private var intervalEcho: TextView? = null

    /** 七值回显行(= [XrLivenessLine.valuesLine] 正本内容;refresh 统一刷)。 */
    private var valuesView: TextView? = null

    /** 「已生效(热应用)」瞬时状态行(页面轻状态;onEnter 重读快照即隐)。 */
    private var hotAppliedView: TextView? = null

    /** 建树期调用一次:整页。开关/滑杆位置/回显由 [onEnter]/控件回调刷新。 */
    fun build(): View {
        val list = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(4, 0, 4, 0)
        }

        // ── 三组开关(现读现翻转 + 立即持久热应用)──────────────────────────────
        list.addView(sectionTitle("拟人感"))
        val breath = actionButton("呼吸") { toggleBreath() }
        breathToggle = breath
        list.addView(breath, rowParams())
        val saccade = actionButton("视线微动") { toggleSaccade() }
        saccadeToggle = saccade
        list.addView(saccade, rowParams())
        val blink = actionButton("眨眼") { toggleBlink() }
        blinkToggle = blink
        list.addView(blink, rowParams())

        // ── 四滑杆(拖动中回显随动;StopTracking 提交)──────────────────────────
        list.addView(sectionTitle("参数(松手生效)"))
        ampEcho = addSlider(list, "幅度", ampSpec, { ampSeekBar = it }, XrLivenessLine.Field.BREATH_AMP)
        rateEcho = addSlider(list, "频率(bpm)", rateSpec, { rateSeekBar = it }, XrLivenessLine.Field.BREATH_RATE)
        jitterEcho = addSlider(list, "视线抖动", jitterSpec, { jitterSeekBar = it }, XrLivenessLine.Field.JITTER)
        intervalEcho = addSlider(list, "眨眼间隔(s)", intervalSpec, { intervalSeekBar = it }, XrLivenessLine.Field.BLINK_IVL)

        // ── 七值回显行 + 瞬时状态行 ────────────────────────────────────────────
        val values = TextView(themed).apply {
            textSize = 22f
            setTextColor(COLOR_TITLE)
            setPadding(0, 6, 0, 4)
        }
        valuesView = values
        list.addView(values, rowParams())
        val hot = TextView(themed).apply {
            textSize = 24f
            setTextColor(COLOR_TEXT)
            setPadding(0, 4, 0, 4)
            visibility = View.GONE
        }
        hotAppliedView = hot
        list.addView(hot, rowParams())

        list.addView(hint(
            "开关与滑杆立即持久 + 会话热应用(不重建会话);会话重建/模型重载后由宿主" +
                "重放存续。视线「看向用户」= XR 头部位姿基准,天然成立。"))
        return list
    }

    /**
     * 进入子页(切子导航/冒烟操作完成刷新):读 [load] 快照缝整页回显,并隐藏
     * 瞬时状态行(快照是唯一权威,页面轻状态不跨进页存续)。
     */
    fun onEnter() {
        hotAppliedView?.visibility = View.GONE
        refresh()
    }

    // ── 写路径(统一收口 XrLivenessLine.parseValue 正本 → [apply] 整份提交)──────

    private fun toggleBreath() {
        val cur = load()
        submitField(XrLivenessLine.Field.BREATH,
            if (!cur.breathEnabled) "on" else "off", "呼吸开关→${!cur.breathEnabled}")
    }

    private fun toggleSaccade() {
        val cur = load()
        submitField(XrLivenessLine.Field.SACCADE,
            if (!cur.saccadeEnabled) "on" else "off", "视线微动开关→${!cur.saccadeEnabled}")
    }

    private fun toggleBlink() {
        val cur = load()
        submitField(XrLivenessLine.Field.BLINK,
            if (!cur.blinkEnabled) "on" else "off", "眨眼开关→${!cur.blinkEnabled}")
    }

    /**
     * 统一提交路径:翻转值/滑杆值按字符串过 [XrLivenessLine.parseValue](与
     * `panel liveness set` 冒烟同一条解析/clamp 正本)→ [apply] 整份提交 → 刷
     * 回显 → 瞬时状态行「已生效(热应用)」([XrLivenessLine.APPLIED_ECHO] 正本)
     * → 重画。**不认领共享 XrApplyStatusMachine、不重建会话**(§6.1 ①热应用类,
     * 见类 KDoc)。parseValue Fail(页内构造值理论上不会)如实上屏不静默。
     */
    private fun submitField(field: XrLivenessLine.Field, raw: String, opDesc: String) {
        when (val parsed = XrLivenessLine.parseValue(load(), field, raw)) {
            is XrLivenessLine.ValueParse.Ok -> {
                log("UI-PANEL-PERSONA: $opDesc(热应用)")
                apply(parsed.updated)
                refresh()
                hotAppliedView?.text = XrLivenessLine.APPLIED_ECHO
                hotAppliedView?.visibility = View.VISIBLE
            }
            is XrLivenessLine.ValueParse.Fail -> {
                log("UI-PANEL-PERSONA: $opDesc 被拒: ${parsed.reason}")
                hotAppliedView?.text = "未生效: ${parsed.reason}"
                hotAppliedView?.visibility = View.VISIBLE
            }
        }
        markDirty()
    }

    /** 滑杆 StopTracking 提交(步长取整值按字符串过 parseValue 正本)。 */
    private fun commitSlider(field: XrLivenessLine.Field, spec: SliderSpec, progress: Int) {
        val v = spec.valueOf(progress)
        val label = when (field) {
            XrLivenessLine.Field.BREATH_AMP -> "呼吸幅度"
            XrLivenessLine.Field.BREATH_RATE -> "呼吸频率"
            XrLivenessLine.Field.JITTER -> "视线抖动"
            XrLivenessLine.Field.BLINK_IVL -> "眨眼间隔"
            else -> field.key
        }
        submitField(field, "%.${spec.decimals}f".format(v), "$label→$v")
    }

    // ── 刷新/渲染(同步快照缝回显;容器不重建,控件引用刷新)────────────────────

    private fun refresh() {
        val s = load()
        breathToggle?.text =
            if (s.breathEnabled) "呼吸:开(点按关闭)" else "呼吸:关(点按开启)"
        saccadeToggle?.text =
            if (s.saccadeEnabled) "视线微动:开(点按关闭)" else "视线微动:关(点按开启)"
        blinkToggle?.text =
            if (s.blinkEnabled) "眨眼:开(点按关闭)" else "眨眼:关(点按开启)"
        ampSeekBar?.progress = ampSpec.progressOf(s.breathAmplitude)
        rateSeekBar?.progress = rateSpec.progressOf(s.breathRateBpm)
        jitterSeekBar?.progress = jitterSpec.progressOf(s.saccadeJitter)
        intervalSeekBar?.progress = intervalSpec.progressOf(s.blinkIntervalS)
        ampEcho?.text = "幅度: ${fmt(s.breathAmplitude, 2)}"
        rateEcho?.text = "频率: ${fmt(s.breathRateBpm, 1)} bpm"
        jitterEcho?.text = "抖动: ${fmt(s.saccadeJitter, 2)}"
        intervalEcho?.text = "间隔: ${fmt(s.blinkIntervalS, 1)} s"
        // 七值回显行 = XrLivenessLine.valuesLine 正本(UI 行只消费不改写)
        valuesView?.text = "七值: ${XrLivenessLine.valuesLine(s)}"
        markDirty()
    }

    /**
     * 建一条滑杆行(label 回显 + SeekBar;拖动中回显随动,StopTracking 才提交)。
     * [registerBar] 把 SeekBar 登记进页内引用槽([refresh] 回显统一刷),返回
     * label TextView 供页内 echo 槽登记。
     */
    private fun addSlider(
        parent: LinearLayout,
        name: String,
        spec: SliderSpec,
        registerBar: (SeekBar) -> Unit,
        field: XrLivenessLine.Field,
    ): TextView {
        val label = TextView(themed).apply {
            textSize = 24f
            setTextColor(COLOR_TEXT)
            setPadding(8, 8, 8, 4)
        }
        parent.addView(label, rowParams())
        val bar = SeekBar(themed).apply {
            max = spec.maxProgress
            keyProgressIncrement = 1
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    // 拖动中回显随动(取值按步长取整;不写不应用,StopTracking 才提交)
                    label.text = "$name: ${fmt(spec.valueOf(progress), spec.decimals)}"
                }

                override fun onStartTrackingTouch(sb: SeekBar?) = Unit

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    sb?.let { commitSlider(field, spec, it.progress) }
                }
            })
        }
        registerBar(bar)
        parent.addView(bar, sliderParams())
        return label
    }

    /** 浮点回显格式(固定小数位,避免 0.080000001 之类尾差上屏)。 */
    private fun fmt(v: Float, decimals: Int): String = "%.${decimals}f".format(v)

    // ── 控件样式(与既有页同款亮底深字;常量同值页内自持)────────────────────────

    private fun sectionTitle(s: String): TextView = TextView(themed).apply {
        text = s
        textSize = 26f
        setTextColor(COLOR_TITLE)
        setPadding(0, 14, 0, 4)
        paint.isFakeBoldText = true
    }

    private fun hint(s: String): TextView = TextView(themed).apply {
        text = s
        textSize = 22f
        setTextColor(COLOR_SUBTLE)
        setPadding(0, 2, 0, 8)
    }

    /** 开关按钮([clickWhenDetached] UP 直调,POC §3-3);热应用类无 busy 耦合,恒可用。 */
    private fun actionButton(label: String, onClick: () -> Unit): Button = Button(themed).apply {
        text = label
        textSize = 22f
        setPadding(0, 8, 0, 8)
        background = GradientDrawable().apply {
            setColor(COLOR_CONTROL_BG)
            cornerRadius = 14f
        }
        setTextColor(COLOR_CONTROL_TEXT)
        clickWhenDetached {
            onClick()
            markDirty()
        }
    }

    private fun rowParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    private fun sliderParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        setMargins(8, 0, 8, 0)
    }

    private companion object {
        /** 页面文字色(与 UiPanel/UiPanelSettingsPage 同值)。 */
        val COLOR_TITLE = 0xFF7FDBFF.toInt()
        val COLOR_TEXT = 0xFFE8EAF0.toInt()
        val COLOR_SUBTLE = 0xFFB0B6C2.toInt()

        /** 控件亮底深字(POC §3-5)。 */
        val COLOR_CONTROL_BG = 0xFFE6E6E6.toInt()
        val COLOR_CONTROL_TEXT = 0xFF161616.toInt()
    }
}
