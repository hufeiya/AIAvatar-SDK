package com.neethu.aiavatar_xr

import android.os.Handler
import android.os.Looper
import com.neethu.avatarxr.XrHandGesture
import com.neethu.avatarxr.XrHandGestureListener
import com.neethu.avatarxr.XrInputListener

/**
 * 手柄输入消费层(契约 B 的宿主侧实现,docs/xr-openxr-feasibility.md §5 交互):
 *
 * | 输入 | 动作 | 说明 |
 * |---|---|---|
 * | 右手主键按住/松开 | PTT 开始/结束录音 | 任务 2;主键实体以运行时枚举 dump 为准 |
 * | 右手 握把按住+扳机按下沿 | 射线指地 → walkToStage(x,z,true) | 任务 3;右手=指地走 |
 * | 左手 握把按住+扳机按下沿 | 重新放置 reanchorToHead() | 任务 3;契约 B 无摇杆按下事件,按 ask「或自定组合」落成对称组合,已写进 state 说明 |
 * | 摇杆/位姿 | 记录(位姿供射线,摇杆暂未消费) | 位姿=STAGE 米制 |
 * | 手势:抬手+掌心摆动(P2 挥手) | 挥手回应:打招呼动画挂 play_anim 链路 | 见 [onWaveGreet];识别(抬手+掌心摆动+防抖)在 avatar-xr 的 XrHandWaveDetector 状态机,本类只消费事件 |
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
     * 挥手回应主线程触发点(P2「挥手回应」):既有 play_anim 链路的落点——
     * `mount.setIdleAnimationFromAssets(WAVE_ANIM_ASSET)`(与 XR_CMD play_anim
     * 同一条挂 idle 链)。null=触发点未接线(装配侧未传),手势只识别+打点+
     * 计数并如实记「未接线」,不假装成功。有默认值,装配侧可增量接线。
     */
    private val onWaveGreet: (() -> Unit)? = null,
) : XrInputListener, XrHandGestureListener {

    private val main = Handler(Looper.getMainLooper())

    /**
     * 当前地面高度快照(STAGE 米,null=虚拟地面未开)。主线程在装配期/状态
     * 刷新时写入(MainActivity.refreshFloorSnapshot,读契约 A virtualFloorYStage),
     * XR 线程射线求交只读。
     */
    @Volatile var floorYStageSnapshot: Float? = null

    // ── XR 线程状态(仅 XR 线程读写,无锁)────────────────────────────────────
    private val trigger = BooleanArray(HAND_COUNT)
    private val grip = BooleanArray(HAND_COUNT)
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

    // ── 契约 B:XrInputListener(XR 线程回调)─────────────────────────────────

    override fun onPrimaryButton(hand: Int, pressed: Boolean) {
        // PTT 双手同效(与 state 帮助文案一致:右手 A/B、左手 X/Y;此前左手
        // 打点「未分配动作」,2026-11-13 佩戴实测按 X 无反应后对齐)
        main.post { if (pressed) onPttPress() else onPttRelease() }
    }

    override fun onTrigger(hand: Int, pressed: Boolean) {
        val was = trigger[hand]
        trigger[hand] = pressed
        if (!was && pressed) onComboEdge(hand)
    }

    override fun onGrip(hand: Int, pressed: Boolean) {
        val was = grip[hand]
        grip[hand] = pressed
        // 组合完成可以两种次序到达(先扣扳机再握把/先握把再扣扳机),两边都触发
        if (!was && pressed && trigger[hand]) onComboEdge(hand)
    }

    override fun onJoystick(hand: Int, x: Float, y: Float) {
        // 摇杆暂未消费(契约 B 无「摇杆按下」事件,重新放置已落成握把+扳机组合);
        // 值打点留观,后续批次接走动驱动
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
        log("GESTURE: hand=$hand 挥手 → 挥手回应($WAVE_ANIM_ASSET 经 play_anim 链路)")
        main.post { hook() }
    }

    // ── 组合键边沿(XR 线程)───────────────────────────────────────────────────

    /** 「握把按住 + 扳机按下」组合完成(两种次序都算一次)。 */
    private fun onComboEdge(hand: Int) {
        if (!grip[hand] || !trigger[hand]) return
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
            "reanchorReq=$reanchorRequests waveReq=$waveRequests(waveNoHook=$waveDroppedNoHook)"

    companion object {
        private const val HAND_COUNT = 2
        private const val POSE_FLOATS = 7
        private const val HAND_LEFT = 0
        private const val HAND_RIGHT = 1
        private const val HIT_FMT = "%.2f"

        /**
         * 挥手回应动画(app/src/main/assets/animations 正本里的打招呼类 VRMA,
         * 经既有 play_anim 链路挂载)。已随 xrapp/build.gradle.kts copyXrAvatar
         * 打进 APK(include 一行);未打包(如裁剪 assets)时 onWaveGreet 内
         * play_anim 会如实报「assets 里没有」。
         */
        const val WAVE_ANIM_ASSET = "animations/Greeting While Standing.vrma"
    }
}
