package com.neethu.orchestrator.locomotion

import com.neethu.corelib.CollisionField
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 占据栅格（期 P1《楼梯+寻路》§7.1）：把 [CollisionField] 烘成场景 bounds 内
 * [DEFAULT_CELL_SIZE_M] 米方格的可走位图——dream_bedroom（7.3×6.3m）约
 * 49×42 格，毫秒级生成，千格级 A* 同量级。纯 JVM 零依赖（与
 * [WaypointRouter] 同惯例），数据来自纯数据快照，不触碰 Filament 与 corelib
 * internal 类型。
 *
 * 可走判定（格心圆 vs 膨胀足迹，与运行时碰撞同语义 §4.3）：
 * - 格心圆（半径 [avatarRadiusM]，dream3_metadata 标定的路径检查半径 0.22m）
 *   不与任何阻挡棱柱足迹相交——圆-OBB 局部变换与 corelib SceneCollisionMath
 *   同式，规划出的折线天然走在运行时推离半径之外；
 * - **楼梯区放行**：`climbable`（kind STEP）棱柱不进阻挡——级差 ≤ stepHeight
 *   的可达性由运行时逐帧地面高度场（T1 groundHeightAt 的抬升域）消化，栅格
 *   只负责不把楼梯当墙绕；
 * - 顶面在登阶抬升域内（topY ≤ floorY+stepHeight）的低矮棱柱不挡路、baseY
 *   抬过身体带（baseY ≥ floorY+bodyHeight）的悬空棱柱不挡路——垂直带过滤与
 *   运行时 verticalOverlap 同式（feetY 取栅格基准 floorY）。
 *
 * 手柄通道不寻路（纯墙滑，§7.2），栅格只服务 AI 锚点/坐标走动。
 */
class NavigationGrid(
    field: CollisionField,
    /** 格边长（米）。 */
    private val cellSizeM: Float = DEFAULT_CELL_SIZE_M,
    /** 规划用身体半径（米）——足迹膨胀量。 */
    private val avatarRadiusM: Float = AVATAR_RADIUS_M,
    /** 垂直带身体高（米），与渲染层 collisionBodyHeightM 同值。 */
    private val bodyHeightM: Float = DEFAULT_BODY_HEIGHT_M,
) {

    /** 栅格覆盖的行走边界（纯数据快照必带——null bounds 的场景不建栅格）。 */
    private val bounds = requireNotNull(field.bounds) {
        "CollisionField.bounds is null — grid needs calibrated walk bounds"
    }

    val minX: Float = bounds.minX
    val minZ: Float = bounds.minZ

    /** 格列/行数（bounds 不整除时向上取整，末行/列以格心为判定锚）。 */
    val cols: Int = maxOf(1, ceil((bounds.maxX - bounds.minX) / cellSizeM).toInt())
    val rows: Int = maxOf(1, ceil((bounds.maxZ - bounds.minZ) / cellSizeM).toInt())

    private val walkable: BooleanArray

    init {
        // 垂直带 + 楼梯豁免预过滤出阻挡棱柱，再逐格圆-OBB 判定（格数×棱柱数
        // 千级乘积，一次烘焙换 A*/LOS 的 O(1) 查格）
        val blocking = field.rects
            .filter { r ->
                !r.climbable &&
                    r.topY > field.floorY + field.stepHeightM &&
                    r.baseY < field.floorY + bodyHeightM
            }
            .map { r ->
                val rad = Math.toRadians(r.yawDeg.toDouble())
                PreparedRect(
                    r.x, r.z, r.hx, r.hz,
                    cos(rad).toFloat(), sin(rad).toFloat(),
                )
            }
        walkable = BooleanArray(cols * rows)
        for (row in 0 until rows) {
            for (col in 0 until cols) {
                val cx = centerX(col)
                val cz = centerZ(row)
                walkable[row * cols + col] = blocking.none { penetrates(cx, cz, it) }
            }
        }
    }

    /** 栅格上一格（列/行）。 */
    data class Cell(val col: Int, val row: Int)

    /** 世界点 → 格；bounds 外返回 null（不可走，不 clamp——越界目标=不可达）。 */
    fun cellAt(x: Float, z: Float): Cell? {
        val col = floor((x - minX) / cellSizeM).toInt()
        val row = floor((z - minZ) / cellSizeM).toInt()
        if (col < 0 || col >= cols || row < 0 || row >= rows) return null
        return Cell(col, row)
    }

    fun isWalkable(cell: Cell): Boolean =
        cell.col in 0 until cols && cell.row in 0 until rows &&
            walkable[cell.row * cols + cell.col]

    /** 格心世界坐标（折线拐点落点）。 */
    fun centerX(col: Int): Float = minX + (col + 0.5f) * cellSizeM

    /** 格心世界坐标（折线拐点落点）。 */
    fun centerZ(row: Int): Float = minZ + (row + 0.5f) * cellSizeM

    /**
     * 距 [from] 最近的可走格（Chebyshev 环搜，最远 [maxRadiusCells] 格）：
     * 起点圆与膨胀足迹相交（贴墙/贴柜站）时把规划起点吸附出来；吸不出来 =
     * 起点被困死，调用方按不可达处理。
     */
    fun nearestWalkable(from: Cell, maxRadiusCells: Int = DEFAULT_SNAP_RADIUS_CELLS): Cell? {
        if (isWalkable(from)) return from
        for (radius in 1..maxRadiusCells) {
            for (dcol in -radius..radius) {
                for (drow in -radius..radius) {
                    if (maxOf(abs(dcol), abs(drow)) != radius) continue // 只扫当前环
                    val c = Cell(from.col + dcol, from.row + drow)
                    if (isWalkable(c)) return c
                }
            }
        }
        return null
    }

    /** 格心到格心的视线（弦拉直用），见 [lineOfSight]。 */
    fun lineOfSight(a: Cell, b: Cell): Boolean =
        lineOfSight(centerX(a.col), centerZ(a.row), centerX(b.col), centerZ(b.row))

    /**
     * 两世界点间的栅格视线（string-pulling 的放行判据）：沿线每半格采样一
     * 点，落格必须可走。采样步长取半格——阻挡区经半径膨胀后最小厚度 ≈ 2r
     * （0.44m）≫ 半格，采样不会隧穿。任一端点出 bounds = 无视线。
     */
    fun lineOfSight(x0: Float, z0: Float, x1: Float, z1: Float): Boolean {
        val dx = x1 - x0
        val dz = z1 - z0
        val dist = sqrt(dx * dx + dz * dz)
        val steps = ceil(dist / (cellSizeM * 0.5f)).toInt().coerceAtLeast(1)
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val cell = cellAt(x0 + dx * t, z0 + dz * t) ?: return false
            if (!isWalkable(cell)) return false
        }
        return true
    }

    /** 圆心 (px,pz)、半径 [avatarRadiusM] 的圆是否戳进膨胀足迹（圆-OBB 同式）。 */
    private fun penetrates(px: Float, pz: Float, r: PreparedRect): Boolean {
        // world → 棱柱局部，变换与 SceneCollisionMath.circlePenetrationXz 同式
        // （语义对齐：栅格判定阻挡 ⇔ 运行时同点会推离）
        val dx = px - r.x
        val dz = pz - r.z
        val lx = r.cosYaw * dx - r.sinYaw * dz
        val lz = r.sinYaw * dx + r.cosYaw * dz
        val qx = lx.coerceIn(-r.hx, r.hx)
        val qz = lz.coerceIn(-r.hz, r.hz)
        val ex = lx - qx
        val ez = lz - qz
        return ex * ex + ez * ez < avatarRadiusM * avatarRadiusM
    }

    /** 预烘焙 yaw 三角函数的阻挡矩形（照 SceneCollisionWorld.PreparedCollider 惯例）。 */
    private class PreparedRect(
        val x: Float,
        val z: Float,
        val hx: Float,
        val hz: Float,
        val cosYaw: Float,
        val sinYaw: Float,
    )

    companion object {
        /** §7.1 栅格精度：dream_bedroom（7.3×6.3m）≈49×42 格，毫秒级。 */
        const val DEFAULT_CELL_SIZE_M = 0.15f

        /** 路径检查半径（dream3_metadata 标定：家具足迹 XZ 各向扩张 0.22m 检查）。 */
        const val AVATAR_RADIUS_M = 0.22f

        /** 垂直带身体高，与渲染层 collisionBodyHeightM 同值。 */
        const val DEFAULT_BODY_HEIGHT_M = 1.5f

        /** 起点吸附半径（格）：贴墙站的规划起点向外找可走格的最远距离。 */
        const val DEFAULT_SNAP_RADIUS_CELLS = 8
    }
}
