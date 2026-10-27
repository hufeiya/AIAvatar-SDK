package com.neethu.corelib.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 接触家具豁免反查的已知答案单测（cinematic-camera-feasibility §4.3，P1）：
 * 坐/躺时按 ContactPose anchor 反查最近的**可豁免**家具 collider——坐阅读椅
 * 不被自椅判挡（渲染层据此从遮挡集剔除）；墙体永不可豁免（贴墙坐椅不得把
 * 墙放出来）；足迹重叠时按顶面贴合度决胜。
 */
class ContactExemptionTest {

    private fun probe(
        id: String,
        exemptible: Boolean = true,
        cx: Float,
        cz: Float,
        hx: Float,
        hz: Float,
        topY: Float,
    ) = ContactExemption.ColliderProbe(
        id = id, exemptible = exemptible,
        centerX = cx, centerZ = cz, halfX = hx, halfZ = hz, topY = topY,
    )

    @Test
    fun `坐椅时反查命中足迹内的自椅 而非更近的墙`() {
        // 阅读椅：足迹 x[-0.3,0.3] z[0.2,0.6] 座面 0.5；anchor（接触点）在足迹内
        val chair = probe("chair_reading", cx = 0f, cz = 0.4f, hx = 0.3f, hz = 0.2f, topY = 0.5f)
        // 南墙：贴着椅背（足迹 z≤0.05，anchor 到墙足迹水平距离 0.40）——
        // 包含即 0，椅先胜；且墙不可豁免（kind 闸），永远不会被反查命中
        val wall = probe(
            "wall_south", exemptible = false,
            cx = 0f, cz = -0.1f, hx = 3f, hz = 0.15f, topY = 2.4f,
        )
        // 边桌：足迹外 0.5m
        val table = probe("table_side", cx = 0.8f, cz = 0.4f, hx = 0.25f, hz = 0.25f, topY = 0.55f)
        val id = ContactExemption.nearestColliderId(
            listOf(chair, wall, table),
            floatArrayOf(0f, 0.5f, 0.45f),
        )
        assertEquals("自椅胜出（包含=水平距离 0）", "chair_reading", id)
    }

    @Test
    fun `墙永不被豁免 即使它是唯一包含anchor的collider`() {
        val wall = probe(
            "wall_south", exemptible = false,
            cx = 0f, cz = 0.45f, hx = 3f, hz = 0.15f, topY = 2.4f,
        )
        assertNull(
            ContactExemption.nearestColliderId(listOf(wall), floatArrayOf(0f, 0.5f, 0.45f)),
        )
    }

    @Test
    fun `足迹外取水平距离最近者`() {
        val chair = probe("chair_a", cx = 0f, cz = 0.4f, hx = 0.3f, hz = 0.2f, topY = 0.5f)
        val nearTable = probe("table_near", cx = 1.0f, cz = 0.5f, hx = 0.2f, hz = 0.2f, topY = 0.55f)
        val farStool = probe("stool_far", cx = 3.0f, cz = 0.5f, hx = 0.2f, hz = 0.2f, topY = 0.45f)
        // anchor 在椅足迹外 z 方向 0.3（椅=0.30m）；桌足迹边水平距
        // hypot(0.7, 0.2)≈0.73m；凳 ≈2.6m
        val id = ContactExemption.nearestColliderId(
            listOf(chair, nearTable, farStool),
            floatArrayOf(0.1f, 0.5f, 0.9f),
        )
        assertEquals("椅足迹边 0.3m < 桌 0.6m", "chair_a", id)
    }

    @Test
    fun `足迹重叠同距时按顶面贴合度决胜`() {
        // 椅面 0.5 与扶手桌 0.55 都包含 anchor（水平距离均 0）；
        // anchor y=0.5 → 座面贴合 |0.5-0.5|=0 < 桌 |0.55-0.5|=0.05 → 椅胜
        val chair = probe("chair_a", cx = 0f, cz = 0.4f, hx = 0.3f, hz = 0.2f, topY = 0.5f)
        val armTable = probe("table_arm", cx = 0.1f, cz = 0.45f, hx = 0.4f, hz = 0.3f, topY = 0.55f)
        val id = ContactExemption.nearestColliderId(
            listOf(chair, armTable),
            floatArrayOf(0f, 0.5f, 0.45f),
        )
        assertEquals("同距按顶面贴合决胜", "chair_a", id)
    }

    @Test
    fun `空collider表返回null`() {
        assertNull(ContactExemption.nearestColliderId(emptyList(), floatArrayOf(0f, 0f, 0f)))
    }
}
