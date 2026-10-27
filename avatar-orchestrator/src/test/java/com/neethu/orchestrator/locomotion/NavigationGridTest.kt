package com.neethu.orchestrator.locomotion

import com.neethu.corelib.CollisionField
import com.neethu.corelib.WalkBounds
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 占据栅格（期 P1《楼梯+寻路》§7.1）：栅格生成/半径膨胀/楼梯放行/垂直带/
 * 视线/起点吸附。纯数据快照构造输入（[CollisionField]），全 JVM 零跨模块
 * internal 依赖；阻挡判定语义与 corelib 运行时碰撞同式（圆-OBB/verticalBand）。
 */
class NavigationGridTest {

    private fun field(
        vararg rects: CollisionField.Rect,
        floorY: Float = 0f,
        stepHeight: Float = 0.25f,
        bounds: WalkBounds = WalkBounds(-1.5f, 1.5f, -1.5f, 1.5f),
    ) = CollisionField(
        bounds = bounds,
        floorY = floorY,
        stepHeightM = stepHeight,
        rects = rects.toList(),
    )

    private fun walkableAt(grid: NavigationGrid, x: Float, z: Float): Boolean {
        val cell = grid.cellAt(x, z)
        assertNotNull("($x, $z) expected inside bounds", cell)
        return grid.isWalkable(cell!!)
    }

    // ── 栅格生成 ─────────────────────────────────────────────────────────

    @Test
    fun `grid dimensions cover bounds at 0_15m cells`() {
        // dream_bedroom 标定数（meta bounds 7.3×6.3m）→ §7.1 的 49×42 格
        val dream = NavigationGrid(
            field(bounds = WalkBounds(-3.65f, 3.65f, -7.15f, -0.85f)),
        )
        org.junit.Assert.assertEquals(49, dream.cols)
        org.junit.Assert.assertEquals(42, dream.rows)
        // 3×3m 整除场景 → 20×20
        val plain = NavigationGrid(field())
        org.junit.Assert.assertEquals(20, plain.cols)
        org.junit.Assert.assertEquals(20, plain.rows)
    }

    @Test
    fun `open field is walkable everywhere inside bounds`() {
        val grid = NavigationGrid(field())
        for (x in floatArrayOf(-1.4f, -0.5f, 0f, 0.7f, 1.4f)) {
            for (z in floatArrayOf(-1.4f, -0.5f, 0f, 0.7f, 1.4f)) {
                assertTrue("($x, $z) should be walkable", walkableAt(grid, x, z))
            }
        }
    }

    @Test
    fun `cellAt outside bounds is null and never clamps`() {
        val grid = NavigationGrid(field())
        assertNull(grid.cellAt(-1.6f, 0f))
        assertNull(grid.cellAt(0f, 1.51f))
        assertNotNull(grid.cellAt(1.49f, -1.49f))
    }

    // ── 半径膨胀（0.22m,dream3 标定路径检查半径）────────────────────────

    @Test
    fun `footprint blocks cells within avatar radius of the surface`() {
        val grid = NavigationGrid(
            field(
                CollisionField.Rect(
                    id = "bed", x = 0f, z = 0f, hx = 0.5f, hz = 0.5f,
                    baseY = 0f, topY = 1.0f,
                ),
            ),
        )
        // 格心距足迹面 0.175 < 0.22 → 挡;0.325 > 0.22 → 净空
        assertFalse(walkableAt(grid, 0.675f, 0f))
        assertTrue(walkableAt(grid, 0.825f, 0f))
        assertFalse(walkableAt(grid, 0f, 0f))
    }

    @Test
    fun `inflation radius is the constructor parameter`() {
        val rects = arrayOf(
            CollisionField.Rect(
                id = "wall", x = 0f, z = 0f, hx = 0.05f, hz = 1.5f,
                baseY = 0f, topY = 1.0f,
            ),
        )
        // 0.22m:格心距墙面 0.175 → 挡;0.325 → 过
        val standard = NavigationGrid(field(*rects))
        assertFalse(walkableAt(standard, 0.225f, 0f))
        assertTrue(walkableAt(standard, 0.375f, 0f))
        // 0.05m:同一格心 0.175 > 0.05 → 过——膨胀量随参数收缩
        val tight = NavigationGrid(field(*rects), avatarRadiusM = 0.05f)
        assertTrue(walkableAt(tight, 0.225f, 0f))
    }

    // ── 垂直带 + 楼梯放行(§4.3 / T1 地面高度场)─────────────────────────

    @Test
    fun `top within step reach does not block`() {
        val grid = NavigationGrid(
            field(
                CollisionField.Rect(
                    id = "mat", x = 0f, z = 0f, hx = 0.5f, hz = 0.5f,
                    baseY = 0f, topY = 0.1f, // 顶面在登阶抬升域(≤0.25)内
                ),
            ),
        )
        assertTrue(walkableAt(grid, 0f, 0f))
    }

    @Test
    fun `stair prisms are passable per ground-height reachability`() {
        val stair = CollisionField.Rect(
            id = "stairs", x = 0f, z = 0f, hx = 0.5f, hz = 0.5f,
            baseY = 0f, topY = 0.48f, // 上部台阶顶面超 floorY+stepHeight
            climbable = true, // kind STEP
        )
        // climbable → 栅格放行,登阶由运行时逐帧地面高度场消化
        assertTrue(walkableAt(NavigationGrid(field(stair)), 0f, 0f))
        // 同几何非 STEP(挡路高台)→ 挡
        assertFalse(walkableAt(NavigationGrid(field(stair.copy(climbable = false))), 0f, 0f))
    }

    @Test
    fun `prism fully above the body band does not block`() {
        val grid = NavigationGrid(
            field(
                CollisionField.Rect(
                    id = "hanging_shelf", x = 0f, z = 0f, hx = 0.5f, hz = 0.5f,
                    baseY = 1.6f, topY = 2.0f, // baseY ≥ floorY + bodyHeight(1.5)
                ),
            ),
        )
        assertTrue(walkableAt(grid, 0f, 0f))
    }

    @Test
    fun `rotated footprint blocks along its yaw`() {
        val rect = { yaw: Float ->
            CollisionField.Rect(
                id = "chair", x = 0f, z = 0f, hx = 0.3f, hz = 1.0f, yawDeg = yaw,
                baseY = 0f, topY = 1.0f,
            )
        }
        // yaw=0:点在 hx(0.3) 之外 0.5m → 净空
        assertTrue(walkableAt(NavigationGrid(field(rect(0f))), 0.9f, 0f))
        // yaw=90:足迹换成 hz 向 x——同点落在足迹内 → 挡
        assertFalse(walkableAt(NavigationGrid(field(rect(90f))), 0.9f, 0f))
    }

    // ── 视线(raycast)与起点吸附 ─────────────────────────────────────────

    @Test
    fun `lineOfSight crosses open room and stops at inflated footprint`() {
        val open = NavigationGrid(field())
        assertTrue(open.lineOfSight(-1.2f, -1.2f, 1.2f, 1.2f))
        val walled = NavigationGrid(
            field(
                CollisionField.Rect(
                    id = "wall", x = 0f, z = 0f, hx = 0.05f, hz = 1.5f,
                    baseY = 0f, topY = 1.0f,
                ),
            ),
        )
        assertFalse(walled.lineOfSight(-1.2f, 0f, 1.2f, 0f))
        // 出 bounds 的端点 = 无视线
        assertFalse(walled.lineOfSight(-1.2f, 0f, 1.6f, 0f))
    }

    @Test
    fun `nearestWalkable snaps out of inflation and null when trapped`() {
        val grid = NavigationGrid(
            field(
                CollisionField.Rect(
                    id = "wall", x = 0f, z = 0f, hx = 0.05f, hz = 1.5f,
                    baseY = 0f, topY = 1.0f,
                ),
            ),
        )
        // 贴墙站的格(格心 0.075,距墙面 0.025 < 0.22)向外吸附到可走格
        val stuck = grid.cellAt(0.075f, 0f)!!
        assertFalse(grid.isWalkable(stuck))
        val snapped = grid.nearestWalkable(stuck)
        assertNotNull(snapped)
        assertTrue(grid.isWalkable(snapped!!))
        // 全图被覆盖 → 吸不出来 = 起点被困死
        val sealed = NavigationGrid(
            field(
                CollisionField.Rect(
                    id = "slab", x = 0.15f, z = 0.15f, hx = 0.3f, hz = 0.3f,
                    baseY = 0f, topY = 1.0f,
                ),
                bounds = WalkBounds(0f, 0.3f, 0f, 0.3f),
            ),
        )
        assertNull(sealed.nearestWalkable(NavigationGrid.Cell(0, 0)))
    }
}
