package com.neethu.corelib.internal

/**
 * 相机位姿来源收口（docs/xr-openxr-feasibility.md §4.2 C4、§2.3「9 处读相机
 * 位姿」）。此前 SoulLinkRenderer 直接读 `cameraManipulator.getLookAt` /
 * `modelViewer.camera` 的调用点全部改走本接口：
 *
 * - VFX 朝向（vfxHost.vfxCameraLookAt，Billboard 面向相机）；
 * - 手柄/ai_cmd pad 相对方向（updateDriveAxes，「相机相对」语义）；
 * - 防遮挡剖切（updateSceneOcclusion / occlusionDebugString 的相机→身体检测线）；
 * - 对视链（cameraLookAt → AvatarController.getCameraLookAt:1151 →
 *   orchestrator FaceDriver.kt:347 `GazeMode.CAMERA`，取 eye 看向用户）；
 * - 电影运镜（updateCameraShot 的三处 getLookAt 闭环测量）；
 * - projectToScreen 屏幕投影（思考气泡跟随）；
 * - 景深对焦（applyViewSettings 的 setFocusDistance）；
 * - skybox 曝光（currentSkyboxEnvLuminance 的 aperture/shutter/sensitivity）。
 *
 * 两个实现：
 * - **手机**（[ManipulatorCameraPoseSource]，默认）：委托现有读取面，行为
 *   逐位不变（同一 getLookAt/同一相机矩阵路径）。
 * - **XR**（`com.neethu.corelib.xr.XRHeadCameraPoseSource`）：从 XrStereoFrame
 *   双眼位姿合成头部位姿（STAGE 米制经 XrWorldMapping 映射到世界单位）——
 *   对视链路自然看向头部位姿 = 看向用户眼睛（FaceDriver GazeMode.CAMERA
 *   生效）；手柄相对方向 = 头部朝向相对（方案 §5「摇杆」行）；运镜
 *   setCameraShot*、剖切、景深、projectToScreen 停用（no-op / 返回 null /
 *   cinematicShotsEnabled=false，绝不崩）；曝光返回与双眼相机相同的
 *   `setExposure(16, 1/125, 100)` 常量（§3.4 曝光同步）。
 *
 * 线程语义与既有调用点一致：主线程读（tick / cameraLookAt 契约）。
 */
internal interface CameraPoseSource {

    /**
     * 当前相机眼位/注视点/up（世界单位）。结果写入调用方缓冲（各 ≥3 位），
     * 帧循环内零分配（与原 cameraManipulator.getLookAt 直读同口径）。
     */
    fun lookAt(outEye: FloatArray, outTarget: FloatArray, outUp: FloatArray)

    /**
     * 世界坐标 → 归一化屏幕坐标 `[u, v]`（u 左→右、v 上→下，各 0..1）；
     * 背对相机/视锥外/停用（XR）= null（调用方隐藏）。
     */
    fun projectToScreen(x: Float, y: Float, z: Float): FloatArray?

    /**
     * 景深对焦（applyViewSettings 的 DOF 块，settings.depthOfFieldEnabled 时
     * 调用）：手机按 MODEL_CENTER 距离写 Camera.setFocusDistance；XR 后处理
     * 已关（路线 A §3.3）→ no-op。
     */
    fun applyDepthOfFieldFocus()

    /**
     * 相机曝光三元组写入 [out]（`[aperture, shutterSpeed, sensitivity]`，
     * ≥3 位）：currentSkyboxEnvLuminance 的亮度补偿基准（docs/skybox.md 坑 9）。
     */
    fun cameraExposure(out: FloatArray)

    /**
     * 电影运镜（setCameraShot 系 / setCameraShotSolved 的闭环 steering）是否可用：
     * 手机 true；XR false = setCameraShot 系停用为 no-op（头显无 2D 取景概念）。
     */
    val cinematicShotsEnabled: Boolean
}

/**
 * 手机默认实现：逐位委托现有读取面（cameraManipulator.getLookAt /
 * modelViewer.camera 矩阵与曝光）。委托以函数注入（SoulLinkRenderer 装配
 * 时闭包自有私有成员），本类自身零 Android/Filament 依赖 → 纯 JVM 可对拍
 * 「委托即等价」（CameraPoseSourceTest）。
 */
internal class ManipulatorCameraPoseSource(
    /** cameraManipulator.getLookAt 委托（手机唯一位姿权威，原样透传缓冲）。 */
    private val getLookAt: (outEye: FloatArray, outTarget: FloatArray, outUp: FloatArray) -> Unit,
    /** ScreenProjector.project 委托（modelViewer.camera 视图/投影矩阵口径）。 */
    private val project: (x: Float, y: Float, z: Float) -> FloatArray?,
    /** 景深对焦委托（modelViewer.camera.getPosition + setFocusDistance 原块）。 */
    private val depthOfFieldFocus: () -> Unit,
    /** 相机曝光读取委托（modelViewer.camera.aperture/shutterSpeed/sensitivity）。 */
    private val exposure: (out: FloatArray) -> Unit,
) : CameraPoseSource {

    override fun lookAt(outEye: FloatArray, outTarget: FloatArray, outUp: FloatArray) {
        getLookAt(outEye, outTarget, outUp)
    }

    override fun projectToScreen(x: Float, y: Float, z: Float): FloatArray? = project(x, y, z)

    override fun applyDepthOfFieldFocus() = depthOfFieldFocus()

    override fun cameraExposure(out: FloatArray) = exposure(out)

    override val cinematicShotsEnabled: Boolean get() = true
}
