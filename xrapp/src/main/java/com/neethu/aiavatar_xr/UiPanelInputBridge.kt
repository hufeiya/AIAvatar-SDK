package com.neethu.aiavatar_xr

import android.os.Handler
import android.view.MotionEvent
import kotlin.math.abs

/**
 * 面板输入桥([XrInteraction.PanelHook] 的宿主实现,阶段0 POC;XR 线程回调):
 *
 * - 每帧 aim pose → [UiPanelMath.rayQuad] 求交,命中像素发 hover(24px 量化
 *   去抖,静止时零重画;§5.2「手柄选择…提示必须可见」的准星反馈);
 * - 扳机:面板开+命中 → 点击/拖动手势捕获(DOWN→MOVE→UP,**整个按下至释放
 *   手势跟随**,即使中途射线移出面板——§5.2 手势捕获要求);未命中 → 放行走动/
 *   重锚组合键(§5.2「触发键优先给 UI,关闭/丢焦点时恢复原映射」);
 * - 摇杆:面板开+命中 → 滚动(摇杆此前无消费方,零冲突);
 * - 握把单独长按([GRIP_LONG_PRESS_MS] 在 XrInteraction 侧判定)→ 面板开关。
 *
 * **命中状态逐手独立**(2026-11-14 佩戴实测修正):此前单份状态被双手位姿每帧
 * 交替覆写——右手指面板(hit)/左手悬空(miss)逐帧打架 → 准星闪烁、扳机按下
 * 瞬间命中判定随机失效,点击/拖动/滚动全部间歇哑火。现在:命中/手势/滚动全按
 * hand 分桶;准星取「右手优先、其次左手」的单帧确定值,不再来回横跳。
 *
 * **僵尸手势兜底**(阶段2 评审意见7):面板在手势中途关闭(如 XR_CMD panel
 * close/握把长按)后,在途手势状态若不清理——「关闭→重开之间无扳机事件」时
 * 重开后首按扳机仍被 clickActive 吞掉、松开沿在旧按下点补发幻影 UP。现由
 * [onAimPose]/[onTrigger] 两侧检测面板已关即**整套复位**(命中/手势字段全清,
 * 见 [resetGestureState]),复位后放行原映射。
 *
 * 线程纪律:回调全在 XR 线程;动作一律 [main].post 投递主线程执行(与
 * XrInteraction 同款);命中坐标以 XR 线程快照经 post 携带,主线程不回读。
 */
class UiPanelInputBridge(
    private val panel: UiPanel,
    private val main: Handler,
    private val log: (String) -> Unit,
) : XrInteraction.PanelHook {

    // ── XR 线程状态(仅 XR 线程读写,无锁)────────────────────────────────────
    private val hitValid = BooleanArray(HAND_COUNT)
    private val hitX = FloatArray(HAND_COUNT)
    private val hitY = FloatArray(HAND_COUNT)
    private var clickActive = false
    private var clickHand = -1
    private var hoverKey = -1L

    // 手势两段语义(2026-11-14 第三轮佩戴实测修正:此前每帧发 MOVE,手部抖动
    // 一出按钮边界就取消按压态、UP 又落实时位置 → 按钮「变色但 onClick 不触发」,
    // ▲▼ 滚动按钮同哑)。按下点冻结;射线移动超 [DRAG_SLOP_PX] 才转拖动发 MOVE;
    // 未超阈=轻点,UP 回按下点(按钮必中);拖动中 UP 落实时位置(滑杆保值)。
    private var downX = 0f
    private var downY = 0f
    private var dragEngaged = false

    /** 上一帧面板开态(开→关跳变检测用;仅 XR 线程)。 */
    private var wasOpen = false

    /** 滚动派发日志限次(链路诊断用,前 3 次后静默防刷屏)。 */
    private var scrollLogs = 0

    /**
     * 僵尸手势整套复位(评审意见7:只清 hitValid 不够)。命中态 + 全套手势字段
     * 一起清——残留的 clickActive 会让重开后首按扳机被吞、downX/downY 会让松开
     * 沿在旧按下点补发幻影 UP;hoverKey 一并清,重开后准星按新命中重算。
     */
    private fun resetGestureState() {
        for (h in 0 until HAND_COUNT) {
            hitValid[h] = false
            hitX[h] = 0f
            hitY[h] = 0f
        }
        clickActive = false
        clickHand = -1
        downX = 0f
        downY = 0f
        dragEngaged = false
        hoverKey = -1L
    }

    override fun onAimPose(
        hand: Int, px: Float, py: Float, pz: Float,
        qx: Float, qy: Float, qz: Float, qw: Float,
    ) {
        // 面板已关:每帧兜底整套复位(「关闭→重开之间无扳机事件」的僵尸手势
        // 就靠这里收;跳变帧清一次,此后逐帧空转开销为零)
        if (!panel.isOpen) {
            if (wasOpen || clickActive) {
                resetGestureState()
                log("PANEL-INPUT: 面板已关,在途手势状态整套复位(hand=$hand)")
            }
            wasOpen = false
            return
        }
        wasOpen = true
        val place = panel.placement
        val hit = place?.let { UiPanelMath.rayQuad(px, py, pz, qx, qy, qz, qw, it) }
        hitValid[hand] = hit != null
        if (hit != null) {
            hitX[hand] = hit.xPx
            hitY[hand] = hit.yPx
        }
        // 在途手势只跟点击手(另一手的位姿不得扰动手势):超阈转拖动后发实时
        // MOVE(滑杆跟手);未超阈不发 MOVE(按钮按压态不因抖动丢失)
        if (clickActive && hand == clickHand) {
            val x = hit?.xPx ?: hitX[hand]
            val y = hit?.yPx ?: hitY[hand]
            if (!dragEngaged) {
                val ddx = x - downX
                val ddy = y - downY
                if (ddx * ddx + ddy * ddy > DRAG_SLOP_PX * DRAG_SLOP_PX) dragEngaged = true
            }
            if (dragEngaged) {
                main.post { panel.dispatchTouch(MotionEvent.ACTION_MOVE, x, y) }
            }
        }
        // 准星 = 右手优先、其次左手的单帧确定值(单手悬空不再与瞄准手打架)
        val hx: Float
        val hy: Float
        when {
            hitValid[HAND_RIGHT] -> { hx = hitX[HAND_RIGHT]; hy = hitY[HAND_RIGHT] }
            hitValid[HAND_LEFT] -> { hx = hitX[HAND_LEFT]; hy = hitY[HAND_LEFT] }
            else -> { hx = -1f; hy = -1f }
        }
        val key = if (hx < 0f) -1L else
            (hx.toInt() / HOVER_QUANT_PX).toLong() * 1_000_003L + (hy.toInt() / HOVER_QUANT_PX)
        if (key != hoverKey) {
            hoverKey = key
            main.post { panel.onHover(hx, hy) }
        }
    }

    override fun onTrigger(hand: Int, pressed: Boolean): Boolean {
        if (!panel.isOpen) {
            // 面板中途已关(如 XR_CMD panel close / 握把长按)时留下的悬空手势:
            // 整套复位并返回 false 放行组合键(此前只 return false,clickActive
            // 仍挂着,重开后首按扳机被吞、松开沿在旧按下点补发幻影 UP)
            if (clickActive) {
                resetGestureState()
                log("PANEL-INPUT: 扳机时面板已关,悬空手势整套复位(hand=$hand)")
            }
            return false
        }
        if (clickActive) {
            // 手势期间扳机全归 UI(§5.2 整手势捕获);点击手松开沿收 UP:
            // 轻点(未转拖动)回按下点 → onClick 必中;拖动落实时点 → 滑杆保值
            if (hand == clickHand && !pressed) {
                clickActive = false
                val x = if (dragEngaged) hitX[hand] else downX
                val y = if (dragEngaged) hitY[hand] else downY
                main.post { panel.dispatchTouch(MotionEvent.ACTION_UP, x, y) }
                log("PANEL-INPUT: 手势结束 UP @ (%.0f,%.0f)px(${if (dragEngaged) "拖动" else "轻点"})".format(x, y))
            }
            return true
        }
        if (!pressed) return false   // 无手势的松开沿与面板无关
        if (!hitValid[hand]) return false  // 未命中 → 放行组合键(指地走/重锚)
        clickActive = true
        clickHand = hand
        downX = hitX[hand]
        downY = hitY[hand]
        dragEngaged = false
        main.post { panel.dispatchTouch(MotionEvent.ACTION_DOWN, downX, downY) }
        log("PANEL-INPUT: 命中捕获 DOWN @ (%.0f,%.0f)px(手=$hand)".format(downX, downY))
        return true
    }

    override fun suppressCombo(hand: Int): Boolean =
        panel.isOpen && (clickActive || hitValid[hand])

    override fun onJoystick(hand: Int, x: Float, y: Float): Boolean {
        if (!panel.isOpen || !hitValid[hand]) return false
        if (abs(y) < JOYSTICK_DEADZONE) return false
        // 上推(y>0)方向以佩戴实测为准,反了翻符号即可
        val dy = -y * SCROLL_PX_PER_EVENT
        if (scrollLogs < 3) {
            scrollLogs++
            log("PANEL-INPUT: 摇杆滚动派发 dy=$dy hand=$hand hit=(%.0f,%.0f)".format(
                hitX[hand], hitY[hand]))
        }
        main.post { panel.dispatchScroll(dy) }
        return true
    }

    override fun onGripLongPress(hand: Int): Boolean {
        val wasOpen = panel.isOpen
        main.post { panel.toggleOpen() }
        log("PANEL-INPUT: 握把长按(手=$hand)→ 面板${if (wasOpen) "关闭" else "打开"}")
        return true
    }

    companion object {
        /** hover 量化步长(px):准星抖动压制,静止不重画。 */
        private const val HOVER_QUANT_PX = 24

        /** 摇杆滚动死区。 */
        private const val JOYSTICK_DEADZONE = 0.2f

        /** 每帧摇杆滚动像素(≈事件率 45~72Hz × 6px ≈ 270~430px/s)。 */
        private const val SCROLL_PX_PER_EVENT = 6f

        /** 轻点→拖动的判定阈值(px):吸收扣扳机手抖,超过才算拖动意图。 */
        private const val DRAG_SLOP_PX = 40f

        private const val HAND_COUNT = 2
        private const val HAND_LEFT = 0
        private const val HAND_RIGHT = 1
    }
}
