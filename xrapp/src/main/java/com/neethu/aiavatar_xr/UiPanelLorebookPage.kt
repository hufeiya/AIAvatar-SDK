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
 * 设置子页·世界书(分片5;计划 §7 阶段3「世界书:导入、列表、全局/卡绑定、开关、
 * 删除」的面板面,替换分片1 占位):
 * - 总开关 toggle:点按翻转(持久+热应用,与 lore 冒烟 enable 同一条执行面);
 * - 生效书行:口径 = LorebookLibrary.injectionFor(总开关关 = 不注入;开 =
 *   卡绑定 > 全局),文本正本 [XrPanelLoreCmd.activeLine];
 * - 书列表:行文本正本 [XrPanelLoreCmd.listRow](名称/条目数/embedded·imported
 *   来源徽标/←全局·←当前卡绑定标记),行内按钮 设为全局|绑定当前卡|解绑|删除
 *   ——删除走 LorebookLibrary.delete 正本语义(磁盘+索引+卡绑定+全局位引用一并
 *   清理,不另造删除链);「解绑」= 解绑**当前激活卡**的书绑定(卡→书是卡侧
 *   绑定,行按钮落在哪一行不影响对象,完成 echo 明示原绑定);
 * - 导入:SAF 世界书导入发起([XrImportKind.BOOK] 双码 4003,回传走 host 导入缝
 *   ——内容分流已收口在缝内,本页不碰分流);收件箱通道提示行(书 json 放
 *   import/ 后 `lore import <名>`,人物页导入区同样可导,先卡后书仲裁)。
 *
 * 数据纪律(与 UiPanelContextPage/UiPanelCharacterPage 同款):库是内存读走同步缝
 * ([loadRows]/[loadActive]);写(开关/全局/绑定/解绑/删除)走 [runAction] =
 * lore 冒烟同一条执行面(MainActivity.loreAction → XrCompanionHost 书操作入口,
 * 每个写操作后热应用);导入发起只交 [pickDocument],读取与分流都在 host 缝。
 * 无 busy 耦合:书操作不认领共享状态机、不触碰重建链(XrCompanionHost 书操作
 * KDoc),按钮恒可用,连按由库写入天然幂等。
 *
 * 控件纪律(POC §3 坑清单,与 UiPanelSettingsPage 同款):无 Spinner/弹窗——删除
 * 无确认弹层,「不可逆」以提示行常显;按钮走 [clickWhenDetached] UP 直调
 * (分离视图 View.post 永不执行);配色亮底深字(POC §3-5,常量同值页内自持)。
 */
class UiPanelLorebookPage(
    private val themed: Context,
    /** 书列表读缝(同步内存读;XrCompanionHost.lorePageRows)。 */
    private val loadRows: () -> List<XrPanelLoreCmd.PageRow>,
    /** lore 族操作执行缝(MainActivity 注入;与 lore 冒烟同一条执行面)。 */
    private val runAction: (cmd: XrPanelLoreCmd, onDone: (String) -> Unit) -> Unit,
    /** 生效书快照缝(同步读;总开关/生效书行渲染源)。 */
    private val loadActive: () -> XrPanelLoreCmd.ActiveInfo,
    /** SAF 世界书导入发起缝(MainActivity 注入 → XrDocumentImporter,kind=BOOK)。 */
    private val pickDocument: (kind: XrImportKind) -> Unit,
    /** 变化驱动绘制的重画触发(UiPanel.markDirty)。 */
    private val markDirty: () -> Unit,
    private val log: (String) -> Unit,
) {

    /** 最近一次操作 echo(成功/失败/拒绝,正本 XrPanelLoreCmd/宿主写入口)。 */
    private var opEchoView: TextView? = null

    /** 书列表行容器(refresh 整段重建;行数少,重建成本可忽略)。 */
    private var rowsBox: LinearLayout? = null

    /** 总开关按钮(label 随库态刷新)。 */
    private var toggleButton: Button? = null

    /** 生效书行(activeLine 正本随库态刷新)。 */
    private var activeView: TextView? = null

    /** 建树期调用一次:整页。行/开关/生效书由 [onEnter]/按钮回调刷新。 */
    fun build(): View {
        val list = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(4, 0, 4, 0)
        }

        // ── 总开关 + 生效书行(开关点按翻转;生效书随库态刷新)──────────────────
        list.addView(sectionTitle("世界书"))
        val toggle = actionButton("总开关:开") {
            val on = !loadActive().enabled   // 点按时现读,建树快照不参与判定
            log("UI-PANEL-LORE: 总开关 → ${if (on) "on" else "off"}")
            runAction(XrPanelLoreCmd.Enable(on)) { echo -> onActionDone(echo) }
        }
        toggleButton = toggle
        list.addView(toggle, rowParams())
        val active = TextView(themed).apply {
            textSize = 24f
            setTextColor(COLOR_TITLE)
            setPadding(8, 4, 8, 4)
        }
        activeView = active
        list.addView(active, rowParams())

        // ── 书列表(行文本正本 XrPanelLoreCmd.listRow;行内四按钮)────────────────
        list.addView(sectionTitle("书列表"))
        val rows = LinearLayout(themed).apply { orientation = LinearLayout.VERTICAL }
        rowsBox = rows
        list.addView(rows, rowParams())

        // echo 行(操作结果;初始无)
        val echo = TextView(themed).apply {
            textSize = 24f
            setTextColor(COLOR_TEXT)
            setPadding(0, 4, 0, 4)
        }
        opEchoView = echo
        list.addView(echo, rowParams())

        // ── 导入(SAF 发起;收件箱通道提示)──────────────────────────────────────
        list.addView(sectionTitle("导入"))
        list.addView(actionButton("从文件选择器导入世界书(SAF)") {
            log("UI-PANEL-LORE: 发起 SAF 世界书导入")
            pickDocument(XrImportKind.BOOK)
        }, rowParams())
        list.addView(hint(
            "删除不可逆(磁盘文件+卡绑定/全局位引用一并清理);「解绑」作用于当前激活卡" +
                "的卡→书绑定(完成行明示原绑定)。SAF 双码 4003=世界书,回传走 host 导入缝" +
                "(按发起方 kind 直入);收件箱通道:把书 json 放入应用外部目录 import/" +
                "后 lore import <名>(先卡后书仲裁,书判定见导入回显)。"))
        return list
    }

    /** 进入子页(切子导航/冒烟操作完成刷新):刷开关/生效书行 + 书列表。 */
    fun onEnter() {
        refreshActive()
        refreshRows()
    }

    // ── 刷新/渲染(回调均回主线程;容器整段重建后统一 markDirty 触发重排)────────

    private fun refreshActive() {
        val info = loadActive()
        toggleButton?.text =
            if (info.enabled) "总开关:开(点按关闭)" else "总开关:关(点按开启)"
        activeView?.text = "生效书: ${XrPanelLoreCmd.activeLine(info)}"
        markDirty()
    }

    private fun refreshRows() {
        val box = rowsBox ?: return
        box.removeAllViews()
        val items = loadRows()
        if (items.isEmpty()) {
            box.addView(hint("书库为空(SAF 导入,或收件箱通道 lore import <名>)"))
        } else {
            items.forEach { row -> box.addView(rowView(row)) }
        }
        markDirty()
    }

    /** 一行 = 行文本(listRow 正本)+ 行内按钮(设为全局/绑定当前卡/解绑/删除)。 */
    private fun rowView(row: XrPanelLoreCmd.PageRow): View {
        val line = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        line.addView(TextView(themed).apply {
            text = row.text
            textSize = 24f
            setTextColor(if (row.global || row.boundActive) COLOR_TITLE else COLOR_TEXT)
            setPadding(8, 8, 8, 8)
        }, echoParams())
        line.addActionButtons(row.index1)
        return line
    }

    private fun LinearLayout.addActionButtons(index1: Int) {
        addView(actionButton("设为全局") {
            log("UI-PANEL-LORE: 设全局 #$index1")
            runAction(XrPanelLoreCmd.Global(index1)) { echo -> onActionDone(echo) }
        })
        addView(actionButton("绑定当前卡") {
            log("UI-PANEL-LORE: 绑定当前卡 #$index1")
            runAction(XrPanelLoreCmd.Bind(index1, null)) { echo -> onActionDone(echo) }
        })
        addView(actionButton("解绑") {
            log("UI-PANEL-LORE: 解绑当前卡的书绑定")
            runAction(XrPanelLoreCmd.Unbind(null)) { echo -> onActionDone(echo) }
        })
        addView(actionButton("删除") {
            log("UI-PANEL-LORE: 删除 #$index1(不可逆)")
            runAction(XrPanelLoreCmd.Delete(index1)) { echo -> onActionDone(echo) }
        })
    }

    /** 操作完成:echo 上屏(完成结果也可来自冒烟侧同一条执行面)+ 开关/列表刷。 */
    private fun onActionDone(echo: String) {
        opEchoView?.text = echo
        refreshActive()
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
     * 动作按钮([clickWhenDetached] UP 直调,POC §3-3);书操作无 busy 耦合(不认领
     * 共享状态机,见类 KDoc),按钮恒可用。
     */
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
