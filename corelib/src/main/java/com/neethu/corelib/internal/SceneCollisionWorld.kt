package com.neethu.corelib.internal

import com.neethu.corelib.CollisionField
import com.neethu.corelib.WalkBounds
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Scene collision world (docs/collision-feasibility.md §4.2): the injected
 * pure-data half of the collision layer — collider list + floorY/stepHeight,
 * zero Filament awareness（纯注入，JVM 可对拍）. Filament gluing（双写入点
 * 拦截、blocked 事件归因）在渲染层；T4 autogen 扫描（坑 1/2）复用
 * SceneOcclusionController 的 AABB 机器产候选（scanRenderableWorldAabbs），
 * 本类只消费标定后的 colliders.json，不依赖它。
 *
 * 缓存失效照 occlusion 模式：[attach] 换数据 + 标脏，场景 placement 变更后
 * [invalidate]，逐帧入口前惰性重建派生缓存（yaw 三角函数 + broad-phase
 * AABB，见 [PreparedCollider]）——对应 SceneOcclusionController 的
 * worldAabbsDirty / invalidateWorldAabbs。collider 数值是世界系：placement
 * 变了要走 re-attach 换重投影后的数据，invalidate 只重建派生缓存不搬数据。
 *
 * P1 楼梯（§4.3 步骤 2/3a/3b、§8）：[resolveGrounded] 是写入点①的全帧入口
 * （水平推离 → 修正后 XZ 采样地面 → 登阶/回落吸附/悬崖归零），吸附平滑
 * （[GroundSnapFollower]，坑 10）由本类持有；写入点②（方案 C 提取回灌）
 * 继续走 [resolveHorizontal] 只动 x/z。
 *
 * P1.5 多人（§4.3 步骤 1 尾）：其他 avatar 作为动态圆进 [avatarCircles]
 * （舞台全体演员共享同一份 [SceneAvatarCircles]，每帧由各 runtime 上报位置），
 * 推离候选集在棱柱之外并入圆-圆（推开至半径和，[SceneCollisionMath.
 * circleCirclePenetrationXz]）——无 sidecar 的纯多人场景圆分离照常工作
 * （地面场保持惰性，floorY 缺省值不可信的纪律不变）。
 */
internal class SceneCollisionWorld {

    companion object {
        /**
         * §4.1 默认登阶阈值 0.25m：台阶 0.16 ≤ 0.25 进抬升域（P1 自动登阶、
         * P0 不挡路），床 0.55 > 0.25 参与阻挡（上床必须走交互链）——一个
         * 参数同时解决「台阶能上、床不能走上去」（§4.3 要点）。
         */
        const val DEFAULT_STEP_HEIGHT_M = 0.25f

        /**
         * §8.2-2 斜率探针步长（米）：isOnStairs 沿朝向前方此距离采样第二点，
         * 两点高度差/距离 = 地面斜率。0.3m ≈ 半个步幅，跨一个台阶沿必然命中。
         */
        const val STAIR_PROBE_M = 0.3f

        /**
         * 吸附基座脱钩门（米）：|follower.y − feetY| 超此值 = root 被外部改写
         * （spawn 落点/定姿恢复/hips 拖拽，均不经写入点①）→ 重置基座，传送帧
         * 零吸附。1mm 吸收 mat[13]+=dy 回路的浮点噪声；传送位移 ≥cm 级。
         */
        const val GROUND_REBASE_EPS_M = 1e-3f
    }

    /** 主开关（照 SceneOcclusionController.enabled，ai_cmd colliders 开关落点）：
     *  关闭 = resolve 退化为恒等（位移原样通过）。 */
    @Volatile
    var enabled: Boolean = true

    /** 场景地板世界 y（§4.1 显式进 sidecar——坑 6：别从 offset 推算）。
     *  P1 地面高度场的无棱柱回落值（[SceneCollisionMath.groundHeightAt]）。 */
    var floorY: Float = 0f
        private set

    /** 登阶阈值（场景可覆盖，§4.1）。 */
    var stepHeightM: Float = DEFAULT_STEP_HEIGHT_M
        private set

    private var source: List<SceneCollider> = emptyList()
    private var prepared: List<PreparedCollider> = emptyList()
    private var preparedDirty = true

    /**
     * 多人动态圆注册表（P1.5 圆-圆分离）：舞台全体演员共享同一份（Stage 持有，
     * AvatarRuntime 逐帧上报自身位置），单人路径恒 null。null/空表 = 无分离，
     * resolve 退化为既有棱柱语义。
     */
    var avatarCircles: SceneAvatarCircles? = null

    /** P1 吸附平滑（坑 10）——渲染层不持有，随 [attach] 生命周期走。 */
    private val groundFollower = GroundSnapFollower()

    /** 当前 collider 数（诊断）。 */
    val colliderCount: Int get() = source.size

    /** 当前 collider id 列表（ai_cmd colliders 调试族用）。 */
    fun colliderIds(): List<String> = source.map { it.id }

    /** 当前 collider 快照（ai_cmd colliders 列表：id/kind/footprint 全字段）。 */
    fun colliderSnapshot(): List<SceneCollider> = source.toList()

    /**
     * 纯数据碰撞场快照（期 P1《楼梯+寻路》跨模块缝）：collider 清单 + 地面
     * 上下文 + 行走边界投影成公开 [CollisionField]，经 AvatarController.
     * getCollisionField 门面出模块——orchestrator 的寻路层看不见 Kotlin
     * internal 类型，只消费这份数据，不触碰 Filament。STEP 棱柱投影成
     * climbable（栅格放行，逐帧地面高度场管登阶）。照 occlusion 模式：attach
     * 换数据后本快照内容随之变化（data class 等值检查落空 → 消费方重建栅格）。
     */
    fun collisionFieldSnapshot(bounds: WalkBounds?): CollisionField = CollisionField(
        bounds = bounds,
        floorY = floorY,
        stepHeightM = stepHeightM,
        rects = source.map {
            CollisionField.Rect(
                id = it.id,
                x = it.x,
                z = it.z,
                hx = it.hx,
                hz = it.hz,
                yawDeg = it.yawDeg,
                baseY = it.y,
                topY = it.y + it.h,
                climbable = it.kind == ColliderKind.STEP,
            )
        },
    )

    /**
     * Attach a freshly parsed colliders sidecar（照 occlusion attach：换数据 +
     * 标脏）。[colliders] 数值为世界系；[floorY] / [stepHeightM] 见 §4.1。
     */
    fun attach(
        colliders: List<SceneCollider>,
        floorY: Float,
        stepHeightM: Float = DEFAULT_STEP_HEIGHT_M,
    ) {
        source = colliders
        this.floorY = floorY
        this.stepHeightM = stepHeightM
        preparedDirty = true
    }

    /** 场景 placement 变更后失效（照 SceneOcclusionController.invalidateWorldAabbs）。 */
    fun invalidate() {
        preparedDirty = true
    }

    /** 惰性重建派生缓存（attach/invalidate 标脏后第一笔逐帧入口消费）。 */
    private fun ensurePrepared() {
        if (preparedDirty) {
            prepared = source.map { SceneCollisionMath.prepare(it) }
            preparedDirty = false
        }
    }

    /**
     * §4.3 步骤 1：水平推离 + 墙滑 + 圆-圆分离（数学在 [SceneCollisionMath]）。
     * [feetY] 是当前脚底世界高（权威 root 读数），[bodyHeightM] 定可动带上沿；
     * [selfId] = 本体演员 id（自己的动态圆不参与自推，P1.5）。不动 y——写入点②
     * （方案 C 提取回灌，只动 x/z）与单测专用；写入点①的全帧入口（含 P1 地面
     * 吸附）是 [resolveGrounded]。
     */
    fun resolveHorizontal(
        fromX: Float,
        fromZ: Float,
        dx: Float,
        dz: Float,
        feetY: Float,
        bodyHeightM: Float,
        radiusM: Float = SceneCollisionMath.DEFAULT_BODY_RADIUS_M,
        selfId: String? = null,
    ): HorizontalResolve {
        if (!enabled) {
            return HorizontalResolve(fromX + dx, fromZ + dz, blocked = false)
        }
        ensurePrepared()
        return SceneCollisionMath.resolveHorizontal(
            fromX, fromZ, dx, dz, feetY, bodyHeightM, stepHeightM, prepared, radiusM,
            selfId, avatarCircles?.peers() ?: emptyList(),
        )
    }

    /**
     * §4.3 全帧（P1 楼梯，写入点①专用）：步骤 1 水平推离+墙滑 → 步骤 2 在
     * **水平修正后的 XZ** 采样地面高度（横移后才采样，采样点=修正后位置）
     * → 3a 上升登阶 / 3b 窗内回落吸附，都经 [GroundSnapFollower] 临界阻尼
     * 平滑（坑 10）；落深超 [SceneCollisionMath.SNAP_DOWN_M] = 悬崖，该帧水平
     * 分量归零（x/z 回到 from，y 不动）。返回的 [GroundedResolve.dy] 由渲染层
     * 经写入点①的 `mat[13] += dy` 既有缝直写。
     *
     * 吸附基座自愈：|follower.y − feetY| > [GROUND_REBASE_EPS_M] 视为外部传送
     * （spawn/定姿恢复/拖拽直写 root，不经本缝）→ 先重置到 feetY，传送帧
     * 零吸附（否则弹簧会把人从旧高度「滑」向新高度）。悬崖帧同样重置驻停。
     *
     * 开关关闭或未挂 sidecar = 恒等（dy 恒 0、永不悬崖——floorY 缺省 0 不可
     * 信，缺 sidecar 的场景不得发射 y，P0 行为逐字节保持）。[dtSeconds] 只
     * 进吸附积分；rise 超 stepHeight 的病态（root 低于 floorY 一步以上，标定
     * 错位）不吸附不发射，原地保持（§4.3 3a 的字面窗口 (0, stepHeight]）。
     */
    fun resolveGrounded(
        fromX: Float,
        fromZ: Float,
        dx: Float,
        dz: Float,
        feetY: Float,
        bodyHeightM: Float,
        dtSeconds: Float,
        radiusM: Float = SceneCollisionMath.DEFAULT_BODY_RADIUS_M,
        selfId: String? = null,
    ): GroundedResolve {
        val circles = avatarCircles
        if (!enabled || (source.isEmpty() && circles?.hasPeersExcept(selfId) != true)) {
            groundFollower.reset(feetY)
            return GroundedResolve(fromX + dx, fromZ + dz, blocked = false)
        }
        ensurePrepared()
        val horizontal = SceneCollisionMath.resolveHorizontal(
            fromX, fromZ, dx, dz, feetY, bodyHeightM, stepHeightM, prepared, radiusM,
            selfId, circles?.peers() ?: emptyList(),
        )
        if (abs(groundFollower.currentY - feetY) > GROUND_REBASE_EPS_M) {
            groundFollower.reset(feetY)
        }
        if (source.isEmpty()) {
            // 纯多人（无 sidecar）：地面场惰性（floorY 缺省 0 不可信——缺 sidecar
            // 不得发射 y 的 P1 纪律不变），圆-圆分离照常，无吸附无悬崖。
            groundFollower.reset(feetY)
            return GroundedResolve(
                horizontal.x, horizontal.z, horizontal.blocked, horizontal.colliderId,
            )
        }
        val ground = SceneCollisionMath.groundHeightAt(
            horizontal.x, horizontal.z, feetY, stepHeightM, prepared, floorY,
        )
        val rise = ground - feetY
        val drop = feetY - ground
        return when {
            // 3b 悬崖：落深超吸附窗——该帧水平分量归零（x/z 回 from），y 不动
            drop > SceneCollisionMath.SNAP_DOWN_M -> {
                groundFollower.reset(feetY)
                GroundedResolve(
                    fromX, fromZ, horizontal.blocked, horizontal.colliderId, cliff = true,
                )
            }
            // 3a 登阶（rise ∈ (0, stepHeight]，candidacy 保证上沿）与 3b 窗内
            // 回落统一走吸附；rise 超 stepHeight 的病态不发射，目标=原地
            else -> {
                val target = if (rise > stepHeightM) feetY else ground
                GroundedResolve(
                    horizontal.x, horizontal.z, horizontal.blocked, horizontal.colliderId,
                    dy = groundFollower.feed(target, dtSeconds) - feetY,
                )
            }
        }
    }

    /**
     * §4.3 步骤 2 地面高度场只读探针（世界系）：采样点处可踩地面 y——足迹含
     * 点的最高 eligible 顶面，无候选 = [floorY]。开关关闭或未挂 sidecar 返回
     * [feetY]（无地面信息 = 原地保持，floorY 缺省值不可信）。
     */
    fun groundHeightAt(x: Float, z: Float, feetY: Float): Float {
        if (!enabled || source.isEmpty()) return feetY
        ensurePrepared()
        return SceneCollisionMath.groundHeightAt(x, z, feetY, stepHeightM, prepared, floorY)
    }

    /**
     * §8.2-2 楼梯限速判定：沿朝向前方 [STAIR_PROBE_M] 采样第二点，两点高度
     * 差（地面斜率）超 [SceneCollisionMath.STAIR_SLOPE] 即「在楼梯上」——渲染层
     * 据此把 speed cap 到 walk 档、禁跑步。床/柜类（top 超抬升域）不进地面场，
     * 探针读地板 → 不触发（限速只认台阶，走过家具旁不减速）。开关关闭或未
     * 挂 sidecar 恒 false。
     */
    fun isOnStairs(x: Float, z: Float, headingRad: Float, feetY: Float): Boolean {
        if (!enabled || source.isEmpty()) return false
        ensurePrepared()
        val h0 = SceneCollisionMath.groundHeightAt(x, z, feetY, stepHeightM, prepared, floorY)
        val px = x + sin(headingRad) * STAIR_PROBE_M
        val pz = z + cos(headingRad) * STAIR_PROBE_M
        val h1 = SceneCollisionMath.groundHeightAt(px, pz, feetY, stepHeightM, prepared, floorY)
        return SceneCollisionMath.isStairSlope(h1 - h0, STAIR_PROBE_M)
    }

    /**
     * colliders_debug 命中查询（§6，ai_cmd colliders_debug 落点）：点 XZ 圆与
     * 哪些棱柱相碰（判定同 [resolveHorizontal]，只读不改位）。开关关闭或空世界
     * = 空列表（「无命中」与「未挂 sidecar」由调用方经 [colliderCount] 区分）。
     */
    fun hitsAt(
        x: Float,
        z: Float,
        feetY: Float,
        bodyHeightM: Float,
        radiusM: Float = SceneCollisionMath.DEFAULT_BODY_RADIUS_M,
    ): List<CollisionHit> {
        if (!enabled || source.isEmpty()) return emptyList()
        ensurePrepared()
        return SceneCollisionMath.hitsAt(
            x, z, radiusM, feetY, bodyHeightM, stepHeightM, prepared,
        )
    }
}

/**
 * 一个其他 avatar 的动态圆（§4.3 步骤 1 尾，P1.5）：XZ 圆心 + 半径，无垂直带
 * ——单层房间语义（文档的圆-圆只谈 XZ 推开至半径和），分楼层遮挡不在此层。
 * 纯值类型，[SceneCollisionMath] 消费它与棱柱同一套最深者优先推离。
 */
internal data class AvatarCircle(
    /** 演员 id（AvatarRuntime.id，"A"/"B"）——resolve 里排除自己用。 */
    val id: String,
    /** 圆心世界 XZ（该演员 root 本帧结算后的位置）。 */
    val x: Float,
    val z: Float,
    /** 圆半径（米；runtime 上报 SceneCollisionMath.DEFAULT_BODY_RADIUS_M）。 */
    val radiusM: Float,
)

/**
 * 多人动态圆注册表（P1.5 圆-圆分离）：舞台全体演员共享同一份（Stage 持有并
 * 分发到各 runtime 的过滤 world），每个 AvatarRuntime 逐帧把自身 root XZ
 * （写入点结算后的最终位置）[report] 进来，resolve 时内联读别人的圆——推开至
 * 半径和。线程语义同 §6：上报与读取都在 Stage 帧泵的 choreographer 线程（N 个
 * runtime 的 preAnimation 顺序执行，本帧后写者读到先写者刚结算的新位置，先写
 * 者读后写者的上一帧值——一帧滞后在推离深度量级内，对走收敛性由
 * SceneCollisionMathTest 对穿静止对锁死），无锁零同步。
 *
 * 摘除纪律（坑 41「僵尸 collector」同族）：[remove] 必须随演员离场调用
 * （AvatarRuntime.destroyAsset）——僵尸圆会拿陈旧位置把活人永远推着走。
 */
internal class SceneAvatarCircles {

    private val circles = LinkedHashMap<String, AvatarCircle>()

    /** 上报/刷新一个演员的动态圆（每帧由各 runtime 在写入点结算后调用）。 */
    fun report(id: String, x: Float, z: Float, radiusM: Float) {
        circles[id] = AvatarCircle(id, x, z, radiusM)
    }

    /** 演员离场：摘除其圆，防僵尸位置推人。 */
    fun remove(id: String) {
        circles.remove(id)
    }

    /** 全清（舞台销毁/测试复位）。 */
    fun clear() {
        circles.clear()
    }

    /** 当前圆数（诊断）。 */
    val size: Int get() = circles.size

    /** 除 [selfId] 外是否还有别人的圆（resolve 的惰性短路判据）。 */
    fun hasPeersExcept(selfId: String?): Boolean =
        if (selfId == null) circles.isNotEmpty() else circles.any { it.key != selfId }

    /**
     * 内联读（§6 渲染线程专用）：返回 live 值视图不拷贝（resolve 每帧每演员
     * 一次，拷贝纯浪费；与 [report] 同线程顺序执行，无并发改读）。数学层凭
     * [AvatarCircle.id] != selfId 跳过自己。
     */
    fun peers(): Collection<AvatarCircle> = circles.values
}
