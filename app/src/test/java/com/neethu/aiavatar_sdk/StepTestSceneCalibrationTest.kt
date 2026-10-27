package com.neethu.aiavatar_sdk

import com.neethu.corelib.CollisionField
import com.neethu.corelib.SceneColliderKind
import com.neethu.corelib.WalkBounds
import com.neethu.orchestrator.locomotion.NavigationGrid
import com.neethu.orchestrator.locomotion.PathPlanner
import com.neethu.orchestrator.locomotion.parseMoveAnchors
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * step_test 场景(期 P1《楼梯+寻路》T3)全套标定锁:真资产读 `src/main/assets/`
 * (ColliderScanExportTest 的 dream_bedroom 标定锁同款模式)。标定数据被手改坏
 * (floorY 漂移/台阶顶面错位/锚点落墙内/步进深度不齐)在这里第一时间红。
 *
 * 场景由 tools/scene/build_step_test.py 纯 python 生成(本机无 blender),
 * `--validate` 在生成侧做盒体↔colliders 对拍;本测试是它的 JVM 侧镜像锁——
 * 两侧任一改了数据不一致即红。楼梯语义(docs/collision-feasibility.md §8):
 * 楼梯 = 3 个 kind:step 棱柱逐级排开(零新碰撞数学零新动画 §8.1),顶层平台
 * + 底层由 wall 围栏表达(§8.3),平台前缘台阶宽度外 0.48m 落差 = snapDown
 * 0.35 悬崖测试面(真机调参用)。
 */
class StepTestSceneCalibrationTest {

    private fun asset(name: String): File {
        val f = File("src/main/assets/scene/$name")
        assertTrue("标定文件应在 app 资产目录: ${f.absolutePath}", f.isFile)
        return f
    }

    private fun spec() = parseSceneColliders(asset("step_test.colliders.json").readText())!!
    private fun meta() = parseSceneMeta(asset("step_test.meta.json").readText())!!
    private fun anchors() = parseMoveAnchors(asset("step_test.anchors.json").readText())

    /** GLB JSON chunk 的 nodes 名单(手解容器:12B header + 8B JSON chunk 头)。 */
    private fun glbNodeNames(): List<String> {
        val bytes = asset("step_test.glb").readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("GLB magic", 0x46546C67, buf.int)
        assertEquals("GLB version", 2, buf.int)
        @Suppress("UNUSED_VARIABLE") val total = buf.int // 文件总长
        val jsonLen = buf.int
        assertEquals("JSON chunk 类型", 0x4E4F534A, buf.int)
        val json = String(bytes, 20, jsonLen, Charsets.UTF_8)
        return Json.parseToJsonElement(json).jsonObject["nodes"]!!.jsonArray
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }
    }

    /** §4.3 地面高度场(无 feetY 带的站立层:足迹含点的最高顶面,否则 floorY)。 */
    private fun standingLevel(x: Float, z: Float): Float {
        var best = spec().floorY
        for (c in spec().colliders) {
            val top = c.y + c.h
            if (abs(x - c.x) <= c.hx && abs(z - c.z) <= c.hz && top > best) best = top
        }
        return best
    }

    // ── meta/placement ──────────────────────────────────────────────────

    @Test
    fun `meta placement is identity with calibrated bounds and spawn`() {
        val p = meta()
        assertEquals(0f, p.offsetX, 1e-6f) // GLB 顶点即世界坐标,placement 恒等
        assertEquals(0f, p.offsetY, 1e-6f)
        assertEquals(0f, p.offsetZ, 1e-6f)
        assertEquals(0f, p.yawDeg, 1e-6f)
        val b = p.bounds!!
        assertEquals(-3f, b.minX, 1e-4f)
        assertEquals(3f, b.maxX, 1e-4f)
        assertEquals(-4f, b.minZ, 1e-4f)
        assertEquals(2.5f, b.maxZ, 1e-4f)
        val s = parseSceneSpawn(asset("step_test.meta.json").readText())!!
        assertEquals(0f, s.x, 1e-4f) // 台阶走廊正中(x=0),正对登顶直线
        assertEquals(0f, s.y, 1e-6f) // 踩地:spawn.y == floorY(坑 6 显式标定)
        assertEquals(spec().floorY, s.y, 1e-6f)
        assertEquals(-2.2f, s.z, 1e-4f)
    }

    // ── colliders:楼梯 = 3×kind:step 逐级棱柱(§8.1)+ 围栏(§8.3)─────────

    @Test
    fun `colliders calibrate floorY explicit and three step prisms rising 0_16 each`() {
        val s = spec()
        assertEquals(0f, s.floorY, 1e-6f) // 坑 6:显式标定,禁从 offsetY 推算
        assertEquals(0.25f, s.stepHeightM, 1e-6f)
        val steps = s.colliders.filter { it.kind == SceneColliderKind.STEP }
        assertEquals("楼梯作者端表达 = 3 个 step 棱柱(§8.1)", listOf("STEP_1", "STEP_2", "STEP_3"), steps.map { it.id })
        steps.forEachIndexed { i, c ->
            assertEquals("STEP_${i + 1} 顶面 = i×0.16", (i + 1) * 0.16f, c.y + c.h, 1e-4f)
            assertEquals("单级进深 0.3", 0.3f, c.hz * 2, 1e-4f)
            if (i > 0) {
                // 棱柱是从地板起的整盒,登阶域看逐级 rise(顶面差)而非盒高
                assertTrue("逐级 rise ≤ stepHeight(登阶域内)",
                    (c.y + c.h) - (steps[i - 1].y + steps[i - 1].h) <= s.stepHeightM + 1e-6f)
            }
        }
        // 逐级排开:前沿 -0.9/-0.6/-0.3,上沿与平台前沿齐平(地面场 0.48 连续)
        steps.forEachIndexed { i, c -> assertEquals(-(3 - i) * 0.3f, c.z - c.hz, 1e-4f) }
        val platform = s.colliders.first { it.id == "PLATFORM" }
        assertEquals(0f, steps[2].z + steps[2].hz, 1e-4f)
        assertEquals(0f, platform.z - platform.hz, 1e-4f)
    }

    @Test
    fun `platform exceeds climb band and fences guard the top level`() {
        val s = spec()
        val platform = s.colliders.first { it.id == "PLATFORM" }
        assertEquals(SceneColliderKind.FURNITURE, platform.kind)
        // 床同款语义:顶面超登阶域 → walk 通道不能从底层直接走上平台(§4.3 要点)
        assertTrue(
            "平台顶 0.48 必须 > floorY+stepHeight(直接走越不过,只能走台阶)",
            platform.y + platform.h > s.floorY + s.stepHeightM,
        )
        // snapDown 悬崖测试面:台缘落差 0.48 > 0.35(值 = SceneCollisionMath.SNAP_DOWN_M,
        // corelib internal 故以字面锁——调该常量时本场景设计需同步复审)
        assertEquals(0.48f, platform.y + platform.h - s.floorY, 1e-4f)
        assertTrue(platform.y + platform.h - s.floorY > 0.35f)
        // 顶层围栏(§8.3):台沿两道 wall 护栏立在平台面上,背面与 bounds 北缘齐平
        for (fence in listOf("FENCE_EAST", "FENCE_WEST")) {
            val f = s.colliders.first { it.id == fence }
            assertEquals(SceneColliderKind.WALL, f.kind)
            assertEquals("护栏立在平台面(0.48)上", platform.y + platform.h, f.y, 1e-4f)
        }
        // 底层围栏:三面实墙,南墙内脸 == bounds minZ,东西墙内脸 == bounds ±maxX
        val b = meta().bounds!!
        val south = s.colliders.first { it.id == "WALL_SOUTH" }
        assertEquals(b.minZ, south.z + south.hz, 1e-4f)
        val east = s.colliders.first { it.id == "WALL_EAST" }
        assertEquals(b.maxX, east.x - east.hx, 1e-4f)
        val west = s.colliders.first { it.id == "WALL_WEST" }
        assertEquals(b.minX, west.x + west.hx, 1e-4f)
    }

    @Test
    fun `collider ids all map to glb node names`() {
        val nodes = glbNodeNames()
        assertEquals("GLB 节点名即 collider id(对拍基准)", 10, nodes.size)
        assertTrue(nodes.containsAll(listOf("FLOOR", "PLATFORM", "STEP_1", "STEP_2", "STEP_3")))
        for (c in spec().colliders) {
            assertTrue("collider ${c.id} 无对应 GLB 节点", c.id in nodes)
        }
    }

    // ── anchors:只放 stand/spawn 类走位锚点 ────────────────────────────

    @Test
    fun `anchors unique in bounds off walls and standing on designed levels`() {
        val list = anchors()
        assertEquals(8, list.size)
        assertEquals(list.map { it.name }, list.map { it.name }.distinct())
        val b = meta().bounds!!
        val walls = spec().colliders.filter { it.kind == SceneColliderKind.WALL }
        val levels = mapOf(
            "spawn" to 0f, "floor_south" to 0f, "floor_west" to 0f, "floor_east" to 0f,
            "stairs_base" to 0f,
            "stairs_top" to 0.32f,      // 第二级顶(第三级前沿之前,栅格最深可走格走廊)
            "platform_top" to 0.48f,
            "platform_edge" to 0.48f,   // 悬崖角:朝 -Z 走触发 snapDown 悬崖阻挡
        )
        for (a in list) {
            assertTrue("锚点 ${a.name} 出 bounds", a.x >= b.minX && a.x <= b.maxX && a.z >= b.minZ && a.z <= b.maxZ)
            for (w in walls) {
                assertFalse(
                    "锚点 ${a.name} 落在 wall ${w.id} 足迹内",
                    abs(a.x - w.x) <= w.hx && abs(a.z - w.z) <= w.hz,
                )
            }
            assertEquals("锚点 ${a.name} 站立层漂移", levels[a.name]!!, standingLevel(a.x, a.z), 1e-4f)
        }
        for (a in list) {
            for (link in a.links) {
                assertNotNull("锚点 ${a.name} link $link 不可解析", list.find { it.name == link })
            }
        }
    }

    // ── 栅格/寻路语义(真标定烘栅格,映射镜像 collisionFieldSnapshot)────────

    /** 真标定 → 纯数据快照(kind STEP→climbable 的映射镜像 internal
     *  SceneCollisionWorld.collisionFieldSnapshot,改映射处需同步本测试)。 */
    private fun field(): CollisionField {
        val s = spec()
        val b = meta().bounds!!
        return CollisionField(
            bounds = WalkBounds(b.minX, b.maxX, b.minZ, b.maxZ),
            floorY = s.floorY,
            stepHeightM = s.stepHeightM,
            rects = s.colliders.map {
                CollisionField.Rect(
                    id = it.id, x = it.x, z = it.z, hx = it.hx, hz = it.hz, yawDeg = it.yawDeg,
                    baseY = it.y, topY = it.y + it.h, climbable = it.kind == SceneColliderKind.STEP,
                )
            },
        )
    }

    @Test
    fun `grid bakes stair corridor walkable and platform fenced as blockers`() {
        val grid = NavigationGrid(field())
        assertEquals(40, grid.cols) // bounds 6×6.5m ÷ 0.15m 格 → 40×44
        assertEquals(44, grid.rows)
        // 台阶走廊:step 棱柱 climbable 不进阻挡(§7.1 楼梯区放行)
        assertTrue("台阶上应可走(楼梯区放行)", grid.isWalkable(grid.cellAt(0f, -0.75f)!!))
        assertTrue(grid.isWalkable(grid.cellAt(0f, -0.35f)!!))
        // 平台 = furniture 阻挡:栅格不为「登阶越不过的面」广告可达(绕行走台阶走廊)
        assertFalse("平台面上格子应阻挡", grid.isWalkable(grid.cellAt(0f, 0.9f)!!))
        assertFalse("护栏足迹应阻挡", grid.isWalkable(grid.cellAt(1.55f, 1.25f)!!))
        // 膨胀半径(0.22)盖住平台前沿:走廊最深可走格止于 z≈-0.325
        assertFalse("平台前沿膨胀带应阻挡", grid.isWalkable(grid.cellAt(0f, -0.15f)!!))
        // 台阶旁的底层与东侧条带可走(绕行通道)
        assertTrue(grid.isWalkable(grid.cellAt(2.2f, 1.5f)!!))
        assertTrue(grid.isWalkable(grid.cellAt(-2.2f, -1.6f)!!))
    }

    @Test
    fun `planner routes to stair top but not onto platform interior`() {
        val grid = NavigationGrid(field())
        // 台阶顶可达:spawn → stairs_top 锚点(走廊直线)
        val toTop = PathPlanner.plan(grid, 0f, -2.2f, 0f, -0.35f)
        assertNotNull("台阶顶应可达", toTop)
        assertEquals(-0.35f, toTop!!.waypoints.last().z, 1e-4f) // 末点 = 精确目标保真
        // 平台内部 = 阻挡格:plan null → 调用方回落两点直线走运行时
        // (对齐走廊的直线恰好登顶,偏轴直线在台脸 blocked 归因——T3 语义)
        assertNull("平台内部目标格应不可达(plan null)", PathPlanner.plan(grid, 2.2f, -1.6f, 0f, 0.9f))
    }

    @Test
    fun `planner detours around platform where straight line has no los`() {
        val grid = NavigationGrid(field())
        // spawn → 东侧条带深处:直线穿平台脸(无视线),栅格须绕行(S/SE 角)
        assertFalse(
            "直线应穿平台(无视线,绕行才有意义)",
            grid.lineOfSight(0f, -2.2f, 2.2f, 1.5f),
        )
        val detour = PathPlanner.plan(grid, 0f, -2.2f, 2.2f, 1.5f)
        assertNotNull("绕平台路线应存在", detour)
        assertTrue("绕行应产生拐点(非两点直线)", detour!!.waypoints.size > 1)
    }

    @Test
    fun `planner clear line degenerates to exact target and snaps blocked start`() {
        val grid = NavigationGrid(field())
        // 无遮挡:退化为单点折线(末点=精确目标)
        val straight = PathPlanner.plan(grid, 0f, -2.2f, 0f, -1.4f)
        assertNotNull(straight)
        assertEquals(1, straight!!.waypoints.size)
        assertEquals(-1.4f, straight.waypoints[0].z, 1e-4f)
        // 起点在平台上(阻挡格):向外吸附最近可走格再规划
        val offPlatform = PathPlanner.plan(grid, 0f, 0.9f, 0f, -2.2f)
        assertNotNull("被困起点应吸附后可规划", offPlatform)
    }
}
