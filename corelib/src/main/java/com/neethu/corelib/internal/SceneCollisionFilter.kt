package com.neethu.corelib.internal

/**
 * 逐帧碰撞过滤组件（docs/collision-feasibility.md §4.2 + §10 坑 12 原文物化）：
 * 把 updateLocomotion 双写入点的「resolve + 豁免直通 + 修正位移回写」从单人
 * SoulLinkRenderer 抽出来，多人 AvatarRuntime（stage 侧 updateLocomotion 是
 * 单人的逐行镜像实现，见 AvatarRuntime.kt:412/:830）镜像接入同一份——别复制
 * 粘贴第二份（坑 41「session 重建僵尸 collector」同族教训：复制品各自演化，
 * 修一处漏一处）。
 *
 * 两个 renderer 只做两件事：
 *  1. **挂接**——场景 colliders sidecar（世界系标定）进 [world]：单人走
 *     loadScene/removeScene/applyScenePlacement（attach/清空/invalidate），
 *     多人走 AvatarRuntime 的镜像挂接缝；纯 stage 无场景挂接 = 空 world
 *     恒等直通（SceneCollisionWorld 对空表/关开关的恒等语义，P0 行为不变）。
 *  2. **豁免喂入**（坑 4，挂起条件两边逐一对齐）——
 *     - 定姿（POSE_ACTIVE）：单人喂 contactPose.isActive；stage 无交互链
 *       定姿（ContactPose 是单人渲染器机制），结构性无此挂起条件；
 *     - hips 拖拽中：两边喂 hipsDragOffset 非 0（起步 startWalk 清账同款，
 *       非 0 = 走动中正在拖，合法瞬移不 resolve）；
 *     - spawn 落点 / 程序位移（moveAvatar）/ 根直写拖拽：不经 updateLocomotion
 *       写入点，天然豁免零代码。
 *
 * 坑 3（双写入点都要滤）：[filterRootMotion] 的 grounded 参数区分两写入点——
 * true = 写入点①（引擎产出，§4.3 全帧：水平推离 + 地面吸附 dy + 悬崖归零），
 * false = 写入点②（方案 C 提取回灌，只动 x/z）。只滤①的话提取步态模式
 * （跑步/默认步态就是提取模式！）照样穿模。
 *
 * 零 Filament 依赖：收 root 矩阵快照只读平移列（[12]/[13]/[14]），数学全在
 * [SceneCollisionMath]（世界系，坑 11：VRM0 的 Y-180 翻转烘在矩阵旋转列里，
 * 不进本组件），JVM 可对拍。
 */
internal class SceneCollisionFilter(
    /** 数据半（挂接/调试面）：collider 清单、floorY/stepHeight、开关、快照族。 */
    val world: SceneCollisionWorld = SceneCollisionWorld(),
) {
    companion object {
        /**
         * 碰撞可动带上沿（米）：collider [y, y+h] 与 [feetY+stepHeight,
         * feetY+此值] 相交才参与阻挡。1.5m 覆盖墙（h=2.6 自底面起）与家具
         * （床顶 0.55），天花板类（y 在头顶之上）不参与水平阻挡（§4.1
         * 「不放天花板」）。
         */
        const val DEFAULT_BODY_HEIGHT_M = 1.5f
    }

    /** 碰撞可动带上沿（两边同值；挂接方标定有差异时覆写）。 */
    var bodyHeightM: Float = DEFAULT_BODY_HEIGHT_M

    /**
     * 统一入口：root 矩阵快照 + 本写入点建议位移 → 修正位移。
     *
     * @param mat       root 矩阵快照（本帧、建议位移加进去之前；只读平移列，
     *                  旋转列不消费）。grounded 帧的 feetY = 平移 y + [dy]
     *                  （§4.3 proposed 先行：吸附/登阶采样用位移后的提议高度）。
     * @param dx        本写入点建议水平位移（米）。
     * @param dy        本写入点建议垂直位移（米；写入点②传 0）。
     * @param dz        本写入点建议水平位移（米）。
     * @param suspended 豁免喂入（坑 4）：true = 合法瞬移，位移原样通过、
     *                  blocked 恒 false、位移比账本按「实际=指令」记（blocked
     *                  窗口天然清零）；吸附基座不触碰，恢复后由
     *                  SceneCollisionWorld 的重基线自愈吸收挂起期间的传送。
     * @param grounded  写入点① = true（§4.3 全帧，产出吸附 dy/悬崖归零）；
     *                  写入点② = false（只动 x/z，y 原样——提取步进的落点 y
     *                  由下一帧写入点①在同点采样补齐，一帧滞后被吸附平滑吸收）。
     * @param dtSeconds 只进地面吸附积分（grounded=false 时忽略）。
     * @param selfId    本体演员 id（P1.5 多人，AvatarRuntime.id）：动态圆注册
     *                  表含舞台全体演员，resolve 据此跳过自己的圆——单人路径
     *                  缺省 null 不受影响。
     */
    fun filterRootMotion(
        mat: FloatArray,
        dx: Float,
        dy: Float,
        dz: Float,
        suspended: Boolean,
        grounded: Boolean,
        dtSeconds: Float = 0f,
        selfId: String? = null,
    ): FilteredRootMotion {
        val fromX = mat[12]
        val fromY = mat[13]
        val fromZ = mat[14]
        val feetY = fromY + dy
        if (suspended) {
            // 坑 4 豁免帧：合法瞬移原样通过（否则会把躺平在床上的人推下床）
            return FilteredRootMotion(
                fromX + dx, feetY, fromZ + dz,
                actualDx = dx, actualDz = dz,
                blocked = false, colliderId = null,
            )
        }
        return if (grounded) {
            val r = world.resolveGrounded(
                fromX, fromZ, dx, dz, feetY, bodyHeightM, dtSeconds,
                selfId = selfId,
            )
            FilteredRootMotion(
                r.x, feetY + r.dy, r.z,
                actualDx = r.x - fromX, actualDz = r.z - fromZ,
                blocked = r.blocked, colliderId = r.colliderId, cliff = r.cliff,
            )
        } else {
            val r = world.resolveHorizontal(
                fromX, fromZ, dx, dz, feetY, bodyHeightM, selfId = selfId,
            )
            FilteredRootMotion(
                r.x, fromY, r.z,
                actualDx = r.x - fromX, actualDz = r.z - fromZ,
                blocked = r.blocked, colliderId = r.colliderId,
            )
        }
    }
}

/**
 * [SceneCollisionFilter.filterRootMotion] 的结果：修正后 root 平移（调用方写
 * 回矩阵平移列后自己 setTransform）+ blocked 窗口账本（§4.3 步骤 3 的指令/
 * 实际位移记账归渲染层——实际=修正后−from，豁免帧=指令）+ 推离归因。
 */
internal data class FilteredRootMotion(
    /** 修正后 root 平移（世界系）。写入点②的 y = 快照原值（只动 x/z）。 */
    val x: Float,
    val y: Float,
    val z: Float,
    /** 本写入点实际水平位移（米）：blocked 窗口的「实际」账本。 */
    val actualDx: Float,
    val actualDz: Float,
    /** 本帧发生推离（豁免帧恒 false）。 */
    val blocked: Boolean,
    /** 本帧最后挡路 collider id（归因用）；未推离为 null。 */
    val colliderId: String?,
    /** 3b 悬崖帧（grounded 专用）：落深超吸附窗，水平分量已归零（x/z 回 from）。 */
    val cliff: Boolean = false,
)
