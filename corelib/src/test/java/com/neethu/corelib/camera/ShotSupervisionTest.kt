package com.neethu.corelib.camera

import com.neethu.corelib.CameraShot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.tan

/**
 * 监督 tick 三查 + hysteresis 的已知答案单测（cinematic-camera-feasibility
 * §5「相机监督 tick(0.5s)」行，P1）：出画/裁切投视锥、眼→head 遮断、距离
 * 越档（×1.6）、连续 2 tick 失效才放行动作（单 tick 失效不动）。布景数值
 * 手算对拍（视锥平面数学与 GroupFrameMath/visibleFraction 同约定）。
 */
class ShotSupervisionTest {

    // ── 布景工具 ─────────────────────────────────────────────────────────

    /** 标准采样：eye 在 (0,1.4,3.5) 沿 −Z 看 head(0,1.3,0)/chest(0,1.05,0)/feet(0,0,0)。 */
    private fun sample(
        shot: CameraShot = CameraShot.CLOSE_UP,
        head: FloatArray = floatArrayOf(0f, 1.3f, 0f),
        chest: FloatArray = floatArrayOf(0f, 1.05f, 0f),
        feet: FloatArray = floatArrayOf(0f, 0f, 0f),
        eye: FloatArray = floatArrayOf(0f, 1.4f, 1.3f),
        gaze: FloatArray = floatArrayOf(0f, -0.08f, -1f),
        aspect: Float = 16f / 9f,
        tier: Float = 0.7f,
        bodyMoving: Boolean = false,
        occluders: List<Aabb> = emptyList(),
        face: FloatArray? = null,
    ) = ShotSupervision.SupervisionSample(
        shot = shot, head = head, chest = chest, feet = feet,
        eye = eye, gaze = gaze, aspect = aspect,
        tierDistanceMeters = tier, bodyMoving = bodyMoving, occluders = occluders,
        face = face,
    )

    // ── hysteresis：单 tick 失效不触发，连续 2 tick 才动 ────────────────────

    @Test
    fun `单tick失效不触发 连续两tick才放行 全过即清零`() {
        val h = SupervisionHysteresis()
        assertFalse("第 1 tick 失效：不动", h.onFailure())
        assertEquals(1, h.failureStreak)
        assertTrue("第 2 tick 失效：放行", h.onFailure())
        // 动作后调用方 onPass 归零重新计窗
        h.onPass()
        assertFalse(h.failing)
        // 重新累计：单 tick 仍不动（连续语义，不是滑动窗口）
        assertFalse(h.onFailure())
        h.reset()
        assertFalse(h.failing)
        assertEquals(0, h.failureStreak)
    }

    @Test
    fun `中间夹一个全过tick则连续计数清零`() {
        val h = SupervisionHysteresis()
        h.onFailure()
        h.onPass()
        assertFalse("失效→全过→失效：连续性已断，不动", h.onFailure())
    }

    // ── ① 出画/裁切投视锥 ────────────────────────────────────────────────

    @Test
    fun `视锥内点判内 视锥外与背后点判外`() {
        // 边界数值用轴对齐视线（无俯角偏置）：vfov 33° → tan(16.5°)≈0.2962，
        // depth 5 处半高 = 1.481
        val s = sample(gaze = floatArrayOf(0f, 0f, -1f))
        val inFront = floatArrayOf(0f, 1.4f, -3.7f) // 沿 gaze 方向 5m，中轴上
        assertTrue(ShotSupervision.pointInFrustum(inFront, s))
        val tooHigh = floatArrayOf(0f, 3.4f, -3.7f) // 高出中轴 2.0 > 1.481
        assertFalse(ShotSupervision.pointInFrustum(tooHigh, s))
        val behind = floatArrayOf(0f, 1.4f, 6.3f) // 相机背后（depth<0）
        assertFalse(ShotSupervision.pointInFrustum(behind, s))
        // 边界内沿：竖直偏移 = tan(16.5°)×5×0.99 恰在内
        val nearEdge = floatArrayOf(0f, 1.4f + (tan(Math.toRadians(16.5)) * 5 * 0.99).toFloat(), -3.7f)
        assertTrue(ShotSupervision.pointInFrustum(nearEdge, s))
        // 边界外沿：×1.01 越限
        val pastEdge = floatArrayOf(0f, 1.4f + (tan(Math.toRadians(16.5)) * 5 * 1.01).toFloat(), -3.7f)
        assertFalse(ShotSupervision.pointInFrustum(pastEdge, s))
    }

    @Test
    fun `CU头出画判失效 脚出画不算构图语义`() {
        // CU 承诺在画的是头——脚（feet）出画是特写构图设计，不失效
        val headOut = headFarOutside()
        val s = sample(shot = CameraShot.CLOSE_UP, head = headOut)
        val failures = ShotSupervision.evaluate(s)
        assertTrue(failures.contains(ShotSupervision.Failure.FRAMING))
        val feetOnlyOut = sample(
            shot = CameraShot.CLOSE_UP,
            feet = floatArrayOf(0f, -50f, 0f),
        )
        assertFalse(
            "CU 脚出画是构图不是失效",
            ShotSupervision.evaluate(feetOnlyOut).contains(ShotSupervision.Failure.FRAMING),
        )
    }

    @Test
    fun `全身景别头脚都要求在画`() {
        val headOut = headFarOutside()
        val s = sample(shot = CameraShot.FULL_SHOT, head = headOut, tier = 50f)
        assertTrue(
            ShotSupervision.evaluate(s).contains(ShotSupervision.Failure.FRAMING),
        )
    }

    @Test
    fun `FOLLOW不查出画 只查遮断与距离`() {
        // 头远出画 + 距离仍贴档：只有出画语义被 FOLLOW 豁免（头远出画同时
        // 拉爆眼→头距离，属 DISTANCE 的正常失效，不判 FRAMING）
        val s = sample(shot = CameraShot.FOLLOW, head = headFarOutside(), tier = 50f)
        val failures = ShotSupervision.evaluate(s)
        assertFalse(failures.contains(ShotSupervision.Failure.FRAMING))
        assertTrue(failures.contains(ShotSupervision.Failure.DISTANCE))
    }

    private fun headFarOutside() = floatArrayOf(0f, 100f, 0f)

    // ── ② 眼→head 视线遮断（Solver 同 0.06 余量）──────────────────────────

    @Test
    fun `眼头之间有遮挡体判SIGHT失效`() {
        // eye z=1.3 → head z=0 的视线上放一块板 z∈[0.5,0.62]
        val panel = Aabb(
            min = floatArrayOf(-2f, 0f, 0.5f),
            max = floatArrayOf(2f, 3f, 0.62f),
        )
        val s = sample(occluders = listOf(panel), tier = 50f)
        val failures = ShotSupervision.evaluate(s)
        assertTrue(failures.contains(ShotSupervision.Failure.SIGHT))
    }

    @Test
    fun `遮挡体不在视线上不误报`() {
        val offAxis = Aabb(
            min = floatArrayOf(5f, 0f, 0.5f),
            max = floatArrayOf(6f, 3f, 0.62f),
        )
        val s = sample(occluders = listOf(offAxis), tier = 50f)
        assertFalse(ShotSupervision.evaluate(s).contains(ShotSupervision.Failure.SIGHT))
    }

    // ── ③ 距离越档（> 档位 ×1.6）─────────────────────────────────────────

    @Test
    fun `距离超档位1点6倍判失效 档内不判`() {
        // eye(0,1.4,1.3) → head(0,1.3,0) 距离 = √(0.1²+1.3²) ≈ 1.3038
        val dist = ShotSupervision.dist3(
            floatArrayOf(0f, 1.4f, 1.3f),
            floatArrayOf(0f, 1.3f, 0f),
        )
        assertEquals(1.3038f, dist, 1e-3f)
        val near = sample(tier = 1.0f) // 1.6×1.0 = 1.6 > 1.3038 → 过
        assertFalse(ShotSupervision.evaluate(near).contains(ShotSupervision.Failure.DISTANCE))
        val far = sample(tier = 0.7f) // 1.6×0.7 = 1.12 < 1.3038 → 越档
        assertTrue(ShotSupervision.evaluate(far).contains(ShotSupervision.Failure.DISTANCE))
    }

    @Test
    fun `无失效时返回空集`() {
        assertEquals(emptySet<ShotSupervision.Failure>(), ShotSupervision.evaluate(sample(tier = 1.0f)))
    }

    // ── P1-R1：脸锚点 CU FRAMING + EYE_BOXED（眼位入盒，含 FOLLOW）──────────

    @Test
    fun `CU脸锚点出画判失效 头心在画不够`() {
        // head 在视锥内（默认中轴附近），脸锚点（眼骨中点）远偏出视锥——
        // 「CU 必须见脸」的监督判据用脸锚点而非头心。
        val faceOut = floatArrayOf(0f, 100f, 0f)
        val s = sample(shot = CameraShot.CLOSE_UP, face = faceOut, tier = 50f)
        assertTrue(
            "脸出画必须 FRAMING（头心在画不够）",
            ShotSupervision.evaluate(s).contains(ShotSupervision.Failure.FRAMING),
        )
        val faceIn = sample(shot = CameraShot.CLOSE_UP, face = floatArrayOf(0f, 1.28f, 0f), tier = 50f)
        assertFalse(
            "脸在画不失效",
            ShotSupervision.evaluate(faceIn).contains(ShotSupervision.Failure.FRAMING),
        )
    }

    @Test
    fun `眼位落入遮挡体膨胀盒判EYE_BOXED FOLLOW也查`() {
        // 眼 (0,1.4,1.3) 落进盒 x[-0.5,0.5] y[1.2,1.6] z[1.1,1.5]（膨胀 0.15 后
        // 更大）→ EYE_BOXED；FOLLOW 不查出画但眼位合法性照查（床品区盲区修复）。
        val box = Aabb(
            min = floatArrayOf(-0.5f, 1.2f, 1.1f),
            max = floatArrayOf(0.5f, 1.6f, 1.5f),
        )
        val cu = sample(shot = CameraShot.CLOSE_UP, occluders = listOf(box), tier = 50f)
        assertTrue(
            ShotSupervision.evaluate(cu).contains(ShotSupervision.Failure.EYE_BOXED),
        )
        val follow = sample(shot = CameraShot.FOLLOW, occluders = listOf(box), tier = 50f)
        assertTrue(
            "FOLLOW 眼位入盒也判（不查出画≠不查眼位）",
            ShotSupervision.evaluate(follow).contains(ShotSupervision.Failure.EYE_BOXED),
        )
        val clear = sample(shot = CameraShot.FOLLOW, tier = 50f)
        assertFalse(
            ShotSupervision.evaluate(clear).contains(ShotSupervision.Failure.EYE_BOXED),
        )
    }
}
