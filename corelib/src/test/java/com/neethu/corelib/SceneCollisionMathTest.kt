package com.neethu.corelib

import com.neethu.corelib.internal.AvatarCircle
import com.neethu.corelib.internal.BlockedWalkWindow
import com.neethu.corelib.internal.ColliderKind
import com.neethu.corelib.internal.GroundSnapFollower
import com.neethu.corelib.internal.LocomotionEngine
import com.neethu.corelib.internal.SceneAvatarCircles
import com.neethu.corelib.internal.SceneCollisionFilter
import com.neethu.corelib.internal.SceneCollisionMath
import com.neethu.corelib.internal.SceneCollisionWorld
import com.neethu.corelib.internal.SceneCollider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 场景碰撞层纯数学单测（SceneCollisionMath + SceneCollisionWorld，
 * docs/collision-feasibility.md §4）。Filament 胶水（双写入点拦截/blocked
 * 事件）真机验，照 SceneInteractionMathTest 传统。
 */
class SceneCollisionMathTest {

    companion object {
        /** dream_bedroom 地板世界 y（§4.1 示例值）。 */
        private const val FLOOR_Y = -0.97f
        private const val BODY_H = 1.7f
        private const val STEP_H = 0.25f
        private const val R = SceneCollisionMath.DEFAULT_BODY_RADIUS_M
    }

    /** 底面落在场景地板上的竖直棱柱（§4.1 例：墙/家具/台阶全这个形态）。 */
    private fun collider(
        id: String,
        x: Float,
        z: Float,
        hx: Float,
        hz: Float,
        h: Float = 2.6f,
        y: Float = FLOOR_Y,
        kind: ColliderKind = ColliderKind.WALL,
        yawDeg: Float = 0f,
    ) = SceneCollider(id, kind, x, y, z, hx, hz, h, yawDeg)

    // ── 垂直区间过滤（§4.3 步骤 1 前半）────────────────────────────────

    @Test
    fun `step top under the lift band does not block the walk`() {
        // 台阶 top = -0.97+0.16 = -0.81 ≤ feetY+stepHeight(-0.72)：P1 的地面
        // 抬升域，P0 不参与水平阻挡——一路走过去原样通过（§4.3 要点前半）
        val world = SceneCollisionWorld()
        world.attach(
            listOf(collider("step", 3f, -2f, 0.5f, 0.28f, h = 0.16f, kind = ColliderKind.STEP)),
            FLOOR_Y,
        )
        val r = world.resolveHorizontal(3f, -2.9f, 0f, 1f, feetY = FLOOR_Y, bodyHeightM = BODY_H)
        assertEquals(-1.9f, r.z, 1e-5f)
        assertEquals(3f, r.x, 1e-5f)
        assertFalse(r.blocked)
        assertNull(r.colliderId)
    }

    @Test
    fun `bed top over the lift band blocks the walk`() {
        // 床 top = -0.97+0.55 = -0.42 > feetY+stepHeight：参与阻挡，停在床沿
        // 外一臂（top 0.55m > 0.25m → 上床必须走交互链，§4.3 要点后半）
        val world = SceneCollisionWorld()
        world.attach(
            listOf(collider("bed", -2.5f, -5f, 1.1f, 0.62f, h = 0.55f, kind = ColliderKind.FURNITURE)),
            FLOOR_Y,
        )
        val r = world.resolveHorizontal(-2.5f, -6.2f, 0f, 1.2f, feetY = FLOOR_Y, bodyHeightM = BODY_H)
        assertTrue(r.blocked)
        assertEquals("bed", r.colliderId)
        assertEquals(-5.62f - R, r.z, 1e-4f) // 床南沿 -5.62 − r
        assertEquals(-2.5f, r.x, 1e-5f)
    }

    @Test
    fun `rug overhead and band-touch colliders are all non-overlapping`() {
        // 地毯（prop，top≈地板）：整段在可动带之下
        val rug = collider("rug", 0f, 0f, 0.5f, 0.5f, h = 0.02f, kind = ColliderKind.PROP)
        assertFalse(SceneCollisionMath.verticalOverlap(rug, FLOOR_Y, BODY_H, STEP_H))
        // 吊柜：整段在可动带 [feetY+step, feetY+身高] 之上（够不着）
        val overhead = collider("overhead", 0f, 0f, 0.5f, 0.5f, h = 0.8f, y = FLOOR_Y + 2f)
        assertFalse(SceneCollisionMath.verticalOverlap(overhead, FLOOR_Y, BODY_H, STEP_H))
        // 顶面恰在带底：≤ feetY+stepHeight 即可抬升域（§4.3 ground 规则），
        // 不算相交——严格不等号
        val touch = collider("touch", 0f, 0f, 0.5f, 0.5f, h = STEP_H)
        assertFalse(SceneCollisionMath.verticalOverlap(touch, FLOOR_Y, BODY_H, STEP_H))
        // 再高 1mm 就相交
        val just = collider("just", 0f, 0f, 0.5f, 0.5f, h = STEP_H + 1e-3f)
        assertTrue(SceneCollisionMath.verticalOverlap(just, FLOOR_Y, BODY_H, STEP_H))
    }

    // ── 圆-OBB 推离：四象限方向与深度 ──────────────────────────────────

    private val pillar = collider("pillar", 0f, 0f, 0.3f, 0.3f)

    @Test
    fun `approaching from minus x pushes out along minus x`() {
        // 圆心在 -x 面外 0.12：法线 -x，深度 = r − 0.12，推到面外一臂
        val push = SceneCollisionMath.circlePenetrationXz(-0.42f, 0f, R, pillar)!!
        assertEquals(-1f, push.normalX, 1e-4f)
        assertEquals(0f, push.normalZ, 1e-4f)
        assertEquals(R - 0.12f, push.depthM, 1e-5f)
        assertEquals(-0.5f, -0.42f + push.normalX * push.depthM, 1e-4f) // 面 -0.3 − r
    }

    @Test
    fun `approaching from plus x pushes out along plus x`() {
        val push = SceneCollisionMath.circlePenetrationXz(0.42f, 0f, R, pillar)!!
        assertEquals(1f, push.normalX, 1e-4f)
        assertEquals(0f, push.normalZ, 1e-4f)
        assertEquals(R - 0.12f, push.depthM, 1e-5f)
        assertEquals(0.5f, 0.42f + push.normalX * push.depthM, 1e-4f)
    }

    @Test
    fun `approaching from minus z pushes out along minus z`() {
        val push = SceneCollisionMath.circlePenetrationXz(0f, -0.42f, R, pillar)!!
        assertEquals(0f, push.normalX, 1e-4f)
        assertEquals(-1f, push.normalZ, 1e-4f)
        assertEquals(R - 0.12f, push.depthM, 1e-5f)
        assertEquals(-0.5f, -0.42f + push.normalZ * push.depthM, 1e-4f)
    }

    @Test
    fun `approaching from plus z pushes out along plus z`() {
        val push = SceneCollisionMath.circlePenetrationXz(0f, 0.42f, R, pillar)!!
        assertEquals(0f, push.normalX, 1e-4f)
        assertEquals(1f, push.normalZ, 1e-4f)
        assertEquals(R - 0.12f, push.depthM, 1e-5f)
        assertEquals(0.5f, 0.42f + push.normalZ * push.depthM, 1e-4f)
    }

    @Test
    fun `circle center inside the box exits through the nearest face`() {
        // 圆心在棱柱内（lx=0.1，距 +x 面 0.2 最近）：沿 +x 面退出，
        // 深度 = 面距 + r（推到 0.5 = 面 0.3 + r）
        val push = SceneCollisionMath.circlePenetrationXz(0.1f, 0f, R, pillar)!!
        assertEquals(1f, push.normalX, 1e-4f)
        assertEquals(0f, push.normalZ, 1e-4f)
        assertEquals(0.2f + R, push.depthM, 1e-5f)
    }

    @Test
    fun `grazing at exactly the circle radius does not penetrate`() {
        // 圆心距面恰 r：零穿透——贴墙滑行不误报 blocked。几何全用 2 的幂
        // （0.25/0.5 精确可表示）：0.3f 这类字面量有 ±1ulp 噪声，会让「恰触」
        // 变成 1e-8 级假穿透，测不到严格不等号本身
        val quarter = collider("quarter", 0f, 0f, 0.25f, 0.25f)
        assertNull(SceneCollisionMath.circlePenetrationXz(-0.5f, 0f, 0.25f, quarter))
        // 再近 1cm 就是真穿透（深度 = r − 0.24 > 0）
        assertTrue(
            SceneCollisionMath.circlePenetrationXz(-0.49f, 0f, 0.25f, quarter)!!.depthM > 0f,
        )
    }

    // ── yaw 旋转（世界系圆-OBB 的旋转半边）────────────────────────────

    @Test
    fun `yaw 90 wall faces east-west movement`() {
        // 局部 +x 长墙（hx=3.65, hz=0.12）yaw 90 → 长轴沿世界 Z，长面法线 ±X：
        // 圆在 -x 侧 0.13 处穿透 → 法线 -x（yaw 0 时这里是短面，法线该是 ∓z）
        val wall = collider("wall_east", 0f, 0f, 3.65f, 0.12f, yawDeg = 90f)
        val push = SceneCollisionMath.circlePenetrationXz(-0.25f, 0f, R, wall)!!
        assertEquals(-1f, push.normalX, 1e-4f)
        assertEquals(0f, push.normalZ, 1e-4f)
        assertEquals(R - 0.13f, push.depthM, 1e-5f)
    }

    @Test
    fun `yaw 45 face normal points along the rotated diagonal`() {
        // 圆心放局部 (0.5, 0)（+x 面外 0.1）：世界 = (cos45·0.5, −sin45·0.5)，
        // 法线 = 局部 +x 轴 → 世界 (cos45, −sin45)
        val slab = collider("slab", 0f, 0f, 0.4f, 0.15f, yawDeg = 45f)
        val c45 = sqrt(0.5f)
        val px = c45 * 0.5f
        val pz = -c45 * 0.5f
        val push = SceneCollisionMath.circlePenetrationXz(px, pz, R, slab)!!
        assertEquals(c45, push.normalX, 1e-4f)
        assertEquals(-c45, push.normalZ, 1e-4f)
        assertEquals(R - 0.1f, push.depthM, 1e-4f)
    }

    // ── 逐帧 resolve：墙滑 / 角落收敛 / blocked 检测输入 ───────────────

    private fun wallEastWorld(): SceneCollisionWorld {
        val world = SceneCollisionWorld()
        world.attach(listOf(collider("wall_east", 0.5f, 0f, 0.1f, 1f)), 0f)
        return world
    }

    @Test
    fun `diagonal move into a wall keeps the tangential component`() {
        // 指令 (0.3, 0.1) 冲向 +x 侧墙（面 x=0.4）：法向被削到面外一臂，
        // 切向 z 分量原样保留 = 墙滑
        val r = wallEastWorld().resolveHorizontal(0f, 0f, 0.3f, 0.1f, feetY = 0f, bodyHeightM = BODY_H)
        assertEquals(0.4f - R, r.x, 1e-4f)
        assertEquals(0.1f, r.z, 1e-5f)
        assertTrue(r.blocked)
        assertEquals("wall_east", r.colliderId)
    }

    @Test
    fun `head-on move at the wall face makes zero progress`() {
        // 已贴墙（x = 面−r）下一帧仍全速冲：修正后原地不动——渲染层 N 帧
        // 「实际位移/指令位移 < 0.1」blocked 检测的输入（§4.3 步骤 3）
        val r = wallEastWorld().resolveHorizontal(0.4f - R, 0f, 0.3f, 0f, feetY = 0f, bodyHeightM = BODY_H)
        assertEquals(0.4f - R, r.x, 1e-5f)
        assertEquals(0f, r.z, 1e-5f)
        assertTrue(r.blocked)
    }

    @Test
    fun `corner move converges into the pocket between two walls`() {
        // 两面垂直墙（面 x=0.4 / z=0.4）对角冲：推离 A 顶进 B、再推离 B，
        // 4 轮上限内收敛在两面的 r 外侧角袋，归因为最后一次推离
        val world = SceneCollisionWorld()
        world.attach(
            listOf(
                collider("wall_a", 0.55f, 0f, 0.15f, 1f), // 面 x=0.4
                collider("wall_b", 0f, 0.55f, 1f, 0.15f), // 面 z=0.4
            ),
            0f,
        )
        val r = world.resolveHorizontal(0f, 0f, 0.5f, 0.5f, feetY = 0f, bodyHeightM = BODY_H)
        assertEquals(0.4f - R, r.x, 1e-4f)
        assertEquals(0.4f - R, r.z, 1e-4f)
        assertTrue(r.blocked)
        assertEquals("wall_b", r.colliderId)
    }

    @Test
    fun `move clear of all colliders passes through untouched`() {
        // §10 坑 9 前半语义锁死：colliders 只在真挡路时介入——bounds 内无碰撞
        // 路径必须原样通过（零漂移），引擎「root 位置每帧权威回读」不变
        val world = SceneCollisionWorld()
        world.attach(
            listOf(
                collider("wall_north", 0f, -7.15f, 3.65f, 0.12f),
                collider("bed", -2.5f, -5f, 1.1f, 0.62f, h = 0.55f, kind = ColliderKind.FURNITURE),
                collider("step", 3f, -2f, 0.5f, 0.28f, h = 0.16f, kind = ColliderKind.STEP),
            ),
            FLOOR_Y,
        )
        val r = world.resolveHorizontal(0f, 0f, 1.5f, 1f, feetY = FLOOR_Y, bodyHeightM = BODY_H)
        assertEquals(1.5f, r.x, 0f)
        assertEquals(1f, r.z, 0f)
        assertFalse(r.blocked)
        assertNull(r.colliderId)
    }

    @Test
    fun `heading composed move resolves in world space`() {
        // 坑 11：碰撞全在世界系——渲染层按 forward = (sin h, 0, cos h)（与
        // LocomotionEngine 同式）合成位移，数学层只认世界坐标；VRM0 的 Y-180
        // 烘焙翻转只活在 rootHeadingRad 的提取符号里，这里无感知
        val world = SceneCollisionWorld()
        world.attach(listOf(collider("wall_north", 0f, -0.5f, 1f, 0.1f)), 0f)
        val h = Math.PI.toFloat() // 面朝 −Z
        val step = 0.3f
        val r = world.resolveHorizontal(
            0f, 0f, sin(h) * step, cos(h) * step, feetY = 0f, bodyHeightM = BODY_H,
        )
        assertEquals(0f, r.x, 1e-5f)
        assertEquals(-0.4f + R, r.z, 1e-4f) // 面 z=-0.4 外一臂
        assertTrue(r.blocked)
        assertEquals("wall_north", r.colliderId)
    }

    // ── SceneCollisionWorld：注入 / 开关 / 缓存失效 ────────────────────

    @Test
    fun `empty world is an identity resolve`() {
        val world = SceneCollisionWorld()
        assertEquals(0, world.colliderCount)
        val r = world.resolveHorizontal(1f, 2f, 0.3f, -0.4f, feetY = FLOOR_Y, bodyHeightM = BODY_H)
        assertEquals(1.3f, r.x, 0f)
        assertEquals(1.6f, r.z, 0f)
        assertFalse(r.blocked)
        assertNull(r.colliderId)
    }

    @Test
    fun `scene stepHeight override can make the bed walkable`() {
        // §4.1「场景可覆盖」：阈值抬到 0.6 后床 top 0.55 ≤ 0.6 进抬升域不挡
        val world = SceneCollisionWorld()
        world.attach(
            listOf(collider("bed", -2.5f, -5f, 1.1f, 0.62f, h = 0.55f, kind = ColliderKind.FURNITURE)),
            FLOOR_Y,
            stepHeightM = 0.6f,
        )
        assertEquals(0.6f, world.stepHeightM, 0f)
        assertEquals(FLOOR_Y, world.floorY, 0f)
        val r = world.resolveHorizontal(-2.5f, -6.2f, 0f, 1.2f, feetY = FLOOR_Y, bodyHeightM = BODY_H)
        assertFalse(r.blocked)
        assertEquals(-5f, r.z, 1e-5f)
    }

    @Test
    fun `attach replaces the collider set for the next resolve`() {
        // 照 occlusion attach 标脏语义：换数据后下一次 resolve 必须反映新布局
        // （惰性缓存若不失效会继续拿旧棱柱挡路）；invalidate 后照常工作
        val world = wallEastWorld()
        assertTrue(world.resolveHorizontal(0f, 0f, 0.3f, 0f, feetY = 0f, bodyHeightM = BODY_H).blocked)
        world.attach(emptyList(), 0f)
        world.invalidate()
        assertEquals(0, world.colliderCount)
        assertTrue(world.colliderIds().isEmpty())
        val r = world.resolveHorizontal(0f, 0f, 0.3f, 0f, feetY = 0f, bodyHeightM = BODY_H)
        assertFalse(r.blocked)
        assertEquals(0.3f, r.x, 0f)
    }

    @Test
    fun `disabled world passes the move through`() {
        // 主开关（ai_cmd colliders 开关的落点，照 SceneOcclusionController.enabled）
        val world = wallEastWorld()
        world.enabled = false
        val r = world.resolveHorizontal(0f, 0f, 0.3f, 0f, feetY = 0f, bodyHeightM = BODY_H)
        assertFalse(r.blocked)
        assertEquals(0.3f, r.x, 0f)
        assertNull(r.colliderId)
    }

    @Test
    fun `resolve is deterministic with no cross-frame drift`() {
        // 引擎每帧以 root 矩阵为权威：resolve 必须是纯函数——同输入同输出，
        // 贴墙连帧推进不沿法线漂移、不积累位移
        val world = wallEastWorld()
        val r1 = world.resolveHorizontal(0f, 0f, 0.3f, 0f, feetY = 0f, bodyHeightM = BODY_H)
        val r2 = world.resolveHorizontal(r1.x, r1.z, 0.3f, 0f, feetY = 0f, bodyHeightM = BODY_H)
        val r3 = world.resolveHorizontal(r2.x, r2.z, 0.3f, 0f, feetY = 0f, bodyHeightM = BODY_H)
        assertEquals(r2.x, r3.x, 0f)
        assertEquals(r2.z, r3.z, 0f)
        assertEquals(0.4f - R, r3.x, 1e-5f)
        assertTrue(r1.blocked)
        assertTrue(r3.blocked)
    }

    // ── blocked 判定窗口（§4.3 步骤 3，BlockedWalkWindow）──────────────

    @Test
    fun `blocked fires on the Nth consecutive starved frame with the last blocker`() {
        // 连续 N 帧实际/指令 < 0.1 才触发；归因 = 最后被挡帧的挡路者
        // （中途换挡路者跟人走）。帧序：10 帧 "a" + 10 帧 "b"
        val w = BlockedWalkWindow()
        repeat(10) { assertNull(w.feed(0.02f, 0f, "a")) }
        repeat(9) { assertNull(w.feed(0.02f, 0f, "b")) }
        assertEquals("b", w.feed(0.02f, 0f, "b"))
    }

    @Test
    fun `one progressing frame resets the streak`() {
        // 「连续」语义：一帧有实际进展（墙滑切向分量足，比值 0.7）即清零，
        // 19+1+19 的帧序到不了 N
        val w = BlockedWalkWindow()
        repeat(19) { assertNull(w.feed(0.02f, 0f, "bed")) }
        assertNull(w.feed(0.02f, 0.014f, "bed"))
        repeat(19) { assertNull(w.feed(0.02f, 0f, "bed")) }
        assertEquals("bed", w.feed(0.02f, 0f, "bed"))
    }

    @Test
    fun `zero-command frames neither accumulate nor reset the streak`() {
        // 起步 hold/刹车尾/原地转的零指令帧（含 0/0 噪声）：夹在被挡帧中间
        // 不中断「连续」——顶墙途中一帧零指令不能洗白积累
        val w = BlockedWalkWindow()
        repeat(19) { assertNull(w.feed(0.02f, 0f, "bed")) }
        repeat(5) { assertNull(w.feed(5e-4f, 0f, null)) }
        assertEquals("bed", w.feed(0.02f, 0f, "bed"))
    }

    @Test
    fun `ratio exactly at the threshold is not starvation`() {
        // 实际 = 指令×0.1 恰在阈值：严格不等号不算被挡（与推离「恰触零穿透」
        // 同款语义）；测试里用同一表达式 0.25f*0.1f 保证两侧浮点逐位一致
        val w = BlockedWalkWindow()
        repeat(50) { assertNull(w.feed(0.25f, 0.25f * 0.1f, "bed")) }
        // 再小一半就是真被挡
        assertNull(w.feed(0.25f, 0.25f * 0.1f * 0.5f, "bed"))
    }

    @Test
    fun `trigger settles the window and requires a fresh streak`() {
        // 触发即结算自清：调用方漏 reset 也不会下一帧连发第二个停步
        val w = BlockedWalkWindow()
        repeat(19) { assertNull(w.feed(0.02f, 0f, "bed")) }
        assertEquals("bed", w.feed(0.02f, 0f, "bed"))
        assertNull(w.feed(0.02f, 0f, "bed"))
    }

    @Test
    fun `reset clears the streak and the attribution`() {
        val w = BlockedWalkWindow()
        repeat(19) { assertNull(w.feed(0.02f, 0f, "bed")) }
        w.reset()
        assertNull(w.feed(0.02f, 0f, "bed"))
    }

    @Test
    fun `starved frames without a collider keep the earlier attribution`() {
        // 防御缝：blocked 的 resolve 必有 colliderId（不变量），喂 null 不清账
        // ——归因仍指向积累期见过的最后挡路者
        val w = BlockedWalkWindow()
        repeat(5) { assertNull(w.feed(0.02f, 0f, "bed")) }
        repeat(14) { assertNull(w.feed(0.02f, 0f, null)) }
        assertEquals("bed", w.feed(0.02f, 0f, null))
    }

    @Test
    fun `head-on wall walk starves into a blocked trigger via real resolve`() {
        // 渲染层协议实测：逐帧 resolve → feed(指令模长, 实际模长, 本帧挡路者)。
        // 正撞墙（面 x=0.4）：前段自由走近（比值 1 不积累），贴墙后每帧被顶回，
        // 第 20 个被挡帧归因 wall_east——远快于停滞看门狗的 5s 停滞窗（互斥依据）
        val world = wallEastWorld()
        val w = BlockedWalkWindow()
        val step = 0.02f
        var x = 0f
        var fired: String? = null
        var frames = 0
        while (fired == null) {
            val r = world.resolveHorizontal(x, 0f, step, 0f, feetY = 0f, bodyHeightM = BODY_H)
            val actual = hypot(r.x - x, r.z)
            x = r.x
            frames++
            fired = w.feed(step, actual, if (r.blocked) r.colliderId else null)
            assertTrue("no trigger in $frames frames", frames < 1000)
        }
        assertEquals("wall_east", fired)
        assertTrue(frames >= 20)
    }

    @Test
    fun `wall sliding at an angle never starves into blocked`() {
        // 斜撞墙（指令法向:切向 = 3:1）：法向被吃、切向足量保留（比值 ~0.32），
        // 300 帧墙滑零触发——§7.2「顶着墙走」的手感与 AI 绕墙都靠这条不误报
        val world = wallEastWorld()
        val w = BlockedWalkWindow()
        val dx = 0.015f
        val dz = 0.005f
        var x = 0f
        var z = 0f
        repeat(300) {
            val r = world.resolveHorizontal(x, z, dx, dz, feetY = 0f, bodyHeightM = BODY_H)
            val actual = hypot(r.x - x, r.z - z)
            x = r.x
            z = r.z
            assertNull(w.feed(hypot(dx, dz), actual, if (r.blocked) r.colliderId else null))
        }
    }

    // ── colliders_debug 命中查询（§6 T4，与 resolve 同源只读不改位）──────

    @Test
    fun `hit query lists every blocking prism not just the deepest`() {
        // resolve 每轮只推最深者，hitsAt 列出全部命中（两棱柱重叠区探针）：
        // bed（穿透 0.1）与 nightstand（穿透 0.1）同时出现在结果里，深度与
        // 单体 circlePenetrationXz 一致
        val bed = collider("bed", 0f, 0f, 1.1f, 0.62f, h = 0.55f, kind = ColliderKind.FURNITURE)
        val nightstand = collider("nightstand", 0f, 0.2f, 0.29f, 0.32f, h = 1.1f, kind = ColliderKind.FURNITURE)
        val hits = SceneCollisionMath.hitsAt(0f, 0f, R, FLOOR_Y, BODY_H, STEP_H, listOf(bed, nightstand))
        assertEquals(setOf("bed", "nightstand"), hits.map { it.colliderId }.toSet())
        val bedDepth = SceneCollisionMath.circlePenetrationXz(0f, 0f, R, bed)!!.depthM
        assertEquals(bedDepth, hits.first { it.colliderId == "bed" }.depthM, 0f)
    }

    @Test
    fun `hit query honors the vertical band like resolve`() {
        // 台阶（带底抬升域）与吊柜（带顶之上）都不出现在命中里，床挡
        val step = collider("step", 0f, 0f, 0.5f, 0.28f, h = 0.16f, kind = ColliderKind.STEP)
        val overhead = collider("overhead", 0f, 0f, 0.5f, 0.5f, h = 0.8f, y = FLOOR_Y + 2f)
        val bed = collider("bed", 0f, 0f, 1.1f, 0.62f, h = 0.55f, kind = ColliderKind.FURNITURE)
        val hits = SceneCollisionMath.hitsAt(0f, 0f, R, FLOOR_Y, BODY_H, STEP_H, listOf(step, overhead, bed))
        assertEquals(listOf("bed"), hits.map { it.colliderId })
    }

    @Test
    fun `hit query is read-only and deterministic`() {
        // 只读语义：反复查询同点结果逐位一致（不产生状态/漂移），深度与推离
        // 的圆-OBB 同式（外点 = r − 面距），「恰触」零穿透语义一致
        val world = SceneCollisionWorld()
        world.attach(listOf(collider("wall_east", 0.5f, 0f, 0.1f, 1f)), 0f) // 面 x=0.4
        val a = world.hitsAt(0.38f, 0f, feetY = 0f, bodyHeightM = BODY_H)
        val b = world.hitsAt(0.38f, 0f, feetY = 0f, bodyHeightM = BODY_H)
        assertEquals(a, b)
        assertEquals("wall_east", a.single().colliderId)
        assertEquals(R - 0.02f, a.single().depthM, 1e-4f)
        // 恰触（圆心距面恰 r，x = 0.4 − R）：不算命中（严格不等号同款）
        assertTrue(world.hitsAt(0.4f - R, 0f, feetY = 0f, bodyHeightM = BODY_H).isEmpty())
    }

    @Test
    fun `disabled or empty world yields no hits`() {
        val world = wallEastWorld()
        assertTrue(world.hitsAt(0.42f, 0f, feetY = 0f, bodyHeightM = BODY_H).isNotEmpty())
        world.enabled = false
        assertTrue(world.hitsAt(0.42f, 0f, feetY = 0f, bodyHeightM = BODY_H).isEmpty())
        // 空世界（removeScene 清空态）恒空
        val empty = SceneCollisionWorld()
        assertTrue(empty.hitsAt(0f, 0f, feetY = 0f, bodyHeightM = BODY_H).isEmpty())
    }

    @Test
    fun `hit query sees a freshly attached set without explicit invalidate`() {
        // attach 标脏 → 下一次 hitsAt 惰性重建派生缓存（照 resolve 同款语义）
        val world = SceneCollisionWorld()
        assertTrue(world.hitsAt(0f, 0f, feetY = 0f, bodyHeightM = BODY_H).isEmpty())
        world.attach(listOf(collider("bed", 0f, 0f, 1.1f, 0.62f, h = 0.55f, kind = ColliderKind.FURNITURE)), FLOOR_Y)
        assertEquals("bed", world.hitsAt(0f, 0f, feetY = FLOOR_Y, bodyHeightM = BODY_H).single().colliderId)
    }

    @Test
    fun `hit query resolves yawed prisms in world space`() {
        // yaw 90 长墙（局部 hx=3.65 长轴）：世界系命中在 ±x 短距面——探针放在
        // 世界 -x 侧 0.02 穿透；长轴端点之外（z=±4）不命中
        val world = SceneCollisionWorld()
        world.attach(listOf(collider("wall_east", 0f, 0f, 3.65f, 0.12f, yawDeg = 90f)), 0f)
        val hits = world.hitsAt(-0.22f, 0f, feetY = 0f, bodyHeightM = BODY_H)
        assertEquals("wall_east", hits.single().colliderId)
        assertEquals(R - 0.1f, hits.single().depthM, 1e-4f)
        assertTrue(world.hitsAt(0f, 4f, feetY = 0f, bodyHeightM = BODY_H).isEmpty())
    }

    // ── autogen 扫描启发式过滤（§4.2 路线 B，继承 §4.1 豁免规则）────────

    @Test
    fun `floor and ceiling sized slabs are filtered out`() {
        // dream_bedroom 实测：地板 4.13×3.63×0.27、天花板 4.12×3.62×1.29；
        // 大背景板（旧 FOREST_BACKDROP 22×19m）同款出局——XZ 两轴半宽都过阈值
        assertFalse(SceneCollisionMath.isColliderCandidate(4.13f, 3.63f, 0.27f))
        assertFalse(SceneCollisionMath.isColliderCandidate(4.12f, 3.62f, 1.29f))
        assertFalse(SceneCollisionMath.isColliderCandidate(11f, 9.5f, 3f))
    }

    @Test
    fun `walls and furniture survive the slab filter`() {
        // 墙有一个薄轴（dream_bedroom 北墙 4.1×0.35）、家具两轴都小——保留
        assertTrue(SceneCollisionMath.isColliderCandidate(4.1f, 0.35f, 3.4f))
        assertTrue(SceneCollisionMath.isColliderCandidate(0.23f, 3.55f, 3.4f))
        assertTrue(SceneCollisionMath.isColliderCandidate(1.2f, 1.34f, 1.39f))
    }

    @Test
    fun `tiny props drop below the volume threshold`() {
        // PROP_CONTROLLER 棱柱化 ≈0.28×0.11×0.09 ≈ 0.003 < 0.01：忽略；
        // 边几 0.33×0.33×0.6 ≈ 0.065 保留
        assertFalse(SceneCollisionMath.isColliderCandidate(0.14f, 0.11f, 0.09f))
        assertTrue(SceneCollisionMath.isColliderCandidate(0.33f, 0.33f, 0.6f))
    }

    @Test
    fun `slab threshold boundary uses the strict half-open form`() {
        // min(hx,hz) 恰 2.5 = 房间级大板（≥ 剔除）；2.49 保留——边界锁死
        assertFalse(SceneCollisionMath.isColliderCandidate(2.5f, 2.5f, 1f))
        assertTrue(SceneCollisionMath.isColliderCandidate(2.49f, 2.5f, 1f))
        // 体积恰阈值 = 候选（≥ 保留）
        assertTrue(SceneCollisionMath.isColliderCandidate(0.1f, 0.1f, 1f))
        assertFalse(SceneCollisionMath.isColliderCandidate(0.1f, 0.1f, 0.99f))
    }

    // ── P1 地面高度场（§4.3 步骤 2）────────────────────────────────────

    @Test
    fun `ground field returns the step top inside the footprint and the floor outside`() {
        // 足迹内：可踩面 = 台阶顶（top ≤ feetY+stepHeight 入围）；足迹外：场景地板
        val world = SceneCollisionWorld()
        world.attach(
            listOf(collider("step", 3f, -2f, 0.5f, 0.28f, h = 0.16f, kind = ColliderKind.STEP)),
            FLOOR_Y,
        )
        assertEquals(FLOOR_Y + 0.16f, world.groundHeightAt(3f, -2f, feetY = FLOOR_Y), 1e-5f)
        assertEquals(FLOOR_Y, world.groundHeightAt(3f, -2.5f, feetY = FLOOR_Y), 1e-5f)
    }

    @Test
    fun `ground field picks the highest eligible top among overlapping steps`() {
        // 足迹重叠处取最高可踩面（阶梯逐级）；feetY 抬到一级后二级顶仍入围
        val world = SceneCollisionWorld()
        world.attach(
            listOf(
                collider("s1", 0f, 0f, 0.5f, 0.28f, h = 0.16f, kind = ColliderKind.STEP),
                collider("s2", 0f, 0.28f, 0.5f, 0.28f, h = 0.32f, y = FLOOR_Y, kind = ColliderKind.STEP),
            ),
            FLOOR_Y,
        )
        // 站一级（feetY = floor+0.16）看二级足迹点：二级 top floor+0.32 ≤ feetY+0.25
        assertEquals(FLOOR_Y + 0.32f, world.groundHeightAt(0f, 0.28f, feetY = FLOOR_Y + 0.16f), 1e-5f)
        // 只在一级足迹内：一级顶
        assertEquals(FLOOR_Y + 0.16f, world.groundHeightAt(0f, -0.1f, feetY = FLOOR_Y + 0.16f), 1e-5f)
    }

    @Test
    fun `stepHeight gates the ground field - step climbs bed does not`() {
        // §4.3 要点的 ground 场侧：同一 stepHeight 管两头——台阶顶（0.16 ≤ 0.25）
        // 是可踩面；床顶（0.55 > 0.25）不进地面场，床面读数仍是地板（上床走交互链）
        val world = SceneCollisionWorld()
        world.attach(
            listOf(
                collider("step", 3f, -2f, 0.5f, 0.28f, h = 0.16f, kind = ColliderKind.STEP),
                collider("bed", -2.5f, -5f, 1.1f, 0.62f, h = 0.55f, kind = ColliderKind.FURNITURE),
            ),
            FLOOR_Y,
        )
        assertEquals(FLOOR_Y + 0.16f, world.groundHeightAt(3f, -2f, feetY = FLOOR_Y), 1e-5f)
        assertEquals(FLOOR_Y, world.groundHeightAt(-2.5f, -5f, feetY = FLOOR_Y), 1e-5f)
    }

    @Test
    fun `ground candidacy includes tops exactly at feetY plus stepHeight`() {
        // §4.3 字面：top(c) ≤ feetY+stepHeight 含等号——恰在抬升域上沿仍可踩。
        // 两侧同一表达式（c.y+c.h 与 feetY+stepHeight 同为 FLOOR_Y+0.25f）逐位一致
        val world = SceneCollisionWorld()
        world.attach(
            listOf(collider("edge", 0f, 0f, 0.5f, 0.5f, h = STEP_H, kind = ColliderKind.STEP)),
            FLOOR_Y,
        )
        assertEquals(FLOOR_Y + STEP_H, world.groundHeightAt(0f, 0f, feetY = FLOOR_Y), 0f)
    }

    @Test
    fun `yawed step footprint gates the ground field in world space`() {
        // 坑 11：y 语义全在世界系，footprint 判定与圆-OBB 同一套 yaw 变换，
        // VRM0/1 同套（Y-180 烘焙翻转在矩阵里，本层不感知）。yaw 90 后局部
        // x↔世界 z：hx=0.28/hz=0.5 → 世界足迹 x∈[-0.5,0.5] z∈[-0.28,0.28]
        val world = SceneCollisionWorld()
        world.attach(
            listOf(
                collider("step_e", 0f, 0f, 0.28f, 0.5f, h = 0.16f, kind = ColliderKind.STEP, yawDeg = 90f),
            ),
            FLOOR_Y,
        )
        assertEquals(FLOOR_Y + 0.16f, world.groundHeightAt(0f, 0.2f, feetY = FLOOR_Y), 1e-5f)
        assertEquals(FLOOR_Y, world.groundHeightAt(0f, 0.4f, feetY = FLOOR_Y), 1e-5f)
    }

    // ── 登阶吸附平滑（§8.2-1，坑 10：临界阻尼跟随）──────────────────────

    @Test
    fun `snap follower approaches critically damped without overshoot`() {
        // 0.16m 级差阶跃：单调逼近零过冲（临界阻尼 ζ=1），~0.1s 落定——
        // 坑 10：吸附过快=视觉高频抖动，过慢=滑步
        val f = GroundSnapFollower()
        val target = FLOOR_Y + 0.16f
        f.reset(FLOOR_Y)
        var prev = FLOOR_Y
        var t = 0f
        val dt = 1f / 60f
        while (t < 1f) {
            val y = f.feed(target, dt)
            assertTrue("overshoot at t=$t: $y > $target", y <= target + 1e-6f)
            assertTrue("non-monotone at t=$t: $y < $prev", y >= prev - 1e-6f)
            prev = y
            t += dt
            if (abs(y - target) < 1e-3f) break
        }
        assertTrue("did not settle within ${t}s", t < 0.3f)
    }

    @Test
    fun `snap follower tracks a staircase of rising targets with bounded lag`() {
        // 逐级目标（0.16m / 0.3s ≈ 1.2m/s 步速上一级）：滞后有界、末值收敛
        val f = GroundSnapFollower()
        f.reset(FLOOR_Y)
        var y = FLOOR_Y
        var maxLag = 0f
        val dt = 1f / 60f
        for (step in 1..6) {
            val target = FLOOR_Y + step * 0.16f
            repeat(18) { // 0.3s per step
                y = f.feed(target, dt)
                maxLag = maxOf(maxLag, target - y)
            }
        }
        assertTrue("lag $maxLag exceeded one step height", maxLag < 0.16f)
        assertEquals(FLOOR_Y + 0.16f * 6, y, 5e-3f)
    }

    @Test
    fun `snap follower first feed snaps to target and reset drops velocity`() {
        // 首帧无历史直接贴目标（初始化语义：第一走动帧的地面就是脚下地面）；
        // reset 贴位清速——重基线后下一帧零吸附
        val f = GroundSnapFollower()
        assertEquals(5f, f.feed(5f, 1f / 60f), 0f)
        f.feed(5f, 1f / 60f)
        f.reset(1f)
        assertEquals(1f, f.feed(1f, 1f / 60f), 0f)
    }

    // ── resolveGrounded 全帧（§4.3 步骤 1+2/3a/3b，写入点①入口）─────────

    @Test
    fun `walking onto a step climbs via dy with horizontal pass-through`() {
        // 3a 登阶：水平分量原样（台阶不挡），dy>0 向台阶顶平滑吸附——弹簧的
        // 一段不是瞬跳（首帧闭合 ~76%，9Hz 临界阻尼）
        val world = SceneCollisionWorld()
        world.attach(
            listOf(collider("step", 3f, -2f, 0.5f, 0.28f, h = 0.16f, kind = ColliderKind.STEP)),
            FLOOR_Y,
        )
        // 平地帧：跟随器基座落在地板（运行时首走动帧同款）
        world.resolveGrounded(3f, -2.5f, 0f, 0f, feetY = FLOOR_Y, bodyHeightM = BODY_H, dtSeconds = 1f / 60f)
        val r = world.resolveGrounded(
            3f, -2.5f, 0f, 0.3f, feetY = FLOOR_Y, bodyHeightM = BODY_H, dtSeconds = 1f / 60f,
        )
        assertFalse(r.blocked)
        assertNull(r.colliderId)
        assertEquals(3f, r.x, 1e-5f)
        assertEquals(-2.2f, r.z, 1e-5f) // 修正后 XZ 已进足迹（z ∈ [-2.28,-1.72]）
        assertFalse(r.cliff)
        assertTrue("climb dy ${r.dy} should be positive", r.dy > 0f)
        assertTrue("climb dy ${r.dy} should be a spring fraction, not the full 0.16 jump", r.dy < 0.16f)
    }

    @Test
    fun `stepping down within the snap window rides dy back to the floor`() {
        // 3b 窗内回落：站台阶顶横移出足迹（落深 0.16 ≤ 0.35）→ dy<0 平滑落下，
        // 非悬崖
        val world = SceneCollisionWorld()
        world.attach(
            listOf(collider("step", 3f, -2f, 0.5f, 0.28f, h = 0.16f, kind = ColliderKind.STEP)),
            FLOOR_Y,
        )
        world.resolveGrounded(3f, -2f, 0f, 0f, feetY = FLOOR_Y + 0.16f, bodyHeightM = BODY_H, dtSeconds = 1f / 60f)
        val r = world.resolveGrounded(
            3f, -2f, 0f, -0.4f, feetY = FLOOR_Y + 0.16f, bodyHeightM = BODY_H, dtSeconds = 1f / 60f,
        )
        assertFalse(r.cliff)
        assertEquals(-2.4f, r.z, 1e-5f) // 已出足迹（z < -2.28）
        assertTrue("drop dy ${r.dy} should be negative", r.dy < 0f)
        assertTrue("drop dy ${r.dy} should be a spring fraction of 0.16", r.dy > -0.16f)
    }

    @Test
    fun `drop beyond the snap window is a cliff that zeroes the horizontal move`() {
        // 3b 悬崖：落深 0.55 > 0.35 → 该帧水平分量归零（x/z 回 from）、dy=0
        // （不做坠落）；blocked 只归棱柱推离（本帧无），悬崖停步走渲染层
        // blocked 窗口的位移比（实际=0 连续积累）
        val world = SceneCollisionWorld()
        world.attach(
            listOf(collider("platform", 0f, 0f, 1f, 1f, h = 0.55f, y = 0f, kind = ColliderKind.FURNITURE)),
            0f,
        )
        world.resolveGrounded(0f, 0f, 0f, 0f, feetY = 0.55f, bodyHeightM = BODY_H, dtSeconds = 1f / 60f)
        val r = world.resolveGrounded(
            0f, 0f, 0f, 1.2f, feetY = 0.55f, bodyHeightM = BODY_H, dtSeconds = 1f / 60f,
        )
        assertTrue(r.cliff)
        assertEquals(0f, r.x, 0f)
        assertEquals(0f, r.z, 0f)
        assertEquals(0f, r.dy, 0f)
        assertFalse(r.blocked)
        assertNull(r.colliderId)
    }

    @Test
    fun `drop exactly at the snap window boundary still rides down`() {
        // 窗沿边界（≤ 吸附 / > 悬崖）：floorY=0 与 0.35f 逐位精确，同表达式对拍；
        // 再深 1/64 m 就是悬崖
        val world = SceneCollisionWorld()
        world.attach(
            listOf(
                collider(
                    "ledge", 0f, 0f, 1f, 1f, y = 0f,
                    h = SceneCollisionMath.SNAP_DOWN_M, kind = ColliderKind.STEP,
                ),
            ),
            0f,
        )
        world.resolveGrounded(
            0f, 0f, 0f, 0f, feetY = SceneCollisionMath.SNAP_DOWN_M, bodyHeightM = BODY_H, dtSeconds = 1f / 60f,
        )
        val r = world.resolveGrounded(
            0f, 0f, 0f, 1.2f, feetY = SceneCollisionMath.SNAP_DOWN_M, bodyHeightM = BODY_H, dtSeconds = 1f / 60f,
        )
        assertFalse(r.cliff)
        assertTrue(r.dy < 0f)

        val deep = SceneCollisionWorld()
        deep.attach(
            listOf(
                collider(
                    "ledge", 0f, 0f, 1f, 1f, y = 0f,
                    h = SceneCollisionMath.SNAP_DOWN_M + 0.015625f, kind = ColliderKind.STEP,
                ),
            ),
            0f,
        )
        deep.resolveGrounded(
            0f, 0f, 0f, 0f,
            feetY = SceneCollisionMath.SNAP_DOWN_M + 0.015625f, bodyHeightM = BODY_H, dtSeconds = 1f / 60f,
        )
        val r2 = deep.resolveGrounded(
            0f, 0f, 0f, 1.2f,
            feetY = SceneCollisionMath.SNAP_DOWN_M + 0.015625f, bodyHeightM = BODY_H, dtSeconds = 1f / 60f,
        )
        assertTrue(r2.cliff)
        assertEquals(0f, r2.dy, 0f)
    }

    @Test
    fun `walking into a tall step is blocked with zero dy - bed semantics on the ground field`() {
        // stepHeight 双向语义合流：top 超 feetY+step 的棱柱既不进地面场（dy 恒 0
        // 不抬升）也参与水平阻挡（P0 语义）——0.3m 平台上不去也不会被瞬移上去
        val world = SceneCollisionWorld()
        world.attach(
            listOf(collider("platform", 0f, 0f, 1f, 1f, h = 0.3f, y = 0f, kind = ColliderKind.FURNITURE)),
            0f,
        )
        world.resolveGrounded(-2f, 0f, 0f, 0f, feetY = 0f, bodyHeightM = BODY_H, dtSeconds = 1f / 60f)
        val r = world.resolveGrounded(
            -2f, 0f, 1f, 0f, feetY = 0f, bodyHeightM = BODY_H, dtSeconds = 1f / 60f,
        )
        assertTrue(r.blocked)
        assertEquals("platform", r.colliderId)
        assertEquals(-1f - R, r.x, 1e-4f) // 停在面外一臂
        assertEquals(0f, r.dy, 0f)
        assertFalse(r.cliff)
    }

    @Test
    fun `ground follower re-bases after an external teleport instead of gliding down`() {
        // 传送（spawn/定姿恢复/拖拽直写 root，不经写入点①）：root y 跳变超
        // 1mm → 重置基座、传送帧零吸附——否则弹簧会把人从旧高度「滑」向新高度
        val world = SceneCollisionWorld()
        world.attach(
            listOf(collider("step", 0f, 0f, 0.5f, 0.5f, h = 0.16f, kind = ColliderKind.STEP)),
            FLOOR_Y,
        )
        world.resolveGrounded(3f, 0f, 0f, 0f, feetY = FLOOR_Y, bodyHeightM = BODY_H, dtSeconds = 1f / 60f)
        val climb = world.resolveGrounded(
            0f, 0f, 0f, 0f, feetY = FLOOR_Y, bodyHeightM = BODY_H, dtSeconds = 1f / 60f,
        )
        assertTrue("climb should start", climb.dy > 0f)
        // 外部把 root 放回地板后的第一帧：基座重置，零吸附（不是负 dy 下滑）
        val after = world.resolveGrounded(3f, 0f, 0f, 0f, feetY = FLOOR_Y, bodyHeightM = BODY_H, dtSeconds = 1f / 60f)
        assertEquals(0f, after.dy, 0f)
    }

    @Test
    fun `disabled or empty world keeps the ground field inert`() {
        // 开关关闭 / 未挂 sidecar = 恒等：dy 恒 0、永不悬崖（floorY 缺省 0 不可
        // 信，缺 sidecar 的场景不得发射 y——P0 行为逐字节保持）
        val world = SceneCollisionWorld()
        world.attach(
            listOf(collider("step", 0f, 0f, 0.5f, 0.5f, h = 0.16f, kind = ColliderKind.STEP)),
            FLOOR_Y,
        )
        world.enabled = false
        val r = world.resolveGrounded(0f, 0f, 0.3f, 0f, feetY = FLOOR_Y, bodyHeightM = BODY_H, dtSeconds = 1f / 60f)
        assertEquals(0.3f, r.x, 0f)
        assertEquals(0f, r.dy, 0f)
        assertFalse(r.cliff)
        assertEquals(FLOOR_Y, world.groundHeightAt(0f, 0f, feetY = FLOOR_Y), 0f)

        val empty = SceneCollisionWorld()
        val e = empty.resolveGrounded(0f, 0f, 0.3f, 0.4f, feetY = FLOOR_Y, bodyHeightM = BODY_H, dtSeconds = 1f / 60f)
        assertEquals(0.3f, e.x, 0f)
        assertEquals(0.4f, e.z, 0f)
        assertEquals(0f, e.dy, 0f)
        assertFalse(e.cliff)
        assertEquals(FLOOR_Y, empty.groundHeightAt(0f, 0f, feetY = FLOOR_Y), 0f)
    }

    // ── §8.2-2 楼梯限速（斜率探针 + 引擎 cap 消费）──────────────────────

    @Test
    fun `slope probe fires on steps ahead and stays quiet on flat ground and beds`() {
        // 站台阶前半步：探针点落 s1 足迹，0.16/0.30 ≈ 0.53 > 0.4 → 限速；
        // 平地两侧读数相同 → 0；床前探针读地板（床顶超抬升域不进地面场）→
        // 不触发——限速只认台阶，走过家具旁不减速
        val world = SceneCollisionWorld()
        world.attach(
            listOf(
                collider("s1", 0f, 0f, 0.5f, 0.28f, h = 0.16f, kind = ColliderKind.STEP),
                collider("s2", 0f, 0.28f, 0.5f, 0.28f, h = 0.32f, kind = ColliderKind.STEP),
                collider("bed", -3f, 0f, 1.1f, 0.62f, h = 0.55f, kind = ColliderKind.FURNITURE),
            ),
            FLOOR_Y,
        )
        val heading = 0f // 面朝 +Z
        assertTrue(world.isOnStairs(0f, -0.58f, heading, feetY = FLOOR_Y))
        assertFalse(world.isOnStairs(0f, -3f, heading, feetY = FLOOR_Y))
        assertFalse(world.isOnStairs(-3f, -0.9f, heading, feetY = FLOOR_Y))
    }

    @Test
    fun `stairs slope caps the walk to the walk tier and flat ground releases it`() {
        // 渲染层协议实录：逐帧 isOnStairs → engine.speedCapMps → update →
        // resolveGrounded（dy 回灌 y）。跑步速度 2.16 冲过两级台阶：台阶区段
        // commanded ≤ walk 档，登顶再回落（0.32 ≤ snapDown 窗内），过完回平地
        // 恢复全速——「禁跑步」只在斜率超阈时生效
        val world = SceneCollisionWorld()
        world.attach(
            listOf(
                collider("s1", 0f, 0f, 0.5f, 0.28f, h = 0.16f, kind = ColliderKind.STEP),
                collider("s2", 0f, 0.28f, 0.5f, 0.28f, h = 0.32f, kind = ColliderKind.STEP),
            ),
            FLOOR_Y,
        )
        val engine = LocomotionEngine()
        engine.startWalk(0f, 3f, 2.16f, null)
        var y = FLOOR_Y
        var z = -2f
        var maxY = FLOOR_Y
        var sawCap = false
        var sawRelease = false
        var frames = 0
        val dt = 1f / 60f
        while (frames < 600 && engine.snapshot().phase != com.neethu.corelib.WalkPhase.IDLE) {
            frames++
            val capped = world.isOnStairs(0f, z, 0f, feetY = y)
            engine.speedCapMps = if (capped) DriveMath.WALK_MAX_MPS else Float.MAX_VALUE
            val m = engine.update(dt, 0f, y, z, rootHeadingRad = 0f) ?: break
            val r = world.resolveGrounded(0f, z, m.dx, m.dz, feetY = y, bodyHeightM = BODY_H, dtSeconds = dt)
            z = r.z
            y += r.dy
            maxY = maxOf(maxY, y)
            if (capped) {
                sawCap = true
                assertTrue(
                    "on stairs commanded ${m.commandedSpeedMps} exceeds the walk tier",
                    m.commandedSpeedMps <= DriveMath.WALK_MAX_MPS + 1e-4f,
                )
            } else if (!sawRelease && z > 0.8f) { // 台阶足迹 + 探针步长之外 = 平地（只判首个释放帧：近目标的制动尾不属限速语义）
                sawRelease = true
                assertTrue(
                    "flat ground commanded ${m.commandedSpeedMps} stayed capped",
                    m.commandedSpeedMps > DriveMath.WALK_MAX_MPS + 0.1f,
                )
            }
        }
        assertTrue("never capped on stairs", sawCap)
        assertTrue("never released after the stairs", sawRelease)
        assertTrue("never climbed the steps (maxY=$maxY)", maxY >= FLOOR_Y + 0.31f)
        assertEquals("y did not ride back down to the floor", FLOOR_Y, y, 0.05f)
    }

    @Test
    fun `engine speed cap clamps the commanded speed until cleared`() {
        // cap 消费端（§8.2-2 的引擎半边）：限速帧 commanded ≤ cap，撤限恢复
        val engine = LocomotionEngine()
        engine.startWalk(0f, 5f, 2.16f, null)
        var z = 0f
        fun stepFrame(): Float {
            val m = engine.update(1f / 60f, 0f, FLOOR_Y, z, rootHeadingRad = 0f)!!
            z += m.dz
            return m.commandedSpeedMps
        }
        repeat(30) { stepFrame() } // ease 爬坡完成（0.5s > 0.35s）
        assertEquals(2.16f, stepFrame(), 1e-3f)
        engine.speedCapMps = DriveMath.WALK_MAX_MPS
        assertTrue(stepFrame() <= DriveMath.WALK_MAX_MPS + 1e-4f)
        engine.speedCapMps = Float.MAX_VALUE
        assertEquals(2.16f, stepFrame(), 1e-3f)
    }

    @Test
    fun `engine snapshot carries the world-frame root y for walk_state`() {
        // 评审意见 1 修订的观测口：引擎存 update 已收的 rootY → snapshot().y →
        // walk_state 的 pos=(x, y, z)；未 update 过 = 缺省 0
        val engine = LocomotionEngine()
        engine.startWalk(0f, 2f, 1f, null)
        assertEquals(0f, engine.snapshot().y, 0f)
        engine.update(1f / 60f, 0f, FLOOR_Y, 0f)
        assertEquals(FLOOR_Y, engine.snapshot().y, 0f)
    }

    @Test
    fun `engine program motion keeps dy at zero - ground dy is the collision layer's seam`() {
        // 坑 3 落点锁：引擎产出位移的 dy 恒 0（写入点①的 mat[13] += motion.dy
        // 不动 y），地面吸附 dy 只从 resolveGrounded 出——引擎若开始产 dy，
        // 写入点①会双重写 y
        val engine = LocomotionEngine()
        engine.startWalk(0f, 2f, 1f, null)
        var x = 0f
        var z = 0f
        repeat(40) {
            val m = engine.update(1f / 60f, x, FLOOR_Y, z, rootHeadingRad = 0f) ?: return
            assertEquals(0f, m.dy, 0f)
            x += m.dx
            z += m.dz
        }
    }

    // ── SceneCollisionFilter：双渲染器共用过滤组件（坑 12 原文物化）─────
    // 单人 SoulLinkRenderer 与多人 AvatarRuntime 的 updateLocomotion 双写入点
    // 都经它 resolve——三态（空 world / 带 world / 豁免态）的直通与修正在这里
    // 对拍，渲染线程胶水（矩阵写回/setTransform）真机验。

    /** 列主序单位 root 矩阵 + 平移列（组件只读 [12]/[13]/[14]）。 */
    private fun rootMat(x: Float, y: Float, z: Float): FloatArray = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        x, y, z, 1f,
    )

    private fun wallEastFilter(): SceneCollisionFilter {
        val filter = SceneCollisionFilter()
        filter.world.attach(listOf(collider("wall_east", 0.5f, 0f, 0.1f, 1f)), 0f)
        return filter
    }

    @Test
    fun `filter default body height keeps the single player lift band`() {
        // 单人渲染器的 1.5m 可动带抽取后由组件缺省承担——常量漂移即单人
        // 行为漂移，锁死
        assertEquals(1.5f, SceneCollisionFilter.DEFAULT_BODY_HEIGHT_M, 0f)
        assertEquals(1.5f, SceneCollisionFilter().bodyHeightM, 0f)
    }

    @Test
    fun `empty world passes the root motion through at both write points`() {
        // 纯 stage 无场景挂接（AvatarRuntime 未 attach sidecar）= 恒等直通：
        // 修正位移 = 建议位移，账本「实际=指令」，永不 blocked（P0 行为不变）
        val filter = SceneCollisionFilter()
        val grounded = filter.filterRootMotion(
            rootMat(1f, FLOOR_Y, 2f), 0.3f, 0f, -0.4f,
            suspended = false, grounded = true, dtSeconds = 1f / 60f,
        )
        assertEquals(1.3f, grounded.x, 0f)
        assertEquals(FLOOR_Y, grounded.y, 0f)
        assertEquals(1.6f, grounded.z, 0f)
        // 实际位移 = 修正后−from：float 加减回吃 1ulp，容差 1e-6
        assertEquals(0.3f, grounded.actualDx, 1e-6f)
        assertEquals(-0.4f, grounded.actualDz, 1e-6f)
        assertFalse(grounded.blocked)
        assertNull(grounded.colliderId)
        assertFalse(grounded.cliff)
        // 写入点②（提取回灌）：只动 x/z，y 原样
        val extraction = filter.filterRootMotion(
            rootMat(1f, FLOOR_Y, 2f), 0.2f, 0f, 0.1f,
            suspended = false, grounded = false,
        )
        assertEquals(1.2f, extraction.x, 0f)
        assertEquals(FLOOR_Y, extraction.y, 0f)
        assertEquals(2.1f, extraction.z, 0f)
        assertFalse(extraction.blocked)
    }

    @Test
    fun `attached world corrects the motion and feeds the blocked ledger at write point 1`() {
        // 写入点①全帧语义经组件保真：法向推离到面外一臂 + 切向保留（墙滑），
        // blocked 归因与「实际=修正后−from」账本（§4.3 步骤 3 的输入）一致
        val filter = wallEastFilter()
        val f = filter.filterRootMotion(
            rootMat(0f, 0f, 0f), 0.3f, 0f, 0.1f,
            suspended = false, grounded = true, dtSeconds = 1f / 60f,
        )
        assertEquals(0.4f - R, f.x, 1e-4f)
        assertEquals(0.1f, f.z, 1e-5f)
        assertEquals(0f, f.y, 1e-4f) // fresh 吸附基座首帧贴目标=floorY，dy=0
        assertTrue(f.blocked)
        assertEquals("wall_east", f.colliderId)
        assertEquals(0.4f - R, f.actualDx, 1e-4f)
        assertEquals(0.1f, f.actualDz, 1e-5f)
        assertFalse(f.cliff)
    }

    @Test
    fun `attached world lifts the feet onto a step at write point 1`() {
        // 登阶吸附（§4.3 3a）经组件保真：STEP 顶面在抬升域内不阻挡水平，
        // 修正后 XZ 采样地面场抬 feetY——fresh 基座首帧贴目标，dy=级差
        val filter = SceneCollisionFilter()
        filter.world.attach(
            listOf(collider("step", 3f, -2f, 0.5f, 0.28f, h = 0.16f, kind = ColliderKind.STEP)),
            FLOOR_Y,
        )
        val f = filter.filterRootMotion(
            rootMat(3f, FLOOR_Y, -2.9f), 0f, 0f, 1f,
            suspended = false, grounded = true, dtSeconds = 1f / 60f,
        )
        assertEquals(3f, f.x, 1e-5f)
        assertEquals(-1.9f, f.z, 1e-5f)
        assertEquals(FLOOR_Y + 0.16f, f.y, 1e-4f)
        assertFalse(f.blocked)
        assertNull(f.colliderId)
    }

    @Test
    fun `write point 2 corrects x and z but never touches y even over a liftable step`() {
        // ②只动 x/z 契约：提取步进跨上台阶的帧 y 原样（落点由下一帧①采样
        // 补齐，一帧滞后被吸附平滑吸收）；遇墙照样推离（坑 3：只滤①提取照样穿模）
        val stepFilter = SceneCollisionFilter()
        stepFilter.world.attach(
            listOf(collider("step", 3f, -2f, 0.5f, 0.28f, h = 0.16f, kind = ColliderKind.STEP)),
            FLOOR_Y,
        )
        val overStep = stepFilter.filterRootMotion(
            rootMat(3f, FLOOR_Y, -2.9f), 0f, 0f, 1f,
            suspended = false, grounded = false,
        )
        assertEquals(3f, overStep.x, 1e-5f)
        assertEquals(-1.9f, overStep.z, 1e-5f)
        assertEquals("y must stay untouched at write point 2", FLOOR_Y, overStep.y, 0f)
        assertFalse(overStep.blocked)
        val wallFilter = wallEastFilter()
        val intoWall = wallFilter.filterRootMotion(
            rootMat(0f, 0.7f, 0f), 0.3f, 0f, 0f,
            suspended = false, grounded = false,
        )
        assertEquals(0.4f - R, intoWall.x, 1e-4f)
        assertEquals("y must stay untouched at write point 2", 0.7f, intoWall.y, 0f)
        assertTrue(intoWall.blocked)
    }

    @Test
    fun `suspended exemption passes the motion through even with colliders attached`() {
        // 坑 4 豁免态：合法瞬移（定姿/hips 拖拽）不 resolve——躺平在床上的人
        // 不被推下床；账本按「实际=指令」记，blocked 窗口天然清零
        val filter = wallEastFilter()
        val grounded = filter.filterRootMotion(
            rootMat(0f, 0f, 0f), 0.3f, 0.05f, 0.1f,
            suspended = true, grounded = true, dtSeconds = 1f / 60f,
        )
        assertEquals(0.3f, grounded.x, 0f)
        assertEquals(0.05f, grounded.y, 0f)
        assertEquals(0.1f, grounded.z, 0f)
        assertEquals(0.3f, grounded.actualDx, 0f)
        assertEquals(0.1f, grounded.actualDz, 0f)
        assertFalse(grounded.blocked)
        assertNull(grounded.colliderId)
        val extraction = filter.filterRootMotion(
            rootMat(0f, 0f, 0f), 0.3f, 0f, 0.1f,
            suspended = true, grounded = false,
        )
        assertEquals(0.3f, extraction.x, 0f)
        assertEquals(0.1f, extraction.z, 0f)
        assertFalse(extraction.blocked)
    }

    @Test
    fun `filter reads only the translation column - root rotation never skews the resolve`() {
        // 矩阵快照语义（坑 11）：组件只读平移列，VRM0 的 Y-180 烘焙翻转活在
        // 旋转列里不进数学——带 90° Y 旋转列的 root 与单位 root 同结果
        val rotated = rootMat(0f, 0f, 0f)
        // 列主序 Ry(90°)：x̂→(0,0,−1) 进列 0，ẑ→(1,0,0) 进列 2
        rotated[0] = 0f; rotated[2] = -1f
        rotated[8] = 1f; rotated[10] = 0f
        val fromRotated = wallEastFilter().filterRootMotion(
            rotated, 0.3f, 0f, 0.1f,
            suspended = false, grounded = true, dtSeconds = 1f / 60f,
        )
        val fromIdentity = wallEastFilter().filterRootMotion(
            rootMat(0f, 0f, 0f), 0.3f, 0f, 0.1f,
            suspended = false, grounded = true, dtSeconds = 1f / 60f,
        )
        assertEquals(fromIdentity.x, fromRotated.x, 0f)
        assertEquals(fromIdentity.y, fromRotated.y, 0f)
        assertEquals(fromIdentity.z, fromRotated.z, 0f)
        assertEquals(fromIdentity.colliderId, fromRotated.colliderId)
    }

    // ── P1.5 圆-圆分离（§4.3 步骤 1 尾）：其他 avatar 动态圆，推开至半径和 ──
    // 多人 AvatarRuntime 逐帧上报自身位置进共享 SceneAvatarCircles，resolve 时
    // 与棱柱同轮竞争取最深者；归因 id 带 avatar: 前缀（blocked 链走同一出口，
    // 「被别人挡住」与「被家具挡住」分流）。

    private fun circleWorld(peerId: String, px: Float, pz: Float): SceneCollisionWorld {
        val world = SceneCollisionWorld()
        world.avatarCircles = SceneAvatarCircles().apply { report(peerId, px, pz, R) }
        return world
    }

    @Test
    fun `circle separation pushes out to the radius sum along the center line`() {
        // B 在 (0.6,0)：A 提议位 (0.25,0) 距离 0.35 < 半径和 0.4 → 沿连线 −x 推
        // 出，深度 0.05，落点 0.2 = 0.6 − 半径和（推开至半径和的字面语义）
        val r = circleWorld("B", 0.6f, 0f).resolveGrounded(
            0.25f, 0f, 0f, 0f, 0f, 1.5f, 1f / 60f, selfId = "A",
        )
        assertEquals(0.6f - 2f * R, r.x, 1e-4f)
        assertEquals(0f, r.z, 1e-4f)
        assertTrue(r.blocked)
        assertEquals("avatar:B", r.colliderId)
        // −z 侧对称：法线随连线方向翻转
        val rz = circleWorld("B", 0f, 0.6f).resolveGrounded(
            0f, 0.25f, 0f, 0f, 0f, 1.5f, 1f / 60f, selfId = "A",
        )
        assertEquals(0f, rz.x, 1e-4f)
        assertEquals(0.6f - 2f * R, rz.z, 1e-4f)
        // 纯数学函数同值（对拍同源）
        val direct = SceneCollisionMath.circleCirclePenetrationXz(
            0.25f, 0f, R, AvatarCircle("B", 0.6f, 0f, R),
        )!!
        assertEquals(-1f, direct.normalX, 1e-5f)
        assertEquals(0f, direct.normalZ, 1e-5f)
        assertEquals(0.05f, direct.depthM, 1e-4f)
    }

    @Test
    fun `touching exactly at the radius sum does not separate`() {
        // 严格不等号同圆-OBB：0.4 距离 = 半径和 → 无穿透无 blocked——对走双方
        // 各自解算到半径和的定点点住（不抖不漏的根）
        val r = circleWorld("B", 0.4f, 0f).resolveGrounded(
            0f, 0f, 0f, 0f, 0f, 1.5f, 1f / 60f, selfId = "A",
        )
        assertEquals(0f, r.x, 0f)
        assertTrue(!r.blocked)
        assertNull(r.colliderId)
    }

    @Test
    fun `own circle never pushes itself and removal stops the push`() {
        // 注册表含全体演员：selfId 命中自己的圆必须跳过（否则距离 0 无限自推）
        val registry = SceneAvatarCircles()
        registry.report("A", 0.5f, 0f, R)
        val world = SceneCollisionWorld().apply { avatarCircles = registry }
        val own = world.resolveGrounded(
            0f, 0f, 0.1f, 0f, 0f, 1.5f, 1f / 60f, selfId = "A",
        )
        assertEquals(0.1f, own.x, 0f)
        assertFalse(own.blocked)
        // 摘除纪律（坑 41 同族）：离场演员的圆 remove 后不再推人
        registry.report("B", 0.45f, 0f, R)
        val pushed = world.resolveGrounded(
            0f, 0f, 0.1f, 0f, 0f, 1.5f, 1f / 60f, selfId = "A",
        )
        assertTrue(pushed.blocked)
        assertEquals("avatar:B", pushed.colliderId)
        registry.remove("B")
        val afterRemove = world.resolveGrounded(
            0f, 0f, 0.1f, 0f, 0f, 1.5f, 1f / 60f, selfId = "A",
        )
        assertEquals(0.1f, afterRemove.x, 0f)
        assertFalse(afterRemove.blocked)
    }

    @Test
    fun `head-on walkers converge to the radius sum without crossing`() {
        // 对穿静止对（§4.3 步骤 1 尾的收敛不变式）：两人互朝对方走，逐帧各自
        // resolve（Stage 帧泵同序：先写者读对方上一帧圆、后写者读刚结算的圆）
        // → 位移收敛、恒不对穿、停驻距离 = 半径和。blocked 归因带 avatar: 前缀
        // ——分离停滞走 blocked 归因链的字面依据。
        val registry = SceneAvatarCircles()
        val world = SceneCollisionWorld().apply { avatarCircles = registry }
        val dt = 1f / 60f
        val step = 0.02f
        var ax = 0f
        var bx = 2f
        var lastA: com.neethu.corelib.internal.GroundedResolve? = null
        repeat(600) {
            val ra = world.resolveGrounded(ax, 0f, step, 0f, 0f, 1.5f, dt, selfId = "A")
            ax = ra.x
            registry.report("A", ax, 0f, R)
            val rb = world.resolveGrounded(bx, 0f, -step, 0f, 0f, 1.5f, dt, selfId = "B")
            bx = rb.x
            registry.report("B", bx, 0f, R)
            lastA = ra
        }
        // 恒不对穿（分离深度沿连线只退不进）+ 停驻在半径和上
        assertTrue("walkers must never cross", ax < bx)
        assertEquals(2f * R, bx - ax, 1e-3f)
        // 位移收敛：继续互走 120 帧，位置不再动（每帧提议被推回原地）
        val axSnapshot = ax
        val bxSnapshot = bx
        repeat(120) {
            ax = world.resolveGrounded(ax, 0f, step, 0f, 0f, 1.5f, dt, selfId = "A").x
            registry.report("A", ax, 0f, R)
            bx = world.resolveGrounded(bx, 0f, -step, 0f, 0f, 1.5f, dt, selfId = "B").x
            registry.report("B", bx, 0f, R)
        }
        assertEquals(axSnapshot, ax, 1e-4f)
        assertEquals(bxSnapshot, bx, 1e-4f)
        // 收敛段每帧都发生推离且归因到对方（分离停滞 = blocked 归因的输入）
        assertTrue(lastA!!.blocked)
        assertEquals("avatar:B", lastA!!.colliderId)
    }

    @Test
    fun `prism and circle pushes compete by depth and attribute distinctly`() {
        // 圆与棱柱同轮竞争取最深者：墙推离深度 0.1、圆推离深度 0.2 → 圆赢，
        // 归因 avatar: 前缀（与 sidecar collider id 分流——「被别人挡住」）
        val world = SceneCollisionWorld()
        world.attach(listOf(collider("wall_east", 0.5f, 0f, 0.1f, 1f)), 0f)
        world.avatarCircles = SceneAvatarCircles().apply { report("B", 0.5f, 0f, R) }
        val r = world.resolveGrounded(
            0f, 0f, 0.3f, 0f, 0f, 1.5f, 1f / 60f, selfId = "A",
        )
        assertEquals(0.5f - 2f * R, r.x, 1e-4f)
        assertTrue(r.blocked)
        assertEquals("avatar:B", r.colliderId)
        // 圆出局（距离远）时墙赢，归因回 sidecar id——同一 resolve 两态对拍
        val wallOnly = SceneCollisionWorld()
        wallOnly.attach(listOf(collider("wall_east", 0.5f, 0f, 0.1f, 1f)), 0f)
        wallOnly.avatarCircles = SceneAvatarCircles().apply { report("B", 5f, 0f, R) }
        val rw = wallOnly.resolveGrounded(
            0f, 0f, 0.3f, 0f, 0f, 1.5f, 1f / 60f, selfId = "A",
        )
        assertEquals(0.4f - R, rw.x, 1e-4f)
        assertEquals("wall_east", rw.colliderId)
    }

    @Test
    fun `separation works without a sidecar and stays inert when disabled`() {
        // 纯多人（无 sidecar）：地面场惰性（dy 恒 0，floorY 缺省 0 不可信的纪律
        // 不变）、无悬崖，圆-圆分离照常——P0 行为逐字节保持的空世界语义只在
        // 「无棱柱且无圆」时成立
        val world = SceneCollisionWorld()
        world.avatarCircles = SceneAvatarCircles().apply { report("B", 0.3f, 0f, R) }
        val r = world.resolveGrounded(
            0f, 0f, 0.1f, 0.05f, 0f, 1.5f, 1f / 60f, selfId = "A",
        )
        assertTrue(r.blocked)
        assertEquals("avatar:B", r.colliderId)
        assertEquals(0f, r.dy, 0f)
        assertFalse(r.cliff)
        // 推开后与对方圆心距离 ≥ 半径和（推离字面语义）
        val dx = r.x - 0.3f
        val dz = r.z - 0f
        assertTrue(kotlin.math.sqrt(dx * dx + dz * dz) >= 2f * R - 1e-4f)
        // 开关关闭 = 恒等（圆分离一并失效，ai_cmd colliders 开关语义不变）
        world.enabled = false
        val r2 = world.resolveGrounded(
            0f, 0f, 0.1f, 0.05f, 0f, 1.5f, 1f / 60f, selfId = "A",
        )
        assertEquals(0.1f, r2.x, 0f)
        assertEquals(0.05f, r2.z, 0f)
        assertFalse(r2.blocked)
    }

    @Test
    fun `write point 2 separates x and z against peer circles too`() {
        // 写入点②（提取回灌）同样过圆-圆（坑 3：只滤①提取照样穿人）；
        // HorizontalResolve 无 y 字段即「只动 x/z」契约的形态表达
        val r = circleWorld("B", 0.5f, 0f).resolveHorizontal(
            0f, 0f, 0.3f, 0f, 0f, 1.5f, selfId = "A",
        )
        assertEquals(0.5f - 2f * R, r.x, 1e-4f)
        assertEquals(0f, r.z, 1e-4f)
        assertTrue(r.blocked)
        assertEquals("avatar:B", r.colliderId)
    }

    @Test
    fun `filter passes selfId through so the body never self-separates`() {
        // 组件级对拍（坑 12 共用过滤组件的多人参数）：selfId 透传到 world——
        // 注册表只有自己时走直通，有别人时正常分离
        val filter = SceneCollisionFilter()
        val registry = SceneAvatarCircles()
        registry.report("A", 0.5f, 0f, R)
        filter.world.avatarCircles = registry
        val selfOnly = filter.filterRootMotion(
            rootMat(0f, 0f, 0f), 0.1f, 0f, 0f,
            suspended = false, grounded = true, dtSeconds = 1f / 60f, selfId = "A",
        )
        assertEquals(0.1f, selfOnly.x, 0f)
        assertFalse(selfOnly.blocked)
        registry.report("B", 0.45f, 0f, R)
        val withPeer = filter.filterRootMotion(
            rootMat(0f, 0f, 0f), 0.1f, 0f, 0f,
            suspended = false, grounded = true, dtSeconds = 1f / 60f, selfId = "A",
        )
        assertTrue(withPeer.blocked)
        assertEquals("avatar:B", withPeer.colliderId)
    }
}
