package com.neethu.aiavatar_xr

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 设置子页·上下文(分片1;计划 §5.2「设置内再分」的上下文子页):上下文列表
 * (行 = 序号+id 前缀+消息数+当前标记,构造正本 [XrContextRows])、新建、切换、
 * 删除(文案明示 Room 行删除不可逆)、查看当前上下文最近 N 条历史(role+截断
 * 内容)。
 *
 * 数据纪律(计划 §5.2「网络、文件 IO 和模型加载不得阻塞帧循环」):Room 读
 * (sessions()+countFor/历史)全部经 [loadRows]/[loadHistory] 异步缝——IO 线程
 * 取、主线程刷(回调经 MainActivity 的 mainScope 落回主线程);写(切换/新建/
 * 删除)走 [runAction] = XrCompanionHost 认领+重建链(与「保存并生效」同一状态
 * 机串行化,评审#2:无会话不认领,重建延迟到下次装配)。
 *
 * 控件纪律(POC §3 坑清单,与 UiPanelSettingsPage 同款):无 Spinner/弹窗——
 * 删除无确认弹层,「不可逆」以提示行常显;按钮走 [clickWhenDetached] UP 直调
 * (分离视图 View.post 永不执行);配色沿用亮底深字(POC §3-5)。
 */
class UiPanelContextPage(
    private val themed: Context,
    /** 上下文列表读缝(MainActivity 注入;IO 线程读,回调回主线程)。 */
    private val loadRows: (onDone: (List<XrContextRows.CtxRow>) -> Unit) -> Unit,
    /** 操作执行缝(MainActivity 注入;读写共用,完成 echo 回主线程)。 */
    private val runAction: (cmd: XrPanelCtxCmd, onDone: (String) -> Unit) -> Unit,
    /** 历史查看读缝(MainActivity 注入;IO 线程读,回调回主线程)。 */
    private val loadHistory: (max: Int, onDone: (List<XrContextRows.HistoryItem>) -> Unit) -> Unit,
    /** 当前上下文 id(行当前标记与列表头;同步读 contexts.contextId)。 */
    private val currentId: () -> String,
    /** 变化驱动绘制的重画触发(UiPanel.markDirty)。 */
    private val markDirty: () -> Unit,
    private val log: (String) -> Unit,
) {

    /** 最近一次操作 echo(成功/失败/busy 拒绝,中性文案正本 XrApplyStatus)。 */
    private var echoView: TextView? = null

    /** 列表行容器(refresh 时整段重建;行数少,百量级 view 成本可忽略)。 */
    private var rowsBox: LinearLayout? = null

    /** 历史查看显示面(多行文本;查看前提示)。 */
    private var historyView: TextView? = null

    /** 建树期调用一次:整页。行/历史内容由 [onEnter]/按钮回调刷新。 */
    fun build(): View {
        val list = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(4, 0, 4, 0)
        }

        list.addView(sectionTitle("上下文列表"))
        val rows = LinearLayout(themed).apply { orientation = LinearLayout.VERTICAL }
        rowsBox = rows
        list.addView(rows, rowParams())

        // 操作行:新建 / 查看最近历史
        val actions = LinearLayout(themed).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(actionButton("新建上下文") {
            runAction(XrPanelCtxCmd.New) { echo -> onActionDone(echo) }
        })
        actions.addView(actionButton("查看最近${XrContextRows.DEFAULT_VIEW_COUNT}条历史") {
            loadHistory(XrContextRows.DEFAULT_VIEW_COUNT) { items -> renderHistory(items) }
        })
        list.addView(actions, rowParams())

        // echo 行(操作结果;初始无)
        val echo = TextView(themed).apply {
            textSize = 24f
            setTextColor(COLOR_TEXT)
            setPadding(0, 4, 0, 4)
        }
        echoView = echo
        list.addView(echo, rowParams())

        // 历史显示面
        val history = TextView(themed).apply {
            textSize = 24f
            setTextColor(COLOR_TEXT)
            setPadding(0, 4, 0, 4)
            text = "历史查看:点「查看最近${XrContextRows.DEFAULT_VIEW_COUNT}条历史」读取当前上下文"
        }
        historyView = history
        list.addView(history, rowParams())

        list.addView(hint(
            "切换上下文重建会话生效(各上下文历史都在各自 Room 行里,互不串写);" +
                "删除上下文清其消息/会话行,不可恢复;" +
                "无会话时操作直接落库,重建延迟到下次装配。"))
        return list
    }

    /** 进入子页(切子导航/冒烟操作后刷新):重取列表快照。 */
    fun onEnter() {
        loadRows { items -> renderRows(items) }
    }

    // ── 行渲染(回调均回主线程;容器整段重建后统一 markDirty 触发重排)────────

    private fun renderRows(items: List<XrContextRows.CtxRow>) {
        val box = rowsBox ?: return
        box.removeAllViews()
        val current = currentId()
        items.forEachIndexed { i, row ->
            box.addView(rowView(i + 1, row, row.id == current))
        }
        if (items.isEmpty()) {
            box.addView(hint("暂无上下文(「新建上下文」创建;首次对话会自动创建)"))
        }
        markDirty()
    }

    /** 一行 = 行文本 + 切换/删除按钮(当前行按钮保留:删当前上下文=自动新建,手机同语义)。 */
    private fun rowView(index: Int, row: XrContextRows.CtxRow, current: Boolean): View {
        val line = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        line.addView(TextView(themed).apply {
            text = XrContextRows.listRow(index, row.id, row.messages, current)
            textSize = 26f
            setTextColor(if (current) COLOR_TITLE else COLOR_TEXT)
            setPadding(8, 8, 8, 8)
        }, echoParams())
        line.addActionButtons(row.id)
        return line
    }

    private fun LinearLayout.addActionButtons(id: String) {
        addView(actionButton("切换") {
            log("UI-PANEL-CONTEXT: 切换 ${XrContextRows.idPrefix(id)}")
            runAction(XrPanelCtxCmd.Switch(id)) { echo -> onActionDone(echo) }
        })
        addView(actionButton("删除") {
            log("UI-PANEL-CONTEXT: 删除 ${XrContextRows.idPrefix(id)}(Room 行不可恢复)")
            runAction(XrPanelCtxCmd.Delete(id)) { echo -> onActionDone(echo) }
        })
    }

    private fun renderHistory(items: List<XrContextRows.HistoryItem>) {
        historyView?.text = if (items.isEmpty()) {
            "当前上下文暂无历史消息"
        } else {
            items.joinToString("\n") {
                XrContextRows.historyLine(it.role, it.content, XrContextRows.HISTORY_MAX_CHARS)
            }
        }
        markDirty()
    }

    /** 操作完成:echo 上屏(完成结果也可来自冒烟侧同一缝)+ 行刷新。 */
    private fun onActionDone(echo: String) {
        echoView?.text = echo
        loadRows { items -> renderRows(items) }
    }

    // ── 控件样式(与 UiPanelSettingsPage 同款亮底深字;常量同值页内自持)────────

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

    private fun actionButton(label: String, onClick: () -> Unit): Button = Button(themed).apply {
        text = label
        textSize = 24f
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

    private fun echoParams() = LinearLayout.LayoutParams(
        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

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
