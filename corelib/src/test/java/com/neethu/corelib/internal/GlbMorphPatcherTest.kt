package com.neethu.corelib.internal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GlbMorphPatcherTest {
    @Test
    fun `sparse morphs share a zero base without changing their deltas`() {
        val sparse = """{"count":1,"indices":{"bufferView":0,"componentType":5121},"values":{"bufferView":1}}"""
        val bin = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(1)
            putFloat(0.5f)
            putFloat(-0.25f)
            putFloat(0.125f)
            putFloat(0f)
            putFloat(0f)
            putFloat(0f)
        }.array()
        val original = glb(
            """{
              "asset":{"version":"2.0"},
              "buffers":[{"byteLength":28}],
              "bufferViews":[
                {"buffer":0,"byteOffset":0,"byteLength":1},
                {"buffer":0,"byteOffset":4,"byteLength":12},
                {"buffer":0,"byteOffset":16,"byteLength":12}
              ],
              "accessors":[
                {"componentType":5126,"type":"VEC3","count":3,"sparse":$sparse},
                {"componentType":5126,"type":"VEC3","count":2,"sparse":$sparse},
                {"componentType":5126,"type":"VEC3","count":1,"bufferView":2},
                {"componentType":5126,"type":"VEC3","count":3,"sparse":$sparse}
              ],
              "meshes":[
                {"primitives":[{"targets":[{"POSITION":0}]},{"targets":[{"POSITION":0}]}]},
                {"primitives":[{"targets":[{"POSITION":1,"NORMAL":2}]}]}
              ]
            }""".trimIndent(),
            bin,
        )
        val rawJson = GlbMToon.readJson(original.duplicate())!!
        val patched = GlbMorphPatcher.prepareForFilament(original)
        val json = GlbMToon.readJson(patched.duplicate())!!
        val views = json.getAsJsonArray("bufferViews")
        assertEquals(4, views.size())
        val zeroView = views[3].asJsonObject
        assertEquals(0, zeroView.get("buffer").asInt)
        assertEquals(bin.size, zeroView.get("byteOffset").asInt)
        assertEquals(36, zeroView.get("byteLength").asInt)
        assertEquals(64, json.getAsJsonArray("buffers")[0].asJsonObject.get("byteLength").asInt)

        val accessors = json.getAsJsonArray("accessors")
        for (index in 0..1) {
            val accessor = accessors[index].asJsonObject
            assertEquals(3, accessor.get("bufferView").asInt)
            assertEquals(rawJson.getAsJsonArray("accessors")[index].asJsonObject["sparse"], accessor["sparse"])
        }
        assertEquals(2, accessors[2].asJsonObject.get("bufferView").asInt)
        assertFalse(accessors[3].asJsonObject.has("bufferView"))

        val chunks = patched.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(chunks.limit(), chunks.getInt(8))
        chunks.position(20 + chunks.getInt(12))
        assertEquals(64, chunks.int)
        assertEquals(0x004E4942, chunks.int)
        assertArrayEquals(bin, ByteArray(bin.size).also(chunks::get))
        assertArrayEquals(ByteArray(36), ByteArray(36).also(chunks::get))
        assertFalse(chunks.hasRemaining())

        assertSame(patched, GlbMorphPatcher.prepareForFilament(patched))
        assertTrue(patched.position() == 0)
    }

    private fun glb(json: String, bin: ByteArray): ByteBuffer {
        val jsonBytes = json.toByteArray(Charsets.UTF_8)
        val padding = (4 - jsonBytes.size % 4) % 4
        val length = 28 + jsonBytes.size + padding + bin.size
        return ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x46546C67)
            putInt(2)
            putInt(length)
            putInt(jsonBytes.size + padding)
            putInt(0x4E4F534A)
            put(jsonBytes)
            repeat(padding) { put(0x20.toByte()) }
            putInt(bin.size)
            putInt(0x004E4942)
            put(bin)
            rewind()
        }
    }
}
