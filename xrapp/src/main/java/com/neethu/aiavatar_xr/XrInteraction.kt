package com.neethu.aiavatar_xr

import android.os.Handler
import android.os.Looper
import com.neethu.avatarxr.XrHandGesture
import com.neethu.avatarxr.XrHandGestureListener
import com.neethu.avatarxr.XrInputListener
import java.util.concurrent.atomic.AtomicIntegerArray

/**
 * 手柄输入消费层(契约 B 的宿主侧实现,docs/xr-openxr-feasibility.md §5 交互):
 *
 * | 输入 | 动作 | 说明 |
 * |---|---|---|
 * | 右手主键按住/松开 | PTT 开始/结束录音 | 任务 2;主键实体以运行时枚举 dump 为准 |
 * | 右手 握把按住+扳机按下沿 | 射线指地 → walkToStage(x,z,true) | 任务 3;右手=指地走 |
 * | 左手 握把按住+扳机按下沿 | 重新放置 reanchorToHead() | 任务 3;契约 B 无摇杆按下事件,按 ask「或自定组合」落成对称组合,已写进 state 说明 |
 * | 摇杆/位姿 | 记录(位姿供射线,摇杆暂未消费) | 位姿=STAGE 米制 |
 * | 手势:抬手+掌心摆动(P2 挥手) | 挥手回应:打招呼动画以 one-shot 播放(播完自然回待机) | 见 [onWaveGreet];识别(抬手+掌心摆动+防抖)在 avatar-xr 的 XrHandWaveDetector 状态机,本类只消费事件 |
 * | 握把单独长按 600ms(阶段0 POC) | 面板开/关([panelHook]) | 扳机按下沿即取消,走路/重锚组合不受影响;不新增 OpenXR 动作 |
 * | 扳机命中面板时 | UI 点击/拖动捕获,组合键让路 | 挂点见 [PanelHook]/[panelHook];未装配时行为逐位不变 |
 *
 * 线程纪律(铁律 5):本监听全部回调在 **XR 线程**,这里只做边沿检测与射线
 * 数学(STAGE 米制,零锁),动作一律 `main.post` 投递主线程执行(查地面/
 * 调 corelib);地面高度经 [floorYStageSnapshot](@Volatile,主线程发布)供
 * XR 线程读——不在 XR 线程直接调 corelib 方法。
 */
class XrInteraction(
    private val log: (String) -> Unit,
    /** 主线程回调:PTT 按下/松开(XrBrainHost.onPttPressed/onPttReleased)。 */
    private val onPttPress: () -> Unit,
    private val onPttRelease: () -> Unit,
    /** 主线程回调:重新放置(XrAvatarMount.reanchorToHead)。 */
    private val onReanchor: () -> Unit,
    /** 主线程回调:指地走命中(XrAvatarMount.walkToStage(x, z, true))。 */
    private val onPointGround: (xStage: Float, zStage: Float) -> Unit,
    /** 主线程回调:非失败性提示(地面未开/暂不可走等,进 state lastNotice)。 */
    private val onNotice: (String) -> Unit,
    /**
     * 挥手回应主线程触发点(P2「挥手回应」):one-shot 动作链路的落点——
     * `XrMotionControl.playOneShotByAsset(WAVE_ANIM_ASSET)`(播完自然回待机,
     * 不再永久顶掉待机;阶段4 起与 XR_CMD play_anim 的旧挂 idle 语义分流)。
     * null=触发点未接线(装配侧未传),手势只识别+打点+
     * 计数并如实记「未接线」,不假装成功。有默认值,装配侧可增量接线。
     */
    private val onWaveGreet: (() -> Unit)? = null,
) : XrInputListener, XrHandGestureListener {

    /**
     * 面板输入挂点(阶段0 POC,docs/xr-app-feature-port-plan.md §5.1/§5.2;
     * 宿主实现 = UiPanelInputBridge)。全部回调在 XR 线程;返回 true = 本事件被
     * 面板消费,原组合键不再处理。[panelHook] 为 null 或面板关闭时,本类行为与
     * 无挂点逐位一致(POC 开关一键回退)。
     */
    interface PanelHook {
        /** 每帧 aim pose(位姿本身照常存入本类;命中判定在实现方)。 */
        fun onAimPose(
            hand: Int, px: Float, py: Float, pz: Float,
            qx: Float, qy: Float, qz: Float, qw: Float,
        )

        /**
         * 扳机事件。按下沿:返回 true = 命中面板,UI 捕获(组合键不触发);
         * 松开沿:面板手势(若在途)收 UP 并返回 true。整手势期间后续扳机事件
         * 仍投给实现方(§5.2「整个按下至释放手势须捕获」)。
         */
        fun onTrigger(hand: Int, pressed: Boolean): Boolean

        /**
         * 组合键让路查询(纯查询无副作用;握把按下沿且扳机已按住时问):
         * 返回 true = 面板在途手势/射线命中中,走动/重锚组合让路(§5.2)。
         */
        fun suppressCombo(hand: Int): Boolean

        /** 摇杆每帧采样。返回 true = 面板滚动已消费。 */
        fun onJoystick(hand: Int, x: Float, y: Float): Boolean

        /** 握把单独长按到期(无扳机 600ms)。返回 true = 面板开关已消费。 */
        fun onGripLongPress(hand: Int): Boolean
    }

    /** 面板输入挂点(MainActivity 装配期写入;XR 线程读,@Volatile 换手)。 */
    @Volatile var panelHook: PanelHook? = null

    private val main = Handler(Looper.getMainLooper())

    /**
     * 当前地面高度快照(STAGE 米,null=虚拟地面未开)。主线程在装配期/状态
     * 刷新时写入(MainActivity.refreshFloorSnapshot,读契约 A virtualFloorYStage),
     * XR 线程射线求交只读。
     */
    @Volatile var floorYStageSnapshot: Float? = null

    // ── XR 线程状态(仅 XR 线程读写,无锁)────────────────────────────────────
    // trigger/grip 用原子 Int 数组(0/1):JVM 无 AtomicBooleanArray;XR 线程沿
    // 检测写,主线程握把长按到期复检读(原子换手;沿语义不变)
    private val trigger = AtomicIntegerArray(HAND_COUNT)
    private val grip = AtomicIntegerArray(HAND_COUNT)
    private val hasPose = BooleanArray(HAND_COUNT)
    private val pose = arrayOf(FloatArray(POSE_FLOATS), FloatArray(POSE_FLOATS))
    var poseUpdates: Long = 0
        private set
    var pointRequests: Int = 0
        private set
    var reanchorRequests: Int = 0
        private set
    var pointMissesNoFloor: Int = 0
        private set

    /** 摇杆事件累计(XR_CMD state 的 interaction 行;0 = runtime 未投摇杆事件)。 */
    var joystickEvents: Int = 0
        private set

    // ── 契约 B:XrInputListener(XR 线程回调)─────────────────────────────────

    override fun onPrimaryButton(hand: Int, pressed: Boolean) {
        // PTT 双手同效(与 state 帮助文案一致:右手 A/B、左手 X/Y;此前左手
        // 打点「未分配动作」,2026-11-13 佩戴实测按 X 无反应后对齐)
        main.post { if (pressed) onPttPress() else onPttRelease() }
    }

    override fun onTrigger(hand: Int, pressed: Boolean) {
        val was = trigger.getAndSet(hand, if (pressed) 1 else 0) != 0
        if (!was && pressed) {
            // 扳机按下沿:先取消两手的握把长按(长按要求「无扳机」),再试面板
            // 捕获(§5.2 命中即 UI 优先),未命中才走原组合键
            cancelGripLongPress()
            if (panelHook?.onTrigger(hand, true) == true) return
            onComboEdge(hand)
        } else if (was && !pressed) {
            // 松开沿:面板手势(若在途)收 UP;未捕获时 hook 无副作用返回 false
            panelHook?.onTrigger(hand, false)
        }
    }

    override fun onGrip(hand: Int, pressed: Boolean) {
        val was = grip.getAndSet(hand, if (pressed) 1 else 0) != 0
        if (!was && pressed) {
            // 握把单独长按(无扳机 600ms)= 面板开关入口(阶段0 POC,不新增
            // OpenXR 动作);扳机已按住 = 组合键,不 arm
            if (trigger.get(hand) == 0) armGripLongPress(hand)
            // 组合完成可以两种次序到达(先扣扳机再握把/先握把再扣扳机),两边都触发;
            // 面板手势/命中在途时让路(§5.2:UI 优先,不能同时执行场景走动)
            if (trigger.get(hand) != 0 && panelHook?.suppressCombo(hand) != true) {
                onComboEdge(hand)
            }
        }
        if (was && !pressed) cancelGripLongPress(hand)
    }

    override fun onJoystick(hand: Int, x: Float, y: Float) {
        // 摇杆此前无消费方(契约 B 无「摇杆按下」事件,重新放置已落成握把+扳机
        // 组合);面板 POC:开+命中时滚动(hook 未装配/未消费则原样无操作)。
        // 诊断仪表(2026-11-14 第二轮「滚动无反应」排查):joystickEvents=0 =
        // runtime 没投事件(交互 profile 未绑 thumbstick;khr/simple_controller
        // 下无摇杆),>0 = 链路通,问题在命中判定/滚动消费
        joystickEvents++
        if (joystickEvents == 1) {
            log("INPUT: joystick 首帧 hand=$hand x=$x y=$y(摇杆事件链路通)")
        }
        panelHook?.onJoystick(hand, x, y)
    }

    override fun onControllerPose(
        hand: Int, px: Float, py: Float, pz: Float,
        qx: Float, qy: Float, qz: Float, qw: Float,
    ) {
        val p = pose[hand]
        p[0] = px; p[1] = py; p[2] = pz
        p[3] = qx; p[4] = qy; p[5] = qz; p[6] = qw
        hasPose[hand] = true
        poseUpdates++
        // 面板射线求交消费方(XR 线程;位姿快照已存,hook 只读计算)
        panelHook?.onAimPose(hand, px, py, pz, qx, qy, qz, qw)
    }

    // ── 手势事件(P2「挥手回应」,XR 线程回调)───────────────────────────────
    // 识别(抬手+掌心摆动+防抖:时长/摆幅/反转迟滞/冷却)在 avatar-xr 的
    // XrHandWaveDetector 纯 JVM 状态机;本类只消费已识别事件。

    var waveRequests: Int = 0
        private set
    var waveDroppedNoHook: Int = 0
        private set

    override fun onHandGesture(hand: Int, gesture: XrHandGesture) {
        if (gesture != XrHandGesture.WAVE) return
        waveRequests++
        val hook = onWaveGreet
        if (hook == null) {
            waveDroppedNoHook++
            log("GESTURE: hand=$hand 挥手已识别,但动画触发点未接线(onWaveGreet=null),"
                + "忽略(不假装成功;接线方式见 WAVE_ANIM_ASSET 注释)")
            return
        }
        log("GESTURE: hand=$hand 挥手 → 挥手回应(one-shot,播完回待机)")
        main.post { hook() }
    }

    // ── 握把单独长按 → 面板开关(阶段0 POC)────────────────────────────────────
    // 定时在主线程(Handler),到期复检读原子状态:握把仍按住且扳机仍松开才触发
    // ——走路/重锚(握把+扳机)先按下扳机即取消,不会误开面板。panelHook 未装配
    // 时不 arm,零开销。

    private val gripLongPressRunnables = arrayOfNulls<Runnable>(HAND_COUNT)

    private fun armGripLongPress(hand: Int) {
        if (panelHook == null) return
        cancelGripLongPress(hand)
        val r = Runnable {
            if (grip.get(hand) != 0 && trigger.get(hand) == 0) {
                panelHook?.onGripLongPress(hand)
            }
        }
        gripLongPressRunnables[hand] = r
        main.postDelayed(r, GRIP_LONG_PRESS_MS)
    }

    /** hand=-1 = 取消两手(扳机按下沿取消全部,避免任一手势在途误触发)。 */
    private fun cancelGripLongPress(hand: Int = -1) {
        for (h in 0 until HAND_COUNT) {
            if (hand != -1 && h != hand) continue
            gripLongPressRunnables[h]?.let { main.removeCallbacks(it) }
            gripLongPressRunnables[h] = null
        }
    }

    // ── 组合键边沿(XR 线程)───────────────────────────────────────────────────

    /** 「握把按住 + 扳机按下」组合完成(两种次序都算一次)。 */
    private fun onComboEdge(hand: Int) {
        if (grip.get(hand) == 0 || trigger.get(hand) == 0) return
        val p = pose[hand]
        if (!hasPose[hand]) {
            log("INPUT: hand=$hand 握把+扳机 但尚无手柄位姿,忽略")
            return
        }
        if (hand == HAND_LEFT) {
            reanchorRequests++
            log("INPUT: 左手握把+扳机 → 重新放置(reanchorToHead)")
            main.post { onReanchor() }
            return
        }
        // 右手:射线指地
        pointRequests++
        val floorY = floorYStageSnapshot
        if (floorY == null) {
            pointMissesNoFloor++
            log("INPUT: 指地走:虚拟地面未开(virtualFloorYStage=null),提示不崩")
            main.post { onNotice("指地走:虚拟地面未开,先等地面就绪") }
            return
        }
        val hit = intersectGroundPlane(p, floorY)
        if (hit == null) {
            log("INPUT: 指地走:射线未指向地面下方(dy≥0),忽略")
            return
        }
        log("INPUT: 指地走: 命中 STAGE (${HIT_FMT.format(hit[0])}, ${HIT_FMT.format(hit[1])}) m")
        main.post { onPointGround(hit[0], hit[1]) }
    }

    /**
     * 手柄位姿射线与 y=[floorY] 平面求交(STAGE 米制):位姿四元数 [x,y,z,w]
     * 的 -Z 轴为指向(OpenXR 约定),origin=手柄位置。朝下(dy<-1e-6)且交点在
     * 前方(t>0)才有效;结果 [x, z](米)写入新数组(事件级调用,非帧热路径)。
     *
     * 展开式自检(2026-11-10):绕 X 轴俯仰 q=(sin(a/2),0,0,cos(a/2)) 时
     * v'=(0, sin a, −cos a);单位四元数 q=(0,0,0,1) 时 v'=(0,0,−1)。
     */
    private fun intersectGroundPlane(p: FloatArray, floorY: Float): FloatArray? {
        val qx = p[3]; val qy = p[4]; val qz = p[5]; val qw = p[6]
        // v' = q·(0,0,-1)·q⁻¹:v + 2·cross(q.xyz, cross(q.xyz, v) + qw·v)
        // 代入 v=(0,0,-1) 化简:cross(q.xyz, v)=(-qy, qx, 0),与 qw·v 相加后
        // 再叉乘展开得以下三式(z 分量的符号对拍过俯仰/单位四元数两例)
        val dx = -2f * qy * qw - 2f * qz * qx
        val dy = -2f * qz * qy + 2f * qx * qw
        val dz = -1f + 2f * (qx * qx + qy * qy)
        if (dy >= -1e-6f) return null  // 不朝下
        val t = (floorY - p[1]) / dy
        if (t <= 0f) return null       // 交点在射线后方
        return floatArrayOf(p[0] + t * dx, p[2] + t * dz)
    }

    /** state 快照用摘要。 */
    fun describeState(): String =
        "poseUpdates=$poseUpdates pointReq=$pointRequests(pointMissNoFloor=$pointMissesNoFloor) " +
            "reanchorReq=$reanchorRequests waveReq=$waveRequests(waveNoHook=$waveDroppedNoHook) " +
            "joy=$joystickEvents"

    companion object {
        private const val HAND_COUNT = 2
        private const val POSE_FLOATS = 7
        private const val HAND_LEFT = 0
        private const val HAND_RIGHT = 1
        private const val HIT_FMT = "%.2f"

        /** 握把单独长按判面板手势的阈值(扳机按下沿即取消;走路/重锚不受影响)。 */
        private const val GRIP_LONG_PRESS_MS = 600L

        /**
         * 挥手回应动画(app/src/main/assets/animations 正本里的打招呼类 VRMA,
         * 经 one-shot 链路播放,播完自然回待机)。已随 xrapp/build.gradle.kts
         * copyXrAvatar 打进 APK(include 一行);未打包(如裁剪 assets)时
         * onWaveGreet 内 one-shot 播放会如实报「assets 里没有」。
         */
        const val WAVE_ANIM_ASSET = "animations/Greeting While Standing.vrma"
    }
}
