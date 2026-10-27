package com.neethu.corelib.camera

import kotlin.math.hypot

/**
 * 接触家具豁免的反查纯函数（cinematic-camera-feasibility §4.3「接触家具豁免」，
 * P1）：坐/躺时角色所接触的家具（ContactPose anchor 反查最近 collider）从
 * Solver 遮挡集剔除——否则坐阅读椅永远判「被椅子挡」。
 *
 * 只做「反查哪一个」，剔除与遮挡集组装在渲染层（collider 快照是 internal
 * 数据，本层只吃探针纯数据）；床沿半遮挡属构图问题（§4.3 明文），交给打分
 * 可见面积项，本层不做几何特判。
 *
 * 纯 JVM 可测（ContactExemptionTest）。
 */
object ContactExemption {

    /** 一次反查的输入探针：collider 的 XZ 足迹（yaw 已保守包轴对齐）+ 顶面高。 */
    class ColliderProbe(
        val id: String,
        /** 是否可豁免（家具/道具可；墙体/台阶永不可——贴墙坐椅不得把墙放出来）。 */
        val exemptible: Boolean,
        val centerX: Float,
        val centerZ: Float,
        /** yaw 折叠后的 XZ 半展幅。 */
        val halfX: Float,
        val halfZ: Float,
        /** 顶面世界 y（座面/床面）。 */
        val topY: Float,
    )

    /**
     * 反查接触 collider id：与 anchor 水平距离最近的可豁免体；同距（足迹包含
     * anchor 的多个体重叠，如椅+扶手桌）按 |顶面高 − anchor.y| 贴合度决胜
     * （接触面就是 anchor 坐的那个面）。无可豁免体返回 null（不豁免）。
     *
     * @param anchor 接触锚（ContactPoseRequest x/y/z，世界系米）。
     */
    fun nearestColliderId(probes: List<ColliderProbe>, anchor: FloatArray): String? {
        var bestId: String? = null
        var bestDistXz = Float.MAX_VALUE
        var bestTopDelta = Float.MAX_VALUE
        for (p in probes) {
            if (!p.exemptible) continue
            val dx = maxOf(0f, kotlin.math.abs(anchor[0] - p.centerX) - p.halfX)
            val dz = maxOf(0f, kotlin.math.abs(anchor[2] - p.centerZ) - p.halfZ)
            val distXz = hypot(dx, dz)
            val topDelta = kotlin.math.abs(anchor[1] - p.topY)
            if (distXz < bestDistXz || (distXz == bestDistXz && topDelta < bestTopDelta)) {
                bestDistXz = distXz
                bestTopDelta = topDelta
                bestId = p.id
            }
        }
        return bestId
    }
}
