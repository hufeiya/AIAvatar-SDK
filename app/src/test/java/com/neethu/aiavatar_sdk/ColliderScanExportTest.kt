package com.neethu.aiavatar_sdk

import com.neethu.corelib.SceneColliderCandidate
import com.neethu.corelib.SceneColliderKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * colliders_scan 导出 JSON 的纯构造（T4，docs/collision-feasibility.md §4.2
 * 路线 B）+ dream_bedroom 全套标定文件的解析锁（§4.2 P0 交付物）：
 * 标定数据被手改坏（floorY 缺失/条目字段漂移）在这里第一时间红。
 */
class ColliderScanExportTest {

    @Test
    fun `export json carries candidates scene and floorY hint`() {
        val json = buildColliderCandidatesJson(
            scene = "dream_bedroom.glb",
            floorYHint = -0.97f,
            candidates = listOf(
                SceneColliderCandidate(id = "entity_42", x = 3.98f, y = -1f, z = -4.05f, hx = 0.23f, hz = 3.55f, h = 3.4f, sourceEntity = 42),
                SceneColliderCandidate(id = "entity_43", x = -2.35f, y = -1f, z = -5.09f, hx = 1.2f, hz = 1.34f, h = 1.42f, sourceEntity = 43),
            ),
            scannedAtEpochMs = 1_700_000_000_000L,
        )
        val o = Json.parseToJsonElement(json).jsonObject
        assertEquals("dream_bedroom.glb", o["scene"]!!.jsonPrimitive.content)
        assertEquals(-0.97f, o["floorYHint"]!!.jsonPrimitive.floatOrNull!!, 1e-6f)
        assertEquals(1_700_000_000_000L, o["scannedAtEpochMs"]!!.jsonPrimitive.longOrNull)
        val rows = o["candidates"]!!.jsonArray
        assertEquals(2, rows.size)
        val first = rows[0].jsonObject
        assertEquals("entity_42", first["id"]!!.jsonPrimitive.content)
        assertEquals("furniture", first["kind"]!!.jsonPrimitive.content) // 几何扫描分不出语义,恒默认
        assertEquals(0f, first["yawDeg"]!!.jsonPrimitive.floatOrNull!!, 0f) // AABB 无朝向
        assertEquals(42, first["sourceEntity"]!!.jsonPrimitive.intOrNull)
        assertEquals(0.23f, first["hx"]!!.jsonPrimitive.floatOrNull!!, 1e-6f)
        assertTrue(o["note"]!!.jsonPrimitive.content.contains("entity id")) // 坑 2 人工修名提示随文件走
    }

    @Test
    fun `no floorY hint and no scene omit the keys`() {
        val json = buildColliderCandidatesJson(
            scene = null,
            floorYHint = null,
            candidates = emptyList(),
            scannedAtEpochMs = 1L,
        )
        val o = Json.parseToJsonElement(json).jsonObject
        assertNull(o["floorYHint"])
        assertNull(o["scene"])
        assertEquals(0, o["candidates"]!!.jsonArray.size)
    }

    @Test
    fun `dream_bedroom calibration parses with floorY and full furniture set`() {
        // 标定走 §4.2 路线 B 的落地物（本机无 blender:候选由 GLB 离线解析人工修成
        // §4.1 格式);本测试锁它不被后续手改弄坏——相对 app 模块目录读真资产
        val file = File("src/main/assets/scene/dream_bedroom.colliders.json")
        assertTrue("标定文件应在 app 资产目录: ${file.absolutePath}", file.isFile)
        val spec = parseSceneColliders(file.readText())!!
        assertEquals(-0.97f, spec.floorY, 1e-6f) // 坑 6:显式标定,禁从 offsetY 推算
        assertEquals(0.25f, spec.stepHeightM, 1e-6f)
        val byId = spec.colliders.associateBy { it.id }
        // 外墙四面 + 床/书桌全套(kind 只影响调试可视化,算法不区分 §4.1)
        for (wall in listOf("wall_north", "wall_south", "wall_east", "wall_west")) {
            assertEquals(SceneColliderKind.WALL, byId[wall]!!.kind)
        }
        for (furniture in listOf("bed", "desk", "nightstand", "bookcase", "media_console", "side_table", "chair_desk", "chair_reading")) {
            assertEquals("furniture 条目 $furniture 缺失", SceneColliderKind.FURNITURE, byId[furniture]!!.kind)
        }
        assertEquals(15, spec.colliders.size)
        // 地毯不挡(§4.1 豁免):标定里绝不出现 rug 条目
        assertTrue(spec.colliders.none { "rug" in it.id })
        // 带朝向的棱柱只有斜放的阅读椅(yaw 包络验证见 corelib SceneCollisionMathTest)
        assertEquals(-65f, byId["chair_reading"]!!.yawDeg, 1e-4f)
        assertTrue(spec.colliders.filter { it.yawDeg != 0f }.all { it.id == "chair_reading" })
    }
}
