package com.neethu.corelib.xr

import android.util.Log
import com.google.android.filament.Box
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.IndexBuffer
import com.google.android.filament.LightManager
import com.google.android.filament.Material
import com.google.android.filament.MaterialInstance
import com.google.android.filament.RenderableManager
import com.google.android.filament.Scene
import com.google.android.filament.VertexBuffer
import com.google.android.filament.filamat.MaterialBuilder
import com.google.android.filament.filamat.MaterialPackage
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * XR 接影地面（docs/xr-openxr-feasibility.md §3.6「接触阴影」，C7 完整版）：
 * 跟随虚拟人脚下的一块**隐形**面片——材质 UNLIT + `shadowMultiplier` + 透明
 * （预乘 alpha），只在被阴影覆盖的地方把透视世界变暗。所有 Filament 资产
 * （运行时编译材质 / 四边形网格 / 定向影灯）归本类所有；位置跟随由持有方
 * （SoulLinkRenderer 的 XR 帧尾）经 [updateAt] 逐 tick 喂入——本类不做任何
 * 位置推断，纯 JVM 数学在 [XrShadowFollow]。
 *
 * **为什么需要一盏定向灯（对 §3.6 文档的代码级修正）**： filament 1.68.3 的
 * unlit 阴影接收路径（shaders/src/surface_shading_unlit.fs
 * `evaluateMaterial`）里，`color *= 1.0 − visibility` 的阴影分支被
 * `VARIANT_HAS_DIRECTIONAL_LIGHTING` 守卫——**只有场景里定向灯（DIRECTIONAL）
 * 的 shadow map 会进入这条路径**；本仓库三盏灯 rig 的 key 是 SPOT（SoulLink
 * 渲染注释：FScene::prepare 的方向灯方向合成有问题才全用 SPOT），其 shadow
 * map 走 punctual 光照循环，unlit 材质根本不采样。因此本类自带一盏
 * **castShadows=true 的 DIRECTIONAL 影灯**：方向取 key 灯同款行进方向
 * （[XrShadowFollow.sunDirection]，接触阴影与 MToon 主光方向一致），强度压到
 * 近零（MToon 是 UNLIT 材质完全无视场景灯；PBR 回退模型也几乎不被提亮），
 * 阴影明暗只由几何遮挡决定，与灯强无关。无此灯 / 双眼 View 关阴影 /
 * renderable 不 receiveShadows 三者任一 → 面片输出 vec4(0) 完全隐形（安全
 * 降级，不会出现黑盘）。
 *
 * 合成数学（§3.3 路线 A + OpenXR 层标志 TEXTURE_SOURCE_ALPHA）：材质输出
 * `rgb=0, a=maxOpacity·(1−visibility)`。rgb 恒 0 使 OpenXR 透视合成的两种
 * alpha 解释（预乘/直通）结果一致：世界亮度 × (1−a)——无阴影处 a=0 世界
 * 原样，全阴影处 a=maxOpacity 世界变暗到 (1−maxOpacity)。阴影软边由
 * filament PCF（View.ShadowType.PCF，AvatarRenderSettings.softShadows=false
 * 默认档）给出；**PCF 1024、禁 PCSS**（§3.6/AvatarRenderSettings KDoc：
 * PCSS 在 Adreno 上 1–5 FPS 悬崖，XR2 也是 Adreno）——影灯 shadowOptions
 * 显式 mapSize=1024、screenSpaceContactShadows=false。
 *
 * 阴影投射方：VRM 实体由 gltfio 建为 castShadows=true（1.68.3
 * AssetLoader.cpp:888-889），进入影灯 shadow map 即为本功能主体。面片自身
 * castShadows=false / receiveShadows=true / depthWrite=false（透明惯例，
 * VfxDecalRig 同款）；构建失败整体降级返回 null（不拖垮渲染主流程）。
 *
 * 线程约定：主线程（创建/跟随/销毁全在 tick 路径）。销毁序（坑 13 同款）：
 * 摘实体 → 毁 VB/IB → 毁 MI → 毁材质；调用方保证先于 engine.destroy()。
 */
class XrShadowCatcherGround private constructor(
    private val engine: Engine,
    private val scene: Scene,
    /** 面片半边长（世界单位）。 */
    halfExtentWorldUnits: Float,
    /** 阴影最大不透明度（0..1；全阴影处世界变暗到 1−此值）。 */
    maxOpacity: Float,
    sunDirectionXYZ: FloatArray,
) {

    private var material: Material? = null
    private var materialInstance: MaterialInstance? = null
    private var vertexBuffer: VertexBuffer? = null
    private var indexBuffer: IndexBuffer? = null
    private var planeEntity: Int = 0
    private var sunEntity: Int = 0
    private var transformInstance: Int = 0
    private var destroyed = false

    /** 面片实体变换矩阵（列主序，复用缓冲：每 tick 只改平移列）。 */
    private val planeTransform = FloatArray(16)

    init {
        try {
            val mat = compileMaterial()
            material = mat
            materialInstance = mat.createInstance().also { mi ->
                mi.setParameter(PARAM_MAX_OPACITY, maxOpacity)
                // 地面面片水平铺放：上下两面都可能被看到（头显不会低于地面），
                // 材质本体 NONE + MI 不再收（VfxDecalRig 惯例：剔除断在材质层）
                mi.setCullingMode(Material.CullingMode.NONE)
            }
            buildPlane(halfExtentWorldUnits)
            buildShadowSun(sunDirectionXYZ)
            // 缩放 bake 进变换（四边形顶点是 ±0.5 单位面片）
            for (k in 0..15) planeTransform[k] = 0f
            planeTransform[0] = halfExtentWorldUnits * 2f
            planeTransform[5] = 1f
            planeTransform[10] = halfExtentWorldUnits * 2f
            planeTransform[15] = 1f
            Log.i(TAG, "shadow catcher ON: half=%.3fu sunDir=(%.3f,%.3f,%.3f) mapSize=%d pcf=no-PCSS".format(
                halfExtentWorldUnits, sunDirectionXYZ[0], sunDirectionXYZ[1], sunDirectionXYZ[2],
                SHADOW_MAP_SIZE))
        } catch (t: Throwable) {
            // 半成品清理（材质/网格/实体可能已建一部分）——destroy() 幂等且
            // 全字段判空；清理后再置位上抛，由 create() 降级为「无接触阴影」
            runCatching { destroy() }
            destroyed = true
            throw t
        }
    }

    /**
     * 跟随虚拟人脚下（主线程，逐 tick）：面片平移到 [x]/[y]/[z]（世界单位；
     * y 已由调用方含 [XrShadowFollow.PLANE_DROP_METERS] 的地面下沉量）。
     * 平移列之外的状态在创建期已定，此处零分配。
     */
    fun updateAt(x: Float, y: Float, z: Float) {
        if (destroyed || planeEntity == 0 || transformInstance == 0) return
        planeTransform[12] = x
        planeTransform[13] = y
        planeTransform[14] = z
        engine.transformManager.setTransform(transformInstance, planeTransform)
    }

    /** 影灯/面片是否都已挂进场景（诊断日志用）。 */
    val isAttached: Boolean
        get() = !destroyed && planeEntity != 0 && sunEntity != 0

    /**
     * 幂等销毁（主线程）：摘实体 → 毁 VB/IB → 毁 MI → 毁材质（坑 13 顺序；
     * 本类拥有材质本体，与 VFX「材质归 VfxManager」不同）。engine 归宿主。
     */
    fun destroy() {
        if (destroyed) return
        destroyed = true
        if (planeEntity != 0) {
            scene.removeEntity(planeEntity)
            engine.destroyEntity(planeEntity)
            EntityManager.get().destroy(planeEntity)
            planeEntity = 0
            transformInstance = 0
        }
        if (sunEntity != 0) {
            scene.removeEntity(sunEntity)
            engine.destroyEntity(sunEntity)
            EntityManager.get().destroy(sunEntity)
            sunEntity = 0
        }
        vertexBuffer?.let { engine.destroyVertexBuffer(it) }
        indexBuffer?.let { engine.destroyIndexBuffer(it) }
        materialInstance?.let { engine.destroyMaterialInstance(it) }
        material?.let { engine.destroyMaterial(it) }
        vertexBuffer = null
        indexBuffer = null
        materialInstance = null
        material = null
    }

    // ── 构建 ─────────────────────────────────────────────────────────────────

    /**
     * 运行时编译接影材质（VfxMaterialFactory 生命周期先例：filamat 与引擎
     * 同版本保证 .filamat 兼容；MOBILE 平台 + SIZE 优化）。
     */
    private fun compileMaterial(): Material {
        MaterialBuilder.init()
        val builder = MaterialBuilder()
            .name(MATERIAL_NAME)
            .platform(MaterialBuilder.Platform.MOBILE)
            .optimization(MaterialBuilder.Optimization.SIZE)
            .shading(MaterialBuilder.Shading.UNLIT)              // 无 IBL/灯照明，纯阴影系数
            .blending(MaterialBuilder.BlendingMode.TRANSPARENT)  // 预乘 alpha（ONE / 1−SRC_ALPHA）
            .shadowMultiplier(true)                              // baseColor 整体乘 (1−visibility)
            .depthWrite(false)                                   // 透明惯例（VfxMaterialFactory 同款）
            .culling(MaterialBuilder.CullingMode.NONE)
            .doubleSided(false)
            .uniformParameter(MaterialBuilder.UniformType.FLOAT, PARAM_MAX_OPACITY)
            .material(
                """
                void material(inout MaterialInputs material) {
                    prepareMaterial(material);
                    // rgb 恒 0（预乘语义下不发光不增亮）；alpha = 最大不透明度，
                    // shadowMultiplier 路径把它整体乘 (1−visibility)：无阴影 →
                    // a=0 完全透明，全阴影 → a=maxOpacity，世界变暗到 1−maxOpacity。
                    material.baseColor = vec4(0.0, 0.0, 0.0, materialParams.maxOpacity);
                }
                """.trimIndent()
            )
        val pkg: MaterialPackage = builder.build()
        check(pkg.isValid) { "XrShadowCatcherGround material failed to compile" }
        return Material.Builder().payload(pkg.buffer, pkg.buffer.remaining()).build(engine)
    }

    /** ±0.5 单位水平四边形（OBJECT 域，Y=0），缩放由实体变换承担。 */
    private fun buildPlane(halfExtentWorldUnits: Float) {
        // 4 顶点 POSITION(Float3)，stride 12B
        val vertices = floatArrayOf(
            -0.5f, 0f, -0.5f,
            0.5f, 0f, -0.5f,
            0.5f, 0f, 0.5f,
            -0.5f, 0f, 0.5f,
        )
        val indices = shortArrayOf(0, 1, 2, 0, 2, 3)

        val vb = VertexBuffer.Builder()
            .bufferCount(1)
            .vertexCount(4)
            .attribute(
                VertexBuffer.VertexAttribute.POSITION, 0,
                VertexBuffer.AttributeType.FLOAT3, 0, 12)
            .build(engine)
        val fb = ByteBuffer.allocateDirect(vertices.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        fb.asFloatBuffer().put(vertices)
        vb.setBufferAt(engine, 0, fb)

        val ib = IndexBuffer.Builder()
            .indexCount(6)
            .bufferType(IndexBuffer.Builder.IndexType.USHORT)
            .build(engine)
        val bb = ByteBuffer.allocateDirect(indices.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        bb.asShortBuffer().put(indices)
        ib.setBuffer(engine, bb)

        val entity = EntityManager.get().create()
        RenderableManager.Builder(1)
            // builder 不从顶点数据算 AABB（空盒 PreconditionPanic，VfxDecalRig 新坑 1）
            .culling(false)
            .castShadows(false)     // 面片不投影（它就是接收面）
            .receiveShadows(true)   // 接收定向影灯 shadow map（unlit+shadowMultiplier 变体前提）
            .boundingBox(Box(0f, 0f, 0f, halfExtentWorldUnits * 2f, 0.01f, halfExtentWorldUnits * 2f))
            .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, vb, ib, 0, 6)
            .material(0, materialInstance!!)
            .build(engine, entity)
        engine.transformManager.create(entity)
        scene.addEntity(entity)
        planeEntity = entity
        transformInstance = engine.transformManager.getInstance(entity)
        vertexBuffer = vb
        indexBuffer = ib
    }

    /**
     * 定向影灯（接触阴影的唯一阴影源，类 KDoc）：方向 = key 灯行进方向，
     * 强度近零（不参与照明，只产 shadow map），PCF 1024 / 无接触阴影（§3.6
     * 禁 PCSS——Adreno 悬崖）。TransformManager 组件必须建（SoulLinkRenderer.
     * createLightEntity 注释：无 transform 的灯会回落 instance 0 吃到别人的
     * 变换，方向被搅乱）。
     */
    private fun buildShadowSun(sunDirectionXYZ: FloatArray) {
        val entity = EntityManager.get().create()
        LightManager.Builder(LightManager.Type.DIRECTIONAL)
            .color(1.0f, 1.0f, 1.0f)
            .intensity(SUN_INTENSITY_LUX)
            .direction(sunDirectionXYZ[0], sunDirectionXYZ[1], sunDirectionXYZ[2])
            .castShadows(true)
            .shadowOptions(
                LightManager.ShadowOptions().apply {
                    mapSize = SHADOW_MAP_SIZE                 // §3.6:PCF 1024
                    screenSpaceContactShadows = false         // 禁 PCSS(SSCS 是其 SS 路径)
                    stable = true                             // 正交纹格吸附,随头动阴影边不游
                }
            )
            .build(engine, entity)
        engine.transformManager.create(entity)
        scene.addEntity(entity)
        sunEntity = entity
    }

    companion object {
        private const val TAG = "AvatarXR"
        private const val MATERIAL_NAME = "xr_shadow_catcher"
        private const val PARAM_MAX_OPACITY = "maxOpacity"

        /**
         * 影灯强度（lux）：近零——MToon(UNLIT) 无视场景灯、PBR 回退模型提亮
         * ~0.5%（key 灯在主体上 ~9×10⁴ lux），而 shadow map 明暗只由几何遮挡
         * 决定与强度无关。
         */
        const val SUN_INTENSITY_LUX = 500f

        /** 影灯 shadow map 边长（§3.6:PCF 1024;2048 起在 Adreno 上掉帧）。 */
        const val SHADOW_MAP_SIZE = 1024

        /**
         * 创建接影地面（整体降级：材质编译/网格/影灯任一失败 → null + 日志，
         * 不抛出——渲染主流程不因接触阴影挂掉）。
         *
         * @param engine                宿主注入的共享组引擎（拥有者归宿主）。
         * @param scene                 XR 双眼渲的场景（SoulLink 的 modelViewer.scene）。
         * @param halfExtentWorldUnits  面片半边长（世界单位；建议 虚拟人臂展
         *                              半径 × 1.5 ≈ 0.6 m 换算）。
         * @param maxOpacity            全阴影处的不透明度（0..1；世界变暗到 1−此值）。
         * @param sunDirectionXYZ       影灯行进方向（已归一，[XrShadowFollow.sunDirection]）。
         */
        fun create(
            engine: Engine,
            scene: Scene,
            halfExtentWorldUnits: Float,
            maxOpacity: Float,
            sunDirectionXYZ: FloatArray,
        ): XrShadowCatcherGround? = try {
            XrShadowCatcherGround(engine, scene, halfExtentWorldUnits, maxOpacity, sunDirectionXYZ)
        } catch (t: Throwable) {
            Log.e(TAG, "shadow catcher 创建失败(降级:无接触阴影)", t)
            null
        }
    }
}
