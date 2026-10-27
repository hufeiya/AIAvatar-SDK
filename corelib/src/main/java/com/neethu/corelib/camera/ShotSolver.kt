package com.neethu.corelib.camera

import com.neethu.corelib.CameraShot
import com.neethu.corelib.WalkBounds
import com.neethu.corelib.internal.OcclusionMath
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

/**
 * 电影级运镜 P0 的机位解算纯函数层（docs/cinematic-camera-feasibility.md §4）：
 * 「面向半球候选弧 + 线段-AABB 视线遮断 + 通用 clamp + 打分/降级」。
 *
 * 分工铁律（§3）：上层只声明「要什么景别」（[SolverInput.shot]），方位、距离、
 * 遮挡避让永远由本层本地权威解算——LLM 标签/导播/手动都只是景别请求。
 *
 * 纪律：零 Filament / android 依赖，纯 JVM 可单测（OcclusionMath/GroupFrameMath
 * 同惯例，§3 原则 4）；已知答案单测锁行为（ShotSolverTest）。
 *
 * P1 分域（§4.2）：STANDING/SITTING 共用面朝 ±70° 候选弧（SITTING 靠骨骼锚
 * 自然适配坐姿——pivot/距离都从坐姿锚推导，无独立分支）；LYING 走俯拍弧
 * （方位角全圆 N=8、pitch 35°/60° 两档、eye 高度 ≥ 床面估计+0.3m，床面由
 * 调用方经 [SolverInput.contactSurfaceY] 传入）。
 */
object ShotSolver {

    // ── 几何常量（§4.2/§4.3，与渲染层 shotPose preset 同源单点维护）────────

    /** 候选方位扇区（度，相对 faceYaw）：正脸 + 左右对称 4 档，共 9 扇区。 */
    internal val SECTOR_DEGREES = floatArrayOf(0f, 17f, -17f, 35f, -35f, 52f, -52f, 70f, -70f)

    /**
     * LYING 俯拍弧的方位角扇区数（§4.2「方位角全圆 N=8」）：全圆均分，仍以
     * faceYaw（躺姿 = 脚→头轴，渲染层从接触请求取）为 0 点——打分的朝向项
     * 自然偏向「上前方」（头部一侧）扇区，域本身不设限。
     */
    internal const val LYING_AZIMUTH_COUNT = 8

    /** LYING 俯拍弧的两档俯角（度，§4.2「pitch ∈ [35°, 60°] 两档」）。 */
    internal val LYING_PITCH_DEGREES = floatArrayOf(35f, 60f)

    /**
     * LYING 的 eye 高度下限相对床面估计的余量（§4.2「≥ 床面估计 +0.3m」）。
     * 床面 = 当前接触 collider 顶面（拿不到时调用方回退 floorY+0.6 再传入）。
     */
    internal const val LYING_MIN_EYE_ABOVE_SURFACE_M = 0.3f

    /** 每扇区第二档距离倍率（防贴墙退无可退，§4.2「preset × 1.0 / × 1.35」）。 */
    internal const val DISTANCE_TIER_BACK = 1.35f

    /** 面向对齐满分弧（度）：候选域边界 = faceYaw ± 70°。 */
    internal const val ORIENT_ARC_DEGREES = 70f

    /** 全候选被挡时的拉远倍率（§4.5 降级；降级阶梯的首档）。 */
    internal const val DEGRADED_DISTANCE_SCALE = 1.6f

    /**
     * 降级拉远阶梯（真机验收⑤的终态护栏）：×1.6 起逐档回退到 ×1.0，每档对
     * 最终眼位重跑 [eyeLegal]——×1.6 的拉远可能把眼位推进墙/家具（出界方向），
     * 终态不得比 blocked 候选自身的合法眼位更差。
     */
    internal val DEGRADE_LADDER = floatArrayOf(1.6f, 1.35f, 1.15f, 1.0f)

    /**
     * 全 clamp 死兜底的向内收缩阶梯（P1 验收修复）：从 ×1.6 逐档收到 ×0.5，
     * 每档对最终眼位重跑 [eyeLegal]——找不到合法位返回 null（渲染层回落世界
     * 角），**不再按原样回报首个非法候选**（真机⑤怼床品/入墙终态的口子）。
     */
    internal val CLAMP_FALLBACK_LADDER = floatArrayOf(1.6f, 1.15f, 1.0f, 0.8f, 0.65f, 0.5f)

    /** 抬升俯角救援弧的增量（平视弧全被低遮挡体剔除时的「更高机位」答案）。 */
    internal const val PITCH_LIFT_DEGREES = 28f

    /** 抬升俯角上限（度）——超过后构图从「越顶看脸」劣化为「俯拍头顶」。 */
    internal const val PITCH_LIFT_MAX_DEGREES = 50f

    // 通用 clamp 余量（§4.2）
    internal const val BOUNDS_MARGIN_M = 0.3f
    internal const val FLOOR_MARGIN_M = 0.15f
    internal const val CEILING_MARGIN_M = 0.1f
    internal const val EYE_BOX_MARGIN_M = 0.15f

    /** 视线遮断余量（§4.3，与剖切 HIDE_MARGIN_METERS 同量）。 */
    internal const val SIGHT_MARGIN_M = 0.06f

    // 打分权重（§4.5 公式原值）
    internal const val W_ORIENTATION = 2.0f
    internal const val W_TRANSITION = 1.0f
    internal const val W_PITCH_EXCESS = 0.5f
    internal const val W_VISIBLE_AREA = 0.3f

    /** 俯角超限起点（度，「CU 俯视 >25° 罚」）；超出部分按 25° 线性到满罚。 */
    internal const val PITCH_EXCESS_DEGREES = 25f

    /**
     * LYING 头侧方位加权（P1-R1 验收⑤，验收官建议 b）：躺姿「见脸」的身体
     * 几何先验——枕头/躯干对脚侧视线的遮挡不在任何 AABB 集里（avatar 不是
     * 遮挡体），orient 项在对侧过渡代价大时可能被翻盘；对 faceYaw 轴 ±90°
     * 半区（头侧）线性加权重申「床头侧优先」。
     */
    internal const val LYING_HEAD_SIDE_WEIGHT = 0.4f
    internal const val LYING_HEAD_SIDE_ARC_DEGREES = 90f

    /** 可见面积估计的竖直 FOV（度）——与 GroupFrameMath 调用方（Stage 相机）同值。 */
    internal const val VISIBLE_VFOV_DEGREES = 33f

    /** FOLLOW 距离速度档阈值（m/s）：≥ 跑档（渲染层 RUN_SPEED_MPS 同值换档）。 */
    internal const val FOLLOW_RUN_SPEED_MPS = 1.9f
    internal const val FOLLOW_WALK_DISTANCE_SPAN = 2.2f
    internal const val FOLLOW_RUN_DISTANCE_SPAN = 3.2f
    internal const val FOLLOW_PITCH_CLAMP_DEGREES = 60f

    // ── 主入口 ───────────────────────────────────────────────────────────

    /**
     * 为 [SolverInput.shot] 解一个合法机位；输入无模型锚（null 元素由调用方
     * 保证不出现）或解算退化时返回 null（调用方回落世界角旧行为）。
     */
    fun solve(input: SolverInput): ShotPose? {
        val span = input.spanMeters ?: dist3(input.head, input.hips).coerceIn(0.25f, 1.5f)
        val pivot = pivotFor(input.shot, input.head, input.chest, input.hips) ?: return null

        val baseDistance: Float
        val basePitch: Float
        if (input.shot == CameraShot.FOLLOW) {
            // §4.2 FOLLOW：距离按速度档替换 max(现值,2.5×span)；yaw=面向角；
            // pitch clamp ±60° 保留（现值）。
            baseDistance = followDistanceSpan(input.followSpeedMps) * span
            basePitch = input.currentCameraPitchRad.coerceIn(
                toRadians(-FOLLOW_PITCH_CLAMP_DEGREES), toRadians(FOLLOW_PITCH_CLAMP_DEGREES),
            )
        } else {
            val preset = presetFor(input.shot) ?: return null
            baseDistance = preset.distanceSpan * span
            basePitch = toRadians(preset.pitchDeg)
        }

        // 候选生成（§4.2 分域）：FOLLOW 单候选（面向角）；STANDING/SITTING
        // 9 扇区 × preset pitch × 2 档；LYING 俯拍弧 = 全圆 8 方位 × 35°/60°
        // 两档 pitch × 2 档距离（水平「面向」无意义，faceYaw 只作打分偏置）。
        val lying = input.poseKind == PoseKind.LYING
        val yawOffsetsRad: List<Float> = when {
            input.shot == CameraShot.FOLLOW -> listOf(0f)
            lying -> {
                val step = (2.0 * Math.PI / LYING_AZIMUTH_COUNT).toFloat()
                (0 until LYING_AZIMUTH_COUNT).map { wrapAngle(it * step) }
            }
            else -> SECTOR_DEGREES.map { toRadians(it) }
        }
        val pitchesRad: List<Float> =
            if (lying) LYING_PITCH_DEGREES.map { toRadians(it) } else listOf(basePitch)
        val distances: List<Float> =
            if (input.shot == CameraShot.FOLLOW) listOf(baseDistance)
            else listOf(baseDistance, baseDistance * DISTANCE_TIER_BACK)

        class Candidate(
            val yawRad: Float,
            val pitchRad: Float,
            val distance: Float,
            val eye: FloatArray,
        )

        val candidates = ArrayList<Candidate>(yawOffsetsRad.size * pitchesRad.size * distances.size)
        for (offset in yawOffsetsRad) {
            for (pitch in pitchesRad) {
                for (distance in distances) {
                    val yaw = wrapAngle(input.faceYawRad + offset)
                    candidates.add(
                        Candidate(
                            yawRad = yaw,
                            pitchRad = pitch,
                            distance = distance,
                            eye = floatArrayOf(
                                pivot[0] + orbitDirX(yaw, pitch) * distance,
                                pivot[1] + sin(pitch) * distance,
                                pivot[2] + orbitDirZ(yaw, pitch) * distance,
                            ),
                        )
                    )
                }
            }
        }

        // 通用 clamp（§4.2）+ 遮挡检测（§4.3），连同穿透深度一起记账（§4.5 降级用）。
        class Eval(val index: Int, val firstHitT: Float)

        val valid = ArrayList<ShotPose>(candidates.size)
        val blocked = ArrayList<Eval>(candidates.size)
        val clampFailed = ArrayList<Int>(candidates.size)
        for ((i, c) in candidates.withIndex()) {
            if (!eyeUsable(c.eye, input)) {
                clampFailed.add(i)
                continue
            }
            val firstHit = sightBlockedT(c.eye, input.head, input.chest, input.occluders)
            if (firstHit == null) {
                valid.add(ShotPose(pivot, c.distance, c.yawRad, c.pitchRad))
            } else {
                blocked.add(Eval(i, firstHit))
            }
        }

        if (valid.isNotEmpty()) {
            var best = valid.first()
            var bestScore = Float.NEGATIVE_INFINITY
            for (pose in valid) {
                val score = score(
                    yawRad = pose.yawRad,
                    pitchRad = pose.pitchRad,
                    eye = eyeOf(pivot, pose.yawRad, pose.pitchRad, pose.distance),
                    input = input,
                )
                if (score > bestScore) {
                    bestScore = score
                    best = pose
                }
            }
            return best
        }

        // ── 抬升俯角救援弧（真机验收⑤口径「应给更高/侧向机位」）───────────
        // 平视弧全被低遮挡体剔除时，先试「同扇区、同距离档、pitch 抬升」的
        // 越顶机位：过与主弧同一套 clamp+遮挡有效性检验，活口按 §4.5 正常打分
        // （俯角超限罚项内建）返回**非降级**位——拍不到脸的降级位是最后手段。
        // LYING 不走本救援（俯拍弧本身就是高位域，再抬无意义）。
        if (!lying) run {
            val liftedPitch = min(
                basePitch + toRadians(PITCH_LIFT_DEGREES),
                toRadians(PITCH_LIFT_MAX_DEGREES),
            )
            var best: ShotPose? = null
            var bestScore = Float.NEGATIVE_INFINITY
            for (offset in yawOffsetsRad) {
                for (distance in distances) {
                    val yaw = wrapAngle(input.faceYawRad + offset)
                    val eye = eyeOf(pivot, yaw, liftedPitch, distance)
                    if (!eyeLegal(eye, input)) continue
                    if (sightBlockedT(eye, input.head, input.chest, input.occluders) != null) continue
                    val s = score(yaw, liftedPitch, eye, input)
                    if (s > bestScore) {
                        bestScore = s
                        best = ShotPose(pivot, distance, yaw, liftedPitch)
                    }
                }
            }
            best?.let { return it }
        }

        // ── 降级（§4.5 + 验收⑤终态护栏）：最晚命中 + 阶梯拉远，逐档眼位校验 ──
        // blocked 候选自身的眼位已过 clamp（合法），×1.6 的拉远却可能把它推进
        // 墙/家具——每档对最终眼位重跑 [eyeLegal]，全档非法再向内收（P1 验收
        // 修复：原「理论不可达兜底原样回报」会产出已知非法眼位，真机出现相机
        // 入墙/入床品终态）——阶梯收完仍无合法位 → 返回 null，渲染层回落
        // 世界角（骨骼锚有界，永不产出非法眼位）。
        if (blocked.isNotEmpty()) {
            var pick = blocked.first()
            for (b in blocked) if (b.firstHitT > pick.firstHitT) pick = b
            val base = candidates[pick.index]
            for (scale in DEGRADE_LADDER) {
                val distance = base.distance * scale
                val eye = eyeOf(pivot, base.yawRad, base.pitchRad, distance)
                if (eyeUsable(eye, input)) {
                    return ShotPose(pivot, distance, base.yawRad, base.pitchRad, degraded = true)
                }
            }
            return null
        }

        // 全 clamp 死（无遮挡记账；病态场景如天花板低于头）——P1 验收修复：
        // 不再按原样回报首个非法候选（×1.6 的「降级」会把相机钉死在非法眼位
        // ——真机⑤怼床品同族），改沿首个候选的距离阶梯向内收缩找合法眼位，
        // 找不到返回 null（渲染层回落世界角旧行为）。
        val base = candidates[clampFailed.firstOrNull() ?: return null]
        for (scale in CLAMP_FALLBACK_LADDER) {
            val distance = base.distance * scale
            val eye = eyeOf(pivot, base.yawRad, base.pitchRad, distance)
            if (eyeUsable(eye, input)) {
                return ShotPose(pivot, distance, base.yawRad, base.pitchRad, degraded = true)
            }
        }
        return null
    }

    /**
     * 候选眼位终态合法性 = 通用 clamp（[eyeLegal]）+ LYING 头侧轴向限位
     * （[SolverInput.lyingHeadPlane]，床头板端面床垫侧）。主弧与两条兜底阶梯
     * 统一经此——兜底不得绕过限位把眼位拉回床头板背后。
     */
    private fun eyeUsable(eye: FloatArray, input: SolverInput): Boolean {
        if (!eyeLegal(eye, input)) return false
        val plane = input.lyingHeadPlane ?: return true
        val offset = (eye[0] - plane.centerX) * plane.dirX + (eye[2] - plane.centerZ) * plane.dirZ
        return offset <= plane.maxOffset
    }

    // ── preset 表（与渲染层 shotPose 同源单点；P0 注入与非注入共用）────────

    /** 渲染层 shotPose 的 preset（pivot 插值权重 + 距离 span + pitch 度）。 */
    class Preset(
        val pivotHeadT: Float,
        val pivotChestT: Float,
        val pivotHipsT: Float,
        val distanceSpan: Float,
        val pitchDeg: Float,
    )

    /**
     * 景别 preset 表（数值 = SoulLinkRenderer.shotPose 原值，逐字段同源）。
     * FOLLOW/GROUP_SHOT 不在此表（前者渲染层现值语义，后者退化为 FS 值）。
     */
    fun presetFor(shot: CameraShot): Preset? = when (shot) {
        CameraShot.CLOSE_UP -> Preset(0.22f, 0f, 0f, 1.45f, 6f)
        CameraShot.MACRO -> Preset(0.18f, 0f, 0f, 0.9f, 4f)
        CameraShot.MEDIUM_SHOT -> Preset(0f, 0f, 0.45f, 1.85f, 4f)
        CameraShot.FULL_SHOT -> Preset(0f, 0f, 1.10f, 3.9f, 5f)
        CameraShot.LONG_SHOT -> Preset(0f, 0f, 1.0f, 6.0f, 6f)
        CameraShot.OVER_SHOULDER -> Preset(0.55f, 0f, 0f, 2.1f, 6f)
        CameraShot.GROUP_SHOT -> Preset(0f, 0f, 1.10f, 3.9f, 5f)
        CameraShot.FOLLOW -> null
    }

    /**
     * pivot 配方（渲染层 shotPose 同一插值）：CU/MACRO/OS 在头-胸带，宽景别在
     * 头-髋带（FS 略过髋往下带出脚下地面）。返回 null = 无 pivot 配方（FOLLOW
     * 由调用方特判）。
     */
    fun pivotFor(shot: CameraShot, head: FloatArray, chest: FloatArray, hips: FloatArray): FloatArray? =
        when (shot) {
            CameraShot.FOLLOW -> lerp3(head, hips, 0.9f)
            else -> presetFor(shot)?.let { p ->
                when {
                    p.pivotHeadT > 0f -> lerp3(head, chest, p.pivotHeadT)
                    else -> lerp3(head, hips, p.pivotHipsT)
                }
            }
        }

    /** FOLLOW 距离速度档（§4.2：walk ≥2.2×span、run ≥3.2×span）。 */
    fun followDistanceSpan(speedMps: Float): Float =
        if (speedMps >= FOLLOW_RUN_SPEED_MPS) FOLLOW_RUN_DISTANCE_SPAN else FOLLOW_WALK_DISTANCE_SPAN

    // ── faceYaw 权威链（§4.4）────────────────────────────────────────────

    /**
     * faceYaw 权威来源：未标定模型 = 根节点 heading 直读（行走引擎权威，
     * VRM0 Y-180 翻转已在引擎侧 rootHeadingRad 带符号处理，**免标定即正确**）
     * ；已标定模型（P2 表）= 骨 yaw + 逐模型轴向校准（head 优先、hips 兜底）。
     *
     * P0 真机验收①的教训（2026-10-27，Doubao_SideSweptBob 模型）：骨世界
     * 矩阵的 Z 列轴向逐模型可差 180°（VRM0 烘焙翻转整副骨架共有，doc §4.4/§9
     * 预警）——未标定时按骨 yaw 解算得到 faceYaw≈heading+180°，面向半球整体
     * 翻成背向半球（两个朝向都 100% 后脑勺）。故 P0 口径「免标定即过」下
     * 骨 yaw 不作默认权威；头骨的实时转头增益（look-at 跟随相机）也一并
     * 避免——faceYaw 跟随相机会把特写解回旧机位侧（反馈回路）。
     */
    object FaceYaw {

        // 逐模型骨 yaw 轴向校准（弧度）：key = 模型文件名（如
        // "Doubao_SideSweptBob_BlackHair_ARKit52_v4.vrm"），value = 加在骨原始
        // yaw 上的偏移。null = 未标定（resolve 走根 heading 直读）。P2 真机
        // 标定（`ai_cmd state` 的 lookAt yaw 与画面朝向对拍）后填表。
        private val calibration = HashMap<String, Float>()

        /** 填/改一个模型的校准（P2 标定回填入口；主线程或装配期调用）。 */
        @Synchronized
        fun setCalibration(modelKey: String, offsetRad: Float) {
            calibration[modelKey] = offsetRad
        }

        /** 撤销一个模型的校准（回退根 heading 直读；测试/重标定用）。 */
        @Synchronized
        fun clearCalibration(modelKey: String) {
            calibration.remove(modelKey)
        }

        /** 已标定模型的偏移；未标定返回 null（[resolve] 据此选权威源）。 */
        @Synchronized
        fun calibrationRad(modelKey: String?): Float? =
            if (modelKey == null) null else calibration[modelKey]

        /**
         * 退化链解算：有校准条目 → 骨 yaw + 偏移（head 骨优先，缺骨退 hips，
         * 都缺退根 heading）；未标定 → 根节点 heading 直读（渲染层
         * rootHeadingRad，VRM0 翻转已带符号）。
         */
        fun resolve(
            headYawRad: Float?,
            hipsYawRad: Float?,
            rootHeadingRad: Float,
            modelKey: String?,
        ): Float {
            val offset = calibrationRad(modelKey)
            return when {
                offset == null -> rootHeadingRad
                headYawRad != null -> wrapAngle(headYawRad + offset)
                hipsYawRad != null -> wrapAngle(hipsYawRad + offset)
                else -> rootHeadingRad
            }
        }
    }

    // ── 内部：clamp / 遮挡 / 打分 ────────────────────────────────────────

    /**
     * 通用 clamp（§4.2）：eye 不出 bounds（扩 0.3）、地面/天花板带、不入遮挡体
     * （**全量集**——接触豁免只豁视线，eye 不进自椅/自床盒，P1 验收⑤三拆）；
     * LYING 追加 eye 高度 ≥ 床面估计+0.3（§4.2 俯拍弧，床面由调用方传入）。
     */
    private fun eyeLegal(eye: FloatArray, input: SolverInput): Boolean {
        input.roomBounds?.let { b ->
            if (eye[0] < b.minX - BOUNDS_MARGIN_M || eye[0] > b.maxX + BOUNDS_MARGIN_M) return false
            if (eye[2] < b.minZ - BOUNDS_MARGIN_M || eye[2] > b.maxZ + BOUNDS_MARGIN_M) return false
        }
        input.floorY?.let { if (eye[1] < it + FLOOR_MARGIN_M) return false }
        input.ceilingY?.let { if (eye[1] > it - CEILING_MARGIN_M) return false }
        if (input.poseKind == PoseKind.LYING) {
            input.contactSurfaceY?.let {
                if (eye[1] < it + LYING_MIN_EYE_ABOVE_SURFACE_M) return false
            }
        }
        for (box in input.scoringOccluders ?: input.occluders) {
            val (min, max) = OcclusionMath.expand(box.min, box.max, EYE_BOX_MARGIN_M)
            var inside = true
            for (axis in 0..2) {
                if (eye[axis] < min[axis] || eye[axis] > max[axis]) {
                    inside = false
                    break
                }
            }
            if (inside) return false
        }
        return true
    }

    /**
     * 视线遮断（§4.3）：eye→head 与 eye→chest 两条线段对每个遮挡体（膨胀
     * 0.06，与剖切同余量）跑 slab 测试。返回最早命中的穿透起点 t（降级排序
     * 用），无命中返回 null。
     */
    private fun sightBlockedT(
        eye: FloatArray,
        head: FloatArray,
        chest: FloatArray,
        occluders: List<Aabb>,
    ): Float? {
        var earliest: Float? = null
        for (box in occluders) {
            val (min, max) = OcclusionMath.expand(box.min, box.max, SIGHT_MARGIN_M)
            for (target in arrayOf(head, chest)) {
                val t = OcclusionMath.segmentAabbEntryT(eye, target, min, max) ?: continue
                if (earliest == null || t < earliest) earliest = t
            }
        }
        return earliest
    }

    /**
     * §4.5 打分：2.0·朝向对齐 − 1.0·过渡代价 − 0.5·俯角超限 + 0.3·可见面积。
     * 朝向对齐在 ±70° 弧内线性（正脸满分）；过渡代价按与当前相机 yaw 的差角
     * 对 π 归一；俯角超限按超 25° 的量对 25° 归一（P0 站姿 preset pitch 恒 ≤6°，
     * 该项为 P1 躺姿俯拍弧预置）；可见面积 = 头/胸采样点落在候选视锥内的比例。
     */
    private fun score(yawRad: Float, pitchRad: Float, eye: FloatArray, input: SolverInput): Float {
        val orient = (
            1f - abs(wrapAngle(yawRad - input.faceYawRad)) / toRadians(ORIENT_ARC_DEGREES)
            ).coerceIn(0f, 1f)
        val transition = (abs(wrapAngle(yawRad - input.currentCameraYawRad)) / Math.PI.toFloat())
            .coerceIn(0f, 1f)
        val pitchDeg = toDegrees(pitchRad)
        val pitchExcess = if (pitchDeg > PITCH_EXCESS_DEGREES) {
            ((pitchDeg - PITCH_EXCESS_DEGREES) / PITCH_EXCESS_DEGREES).coerceIn(0f, 1f)
        } else 0f
        val visible = visibleFraction(
            samples = if (input.face != null) {
                listOf(input.head, input.chest, input.face!!)
            } else {
                listOf(input.head, input.chest)
            },
            eye = eye,
            yawRad = yawRad,
            pitchRad = pitchRad,
            aspect = input.viewAspect,
            blockers = input.scoringOccluders ?: input.occluders,
        )
        var s = W_ORIENTATION * orient - W_TRANSITION * transition -
            W_PITCH_EXCESS * pitchExcess + W_VISIBLE_AREA * visible
        // LYING 头侧方位加权（类注）：|Δ|≤90° 线性，脚侧/侧后方不加。
        if (input.poseKind == PoseKind.LYING) {
            val headSide = 1f - abs(wrapAngle(yawRad - input.faceYawRad)) /
                toRadians(LYING_HEAD_SIDE_ARC_DEGREES)
            if (headSide > 0f) s += LYING_HEAD_SIDE_WEIGHT * headSide
        }
        return s
    }

    /**
     * 可见面积估计（§4.5「头胸采样点在候选视锥内的比例，复用 GroupFrameMath
     * 采样思路」）：采样点在以 eye 为心、视线沿 orbit 方向反向（eye 本就摆在
     * pivot 的 orbit 方向上，gaze 恒指向 pivot）的视锥内的比例。深度 ≤0 视为
     * 不可见。P1 验收⑤升级为**视线感知**：[blockers]（全量集，含床品）截断
     * 采样点视线（0.06 余量同遮挡检测）时该点计不可见——床沿挡住半身是构图
     * 不是失效（§4.3），但打分必须知情，否则贴床机位与净机位同分（真机⑤
     * 「贴枕头机位」的根因之一）。相机平面数学与 GroupFrameMath.frame 同约定
     * （right/up 同式）。
     */
    private fun visibleFraction(
        samples: List<FloatArray>,
        eye: FloatArray,
        yawRad: Float,
        pitchRad: Float,
        aspect: Float,
        blockers: List<Aabb>,
    ): Float {
        if (samples.isEmpty()) return 0f
        val safeAspect = if (aspect > 0.01f) aspect else 1f
        val vHalf = toRadians(VISIBLE_VFOV_DEGREES / 2f)
        val tanV = tan(vHalf)
        // hHalf = atan(tan(vHalf)·aspect)（GroupFrameMath 同式）→ tan(hHalf) 直接线性
        val tanH = tanV * safeAspect
        val gaze = floatArrayOf(-orbitDirX(yawRad, pitchRad), -sin(pitchRad), -orbitDirZ(yawRad, pitchRad))
        val right = normalize(floatArrayOf(cos(yawRad), 0f, -sin(yawRad)))
        val up = cross(right, gaze)
        var inside = 0
        for (p in samples) {
            val rel = floatArrayOf(p[0] - eye[0], p[1] - eye[1], p[2] - eye[2])
            val depth = rel[0] * gaze[0] + rel[1] * gaze[1] + rel[2] * gaze[2]
            if (depth <= 0.05f) continue
            val u = rel[0] * right[0] + rel[1] * right[1] + rel[2] * right[2]
            val v = rel[0] * up[0] + rel[1] * up[1] + rel[2] * up[2]
            if (abs(u) > tanH * depth || abs(v) > tanV * depth) continue
            if (sampleOccluded(eye, p, blockers)) continue
            inside++
        }
        return inside.toFloat() / samples.size
    }

    /** 采样点视线是否被遮挡体（膨胀 0.06）截断——打分可见面积项的知情来源。 */
    private fun sampleOccluded(eye: FloatArray, sample: FloatArray, blockers: List<Aabb>): Boolean {
        for (box in blockers) {
            val (min, max) = OcclusionMath.expand(box.min, box.max, SIGHT_MARGIN_M)
            if (OcclusionMath.segmentAabbEntryT(eye, sample, min, max) != null) return true
        }
        return false
    }

    // ── 小工具（纯几何，无状态）──────────────────────────────────────────

    /** orbit yaw/pitch → eye 相对 pivot 的单位方向（渲染层 orbitDirection 同式）。 */
    private fun orbitDirX(yawRad: Float, pitchRad: Float): Float = sin(yawRad) * cos(pitchRad)

    private fun orbitDirZ(yawRad: Float, pitchRad: Float): Float = cos(yawRad) * cos(pitchRad)

    private fun eyeOf(pivot: FloatArray, yawRad: Float, pitchRad: Float, distance: Float): FloatArray =
        floatArrayOf(
            pivot[0] + orbitDirX(yawRad, pitchRad) * distance,
            pivot[1] + sin(pitchRad) * distance,
            pivot[2] + orbitDirZ(yawRad, pitchRad) * distance,
        )

    internal fun dist3(a: FloatArray, b: FloatArray): Float = kotlin.math.sqrt(
        (a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]),
    )

    internal fun lerp3(a: FloatArray, b: FloatArray, t: Float): FloatArray = floatArrayOf(
        a[0] + (b[0] - a[0]) * t,
        a[1] + (b[1] - a[1]) * t,
        a[2] + (b[2] - a[2]) * t,
    )

    internal fun normalize(v: FloatArray): FloatArray {
        val len = kotlin.math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        if (len < 1e-8f) return floatArrayOf(0f, 0f, 1f)
        return floatArrayOf(v[0] / len, v[1] / len, v[2] / len)
    }

    private fun cross(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
        a[1] * b[2] - a[2] * b[1],
        a[2] * b[0] - a[0] * b[2],
        a[0] * b[1] - a[1] * b[0],
    )

    /** Wrap [x] into (−π, π]（渲染层 wrapAngle 同式；已在域内的输入原样返回
     *  ——浮点取模对 ±x 的末位不对称会让镜像扇区的同分出现 1-ulp 抖动）。 */
    internal fun wrapAngle(x: Float): Float {
        val twoPi = (2.0 * Math.PI).toFloat()
        if (x >= -Math.PI.toFloat() && x <= Math.PI.toFloat()) return x
        return ((x + Math.PI.toFloat()) % twoPi + twoPi) % twoPi - Math.PI.toFloat()
    }

    internal fun toRadians(deg: Float): Float = (deg * Math.PI / 180.0).toFloat()

    internal fun toDegrees(rad: Float): Float = (rad * 180.0 / Math.PI).toFloat()
}

/**
 * 姿态分域（§4.2）。来自 ContactPose 状态机快照：HOLDING/ALIGNING/ENTERING 的
 * LIE（且骨盆 up 向量躺平，渲染层判定）→ LYING、SIT HOLDING→SITTING，其余
 * STANDING。P1 起三域全解：LYING 走俯拍弧，STANDING/SITTING 共用面朝弧。
 */
enum class PoseKind { STANDING, SITTING, LYING }

/** 世界系遮挡体 AABB（遮挡体集合的元素，§4.3）。 */
class Aabb(val min: FloatArray, val max: FloatArray)

/**
 * LYING 头侧轴向限位（P1-R2 验收⑤，验收官建议 a）：床类 collider 常把床头板
 * 并入同盒但**网格高于盒顶**（dream_bedroom 实测盒顶 0.42、网格更高）——眼位
 * 「几何出盒」仍被床头板网格物理遮挡。渲染层从豁免命中 collider 推出床轴
 * （faceYaw 方向）端面限位：头侧（+dir）候选 eye 的轴向投影超过 [maxOffset]
 * 即判非法（必须留在床垫侧）。由调用方在 LYING 且豁免命中时传入；null 不限。
 */
class AxisLimit(
    val dirX: Float,
    val dirZ: Float,
    val centerX: Float,
    val centerZ: Float,
    val maxOffset: Float,
)

/**
 * 一次解算的全部输入（§4.1）。数值全部世界系；遮挡体已由调用方按
 * 「场景 colliders（STEP 不进）+ 剖切组 AABB（已隐藏的墙过滤）」组装，
 * 地板不进集合（§4.3）。
 */
class SolverInput(
    val shot: CameraShot,
    val head: FloatArray,
    val chest: FloatArray,
    val hips: FloatArray,
    /**
     * 脸锚点（双眼骨中点，P1-R1 验收官建议 a；无眼骨 null——退化为 head 采
     * 样）。打分可见面积的第三个采样点：头心不代表「见脸」，双眼中点才是。
     */
    val face: FloatArray? = null,
    /**
     * LYING 头侧轴向限位（[AxisLimit]，P1-R2 验收⑤）：非 null 时 LYING 候选
     * eye 沿床轴（faceYaw 方向）的投影超过 [AxisLimit.maxOffset]（床头板端
     * 平面床垫侧）即非法——防「几何出 AABB 但被高于盒顶的床头板网格遮挡」。
     */
    val lyingHeadPlane: AxisLimit? = null,
    val poseKind: PoseKind = PoseKind.STANDING,
    /** 面向方位（弧度，[ShotSolver.FaceYaw] 权威链产出；约定同渲染层 orbit yaw：0=+Z）。 */
    val faceYawRad: Float,
    val occluders: List<Aabb> = emptyList(),
    /**
     * 打分/眼位合法性用的**全量**遮挡集（P1 验收⑤修复，接触豁免三拆）：
     * [occluders] 已由调用方剔除接触家具（视线遮断豁免——坐椅不被自椅判挡），
     * 但 ①eye 不得进任何 collider 盒（含自椅/自床——否则相机被豁免进床品）、
     * ②打分可见面积项必须对床品侵入知情（否则贴枕头机位失明胜出）仍需全量。
     * null = 与 [occluders] 同集（非坐躺场景的缺省）。
     */
    val scoringOccluders: List<Aabb>? = null,
    val roomBounds: WalkBounds? = null,
    val floorY: Float? = null,
    val ceilingY: Float? = null,
    /**
     * 接触面顶面高度估计（米；LYING 的 eye 高度 clamp 基准，§4.2「床面估计
     * +0.3」）。床面 = 当前接触 collider 顶面；调用方拿不到时回退 floorY+0.6，
     * 都拿不到传 null（不 clamp——无 colliders 场景的既有退化口径）。
     */
    val contactSurfaceY: Float? = null,
    /** 当前相机 yaw（过渡代价项，§4.5）。 */
    val currentCameraYawRad: Float = 0f,
    /** 当前相机 pitch（P0 扩展：FOLLOW 的 pitch 保留现值语义所需，§4.2）。 */
    val currentCameraPitchRad: Float = 0f,
    /** FOLLOW 速度档依据（m/s；非 FOLLOW 忽略）。 */
    val followSpeedMps: Float = 0f,
    /** 头→髋 span；缺省用 dist(head,hips) 并按渲染层同款 [0.25,1.5] 夹取。 */
    val spanMeters: Float? = null,
    /** 视图宽高比（可见面积项；缺省横屏 16:9 近似）。 */
    val viewAspect: Float = 16f / 9f,
)

/**
 * 解算产物——与渲染层 shotPose 产物同形（pivot/distance/yaw/pitch），
 * 另带 [ShotPose.degraded] 回报（§4.5：全候选被挡时取穿透最晚命中 + 距离 ×1.6）。
 */
class ShotPose(
    val pivot: FloatArray,
    val distance: Float,
    val yawRad: Float,
    val pitchRad: Float,
    val degraded: Boolean = false,
)
