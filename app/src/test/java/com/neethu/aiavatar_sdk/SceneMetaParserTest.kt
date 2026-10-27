package com.neethu.aiavatar_sdk

import com.neethu.corelib.SceneColliderKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 场景对位 meta 解析（自由走动 P0，docs/locomotion-feasibility.md §7.1）：
 * ai_cmd scene_offset/scene_rot 现场标定 → 回显 JSON 抄进
 * assets/scene/<场景名>.meta.json → 加载时自动套用。
 * 防穿模碰撞体 sidecar 解析（docs/collision-feasibility.md §4.1/§4.2）同文件
 * 对拍：缺文件/坏 JSON/floorY 缺失 = 禁用，坏字段落回默认。
 */
class SceneMetaParserTest {

    @Test
    fun `全字段解析`() {
        val p = parseSceneMeta(
            """
            {"offsetX": 0.5, "offsetY": -1.02, "offsetZ": -0.25, "yawDeg": 180,
             "bounds": {"minX": -3, "maxX": 3, "minZ": -6, "maxZ": -1}}
            """.trimIndent()
        )!!
        assertEquals(0.5f, p.offsetX, 1e-5f)
        assertEquals(-1.02f, p.offsetY, 1e-5f)
        assertEquals(-0.25f, p.offsetZ, 1e-5f)
        assertEquals(180f, p.yawDeg, 1e-5f)
        val b = p.bounds!!
        assertEquals(-3f, b.minX, 1e-5f)
        assertEquals(3f, b.maxX, 1e-5f)
        assertEquals(-6f, b.minZ, 1e-5f)
        assertEquals(-1f, b.maxZ, 1e-5f)
    }

    @Test
    fun `缺省字段落默认值_无 bounds 则不 clamp`() {
        val p = parseSceneMeta("{}")!!
        assertEquals(0f, p.offsetX, 1e-5f)
        assertEquals(0f, p.offsetY, 1e-5f)
        assertEquals(0f, p.offsetZ, 1e-5f)
        assertEquals(0f, p.yawDeg, 1e-5f)
        assertNull(p.bounds)
    }

    @Test
    fun `坏 json 返回 null_加载侧按无 meta 处理`() {
        assertNull(parseSceneMeta("not json {"))
        assertNull(parseSceneMeta(""))
    }

    @Test
    fun `meta 文件名约定_scene 目录下同名换后缀`() {
        assertEquals("scene/home.meta.json", sceneMetaAssetName("home.glb"))
        assertEquals("scene/office.meta.json", sceneMetaAssetName("office.glb"))
    }

    // ── 防穿模碰撞体 sidecar（docs/collision-feasibility.md §4.1/§4.2）──────

    @Test
    fun `colliders 全字段解析_kind映射与yaw`() {
        val c = parseSceneColliders(
            """
            {"floorY": -0.97, "stepHeight": 0.3,
             "colliders": [
               {"id":"wall_north","kind":"wall","x":0,"y":-0.97,"z":-7.15,"hx":3.65,"hz":0.12,"h":2.6,"yawDeg":0},
               {"id":"bed","kind":"furniture","x":-2.5,"y":-0.97,"z":-5.0,"hx":1.1,"hz":0.62,"h":0.55,"yawDeg":45},
               {"id":"stairs_s1","kind":"step","x":3.0,"y":-0.97,"z":-2.0,"hx":0.5,"hz":0.28,"h":0.16}
             ]}
            """.trimIndent()
        )!!
        assertEquals(-0.97f, c.floorY, 1e-5f)
        assertEquals(0.3f, c.stepHeightM, 1e-5f)
        assertEquals(3, c.colliders.size)
        val wall = c.colliders[0]
        assertEquals("wall_north", wall.id)
        assertEquals(SceneColliderKind.WALL, wall.kind)
        assertEquals(3.65f, wall.hx, 1e-5f)
        assertEquals(2.6f, wall.h, 1e-5f)
        assertEquals(45f, c.colliders[1].yawDeg, 1e-5f)
        assertEquals(SceneColliderKind.STEP, c.colliders[2].kind)
    }

    @Test
    fun `colliders 缺文件传null等于禁用_坏json同样禁用`() {
        // 资产读不到时调用侧 runCatching getOrNull 得 null（MainActivity 同 meta
        // 读法）；null 与坏 JSON 都 = 碰撞禁用（空世界，位移原样通过）。
        assertNull(parseSceneColliders(null))
        assertNull(parseSceneColliders("not json {"))
        assertNull(parseSceneColliders(""))
    }

    @Test
    fun `colliders floorY必填_缺失即整体禁用不猜`() {
        // 坑 6：地板世界高显式进 sidecar（dream_bedroom spawn y=-0.97），禁从
        // meta offsetY 推算——缺了就不启用碰撞，不猜。
        assertNull(parseSceneColliders("{}"))
        assertNull(parseSceneColliders("""{"colliders":[]}"""))
        assertNull(parseSceneColliders("""{"floorY":"oops","colliders":[]}"""))
        // 有 floorY 即有效——哪怕没有任何 collider（只带地面上下文，P1 消费）
        val c = parseSceneColliders("""{"floorY":-0.97}""")!!
        assertEquals(-0.97f, c.floorY, 1e-5f)
        assertEquals(0, c.colliders.size)
    }

    @Test
    fun `colliders 坏字段落回默认_退化棱柱几何上不阻挡`() {
        val c = parseSceneColliders(
            """
            {"floorY":0,
             "colliders":[
               {"id":"junk"},
               {"kind":"step","x":1},
               {"id":"k","kind":"alien","x":2,"y":0,"z":3,"hx":1,"hz":1,"h":1},
               "not-an-object"
             ]}
            """.trimIndent()
        )!!
        assertEquals(0.25f, c.stepHeightM, 1e-5f) // stepHeight 缺省（§4.1 默认）
        assertEquals(3, c.colliders.size)          // 非对象条目跳过
        val junk = c.colliders[0]
        assertEquals("junk", junk.id)              // 已有 id 原样保留
        assertEquals(SceneColliderKind.FURNITURE, junk.kind)
        assertEquals(0f, junk.hx, 1e-5f)           // 数值缺省 0f（hx/hz/h=0 不阻挡）
        assertEquals("collider_1", c.colliders[1].id) // id 缺省 = 条目序号兜底
        assertEquals(SceneColliderKind.STEP, c.colliders[1].kind)
        assertEquals(SceneColliderKind.FURNITURE, c.colliders[2].kind) // 未知 kind 回落
    }

    @Test
    fun `colliders 文件名约定_scene 目录下同名换后缀`() {
        assertEquals("scene/home.colliders.json", sceneCollidersAssetName("home.glb"))
        assertEquals("scene/dream_bedroom.colliders.json", sceneCollidersAssetName("dream_bedroom.glb"))
    }
}
