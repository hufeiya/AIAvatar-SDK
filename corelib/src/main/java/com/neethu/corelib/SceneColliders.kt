package com.neethu.corelib

/**
 * Public types for the scene collision sidecar `<场景名>.colliders.json`
 * (docs/collision-feasibility.md §4.1/§4.2,防穿模 P0)。
 *
 * 解析在 app 侧(SceneMetaParser.parseSceneColliders,纯 JVM 可对拍)产出本组
 * 类型,经 [AvatarController.loadScene] 传入渲染层后转成 corelib 内部的纯数学
 * 模型(internal SceneCollider/SceneCollisionWorld)参与逐帧推离——公共面只
 * 承载数据,算法在 internal 层(与 ScenePlacement/WalkBounds 同惯例)。
 *
 * 数值全部是世界系(已含场景 placement):floorY/stepHeight 显式进 sidecar,
 * 别从 meta offsetY 推算(坑 6——场景将来可能抬高)。
 */

/** 碰撞体种类:只影响调试可视化与豁免策略,算法不区分(§4.1)。 */
enum class SceneColliderKind { WALL, FURNITURE, STEP, PROP }

/**
 * 一个竖直棱柱碰撞体(§4.1):XZ 截面(hx/hz,可 yawDeg 旋转)+ 垂直区间
 * [y, y+h](y = 底面世界高)。数值是世界系(已含场景 placement)。
 */
data class SceneColliderSpec(
    val id: String,
    val kind: SceneColliderKind,
    /** 底面中心,世界系。 */
    val x: Float,
    val y: Float,
    val z: Float,
    /** XZ 半长/半宽(棱柱局部系,yaw 前)。 */
    val hx: Float,
    val hz: Float,
    /** 高:顶面 = y + h。 */
    val h: Float,
    /** 绕 Y 的朝向角(度):局部 +Z 轴指向世界 (sin yaw, 0, cos yaw)。 */
    val yawDeg: Float = 0f,
)

/**
 * `<场景名>.colliders.json` 的解析产物:[colliders] 参与水平阻挡,[floorY] /
 * [stepHeightM] 是地面上下文(P0 只透传,P1 地面高度场/登阶消费)。stepHeight
 * 默认 0.25m = 「台阶 0.16 能上、床 0.55 挡路」的一个参数两用语义(§4.3)。
 */
data class SceneCollidersSpec(
    /** 场景地板世界 y(必填——解析缺它则整个 sidecar 无效,坑 6)。 */
    val floorY: Float,
    val stepHeightM: Float = DEFAULT_STEP_HEIGHT_M,
    val colliders: List<SceneColliderSpec> = emptyList(),
) {
    companion object {
        /** §4.1 登阶阈值默认值(与 corelib 内部 SceneCollisionWorld 一致)。 */
        const val DEFAULT_STEP_HEIGHT_M = 0.25f
    }
}

/**
 * `ai_cmd colliders_scan`(§4.2 路线 B autogen)的一个候选棱柱:渲染实体世界
 * AABB 竖直棱柱化 + 启发式过滤(房间级大板剔除/微体积忽略,SceneCollisionMath
 * 的豁免规则)后的产物。数值是世界系(已含场景 placement)。
 *
 * 坑 2:gltfio 的 AssetLoader 无 NameManager,场景节点名查不回来——[id] 是
 * `entity_<entityId>`(渲染实体关联键),人类可读名靠人工修成 §4.1 格式时
 * 对照 Blender 节点表重写;[yawDeg] 恒 0(AABB 无朝向,带 yaw 的精确棱柱靠人工)。
 */
data class SceneColliderCandidate(
    val id: String,
    /** 恒 FURNITURE(几何扫描分不出语义),人工修时按 §4.1 改。 */
    val kind: SceneColliderKind = SceneColliderKind.FURNITURE,
    /** 棱柱底面中心,世界系。 */
    val x: Float,
    val y: Float,
    val z: Float,
    val hx: Float,
    val hz: Float,
    /** 高:顶面 = y + h。 */
    val h: Float,
    val yawDeg: Float = 0f,
    /** 来源渲染实体(AABB 机器的 entity,排查/对拍 GLB 节点用)。 */
    val sourceEntity: Int,
)

/** `ai_cmd colliders_debug` 命中查询的一行:挡路棱柱 id 与穿透深度(米)。 */
data class SceneColliderHit(
    val colliderId: String,
    val depthM: Float,
)
