package com.neethu.corelib.internal

import com.neethu.corelib.ContactKind
import com.neethu.corelib.ContactPosePhase
import com.neethu.corelib.ContactPoseRequest
import com.neethu.corelib.ContactPoseResult
import com.neethu.corelib.ContactPoseSnapshot

/**
 * Contact pose state machine (scene interaction alignment): walks end at an
 * approach point, then this controller rotates the body into the contact
 * orientation, samples the actual hips bone world position and slides the
 * root so the hips land on the furniture contact surface
 * (rootTranslation += targetContactWorld − measuredContactWorld — the asset
 * README's alignment formula).
 *
 * SIT plays an optional stand→sit transition one-shot first (the seated pose
 * must exist before the hips can be measured), crossfades into the seated
 * loop clip while the root slides onto the seat. LIE has no lying clip in the
 * built-in library — the standing pose is rotated flat via the supine root
 * rotation ([ContactPoseMath.lieTargetMatrix]) and keeps the idle loop.
 *
 * Every phase animates the root matrix between captured snapshots, so
 * interruptions (clear mid-transition) always converge back to the exact
 * stand matrix captured at pose start — rotation slerp + translation lerp
 * preserve the baked unit-cube scale and the VRM0 Y-180 flip. One carve-out:
 * a request carrying a [ContactPoseRequest.dismountX] triplet reroutes the
 * exit translation to that landing point (bed-edge floor) while the
 * rotation/scale columns still come from the stand matrix — see
 * [dismountLanding].
 *
 * Glue only: transform/clip access arrives as lambdas from SoulLinkRenderer;
 * the math lives in [ContactPoseMath] (JVM tested). Runs on the Choreographer
 * thread inside the renderer's frame callback, after locomotion.
 */
internal class ContactPoseController(
    /** Current avatar root matrix (column-major 4×4) or null when no model. */
    private val getRootMatrix: () -> FloatArray?,
    /** World position of the hips bone (3 floats) or null when unresolved. */
    private val getHipsWorld: () -> FloatArray?,
    /** Crossfade-play a VRMA from assets (returns false when load fails). */
    private val playClip: (assetPath: String, loop: Boolean, fadeSeconds: Float) -> Boolean,
    /** Whether a one-shot VRMA is currently playing (transition edge source). */
    private val isOneShotActive: () -> Boolean,
    /**
     * Root matrix → belly heading (radians). Lives renderer-side: VRM 0.x's
     * baked Y-180 flip negates matrix column 2, so the sign is model-specific.
     */
    private val headingOf: (FloatArray) -> Float,
    /**
     * Called when EXITING completes with the restored stand matrix — the
     * absolute yaw changes above bypassed the locomotion engine's internal
     * heading, so the renderer resyncs it here.
     */
    private val onReturnToStand: (FloatArray) -> Unit,
    /** Renderer-side logging. */
    private val onLog: (String) -> Unit,
) {

    companion object {
        /** Stand→sit turn duration (seconds) before the alignment slide. */
        private const val SIT_TURN_SECONDS = 0.35f

        /** Direct sit (no transition clip): pose-settle grace before aligning. */
        private const val SIT_SETTLE_SECONDS = 0.5f

        /** Lie rotation duration (standing → supine). */
        private const val LIE_TURN_SECONDS = 0.5f

        /** Root slide onto the contact surface (alignment). */
        private const val ALIGN_SLIDE_SECONDS = 0.35f

        /** Return to the stand matrix on clear. */
        private const val EXIT_SECONDS = 0.6f

        /** 视为「定姿中」的相位窗（activeRequest 的有效窗口；EXITING 起身中不豁免）。 */
        private val POSED_PHASES = setOf(
            ContactPosePhase.ENTERING,
            ContactPosePhase.ALIGNING,
            ContactPosePhase.HOLDING,
        )
    }

    private var phase = ContactPosePhase.NONE
    private var kind: ContactKind? = null
    private var request: ContactPoseRequest? = null

    /** Root matrix captured when the pose engaged — the exit target. */
    private var standMatrix = FloatArray(16)

    // Phase animation: root matrix interpolated from → to with smoothstep t.
    private var animFrom = FloatArray(16)
    private var animTo = FloatArray(16)
    private var animT = 0f
    private var animDur = 0f

    /** ENTERING (SIT): wait for the stand→sit one-shot to finish before aligning. */
    private var waitingOneShot = false

    /** ENTERING (SIT, no transition clip): settle grace before aligning. */
    private var settleRemaining = 0f

    /** Hips target in world space (contact + lift), computed from the request. */
    private var hipsTarget = FloatArray(3)

    /** True once the hips landed on the contact surface (HOLDING). */
    private var aligned = false

    val isActive: Boolean get() = phase != ContactPosePhase.NONE

    fun snapshot(): ContactPoseSnapshot = ContactPoseSnapshot(phase, kind, aligned)

    /**
     * 当前生效的接触请求（相机 P1 接触家具豁免的反查锚源，§4.3）：坐/躺
     * 定姿进行中（ENTERING/ALIGNING/HOLDING）返回原请求（含接触点 x/y/z 与
     * LIE 的脚→头轴 yawDeg）；NONE/EXITING 返回 null（起身中不豁免）。
     */
    fun activeRequest(): ContactPoseRequest? = request?.takeIf { phase in POSED_PHASES }

    /** Reset without restoring the root (model reload — the old root is gone). */
    fun reset() {
        phase = ContactPosePhase.NONE
        kind = null
        request = null
        aligned = false
        waitingOneShot = false
    }

    fun apply(req: ContactPoseRequest): ContactPoseResult {
        val root = getRootMatrix() ?: return ContactPoseResult.NO_MODEL
        if (phase != ContactPosePhase.NONE) return ContactPoseResult.BUSY
        if (!req.x.isFinite() || !req.y.isFinite() || !req.z.isFinite() ||
            !req.yawDeg.isFinite() || req.hipsLiftMeters.isNaN()
        ) {
            return ContactPoseResult.INVALID_TARGET
        }
        standMatrix = root.clone()
        this.request = req
        this.kind = req.kind
        this.aligned = false
        hipsTarget = floatArrayOf(req.x, req.y + req.hipsLiftMeters, req.z)

        when (req.kind) {
            ContactKind.SIT -> {
                animFrom = root.clone()
                animTo = root.clone()
                val turn = Math.toRadians(req.yawDeg.toDouble()).toFloat() - headingOf(root)
                ContactPoseMath.rotateAroundY(animTo, turn)
                waitingOneShot = false
                settleRemaining = SIT_SETTLE_SECONDS
                if (req.sitInClipAssetPath != null) {
                    if (!playClip(req.sitInClipAssetPath, false, 0f)) {
                        reset()
                        return ContactPoseResult.LOAD_FAILED
                    }
                    waitingOneShot = true
                } else if (req.sitLoopClipAssetPath != null) {
                    if (!playClip(req.sitLoopClipAssetPath, true, 0.4f)) {
                        reset()
                        return ContactPoseResult.LOAD_FAILED
                    }
                }
                animDur = SIT_TURN_SECONDS
                animT = 0f
                phase = ContactPosePhase.ENTERING
            }
            ContactKind.LIE -> {
                animFrom = root.clone()
                // 传入当前站立 heading（SIT 的 turn 归一同款权威）：翻倒前先把
                // 脸归到世界 +Z，保证恒仰卧（P1 验收⑤俯卧修复，见
                // ContactPoseMath.lieTargetMatrix 头注）。
                animTo = ContactPoseMath.lieTargetMatrix(root, req.yawDeg, headingOf(root))
                animDur = LIE_TURN_SECONDS
                animT = 0f
                waitingOneShot = false
                phase = ContactPosePhase.ENTERING
            }
        }
        onLog("contact pose ${req.kind} → ENTERING target=(%.2f, %.2f, %.2f) yaw=%.0f"
            .format(req.x, req.y, req.z, req.yawDeg))
        return ContactPoseResult.STARTED
    }

    /** Stand back up (restore the captured stand matrix). False when idle. */
    fun clear(): Boolean {
        if (phase == ContactPosePhase.NONE) return false
        val req = request
        if (req?.kind == ContactKind.SIT && req.standUpClipAssetPath != null) {
            // One-shot sit→stand rides on the root return animation; the
            // engine auto-takes over idle when it finishes.
            playClip(req.standUpClipAssetPath, false, 0f)
        }
        val landing = dismountLanding(req)
        animFrom = currentMatrix()
        animTo = standMatrix.clone()
        landing?.let { d ->
            // §9.1 下床落点：只换平移 lerp 目标，旋转/缩放列保持 stand 矩阵
            // （起身姿势、烘焙翻转、heading 重同步全不变）。
            animTo[12] = d[0]
            animTo[13] = d[1]
            animTo[14] = d[2]
        }
        animT = 0f
        animDur = EXIT_SECONDS
        waitingOneShot = false
        phase = ContactPosePhase.EXITING
        onLog(
            if (landing == null) "contact pose → EXITING (back to stand matrix)"
            else "contact pose → EXITING (back to stand matrix, dismount=(%.2f, %.2f, %.2f))"
                .format(landing[0], landing[1], landing[2]),
        )
        return true
    }

    /**
     * Advance one frame. Returns the root matrix to write, or null when the
     * root needs no change this frame (also null while idle).
     */
    fun update(dtSeconds: Float): FloatArray? {
        if (phase == ContactPosePhase.NONE) return null
        animT = (animT + if (animDur > 0f) dtSeconds / animDur else 1f).coerceAtMost(1f)
        val current = currentMatrix()

        when (phase) {
            ContactPosePhase.ENTERING -> {
                val rotationDone = animT >= 1f
                val clipDone = !waitingOneShot || !isOneShotActive()
                if (waitingOneShot && !clipDone) return current
                if (!rotationDone) return current
                if (!waitingOneShot) {
                    // No transition clip: hold the settle grace so the
                    // crossfade lands before the hips are measured.
                    settleRemaining -= dtSeconds
                    if (settleRemaining > 0f) return current
                }
                startAligning(current)
                return current
            }
            ContactPosePhase.ALIGNING -> {
                if (animT >= 1f) {
                    phase = ContactPosePhase.HOLDING
                    aligned = true
                    onLog("contact pose aligned → HOLDING (hips on contact)")
                }
                return current
            }
            ContactPosePhase.HOLDING -> return null
            ContactPosePhase.EXITING -> {
                if (animT >= 1f) {
                    phase = ContactPosePhase.NONE
                    kind = null
                    request = null
                    aligned = false
                    // Absolute yaw changes above bypassed the locomotion
                    // engine's internal heading — the renderer resyncs it.
                    onReturnToStand(animTo)
                }
                return current
            }
            else -> return null
        }
    }

    private fun startAligning(current: FloatArray) {
        val req = request ?: run {
            phase = ContactPosePhase.HOLDING
            return
        }
        val hips = getHipsWorld()
        if (hips == null) {
            onLog("contact pose: hips bone unresolved — skip alignment, HOLDING")
            phase = ContactPosePhase.HOLDING
            return
        }
        if (req.sitLoopClipAssetPath != null && req.kind == ContactKind.SIT &&
            req.sitInClipAssetPath != null
        ) {
            // Transition just finished: crossfade into the seated loop.
            playClip(req.sitLoopClipAssetPath, true, 0.3f)
        }
        animFrom = current
        animTo = current.clone()
        for (i in 0..2) {
            animTo[12 + i] += hipsTarget[i] - hips[i]
        }
        animT = 0f
        animDur = ALIGN_SLIDE_SECONDS
        phase = ContactPosePhase.ALIGNING
        onLog(
            "contact pose → ALIGNING hips (%.2f, %.2f, %.2f) → (%.2f, %.2f, %.2f)".format(
                hips[0], hips[1], hips[2], hipsTarget[0], hipsTarget[1], hipsTarget[2],
            ),
        )
    }

    /**
     * Stand-up landing point from the request, or null when the exit must
     * return to the captured stand matrix exactly as before: no triplet, a
     * ragged one (all-or-nothing — the app coordinator already drops short
     * arrays upstream), or a non-finite component (broken asset data must not
     * poison the root lerp with NaN; falling back to the stand matrix is the
     * pre-dismount behavior).
     *
     * §9.1 下床落点: standing up mid-bed must not drop the body back onto the
     * mattress, so the exit translation lerp targets the bed-edge floor point
     * instead (x/z straight from the anchor, y = scene floor real height).
     *
     * §10 坑4: the dismount move is a legal teleport inside the pose chain
     * and does not participate in the P0 horizontal resolve — same exemption
     * line as every other pose-driven root move (SoulLinkRenderer's
     * collisionSuspended = contactPose.isActive, EXITING included), so the
     * slide off the mattress is never pushed back onto it. The counterpart
     * obligation sits in the calibration: the landing point must be a valid
     * standing spot OUTSIDE the bed collider footprint (bed_approach-side
     * floor; dream_bedroom keeps 0.5m to the footprint edge > body radius
     * 0.20m) so the first post-exit frame is penetration-free, and the bed
     * top (height above floor ≫ stepHeight) stays unclimbable on foot so the
     * walk channel and the pose channel never interfere (§9.2).
     */
    private fun dismountLanding(req: ContactPoseRequest?): FloatArray? {
        val dx = req?.dismountX ?: return null
        val dy = req.dismountY ?: return null
        val dz = req.dismountZ ?: return null
        if (!dx.isFinite() || !dy.isFinite() || !dz.isFinite()) return null
        return floatArrayOf(dx, dy, dz)
    }

    /** Interpolated matrix between [animFrom] and [animTo] at the eased phase. */
    private fun currentMatrix(): FloatArray {
        val t = ContactPoseMath.ease(animT)
        val q = ContactPoseMath.slerp(
            ContactPoseMath.toQuaternion(animFrom),
            ContactPoseMath.toQuaternion(animTo),
            t,
        )
        val out = ContactPoseMath.withRotation(animFrom, q)
        for (i in 0..2) {
            out[12 + i] = animFrom[12 + i] + t * (animTo[12 + i] - animFrom[12 + i])
        }
        return out
    }
}
