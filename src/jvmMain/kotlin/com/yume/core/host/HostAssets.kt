package com.yume.core.host

import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class HostAssets(root: File?) {
    private val directory = root
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    fun list(): List<AssetInfo> {
        val index = loadIndex() ?: return emptyList()
        return index.mapNotNull { (assetId, item) ->
            val sha = item["sha256"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            AssetInfo(
                assetId = assetId,
                sha256 = sha,
                kind = item["kind"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                mime = item["mime"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                size = item["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0,
            )
        }
    }

    fun file(sha: String): File? {
        val item = loadIndex()?.entries?.firstOrNull {
            it.value["sha256"]?.jsonPrimitive?.contentOrNull == sha
        }?.value ?: return null
        val path = item["path"]?.jsonPrimitive?.contentOrNull ?: return null
        return File(directory, path).takeIf { it.exists() }
    }

    fun save(sha: String, assetId: String?, mime: String, data: ByteArray) {
        val root = directory ?: return
        root.mkdirs()
        val existing = loadIndex().orEmpty()
        val id = assetId ?: existing.entries.firstOrNull {
            it.value["sha256"]?.jsonPrimitive?.contentOrNull == sha
        }?.key ?: return
        val suffix = when (mime) {
            "image/png" -> ".png"
            "image/jpeg" -> ".jpg"
            "image/webp" -> ".webp"
            "audio/mpeg" -> ".mp3"
            "audio/wav" -> ".wav"
            else -> ".bin"
        }
        val file = File(root, "$id$suffix")
        file.writeBytes(data)
        val updated = existing.toMutableMap()
        updated[id] = buildJsonObject {
            put("sha256", sha)
            put("kind", if (mime.startsWith("image/")) "image" else "file")
            put("mime", mime)
            put("size", data.size)
            put("path", file.name)
            put("created_at", java.time.Instant.now().toString())
        }
        File(root, "index.json").writeText(
            JsonObject(updated).toString(),
        )
    }

    fun shaFor(assetId: String): String? =
        loadIndex()?.get(assetId)?.get("sha256")?.jsonPrimitive?.contentOrNull

    private fun loadIndex(): Map<String, JsonObject>? {
        val indexFile = directory?.let { File(it, "index.json") } ?: return null
        if (!indexFile.exists()) return emptyMap()
        return runCatching {
            val obj = json.parseToJsonElement(indexFile.readText()) as JsonObject
            obj.mapValues { it.value as JsonObject }
        }.getOrNull()
    }
}
