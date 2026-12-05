package com.neethu.corelib.internal

import android.util.Log
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.nio.ByteBuffer

internal object SceneGlb {
    private const val IOR = "KHR_materials_ior"
    private const val SPECULAR = "KHR_materials_specular"

    fun prepare(bytes: ByteArray): ByteBuffer {
        val original = ByteBuffer.wrap(bytes)
        return try {
            val json = GlbJson.read(original)
            if (json != null && restoreAlphaBlending(json)) GlbJson.replace(original, json) else original
        } catch (e: RuntimeException) {
            Log.w("SceneGlb", "Could not apply Filament scene material workaround", e)
            original
        }
    }

    // Filament 1.81.0 can pick the opaque sheen ubershader for BLEND + specular.
    // An explicit default IOR rules out that shader without changing the glTF material.
    private fun restoreAlphaBlending(json: JsonObject): Boolean {
        var changed = false
        json.getAsJsonArray("materials")?.forEach { entry ->
            val material = entry.asJsonObject
            if (material.get("alphaMode")?.asString != "BLEND") return@forEach
            val extensions = material.getAsJsonObject("extensions") ?: return@forEach
            val specular = extensions.getAsJsonObject(SPECULAR) ?: return@forEach
            if (extensions.size() != 1 || specular.has("specularColorTexture")) return@forEach

            extensions.add(IOR, JsonObject().apply { addProperty("ior", 1.5) })
            changed = true
        }
        if (changed) {
            val used = json.getAsJsonArray("extensionsUsed")
                ?: JsonArray().also { json.add("extensionsUsed", it) }
            if (used.none { it.asString == IOR }) used.add(IOR)
        }
        return changed
    }
}
