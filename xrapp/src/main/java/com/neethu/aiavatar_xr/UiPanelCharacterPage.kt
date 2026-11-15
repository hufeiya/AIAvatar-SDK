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
 * 人物页(分片4;docs/xr-app-feature-port-plan.md §5.2 人物页签,替换阶段2 占位):
 * - 卡列表:行文本正本 [XrPanelCharCmd.listRow](与 char 冒烟 list 同一份口径),
 *   行内按钮 激活/取消激活(仅激活行)/删除;
 * - 开场白选择区:[SelectCharacter.greetingChooser] 非空时列 默认+备选按钮组
 *   → chooseGreeting,关闭 → dismissGreetingChooser——分离视图无弹窗路径,
 *   列表按钮组 = POC §3 纪律(无 Spinner/弹层);
 * - 人物切换事务区:状态行文案正本 [XrCharacterTx.describe];缺失模型
 *   AWAIT_MODEL_CHOICE 消费 = 提示行 + 替代候选按钮组(仅本次生效不回写绑定)
 *   + 取消事务;SAVED/APPLYING 窗口期(共享状态机 busy)激活类按钮禁用,
 *   AWAIT 候选与取消例外(它们正是窗口期的续行手段),连按由事务机 busy 拒绝;
 * - 导入区:收件箱([XrImportInbox],adb push/文件管理器通道)待导文件逐个
 *   导入 + 失败原因行 + SAF 人物卡导入发起([XrDocumentImporter] kind=CARD,
 *   世界书页按钮归分片5);导入走 host 导入缝(评审#7 内容分流统一收口)。
 *
 * 数据纪律(与 UiPanelContextPage 同款):卡/tx/chooser 是内存读走同步缝;
 * 收件箱扫描是文件 IO,走 [loadInbox] 异步缝(IO 线程取、回调回主线程);写
 * (激活/取消激活/删除/开场白/替代选择/取消事务)走 [runAction] = char 冒烟
 * 同一条执行面(MainActivity.charAction;activate = 人物切换事务执行体)。
 * echo 一律上屏到操作回显行/导入原因行,无 Key 类敏感面。
 *
 * 控件纪律(POC §3 坑清单,与 UiPanelSettingsPage 同款):按钮走
 * [clickWhenDetached] UP 直调(分离视图 View.post 永不执行);密度钉 160dpi
 * 由 UiPanel.themed 统一保证;配色亮底深字(POC §3-5,常量同值页内自持)。
 */
class UiPanelCharacterPage(
    private val themed: Context,
    /** 卡列表读缝(同步内存读;XrCompanionHost.characterPageRows)。 */
    private val loadRows: () -> List<XrCompanionHost.CharPageRow>,
    /** char 族操作执行缝(MainActivity 注入;与 char 冒烟同一条执行面)。 */
    private val runAction: (cmd: XrPanelCharCmd, onDone: (String) -> Unit) -> Unit,
    /** 事务状态机快照(同步读;AWAIT 消费区与取消按钮渲染源)。 */
    private val txState: () -> XrCharacterTx.State,
    /** 事务状态行文案(同步读;正本 XrCharacterTx.describe,经 XrCompanionHost.describeCharTx)。 */
    private val txDescribe: () -> String,
    /** 开场白选择意图(同步读;非空 = 激活的卡有备选开场白待选)。 */
    private val greetingChooserFile: () -> String?,
    /** 开场白候选(宏展开正本;[file] = chooser 挂起的卡文件名)。 */
    private val greetingChoices: (file: String) -> List<String>,
    /** 开场白选择区关闭(直连 SelectCharacter.dismissGreetingChooser)。 */
    private val dismissGreeting: () -> Unit,
    /** 收件箱清单读缝(MainActivity 注入;IO 线程扫描,回调回主线程)。 */
    private val loadInbox: (onDone: (XrImportInbox.Snapshot) -> Unit) -> Unit,
    /** 收件箱逐文件导入执行缝(MainActivity 注入 → host 导入缝;完成 echo 回主线程)。 */
    private val importInboxFile: (name: String, onDone: (String) -> Unit) -> Unit,
    /** SAF 人物卡导入发起缝(MainActivity 注入 → XrDocumentImporter.launch)。 */
    private val pickDocument: (kind: XrImportKind) -> Unit,
    /** 变化驱动绘制的重画触发(UiPanel.markDirty)。 */
    private val markDirty: () -> Unit,
    private val log: (String) -> Unit,
) {

    /** 共享状态机在途(SAVED‖APPLYING;人物事务认领先行,窗口期激活类按钮禁用)。 */
    private var applyBusy = false

    /** 卡列表行容器(refresh 整段重建;行数少,重建成本可忽略)。 */
    private var rowsBox: LinearLayout? = null

    /** 操作回显行(激活/取消激活/删除/开场白/事务操作的完成 echo)。 */
    private var opEchoView: TextView? = null

    /** 开场白选择区容器(无 chooser 意图时整段 GONE)。 */
    private var chooserBox: LinearLayout? = null

    /** 事务状态行(XrCharacterTx.describe 正本)。 */
    private var txLineView: TextView? = null

    /** 取消事务按钮(仅校验/选择阶段可取消 = XrCharacterTx.cancel 语义)。 */
    private var cancelTxButton: Button? = null

    /** 缺失模型替代选择区(AWAIT_MODEL_CHOICE 时 VISIBLE)。 */
    private var awaitBox: LinearLayout? = null

    /** 收件箱目录行(renderInbox 按 [XrImportInbox.Snapshot.dir] 更新)。 */
    private var inboxDirView: TextView? = null

    /** 收件箱待导清单容器(async loadInbox 回调整段重建)。 */
    private var inboxBox: LinearLayout? = null

    /** 导入原因行(导入 echo:成功/失败/拒绝原因都上这行)。 */
    private var importEchoView: TextView? = null

    /** 建树期调用一次:整页。行/事务/开场白/收件箱由 [onEnter]/回调刷新。 */
    fun build(): View {
        val list = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(4, 0, 4, 0)
        }

        // ── 卡列表(行文本正本 XrPanelCharCmd.listRow;行内按钮 激活/取消激活/删除)──
        list.addView(sectionTitle("卡列表"))
        val rows = LinearLayout(themed).apply { orientation = LinearLayout.VERTICAL }
        rowsBox = rows
        list.addView(rows, rowParams())
        val opEcho = TextView(themed).apply {
            textSize = 24f
            setTextColor(COLOR_TEXT)
            setPadding(0, 4, 0, 4)
        }
        opEchoView = opEcho
        list.addView(opEcho, rowParams())
        list.addView(hint(
            "激活 = 人物切换事务(卡人设/世界书/音色/模型/清当前历史一起换;绑定模型" +
                "缺失时选替代,仅本次生效不回写绑定);删除不可逆,绑定与书绑定引用一并清理。"))

        // ── 开场白选择区(chooser 意图非空才 VISIBLE;按钮组=POC 无弹窗纪律)──────
        list.addView(sectionTitle("开场白选择"))
        val chooser = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        chooserBox = chooser
        list.addView(chooser, rowParams())

        // ── 人物切换事务区(状态行正本 XrCharacterTx.describe + 取消 + AWAIT 消费)──
        list.addView(sectionTitle("人物切换事务"))
        val txLine = TextView(themed).apply {
            textSize = 24f
            setTextColor(COLOR_TEXT)
            setPadding(8, 4, 8, 4)
        }
        txLineView = txLine
        list.addView(txLine, rowParams())
        val cancel = actionButton("取消事务", enabled = false) {
            log("UI-PANEL-CHAR: 取消人物事务")
            runAction(XrPanelCharCmd.Cancel) { echo -> onActionDone(echo) }
        }
        cancelTxButton = cancel
        list.addView(cancel, rowParams())
        val await = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        awaitBox = await
        list.addView(await, rowParams())

        // ── 导入区(收件箱逐文件导入 + SAF 卡导入发起 + 原因行)────────────────
        list.addView(sectionTitle("导入"))
        list.addView(actionButton("从文件选择器导入卡(SAF)", enabled = true) {
            log("UI-PANEL-CHAR: 发起 SAF 人物卡导入")
            pickDocument(XrImportKind.CARD)
        }, rowParams())
        val dirLine = TextView(themed).apply {
            textSize = 22f
            setTextColor(COLOR_SUBTLE)
            setPadding(8, 4, 8, 4)
        }
        inboxDirView = dirLine
        list.addView(dirLine, rowParams())
        val inbox = LinearLayout(themed).apply { orientation = LinearLayout.VERTICAL }
        inboxBox = inbox
        list.addView(inbox, rowParams())
        val importEcho = TextView(themed).apply {
            textSize = 24f
            setTextColor(COLOR_TEXT)
            setPadding(0, 4, 0, 4)
        }
        importEchoView = importEcho
        list.addView(importEcho, rowParams())
        list.addView(hint(
            "收件箱通道:把人物卡(png/json)或世界书 json 放入应用外部目录 import/" +
                "(adb push 或文件管理器;单文件 ≤25MB 防误放 VRM),点文件行「导入」;" +
                "导入成功移 done/ 归档,失败留置并显示原因。SAF 回传走同一条 host 导入缝" +
                "(内容分流:SAF 按 kind 直入,inbox 先卡后书,双解析重叠判书)。"))
        return list
    }

    /**
     * 进入人物页(切页/开面板/冒烟操作完成):刷卡列表、事务区、开场白选择区,
     * 收件箱走异步缝;按钮禁用态与共享状态机对齐([onApplyStatus] 同款语义,
     * 调用方 UiPanel.enterCharacterPage)。
     */
    fun onEnter() {
        refreshRows()
        refreshTx()
        refreshChooser()
        loadInbox { snapshot -> renderInbox(snapshot) }
    }

    /**
     * 应用状态回推(UiPanel.onApplyStatus 转发,主线程):busy(SAVED/APPLYING)
     * = 人物事务认领在途(认领先行),窗口期激活类按钮禁用;事务状态行/开场白
     * 随之刷(APPLIED 后激活卡已变)。重画由调用方 markDirty 统一触发。
     */
    fun onApplyStatus(status: XrApplyStatus) {
        applyBusy = status.busy
        refreshRows()
        refreshTx()
        markDirty()
    }

    // ── 刷新/渲染(回调均回主线程;容器整段重建后统一 markDirty 触发重排)──────

    private fun refreshRows() {
        val box = rowsBox ?: return
        box.removeAllViews()
        val items = loadRows()
        if (items.isEmpty()) {
            box.addView(hint("卡库为空(下方导入区导入人物卡 png/json,或 SAF 选择器)"))
        } else {
            items.forEach { row -> box.addView(rowView(row)) }
        }
        markDirty()
    }

    /** 一行 = 行文本(listRow 正本)+ 行内按钮(取消激活只出现在激活行)。 */
    private fun rowView(row: XrCompanionHost.CharPageRow): View {
        val line = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        line.addView(TextView(themed).apply {
            text = row.text
            textSize = 24f
            setTextColor(if (row.active) COLOR_TITLE else COLOR_TEXT)
            setPadding(8, 8, 8, 8)
        }, echoParams())
        line.addView(actionButton("激活", enabled = !applyBusy) {
            log("UI-PANEL-CHAR: 激活 #${row.index1}")
            runAction(XrPanelCharCmd.Activate(row.index1)) { echo -> onActionDone(echo) }
        })
        if (row.active) {
            line.addView(actionButton("取消激活", enabled = !applyBusy) {
                log("UI-PANEL-CHAR: 取消激活")
                runAction(XrPanelCharCmd.Deactivate) { echo -> onActionDone(echo) }
            })
        }
        line.addView(actionButton("删除", enabled = !applyBusy) {
            log("UI-PANEL-CHAR: 删除 #${row.index1}(不可逆)")
            runAction(XrPanelCharCmd.Delete(row.index1)) { echo -> onActionDone(echo) }
        })
        return line
    }

    private fun refreshTx() {
        val st = txState()
        txLineView?.text = "人物事务: ${txDescribe()}"
        cancelTxButton?.let { b ->
            val canCancel = st is XrCharacterTx.State.Validated ||
                st is XrCharacterTx.State.AwaitModelChoice
            b.isEnabled = canCancel
            b.alpha = if (canCancel) 1f else 0.55f
        }
        awaitBox?.visibility =
            if (st is XrCharacterTx.State.AwaitModelChoice) View.VISIBLE else View.GONE
        if (st is XrCharacterTx.State.AwaitModelChoice) renderAwait(st)
        markDirty()
    }

    /** 缺失模型提示行 + 替代候选按钮组(AWAIT_MODEL_CHOICE 消费;仅本次生效不回写绑定)。 */
    private fun renderAwait(st: XrCharacterTx.State.AwaitModelChoice) {
        val box = awaitBox ?: return
        box.removeAllViews()
        box.addView(TextView(themed).apply {
            text = "「${st.fileName}」绑定模型 '${st.missingModel}' 不在可用清单;" +
                "点候选选替代(仅本次生效,不回写绑定),或取消事务:"
            textSize = 24f
            setTextColor(COLOR_TITLE)
            setPadding(8, 4, 8, 4)
        }, rowParams())
        if (st.alternatives.isEmpty()) {
            box.addView(hint("无可用模型候选,只能取消事务"))
        } else {
            st.alternatives.forEachIndexed { i, f ->
                box.addView(actionButton("${i + 1}. $f", enabled = true) {
                    log("UI-PANEL-CHAR: 替代模型选择 #${i + 1}")
                    runAction(XrPanelCharCmd.Model(i + 1)) { echo -> onActionDone(echo) }
                }, rowParams())
            }
        }
    }

    private fun refreshChooser() {
        val box = chooserBox ?: return
        val file = greetingChooserFile()
        box.visibility = if (file != null) View.VISIBLE else View.GONE
        if (file != null) renderChoices(file) else box.removeAllViews()
        markDirty()
    }

    /** 开场白候选按钮组(默认+备选;预览截断正本 XrPanelCharCmd.GREETING_PREVIEW_CHARS)。 */
    private fun renderChoices(file: String) {
        val box = chooserBox ?: return
        box.removeAllViews()
        val choices = greetingChoices(file)
        box.addView(TextView(themed).apply {
            text = "激活的卡有 ${choices.size} 条开场白候选,选择后朗读并记入卡绑定" +
                "(下次激活不再询问):"
            textSize = 24f
            setTextColor(COLOR_TEXT)
            setPadding(8, 4, 8, 4)
        }, rowParams())
        choices.forEachIndexed { i, g ->
            val line = LinearLayout(themed).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            line.addView(actionButton(if (i == 0) "默认" else "备选$i", enabled = true) {
                log("UI-PANEL-CHAR: 开场白选择 #${i + 1}")
                // 选择后 chooser 意图已清,区段随 onActionDone 的 refreshChooser 收起
                runAction(XrPanelCharCmd.Greeting(i + 1)) { echo -> onActionDone(echo) }
            })
            line.addView(TextView(themed).apply {
                text = g.take(XrPanelCharCmd.GREETING_PREVIEW_CHARS) +
                    if (g.length > XrPanelCharCmd.GREETING_PREVIEW_CHARS) "…" else ""
                textSize = 22f
                setTextColor(COLOR_SUBTLE)
                setPadding(8, 4, 8, 4)
            }, echoParams())
            box.addView(line, rowParams())
        }
        box.addView(actionButton("关闭(不选择)", enabled = true) {
            log("UI-PANEL-CHAR: 关闭开场白选择")
            dismissGreeting()
            refreshChooser()
        }, rowParams())
        markDirty()
    }

    private fun renderInbox(snapshot: XrImportInbox.Snapshot) {
        val box = inboxBox ?: return
        inboxDirView?.text = "收件箱(${snapshot.dir}):"
        box.removeAllViews()
        if (snapshot.files.isEmpty()) {
            box.addView(hint("收件箱暂无待导文件(png/json)"))
        } else {
            snapshot.files.forEach { name ->
                val line = LinearLayout(themed).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                line.addView(TextView(themed).apply {
                    text = name
                    textSize = 22f
                    setTextColor(COLOR_TEXT)
                    setPadding(8, 4, 8, 4)
                }, echoParams())
                line.addView(actionButton("导入", enabled = true) {
                    log("UI-PANEL-CHAR: 导入收件箱 $name")
                    importInboxFile(name) { echo -> onImportDone(echo) }
                })
                box.addView(line, rowParams())
            }
        }
        markDirty()
    }

    /** 操作完成:echo 上屏(完成结果也可来自冒烟侧同一条执行面)+ 各区刷新。 */
    private fun onActionDone(echo: String) {
        opEchoView?.text = echo
        refreshRows()
        refreshTx()
        refreshChooser()
        markDirty()
    }

    /** 导入完成:原因行上屏 + 收件箱重扫 + 卡列表刷(导入成功 = 卡/书库变化)。 */
    private fun onImportDone(echo: String) {
        importEchoView?.text = echo
        loadInbox { snapshot -> renderInbox(snapshot) }
        refreshRows()
        markDirty()
    }

    // ── 控件样式(与 UiPanelSettingsPage/UiPanelContextPage 同款亮底深字;常量同值页内自持)──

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

    /**
     * 动作按钮([clickWhenDetached] UP 直调,POC §3-3);[enabled] 建树时定格
     * (刷新走容器整段重建),busy 禁用同 UiPanelSettingsPage 的 alpha 降显。
     */
    private fun actionButton(label: String, enabled: Boolean, onClick: () -> Unit): Button =
        Button(themed).apply {
            text = label
            textSize = 22f
            setPadding(0, 8, 0, 8)
            background = GradientDrawable().apply {
                setColor(COLOR_CONTROL_BG)
                cornerRadius = 14f
            }
            setTextColor(COLOR_CONTROL_TEXT)
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.55f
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
