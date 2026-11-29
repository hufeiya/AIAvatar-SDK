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
 * 动作表情页(阶段4 分片「s4-panel-pages」;计划 §7 阶段4「动作表情」面板面,
 * 替换阶段2 MOTION 占位 UiPanel.kt 原 :545-546):
 * - 动作区 = listAnimations 行列表(行文本正本 = [XrPanelPersonaCmd.motionListRow]
 *   ,本页**只消费宿主按正本构造好的行文本,不发明文案**)+ 顶部 停止 按钮 +
 *   当前状态行(正本 [XrMotionControl.describe],快照缝携带,与 `panel motion
 *   state` 冒烟同源);
 * - 每行动作行内三按钮 播一次|循环|设待机,UP 直调([clickWhenDetached],分离
 *   视图 View.post 永不执行,POC §3-3);
 * - 表情区 = 词表行(行文本正本 [XrPanelPersonaCmd.exprListRow],每行一按钮
 *   Set w=1.0)+ 清除按钮 + 当前手动表情回显(快照缝携带)。
 *
 * 操作语义(全部在宿主执行缝 [runAction]/[runExprAction] 内收口,页面只发
 * [XrPanelPersonaCmd.Motion]/[XrPanelPersonaCmd.Expr] 命令对象、回显 onDone
 * echo——**手指路径与 `panel motion` / `panel expr` 冒烟同一套命令对象,零映射**):
 * - 播一次 = [XrPanelPersonaCmd.Motion.Play](loop=false;引擎 handleOneShotCompletion
 *   自行 0.25s 淡入 idle,宿主不手动补恢复);循环 = [XrPanelPersonaCmd.Motion.Loop]
 *   (loop=true);停止 = [XrPanelPersonaCmd.Motion.Stop](fade 0.2s);设待机 =
 *   [XrPanelPersonaCmd.Motion.SetIdle](引擎立即起播/热切换/不打断在播动作);
 * - 手动表情 = [XrPanelPersonaCmd.Expr.Set] → session.faceDriver
 *   .applyManualExpression(name,weight) 唯一入口(EmotionBlender HOLD_NO_RESET,
 *   保持至替换/清除);清除 = [XrPanelPersonaCmd.Expr.Clear](clearManualExpression);
 *   **本页不直写 controller.setExpression 绕过仲裁**(直写会被 FaceDriver 静音帧
 *   erase)。权重固定 1.0(全强度;页面不做权重编辑)。
 * - 统一前置闸(modelSwitchBusy:初始加载窗口旗 + pipeline.busyReason)在宿主
 *   执行缝内;加载窗口内操作被拒时 onDone echo 如实回显(正本 =
 *   [XrMotionControl.GATE_MOTION_ECHO]/[XrMotionControl.GATE_EXPR_ECHO],motion/
 *   expr 两族各一),页面按钮**恒可用**(与 lore 页同款:busy 闸不进页面,
 *   拒绝文案即结果)。
 *
 * 数据纪律(与 UiPanelLorebookPage 同款):读 = 同步快照缝([loadSnapshot] 一次
 * 给全页刷新所需:动作行 + 引擎状态行 + 当前表情),写 = [runAction]/[runExprAction]
 * 异步缝;无 busy 耦合、不认领共享状态机(XrApplyStatusMachine 不涉本页)。
 * 所有回调回主线程(引擎调用收口主线程,Filament 1.68.3 线程契约,stage3 §8.1)。
 *
 * 控件纪律(POC §3 坑清单,与既有页同款):无 Spinner/弹窗;按钮 [clickWhenDetached]
 * UP 直调;配色亮底深字(POC §3-5,常量同值页内自持)。
 */
class UiPanelMotionPage(
    private val themed: Context,
    /**
     * 动作页整页快照读缝(同步内存读;UiPanel 注入,S5 接线)。产物:
     * [MotionSnapshot.rows] = listAnimations 行(行文本由宿主按
     * [XrPanelPersonaCmd.motionListRow] 正本构造),[MotionSnapshot.stateLine] =
     * 引擎动作状态行([XrMotionControl.describe] 正本,与 `panel motion
     * state` 冒烟同源),[MotionSnapshot.currentExpression] = 当前手动表情
     * (null = 无)。默认空实现 = 未接线语义(空列表 + 隐藏状态行)。
     */
    private val loadSnapshot: () -> MotionSnapshot,
    /**
     * 动作族操作执行缝(UiPanel 注入;与 `panel motion` 冒烟同一条执行面):
     * Play/Loop/SetIdle/Stop 命令对象直通,onDone 回主线程携完成 echo(接受/
     * 拒绝均回显)。默认空实现 = 未接线语义(点击无效果,echo 不来;S5 接线后生效)。
     */
    private val runAction: (XrPanelPersonaCmd.Motion, onDone: (String) -> Unit) -> Unit,
    /**
     * 表情词表读缝(同步内存读;S5 接线,行文本按 [XrPanelPersonaCmd.exprListRow]
     * 正本构造)。默认空实现 = 未接线语义(空词表)。
     */
    private val exprList: () -> List<ExprRow>,
    /**
     * 表情族操作执行缝(UiPanel 注入;与 `panel expr` 冒烟同一条执行面):
     * Set(手动表情,权重固定 1.0)/Clear 命令对象直通,onDone 回主线程携完成
     * echo。默认空实现 = 未接线语义。
     */
    private val runExprAction: (XrPanelPersonaCmd.Expr, onDone: (String) -> Unit) -> Unit,
    /** 变化驱动绘制的重画触发(UiPanel.markDirty)。 */
    private val markDirty: () -> Unit,
    private val log: (String) -> Unit,
) {

    /** 动作行数据(宿主构造;[text] = motionListRow 正本产物,本页不二次拼装)。 */
    data class MotionRow(
        /** 1 起序号(行内操作以 [id] 为准,序号仅供展示对齐)。 */
        val index1: Int,
        /** 动作资产 id(play/loop/idle 命令目标;XR assets 相对路径口径)。 */
        val id: String,
        /** 行文本(S5 接线 = XrPanelPersonaCmd.motionListRow 正本;空缝兜底占位)。 */
        val text: String,
        /** 该 id 当前是待机动作(行着色用,lore 页双标记同款)。 */
        val idle: Boolean,
    )

    /** 表情词表行数据(宿主构造;[text] = exprListRow 正本产物含来源徽标)。 */
    data class ExprRow(
        /** 词名(Expr.Set 命令目标;词表大小写不敏感解析在执行侧)。 */
        val name: String,
        /** 行文本(S5 接线 = XrPanelPersonaCmd.exprListRow 正本)。 */
        val text: String,
    )

    /** 动作页整页快照(读缝产物;onEnter 与每次操作回调后整页按它刷)。 */
    data class MotionSnapshot(
        /** listAnimations 行(宿主按 motionListRow 正本构造;空 = 目录未接线/为空)。 */
        val rows: List<MotionRow>,
        /** 引擎动作状态行(describe 正本;空串 = 页面隐藏该行)。 */
        val stateLine: String,
        /** 当前手动表情(null = 无;回显行显示「无手动表情」)。 */
        val currentExpression: String?,
    )

    /** 动作列表行容器(refresh 整段重建;行数少,重建成本可忽略)。 */
    private var animRowsBox: LinearLayout? = null

    /** 表情词表行容器(同上)。 */
    private var exprRowsBox: LinearLayout? = null

    /** 引擎状态行(describe 正本随快照刷)。 */
    private var stateView: TextView? = null

    /** 当前手动表情回显行。 */
    private var currentExprView: TextView? = null

    /** 最近一次操作 echo(成功/拒绝,正本 = 宿主执行缝回显)。 */
    private var opEchoView: TextView? = null

    /** 建树期调用一次:整页。行/状态/表情回显由 [onEnter]/按钮回调刷新。 */
    fun build(): View {
        val list = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(4, 0, 4, 0)
        }

        // ── 动作区:顶部 停止 + 当前状态行 + 行列表 ────────────────────────────
        list.addView(sectionTitle("动作"))
        list.addView(actionButton("停止") {
            log("UI-PANEL-MOTION: 停止")
            runAction(XrPanelPersonaCmd.Motion.Stop) { echo -> onActionDone(echo) }
        }, rowParams())
        val state = TextView(themed).apply {
            textSize = 24f
            setTextColor(COLOR_TITLE)
            setPadding(8, 4, 8, 4)
        }
        stateView = state
        list.addView(state, rowParams())
        val animRows = LinearLayout(themed).apply { orientation = LinearLayout.VERTICAL }
        animRowsBox = animRows
        list.addView(animRows, rowParams())

        // ── 表情区:词表行(每行 Set w=1.0)+ 清除 + 当前表情回显 ────────────────
        list.addView(sectionTitle("表情"))
        val exprRows = LinearLayout(themed).apply { orientation = LinearLayout.VERTICAL }
        exprRowsBox = exprRows
        list.addView(exprRows, rowParams())
        list.addView(actionButton("清除表情") {
            log("UI-PANEL-MOTION: 清除手动表情")
            runExprAction(XrPanelPersonaCmd.Expr.Clear) { echo -> onActionDone(echo) }
        }, rowParams())
        val curExpr = TextView(themed).apply {
            textSize = 24f
            setTextColor(COLOR_TITLE)
            setPadding(8, 4, 8, 4)
        }
        currentExprView = curExpr
        list.addView(curExpr, rowParams())

        // echo 行(操作结果;初始无)
        val echo = TextView(themed).apply {
            textSize = 24f
            setTextColor(COLOR_TEXT)
            setPadding(0, 4, 0, 4)
        }
        opEchoView = echo
        list.addView(echo, rowParams())

        list.addView(hint(
            "播一次=播完自动回待机(引擎接管);循环=持续播放(会话打断/停止按钮会停掉);" +
                "设待机=立即热切换且不打断在播动作。表情=手动应用(保持至替换/清除)," +
                "AI 情绪在句子开播时覆盖(谁后到谁生效)。"))
        return list
    }

    /** 进入本页(切页签/开面板落在本页/冒烟操作完成刷新):整页按最新快照刷。 */
    fun onEnter() {
        refresh()
    }

    // ── 刷新/渲染(回调均回主线程;容器整段重建后统一 markDirty 触发重排)────────

    private fun refresh() {
        val snap = loadSnapshot()
        // 状态行(describe 正本;空串隐藏)
        stateView?.text = "当前: ${snap.stateLine.ifBlank { "(未接线/无状态)" }}"
        stateView?.visibility =
            if (snap.stateLine.isBlank()) View.GONE else View.VISIBLE
        // 当前表情回显
        currentExprView?.text = "表情: " +
            (snap.currentExpression ?: "无手动表情")
        // 动作行列表
        animRowsBox?.let { box ->
            box.removeAllViews()
            if (snap.rows.isEmpty()) {
                box.addView(hint("动作目录为空(执行缝未接线或 assets 无动画)"))
            } else {
                snap.rows.forEach { row -> box.addView(animRowView(row)) }
            }
        }
        // 表情词表行(行文本 = exprListRow 正本产物;Set 按钮以 ExprRow.name 定位)
        exprRowsBox?.let { box ->
            box.removeAllViews()
            val rows = exprList()
            if (rows.isEmpty()) {
                box.addView(hint("表情词表为空(执行缝未接线)"))
            } else {
                rows.forEach { row -> box.addView(exprRowView(row)) }
            }
        }
        markDirty()
    }

    /** 一行动作 = 行文本(motionListRow 正本产物)+ 播一次|循环|设待机 三按钮。 */
    private fun animRowView(row: MotionRow): View {
        val line = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        line.addView(TextView(themed).apply {
            text = row.text
            textSize = 24f
            setTextColor(if (row.idle) COLOR_TITLE else COLOR_TEXT)
            setPadding(8, 8, 8, 8)
        }, echoParams())
        line.addActionButtons(row.id)
        return line
    }

    private fun LinearLayout.addActionButtons(id: String) {
        addView(actionButton("播一次") {
            log("UI-PANEL-MOTION: 播一次 $id")
            runAction(XrPanelPersonaCmd.Motion.Play(id)) { echo -> onActionDone(echo) }
        })
        addView(actionButton("循环") {
            log("UI-PANEL-MOTION: 循环 $id")
            runAction(XrPanelPersonaCmd.Motion.Loop(id)) { echo -> onActionDone(echo) }
        })
        addView(actionButton("设待机") {
            log("UI-PANEL-MOTION: 设待机 $id")
            runAction(XrPanelPersonaCmd.Motion.SetIdle(id)) { echo -> onActionDone(echo) }
        })
    }

    /** 一行表情词 = 行文本(exprListRow 正本产物,含来源徽标)+ Set w=1.0 按钮。 */
    private fun exprRowView(row: ExprRow): View {
        val line = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        line.addView(TextView(themed).apply {
            text = row.text
            textSize = 24f
            setTextColor(COLOR_TEXT)
            setPadding(8, 8, 8, 8)
        }, echoParams())
        line.addView(actionButton("Set w=1.0") {
            log("UI-PANEL-MOTION: 手动表情 '${row.name}' w=1.0")
            runExprAction(XrPanelPersonaCmd.Expr.Set(row.name, 1.0f)) { echo -> onActionDone(echo) }
        })
        return line
    }

    /** 操作完成:echo 上屏(接受/拒绝均回显)+ 整页按最新快照刷 + 重画。 */
    private fun onActionDone(echo: String) {
        opEchoView?.text = echo
        refresh()
        markDirty()
    }

    // ── 控件样式(与 UiPanelSettingsPage/UiPanelLorebookPage 同款亮底深字;常量同值页内自持)──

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
     * 动作按钮([clickWhenDetached] UP 直调,POC §3-3);busy 前置闸在宿主执行缝
     * (类 KDoc),按钮恒可用,拒绝走 onDone echo 回显。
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
