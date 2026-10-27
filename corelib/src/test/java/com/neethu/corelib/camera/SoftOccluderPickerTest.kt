package com.neethu.corelib.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 软遮挡体挑选已知答案单测（P1-R2 验收「吊灯罩内眼位」）：非 collider 覆盖的
 * 中等尺寸场景网格补进 eye 合法性全量集；巨盒（墙/顶/背景板）与已覆盖家具
 * 剔除——宁缺勿滥，误补巨盒 = 全候选非法。
 */
class SoftOccluderPickerTest {

    private fun box(
        minX: Float, minY: Float, minZ: Float,
        maxX: Float, maxY: Float, maxZ: Float,
    ) = Aabb(floatArrayOf(minX, minY, minZ), floatArrayOf(maxX, maxY, maxZ))

    @Test
    fun `吊灯类未覆盖中盒保留`() {
        val lamp = box(0.25f, 0.6f, -2.35f, 0.57f, 2.4f, -2.03f) // 0.32×1.8×0.32
        val picked = SoftOccluderPicker.pick(listOf(lamp), emptyList())
        assertEquals(listOf(lamp), picked)
    }

    @Test
    fun `巨盒剔除_墙与背景板不收`() {
        val wall = box(-5f, -1f, 0.3f, 4f, 2.4f, 0.42f) // 9m 长
        val backdrop = box(-11f, -1f, -25f, 11f, 12f, -24f) // 22×13
        val lamp = box(0.25f, 0.6f, -2.35f, 0.57f, 2.4f, -2.03f)
        val picked = SoftOccluderPicker.pick(listOf(wall, backdrop, lamp), emptyList())
        assertEquals("只留吊灯", listOf(lamp), picked)
    }

    @Test
    fun `collider覆盖的家具网格剔除`() {
        // 床网格（含高于 collider 顶的床头板段）：与 collider 交集体积占比
        // ≈ 1.39/1.57 ≈ 0.885 ≥ 0.7 → 已由 collider 表达，不重复收
        val bedMesh = box(-3.6f, -0.97f, -6.5f, -1.1f, 0.6f, -3.7f)
        val bedCollider = box(-3.55f, -0.97f, -6.43f, -1.15f, 0.42f, -3.75f)
        val lamp = box(0.25f, 0.6f, -2.35f, 0.57f, 2.4f, -2.03f)
        val picked = SoftOccluderPicker.pick(listOf(bedMesh, lamp), listOf(bedCollider))
        assertEquals(listOf(lamp), picked)
    }

    @Test
    fun `部分覆盖低于阈值保留`() {
        // 半截在 collider 内的网格（coverage 0.5 < 0.7）：突出段仍需挡眼位
        val mesh = box(0f, 0f, 0f, 1f, 1f, 1f)
        val collider = box(0f, 0f, 0f, 1f, 0.5f, 1f)
        val picked = SoftOccluderPicker.pick(listOf(mesh), listOf(collider))
        assertEquals(listOf(mesh), picked)
    }

    @Test
    fun `退化薄盒剔除`() {
        val rug = box(-2f, -0.97f, -3f, 2f, -0.965f, 1f) // 4×0.005×4
        assertTrue(SoftOccluderPicker.pick(listOf(rug), emptyList()).isEmpty())
    }

    @Test
    fun `剖切组管理的分段墙网格不收`() {
        // 分段墙（<6m，不被巨盒规则剔除）但属于剖切组：软集再收会让「房外
        // 相机落进已隐藏墙的网格盒」被判非法，毁掉房外剖切模式 → 跳过
        val wallSegment = box(-3f, -1f, -6.3f, 1f, 2.4f, -6.1f) // 4m 段
        val groupAabb = box(-4.8f, -1f, -6.4f, 4.8f, 2.4f, -6.0f)
        val lamp = box(0.25f, 0.6f, -2.35f, 0.57f, 2.4f, -2.03f)
        val picked = SoftOccluderPicker.pick(
            listOf(wallSegment, lamp),
            emptyList(),
            managedGroups = listOf(groupAabb),
        )
        assertEquals(listOf(lamp), picked)
    }
}
