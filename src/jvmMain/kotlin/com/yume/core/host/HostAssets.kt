package com.yume.core.host

import com.yume.core.AssetInfo
import com.yume.core.PeerAssetStore
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class HostAssets(root: File?) : PeerAssetStore {
    private val directory = root
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    override fun list(): List<AssetInfo> {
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
        return loadIndex()?.values?.firstNotNullOfOrNull { item ->
            if (item["sha256"]?.jsonPrimitive?.contentOrNull != sha) return@firstNotNullOfOrNull null
            val path = item["path"]?.jsonPrimitive?.contentOrNull ?: return@firstNotNullOfOrNull null
            File(directory, path).takeIf { it.isFile }
        }
    }

    override fun bytes(sha: String): ByteArray? = file(sha)?.readBytes()

    @Synchronized
    override fun save(sha: String, assetId: String, mime: String, data: ByteArray) {
        val id = assetId
        require(UUID.fromString(id).toString().equals(id, ignoreCase = true)) { "asset_id 不是 UUID" }
        val actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data))
        require(actual == sha) { "附件 SHA-256 不匹配" }
        val root = directory ?: return
        root.mkdirs()
        val existing = loadIndex().orEmpty()
        val suffix = when (mime) {
            "image/png" -> ".png"
            "image/jpeg" -> ".jpg"
            "image/webp" -> ".webp"
            "audio/mpeg" -> ".mp3"
            "audio/wav" -> ".wav"
            else -> ".bin"
        }
        val path = file(sha)?.relativeTo(root)?.path ?: "$sha$suffix".also { name ->
            replace(File(root, name), data)
        }
        val updated = existing.toMutableMap()
        updated[id] = buildJsonObject {
            put("sha256", sha)
            put("kind", if (mime.startsWith("image/")) "image" else "file")
            put("mime", mime)
            put("size", data.size)
            put("path", path)
            put("created_at", java.time.Instant.now().toString())
        }
        replace(File(root, "index.json"), JsonObject(updated).toString().encodeToByteArray())
    }

    private fun replace(file: File, data: ByteArray) {
        val temporary = Files.createTempFile(file.parentFile.toPath(), ".asset-", ".tmp")
        try {
            Files.write(temporary, data)
            Files.move(temporary, file.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temporary)
        }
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
