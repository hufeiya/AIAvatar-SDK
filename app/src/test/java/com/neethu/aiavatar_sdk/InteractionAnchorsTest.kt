package com.neethu.aiavatar_sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/**
 * 场景交互点表 + 场景 sidecar 资产名约定（坑 25 教训：assets 路径拼接类
 * 函数的断言必须写全 `scene/xxx` 形态，否则 FileNotFound 被 runCatching 吞
 * 掉、meta 静默失效一整个周期）。
 */
class InteractionAnchorsTest {

    private val sampleJson = """
    {
      "schemaVersion": 1,
      "scene": "dream_bedroom.glb",
      "anchors": [
        {
          "id": "bed_sit", "label": "床沿坐姿接触点", "labelEn": "bed sit",
          "kind": "sit", "x": -1.4, "y": -0.30235, "z": -4.8, "yawDeg": 90,
          "approach": "bed_approach", "hipsLift": 0.09,
          "sitInClip": "animations/06_坐姿/Standing To Sitting Transition.vrma",
          "sitLoopClip": "animations/06_坐姿/Sit With Fidgeting Feet.vrma",
          "standUpClip": "animations/06_坐姿/Standing Up From Seated Position.vrma"
        },
        {
          "id": "window_view", "label": "窗前观景", "labelEn": "window view",
          "kind": "stand", "x": 3.35, "y": -1.0, "z": -5.25, "yawDeg": 90,
          "look": [5.5, 1.2, -5.25]
        },
        {
          "broken": true
        }
      ]
    }
    """.trimIndent()

    @Test
    fun `parses contact and stand anchors with clips`() {
        val anchors = parseInteractionAnchors(sampleJson)
        assertEquals(2, anchors.size) // 坏条目丢弃
        val bedSit = anchors[0]
        assertEquals("bed_sit", bedSit.id)
        assertEquals("sit", bedSit.kind)
        assertTrue(bedSit.isContactPose)
        assertEquals("bed_approach", bedSit.approach)
        assertEquals(-0.30235f, bedSit.y, 1e-5f)
        assertEquals(90f, bedSit.yawDeg)
        assertEquals(0.09f, bedSit.hipsLift!!, 1e-5f)
        assertEquals("animations/06_坐姿/Standing To Sitting Transition.vrma", bedSit.sitInClip)
        val window = anchors[1]
        assertEquals("window_view", window.id)
        assertFalse(window.isContactPose)
        assertEquals(listOf(5.5f, 1.2f, -5.25f), window.look)
    }

    @Test
    fun `id is forced lowercase for the tool whitelist`() {
        val upper = sampleJson.replace("\"bed_sit\"", "\"BED_SIT\"")
        val anchors = parseInteractionAnchors(upper)
        assertEquals("bed_sit", anchors[0].id)
    }

    @Test
    fun `garbage json yields an empty table not a crash`() {
        assertTrue(parseInteractionAnchors("not json at all").isEmpty())
        assertTrue(parseInteractionAnchors("""{"anchors": null}""").isEmpty())
    }

    @Test
    fun `dismount parses as xyz list when present`() {
        val anchors = parseInteractionAnchors(
            """
            {"anchors": [
              {"id": "bed_lie", "kind": "lie", "x": -2.35, "y": -0.25, "z": -5.1, "yawDeg": 90,
               "approach": "bed_approach", "dismount": [-0.65, -0.97, -4.65]}
            ]}
            """.trimIndent(),
        )
        val lie = anchors.single()
        // 床边地板落点，SDK 世界米——顺序 [x,y,z] 原样保留
        assertEquals(listOf(-0.65f, -0.97f, -4.65f), lie.dismount)
    }

    @Test
    fun `anchor without dismount stays null - stand matrix fallback unchanged`() {
        val anchors = parseInteractionAnchors(sampleJson)
        // 向后兼容硬要求：无 dismount 字段的锚点解析为 null（组装处三轴全
        // null → ContactPoseRequest 缺省 → 起身回落 standMatrix，与现状一致）
        assertEquals(null, anchors[0].dismount)
        assertEquals(null, anchors[1].dismount)
    }

    @Test
    fun `dismount drops non numeric entries instead of nuking the table`() {
        val anchors = parseInteractionAnchors(
            """
            {"anchors": [
              {"id": "bed_sit", "kind": "sit", "x": 0, "y": 0, "z": 0, "yawDeg": 0,
               "dismount": [-0.65, "junk", -4.65, true]}
            ]}
            """.trimIndent(),
        )
        // look 同款 mapNotNull 读取：非数值项丢弃，表不整表作废
        assertEquals(listOf(-0.65f, -4.65f), anchors.single().dismount)
    }

    @Test
    fun `sidecar asset names keep the scene directory prefix`() {
        assertEquals("scene/dream_bedroom.meta.json", sceneMetaAssetName("dream_bedroom.glb"))
        assertEquals("scene/dream_bedroom.anchors.json", sceneAnchorsAssetName("dream_bedroom.glb"))
        assertEquals("scene/dream_bedroom.interactions.json", sceneInteractionsAssetName("dream_bedroom.glb"))
        assertEquals("scene/home.meta.json", sceneMetaAssetName("home.glb"))
    }

    @Test
    fun `spawn parses from meta json`() {
        val spawn = parseSceneSpawn(
            """
            {"offsetX": 0, "offsetY": -1, "offsetZ": -4, "yawDeg": 0,
             "spawn": {"x": -0.1, "y": -0.97, "z": -3.35, "yawDeg": 180}}
            """.trimIndent(),
        )
        assertNotNull(spawn)
        assertEquals(-0.1f, spawn!!.x, 1e-5f)
        assertEquals(-0.97f, spawn.y, 1e-5f)
        assertEquals(-3.35f, spawn.z, 1e-5f)
        assertEquals(180f, spawn.yawDeg)
    }

    @Test
    fun `meta without spawn yields null not zero`() {
        val noSpawn = parseSceneSpawn("""{"offsetX": 0}""")
        assertEquals(null, noSpawn)
        // 真机 home.meta.json 无 spawn 字段 → 不落出生点（历史行为）
        val homeMeta = parseSceneSpawn(
            """{"offsetX": 0.0, "offsetY": 0.0, "offsetZ": 0.0, "yawDeg": 0.0,
                "bounds": {"minX": -2.9, "maxX": 2.3, "minZ": -5.8, "maxZ": -2.1}}""",
        )
        assertEquals(null, homeMeta)
    }

    @Test
    fun `dream bedroom bed anchors carry the calibrated dismount`() {
        // 标定锁（照 ColliderScanExportTest 读真实 sidecar 惯例）：P2D 首批
        // 标定——bed_sit/bed_lie 起身落床边地板，值漂移在这里第一时间红
        val anchors = parseInteractionAnchors(
            File("src/main/assets/scene/dream_bedroom.interactions.json").readText(),
        )
        val approach = anchors.first { it.id == "bed_approach" }
        val dismount = listOf(-0.65f, -0.97f, -4.65f)
        for (id in listOf("bed_sit", "bed_lie")) {
            assertEquals("dismount of $id drifted", dismount, anchors.first { it.id == id }.dismount)
        }
        // 坑 6 同源：y=meta spawn 实高（=colliders.json floorY），不从 offsetY 推算
        val spawn = parseSceneSpawn(
            File("src/main/assets/scene/dream_bedroom.meta.json").readText(),
        )!!
        assertEquals(spawn.y, dismount[1], 1e-5f)
        // x/z = bed_approach 实测（床边行走点，导航图已验可达）
        assertEquals(approach.x, dismount[0], 1e-5f)
        assertEquals(approach.z, dismount[2], 1e-5f)
    }

    @Test
    fun `dream bedroom 3 bed anchors carry the calibrated dismount`() {
        val anchors = parseInteractionAnchors(
            File("src/main/assets/scene/dream_bedroom_3.interactions.json").readText(),
        )
        val approach = anchors.first { it.id == "bed_approach" }
        for (id in listOf("bed_sit", "bed_lie")) {
            // 落点 = bed_approach 实测三轴（y=-0.998 床侧地板实高，同
            // entry/north_aisle；本场景尚无 colliders.json，标定到位时
            // floorY 应取该实测值——不从 offsetY=-1 推算，坑 6）
            assertEquals(
                "dismount of $id drifted",
                listOf(approach.x, approach.y, approach.z),
                anchors.first { it.id == id }.dismount,
            )
        }
    }

    @Test
    fun `dream bedroom dismount stays outside the bed collider footprint`() {
        // 坑 4 对偶义务：落点是床棱柱足迹外的合法站立点，退出完成帧碰撞
        // 恢复时零穿透起步（否则会被 P0 resolve 推离，起身落点抖动）
        val anchors = parseInteractionAnchors(
            File("src/main/assets/scene/dream_bedroom.interactions.json").readText(),
        )
        val spec = parseSceneColliders(
            File("src/main/assets/scene/dream_bedroom.colliders.json").readText(),
        )!!
        val bed = spec.colliders.first { it.id == "bed" }
        val dismount = anchors.first { it.id == "bed_sit" }.dismount!!
        // bed 条目 yawDeg=0，足印轴对齐；点在轴对齐矩形外 = 至少一根轴出界，
        // 出界余量须 > 身体半径 0.20m（SceneCollisionMath.DEFAULT_BODY_RADIUS_M）
        val clearanceX = abs(dismount[0] - bed.x) - bed.hx
        val clearanceZ = abs(dismount[2] - bed.z) - bed.hz
        assertTrue(
            "dismount too close to the bed footprint (clearanceX=$clearanceX, clearanceZ=$clearanceZ)",
            clearanceX >= 0.20f || clearanceZ >= 0.20f,
        )
        // §9.2 登阶不变式：床顶面高出地板 ≫ stepHeight——walk 通道越不过床
        // （床面 0.67m > 0.25m，实际棱柱整床 AABB 1.39m 更保守），交互链
        // （定姿，resolve 豁免）合法到达，两条路径互不干扰
        assertTrue(
            "bed top must stay unclimbable on foot (≫ stepHeight)",
            bed.y + bed.h - spec.floorY > spec.stepHeightM,
        )
    }

    private fun assertFalse(b: Boolean) = org.junit.Assert.assertFalse(b)
}
