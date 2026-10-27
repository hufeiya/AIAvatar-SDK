package com.neethu.orchestrator.locomotion

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * 栅格寻路（期 P1《楼梯+寻路》§7.1）：[NavigationGrid] 上 A*（8 邻接、禁切
 * 角、octile 启发）求可走格链，再视线拉直（string-pulling，格网 raycast）成
 * 折线——waypoints 逐段喂 [LocomotionDriver] 的既有多段腿（pendingLegs 装填
 * /onWalkFinished 续腿零改动），调度层无感知；寻路器只是更聪明的
 * [WaypointRouter]（BFS 换 A*，语义层 waypoint 图保留：有图走图、无图走栅格）。
 *
 * 坑 7（§10 原文物化）：**A* 不进渲染线程**——寻路在调用方协程算（毫秒级但
 * 没必要占帧），渲染线程只读结果（startWalk 指令）；栅格缓存随场景 attach
 * 重建（照 occlusion AABB 缓存失效模式，SoulLinkRenderer.kt:2032 同款）。
 * 本对象纯函数零状态，线程归属由调用方决定。
 *
 * 语义（§7.1 / 坑 9 尾）：**bounds 内必可达（barring colliders）**——可走目
 * 标格恒有路径；判不可达仅当目标出 bounds、目标格被膨胀足迹盖住（不可踩，
 * 坑 5 目标点探针同语义）或栅格被 colliders 连通性切断。不可达时调用方回落
 * 两点直线，运行时 P0 碰撞层推离 → blocked 归因链（WalkInterrupted(BLOCKED)）
 * 兜底，不新增 Outcome 值。手柄通道不寻路（纯墙滑，§7.2）。
 */
object PathPlanner {

    /** 折线一个途经点（世界系 XZ）。 */
    data class Waypoint(val x: Float, val z: Float)

    /**
     * 规划产物：[waypoints] 依次逐段走，末点恒为**精确目标坐标**（拉直保真
     * ——终段落目标本身而非目标格心，防半格级对位漂移）；无遮挡时只含目标
     * 一点（退化为两点直线）。
     */
    data class PathPlan(val waypoints: List<Waypoint>)

    /**
     * 从 (fromX, fromZ) 规划到 (toX, toZ)。返回 null = 不可达（目标出
     * bounds / 目标格被膨胀足迹盖住 / A* 无路）；起点被膨胀足迹盖住（贴墙
     * 站）先向外吸附最近可走格再规划。
     */
    fun plan(
        grid: NavigationGrid,
        fromX: Float,
        fromZ: Float,
        toX: Float,
        toZ: Float,
    ): PathPlan? {
        val startCell = grid.cellAt(fromX, fromZ) ?: return null
        val goalCell = grid.cellAt(toX, toZ) ?: return null
        if (!grid.isWalkable(goalCell)) return null
        val start = if (grid.isWalkable(startCell)) {
            startCell
        } else {
            grid.nearestWalkable(startCell) ?: return null
        }
        if (start == goalCell) return PathPlan(listOf(Waypoint(toX, toZ)))

        val cells = aStar(grid, start, goalCell) ?: return null
        val pulled = straighten(grid, cells)
        val waypoints = mutableListOf<Waypoint>()
        // 拐点取格心；起点格与目标格不落点——目标以精确坐标收尾
        for (i in 1 until pulled.size - 1) {
            waypoints.add(Waypoint(grid.centerX(pulled[i].col), grid.centerZ(pulled[i].row)))
        }
        waypoints.add(Waypoint(toX, toZ))
        return PathPlan(waypoints)
    }

    /**
     * 8 邻接 A*：直行代价 1、斜行 √2（octile 启发可采）；斜行要求两个正交
     * 邻格都可走（禁切角——不给贴角轨迹留穿柱缝）。邻接方向顺序固定，同 f
     * 展开次序确定（对拍可复现）。
     */
    private fun aStar(
        grid: NavigationGrid,
        start: NavigationGrid.Cell,
        goal: NavigationGrid.Cell,
    ): List<NavigationGrid.Cell>? {
        val cols = grid.cols
        val total = cols * grid.rows
        val g = FloatArray(total) { Float.POSITIVE_INFINITY }
        val parent = IntArray(total) { -1 }
        val closed = BooleanArray(total)
        val open = PriorityQueue<Pair<Float, Int>>(total, compareBy { it.first })
        val goalIdx = goal.row * cols + goal.col
        val startIdx = start.row * cols + start.col
        g[startIdx] = 0f
        open.add(octile(start, goal) to startIdx)
        val dirs = arrayOf(
            intArrayOf(0, -1), intArrayOf(1, 0), intArrayOf(0, 1), intArrayOf(-1, 0),
            intArrayOf(1, -1), intArrayOf(1, 1), intArrayOf(-1, 1), intArrayOf(-1, -1),
        )
        while (open.isNotEmpty()) {
            val cur = open.poll().second
            if (cur == goalIdx) break
            if (closed[cur]) continue
            closed[cur] = true
            val ccol = cur % cols
            val crow = cur / cols
            for (d in dirs) {
                val ncol = ccol + d[0]
                val nrow = crow + d[1]
                if (ncol < 0 || ncol >= cols || nrow < 0 || nrow >= grid.rows) continue
                val nIdx = nrow * cols + ncol
                if (closed[nIdx] || !grid.isWalkable(NavigationGrid.Cell(ncol, nrow))) continue
                val diagonal = d[0] != 0 && d[1] != 0
                if (diagonal &&
                    (
                        !grid.isWalkable(NavigationGrid.Cell(ccol + d[0], crow)) ||
                            !grid.isWalkable(NavigationGrid.Cell(ccol, crow + d[1]))
                        )
                ) {
                    continue // 禁切角
                }
                val ng = g[cur] + if (diagonal) SQRT2 else 1f
                if (ng < g[nIdx]) {
                    g[nIdx] = ng
                    parent[nIdx] = cur
                    open.add(ng + octile(NavigationGrid.Cell(ncol, nrow), goal) to nIdx)
                }
            }
        }
        if (g[goalIdx] == Float.POSITIVE_INFINITY) return null
        val path = mutableListOf<NavigationGrid.Cell>()
        var idx = goalIdx
        while (idx != -1) {
            path.add(NavigationGrid.Cell(idx % cols, idx / cols))
            idx = parent[idx]
        }
        path.reverse()
        return path
    }

    /** octile 启发（8 邻接下的可采下界）：直行格数 + 斜行修正。 */
    private fun octile(a: NavigationGrid.Cell, b: NavigationGrid.Cell): Float {
        val dx = abs(a.col - b.col).toFloat()
        val dz = abs(a.row - b.row).toFloat()
        return (dx + dz) + (SQRT2 - 2f) * minOf(dx, dz)
    }

    /**
     * 视线拉直（string-pulling）：从段首贪心取最远可视格，把格链缩成拐点链
     * ——每段内部格网视线可达，段数 ≤ 原拐角数；直线可达时整链缩成一段。
     */
    private fun straighten(grid: NavigationGrid, cells: List<NavigationGrid.Cell>): List<NavigationGrid.Cell> {
        if (cells.size <= 2) return cells
        val out = mutableListOf(cells.first())
        var i = 0
        while (i < cells.size - 1) {
            var j = i + 1
            for (k in i + 2 until cells.size) {
                if (!grid.lineOfSight(cells[i], cells[k])) break
                j = k
            }
            out.add(cells[j])
            i = j
        }
        return out
    }

    private val SQRT2 = sqrt(2f)
}
