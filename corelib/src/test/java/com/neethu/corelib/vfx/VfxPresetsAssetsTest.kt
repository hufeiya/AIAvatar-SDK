package com.neethu.corelib.vfx

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 校验 [VfxPresets] 内置预设引用的每一张 [VfxTexture.Asset] 贴图以及许可证
 * 均随 `:corelib` 一起打包，确保外部消费者仅依赖 `corelib` AAR 时即可开箱使用。
 */
class VfxPresetsAssetsTest {

    private fun assetFile(rel: String) = File("src/main/assets/$rel")

    @Test
    fun `all built-in preset asset textures and licenses exist in corelib assets`() {
        assertTrue("vfx/LICENSES.md 存在", assetFile("vfx/LICENSES.md").isFile)
        val referenced = mutableSetOf<String>()
        for (preset in VfxPresets.all.values) {
            val specs = listOf(preset) + preset.layers.orEmpty()
            for (spec in specs) {
                val tex = spec.texture as? VfxTexture.Asset
                if (tex != null) {
                    assertTrue("内置贴图存在: ${tex.path}", assetFile(tex.path).isFile)
                    referenced += tex.path
                }
                for (decal in spec.decals) {
                    val decalTex = decal.texture as? VfxTexture.Asset
                    if (decalTex != null) {
                        assertTrue("内置贴花贴图存在: ${decalTex.path}", assetFile(decalTex.path).isFile)
                        referenced += decalTex.path
                    }
                }
            }
        }
        assertTrue("至少校验到内置贴图引用", referenced.isNotEmpty())
    }
}
