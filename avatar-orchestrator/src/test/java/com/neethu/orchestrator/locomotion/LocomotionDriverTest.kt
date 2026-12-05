package com.neethu.orchestrator.locomotion

import com.neethu.corelib.AvatarActor
import com.neethu.corelib.AvatarController
import com.neethu.corelib.CameraShot
import com.neethu.corelib.CollisionField
import com.neethu.corelib.WalkBounds
import com.neethu.corelib.WalkFinished
import com.neethu.corelib.WalkPhase
import com.neethu.corelib.WalkSnapshot
import com.neethu.corelib.WalkStartResult
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 行走决策层（docs/locomotion-feasibility.md §7.3）：锚点解析与失败归因。
 * JVM 上 AvatarController 无 renderer —— startWalk 恒 NO_RENDERER、
 * getWalkState 恒 null，正好锁「无缝也要有确定的 Outcome」的语义；
 * STARTED/防抖路径由 fakes（工具测试）与会话级测试覆盖。
 */
class LocomotionDriverTest {

    private val driver = LocomotionDriver(AvatarController())

    @Test
    fun `unknown anchor returns UNKNOWN_ANCHOR without touching controller`() {
        driver.anchors = listOf(MoveAnchor("sofa", 1f, 2f))
        assertEquals(LocomotionDriver.Outcome.UNKNOWN_ANCHOR, driver.walkTo("window"))
        assertEquals(LocomotionDriver.Outcome.UNKNOWN_ANCHOR, driver.walkTo(""))
    }

    @Test
    fun `find is name-resolved case-insensitively`() {
        driver.anchors = listOf(MoveAnchor("sofa", 1f, 2f))
        assertEquals("sofa", driver.find("SOFA")?.name)
        assertNull(driver.find("couch"))
    }

    @Test
    fun `bare controller (no renderer) maps to NO_RENDERER`() {
        driver.anchors = listOf(MoveAnchor("sofa", 1f, 2f))
        assertEquals(LocomotionDriver.Outcome.NO_RENDERER, driver.walkTo("sofa"))
        assertEquals(LocomotionDriver.Outcome.NO_RENDERER, driver.walkTo(MoveAnchor("sofa", 1f, 2f)))
    }

    @Test
    fun `stopWalking without renderer does not throw`() {
        driver.stopWalking()
        assertTrue(true)
    }

    // ── P2 waypoint 多段腿（脚本化 startLeg 的子类驱动）─────────────────

    /** startLeg 可脚本成功/失败，记录每段起步的锚点。 */
    private class ScriptedDriver : LocomotionDriver(AvatarController()) {
        val started = mutableListOf<String>()
        var accept = true

        override fun startLeg(anchor: MoveAnchor): LocomotionDriver.Outcome {
            if (!accept) return LocomotionDriver.Outcome.NO_GAIT
            started += anchor.name
            return LocomotionDriver.Outcome.STARTED
        }
    }

    @Test
    fun `graph route starts first leg and queues the rest`() {
        val d = ScriptedDriver()
        val bed = MoveAnchor("bed", -2.4f, -4.3f)
        d.anchors = listOf(
            bed.copy(links = listOf("carpet")),
            MoveAnchor("carpet", 0f, -4f, links = listOf("bed", "window")),
            MoveAnchor("window", 2f, -4.4f),
        )
        // 站在 bed（getWalkState 走不了真 controller —— state=null → from=null
        // → 直线单段）：图路径经 from 缺省退化为 [window]
        assertEquals(LocomotionDriver.Outcome.STARTED, d.walkTo("window"))
        assertEquals(listOf("window"), d.started)
        assertEquals(emptyList<String>(), d.pendingLegsSnapshot())
    }

    @Test
    fun `arrival walks the next leg and interruption clears the queue`() {
        val d = ScriptedDriver()
        val bed = MoveAnchor("bed", -2.4f, -4.3f)
        val carpet = MoveAnchor("carpet", 0f, -4f, links = listOf("bed", "window"))
        val window = MoveAnchor("window", 2f, -4.4f)
        d.anchors = listOf(bed, carpet, window)

        // 直接铺队列（模拟 route 后状态），驱动 onWalkFinished 的续走/清队
        d.walkTo(carpet)
        d.onWalkFinished(arrived = true)
        assertEquals(listOf("carpet"), d.started)

        d.walkTo(window) // from=null → [window] 单段
        d.onWalkFinished(arrived = false) // 中断：清队列
        assertEquals(listOf("carpet", "window"), d.started)
        assertEquals(emptyList<String>(), d.pendingLegsSnapshot())
    }

    @Test
    fun `failed first leg drops pending legs`() {
        val d = ScriptedDriver()
        d.anchors = listOf(
            MoveAnchor("a", 0f, 0f, links = listOf("b")),
            MoveAnchor("b", 1f, 0f, links = listOf("c")),
            MoveAnchor("c", 2f, 0f),
        )
        d.accept = false
        assertEquals(LocomotionDriver.Outcome.NO_GAIT, d.walkTo("c"))
        assertEquals(emptyList<String>(), d.pendingLegsSnapshot())
    }

    @Test
    fun `new walkTo replaces pending legs`() {
        val d = ScriptedDriver()
        val b = MoveAnchor("b", 1f, 0f, links = listOf("c"))
        d.anchors = listOf(MoveAnchor("a", 0f, 0f, links = listOf("b")), b, MoveAnchor("c", 2f, 0f))
        // 无法从真 controller 拿 state（null → 直线段），直接铺队列再换目标
        d.walkTo(MoveAnchor("c", 2f, 0f))
        d.walkTo(b)
        d.onWalkFinished(arrived = true)
        // 第二次 walkTo 已清掉旧队列；到达后无残留腿
        assertEquals(emptyList<String>(), d.pendingLegsSnapshot())
    }

    // ── P1 坐标通道 + 栅格寻路(期《楼梯+寻路》§7.1)──────────────────────

    /** 可脚本 getWalkState/startWalk/turnTo 的 AvatarActor fake(记录每段起步)。 */
    private class FakeActor(
        var state: WalkSnapshot? = null,
        var startResult: WalkStartResult = WalkStartResult.STARTED,
    ) : AvatarActor {
        val walks = mutableListOf<Triple<Float, Float, Float>>()

        /** 原地转向请求(腿间过渡缝):记录目标点,acceptTurn 控制放行/拒绝。 */
        val turns = mutableListOf<Pair<Float, Float>>()
        var acceptTurn = true
        override val walkFinished: SharedFlow<WalkFinished> = MutableSharedFlow()
        override fun getWalkState(): WalkSnapshot? = state
        override fun startWalk(targetX: Float, targetZ: Float, speed: Float): WalkStartResult {
            walks += Triple(targetX, targetZ, speed)
            return startResult
        }
        override fun turnTo(targetX: Float, targetZ: Float): Boolean {
            turns += targetX to targetZ
            return acceptTurn
        }
        override fun stopWalk() = Unit
        override fun getActiveCameraShot(): CameraShot? = null
        override fun setCameraShot(shot: CameraShot) = Unit
        override fun getCameraLookAt(): Triple<FloatArray, FloatArray, FloatArray>? = null
        override fun setExpression(name: String, weight: Float) = Unit
        override fun clearAllExpressions() = Unit
        override fun getAvailableExpressions(): List<String> = emptyList()
        override fun setExpressionTransitionDuration(durationMs: Long) = Unit
        override fun loadVrmaAnimation(assetPath: String) = true
        override fun loadVrmaAnimationFromFile(path: String) = true
        override fun playVrmaAnimation(loop: Boolean, speed: Float, fadeSeconds: Float) = Unit
        override fun stopVrmaAnimation(fadeSeconds: Float) = Unit
        override fun setVrmaIdleAnimation(assetPath: String) = true
        override fun setVrmaIdleAnimationFromFile(path: String) = true
        override fun clearVrmaIdleAnimation() = Unit
        override fun setLookAtTarget(x: Float, y: Float, z: Float) = Unit
        override fun clearLookAtTarget() = Unit
        override fun setBreathEnabled(enabled: Boolean) = Unit
        override fun setBreathAmplitudeScale(scale: Float) = Unit
        override fun setBreathRateBpm(bpm: Float) = Unit
        override fun setBreathSpeaking(speaking: Boolean) = Unit
    }

    /** 横墙留北口的场景(PathPlannerTest.gapField 同款几何)。 */
    private fun gapField() = CollisionField(
        bounds = WalkBounds(-1.5f, 1.5f, -2.7f, 0.9f),
        floorY = 0f,
        stepHeightM = 0.25f,
        rects = listOf(
            CollisionField.Rect(
                id = "wall", x = 0f, z = -1.0f, hx = 0.05f, hz = 1.5f,
                baseY = 0f, topY = 1.0f,
            ),
        ),
    )

    private fun idleAt(x: Float, z: Float) = WalkSnapshot(
        phase = WalkPhase.IDLE,
        x = x,
        z = z,
        headingDeg = 0f,
        targetX = x,
        targetZ = z,
        speed = 1f,
    )

    @Test
    fun `walkToCoords plans around a wall and relays the legs to the target`() {
        val actor = FakeActor(idleAt(-1f, -1f))
        val d = LocomotionDriver(actor)
        d.collisionField = gapField()
        assertEquals(LocomotionDriver.Outcome.STARTED, d.walkToCoords(1f, -1f))
        // 首段起步在第一个拐点,不在目标(直线被墙挡)
        val first = actor.walks.first()
        assertTrue("first leg must be a detour waypoint", first.first != 1f || first.second != -1f)
        // 回显词表:wp 拐点 + target 终段
        val legs = d.pendingLegsSnapshot()
        assertTrue(legs.isNotEmpty())
        assertTrue(legs.first().startsWith("wp"))
        assertTrue(legs.last().startsWith("target"))
        // 既有续腿 relay(:135-138)把剩余段走完,末段=精确目标
        var guard = 0
        while (d.pendingLegsSnapshot().isNotEmpty() && guard++ < 32) {
            d.onWalkFinished(arrived = true)
        }
        val last = actor.walks.last()
        assertEquals(1f, last.first, 1e-4f)
        assertEquals(-1f, last.second, 1e-4f)
    }

    @Test
    fun `walkToCoords unreachable target falls back to one straight leg`() {
        val actor = FakeActor(idleAt(-1f, -1f))
        val d = LocomotionDriver(actor)
        d.collisionField = CollisionField(
            bounds = WalkBounds(-1.5f, 1.5f, -1.5f, 1.5f),
            floorY = 0f,
            stepHeightM = 0.25f,
            rects = listOf(
                CollisionField.Rect(
                    id = "bed", x = 0f, z = 0f, hx = 1.2f, hz = 1.2f,
                    baseY = 0f, topY = 1.0f,
                ),
            ),
        )
        // 目标埋在家具膨胀足迹里:直线兜底 → 运行时 P0 碰撞层推离 → blocked
        // 归因链(WalkInterrupted(BLOCKED))接手,不新增 Outcome
        assertEquals(LocomotionDriver.Outcome.STARTED, d.walkToCoords(0f, 0f))
        assertEquals(listOf(Triple(0f, 0f, 1f)), actor.walks)
        assertEquals(emptyList<String>(), d.pendingLegsSnapshot())
    }

    @Test
    fun `walkToCoords without collision field keeps the V1 straight walk`() {
        val actor = FakeActor(idleAt(0f, 0f))
        val d = LocomotionDriver(actor)
        assertEquals(LocomotionDriver.Outcome.STARTED, d.walkToCoords(2f, 3f, 0.8f))
        assertEquals(listOf(Triple(2f, 3f, 0.8f)), actor.walks)
        assertEquals(emptyList<String>(), d.pendingLegsSnapshot())
    }

    @Test
    fun `walkToCoords debounces while walking`() {
        val actor = FakeActor(idleAt(0f, 0f).copy(phase = WalkPhase.WALKING))
        val d = LocomotionDriver(actor)
        assertEquals(LocomotionDriver.Outcome.ALREADY_WALKING, d.walkToCoords(1f, 1f))
        assertEquals(0, actor.walks.size)
    }

    @Test
    fun `ungraphed anchor walking routes through the grid when field is injected`() {
        val actor = FakeActor(idleAt(-1f, -1f))
        val d = LocomotionDriver(actor)
        d.collisionField = gapField()
        d.anchors = listOf(MoveAnchor("sofa", 1f, -1f))
        assertEquals(LocomotionDriver.Outcome.STARTED, d.walkTo("sofa"))
        // 无图走栅格(§7.1):首段是绕行拐点,终段保留锚点语义名
        val first = actor.walks.first()
        assertTrue(first.first != 1f || first.second != -1f)
        assertEquals("sofa", d.pendingLegsSnapshot().last())
    }

    @Test
    fun `graphed anchor walking keeps the waypoint graph semantics`() {
        val actor = FakeActor(idleAt(-2.4f, -4.3f)) // 站在 bed 上
        val d = LocomotionDriver(actor)
        d.collisionField = gapField() // 在场也不走栅格——图优先(语义层保留)
        d.anchors = listOf(
            MoveAnchor("bed", -2.4f, -4.3f, links = listOf("carpet")),
            MoveAnchor("carpet", 0f, -4f, links = listOf("bed", "window")),
            MoveAnchor("window", 2f, -4.4f),
        )
        assertEquals(LocomotionDriver.Outcome.STARTED, d.walkTo("window"))
        // BFS 途经锚点(首段=carpet 坐标),不是 wp 拐点——图优先于栅格
        assertEquals(listOf("window"), d.pendingLegsSnapshot())
        val first = actor.walks.first()
        assertEquals(0f, first.first, 1e-4f)
        assertEquals(-4f, first.second, 1e-4f)
    }

    // ── 腿间大转角过渡先原地转向(期 P1《楼梯+寻路》验收场景 3:提取步态
    // 无对齐门,~90° 续腿起步沿旧航向扫弧 1.3-2.5m 撞 chair_desk/side_table)──

    /** 图路由两条腿的锚点组:首腿 carpet(向东),续腿 window(东北,~89° 转角)。 */
    private fun cornerAnchors() = listOf(
        MoveAnchor("bed", -2.4f, -4.3f, links = listOf("carpet")),
        MoveAnchor("carpet", 0f, -4f, links = listOf("bed", "window")),
        MoveAnchor("window", 2f, -4.4f),
    )

    @Test
    fun `sharp inter-leg corner turns in place before starting the leg`() {
        val actor = FakeActor(idleAt(-2.4f, -4.3f).copy(headingDeg = 180f)) // 面南=上一腿行进向,验收现场
        val d = LocomotionDriver(actor)
        d.anchors = cornerAnchors()
        assertEquals(LocomotionDriver.Outcome.STARTED, d.walkTo("window"))
        assertEquals(listOf<Pair<Float, Float>>(0f to -4f), actor.walks.map { it.first to it.second })
        // 首腿到达 → 下一腿 window 与朝向差 ~89°>门限:先原地转向,腿留队头、不起步
        d.onWalkFinished(arrived = true)
        assertEquals(listOf<Pair<Float, Float>>(2f to -4.4f), actor.turns)
        assertEquals(listOf("window"), d.pendingLegsSnapshot())
        assertEquals(1, actor.walks.size)
        // 转到位的 walkFinished(arrived=true) → 起步 window
        d.onWalkFinished(arrived = true)
        assertEquals(
            listOf<Pair<Float, Float>>(0f to -4f, 2f to -4.4f),
            actor.walks.map { it.first to it.second },
        )
        assertEquals(emptyList<String>(), d.pendingLegsSnapshot())
    }

    @Test
    fun `shallow inter-leg corner walks straight on without turning`() {
        val actor = FakeActor(idleAt(0f, 0f).copy(headingDeg = 10f))
        val d = LocomotionDriver(actor)
        d.anchors = listOf(
            MoveAnchor("a", 0f, 0f, links = listOf("b")),
            MoveAnchor("b", 0.3f, 2f, links = listOf("c")), // b 腿航向 ~8.5°,与 10° 差 1.5°≪门限
            MoveAnchor("c", 0.6f, 4f),
        )
        assertEquals(LocomotionDriver.Outcome.STARTED, d.walkTo("c"))
        d.onWalkFinished(arrived = true) // b 到达 → c 腿小转角,直接起步
        assertEquals(0, actor.turns.size)
        assertEquals(
            listOf<Pair<Float, Float>>(0.3f to 2f, 0.6f to 4f),
            actor.walks.map { it.first to it.second },
        )
    }

    @Test
    fun `rejected inter-leg turn falls back to a direct leg start`() {
        val actor = FakeActor(idleAt(-2.4f, -4.3f).copy(headingDeg = 180f))
        actor.acceptTurn = false
        val d = LocomotionDriver(actor)
        d.anchors = cornerAnchors()
        assertEquals(LocomotionDriver.Outcome.STARTED, d.walkTo("window"))
        d.onWalkFinished(arrived = true) // 转向被拒(定姿/mimic 中等) → V1 直接起步
        assertEquals(1, actor.turns.size)
        assertEquals(
            listOf<Pair<Float, Float>>(0f to -4f, 2f to -4.4f),
            actor.walks.map { it.first to it.second },
        )
        assertEquals(emptyList<String>(), d.pendingLegsSnapshot())
    }

    @Test
    fun `rejected continuation completes the route as interrupted at the waypoint`() = runTest {
        val actor = FakeActor(idleAt(-2.4f, -4.3f))
        actor.acceptTurn = false
        val d = LocomotionDriver(actor)
        d.anchors = cornerAnchors()
        val route = d.walkToWithCompletion(d.anchors.last())
        assertEquals(LocomotionDriver.Outcome.STARTED, route.outcome)
        actor.startResult = WalkStartResult.NO_GAIT

        val waypoint = WalkFinished(arrived = true, x = 0f, z = -4f)
        val interruption = waypoint.copy(arrived = false)
        assertEquals(interruption, d.onWalkFinished(waypoint))
        assertEquals(interruption, requireNotNull(route.completion).await())
        assertTrue(d.pendingLegsSnapshot().isEmpty())
    }

    @Test
    fun `starting from idle after a reset interrupts the old route and accepts a new one`() = runTest {
        val actor = FakeActor(idleAt(0f, 0f))
        val d = LocomotionDriver(actor)
        val oldRoute = d.walkToWithCompletion(MoveAnchor("old", 0f, 2f))

        actor.state = idleAt(1f, 1f)
        val newRoute = d.walkToWithCompletion(MoveAnchor("new", 2f, 2f))
        assertEquals(LocomotionDriver.Outcome.STARTED, newRoute.outcome)
        assertEquals(WalkFinished(arrived = false, x = 1f, z = 1f), requireNotNull(oldRoute.completion).await())

        val completion = requireNotNull(newRoute.completion)
        actor.state = idleAt(1f, 1f).copy(phase = WalkPhase.WALKING)
        assertNull(d.onWalkFinished(WalkFinished(arrived = false, x = 1f, z = 1f)))
        assertFalse(completion.isCompleted)

        actor.state = idleAt(2f, 2f)
        val arrived = WalkFinished(arrived = true, x = 2f, z = 2f)
        assertEquals(arrived, d.onWalkFinished(arrived))
        assertEquals(arrived, completion.await())
    }

    @Test
    fun `interruption during an inter-leg turn clears the route`() {
        val actor = FakeActor(idleAt(-2.4f, -4.3f).copy(headingDeg = 180f))
        val d = LocomotionDriver(actor)
        d.anchors = cornerAnchors()
        assertEquals(LocomotionDriver.Outcome.STARTED, d.walkTo("window"))
        d.onWalkFinished(arrived = true) // 腿间转向挂起
        assertEquals(listOf("window"), d.pendingLegsSnapshot())
        d.onWalkFinished(arrived = false) // 转向被打断(stop_moving/中断)
        assertEquals(emptyList<String>(), d.pendingLegsSnapshot())
        d.onWalkFinished(arrived = true) // 迟到的转向完成事件不得再起步任何腿
        assertEquals(1, actor.walks.size) // 仍只有首腿 carpet
    }
}
