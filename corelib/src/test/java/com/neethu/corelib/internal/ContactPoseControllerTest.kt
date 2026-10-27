package com.neethu.corelib.internal

import com.neethu.corelib.ContactKind
import com.neethu.corelib.ContactPosePhase
import com.neethu.corelib.ContactPoseRequest
import com.neethu.corelib.ContactPoseResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ContactPoseController EXITING 下床落点（P2D，collision-feasibility §9.1）
 * JVM 单测：请求带完整 dismount 三元组时，clear() 的退出目标只换平移列
 * （旋转/缩放仍取定姿起手 stand 矩阵——起身姿势、烘焙 Y-180 翻转、heading
 * 重同步全不变）；残缺/非有限三元组回落 standMatrix（向后兼容硬要求），
 * 退出平移是 lerp 滑移而非瞬跳。
 *
 * 控制器本体是纯 lambda 注入状态机（无 Filament 依赖），可整机 JVM 对拍；
 * root 写入/heading 重同步的胶水照 SceneInteractionMathTest 传统真机验。
 */
class ContactPoseControllerTest {

    companion object {
        /**
         * VRM0 风格 root 矩阵：uniform 缩放 0.01 + 烘焙 Y-180 翻转
         * （3×3 = diag(-1,1,-1)·0.01）+ 平移在床边接近点。
         */
        private val STAND = floatArrayOf(
            -0.01f, 0f, 0f, 0f,
            0f, 0.01f, 0f, 0f,
            0f, 0f, -0.01f, 0f,
            -0.65f, -0.97f, -4.65f, 0f,
        )

        /**
         * 下床落点：刻意不等于 STAND 平移（真实标定里 dismount≈接近点，
         * 观测不出替换），否则「换了目标」与「没换」不可区分。
         */
        private val DISMOUNT = floatArrayOf(-0.20f, -0.97f, -4.30f)

        /** 一帧推完任意时长动画（EXIT_SECONDS 0.6s 等）。 */
        private const val DT_BIG = 10f
    }

    private class Harness(
        root: FloatArray = STAND,
        hips: FloatArray = floatArrayOf(0f, 0f, 0f),
    ) {
        val returned = mutableListOf<FloatArray>()
        val logs = mutableListOf<String>()
        val controller = ContactPoseController(
            getRootMatrix = { root.clone() },
            getHipsWorld = { hips.clone() },
            playClip = { _, _, _ -> true },
            isOneShotActive = { false },
            headingOf = { 0f },
            onReturnToStand = { returned += it },
            onLog = { logs += it },
        )
    }

    private fun request(kind: ContactKind, dismount: FloatArray? = null) = ContactPoseRequest(
        kind = kind,
        x = -1.4f,
        y = -0.30f,
        z = -4.8f,
        yawDeg = 90f,
        dismountX = dismount?.get(0),
        dismountY = dismount?.get(1),
        dismountZ = dismount?.get(2),
    )

    @Test
    fun `exit with dismount lands on the landing point keeping stand rotation`() {
        val h = Harness()
        assertEquals(ContactPoseResult.STARTED, h.controller.apply(request(ContactKind.SIT, DISMOUNT)))
        assertTrue(h.controller.clear())
        h.controller.update(DT_BIG) // ENTERING 中途打断即 EXITING，一帧推完
        assertEquals(1, h.returned.size)
        val out = h.returned[0]
        for (i in 0..2) assertEquals(DISMOUNT[i], out[12 + i], 1e-4f)
        // 旋转/缩放列 = stand 矩阵（含 Y-180 翻转与 0.01 缩放）逐项保持
        for (i in 0..11) assertEquals(STAND[i], out[i], 1e-5f)
        assertEquals(ContactPosePhase.NONE, h.controller.snapshot().phase)
        // 观测缝：EXITING 日志带落点，真机验收「起身落在床边地板」看这里
        assertTrue(h.logs.any { it.contains("dismount=(-0.20, -0.97, -4.30)") })
    }

    @Test
    fun `exit without dismount still returns to the exact stand matrix`() {
        val h = Harness()
        h.controller.apply(request(ContactKind.SIT))
        h.controller.clear()
        h.controller.update(DT_BIG)
        val out = h.returned[0]
        for (i in 0..14) assertEquals(STAND[i], out[i], 1e-4f)
        assertFalse(h.logs.any { it.contains("dismount=") })
    }

    @Test
    fun `partial dismount falls back to the stand matrix`() {
        val h = Harness()
        h.controller.apply(
            ContactPoseRequest(
                kind = ContactKind.SIT,
                x = -1.4f,
                y = -0.30f,
                z = -4.8f,
                yawDeg = 90f,
                dismountX = DISMOUNT[0], // 缺 Y/Z：all-or-nothing 回落
            ),
        )
        h.controller.clear()
        h.controller.update(DT_BIG)
        val out = h.returned[0]
        for (i in 0..14) assertEquals(STAND[i], out[i], 1e-4f)
    }

    @Test
    fun `nan dismount falls back to the stand matrix without poisoning the lerp`() {
        val h = Harness()
        h.controller.apply(
            ContactPoseRequest(
                kind = ContactKind.SIT,
                x = -1.4f,
                y = -0.30f,
                z = -4.8f,
                yawDeg = 90f,
                dismountX = Float.NaN,
                dismountY = DISMOUNT[1],
                dismountZ = DISMOUNT[2],
            ),
        )
        h.controller.clear()
        h.controller.update(DT_BIG)
        val out = h.returned[0]
        for (i in 0..14) assertEquals(STAND[i], out[i], 1e-4f)
        for (v in out) assertFalse(v.isNaN())
    }

    @Test
    fun `lie exit with dismount lands on the landing point too`() {
        // bed_lie 主场景：床中段平躺起身，落点在床边地板
        val h = Harness()
        h.controller.apply(request(ContactKind.LIE, DISMOUNT))
        assertTrue(h.controller.clear())
        h.controller.update(DT_BIG)
        val out = h.returned[0]
        for (i in 0..2) assertEquals(DISMOUNT[i], out[12 + i], 1e-4f)
        for (i in 0..11) assertEquals(STAND[i], out[i], 1e-5f)
    }

    @Test
    fun `dismount exit is a translation lerp not a jump`() {
        val h = Harness()
        h.controller.apply(request(ContactKind.SIT, DISMOUNT))
        h.controller.clear()
        val mid = h.controller.update(0.3f) // EXIT_SECONDS 0.6s 的半程
        assertNotNull(mid)
        // ease(0.5)=0.5 → 平移恰在起点与落点中间：既非瞬跳也非原地
        assertEquals((STAND[12] + DISMOUNT[0]) / 2f, mid!![12], 1e-3f)
        assertEquals((STAND[14] + DISMOUNT[2]) / 2f, mid[14], 1e-3f)
    }

    @Test
    fun `full sit flow with transition clips still lands on dismount`() {
        // 就位链全流程：过渡 one-shot → hips 吸附 → HOLDING → 起身 → 落点
        val hips = floatArrayOf(-1.4f, -0.21f, -4.8f) // 接触面 -0.30 + hipsLift 0.09
        val h = Harness(hips = hips)
        h.controller.apply(
            ContactPoseRequest(
                kind = ContactKind.SIT,
                x = -1.4f,
                y = -0.30f,
                z = -4.8f,
                yawDeg = 90f,
                sitInClipAssetPath = "sit_in.vrma",
                sitLoopClipAssetPath = "sit_loop.vrma",
                standUpClipAssetPath = "stand_up.vrma",
                dismountX = DISMOUNT[0],
                dismountY = DISMOUNT[1],
                dismountZ = DISMOUNT[2],
            ),
        )
        h.controller.update(DT_BIG) // ENTERING（等剪辑）→ ALIGNING
        h.controller.update(DT_BIG) // ALIGNING → HOLDING
        assertEquals(ContactPosePhase.HOLDING, h.controller.snapshot().phase)
        assertTrue(h.controller.snapshot().aligned)
        assertTrue(h.controller.clear())
        h.controller.update(DT_BIG)
        assertEquals(ContactPosePhase.NONE, h.controller.snapshot().phase)
        val out = h.returned[0]
        for (i in 0..2) assertEquals(DISMOUNT[i], out[12 + i], 1e-4f)
        for (i in 0..11) assertEquals(STAND[i], out[i], 1e-5f)
    }

    @Test
    fun `dismount does not leak into entering or aligning targets`() {
        // ENTERING 转身/ALIGNING 吸附的目标矩阵不读 dismount——只有 clear() 换
        val hips = floatArrayOf(-1.4f, -0.21f, -4.8f)
        val h = Harness(hips = hips)
        h.controller.apply(request(ContactKind.SIT, DISMOUNT))
        val entering = h.controller.update(0.35f) // SIT_TURN_SECONDS 转身完成
        assertNotNull(entering)
        // 转身目标仍以 root 原平移为基准（ hipsTarget − hips = 0 时不平移），
        // 若 dismount 泄漏进 ENTERING，root 会提前滑向落点
        assertEquals(STAND[12], entering!![12], 1e-3f)
        assertEquals(STAND[13], entering[13], 1e-3f)
        assertEquals(STAND[14], entering[14], 1e-3f)
    }
}
