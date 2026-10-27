package com.neethu.corelib.camera

/**
 * 软遮挡体挑选（P1-R2 验收「新缺陷：站立 CU 眼位可落入非遮挡体道具（吊灯罩）」）：
 * 场景网格世界里**未被 collider 覆盖**的中等尺寸 AABB（吊灯/壁挂/垂饰等
 * colliders_scan 启发式剔除的小道具，§9「遮挡数据缺口」家族）补进 Solver 的
 * eye 合法性与打分全量集——眼位落进灯罩/画框内部即非法。
 *
 * 剔除规则（保守优先，宁缺勿滥——误补巨盒会让全域候选死亡）：
 * - 任一维度 > [maxDimension]：墙体/天花板/地板/巨形背景板不收（巨盒罩住全房
 *   = 全候选非法；墙/顶已有剖切组 AABB 与 WALL collider 覆盖）。
 * - 体积被任一 collider AABB 覆盖 ≥ [coverageThreshold]：已有 collider 表达的
 *   家具不重复收（坐/躺豁免链只认 collider）。
 * - 退化（任一维度 ≤ [minDimension]）：零体积盒跳过（coverage 除法与眼位入盒
 *   均无意义）。
 *
 * 纯函数，JVM 可测（SoftOccluderPickerTest）；网格 AABB 由渲染层
 * SceneOcclusionController.scanRenderableWorldAabbs 场景加载时一次性扫描喂入。
 */
object SoftOccluderPicker {

    const val DEFAULT_MAX_DIMENSION = 6f
    const val DEFAULT_MIN_DIMENSION = 0.02f
    const val DEFAULT_COVERAGE_THRESHOLD = 0.7f

    fun pick(
        meshes: List<Aabb>,
        colliders: List<Aabb>,
        maxDimension: Float = DEFAULT_MAX_DIMENSION,
        minDimension: Float = DEFAULT_MIN_DIMENSION,
        coverageThreshold: Float = DEFAULT_COVERAGE_THRESHOLD,
        managedGroups: List<Aabb> = emptyList(),
    ): List<Aabb> {
        val out = ArrayList<Aabb>(meshes.size)
        for (m in meshes) {
            val dx = m.max[0] - m.min[0]
            val dy = m.max[1] - m.min[1]
            val dz = m.max[2] - m.min[2]
            if (dx > maxDimension || dy > maxDimension || dz > maxDimension) continue
            if (dx < minDimension || dy < minDimension || dz < minDimension) continue
            if (coveredByCollider(m, colliders, coverageThreshold)) continue
            // 剖切组管理的网格（墙/顶分段墙场景）不收：剖切组显隐由
            // visibleOccluderAabbs 按当前态表达，软集若再收其网格 AABB，
            // 「房外相机落进已隐藏墙的网格盒」会毁掉整个房外剖切模式。
            if (insideManagedGroup(m, managedGroups)) continue
            out.add(m)
        }
        return out
    }

    /** mesh 中心是否落入任一剖切组 AABB（外扩 0.1）内。 */
    private fun insideManagedGroup(m: Aabb, groups: List<Aabb>): Boolean {
        if (groups.isEmpty()) return false
        val cx = (m.min[0] + m.max[0]) / 2f
        val cy = (m.min[1] + m.max[1]) / 2f
        val cz = (m.min[2] + m.max[2]) / 2f
        for (g in groups) {
            if (cx >= g.min[0] - 0.1f && cx <= g.max[0] + 0.1f &&
                cy >= g.min[1] - 0.1f && cy <= g.max[1] + 0.1f &&
                cz >= g.min[2] - 0.1f && cz <= g.max[2] + 0.1f
            ) {
                return true
            }
        }
        return false
    }

    /** mesh 体积被单个 collider 覆盖的比例是否达到 [threshold]。 */
    private fun coveredByCollider(
        m: Aabb,
        colliders: List<Aabb>,
        threshold: Float,
    ): Boolean {
        val meshVolume = volume(m)
        if (meshVolume <= 1e-9f) return false
        for (c in colliders) {
            val ix = overlap(m.min[0], m.max[0], c.min[0], c.max[0])
            val iy = overlap(m.min[1], m.max[1], c.min[1], c.max[1])
            val iz = overlap(m.min[2], m.max[2], c.min[2], c.max[2])
            if (ix * iy * iz >= threshold * meshVolume) return true
        }
        return false
    }

    private fun overlap(loA: Float, hiA: Float, loB: Float, hiB: Float): Float =
        (minOf(hiA, hiB) - maxOf(loA, loB)).coerceAtLeast(0f)

    private fun volume(a: Aabb): Float =
        (a.max[0] - a.min[0]) * (a.max[1] - a.min[1]) * (a.max[2] - a.min[2])
}
