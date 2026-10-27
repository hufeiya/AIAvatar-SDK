package com.neethu.corelib.internal

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure math for the scene collision layer (docs/collision-feasibility.md §4):
 * a kinematic character controller against vertical-prism colliders — 2D
 * circle vs rotated rect (OBB) push-out + wall slide, gated by a vertical
 * band overlap. No Filament/android dependencies — JVM testable（纯数学类
 * 不带 Log，与 OcclusionMath/LocomotionEngine 同惯例）.
 *
 * Per-frame entry is [resolveHorizontal]（§4.3 步骤 1，跑在位移写入点之后、
 * setTransform 之前）：先按指令位移走到 proposed，再对每个「垂直区间相交」
 * 的 collider 做圆-OBB 推离——穿透深度沿最近面法线退出。推离只补偿法向
 * 分量，指令位移的切向分量原样保留，即文档的「剩余位移投影切向 = 墙滑」；
 * 推离可能把人顶进相邻棱柱（墙角），迭代到无穿透为止（每帧位移 <10cm、
 * 无 CCD 前提 §12，轮次封顶 [MAX_PUSH_PASSES]）。
 *
 * 地面高度场/登阶/吸附（§4.3 步骤 2/3a/3b，P1 楼梯）：纯函数半边在
 * [groundHeightAt]（足迹含点的最高可踩顶面）+ [GroundSnapFollower]（登阶/
 * 回落的临界阻尼吸附，坑 10）；逐帧全帧入口（水平推离→采样→吸附/悬崖）
 * 在 [SceneCollisionWorld.resolveGrounded]（写入点①专用，写入点②只动 x/z）。
 *
 * 坑 11（VRM0/VRM1 兼容）：碰撞全在世界系，root 的 Y-180 翻转烘在矩阵里，
 * 不影响圆-OBB 数学；唯 heading 提取已带 isVrm0 符号
 * （SoulLinkRenderer.rootHeadingRad），blocked 回传朝向走同一出口——本层
 * 不感知 VRM 版本、不提取朝向。
 */
internal object SceneCollisionMath {

    /**
     * 推离迭代上限：推离 A 可能把人顶进相邻的 B（角落），迭代到无穿透；
     * 每帧位移 <10cm、房间棱柱互相不嵌套，4 轮远够（§12 无 CCD 前提）。
     */
    private const val MAX_PUSH_PASSES = 4

    /** Body proxy radius on XZ（§4.1：人形代理 = XZ 圆 r≈0.20m + 垂直区间）. */
    const val DEFAULT_BODY_RADIUS_M = 0.20f

    /**
     * Vertical band filter（§4.3 步骤 1 前半）：collider [y, y+h] 与身体可动带
     * [feetY+stepHeight, feetY+bodyHeight] 相交才参与水平阻挡。顶面恰在带底
     * （≤ feetY+stepHeight，即 P1 地面高度场的抬升域）不算相交——台阶不挡路，
     * 床（top 超带底）挡路，一个 stepHeight 语义同时管两头（§4.3 要点）。
     */
    fun verticalOverlap(
        c: SceneCollider,
        feetY: Float,
        bodyHeightM: Float,
        stepHeightM: Float,
    ): Boolean = c.y + c.h > feetY + stepHeightM && c.y < feetY + bodyHeightM

    /**
     * Build the per-collider derived cache ([PreparedCollider]) — 由
     * [SceneCollisionWorld] 在 attach/invalidate 后惰性调用，热路径不再算
     * 三角函数。
     */
    fun prepare(c: SceneCollider): PreparedCollider {
        val rad = Math.toRadians(c.yawDeg.toDouble()).toFloat()
        val cos = cos(rad)
        val sin = sin(rad)
        return PreparedCollider(
            c,
            cos,
            sin,
            abs(cos) * c.hx + abs(sin) * c.hz,
            abs(sin) * c.hx + abs(cos) * c.hz,
        )
    }

    /**
     * XZ circle (px, pz, [radiusM]) vs the prism's rotated-rect cross section:
     * null when not penetrating, else the push-out along the nearest face
     * normal（世界系）+ penetration depth. Circle center outside the rect uses
     * the closest-point form (depth = r − distance); center inside uses the
     * nearest-face form (depth = face distance + r). Touching exactly at r
     * does NOT count（严格不等号：贴墙滑行零穿透，不给 blocked 检测喂误报）.
     */
    fun circlePenetrationXz(
        px: Float,
        pz: Float,
        radiusM: Float,
        p: PreparedCollider,
    ): CollisionPushOut? {
        val c = p.collider
        // world → 棱柱局部（local = R(−yaw)·(p−center)；局部 +Z → 世界
        // (sin yaw, 0, cos yaw)，与 LocomotionEngine 的 heading 惯例同式）
        val dx = px - c.x
        val dz = pz - c.z
        val lx = p.cosYaw * dx - p.sinYaw * dz
        val lz = p.sinYaw * dx + p.cosYaw * dz
        val qx = lx.coerceIn(-c.hx, c.hx)
        val qz = lz.coerceIn(-c.hz, c.hz)
        val ex = lx - qx
        val ez = lz - qz
        val d2 = ex * ex + ez * ez
        if (d2 >= radiusM * radiusM) return null
        val nlx: Float
        val nlz: Float
        val depth: Float
        if (d2 > 1e-12f) {
            // 圆心在矩形外：法线 = 圆心 − 最近点
            val d = sqrt(d2)
            nlx = ex / d
            nlz = ez / d
            depth = radiusM - d
        } else {
            // 圆心在矩形内：沿最近面退出（深度 = 面距 + r）；平局取负向面，
            // 结果确定可测
            val dPosX = c.hx - lx
            val dNegX = lx + c.hx
            val dPosZ = c.hz - lz
            val dNegZ = lz + c.hz
            val minX = minOf(dPosX, dNegX)
            val minZ = minOf(dPosZ, dNegZ)
            if (minX <= minZ) {
                nlx = if (dPosX < dNegX) 1f else -1f
                nlz = 0f
                depth = minX + radiusM
            } else {
                nlx = 0f
                nlz = if (dPosZ < dNegZ) 1f else -1f
                depth = minZ + radiusM
            }
        }
        // 局部法线 → 世界（local→world：wx = cos·lx + sin·lz, wz = −sin·lx + cos·lz）
        return CollisionPushOut(
            p.cosYaw * nlx + p.sinYaw * nlz,
            -p.sinYaw * nlx + p.cosYaw * nlz,
            depth,
        )
    }

    /** Convenience entry（单测/低频调用方）：原始 collider，内部即时 [prepare]. */
    fun circlePenetrationXz(
        px: Float,
        pz: Float,
        radiusM: Float,
        c: SceneCollider,
    ): CollisionPushOut? = circlePenetrationXz(px, pz, radiusM, prepare(c))

    /**
     * §4.3 步骤 1：水平推离 + 墙滑 + 圆-圆分离（P1.5）。把 proposed（from+move）
     * 对每个垂直相交的 collider 与每个其他 avatar 的动态圆推离（取穿透最深者先
     * 推），直到无穿透或轮次上限。世界系纯函数：不持有位置状态（引擎每帧从
     * root 矩阵权威回读，无漂移）。
     *
     * [selfId] = 本体演员 id：动态圆候选里跳过自己的圆（注册表含全体演员）。
     * 圆与棱柱同轮竞争，归因 id 用 [avatarBlockerId] 的前缀形态与 sidecar
     * collider id 区分。
     */
    fun resolveHorizontal(
        fromX: Float,
        fromZ: Float,
        dx: Float,
        dz: Float,
        feetY: Float,
        bodyHeightM: Float,
        stepHeightM: Float,
        colliders: List<PreparedCollider>,
        radiusM: Float = DEFAULT_BODY_RADIUS_M,
        selfId: String? = null,
        avatarCircles: Collection<AvatarCircle> = emptyList(),
    ): HorizontalResolve {
        var x = fromX + dx
        var z = fromZ + dz
        var blocked = false
        var blockerId: String? = null
        var pass = 0
        while (pass < MAX_PUSH_PASSES) {
            pass++
            var best: CollisionPushOut? = null
            var bestId: String? = null
            for (p in colliders) {
                val c = p.collider
                if (!verticalOverlap(c, feetY, bodyHeightM, stepHeightM)) continue
                // broad-phase：世界 XZ AABB（膨胀 r）一票筛掉远处棱柱
                if (abs(x - c.x) > p.broadHalfX + radiusM) continue
                if (abs(z - c.z) > p.broadHalfZ + radiusM) continue
                val push = circlePenetrationXz(x, z, radiusM, p) ?: continue
                if (best == null || push.depthM > best.depthM) {
                    best = push
                    bestId = c.id
                }
            }
            // P1.5 圆-圆（其他 avatar）：与棱柱同轮竞争取最深者（§4.3 步骤 1 尾）
            for (c in avatarCircles) {
                if (c.id == selfId) continue
                val push = circleCirclePenetrationXz(x, z, radiusM, c) ?: continue
                if (best == null || push.depthM > best.depthM) {
                    best = push
                    bestId = avatarBlockerId(c.id)
                }
            }
            val push = best ?: break
            // 推离：穿透深度沿最近面法线退出。只补偿法向——指令位移的切向
            // 分量原样保留（=「剩余位移投影切向」的墙滑），下一轮 pass 验证
            // 不再穿透（或被相邻棱柱再推）。
            x += push.normalX * push.depthM
            z += push.normalZ * push.depthM
            blocked = true
            blockerId = bestId
        }
        return HorizontalResolve(x, z, blocked, blockerId)
    }

    /** Convenience entry（单测/低频调用方）：原始 collider 列表，内部即时 [prepare]. */
    fun resolveHorizontal(
        fromX: Float,
        fromZ: Float,
        dx: Float,
        dz: Float,
        feetY: Float,
        bodyHeightM: Float,
        stepHeightM: Float,
        colliders: Collection<SceneCollider>,
        radiusM: Float = DEFAULT_BODY_RADIUS_M,
        selfId: String? = null,
        avatarCircles: Collection<AvatarCircle> = emptyList(),
    ): HorizontalResolve = resolveHorizontal(
        fromX, fromZ, dx, dz, feetY, bodyHeightM, stepHeightM,
        colliders.map { prepare(it) }, radiusM, selfId, avatarCircles,
    )

    /**
     * 圆-圆穿透（§4.3 步骤 1 尾，P1.5 多人）：两圆 XZ 距离 < 半径和 → 沿连线
     * 方向推开至半径和（法线 = self − other 归一，深度 = 半径和 − 距离）。
     * 严格不等号同 [circlePenetrationXz]：恰好贴在半径和上不穿透——对走双方
     * 各自解算到半径和的定点点住，不抖不漏（收敛性见 SceneCollisionMathTest
     * 对穿静止对）；圆心重合（同点 spawn 叠人）取 +X 方向，结果确定可测。
     * 动态圆无垂直带（单层房间语义），分楼层遮挡不在此层。
     */
    fun circleCirclePenetrationXz(
        px: Float,
        pz: Float,
        radiusM: Float,
        other: AvatarCircle,
    ): CollisionPushOut? {
        val dx = px - other.x
        val dz = pz - other.z
        val rSum = radiusM + other.radiusM
        val d2 = dx * dx + dz * dz
        if (d2 >= rSum * rSum) return null
        if (d2 <= 1e-12f) {
            // 圆心重合：距离 0，深度 = 半径和；方向取 +X（确定可测，对家下一帧
            // 会从对称方向解出 −X——同点叠人一帧内弹开成一条线）
            return CollisionPushOut(1f, 0f, rSum)
        }
        val d = sqrt(d2)
        return CollisionPushOut(dx / d, dz / d, rSum - d)
    }

    /**
     * 动态圆推离的归因 id（blockerId 走 WalkFinished→WalkInterrupted(BLOCKED)
     * 同一出口）：`avatar:<演员 id>`。sidecar collider id（§4.1）不含冒号，
     * 前缀形态与家具/墙归因天然可区分（「被别人挡住」vs「被家具挡住」）。
     */
    fun avatarBlockerId(avatarId: String): String = "avatar:$avatarId"

    /**
     * XZ 点是否落在棱柱足迹内（世界系，含边界——「足迹含点」的字面语义，
     * 与圆-OBB 推离的严格不等号不同：贴边采样算踩上）。局部变换与
     * [circlePenetrationXz] 同式（local = R(−yaw)·(p−center)）。
     */
    fun footprintContains(px: Float, pz: Float, p: PreparedCollider): Boolean {
        val c = p.collider
        val dx = px - c.x
        val dz = pz - c.z
        val lx = p.cosYaw * dx - p.sinYaw * dz
        val lz = p.sinYaw * dx + p.cosYaw * dz
        return lx >= -c.hx && lx <= c.hx && lz >= -c.hz && lz <= c.hz
    }

    /**
     * §4.3 步骤 2 地面高度场（P1 楼梯）：采样点处的可踩地面世界 y =
     * max{ top(c) : 足迹含点 ∧ top(c) ≤ feetY+stepHeight }，无候选 = [floorY]。
     * 床顶（超抬升域）天然出局——上床只能走交互链；地毯类低矮面若入库会是
     * 1-2cm 的微小抬升，无视觉影响。坑 11：y 语义全在世界系，footprint 的
     * yaw 变换与圆-OBB 同一套，VRM0/1 同套（Y-180 烘焙翻转在矩阵里，本层
     * 不感知）。
     */
    fun groundHeightAt(
        px: Float,
        pz: Float,
        feetY: Float,
        stepHeightM: Float,
        colliders: List<PreparedCollider>,
        floorY: Float,
    ): Float {
        var best = Float.NEGATIVE_INFINITY
        for (p in colliders) {
            val top = p.collider.y + p.collider.h
            if (top > feetY + stepHeightM) continue
            if (!footprintContains(px, pz, p)) continue
            if (top > best) best = top
        }
        return if (best == Float.NEGATIVE_INFINITY) floorY else best
    }

    /** Convenience entry（单测/低频调用方）：原始 collider 列表，内部即时 [prepare]. */
    fun groundHeightAt(
        px: Float,
        pz: Float,
        feetY: Float,
        stepHeightM: Float,
        colliders: Collection<SceneCollider>,
        floorY: Float,
    ): Float = groundHeightAt(
        px, pz, feetY, stepHeightM, colliders.map { prepare(it) }, floorY,
    )

    /**
     * colliders_debug 命中查询（§6，只读不改位）：点 XZ 圆与哪些「垂直区间相交」
     * 的棱柱相碰，返回全部命中者与穿透深度（=推离会有多深，供贴墙手感调参）。
     * 判定与 [resolveHorizontal] 完全同源（[verticalOverlap] + [circlePenetrationXz]），
     * 差别只在：resolve 每轮只推最深者并改写位置，本查询列出所有命中不改位。
     */
    fun hitsAt(
        px: Float,
        pz: Float,
        radiusM: Float,
        feetY: Float,
        bodyHeightM: Float,
        stepHeightM: Float,
        colliders: List<PreparedCollider>,
    ): List<CollisionHit> = buildList {
        for (p in colliders) {
            val c = p.collider
            if (!verticalOverlap(c, feetY, bodyHeightM, stepHeightM)) continue
            // broad-phase 同 resolve：世界 XZ AABB（膨胀 r）先筛掉远处棱柱
            if (abs(px - c.x) > p.broadHalfX + radiusM) continue
            if (abs(pz - c.z) > p.broadHalfZ + radiusM) continue
            val push = circlePenetrationXz(px, pz, radiusM, p) ?: continue
            add(CollisionHit(c.id, push.depthM))
        }
    }

    /** Convenience entry（单测/低频调用方）：原始 collider 列表，内部即时 [prepare]. */
    fun hitsAt(
        px: Float,
        pz: Float,
        radiusM: Float,
        feetY: Float,
        bodyHeightM: Float,
        stepHeightM: Float,
        colliders: Collection<SceneCollider>,
    ): List<CollisionHit> = hitsAt(
        px, pz, radiusM, feetY, bodyHeightM, stepHeightM, colliders.map { prepare(it) },
    )

    /**
     * autogen 扫描的启发式过滤（§4.2 路线 B，继承 §4.1 的豁免规则）——世界系
     * AABB 竖直棱柱化后逐条判定是否值得作为候选输出：
     * - **房间级大板剔除**：XZ 两轴半宽都 ≥ [SCAN_SLAB_MIN_HALF_M] 的超大板——
     *   地板/天花板（身高够不着/在脚下）与旧 FOREST_BACKDROP 类大背景板
     *   （22×19m 大 AABB 罩全房的教训，dream-bedroom §二坑 3）一并出局；
     *   墙有一个薄轴、家具两轴都小，不受影响。
     * - **体积 < [SCAN_MIN_VOLUME_M3] 忽略**：手柄/摆件类微道具棱柱化后无阻挡
     *   意义（§4.1「体积<阈值忽略」）。
     * 地毯类低矮满房间面**不在本过滤特判**：顶面落在 stepHeight 抬升域下,
     * 运行时 [verticalOverlap] 天然不挡（§4.3 要点）——标定层要删它靠人工。
     */
    fun isColliderCandidate(hx: Float, hz: Float, h: Float): Boolean =
        minOf(hx, hz) < SCAN_SLAB_MIN_HALF_M && hx * hz * h >= SCAN_MIN_VOLUME_M3

    /** 房间级大板阈值（半宽米）：dream_bedroom 地板/天花板半宽 ≈4.1m，墙最厚轴 0.45m。 */
    const val SCAN_SLAB_MIN_HALF_M = 2.5f

    /** 微体积阈值（m³，1L）：PROP_CONTROLLER 棱柱化 ≈0.007 低于它，小凳 0.02+ 保留。 */
    const val SCAN_MIN_VOLUME_M3 = 0.01f

    /**
     * §4.3 步骤 3b / §8.3 下行吸附窗（米）：feetY − ground ≤ 此值 → 落下吸附；
     * 超出 = 悬崖边缘（该帧水平分量归零，不做坠落/摔跤——没有对应动画）。
     * 0.35 ≈ 两级（0.16×2）+余量。
     */
    const val SNAP_DOWN_M = 0.35f

    /**
     * §8.2-2 楼梯限速的斜率阈值（无纲量，Δh/采样距）：台阶 0.16/0.28 级 ≈0.57、
     * 探针跨沿最坏 0.16/0.30 ≈0.53，常规坡道 ≤0.3——0.4 取中间，真机可调。
     * 超阈 → speed cap 到 walk 档、禁跑步（跑步上楼滑步露馅）。
     */
    const val STAIR_SLOPE = 0.4f

    /** [SceneCollisionWorld.isOnStairs] 的判定：采样两点高度差超阈即「在楼梯上」。 */
    fun isStairSlope(heightDeltaM: Float, probeDistanceM: Float): Boolean =
        abs(heightDeltaM) > STAIR_SLOPE * probeDistanceM
}

/**
 * §4.1 collider kind：只影响调试可视化与豁免策略，算法不区分（§4.1 注释原话）。
 */
internal enum class ColliderKind { WALL, FURNITURE, STEP, PROP }

/**
 * 竖直棱柱碰撞体（§4.1 schema，全字段）：XZ 截面（hx/hz，可 yawDeg 旋转）+
 * 垂直区间 [y, y+h]（y = 底面世界高）。数值是世界系（已含场景 placement）。
 * 顶面作可踩面的消费在 [groundHeightAt]（P1 地面高度场）；top 落在
 * stepHeight 抬升域内的棱柱同时不参与水平阻挡（[verticalOverlap]）——
 * 「台阶能上、床不能走上去」一个参数管两头。
 */
internal data class SceneCollider(
    val id: String,
    val kind: ColliderKind,
    /** 底面中心，世界系。 */
    val x: Float,
    val y: Float,
    val z: Float,
    /** XZ 半长/半宽（棱柱局部系，yaw 前）。 */
    val hx: Float,
    val hz: Float,
    /** 高：顶面 = y + h。 */
    val h: Float,
    /** 绕 Y 的朝向角（度）：局部 +Z 轴指向世界 (sin yaw, 0, cos yaw)。 */
    val yawDeg: Float = 0f,
)

/**
 * [SceneCollider] 的逐帧派生缓存：yaw 三角函数 + 世界 XZ broad-phase AABB
 * （旋转矩形的精确世界半宽）。由 [SceneCollisionWorld] 持有，attach/invalidate
 * 标脏、resolve 前惰性重建——照 SceneOcclusionController 的 worldAabbsDirty
 * 模式（:203-229 的 AABB 机器是 T4 autogen 才复用的，本层不依赖它）。
 */
internal class PreparedCollider(
    val collider: SceneCollider,
    val cosYaw: Float,
    val sinYaw: Float,
    /** 世界系 XZ AABB 半宽 = |cos|·hx + |sin|·hz。 */
    val broadHalfX: Float,
    /** 世界系 XZ AABB 半宽 = |sin|·hx + |cos|·hz。 */
    val broadHalfZ: Float,
)

/** 一次圆-OBB 穿透：沿最近面法线（世界系）的推离方向与穿透深度。 */
internal data class CollisionPushOut(
    val normalX: Float,
    val normalZ: Float,
    val depthM: Float,
)

/** [SceneCollisionMath.hitsAt] 的一行命中：挡路棱柱 id 与穿透深度（米）。 */
internal data class CollisionHit(
    val colliderId: String,
    val depthM: Float,
)

/**
 * [SceneCollisionMath.resolveHorizontal] 的结果。blocked = true 仅表示「本帧
 * 发生过推离」；blocked 判定的 N 帧「实际位移/指令位移 < 0.1」窗口在本文件的
 * [BlockedWalkWindow]（§4.3 步骤 3，渲染层逐帧喂账），朝向归因走
 * SoulLinkRenderer.rootHeadingRad 同一出口（坑 11），本层不回传朝向。
 */
internal data class HorizontalResolve(
    /** 修正后位置（世界系）——调用方直接写回 root。 */
    val x: Float,
    val z: Float,
    val blocked: Boolean,
    /** 本帧最后一次推离的 collider id（LLM 失败归因用）；未推离为 null。 */
    val colliderId: String? = null,
)

/**
 * [SceneCollisionWorld.resolveGrounded] 的结果 = [HorizontalResolve] 全字段 +
 * P1 地面吸附（§4.3 步骤 2/3a/3b）：[dy] 经写入点①的 `mat[13] += dy` 既有缝
 * 直写（写入点②只动 x/z 不动 y，两写入点无冲突）；[cliff] = 3b 悬崖——落深
 * 超 [SNAP_DOWN_M]，该帧水平分量已归零（x/z 回到 from）。blocked 语义不变：
 * 只描述「被棱柱推离」，悬崖停步由渲染层 blocked 窗口按位移比自然触发
 * （实际=0 连续积累），不另发归因。
 */
internal data class GroundedResolve(
    val x: Float,
    val z: Float,
    val blocked: Boolean,
    /** 本帧最后一次推离的 collider id；未推离为 null（悬崖帧也是 null）。 */
    val colliderId: String? = null,
    /** 本帧 y 吸附位移（米，世界系向上为正）——临界阻尼平滑后的增量。 */
    val dy: Float = 0f,
    /** 3b 悬崖：本帧水平分量已归零（x/z = from），y 不动。 */
    val cliff: Boolean = false,
)

/**
 * §4.3 步骤 3 的 blocked 判定窗口：「实际位移/指令位移 连续 N 帧 < 0.1」→
 * 碰撞挡路，渲染层 stopWalk + WalkInterrupted(BLOCKED) 归因（坑 8）。纯窗口
 * 计数器，零 Android 依赖——渲染层每帧把两个写入点（引擎产出 + 提取回灌）
 * 的指令/实际位移求和喂一次，单测直喂帧序列对拍。
 *
 * 位移比 = |本帧实际位移| / |本帧指令位移|：墙滑（切向分量足）比值高不算挡，
 * 正撞（法向被吃光）比值≈0 连续积累。帧三分类：
 * - 指令 < [MIN_COMMANDED_M]（起步 ease 头几帧/刹车尾/原地转）：不积累也不
 *   清零——零指令帧既不构成「被挡」证据，也不洗白已有积累（顶墙途中夹一帧
 *   零指令仍是连续挡）；
 * - 实际 < 指令×[BLOCKED_RATIO]：积累 1 帧，归因记本帧挡路者（blocked 的
 *   resolve 必有 colliderId，见 [HorizontalResolve]）；
 * - 其余（有实际进展）：清零——一帧走出来了就不是 blocked。
 * 触发即结算并自清（返回后窗口为空），调用方漏 reset 也不会连发两个停步。
 */
internal class BlockedWalkWindow(private val minStarvedFrames: Int = DEFAULT_MIN_FRAMES) {

    private var starvedStreak = 0
    private var lastBlockerId: String? = null

    /**
     * 喂一帧。指令/实际位移是世界 XZ 模长（米）；[colliderId] 是本帧
     * [HorizontalResolve.colliderId]。返回非 null = 连续 [minStarvedFrames] 帧
     * 被挡，值为最后挡路 collider 的归因，调用方应 stopWalk。
     */
    fun feed(commandedM: Float, actualM: Float, colliderId: String?): String? {
        if (commandedM < MIN_COMMANDED_M) return null
        if (actualM < commandedM * BLOCKED_RATIO) {
            starvedStreak++
            if (colliderId != null) lastBlockerId = colliderId
            if (starvedStreak < minStarvedFrames) return null
            val id = lastBlockerId
            reset()
            return id
        }
        reset()
        return null
    }

    /** 清窗（离场/触发后）：积累与归因一并作废。 */
    fun reset() {
        starvedStreak = 0
        lastBlockerId = null
    }

    companion object {
        /** 触发阈值：实际 < 指令×0.1 = 碰撞层吃掉 >90% 位移（§4.3 字面阈值）。 */
        private const val BLOCKED_RATIO = 0.1f

        /**
         * 零指令帧门（1mm/帧 ≈ 6cm/s@60fps）：ease 起步头几帧与刹车尾的指令
         * 位移在浮点噪声量级，比值无意义；也挡住 0/0。
         */
        private const val MIN_COMMANDED_M = 1e-3f

        /**
         * N=20：60fps ~0.33s / 30fps ~0.67s 内触发，远快于停滞看门狗的 5s 停滞
         * 超时——碰撞场景 blocked 恒先到，看门狗的 gait reload 重试（假重试）
         * 不空转；两条检测并存、靠「更快触发」互斥（SoulLinkRenderer）。
         */
        private const val DEFAULT_MIN_FRAMES = 20
    }
}

/**
 * 登阶/回落吸附的临界阻尼跟随器（§8.2-1，坑 10）：y 不瞬跳，向目标地面高
 * 临界阻尼逼近——级差被「迈过去」而不是「瞬移上去」（步态 hips 起伏照旧，
 * root y 只是跟随 groundHeight(x,z)）。坑 10 原文：**登阶吸附平滑频率别太高
 * ——台阶级差小、吸附过快=视觉高频抖动；8-10Hz 临界阻尼起步，真机调**。
 * 默认 [DEFAULT_NATURAL_FREQ_HZ]=9Hz（0.16m 级差 ~0.1s 落定，一步一个）。
 *
 * 纯 JVM 无依赖（照 [BlockedWalkWindow] 惯例），渲染层每帧喂目标地面高。
 * 积分用常值目标下的临界阻尼精确解（e(dt)=(e0+(v0+ω·e0)·dt)·e^(−ω·dt)）：
 * 无条件稳定，半隐式欧拉在大 dt×高 ω 下的发散不存在；临界阻尼（ζ=1）单调
 * 逼近零过冲。首帧无历史直接贴目标（初始化语义：第一走动帧的地面就是脚下
 * 地面，恒无视觉跳变）。
 */
internal class GroundSnapFollower(private val naturalFreqHz: Float = DEFAULT_NATURAL_FREQ_HZ) {

    /** NaN = 未初始化（首帧 [feed] 直接贴目标）。 */
    private var y = Float.NaN
    private var velocity = 0f

    /** 当前跟随位置（世界系 y）——外部位移脱钩检测（重基线）用。 */
    val currentY: Float get() = y

    /**
     * 喂一帧：向 [targetY]（本帧采样地面高）临界阻尼逼近，返回新 y。
     * [dtSeconds] 钳到 [MAX_DT_SECONDS]——长暂停（切后台）后不一步跨过大时间。
     */
    fun feed(targetY: Float, dtSeconds: Float): Float {
        if (y.isNaN()) {
            y = targetY
            velocity = 0f
            return y
        }
        val dt = dtSeconds.coerceIn(0f, MAX_DT_SECONDS)
        val omega = TWO_PI * naturalFreqHz
        val decay = exp(-omega * dt)
        val e0 = y - targetY
        val b = velocity + omega * e0
        y = targetY + (e0 + b * dt) * decay
        velocity = (velocity - omega * b * dt) * decay
        return y
    }

    /** 重置基线（传送/悬崖驻停/重挂 sidecar）：位置贴 [newY]、速度清零。 */
    fun reset(newY: Float) {
        y = newY
        velocity = 0f
    }

    companion object {
        /** 坑 10：8-10Hz 临界阻尼起步——9 取中，真机眼验调。 */
        private const val DEFAULT_NATURAL_FREQ_HZ = 9f

        /** 单帧积分上限（50ms = 20fps）：低于此帧率的帧不叠加吸附步长。 */
        private const val MAX_DT_SECONDS = 0.05f

        private val TWO_PI = (2.0 * Math.PI).toFloat()
    }
}
