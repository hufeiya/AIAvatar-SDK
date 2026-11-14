package com.neethu.avatarxr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 字幕/聊天四边形层位姿纯数学单测(docs/xr-openxr-feasibility.md §6 P2 表;
 * XrSubtitleQuadPose → xr_subtitle.cpp 的 XrCompositionLayerQuad 挂点)。
 * 纯 JVM,无 Android/OpenXR 依赖。断言口径:
 * - OpenXR 相机 −Z 为前向,Y 上;
 * - quad 可见面 = 位姿 +Z 侧(XrCompositionLayerQuad 单面);
 * - yaw-only billboard:俯仰/滚转不影响面板朝向。
 */
class XrSubtitleQuadPoseTest {

    private val cfg = XrSubtitleQuadPose.Config.DEFAULT
    private val eps = 1e-4f

    /** 绕 Y 轴 heading a 的四元数 (0, sin(a/2), 0, cos(a/2))。 */
    private fun yawQuat(a: Float): FloatArray {
        val h = a * 0.5f
        return floatArrayOf(0f, sin(h), 0f, cos(h))
    }

    private fun assertVec(name: String, expected: FloatArray, actual: FloatArray, tol: Float = eps) {
        for (i in expected.indices) {
            assertTrue("$name[$i]: expected=$expected actual=$actual",
                abs(expected[i] - actual[i]) <= tol)
        }
    }

    // ── yawOf:heading 反解 ────────────────────────────────────────────────────

    @Test fun yawOfIdentityIsZero() {
        assertEquals(0f, XrSubtitleQuadPose.yawOf(0f, 0f, 0f, 1f), eps)
    }

    @Test fun yawOfPureYawRoundsTrip() {
        for (deg in intArrayOf(-170, -90, -45, 0, 45, 90, 170)) {
            val a = Math.toRadians(deg.toDouble()).toFloat()
            val q = yawQuat(a)
            assertEquals("heading $deg°", a, XrSubtitleQuadPose.yawOf(q[0], q[1], q[2], q[3]), eps)
        }
    }

    @Test fun yawOfIgnoresPitchAndRoll() {
        // 纯俯仰 45°(绕 X):q = (sin22.5, 0, 0, cos22.5) → heading 0
        val p = Math.toRadians(45.0).toFloat() * 0.5f
        assertEquals(0f, XrSubtitleQuadPose.yawOf(sin(p), 0f, 0f, cos(p)), eps)
        // 纯滚转(绕 Z)同理 heading 0
        assertEquals(0f, XrSubtitleQuadPose.yawOf(0f, 0f, sin(p), cos(p)), eps)
    }

    @Test fun yawOfYawPlusPitchKeepsHeading() {
        // qY(90°)·qX(45°):heading 仍 90°(俯仰不污染 heading)
        val a = (PI / 2).toFloat()
        val p = (PI / 4).toFloat()
        val ca = cos(a * 0.5f); val sa = sin(a * 0.5f)
        val cp = cos(p * 0.5f); val sp = sin(p * 0.5f)
        // Hamilton 积 qY·qX:w=cA·cB, x=cA·sB, y=sA·cB, z=−sA·sB(推导见类 KDoc)
        val qx = ca * sp; val qy = sa * cp; val qz = -sa * sp; val qw = ca * cp
        assertEquals(a, XrSubtitleQuadPose.yawOf(qx, qy, qz, qw), eps)
    }

    // ── fromHeadPose:位置与朝向 ───────────────────────────────────────────────

    @Test fun identityHeadPlacesPanelStraightAhead() {
        val q = XrSubtitleQuadPose.fromHeadPose(0f, 1.6f, 0f, 0f, 0f, 0f, 1f, cfg)
        assertTrue(q.valid)
        // 面板在正前方 −Z:pos=(0, 1.6−0.15, −1.3);quad 朝向 = 单位四元数
        assertVec("pos", floatArrayOf(0f, 1.45f, -cfg.distanceMeters),
            floatArrayOf(q.px, q.py, q.pz))
        assertVec("quat", floatArrayOf(0f, 0f, 0f, 1f),
            floatArrayOf(q.qx, q.qy, q.qz, q.qw))
    }

    @Test fun yawLeftPlacesPanelToTheLeftFacingUser() {
        val a = (PI / 2).toFloat()  // 用户向左转 90°(面 −X)
        val hq = yawQuat(a)
        val q = XrSubtitleQuadPose.fromHeadPose(0f, 1.6f, 0f, hq[0], hq[1], hq[2], hq[3], cfg)
        assertTrue(q.valid)
        // 前向 = (−sin90, −cos90) = (−1, 0) → 面板在 (−d, offY, 0)
        assertVec("pos", floatArrayOf(-cfg.distanceMeters, 1.45f, 0f),
            floatArrayOf(q.px, q.py, q.pz))
        // quad 四元数 = 同 yaw:(0, sin45°, 0, cos45°)
        assertVec("quat", floatArrayOf(0f, sin(a / 2), 0f, cos(a / 2)),
            floatArrayOf(q.qx, q.qy, q.qz, q.qw))
    }

    @Test fun pitchedUpHeadKeepsPanelAheadAndUpright() {
        // 低头看地板(qX(−45°)):面板仍在正前方、quad 仍竖直(yaw-only billboard)
        val p = Math.toRadians(-45.0).toFloat() * 0.5f
        val q = XrSubtitleQuadPose.fromHeadPose(0.5f, 1.4f, -0.3f, sin(p), 0f, 0f, cos(p), cfg)
        assertTrue(q.valid)
        assertVec("pos", floatArrayOf(0.5f, 1.4f + cfg.offsetYMeters, -0.3f - cfg.distanceMeters),
            floatArrayOf(q.px, q.py, q.pz))
        assertVec("quat", floatArrayOf(0f, 0f, 0f, 1f),
            floatArrayOf(q.qx, q.qy, q.qz, q.qw))
    }

    @Test fun nonFiniteHeadPoseMarksInvalid() {
        for (bad in listOf(
            floatArrayOf(Float.NaN, 1f, 0f, 0f, 0f, 0f, 1f),
            floatArrayOf(0f, Float.POSITIVE_INFINITY, 0f, 0f, 0f, 0f, 1f),
            floatArrayOf(0f, 1f, 0f, Float.NaN, 0f, 0f, 1f),
        )) {
            val q = XrSubtitleQuadPose.fromHeadPose(
                bad[0], bad[1], bad[2], bad[3], bad[4], bad[5], bad[6], cfg)
            assertFalse("非有限输入必须 valid=false", q.valid)
        }
    }

    // ── 面向性质:quad +Z 轴必须指回用户头部(可见面正确)────────────────────────

    @Test fun quadPlusZFacesBackAtHead() {
        // 绕 Y 旋转 (0,0,1) =(sin a, 0, cos a);面板→头方向 = −水平前向 = 同向量
        for (deg in intArrayOf(-150, -90, -30, 0, 30, 90, 150)) {
            val a = Math.toRadians(deg.toDouble()).toFloat()
            val hq = yawQuat(a)
            val q = XrSubtitleQuadPose.fromHeadPose(0f, 1.6f, 0f, hq[0], hq[1], hq[2], hq[3], cfg)
            assertTrue(q.valid)
            // quad +Z 轴 = (2(yz + wx), 2(yz? ) ...) 对 (0, s, 0, c) 形四元数:
            // 旋转 (0,0,1) → (2(xz+wy), 2(yz−wx), 1−2(x²+y²)) = (2wy, 0, 1−2y²)
            val y = q.qy; val w = q.qw
            val zx = 2f * (w * y)
            val zz = 1f - 2f * y * y
            // 面板→头 = 头 − 面板 = (sin a, ·, cos a)·d
            val dx = 0f - q.px
            val dz = 0f - q.pz
            val len = sqrt(dx * dx + dz * dz)
            assertVec("quad+Z vs head-dir @$deg°",
                floatArrayOf(dx / len, dz / len),
                floatArrayOf(zx, zz))
        }
    }

    @Test fun quadQuatIsUnit() {
        for (deg in intArrayOf(-120, -33, 0, 47, 118)) {
            val a = Math.toRadians(deg.toDouble()).toFloat()
            val hq = yawQuat(a)
            val q = XrSubtitleQuadPose.fromHeadPose(1f, 1f, 1f, hq[0], hq[1], hq[2], hq[3], cfg)
            val n = sqrt(q.qx * q.qx + q.qy * q.qy + q.qz * q.qz + q.qw * q.qw)
            assertEquals("deg=$deg", 1f, n, eps)
        }
    }

    // ── Config 校验 ─────────────────────────────────────────────────────────────

    @Test fun configRejectsInvalidGeometry() {
        assertThrows(IllegalArgumentException::class.java) {
            XrSubtitleQuadPose.Config(distanceMeters = 0f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            XrSubtitleQuadPose.Config(distanceMeters = Float.NaN)
        }
        assertThrows(IllegalArgumentException::class.java) {
            XrSubtitleQuadPose.Config(widthMeters = -1f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            XrSubtitleQuadPose.Config(heightMeters = 0f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            XrSubtitleQuadPose.Config(offsetYMeters = Float.POSITIVE_INFINITY)
        }
        // 合法配置可构造(DEFAULT 存在)
        assertTrue(XrSubtitleQuadPose.Config.DEFAULT.distanceMeters > 0f)
    }
}
