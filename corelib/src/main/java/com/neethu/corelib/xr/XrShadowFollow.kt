package com.neethu.corelib.xr

import kotlin.math.sqrt

/**
 * 接影/灯随的纯数学半边（docs/xr-openxr-feasibility.md §3.6、C7 完整版）：
 * 三盏 SPOT 灯 rig 的整体平移与接影地面跟随的位置计算——全部输入输出为
 * **世界单位**（模型单位），无 Android/Filament 依赖，JVM 可对拍
 * （与 BoundsWalls/XrWorldMapping 同惯例）。Filament 侧的材质/网格/实体
 * 在 [XrShadowCatcherGround]。
 *
 * 灯随口径（§3.6「保持原相对偏移、跟着虚拟人平移」）：三盏灯的 rig 是围绕
 * 手机端模型中心 MODEL_CENTER（bbox 中心，世界 (0,0,−4)）排布的——
 * **刚性平移** rig 使其参考点始终对准虚拟人的 bbox 中心：
 *
 * ```
 * rigOffset = avatarCenterWorld − rigReferenceWorld
 * lightTranslation = authored + rigOffset   （authored = KEY/FILL/RIM_POSITION）
 * ```
 *
 * - 各灯 position 与 aim target 的**相对偏移逐位不变**（纯平移不改方向，
 *   MToon key light 方向也由同一组常量推导，天然一致）；
 * - Y 轴同样刚性平移：手机端 rig 参考点 = bbox 中心 y=0（脚底 = −k·halfY），
 *   XR 端脚底在世界 y=0、bbox 中心 y = +k·halfY——平移后灯高于脚底
 *   5 + k·halfY，与手机端（5 − (−k·halfY)）**逐位相等**，任意模型成立；
 * - X/Z 逐 tick 随走动更新（LocomotionEngine 只做平面位移，Y 恒定）；
 * - 照度不缩放：Filament 的 candela/距离² 按世界单位计算，保持 authored
 *   偏移即保持手机端同款照度（缩放 k 反而会变暗 k² 倍）。
 */
object XrShadowFollow {

    /**
     * 接影地面相对「虚拟地面」的下沉量（米）：面片落在脚底同一平面会与
     * 模型最低点顶点 z-fighting（脚底顶点 y 与地面同高），下沉 ~5 mm 杀掉
     * 共面闪烁，透视地面上不可见。
     */
    const val PLANE_DROP_METERS = 0.005f

    /**
     * 灯 rig 平移的死区（世界单位）：root 矩阵逐帧微动（呼吸/蒙皮不改 root，
     * 但 idle 驱动的 root 合成 motion 会有亚毫米抖动）不值得重写 3 盏灯的
     * TransformManager 组件；位移全轴低于死区 = 跳过本 tick 的 rig 写入。
     */
    const val MOVE_EPSILON_WORLD_UNITS = 1e-4f

    /**
     * 灯 rig 平移偏移：rigOffset = avatarCenter − rigReference（刚性平移，
     * 见类 KDoc）。写入 [out]（至少 3 位）。两个输入均为世界单位
     * （avatarCenter = root 矩阵作用于模型 bbox 中心；rigReference =
     * 手机端 MODEL_CENTER (0,0,−4)）。
     */
    fun rigOffset(
        avatarCenterWorldX: Float,
        avatarCenterWorldY: Float,
        avatarCenterWorldZ: Float,
        rigReferenceWorld: FloatArray,
        out: FloatArray,
    ) {
        out[0] = avatarCenterWorldX - rigReferenceWorld[0]
        out[1] = avatarCenterWorldY - rigReferenceWorld[1]
        out[2] = avatarCenterWorldZ - rigReferenceWorld[2]
    }

    /** 灯 authored 平移 + rigOffset → 灯当前平移（写入 [out] 至少 3 位）。 */
    fun lightTranslation(
        authored: FloatArray,
        offset: FloatArray,
        out: FloatArray,
    ) {
        out[0] = authored[0] + offset[0]
        out[1] = authored[1] + offset[1]
        out[2] = authored[2] + offset[2]
    }

    /** 全轴位移是否低于 [epsilon]（用于跳过 TransformManager 写入）。 */
    fun movedBeyondEpsilon(
        prevX: Float, prevY: Float, prevZ: Float,
        curX: Float, curY: Float, curZ: Float,
        epsilon: Float,
    ): Boolean {
        val dx = curX - prevX
        val dy = curY - prevY
        val dz = curZ - prevZ
        return abs(dx) > epsilon || abs(dy) > epsilon || abs(dz) > epsilon
    }

    private fun abs(v: Float): Float = if (v < 0f) -v else v

    /**
     * 定向影灯（接触阴影唯一可见的阴影源，见 [XrShadowCatcherGround] 类 KDoc）
     * 的行进方向 = normalize(to − from)（与 SoulLinkRenderer.createSpotLight 的
     * aim 同式）。from ≈ to（退化）返回 false 并给 (0,−1,0) 竖直向下兜底，
     * 不产 NaN 方向喂进 LightManager。
     *
     * @return true = 正常归一方向；false = 退化兜底。
     */
    fun sunDirection(fromX: Float, fromY: Float, fromZ: Float, toX: Float, toY: Float, toZ: Float, out: FloatArray): Boolean {
        val dx = toX - fromX
        val dy = toY - fromY
        val dz = toZ - fromZ
        val len = sqrt(dx * dx + dy * dy + dz * dz)
        if (len <= 1e-8f) {
            out[0] = 0f; out[1] = -1f; out[2] = 0f
            return false
        }
        out[0] = dx / len; out[1] = dy / len; out[2] = dz / len
        return true
    }

    /**
     * 世界位置经 root 矩阵变换（列主序 4×4，TransformManager 约定）：
     * world = M · p。用于「虚拟人 bbox 中心 = root 矩阵作用于资产 bbox 中心」
     * ——含 root 旋转（VRM0 的 Y-180 翻转 / turnTo 转身），纯读矩阵不依赖 k。
     * 写入 [out] 至少 3 位。
     */
    fun transformPoint(
        m: FloatArray,
        px: Float, py: Float, pz: Float,
        out: FloatArray,
    ) {
        out[0] = m[0] * px + m[4] * py + m[8] * pz + m[12]
        out[1] = m[1] * px + m[5] * py + m[9] * pz + m[13]
        out[2] = m[2] * px + m[6] * py + m[10] * pz + m[14]
    }
}
