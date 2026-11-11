package com.neethu.corelib.internal

import com.neethu.corelib.xr.XrWorldMapping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * STAGE 安全区矩形 → 四面墙/合成地板碰撞体的纯数学锁（docs/xr-openxr-feasibility.md
 * §8 BoundsWallsTest、§3.6）。Pico 实测常为 XR_SPACE_BOUNDS_UNAVAILABLE →
 * bounds=null 是常态路径（只挂地板不挂墙），必须测。
 *
 * 基准映射：k = 2/1.58（s ≈ 0.79，§3.4 等身例），放置点 a=(0.4,0,−0.3)、θ=37°、
 * w₀=(−0.5,0.02,−3.1)——非平凡放置下全部几何经 mapPoint/旋转列独立换算对拍。
 */
class BoundsWallsTest {

    private val k = 2f / 1.58f
    private val s = 1f / k

    /** 非平凡放置的映射（θ=37°）。 */
    private fun mapping(yawDeg: Float = 37f) = XrWorldMapping(
        unitCubeScaleK = k,
        placementMetersX = 0.4f,
        placementMetersZ = -0.3f,
        placementYawRadians = Math.toRadians(yawDeg.toDouble()).toFloat(),
        worldOriginX = -0.5f,
        worldFloorY = 0.02f,
        worldOriginZ = -3.1f,
    )

    private fun assertClose(expected: Float, actual: Float, eps: Float = 1e-3f) {
        if (abs(expected - actual) > eps) throw AssertionError("expected $expected got $actual")
    }

    // ── 墙几何：4 面墙、中心=边中点映射、长轴沿映射后 STAGE 轴向 ────────────

    @Test
    fun `rect produces exactly four walls at mapped edge midpoints`() {
        val m = mapping()
        val walls = BoundsWalls.walls(floatArrayOf(-2f, -3f, 2f, 3f), m)
        assertEquals(4, walls.size)
        val expected = listOf(
            "xr_wall_zmin" to floatArrayOf(0f, -3f),
            "xr_wall_zmax" to floatArrayOf(0f, 3f),
            "xr_wall_xmin" to floatArrayOf(-2f, 0f),
            "xr_wall_xmax" to floatArrayOf(2f, 0f),
        )
        val mapped = FloatArray(3)
        for ((id, stage) in expected) {
            val wall = walls.first { it.id == id }
            m.mapPoint(stage[0], 0f, stage[1], mapped)
            assertClose(mapped[0], wall.x)
            assertClose(mapped[2], wall.z)
            // 底面落在地面高（floorStageY=0 → worldFloorY）
            assertClose(m.worldFloorY, wall.y)
            // 高度按 s 换算（2.6m → 2.6/s 世界单位）
            assertClose(m.metersToWorldUnits(BoundsWalls.WALL_HEIGHT_M), wall.h, 1e-2f)
            // 半厚按 s 换算
            assertClose(
                m.metersToWorldUnits(BoundsWalls.WALL_THICKNESS_M) * 0.5f, wall.hx, 1e-4f,
            )
        }
    }

    @Test
    fun `wall long axis follows mapped STAGE axis (theta=0)`() {
        // θ=0：STAGE X → 世界 X。沿 X 的墙（zmin/zmax）长轴 = 局部 +Z → 世界 (1,0)
        val m = mapping(yawDeg = 0f)
        val walls = BoundsWalls.walls(floatArrayOf(-2f, -3f, 2f, 3f), m)
        val zmin = walls.first { it.id == "xr_wall_zmin" }
        val xmin = walls.first { it.id == "xr_wall_xmin" }
        assertClose(90f, zmin.yawDeg)
        // 长半轴 = 矩形半长 + 半厚（闭角）: (maxX−minX)/2 + 0.05 = 2.05m → ×1/s
        assertClose(
            m.metersToWorldUnits(2f + BoundsWalls.WALL_THICKNESS_M * 0.5f), zmin.hz, 1e-3f,
        )
        assertClose(0f, xmin.yawDeg)
        assertClose(
            m.metersToWorldUnits(3f + BoundsWalls.WALL_THICKNESS_M * 0.5f), xmin.hz, 1e-3f,
        )
    }

    @Test
    fun `wall long axis follows mapped STAGE axis (theta=90, X maps to world Z)`() {
        // θ=90°：STAGE X → 世界 +Z。zmin 墙长轴应转成世界 Z（yaw=0），
        // 且长半轴仍是 STAGE X 跨度换算。
        val m = mapping(yawDeg = 90f)
        val walls = BoundsWalls.walls(floatArrayOf(-2f, -3f, 2f, 3f), m)
        val zmin = walls.first { it.id == "xr_wall_zmin" }
        assertClose(0f, zmin.yawDeg, 1e-3f)
        assertClose(
            m.metersToWorldUnits(2f + BoundsWalls.WALL_THICKNESS_M * 0.5f), zmin.hz, 1e-3f,
        )
        val xmin = walls.first { it.id == "xr_wall_xmin" }
        // STAGE Z → 世界 −X → 长轴世界 (−1,0) → yaw = −90°
        assertClose(-90f, xmin.yawDeg, 1e-3f)
    }

    @Test
    fun `walls use SceneCollider with world kind and wall height covers body band`() {
        val walls = BoundsWalls.walls(floatArrayOf(-2f, -3f, 2f, 3f), mapping())
        for (w in walls) {
            assertEquals(ColliderKind.WALL, w.kind)
            // 身体带（feetY=地面、body 1.5m、step 0.25m）必须被墙竖直区间盖住
            assertTrue(
                SceneCollisionMath.verticalOverlap(w, w.y, 1.5f, 0.25f),
            )
        }
    }

    // ── 无界/非法矩形（Pico 常态路径）─────────────────────────────────────

    @Test
    fun `null bounds yields floor slab only`() {
        val m = mapping()
        val colliders = BoundsWalls.virtualFloorColliders(null, m)
        assertEquals(1, colliders.size)
        assertEquals(BoundsWalls.FLOOR_ID, colliders[0].id)
        assertEquals(ColliderKind.STEP, colliders[0].kind)
        // 顶面 = 地面高（世界单位）
        assertClose(m.worldFloorY, colliders[0].y + colliders[0].h, 1e-4f)
    }

    @Test
    fun `degenerate rect yields floor slab only`() {
        val m = mapping()
        // min ≥ max / 位数不足 / 非有限 都不得出墙（防负半宽棱柱）
        for (bad in listOf(
            floatArrayOf(2f, -3f, -2f, 3f),   // x 倒置
            floatArrayOf(-2f, 3f, 2f, -3f),   // z 倒置
            floatArrayOf(-2f, -3f, 2f),       // 位数不足
            floatArrayOf(Float.NaN, -3f, 2f, 3f),
        )) {
            val colliders = BoundsWalls.virtualFloorColliders(bad, m)
            assertEquals("bounds=$bad", 1, colliders.size)
            assertEquals(BoundsWalls.FLOOR_ID, colliders[0].id)
        }
        assertTrue(BoundsWalls.walls(floatArrayOf(2f, -3f, -2f, 3f), m).isEmpty())
    }

    // ── 地板：可踩顶面 + 足迹覆盖 ─────────────────────────────────────────

    @Test
    fun `floor slab top sits at ground and footprint covers bounds interior`() {
        val m = mapping()
        val bounds = floatArrayOf(-2f, -3f, 2f, 3f)
        val slab = BoundsWalls.floorSlab(bounds, m)
        assertClose(m.worldFloorY, slab.y + slab.h, 1e-4f)
        val prepared = listOf(SceneCollisionMath.prepare(slab))
        // 矩形内多点足迹必含（含边界;含 θ 旋转后的外接余量）
        for (p in listOf(0f to 0f, 1.9f to 2.9f, -1.9f to -2.9f, -2f to 3f)) {
            val world = FloatArray(3)
            m.mapPoint(p.first, 0f, p.second, world)
            val point = "(%.1f, %.1f)".format(p.first, p.second)
            assertTrue(
                point,
                SceneCollisionMath.footprintContains(world[0], world[2], prepared[0]),
            )
        }
    }

    // ── 行为面：地面吸附 + 墙推离（走 SceneCollisionWorld 全帧入口）─────────

    @Test
    fun `virtual floor grounds walking and walls push body back inside bounds`() {
        // 恒等映射（s=1、a=0、θ=0、w₀=0）:世界单位 == STAGE 米,几何直读
        val m = XrWorldMapping(
            unitCubeScaleK = 1f,
            placementMetersX = 0f,
            placementMetersZ = 0f,
            placementYawRadians = 0f,
            worldOriginX = 0f,
            worldFloorY = 0f,
            worldOriginZ = 0f,
        )
        val world = SceneCollisionWorld()
        world.attach(
            BoundsWalls.virtualFloorColliders(floatArrayOf(-2f, -3f, 2f, 3f), m),
            floorY = 0f,
        )
        val feetY = 0f
        // 地面吸附：水平走动 x 按指令推进、dy≈0、无悬崖（feetY 已在地面）
        val g = world.resolveGrounded(0f, 0f, 0.01f, 0.0f, feetY, 1.5f, 0.016f)
        assertClose(0.01f, g.x)
        assertClose(0f, g.dy, 1e-3f)
        assertFalse(g.cliff)
        assertFalse(g.blocked)
        // 地面高度场：矩形内采样 = 地面高（地板顶面）
        assertClose(0f, world.groundHeightAt(1f, 1f, feetY), 1e-5f)
        // 墙推离：从中心朝 +z 墙逐帧推进（6cm/帧 ≤ dt 钳制 × 1.2m/s）,
        // 收敛在墙面（3 + 半厚 0.05）+ 半径 0.2 内,且不被推得太远
        var x = 0f
        var z = 0f
        var blockedEver = false
        for (i in 0 until 200) {
            val r = world.resolveGrounded(x, z, 0f, 0.06f, feetY, 1.5f, 0.016f)
            x = r.x; z = r.z
            blockedEver = blockedEver || r.blocked
            if (r.blocked && abs(r.z - z) < 1e-6f && i > 10) break
        }
        assertTrue("walk into +z wall never blocked", blockedEver)
        assertTrue("body escaped through zmax wall: z=$z", z <= 3.05f + 0.2f + 1e-3f)
        assertTrue("body pushed too far back: z=$z", z >= 2.7f)
        // 反向：−z 墙同样挡住
        var nz = 0f
        for (i in 0 until 200) {
            val r = world.resolveGrounded(0f, nz, 0f, -0.06f, feetY, 1.5f, 0.016f)
            nz = r.z
            if (r.blocked && abs(r.z - nz) < 1e-6f && i > 10) break
        }
        assertTrue("body escaped through zmin wall: z=$nz", nz >= -3.05f - 0.2f - 1e-3f)
    }

    @Test
    fun `virtual floor off restores empty-world identity (guard-off behavior)`() {
        val world = SceneCollisionWorld()
        // 手机路径等价态:未挂 sidecar → resolveGrounded 恒等(坑 4 虚空行走的根因,
        // 也是 NO_SCENE 守卫存在的原因)
        val g = world.resolveGrounded(1f, 2f, 10f, 20f, 5f, 1.5f, 0.016f)
        assertClose(11f, g.x)
        assertClose(22f, g.z)
        assertFalse(g.blocked)
        assertEquals(0f, g.dy)
        // groundHeightAt 无信息 → 原地保持
        assertClose(5f, world.groundHeightAt(1f, 2f, 5f))
        // 挂了再关(虚拟地面关闭路径):清空回恒等
        val m = mapping()
        world.attach(BoundsWalls.virtualFloorColliders(null, m), m.worldFloorY)
        world.attach(emptyList(), floorY = 0f)
        val g2 = world.resolveGrounded(1f, 2f, 1f, 1f, 0f, 1.5f, 0.016f)
        assertClose(2f, g2.x)
        assertClose(3f, g2.z)
        assertFalse(g2.blocked)
    }

    // ── 守卫真值表（startWalk/startStrafe 的 NO_SCENE 收口判定）────────────

    @Test
    fun `walk scene guard truth table`() {
        // 手机常态:场景已载 → 放行;未载且无虚拟地面 → 拒绝
        assertTrue(BoundsWalls.walkSceneGuardPassed(sceneLoaded = true, virtualFloorEnabled = false))
        assertFalse(BoundsWalls.walkSceneGuardPassed(sceneLoaded = false, virtualFloorEnabled = false))
        // C6:虚拟地面开启 → 无场景也放行
        assertTrue(BoundsWalls.walkSceneGuardPassed(sceneLoaded = false, virtualFloorEnabled = true))
        assertTrue(BoundsWalls.walkSceneGuardPassed(sceneLoaded = true, virtualFloorEnabled = true))
    }
}
