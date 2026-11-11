package com.neethu.corelib.internal

import com.neethu.corelib.xr.XrHeadCameraPoseSource
import com.neethu.corelib.xr.XrStereoFrame
import com.neethu.corelib.xr.XrWorldMapping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * C4 相机位姿来源收口锁（docs/xr-openxr-feasibility.md §4.2、§8）。
 *
 * 能在纯 JVM 对拍的部分：
 * - **手机默认实现等价性**：[ManipulatorCameraPoseSource] 对注入委托的逐位
 *   透传（同缓冲引用、同返回值、参数原值）——真实 Manipulator/Filament
 *   camera 是 Android 对象无法 JVM 构造，等价性以「委托透传零改写」为准；
 * - **XR 实现**：双眼位姿 → 头部位姿合成（中点 + nlerp）、世界映射等价性
 *   （与 XrWorldMapping.mapPoint/mapOrientation 独立复算对拍）、停用面
 *   （projectToScreen=null / DOF no-op / 运镜停用）、曝光常量同步。
 *
 * 不能测的部分（如实）：SoulLinkRenderer 9 个调用点接缝后的真机行为等价——
 * 由手机端逐位不变评审（改动仅为「直读 → 委托同一读取面」）与真机回归覆盖。
 */
class CameraPoseSourceTest {

    // ── 手机默认实现：委托透传等价性 ──────────────────────────────────────

    @Test
    fun `phone impl passes through lookAt with the same buffers`() {
        var delegateEye: FloatArray? = null
        var delegateTarget: FloatArray? = null
        var delegateUp: FloatArray? = null
        val source = ManipulatorCameraPoseSource(
            getLookAt = { e, t, u ->
                delegateEye = e; delegateTarget = t; delegateUp = u
                e[0] = 1f; e[1] = 2f; e[2] = 3f
                t[0] = 4f; t[1] = 5f; t[2] = 6f
                u[2] = 1f
            },
            project = { _, _, _ -> null },
            depthOfFieldFocus = {},
            exposure = {},
        )
        val outEye = FloatArray(3)
        val outTarget = FloatArray(3)
        val outUp = FloatArray(3)
        source.lookAt(outEye, outTarget, outUp)
        // 同一缓冲引用原样透传（零拷贝/零改写），值与委托写入逐位一致
        assertSame(outEye, delegateEye)
        assertSame(outTarget, delegateTarget)
        assertSame(outUp, delegateUp)
        assertEquals(1f, outEye[0], 0f)
        assertEquals(2f, outEye[1], 0f)
        assertEquals(3f, outEye[2], 0f)
        assertEquals(4f, outTarget[0], 0f)
        assertEquals(6f, outTarget[2], 0f)
        assertEquals(1f, outUp[2], 0f)
    }

    @Test
    fun `phone impl delegates projection dof and exposure`() {
        val projectionResult = floatArrayOf(0.25f, 0.75f)
        var dofCalled = false
        val exposureOut = FloatArray(3)
        val source = ManipulatorCameraPoseSource(
            getLookAt = { _, _, _ -> },
            project = { x, y, z ->
                // 透传参数原值
                assertEquals(0.1f, x, 0f)
                assertEquals(0.2f, y, 0f)
                assertEquals(0.3f, z, 0f)
                projectionResult
            },
            depthOfFieldFocus = { dofCalled = true },
            exposure = { out ->
                out[0] = 16f; out[1] = 1f / 125f; out[2] = 100f
            },
        )
        assertSame(projectionResult, source.projectToScreen(0.1f, 0.2f, 0.3f))
        assertFalse(dofCalled)
        source.applyDepthOfFieldFocus()
        assertTrue(dofCalled)
        source.cameraExposure(exposureOut)
        assertEquals(16f, exposureOut[0], 0f)
        assertEquals(1f / 125f, exposureOut[1], 1e-9f)
        assertEquals(100f, exposureOut[2], 0f)
        // 手机实现:运镜可用
        assertTrue(source.cinematicShotsEnabled)
    }

    // ── XR 实现：头部位姿合成 + 世界映射等价 ─────────────────────────────

    /** STAGE yaw 四元数（度）。 */
    private fun yawQuat(deg: Float): FloatArray {
        val half = Math.toRadians(deg.toDouble()) / 2.0
        return floatArrayOf(0f, sin(half).toFloat(), 0f, cos(half).toFloat())
    }

    private fun mapping() = XrWorldMapping(
        unitCubeScaleK = 2f / 1.58f,
        placementMetersX = 0.4f,
        placementMetersZ = -0.3f,
        placementYawRadians = Math.toRadians(37.0).toFloat(),
        worldOriginX = -0.5f,
        worldFloorY = 0.02f,
        worldOriginZ = -3.1f,
    )

    private fun frame(left: FloatArray, right: FloatArray) = XrStereoFrame(
        frameIndex = 7L,
        frameTimeNanos = 1234L,
        leftPose = left,
        rightPose = right,
        fovs = FloatArray(8),
        leftImageIndex = 0,
        rightImageIndex = 0,
    )

    private fun assertClose(expected: Float, actual: Float, eps: Float = 1e-4f) {
        if (abs(expected - actual) > eps) throw AssertionError("expected $expected got $actual")
    }

    @Test
    fun `xr synthesis takes eye midpoint and orientation average`() {
        val source = XrHeadCameraPoseSource(mapping())
        // 头部 yaw=0、双眼中点 (1.0, 1.6, -0.5)，瞳距沿 STAGE X
        val q = yawQuat(0f)
        source.updateFromFrame(
            frame(
                left = floatArrayOf(0.968f, 1.6f, -0.5f, q[0], q[1], q[2], q[3]),
                right = floatArrayOf(1.032f, 1.6f, -0.5f, q[0], q[1], q[2], q[3]),
            ),
        )
        val head = FloatArray(7)
        source.headStagePose(head)
        assertClose(1.0f, head[0])
        assertClose(1.6f, head[1])
        assertClose(-0.5f, head[2])
        assertClose(q[1], head[4], 1e-5f)
        assertClose(q[3], head[6], 1e-5f)
    }

    @Test
    fun `xr synthesis nlerp handles hemisphere sign flip`() {
        val source = XrHeadCameraPoseSource(mapping())
        val q = yawQuat(30f)
        val negated = floatArrayOf(-q[0], -q[1], -q[2], -q[3])
        source.updateFromFrame(frame(
            left = floatArrayOf(0f, 1.6f, 0f, q[0], q[1], q[2], q[3]),
            right = floatArrayOf(0.064f, 1.6f, 0f, negated[0], negated[1], negated[2], negated[3]),
        ))
        val head = FloatArray(7)
        source.headStagePose(head)
        // 半球对齐后 nlerp ≈ 原 q（sign 翻转抵消）;yaw 提取应回到 30°
        val yawDeg = Math.toDegrees(
            atan2(
                2.0 * (head[6] * head[4] + head[3] * head[5]).toDouble(),
                (1.0 - 2.0 * (head[4] * head[4] + head[5] * head[5])).toDouble(),
            ),
        )
        assertClose(30f, yawDeg.toFloat(), 1e-2f)
    }

    @Test
    fun `xr lookAt maps head pose through XrWorldMapping (independent recomputation)`() {
        val m = mapping()
        val source = XrHeadCameraPoseSource(m)
        val q = yawQuat(0f)
        source.updateFromFrame(frame(
            left = floatArrayOf(0f, 1.6f, 0f, q[0], q[1], q[2], q[3]),
            right = floatArrayOf(0.064f, 1.6f, 0f, q[0], q[1], q[2], q[3]),
        ))
        val eye = FloatArray(3)
        val target = FloatArray(3)
        val up = FloatArray(3)
        source.lookAt(eye, target, up)
        // 独立复算:双眼中点经 mapPoint
        val mid = FloatArray(3)
        m.mapPoint(0.032f, 1.6f, 0f, mid)
        assertClose(mid[0], eye[0])
        assertClose(mid[1], eye[1])
        assertClose(mid[2], eye[2])
        // forward = mapOrientation 后的 q·(0,0,−1)（独立展开四元数旋转式）
        val qw = FloatArray(4)
        m.mapOrientation(q[0], q[1], q[2], q[3], qw)
        val fx = -2f * (qw[1] * qw[3] + qw[2] * qw[0])
        val fy = 2f * (qw[0] * qw[3] - qw[1] * qw[2])
        val fz = -1f + 2f * (qw[0] * qw[0] + qw[1] * qw[1])
        val d = m.metersToWorldUnits(XrHeadCameraPoseSource.LOOK_AHEAD_METERS)
        assertClose(mid[0] + fx * d, target[0])
        assertClose(mid[1] + fy * d, target[1])
        assertClose(mid[2] + fz * d, target[2])
        // 无 roll/pitch → up = 世界 +Y
        assertClose(0f, up[0]); assertClose(1f, up[1]); assertClose(0f, up[2])
        // headWorldPosition 与 mapPoint 等价
        val world = FloatArray(3)
        source.headWorldPosition(world)
        assertClose(mid[0], world[0])
        assertClose(mid[1], world[1])
        assertClose(mid[2], world[2])
    }

    @Test
    fun `xr disabled surface is safe before and after first frame`() {
        val source = XrHeadCameraPoseSource(mapping())
        // 首帧前 lookAt 也绝不崩,eye/target/up 全有限（确定性默认位姿）
        val eye = FloatArray(3)
        val target = FloatArray(3)
        val up = FloatArray(3)
        source.lookAt(eye, target, up)
        for (v in eye + target + up) assertTrue(v.isFinite())
        // 停用面
        assertNull(source.projectToScreen(0f, 0f, 0f))
        source.applyDepthOfFieldFocus() // no-op 不抛
        assertFalse(source.cinematicShotsEnabled)
        val exposure = FloatArray(3)
        source.cameraExposure(exposure)
        assertEquals(16f, exposure[0], 0f)
        assertEquals(1f / 125f, exposure[1], 1e-6f)
        assertEquals(100f, exposure[2], 0f)
        // headStagePose 首帧前 = 确定性默认（原点、identity 朝向）
        val head = FloatArray(7)
        source.headStagePose(head)
        assertEquals(0f, head[0], 0f)
        assertEquals(1f, head[6], 0f)
        // 首帧后停用面不变
        source.updateFromFrame(frame(
            left = floatArrayOf(0f, 1.6f, 0f, 0f, 0f, 0f, 1f),
            right = floatArrayOf(0.064f, 1.6f, 0f, 0f, 0f, 0f, 1f),
        ))
        assertNull(source.projectToScreen(0f, 0f, 0f))
        assertFalse(source.cinematicShotsEnabled)
    }
}
