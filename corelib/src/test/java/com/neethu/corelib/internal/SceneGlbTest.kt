package com.neethu.corelib.internal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SceneGlbTest {
    @Test
    fun `blend specular materials request default IOR and retain authored parameters`() {
        val source = glb(
            """{
                "asset":{"version":"2.0"},
                "extensionsUsed":["KHR_materials_specular","KHR_materials_ior"],
                "materials":[
                    {"alphaMode":"BLEND","doubleSided":true,
                     "pbrMetallicRoughness":{"baseColorFactor":[0.61,0.84,0.76,0.055]},
                     "extensions":{"KHR_materials_specular":{"specularFactor":0.3}}},
                    {"alphaMode":"BLEND","extensions":{"KHR_materials_specular":{},"KHR_materials_ior":{"ior":1.33}}},
                    {"alphaMode":"BLEND","extensions":{"KHR_materials_specular":{"specularColorTexture":{"index":0}}}},
                    {"alphaMode":"BLEND","extensions":{"KHR_materials_specular":{},"KHR_materials_sheen":{}}},
                    {"alphaMode":"OPAQUE","extensions":{"KHR_materials_specular":{}}},
                    {"alphaMode":"BLEND"}
                ]
            }""".trimIndent(),
        )
        val original = GlbJson.read(ByteBuffer.wrap(source))!!
        val patched = SceneGlb.prepare(source)
        val json = GlbJson.read(patched)!!
        val materials = json.getAsJsonArray("materials")
        val ior = materials[0].asJsonObject.getAsJsonObject("extensions").remove("KHR_materials_ior")
        assertEquals(1.5, ior.asJsonObject.get("ior").asDouble, 0.0)
        assertEquals(original, json)
        val jsonLength = patched.duplicate().order(ByteOrder.LITTLE_ENDIAN).getInt(12)
        val tail = ByteArray(patched.limit() - 20 - jsonLength)
        patched.duplicate().apply { position(20 + jsonLength) }.get(tail)
        assertArrayEquals(BINARY_CHUNK, tail)
    }

    @Test
    fun `patch declares IOR once and leaves already compatible GLBs in place`() {
        val source = glb(
            """{"asset":{"version":"2.0"},"extensionsUsed":["KHR_materials_specular"],
                "materials":[{"alphaMode":"BLEND","extensions":{"KHR_materials_specular":{}}}]}""",
        )
        val patched = SceneGlb.prepare(source)
        val used = GlbJson.read(patched)!!.getAsJsonArray("extensionsUsed")
        assertEquals(listOf("KHR_materials_specular", "KHR_materials_ior"), used.map { it.asString })

        val preparedBytes = ByteArray(patched.remaining()).also { patched.get(it) }
        assertSame(preparedBytes, SceneGlb.prepare(preparedBytes).array())
        val opaque = glb("""{"asset":{"version":"2.0"},"materials":[{}]}""")
        assertSame(opaque, SceneGlb.prepare(opaque).array())
    }

    private fun glb(json: String): ByteArray {
        val jsonBytes = json.toByteArray(Charsets.UTF_8)
        val padding = (4 - jsonBytes.size % 4) % 4
        val totalLength = 20 + jsonBytes.size + padding + BINARY_CHUNK.size
        return ByteBuffer.allocate(totalLength).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x46546C67)
            putInt(2)
            putInt(totalLength)
            putInt(jsonBytes.size + padding)
            putInt(0x4E4F534A)
            put(jsonBytes)
            repeat(padding) { put(0x20.toByte()) }
            put(BINARY_CHUNK)
        }.array()
    }

    private companion object {
        val BINARY_CHUNK = byteArrayOf(4, 0, 0, 0, 'B'.code.toByte(), 'I'.code.toByte(), 'N'.code.toByte(), 0, 4, 3, 2, 1)
    }
}
