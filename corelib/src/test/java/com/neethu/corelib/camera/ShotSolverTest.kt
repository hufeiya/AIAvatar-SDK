package com.neethu.corelib.camera

import com.neethu.corelib.CameraShot
import com.neethu.corelib.WalkBounds
import com.neethu.corelib.camera.Aabb
import com.neethu.corelib.camera.PoseKind
import com.neethu.corelib.camera.ShotPose
import com.neethu.corelib.camera.ShotSolver
import com.neethu.corelib.camera.SolverInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * ShotSolver 已知答案单测（cinematic-camera-feasibility §8-P0 验收④）：
 * 遮挡扇区剔除 / 正脸优先 / 全灭降级 / FOLLOW 速度档 / 通用 clamp。
 * 布景数值全部手算对拍（候选 eye = pivot + orbitDir(yaw,pitch)·distance，
 * 与渲染层 orbitDirection 同式）。
 */
class ShotSolverTest {

    // ── 布景工具 ─────────────────────────────────────────────────────────

    private fun input(
        shot: CameraShot,
        head: FloatArray,
        chest: FloatArray,
        hips: FloatArray,
        faceYawRad: Float = 0f,
        occluders: List<Aabb> = emptyList(),
        roomBounds: WalkBounds? = null,
        floorY: Float? = null,
        ceilingY: Float? = null,
        currentYawRad: Float = 0f,
        currentPitchRad: Float = 0f,
        followSpeedMps: Float = 0f,
        poseKind: PoseKind = PoseKind.STANDING,
        contactSurfaceY: Float? = null,
        scoringOccluders: List<Aabb>? = null,
        lyingHeadPlane: AxisLimit? = null,
    ) = SolverInput(
        shot = shot,
        head = head,
        chest = chest,
        hips = hips,
        poseKind = poseKind,
        faceYawRad = faceYawRad,
        occluders = occluders,
        scoringOccluders = scoringOccluders,
        lyingHeadPlane = lyingHeadPlane,
        roomBounds = roomBounds,
        floorY = floorY,
        ceilingY = ceilingY,
        currentCameraYawRad = currentYawRad,
        currentCameraPitchRad = currentPitchRad,
        followSpeedMps = followSpeedMps,
        contactSurfaceY = contactSurfaceY,
    )

    /** 解算产物的 eye（渲染层 updateCameraShot 的 goalEye 同式）。 */
    private fun eyeOf(pose: ShotPose): FloatArray {
        val cy = cos(pose.pitchRad)
        return floatArrayOf(
            pose.pivot[0] + sin(pose.yawRad) * cy * pose.distance,
            pose.pivot[1] + sin(pose.pitchRad) * pose.distance,
            pose.pivot[2] + cos(pose.yawRad) * cy * pose.distance,
        )
    }

    private fun deg(rad: Float) = ShotSolver.toDegrees(rad)

    // ── ① 遮挡扇区剔除：正脸被床 AABB 挡 → 侧扇区合法位 ────────────────────

    @Test
    fun `正脸被床AABB挡时选侧扇区合法位`() {
        // 小模型站姿：span = 0.4（head 1.3 / chest 1.05 / hips 0.90）
        val head = floatArrayOf(0f, 1.30f, 0f)
        val chest = floatArrayOf(0f, 1.05f, 0f)
        val hips = floatArrayOf(0f, 0.90f, 0f)
        // 床：半宽 0.2、床沿 z=0.3 起、高 1.25。视线遮断余量 0.06 后：
        // 正脸/±17 的 eye 落进床膨胀盒（eye 余量 0.15），±35 全档与 ±52×1.0 的
        // eye→head/chest 线穿盒（顶面膨胀 1.31 吞掉下行去 chest 的线），
        // 合法集 = {±52×1.35, ±70 全档}，朝向分最高 → +52° 扇区 ×1.35 档。
        val bed = Aabb(
            min = floatArrayOf(-0.2f, -0.5f, 0.3f),
            max = floatArrayOf(0.2f, 1.25f, 3.0f),
        )
        val pose = ShotSolver.solve(
            input(
                shot = CameraShot.CLOSE_UP,
                head = head, chest = chest, hips = hips,
                faceYawRad = 0f,
                occluders = listOf(bed),
            )
        )
        assertNotNull(pose)
        val p = pose!!
        assertFalse("正脸被挡不应降级（侧扇区有合法位）", p.degraded)
        assertEquals(52f, deg(ShotSolver.wrapAngle(p.yawRad)), 1.5f)
        assertEquals(1.45f * 0.4f * ShotSolver.DISTANCE_TIER_BACK, p.distance, 1e-3f)
        // 机位在床侧旁：eye 明确离开床的 x 足迹（膨胀 0.35 外）
        val eye = eyeOf(p)
        assertTrue("eye 应在床侧外 x=${eye[0]}", kotlin.math.abs(eye[0]) >= 0.45f)
    }

    // ── ② 正脸优先 ───────────────────────────────────────────────────────

    @Test
    fun `无遮挡时正脸扇区优先于过渡代价`() {
        val head = floatArrayOf(0f, 1.5f, 0f)
        val chest = floatArrayOf(0f, 1.2f, 0f)
        val hips = floatArrayOf(0f, 1.0f, 0f)
        // 面朝 +X（π/2），当前相机在正后（yaw 0 = 过渡代价最差）：
        // 正脸 2.0−0.5+0.3 = 1.8 仍压过任意侧扇区（±70°: 0−0.39+0.3 ≈ −0.09）
        val pose = ShotSolver.solve(
            input(
                shot = CameraShot.CLOSE_UP,
                head = head, chest = chest, hips = hips,
                faceYawRad = (Math.PI / 2).toFloat(),
                currentYawRad = 0f,
            )
        )
        assertNotNull(pose)
        val p = pose!!
        assertEquals(90f, deg(ShotSolver.wrapAngle(p.yawRad)), 1.5f)
        // 正脸两档朝向/过渡同分；可见面积项偏 远档（chest 采样点在 ×1.0 档的
        // 竖视锥外、×1.35 档内）→ ×1.35 档胜出（+0.3×(1.0−0.5)）
        assertEquals(1.45f * 0.5f * ShotSolver.DISTANCE_TIER_BACK, p.distance, 1e-3f)
        assertEquals(6f, deg(p.pitchRad), 1e-3f)
    }

    // ── ③ 全候选被挡 → 降级（最晚命中 + ×1.6 + degraded 回报）─────────────

    @Test
    fun `全候选被墙挡时降级取最晚命中并拉远`() {
        val head = floatArrayOf(0f, 1.5f, 0f)
        val chest = floatArrayOf(0f, 1.2f, 0f)
        val hips = floatArrayOf(0f, 1.0f, 0f)
        // 横贯薄墙 z∈[0.3,0.42]：全部 18 候选的 eye 或视线被挡。
        // 膨胀盒 z=[0.15,0.57] 吞掉近距档的 ±52/±70 eye（进盒无穿透账），
        // 有穿透账的候选里 eye z 最大（= 命中最晚）的是正脸 ×1.35 档。
        val wall = Aabb(
            min = floatArrayOf(-4f, -1f, 0.3f),
            max = floatArrayOf(4f, 3f, 0.42f),
        )
        val pose = ShotSolver.solve(
            input(
                shot = CameraShot.CLOSE_UP,
                head = head, chest = chest, hips = hips,
                occluders = listOf(wall),
            )
        )
        assertNotNull(pose)
        val p = pose!!
        assertTrue("全候选被挡必须回报 degraded", p.degraded)
        assertEquals("降级取正脸（命中最晚）", 0f, deg(ShotSolver.wrapAngle(p.yawRad)), 1f)
        // 距离 = CU preset × span × 1.35 档 × 1.6 拉远
        val expected = 1.45f * 0.5f * ShotSolver.DISTANCE_TIER_BACK * ShotSolver.DEGRADED_DISTANCE_SCALE
        assertEquals(expected, p.distance, 1e-3f)
    }

    // ── ④ FOLLOW 速度档距离 ──────────────────────────────────────────────

    @Test
    fun `FOLLOW距离按速度档走且yaw用面向角`() {
        val head = floatArrayOf(0f, 1.7f, 0f)
        val chest = floatArrayOf(0f, 1.4f, 0f)
        val hips = floatArrayOf(0f, 0.7f, 0f)
        val faceYaw = 0.5f
        val currentPitch = 0.1f
        for (case in listOf(0.3f to 2.2f, 1.2f to 2.2f, 1.9f to 3.2f, 2.4f to 3.2f)) {
            val pose = ShotSolver.solve(
                input(
                    shot = CameraShot.FOLLOW,
                    head = head, chest = chest, hips = hips,
                    faceYawRad = faceYaw,
                    currentPitchRad = currentPitch,
                    followSpeedMps = case.first,
                )
            )
            assertNotNull("speed=${case.first}", pose)
            val p = pose!!
            assertFalse(p.degraded)
            assertEquals("walk/run 档距离 speed=${case.first}", case.second * 1.0f, p.distance, 1e-4f)
            assertEquals("yaw=面向角", faceYaw, p.yawRad, 1e-4f)
            assertEquals("pitch=现值 clamp±60°", currentPitch, p.pitchRad, 1e-4f)
        }
    }

    // ── ⑤ 通用 clamp：eye 不出房间界 / 不破天花板下限 ────────────────────────

    @Test
    fun `bounds贴边时eye被clamp回房间扩界内`() {
        // 角色贴 +Z 房界（maxZ=2）站立：正脸/±17 的 eye z > 2.3（界+0.3）出局，
        // 最近的合法扇区是 ±35°（eye z ≈ 2.2225）
        val head = floatArrayOf(0f, 1.3f, 1.75f)
        val chest = floatArrayOf(0f, 1.1f, 1.75f)
        val hips = floatArrayOf(0f, 0.9f, 1.75f)
        val bounds = WalkBounds(minX = -2f, maxX = 2f, minZ = -2f, maxZ = 2f)
        val pose = ShotSolver.solve(
            input(
                shot = CameraShot.CLOSE_UP,
                head = head, chest = chest, hips = hips,
                faceYawRad = 0f,
                roomBounds = bounds,
            )
        )
        assertNotNull(pose)
        val p = pose!!
        assertFalse(p.degraded)
        val eye = eyeOf(p)
        assertTrue("eye.x 出界", eye[0] in bounds.minX - 0.3f..bounds.maxX + 0.3f)
        assertTrue("eye.z=${eye[2]} 越出扩界", eye[2] <= bounds.maxZ + 0.3f + 1e-3f)
        // 最近合法扇区 = ±35°（正脸/±17 的 eye z > 2.3 出界）；镜像扇区同分取
        // 生成序正侧 → +35°
        assertEquals(35f, deg(ShotSolver.wrapAngle(p.yawRad)), 1.5f)
    }

    @Test
    fun `低天花板压掉全部平视候选时向内收缩出合法近机位`() {
        // span 0.4 的 CU：eye.y = 1.245 + sin6°×d → ×1.0 档 1.3056、×1.35 档 1.3268；
        // ceilingY=1.40 → 上限 1.30，全部平视候选越限。P1 验收修复：兜底不再
        // 原样回报非法眼位，改沿首个候选（正脸）向内收缩——×0.8 档 eye.y=1.2935
        // 合法 → degraded 近机位（贴近低天花板拍特写优于拍板缝）。
        val head = floatArrayOf(0f, 1.30f, 0f)
        val chest = floatArrayOf(0f, 1.05f, 0f)
        val hips = floatArrayOf(0f, 0.90f, 0f)
        val pose = ShotSolver.solve(
            input(
                shot = CameraShot.CLOSE_UP,
                head = head, chest = chest, hips = hips,
                ceilingY = 1.40f,
            )
        )
        assertNotNull(pose)
        val p = pose!!
        assertTrue("向内收缩出的机位仍回报 degraded", p.degraded)
        assertEquals("兜底沿首个候选（正脸）收缩", 0f, deg(ShotSolver.wrapAngle(p.yawRad)), 1f)
        assertEquals(1.45f * 0.4f * 0.8f, p.distance, 1e-3f)
        assertTrue("终态眼位必须合法（天花板下）", eyeOf(p)[1] <= 1.30f + 1e-3f)
    }

    @Test
    fun `全域死无合法眼位时返回null由渲染层回落世界角`() {
        // floor 抬到头顶上（floorY=1.6 → eye ≥ 1.75，而站姿 CU 眼高 ≤1.33）：
        // 全 clamp 死且向内收缩阶梯（至 ×0.5）也无处可去 → null（P1 验收修复：
        // 原实现此处按原样回报非法眼位，是「相机怼进家具/床品」的口子之一）。
        val head = floatArrayOf(0f, 1.30f, 0f)
        val chest = floatArrayOf(0f, 1.05f, 0f)
        val hips = floatArrayOf(0f, 0.90f, 0f)
        val pose = ShotSolver.solve(
            input(
                shot = CameraShot.CLOSE_UP,
                head = head, chest = chest, hips = hips,
                floorY = 1.6f,
            )
        )
        assertNull("全域死必须返回 null（渲染层回落世界角）", pose)
    }

    // ── faceYaw 权威链（§4.4 + P0 验收①口径：免标定即过）────────────────

    @Test
    fun `faceYaw未标定默认根heading直读 标定后才用骨yaw加偏移`() {
        val key = "ShotSolverTest_model"
        try {
            // 未标定（默认态）：根 heading 直读——骨世界矩阵 Z 列轴向逐模型可差
            // 180°（VRM0 烘焙翻转整副骨架共有，真机验收①实锤双向背拍），骨
            // 读数不作默认权威；head/hips 读数被忽略。
            assertEquals(
                -1.2f,
                ShotSolver.FaceYaw.resolve(headYawRad = 0.3f, hipsYawRad = 0.7f, rootHeadingRad = -1.2f, modelKey = "uncalibrated"),
                1e-6f,
            )
            // 标定后 → head yaw + 逐模型轴向校准
            ShotSolver.FaceYaw.setCalibration(key, 0.2f)
            assertEquals(
                0.5f,
                ShotSolver.FaceYaw.resolve(headYawRad = 0.3f, hipsYawRad = 0.7f, rootHeadingRad = -1.2f, modelKey = key),
                1e-6f,
            )
            // head 骨缺 → hips yaw + 同一模型校准
            assertEquals(
                0.9f,
                ShotSolver.FaceYaw.resolve(headYawRad = null, hipsYawRad = 0.7f, rootHeadingRad = -1.2f, modelKey = key),
                1e-6f,
            )
            // 都缺 → 根节点 heading（引擎权威，VRM0 符号已在引擎侧）
            assertEquals(
                -1.2f,
                ShotSolver.FaceYaw.resolve(headYawRad = null, hipsYawRad = null, rootHeadingRad = -1.2f, modelKey = key),
                1e-6f,
            )
        } finally {
            ShotSolver.FaceYaw.clearCalibration(key)
        }
    }

    // ── ⑥ 抬升俯角救援（真机验收⑤：平视弧全被剔除时应给更高机位）──────────

    @Test
    fun `挡视线墙板挡死平视弧时抬升俯角给更高正脸机位`() {
        // span 0.5（head 1.5/chest 1.2/hips 1.0），CU 平视视线 y≈1.50-1.51；
        // 横贯墙板 z∈[0.3,0.42]、顶 1.55（视线余量后 1.61）：全部 18 平视候选
        // 的视线在 y<1.61 段穿板 → 全灭。抬升 34° 后：正脸位的 eye→chest 线
        // （chest 比头低 0.3）仍削到板顶（几何上不可避免），±52° 侧高位视线的
        // 过板窗口恰好擦出板外 → 侧高机位合法胜出（验收口径「更高/侧向机位」）。
        val head = floatArrayOf(0f, 1.5f, 0f)
        val chest = floatArrayOf(0f, 1.2f, 0f)
        val hips = floatArrayOf(0f, 1.0f, 0f)
        val panel = Aabb(
            min = floatArrayOf(-5f, -1f, 0.3f),
            max = floatArrayOf(5f, 1.55f, 0.42f),
        )
        val pose = ShotSolver.solve(
            input(
                shot = CameraShot.CLOSE_UP,
                head = head, chest = chest, hips = hips,
                faceYawRad = 0f,
                occluders = listOf(panel),
            )
        )
        assertNotNull(pose)
        val p = pose!!
        assertFalse("抬升救援是合法机位，不应回报 degraded", p.degraded)
        assertEquals("pitch 抬升 = preset 6°+28°", 34f, deg(p.pitchRad), 1.5f)
        assertEquals("侧高位扇区（朝向分在抬升活口里最高）", 52f, deg(ShotSolver.wrapAngle(p.yawRad)), 1.5f)
        val eye = eyeOf(p)
        assertTrue("eye 应越出墙板顶（1.55+0.15）: ${eye[1]}", eye[1] > 1.70f)
        assertEquals(1.45f * 0.5f, p.distance, 1e-3f)
    }

    // ── ⑦ 降级阶梯眼位合法性（真机验收⑤：终态不得钻家具/出界/入地下）────────

    @Test
    fun `降级拉远逐档校验眼位合法不推进对侧墙`() {
        // 南墙（挡平视+抬升视线）+ 北墙（x/y 全幅、z∈[1.5,1.62]）：最晚命中 =
        // 平视正脸 ×1.35 档（穿透 t≈0.51），×1.6 拉远眼位 z≈1.56 落进北墙
        // 膨胀盒 → 非法；阶梯回退 ×1.35（z≈1.31）合法 → degraded 终态。
        val head = floatArrayOf(0f, 1.5f, 0f)
        val chest = floatArrayOf(0f, 1.2f, 0f)
        val hips = floatArrayOf(0f, 1.0f, 0f)
        val south = Aabb(
            min = floatArrayOf(-4f, -1f, 0.3f),
            max = floatArrayOf(4f, 3f, 0.42f),
        )
        val north = Aabb(
            min = floatArrayOf(-4f, -1f, 1.5f),
            max = floatArrayOf(4f, 3f, 1.62f),
        )
        val pose = ShotSolver.solve(
            input(
                shot = CameraShot.CLOSE_UP,
                head = head, chest = chest, hips = hips,
                occluders = listOf(south, north),
            )
        )
        assertNotNull(pose)
        val p = pose!!
        assertTrue("平视+抬升救援全灭必须 degraded", p.degraded)
        assertEquals("最晚命中仍是正脸", 0f, deg(ShotSolver.wrapAngle(p.yawRad)), 1f)
        assertEquals("×1.6 非法回退 ×1.35 档", 1.45f * 0.5f * 1.35f * 1.35f, p.distance, 1e-3f)
        val eye = eyeOf(p)
        assertTrue("eye 不得落进北墙膨胀盒 z=${eye[2]}", eye[2] < 1.44f)
    }

    // ── ⑧ P1 LYING 俯拍弧：全圆方位 pitch≥35°、头部侧优先（无水平后方机位）──

    @Test
    fun `躺姿走俯拍弧 头部侧35度俯拍胜出 无水平机位`() {
        // 躺平锚点：头沿 +Z（faceYaw=0），span = dist(head,hips) ≈ 0.7018
        val head = floatArrayOf(0f, 0.65f, 0.2f)
        val chest = floatArrayOf(0f, 0.62f, -0.1f)
        val hips = floatArrayOf(0f, 0.60f, -0.5f)
        val span = ShotSolver.dist3(head, hips)
        val pose = ShotSolver.solve(
            input(
                shot = CameraShot.CLOSE_UP,
                head = head, chest = chest, hips = hips,
                faceYawRad = 0f,
                poseKind = PoseKind.LYING,
                contactSurfaceY = 0.55f,
            )
        )
        assertNotNull(pose)
        val p = pose!!
        assertFalse("俯拍弧有合法位不应降级", p.degraded)
        // 域性质：俯拍弧两档 pitch=35°/60°——不存在水平（pitch<35°）机位
        assertTrue("躺姿必须俯拍 pitch=${deg(p.pitchRad)}", deg(p.pitchRad) >= 34.5f)
        // 头部侧优先（§4.2「上前方 45° 俯拍」的打分体现）：朝向项在 faceYaw
        // 扇区满分，全圆 8 方位里正头侧胜出——水平后方（±90°~180°）不出现
        assertEquals("躺姿 CU 落头部侧", 0f, deg(ShotSolver.wrapAngle(p.yawRad)), 1.5f)
        assertEquals("俯角取 35° 档（>25° 罚项内 35° 胜 60°）", 35f, deg(p.pitchRad), 1f)
        assertEquals("距离 = CU preset × span × 1.0 档", 1.45f * span, p.distance, 1e-3f)
        // eye 高于床面估计 + 0.3（clamp 生效中的合法位）
        assertTrue("eye.y=${eyeOf(p)[1]} 应 ≥ 0.55+0.3", eyeOf(p)[1] >= 0.85f)
    }

    // ── ⑨ P1 LYING 高度 clamp：床面估计抬高时低档被剔、eye 贴合法下限 ────────

    @Test
    fun `床面估计抬高时35度低档被高度clamp剔除 退35度远档`() {
        val head = floatArrayOf(0f, 0.65f, 0.2f)
        val chest = floatArrayOf(0f, 0.62f, -0.1f)
        val hips = floatArrayOf(0f, 0.60f, -0.5f)
        val span = ShotSolver.dist3(head, hips)
        // 床面=1.0 → 眼高下限 1.3：35°×1.0 档 eye.y≈1.227 出局；35°×1.35 档
        // eye.y≈1.431 合法。无 clamp 时胜出的是 35°×1.0——距离变化证明 clamp 咬合。
        val pose = ShotSolver.solve(
            input(
                shot = CameraShot.CLOSE_UP,
                head = head, chest = chest, hips = hips,
                faceYawRad = 0f,
                poseKind = PoseKind.LYING,
                contactSurfaceY = 1.0f,
            )
        )
        assertNotNull(pose)
        val p = pose!!
        assertFalse(p.degraded)
        assertEquals(35f, deg(p.pitchRad), 1f)
        assertEquals("×1.0 档被 clamp 剔除 → ×1.35 档", 1.45f * span * ShotSolver.DISTANCE_TIER_BACK, p.distance, 1e-3f)
        assertTrue("clamp 生效：eye.y=${eyeOf(p)[1]} ≥ 1.3", eyeOf(p)[1] >= 1.3f)
    }

    // ── ⑩ P1 SITTING：沿用站姿域，坐姿锚点自然适配（正脸扇区/preset pitch）──

    @Test
    fun `坐姿沿用站姿候选弧 坐姿锚点正脸解算`() {
        // 坐姿锚点（髋 0.55，头 1.10），span = 0.55
        val head = floatArrayOf(0f, 1.10f, 0f)
        val chest = floatArrayOf(0f, 0.90f, 0f)
        val hips = floatArrayOf(0f, 0.55f, 0f)
        val pose = ShotSolver.solve(
            input(
                shot = CameraShot.CLOSE_UP,
                head = head, chest = chest, hips = hips,
                faceYawRad = 0f,
                poseKind = PoseKind.SITTING,
            )
        )
        assertNotNull(pose)
        val p = pose!!
        assertFalse(p.degraded)
        // 站姿同域：正脸扇区 + preset pitch 6°（非俯拍弧）
        assertEquals(0f, deg(ShotSolver.wrapAngle(p.yawRad)), 1.5f)
        assertEquals(6f, deg(p.pitchRad), 1e-3f)
        assertEquals(1.45f * 0.55f, p.distance, 1e-3f)
    }

    // ── ⑪ P1 验收⑤修复：接触豁免三拆（eye 合法性/打分用全量集，视线豁免）────

    // 躺姿锚点（⑧同款）：头沿 +Z，span ≈ 0.7018；35°×1.0 档头侧眼位
    // (0, 1.227, 0.968)、×1.35 档 (0, 1.431, 1.259)（手算对拍）。
    private val lyingHead = floatArrayOf(0f, 0.65f, 0.2f)
    private val lyingChest = floatArrayOf(0f, 0.62f, -0.1f)
    private val lyingHips = floatArrayOf(0f, 0.60f, -0.5f)

    /**
     * 床上方「帐幔」盒：罩住 ×1.0 头侧眼位 (0,1.227,0.968)（含 0.15 eye 余量：
     * 膨胀顶 1.23 ≥ 1.227）而罩不住 ×1.35 眼位（1.431 > 1.23）。35°/60° 两档
     * 在此布景下同分环（1.8±ulp），胜者不钉死——只断言鲁棒性质（见各用例）。
     */
    private val canopy = Aabb(
        min = floatArrayOf(-0.5f, 1.0f, 0.7f),
        max = floatArrayOf(0.5f, 1.17f, 1.05f),
    )

    private fun inCanopy(eye: FloatArray): Boolean =
        eye[0] >= canopy.min[0] && eye[0] <= canopy.max[0] &&
            eye[1] >= canopy.min[1] && eye[1] <= canopy.max[1] &&
            eye[2] >= canopy.min[2] && eye[2] <= canopy.max[2]

    @Test
    fun `眼位不进全量集盒 视线集不含帐幔时穿幔线不判挡`() {
        // occluders=[]（视线集——接触豁免后的口径）；scoringOccluders=[帐幔]：
        // ×1.0 头侧眼位在幔内（含余量）→ 眼位非法剔除；合法解的到头视线穿幔
        // ——视线集不含幔 → 不判挡（豁免语义）→ 非降级返回，且终态眼位不在
        // 幔内（eye 合法性用全量集）、保持头侧（|yaw|≤90°）、高于床面+0.3。
        val pose = ShotSolver.solve(
            input(
                shot = CameraShot.CLOSE_UP,
                head = lyingHead, chest = lyingChest, hips = lyingHips,
                faceYawRad = 0f,
                poseKind = PoseKind.LYING,
                contactSurfaceY = 0.55f,
                occluders = emptyList(),
                scoringOccluders = listOf(canopy),
            )
        )
        assertNotNull(pose)
        val p = pose!!
        assertFalse("视线集不含帐幔，穿幔线不判挡", p.degraded)
        assertTrue("保持头侧半球 yaw=${deg(ShotSolver.wrapAngle(p.yawRad))}", abs(deg(ShotSolver.wrapAngle(p.yawRad))) <= 90f)
        assertFalse("终态眼位不得落入全量集盒内", inCanopy(eyeOf(p)))
        assertTrue("eye 高于床面+0.3", eyeOf(p)[1] >= 0.85f)
    }

    @Test
    fun `无全量集时同布景选被幔罩住的近档 三拆口径可鉴`() {
        // 同几何、scoringOccluders=null（solver 对帐幔完全失明）：×1.0 头侧眼
        // 位合法且与 ×1.35 同分（朝向/过渡同、可见面积同满）→ 取生成序首档
        // ×1.0。与上一用例对照 = 「eye 合法性用全量集」的分野。
        val pose = ShotSolver.solve(
            input(
                shot = CameraShot.CLOSE_UP,
                head = lyingHead, chest = lyingChest, hips = lyingHips,
                faceYawRad = 0f,
                poseKind = PoseKind.LYING,
                contactSurfaceY = 0.55f,
            )
        )
        assertNotNull(pose)
        assertEquals(1.45f * ShotSolver.dist3(lyingHead, lyingHips), pose!!.distance, 1e-3f)
    }

    // ── ⑫ P1-R2 验收⑤：床头板端面限位（高于 collider 盒顶的网格物理遮挡）────

    @Test
    fun `床头板端面限位剔除界外头侧候选 侧位俯拍补上`() {
        // 手算（⑧同款躺姿锚点，span≈0.7018，pivot z=0.134）：头侧 35°×1.0 眼位
        // 轴向投影 z-offset=+0.834、×1.35=+1.125——床轴端面限位 maxOffset=0.45
        // 把头侧 35° 全档与 60°×1.0（+0.509）剔出；±45°/−90°/180° 侧位补上。
        // 胜者=−45° 侧位 35°×1.0（orient 0.357·2 − 过渡 0.25 − 俯角罚 0.2 +
        // 可见 0.3 + 头侧加权 0.2 = 0.764，压过 ±90° 的 −0.4 与脚侧的 −0.9）。
        val plane = AxisLimit(dirX = 0f, dirZ = 1f, centerX = 0f, centerZ = 0.134f, maxOffset = 0.45f)
        val pose = ShotSolver.solve(
            input(
                shot = CameraShot.CLOSE_UP,
                head = lyingHead, chest = lyingChest, hips = lyingHips,
                faceYawRad = 0f,
                poseKind = PoseKind.LYING,
                contactSurfaceY = 0.55f,
                lyingHeadPlane = plane,
            )
        )
        assertNotNull(pose)
        val p = pose!!
        assertFalse("侧位合法位存在，不应降级", p.degraded)
        val yawDeg = deg(ShotSolver.wrapAngle(p.yawRad))
        assertTrue("头侧轴上机位被端面剔除，胜者非头侧（实际 $yawDeg°）", abs(yawDeg) >= 40f)
        val eye = eyeOf(p)
        val offset = (eye[2] - plane.centerZ) * plane.dirZ
        assertTrue(
            "胜者眼位必须留在端面床垫侧 offset=$offset > ${plane.maxOffset}",
            offset <= plane.maxOffset + 1e-3f,
        )
        assertEquals("胜者取 ×1.0 档侧位", 1.45f * ShotSolver.dist3(lyingHead, lyingHips), p.distance, 1e-3f)
        // 对照：无限位时头侧轴上 ×1.0 胜出（⑧已断言 yaw≈0）——限位确实咬合。
    }
}
