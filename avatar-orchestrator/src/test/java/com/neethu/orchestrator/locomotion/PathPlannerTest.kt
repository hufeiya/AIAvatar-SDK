package com.neethu.orchestrator.locomotion

import com.neethu.corelib.CollisionField
import com.neethu.corelib.WalkBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 栅格寻路（期 P1《楼梯+寻路》§7.1）：A* 绕行/拉直保真/不可达判定/坑 9 尾
 * 的「bounds 内必可达（barring colliders）」锁。全纯 JVM——输入是纯数据快照
 * （[CollisionField]），不触碰 corelib internal 类型。
 */
class PathPlannerTest {

    private fun field(
        vararg rects: CollisionField.Rect,
        bounds: WalkBounds = WalkBounds(-1.5f, 1.5f, -1.5f, 1.5f),
    ) = CollisionField(
        bounds = bounds,
        floorY = 0f,
        stepHeightM = 0.25f,
        rects = rects.toList(),
    )

    /** 横墙留北口：z ∈ [-2.5, 0.5] 挡（含 0.22 膨胀），北侧 0.4m 缺口可穿。 */
    private fun gapField() = field(
        CollisionField.Rect(
            id = "wall", x = 0f, z = -1.0f, hx = 0.05f, hz = 1.5f,
            baseY = 0f, topY = 1.0f,
        ),
        bounds = WalkBounds(-1.5f, 1.5f, -2.7f, 0.9f),
    )

    // ── 拉直保真 ─────────────────────────────────────────────────────────

    @Test
    fun `unobstructed plan is a single exact-target waypoint`() {
        val grid = NavigationGrid(field())
        val plan = PathPlanner.plan(grid, -1.0f, -1.0f, 1.0f, 1.0f)
        assertNotNull(plan)
        assertEquals(listOf(PathPlanner.Waypoint(1.0f, 1.0f)), plan!!.waypoints)
    }

    @Test
    fun `final waypoint is the exact target and corners snap to cell centers`() {
        val grid = NavigationGrid(gapField())
        val plan = PathPlanner.plan(grid, -1.0f, -1.0f, 1.0f, -1.0f)
        assertNotNull(plan)
        val waypoints = plan!!.waypoints
        // 终点保真:精确目标坐标,不是目标格心
        val last = waypoints.last()
        assertEquals(1.0f, last.x, 1e-5f)
        assertEquals(-1.0f, last.z, 1e-5f)
        // 中间拐点 = 格心(折线落点与栅格判定一致,无亚格漂移)
        for (wp in waypoints.dropLast(1)) {
            val cell = grid.cellAt(wp.x, wp.z)
            assertNotNull(cell)
            assertEquals(grid.centerX(cell!!.col), wp.x, 0f)
            assertEquals(grid.centerZ(cell.row), wp.z, 0f)
        }
        // 每段栅格视线可达(弦拉直的放行判据)
        val pts = listOf(PathPlanner.Waypoint(-1.0f, -1.0f)) + waypoints
        for (i in 0 until pts.size - 1) {
            assertTrue(
                "leg ${i}→${i + 1} must have grid LOS",
                grid.lineOfSight(pts[i].x, pts[i].z, pts[i + 1].x, pts[i + 1].z),
            )
        }
    }

    // ── A* 绕行 ──────────────────────────────────────────────────────────

    @Test
    fun `wall with a gap forces a detour through the gap`() {
        val grid = NavigationGrid(gapField())
        // 直线被墙挡死,规划仍可达
        assertFalse(grid.lineOfSight(-1.0f, -1.0f, 1.0f, -1.0f))
        val plan = PathPlanner.plan(grid, -1.0f, -1.0f, 1.0f, -1.0f)
        assertNotNull(plan)
        val waypoints = plan!!.waypoints
        // 绕行:折线经过北侧缺口(>0.6m),不止一段
        assertTrue(
            "detour must pass the gap, got $waypoints",
            waypoints.any { it.z > 0.6f },
        )
        assertTrue(waypoints.size > 1)
    }

    @Test
    fun `diagonal corner cutting is forbidden`() {
        // 单格柱:斜穿柱角的两格间对角线必须绕,不能切角
        val grid = NavigationGrid(
            field(
                CollisionField.Rect(
                    id = "post", x = 0f, z = 0f, hx = 0.1f, hz = 0.1f,
                    baseY = 0f, topY = 1.0f,
                ),
                bounds = WalkBounds(-0.6f, 0.6f, -0.6f, 0.6f),
            ),
        )
        val plan = PathPlanner.plan(grid, -0.45f, -0.45f, 0.45f, 0.45f)
        assertNotNull(plan)
        val pts = listOf(PathPlanner.Waypoint(-0.45f, -0.45f)) + plan!!.waypoints
        for (i in 0 until pts.size - 1) {
            assertTrue(grid.lineOfSight(pts[i].x, pts[i].z, pts[i + 1].x, pts[i + 1].z))
        }
    }

    // ── 不可达判定 ───────────────────────────────────────────────────────

    @Test
    fun `target inside an inflated footprint is unreachable`() {
        val grid = NavigationGrid(
            field(
                CollisionField.Rect(
                    id = "bed", x = 0f, z = 0f, hx = 1.2f, hz = 1.2f,
                    baseY = 0f, topY = 1.0f,
                ),
            ),
        )
        assertNull(PathPlanner.plan(grid, -1.2f, -1.2f, 0f, 0f))
    }

    @Test
    fun `target outside bounds is unreachable without clamping`() {
        val grid = NavigationGrid(field())
        assertNull(PathPlanner.plan(grid, -1.0f, -1.0f, 2.0f, 0f))
    }

    @Test
    fun `colliders sealing the target region make it unreachable`() {
        val grid = NavigationGrid(
            field(
                CollisionField.Rect("wall_w", -0.6f, -0.45f, 0.05f, 0.65f, baseY = 0f, topY = 1.0f),
                CollisionField.Rect("wall_e", 0.6f, -0.45f, 0.05f, 0.65f, baseY = 0f, topY = 1.0f),
                CollisionField.Rect("wall_s", 0f, -1.1f, 0.7f, 0.05f, baseY = 0f, topY = 1.0f),
                CollisionField.Rect("wall_n", 0f, 0.2f, 0.7f, 0.05f, baseY = 0f, topY = 1.0f),
            ),
        )
        // 目标格可走但区域被连通性切断 → 不可达(直线兜底走 P0 blocked 归因链)
        val targetCell = grid.cellAt(0f, -0.5f)
        assertNotNull(targetCell)
        assertTrue(grid.isWalkable(targetCell!!))
        assertNull(PathPlanner.plan(grid, -1.2f, -1.2f, 0f, -0.5f))
    }

    // ── 坑 9 尾:bounds 内必可达(barring colliders)─────────────────────

    @Test
    fun `every in-bounds target is reachable barring colliders`() {
        // 空场:全域目标点恒可达,终点=精确目标
        val open = NavigationGrid(field())
        var x = -1.4f
        while (x <= 1.4f) {
            var z = -1.4f
            while (z <= 1.4f) {
                val plan = PathPlanner.plan(open, -1.0f, -1.0f, x, z)
                assertNotNull("target ($x, $z) must be reachable", plan)
                assertEquals(x, plan!!.waypoints.last().x, 0f)
                assertEquals(z, plan.waypoints.last().z, 0f)
                z += 0.7f
            }
            x += 0.7f
        }
        // 中岛家具(不切断连通):绕行后仍可达——目标点取岛外四角与边中点
        val island = NavigationGrid(
            field(
                CollisionField.Rect(
                    id = "table", x = 0f, z = 0f, hx = 0.4f, hz = 0.4f,
                    baseY = 0f, topY = 1.0f,
                ),
            ),
        )
        val targets = listOf(
            -1.4f to -1.4f, 1.4f to 1.4f, -1.4f to 1.4f, 1.4f to -1.4f,
            -1.4f to 0f, 1.4f to 0f, 0f to -1.4f, 0f to 1.4f,
        )
        for ((tx, tz) in targets) {
            val plan = PathPlanner.plan(island, -1.0f, -1.0f, tx, tz)
            assertNotNull("target ($tx, $tz) must be reachable", plan)
            assertEquals(tx, plan!!.waypoints.last().x, 1e-5f)
            assertEquals(tz, plan.waypoints.last().z, 1e-5f)
        }
    }

    // ── 起点吸附 ─────────────────────────────────────────────────────────

    @Test
    fun `start stuck inside inflation snaps to nearest walkable cell`() {
        val grid = NavigationGrid(gapField())
        // 起点(0.075, -1.0)落在墙的膨胀带内——吸附后照常规划
        val stuck = grid.cellAt(0.075f, -1.0f)
        assertNotNull(stuck)
        assertFalse(grid.isWalkable(stuck!!))
        val plan = PathPlanner.plan(grid, 0.075f, -1.0f, 1.0f, -1.0f)
        assertNotNull(plan)
        assertEquals(1.0f, plan!!.waypoints.last().x, 1e-5f)
        assertEquals(-1.0f, plan.waypoints.last().z, 1e-5f)
    }

    @Test
    fun `start and target in the same cell degrade to a single straight leg`() {
        val grid = NavigationGrid(field())
        val plan = PathPlanner.plan(grid, 0.01f, 0.01f, 0.02f, 0.02f)
        assertNotNull(plan)
        assertEquals(listOf(PathPlanner.Waypoint(0.02f, 0.02f)), plan!!.waypoints)
    }
}
