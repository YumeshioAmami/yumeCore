package com.yume.core

import com.yume.core.manifest.EntityManifest
import com.yume.core.manifest.LoadedModule
import com.yume.core.manifest.ModuleManifest
import com.yume.core.storage.Database
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

class YumeCore(
    modules: List<LoadedModule>,
    private val database: Database,
    private val deviceId: String,
    private val productId: String,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val moduleById = modules.associateBy { it.manifest.moduleId }
    private val eventBus = EventBus()

    init {
        require(moduleById.size == modules.size) { "duplicate module_id" }
        createInternalTables()
        modules.forEach(::registerModule)
        modules.forEach { validateSchema(it.manifest) }
    }

    fun modules(): List<LoadedModule> = moduleById.values.toList()

    fun events(after: String? = null): Flow<CoreEvent> = eventBus.events(after)

    fun eventHistory(after: String? = null): List<CoreEvent> = eventBus.history(after)

    fun read(request: ReadRequest): ReadResult {
        val entity = resolve(request.moduleId, request.entity)
        require(request.limit > 0) { "limit must be positive" }

        val sql = StringBuilder("SELECT * FROM ${quote(entity.name)}")
        val args = mutableListOf<Any?>()
        val filters = mutableListOf<String>()

        if ("deleted_at" in entity.columns) {
            filters += "${quote("deleted_at")} IS NULL"
        }
        request.filter.forEach { (name, value) ->
            require(name in entity.columns) { "unknown filter column: $name" }
            if (value is JsonNull) {
                filters += "${quote(name)} IS NULL"
            } else {
                filters += "${quote(name)} = ?"
                args += toDatabaseValue(entity, name, value)
            }
        }
        if (request.cursor != null) {
            val cursor = json.decodeFromString<JsonArray>(request.cursor)
            require(cursor.size == orderColumns(entity).size) { "invalid cursor" }
            filters += cursorFilter(entity, cursor, args)
        }
        if (filters.isNotEmpty()) {
            sql.append(" WHERE ").append(filters.joinToString(" AND "))
        }
        sql.append(" ORDER BY ")
            .append(orderColumns(entity).joinToString(", ") { quote(it) })
            .append(" LIMIT ?")
        args += request.limit + 1

        val rows = database.query(sql.toString(), args)
        val items = rows.take(request.limit).map { rowToJson(entity, it) }
        val nextCursor = if (rows.size > request.limit) {
            encodeCursor(entity, rows[request.limit - 1])
        } else {
            null
        }
        return ReadResult(items, nextCursor)
    }

    fun write(request: WriteRequest): WriteResult {
        val entity = resolve(request.moduleId, request.entity)
        var entityId = ""
        var friendId: String? = null

        val record = database.transaction {
            when (request.op) {
                WriteOp.CREATE -> {
                    val values = mutableMapOf<String, JsonElement>()
                    request.data.forEach { (key, value) -> values[key] = value }
                    ensureCreateValues(entity, values)
                    val key = entity.key.map { values.getValue(it) }
                    entityId = encodeEntityId(entity, key)
                    friendId = values["friend_id"]?.jsonText()
                    insertRow(entity, values)
                    if (entity.sync) recordOutbox(request.moduleId, entity, entityId)
                    readRowByKey(entity, key)?.let { rowToJson(entity, it) }
                }

                WriteOp.UPDATE -> {
                    val key = entity.key.map {
                        requireNotNull(request.data[it]) { "missing key column: $it" }
                    }
                    entityId = encodeEntityId(entity, key)
                    friendId = request.data["friend_id"]?.jsonText()
                    updateRow(entity, request.data, setTimestamp = true)
                    if (entity.sync) recordOutbox(request.moduleId, entity, entityId)
                    readRowByKey(entity, key)?.let { rowToJson(entity, it) }
                }

                WriteOp.DELETE -> {
                    require("deleted_at" in entity.columns) {
                        "entity ${entity.name} has no deleted_at"
                    }
                    val key = entity.key.map {
                        requireNotNull(request.data[it]) { "missing key column: $it" }
                    }
                    entityId = encodeEntityId(entity, key)
                    friendId = request.data["friend_id"]?.jsonText()
                    softDelete(entity, key)
                    if (entity.sync) {
                        recordOutbox(request.moduleId, entity, entityId)
                        recordTombstone(request.moduleId, entity, entityId)
                    }
                    null
                }
            }
        }

        emitModuleChanged(request.moduleId, entity.name, request.op, entityId, friendId)
        return WriteResult(record)
    }

    fun pull(request: SyncPullRequest): SyncPullResult = pull(request, null)

    fun pullForPeer(peerId: String, request: SyncPullRequest): SyncPullResult =
        pullGranted(request, grants(peerId))

    internal fun pullGranted(request: SyncPullRequest, grants: List<GrantRecord>): SyncPullResult =
        pull(request, grants.groupBy { it.moduleId })

    private fun pull(request: SyncPullRequest, grantsByModule: Map<String, List<GrantRecord>>?): SyncPullResult {
        val requested = request.moduleIds.ifEmpty { moduleById.keys.toList() }
        val moduleIds = if (grantsByModule == null) requested else requested.filter { it in grantsByModule }
        if (moduleIds.isEmpty()) return SyncPullResult(request.cursor)

        val placeholders = moduleIds.joinToString(", ") { "?" }
        val rows = database.query(
            """
            SELECT module_id, entity_type, entity_id, changed_at
            FROM sync_outbox
            WHERE changed_at > ? AND module_id IN ($placeholders)
            ORDER BY changed_at, entity_type, entity_id
            """.trimIndent(),
            listOf(request.cursor ?: "") + moduleIds,
        )

        var cursor = request.cursor
        val changes = mutableListOf<SyncChange>()
        val tombstones = mutableListOf<SyncTombstone>()

        rows.forEach { row ->
            val moduleId = row["module_id"] as String
            val entityType = row["entity_type"] as String
            val entityId = row["entity_id"] as String
            val changedAt = row["changed_at"] as String
            val entity = moduleById[moduleId]?.manifest?.entities?.find { it.name == entityType }
                ?: return@forEach
            if (!entity.sync) return@forEach

            if (cursor == null || changedAt > cursor) cursor = changedAt
            val key = decodeEntityId(entity, entityId)
            val local = readRowByKey(entity, key) ?: return@forEach
            val grants = grantsByModule?.let { it[moduleId].orEmpty() }
            if (grants != null && !permits(grants, local["friend_id"] as? String)) return@forEach
            if (local["deleted_at"] != null) {
                tombstones += SyncTombstone(moduleId, entityType, entityId, changedAt)
            } else {
                changes += SyncChange(
                    moduleId = moduleId,
                    entityType = entityType,
                    entityId = entityId,
                    updatedAt = local["updated_at"] as? String ?: changedAt,
                    data = rowToJson(entity, local),
                )
            }
        }
        return SyncPullResult(cursor, changes, tombstones, false)
    }

    fun push(request: SyncPushRequest, rebroadcast: Boolean = false): SyncPushResult =
        push(request, rebroadcast, null)

    fun pushFromPeer(peerId: String, request: SyncPushRequest): SyncPushResult =
        push(request, false, grants(peerId).filter { it.permission == "write" }.groupBy { it.moduleId })

    private fun push(
        request: SyncPushRequest,
        rebroadcast: Boolean,
        grantsByModule: Map<String, List<GrantRecord>>?,
    ): SyncPushResult {
        var appliedChanges = 0
        var appliedTombstones = 0

        database.transaction {
            request.changes.forEach { change ->
                val grants = grantsByModule?.let { it[change.moduleId].orEmpty() }
                if (applyChange(change, grants)) {
                    appliedChanges += 1
                    if (rebroadcast) recordRemoteChange(change)
                }
            }
            request.tombstones.forEach { tombstone ->
                val grants = grantsByModule?.let { it[tombstone.moduleId].orEmpty() }
                if (applyTombstone(tombstone, grants)) {
                    appliedTombstones += 1
                    if (rebroadcast) recordRemoteTombstone(tombstone)
                }
            }
        }

        eventBus.emit(
            CoreEvent(
                id = randomUuid(),
                type = "sync.status",
                sourceModule = "",
                payload = buildJsonObject {
                    put("changes", appliedChanges)
                    put("tombstones", appliedTombstones)
                },
                createdAt = nowIso8601(),
            ),
        )
        return SyncPushResult(request.cursor)
    }

    fun devices(): List<DeviceRecord> = database.query(
        "SELECT * FROM devices ORDER BY created_at, id",
    ).map {
        DeviceRecord(
            id = it["id"] as String,
            name = it["name"] as String,
            kind = it["kind"] as String,
            productId = it["product_id"] as String,
            lastSeenAt = it["last_seen_at"] as String?,
            createdAt = it["created_at"] as String,
        )
    }

    fun upsertDevice(device: DeviceRecord) {
        database.execute(
            """
            INSERT INTO devices (id, name, kind, product_id, last_seen_at, created_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET
                name = excluded.name,
                kind = excluded.kind,
                product_id = excluded.product_id,
                last_seen_at = excluded.last_seen_at
            """.trimIndent(),
            listOf(
                device.id,
                device.name,
                device.kind,
                device.productId,
                device.lastSeenAt,
                device.createdAt,
            ),
        )
    }

    fun peers(): List<PeerRecord> = database.query(
        "SELECT * FROM peers ORDER BY created_at, id",
    ).map {
        PeerRecord(
            id = it["id"] as String,
            productId = it["product_id"] as String,
            deviceId = it["device_id"] as String,
            name = it["name"] as String,
            kind = it["kind"] as String,
            lastSeenAt = it["last_seen_at"] as String?,
            createdAt = it["created_at"] as String,
            pairSecret = it["pair_secret"] as String,
        )
    }

    fun peer(peerId: String): PeerRecord? = peers().find { it.id == peerId }

    fun createPeer(
        peerId: String,
        productId: String,
        deviceId: String,
        name: String,
        kind: String,
        pairSecret: String,
    ): PeerRecord {
        val now = nowIso8601()
        upsertDevice(DeviceRecord(deviceId, name, kind, productId, now, now))
        database.execute(
            """
            INSERT OR REPLACE INTO peers
            (id, product_id, device_id, name, kind, last_seen_at, created_at, pair_secret)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            listOf(peerId, productId, deviceId, name, kind, now, now, pairSecret),
        )
        return PeerRecord(peerId, productId, deviceId, name, kind, now, now, pairSecret)
    }

    fun grants(peerId: String): List<GrantRecord> {
        val peer = peer(peerId) ?: return emptyList()
        return database.query(
            "SELECT * FROM grants WHERE peer_id = ? AND revoked_at IS NULL ORDER BY module_id",
            listOf(peerId),
        ).mapNotNull {
            val module = moduleById[it["module_id"] as String] ?: return@mapNotNull null
            val ceiling = permissionCeiling(module, peer.productId) ?: return@mapNotNull null
            GrantRecord(
                peerId = it["peer_id"] as String,
                moduleId = module.manifest.moduleId,
                resourceId = it["resource_id"] as String?,
                permission = if (ceiling == "read") "read" else it["permission"] as String,
                createdAt = it["created_at"] as String,
                revokedAt = it["revoked_at"] as String?,
            )
        }
    }

    fun grant(peerId: String, request: GrantRequest) {
        require(request.permission == "read" || request.permission == "write") {
            "invalid permission"
        }
        val module = requireNotNull(moduleById[request.moduleId]) {
            "unknown module: ${request.moduleId}"
        }
        val peer = requireNotNull(peer(peerId)) { "unknown peer: $peerId" }
        val ceiling = permissionCeiling(module, peer.productId)
        require(ceiling == "write" || ceiling == request.permission) {
            "grant exceeds module access"
        }
        val existing = database.query(
            """
            SELECT id FROM grants
            WHERE peer_id = ? AND module_id = ? AND
              ${if (request.resourceId == null) "resource_id IS NULL" else "resource_id = ?"}
              AND revoked_at IS NULL
            LIMIT 1
            """.trimIndent(),
            buildList {
                add(peerId)
                add(request.moduleId)
                request.resourceId?.let(::add)
            },
        ).firstOrNull()
        if (existing == null) {
            database.execute(
                """
                INSERT INTO grants (id, peer_id, module_id, resource_id, permission, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                listOf(
                    randomUuid(),
                    peerId,
                    request.moduleId,
                    request.resourceId,
                    request.permission,
                    nowIso8601(),
                ),
            )
        } else {
            database.execute(
                "UPDATE grants SET permission = ? WHERE id = ?",
                listOf(request.permission, existing["id"] as String),
            )
        }
    }

    fun revokeGrant(peerId: String, moduleId: String, resourceId: String? = null) {
        database.execute(
            """
            UPDATE grants SET revoked_at = ?
            WHERE peer_id = ? AND module_id = ? AND
              ${if (resourceId == null) "resource_id IS NULL" else "resource_id = ?"}
              AND revoked_at IS NULL
            """.trimIndent(),
            buildList {
                add(nowIso8601())
                add(peerId)
                add(moduleId)
                resourceId?.let(::add)
            },
        )
    }

    fun hasGrant(
        peerId: String,
        moduleId: String,
        resourceId: String? = null,
        write: Boolean = false,
    ): Boolean {
        val matching = grants(peerId).filter { it.moduleId == moduleId && (!write || it.permission == "write") }
        return permits(matching, resourceId)
    }

    fun assetModules(assetId: String): Set<String> = assetModules(assetId, null)

    fun peerCanAccessAsset(peerId: String, assetId: String, write: Boolean): Boolean {
        val matching = grants(peerId).filter { !write || it.permission == "write" }.groupBy { it.moduleId }
        return assetModules(assetId, matching).isNotEmpty()
    }

    private fun assetModules(assetId: String, grantsByModule: Map<String, List<GrantRecord>>?): Set<String> {
        val result = linkedSetOf<String>()
        moduleById.forEach { (moduleId, module) ->
            val grants = grantsByModule?.get(moduleId).orEmpty()
            if (grantsByModule != null && grants.isEmpty()) return@forEach
            module.manifest.entities
                .filter { it.sync && it.assets }
                .forEach { entity ->
                    val references = entity.columns.keys.filter {
                        it == "asset_id" || it.endsWith("_asset_id")
                    }
                    if (references.isEmpty()) return@forEach
                    val where = references.joinToString(" OR ") { "${quote(it)} = ?" }
                    val resource = if ("friend_id" in entity.columns) quote("friend_id") else "NULL AS friend_id"
                    val found = database.query(
                        "SELECT $resource FROM ${quote(entity.name)} WHERE $where",
                        List(references.size) { assetId },
                    )
                    if (found.any { grantsByModule == null || permits(grants, it["friend_id"] as? String) }) result += moduleId
                }
        }
        return result
    }

    fun syncConflicts(): List<SyncConflictRecord> = database.query(
        "SELECT * FROM sync_conflicts ORDER BY created_at, entity_id",
    ).map {
        SyncConflictRecord(
            moduleId = it["module_id"] as String,
            entityType = it["entity_type"] as String,
            entityId = it["entity_id"] as String,
            localUpdatedAt = it["local_updated_at"] as String?,
            remoteUpdatedAt = it["remote_updated_at"] as String?,
            detail = it["detail"] as String,
            createdAt = it["created_at"] as String,
        )
    }

    fun syncState(key: String): String? = database.query(
        "SELECT value_json FROM sync_state WHERE key = ?",
        listOf(key),
    ).firstOrNull()?.get("value_json") as String?

    fun putSyncState(key: String, valueJson: String) {
        database.execute(
            """
            INSERT INTO sync_state (key, value_json, updated_at) VALUES (?, ?, ?)
            ON CONFLICT(key) DO UPDATE SET value_json = excluded.value_json, updated_at = excluded.updated_at
            """.trimIndent(),
            listOf(key, valueJson, nowIso8601()),
        )
    }

    fun close() {
        database.close()
    }

    private fun createInternalTables() {
        database.execute(
            """
            CREATE TABLE IF NOT EXISTS module_registry (
                module_id TEXT PRIMARY KEY,
                version TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                manifest_json TEXT NOT NULL DEFAULT '{}',
                schema_version INTEGER NOT NULL DEFAULT 0,
                installed_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        database.execute(
            """
            CREATE TABLE IF NOT EXISTS sync_tombstones (
                module_id TEXT NOT NULL,
                entity_type TEXT NOT NULL,
                entity_id TEXT NOT NULL,
                deleted_at TEXT NOT NULL,
                device_id TEXT NOT NULL,
                UNIQUE(module_id, entity_type, entity_id)
            )
            """.trimIndent(),
        )
        database.execute(
            """
            CREATE TABLE IF NOT EXISTS sync_outbox (
                module_id TEXT NOT NULL,
                entity_type TEXT NOT NULL,
                entity_id TEXT NOT NULL,
                changed_at TEXT NOT NULL,
                attempts INTEGER NOT NULL DEFAULT 0,
                last_error TEXT
            )
            """.trimIndent(),
        )
        database.execute(
            """
            CREATE TABLE IF NOT EXISTS sync_conflicts (
                module_id TEXT NOT NULL,
                entity_type TEXT NOT NULL,
                entity_id TEXT NOT NULL,
                local_updated_at TEXT,
                remote_updated_at TEXT,
                detail TEXT NOT NULL DEFAULT '',
                created_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        database.execute(
            """
            CREATE TABLE IF NOT EXISTS sync_state (
                key TEXT PRIMARY KEY,
                value_json TEXT NOT NULL DEFAULT '{}',
                updated_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        database.execute(
            """
            CREATE TABLE IF NOT EXISTS devices (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                kind TEXT NOT NULL DEFAULT 'unknown',
                product_id TEXT NOT NULL DEFAULT '',
                last_seen_at TEXT,
                created_at TEXT NOT NULL
            )
            """.trimIndent(),
        )
        database.execute(
            """
            CREATE TABLE IF NOT EXISTS peers (
                id TEXT PRIMARY KEY,
                product_id TEXT NOT NULL,
                device_id TEXT NOT NULL,
                name TEXT NOT NULL,
                kind TEXT NOT NULL DEFAULT '',
                last_seen_at TEXT,
                created_at TEXT NOT NULL,
                pair_secret TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent(),
        )
        database.execute(
            """
            CREATE TABLE IF NOT EXISTS grants (
                id TEXT PRIMARY KEY,
                peer_id TEXT NOT NULL,
                module_id TEXT NOT NULL,
                resource_id TEXT,
                permission TEXT NOT NULL,
                created_at TEXT NOT NULL,
                revoked_at TEXT
            )
            """.trimIndent(),
        )
    }

    private fun registerModule(module: LoadedModule) {
        val manifest = module.manifest
        val now = nowIso8601()
        val existing = database.query(
            "SELECT schema_version FROM module_registry WHERE module_id = ?",
            listOf(manifest.moduleId),
        ).firstOrNull()

        if (existing == null) {
            database.execute(
                """
                INSERT INTO module_registry
                (module_id, version, enabled, manifest_json, schema_version, installed_at, updated_at)
                VALUES (?, ?, 1, ?, 0, ?, ?)
                """.trimIndent(),
                listOf(manifest.moduleId, manifest.version, module.rawJson, now, now),
            )
        } else {
            database.execute(
                """
                UPDATE module_registry
                SET version = ?, manifest_json = ?, updated_at = ?
                WHERE module_id = ?
                """.trimIndent(),
                listOf(manifest.version, module.rawJson, now, manifest.moduleId),
            )
        }

        var current = (existing?.get("schema_version") as? Number)?.toInt() ?: 0
        val pending = manifest.migrations.filter { it.version > current }
        if (pending.isNotEmpty()) {
            database.transaction {
                pending.forEach { migration ->
                    migration.sql.forEach { sql -> database.execute(sql) }
                    current = migration.version
                }
                database.execute(
                    """
                    UPDATE module_registry
                    SET schema_version = ?, updated_at = ?
                    WHERE module_id = ?
                    """.trimIndent(),
                    listOf(current, nowIso8601(), manifest.moduleId),
                )
            }
        }
    }

    private fun validateSchema(manifest: ModuleManifest) {
        manifest.entities.forEach { entity ->
            val rows = database.query("PRAGMA table_info(${quote(entity.name)})")
            require(rows.isNotEmpty()) { "missing table: ${entity.name}" }
            val actual = rows.associate {
                (it["name"] as String) to (it["type"] as String).uppercase()
            }
            entity.columns.forEach { (name, type) ->
                require(name in actual) { "missing column: ${entity.name}.$name" }
                require(actual.getValue(name).startsWith(type.uppercase())) {
                    "column type mismatch: ${entity.name}.$name"
                }
            }
        }
    }

    private fun resolve(moduleId: String, entityName: String): EntityManifest {
        val module = requireNotNull(moduleById[moduleId]) { "unknown module: $moduleId" }
        return requireNotNull(module.manifest.entities.find { it.name == entityName }) {
            "unknown entity: $entityName"
        }
    }

    internal fun permissionCeiling(module: LoadedModule, remoteProductId: String): String? {
        if (remoteProductId == productId || module.manifest.access.isEmpty()) return "write"
        val rules = module.manifest.access.filter { it.productId == remoteProductId }
        return rules.firstOrNull { it.permission == "write" }?.permission ?: rules.firstOrNull()?.permission
    }

    private fun permits(grants: List<GrantRecord>, resourceId: String?): Boolean =
        grants.any { it.resourceId == null || it.resourceId == resourceId }

    private fun ensureCreateValues(
        entity: EntityManifest,
        values: MutableMap<String, JsonElement>,
    ) {
        values.keys.forEach { require(it in entity.columns) { "unknown column: $it" } }
        entity.key.forEach { key ->
            if (key !in values && entity.key == listOf("id") && "id" in entity.columns) {
                values["id"] = JsonPrimitive(randomUuid())
            }
            require(key in values) { "missing key column: $key" }
        }
        val now = nowIso8601()
        if ("created_at" in entity.columns && "created_at" !in values) {
            values["created_at"] = JsonPrimitive(now)
        }
        if ("updated_at" in entity.columns && "updated_at" !in values) {
            values["updated_at"] = JsonPrimitive(now)
        }
        if ("origin_device_id" in entity.columns && "origin_device_id" !in values) {
            values["origin_device_id"] = JsonPrimitive(deviceId)
        }
        if ("origin_product_id" in entity.columns && "origin_product_id" !in values) {
            values["origin_product_id"] = JsonPrimitive(productId)
        }
    }

    private fun insertRow(entity: EntityManifest, values: Map<String, JsonElement>) {
        require(values.keys.all { it in entity.columns }) { "unknown column" }
        val columns = values.keys.toList()
        val sql = "INSERT INTO ${quote(entity.name)} " +
            "(${columns.joinToString(", ") { quote(it) }}) VALUES " +
            "(${columns.joinToString(", ") { "?" }})"
        database.execute(sql, columns.map { toDatabaseValue(entity, it, values.getValue(it)) })
    }

    private fun updateRow(
        entity: EntityManifest,
        data: JsonObject,
        setTimestamp: Boolean,
    ) {
        val values = mutableMapOf<String, JsonElement>()
        data.forEach { (key, value) ->
            if (key !in entity.key) values[key] = value
        }
        values.keys.forEach { require(it in entity.columns) { "unknown column: $it" } }
        if (setTimestamp && "updated_at" in entity.columns) {
            values["updated_at"] = JsonPrimitive(nowIso8601())
        }
        if (values.isEmpty()) return

        val key = entity.key.map { requireNotNull(data[it]) { "missing key column: $it" } }
        val sql = "UPDATE ${quote(entity.name)} SET " +
            values.keys.joinToString(", ") { "${quote(it)} = ?" } +
            " WHERE " + entity.key.joinToString(" AND ") { "${quote(it)} = ?" }
        val args = values.keys.map { toDatabaseValue(entity, it, values.getValue(it)) } +
            entity.key.mapIndexed { index, name ->
                toDatabaseValue(entity, name, key[index])
            }
        database.execute(sql, args)
    }

    private fun softDelete(entity: EntityManifest, key: List<JsonElement>) {
        val now = nowIso8601()
        val sets = mutableListOf("${quote("deleted_at")} = ?")
        val args = mutableListOf<Any?>(now)
        if ("updated_at" in entity.columns) {
            sets += "${quote("updated_at")} = ?"
            args += now
        }
        val sql = "UPDATE ${quote(entity.name)} SET ${sets.joinToString(", ")} WHERE " +
            entity.key.joinToString(" AND ") { "${quote(it)} = ?" }
        args.addAll(entity.key.mapIndexed { index, name ->
            toDatabaseValue(entity, name, key[index])
        })
        database.execute(sql, args)
    }

    private fun readRowByKey(
        entity: EntityManifest,
        key: List<JsonElement>,
    ): Map<String, Any?>? {
        val sql = "SELECT * FROM ${quote(entity.name)} WHERE " +
            entity.key.joinToString(" AND ") { "${quote(it)} = ?" }
        val args = entity.key.mapIndexed { index, name ->
            toDatabaseValue(entity, name, key[index])
        }
        return database.query(sql, args).firstOrNull()
    }

    private fun recordOutbox(moduleId: String, entity: EntityManifest, entityId: String) {
        database.execute(
            """
            INSERT INTO sync_outbox (module_id, entity_type, entity_id, changed_at)
            VALUES (?, ?, ?, ?)
            """.trimIndent(),
            listOf(moduleId, entity.name, entityId, nowIso8601()),
        )
    }

    private fun recordTombstone(moduleId: String, entity: EntityManifest, entityId: String) {
        database.execute(
            """
            INSERT OR REPLACE INTO sync_tombstones
            (module_id, entity_type, entity_id, deleted_at, device_id)
            VALUES (?, ?, ?, ?, ?)
            """.trimIndent(),
            listOf(moduleId, entity.name, entityId, nowIso8601(), deviceId),
        )
    }

    private fun recordRemoteChange(change: SyncChange) {
        val entity = moduleById[change.moduleId]?.manifest?.entities
            ?.find { it.name == change.entityType } ?: return
        if (!entity.sync) return
        recordOutbox(change.moduleId, entity, change.entityId)
    }

    private fun recordRemoteTombstone(tombstone: SyncTombstone) {
        val entity = moduleById[tombstone.moduleId]?.manifest?.entities
            ?.find { it.name == tombstone.entityType } ?: return
        if (!entity.sync) return
        recordOutbox(tombstone.moduleId, entity, tombstone.entityId)
        recordTombstone(tombstone.moduleId, entity, tombstone.entityId)
    }

    private fun recordConflict(change: SyncChange, localUpdatedAt: String) {
        database.execute(
            """
            INSERT INTO sync_conflicts
            (module_id, entity_type, entity_id, local_updated_at, remote_updated_at, detail, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            listOf(
                change.moduleId,
                change.entityType,
                change.entityId,
                localUpdatedAt,
                change.updatedAt,
                "same updated_at",
                nowIso8601(),
            ),
        )
    }

    private fun applyChange(change: SyncChange, grants: List<GrantRecord>?): Boolean {
        val entity = moduleById[change.moduleId]?.manifest?.entities
            ?.find { it.name == change.entityType } ?: return false
        if (!entity.sync) return false

        val key = entity.key.map {
            requireNotNull(change.data[it]) { "missing key column: $it" }
        }
        val local = readRowByKey(entity, key)
        if (grants != null) {
            if (!permits(grants, change.data["friend_id"]?.jsonText())) return false
            if (local != null && !permits(grants, local["friend_id"] as? String)) return false
        }
        if (local != null) {
            val localUpdatedAt = local["updated_at"] as? String ?: ""
            if (localUpdatedAt > change.updatedAt) return false
            if (localUpdatedAt == change.updatedAt) {
                if (rowToJson(entity, local) != change.data) {
                    recordConflict(change, localUpdatedAt)
                }
                return false
            }
            updateRow(entity, change.data, setTimestamp = false)
        } else {
            insertRow(entity, change.data)
        }
        return true
    }

    private fun applyTombstone(tombstone: SyncTombstone, grants: List<GrantRecord>?): Boolean {
        val entity = moduleById[tombstone.moduleId]?.manifest?.entities
            ?.find { it.name == tombstone.entityType } ?: return false
        if (!entity.sync || "deleted_at" !in entity.columns) return false

        val key = decodeEntityId(entity, tombstone.entityId)
        val local = readRowByKey(entity, key)
        if (grants != null && !permits(grants, local?.get("friend_id") as? String)) return false
        if (local != null) {
            val localUpdatedAt = local["updated_at"] as? String ?: ""
            if (localUpdatedAt > tombstone.deletedAt) return false
            softDelete(entity, key)
        }
        recordTombstone(tombstone.moduleId, entity, tombstone.entityId)
        return true
    }

    private fun cursorFilter(
        entity: EntityManifest,
        cursor: JsonArray,
        args: MutableList<Any?>,
    ): String {
        val columns = orderColumns(entity)
        val parts = columns.indices.map { index ->
            val equal = columns.take(index).map { "${quote(it)} = ?" }
            val greater = "${quote(columns[index])} > ?"
            if (equal.isEmpty()) {
                greater
            } else {
                "(${equal.joinToString(" AND ")} AND $greater)"
            }
        }
        columns.indices.forEach { index ->
            columns.take(index).forEach { name ->
                args += toDatabaseValue(entity, name, cursor[index])
            }
            args += toDatabaseValue(entity, columns[index], cursor[index])
        }
        return "(${parts.joinToString(" OR ")})"
    }

    private fun encodeCursor(entity: EntityManifest, row: Map<String, Any?>): String {
        val values = orderColumns(entity).map { row.getValue(it).toJsonValue() }
        return JsonArray(values).toString()
    }

    private fun orderColumns(entity: EntityManifest): List<String> =
        if ("created_at" in entity.columns) listOf("created_at") + entity.key else entity.key

    private fun encodeEntityId(entity: EntityManifest, key: List<JsonElement>): String {
        return if (entity.key.size == 1) {
            key.first().jsonText() ?: key.first().toString()
        } else {
            JsonArray(key).toString()
        }
    }

    private fun decodeEntityId(entity: EntityManifest, entityId: String): List<JsonElement> {
        return if (entity.key.size == 1) {
            listOf(JsonPrimitive(entityId))
        } else {
            json.decodeFromString<JsonArray>(entityId).toList()
        }
    }

    private fun rowToJson(entity: EntityManifest, row: Map<String, Any?>): JsonObject {
        return buildJsonObject {
            entity.columns.keys.forEach { name ->
                put(name, row[name].toJsonValue())
            }
        }
    }

    private fun toDatabaseValue(
        entity: EntityManifest,
        column: String,
        value: JsonElement,
    ): Any? {
        if (value is JsonNull) return null
        val primitive = value as JsonPrimitive
        return when (entity.columns.getValue(column).uppercase()) {
            "INTEGER" -> primitive.longOrNull ?: primitive.content.toLong()
            "REAL" -> primitive.doubleOrNull ?: primitive.content.toDouble()
            "BLOB" -> decodeBytes(primitive.content)
            else -> primitive.contentOrNull ?: primitive.toString()
        }
    }

    private fun emitModuleChanged(
        moduleId: String,
        entity: String,
        op: WriteOp,
        entityId: String,
        friendId: String?,
    ) {
        eventBus.emit(
            CoreEvent(
                id = randomUuid(),
                type = "module.changed",
                sourceModule = moduleId,
                friendId = friendId,
                payload = buildJsonObject {
                    put("entity", entity)
                    put("op", op.name.lowercase())
                    put("entity_id", entityId)
                },
                createdAt = nowIso8601(),
            ),
        )
    }

    private fun quote(identifier: String): String {
        require(Regex("[A-Za-z_][A-Za-z0-9_]*").matches(identifier)) {
            "invalid identifier: $identifier"
        }
        return "\"$identifier\""
    }
}

private fun Any?.toJsonValue(): JsonElement = when (this) {
    null -> JsonNull
    is String -> JsonPrimitive(this)
    is Boolean -> JsonPrimitive(this)
    is ByteArray -> JsonPrimitive(encodeBytes(this))
    is Number -> JsonPrimitive(this)
    else -> JsonPrimitive(toString())
}

private fun JsonElement.jsonText(): String? =
    (this as? JsonPrimitive)?.contentOrNull
