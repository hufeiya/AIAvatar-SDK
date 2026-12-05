package com.neethu.corelib.internal

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Reads or replaces the first GLB chunk while preserving the bytes of all subsequent chunks. */
internal object GlbJson {
    private const val MAGIC = 0x46546C67
    private const val VERSION = 2
    private const val JSON = 0x4E4F534A
    private const val JSON_OFFSET = 20
    private val gson = GsonBuilder().disableHtmlEscaping().create()

    fun read(glb: ByteBuffer): JsonObject? {
        val src = glb.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val jsonLength = readLength(src) ?: return null
        val jsonBytes = ByteArray(jsonLength)
        src.get(jsonBytes)
        return gson.fromJson(String(jsonBytes, Charsets.UTF_8), JsonObject::class.java)
    }

    fun replace(glb: ByteBuffer, json: JsonObject): ByteBuffer {
        val src = glb.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val oldLength = requireNotNull(readLength(src))
        src.position(JSON_OFFSET + oldLength)

        val jsonBytes = gson.toJson(json).toByteArray(Charsets.UTF_8)
        val padding = (4 - jsonBytes.size % 4) % 4
        val newLength = jsonBytes.size + padding
        val totalLength = JSON_OFFSET + newLength + src.remaining()
        return ByteBuffer.allocateDirect(totalLength).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(MAGIC)
            putInt(VERSION)
            putInt(totalLength)
            putInt(newLength)
            putInt(JSON)
            put(jsonBytes)
            repeat(padding) { put(0x20.toByte()) }
            put(src)
            flip()
        }
    }

    private fun readLength(src: ByteBuffer): Int? {
        src.rewind()
        if (src.remaining() < JSON_OFFSET || src.int != MAGIC || src.int != VERSION) return null
        val totalLength = src.int
        if (totalLength !in JSON_OFFSET..src.limit()) return null
        src.limit(totalLength)
        val length = src.int
        if (src.int != JSON || length !in 0..src.remaining()) return null
        return length
    }
}
