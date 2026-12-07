package com.yume.core

import com.yume.core.manifest.ManifestLoader
import com.yume.core.storage.openDatabase
import java.nio.file.Files
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YumeCoreJvmTest {
    @Test
    fun readsWritesAndEmitsEvent() = runBlocking {
        val path = Files.createTempFile("yumecore", ".db").toString()
        val core = newCore(path, "device-a")
        try {
            val created = core.write(
                WriteRequest(
                    moduleId = "thought",
                    entity = "thoughts",
                    op = WriteOp.CREATE,
                    data = buildJsonObject {
                        put("friend_id", "friend-1")
                        put("content", "remember this")
                        put("kind", "casual")
                        put("state", "pending")
                        put("source", "model")
                    },
                ),
            )
            val record = assertNotNull(created.record)
            val id = assertNotNull(record["id"]?.let { (it as JsonPrimitive).contentOrNull })

            val read = core.read(
                ReadRequest(
                    moduleId = "thought",
                    entity = "thoughts",
                    filter = mapOf("friend_id" to JsonPrimitive("friend-1")),
                ),
            )
            assertEquals(1, read.items.size)
            assertEquals("remember this", read.items.single()["content"]?.let {
                (it as JsonPrimitive).content
            })

            val event = withTimeout(1_000) {
                core.events().first { it.type == "module.changed" }
            }
            assertEquals("thought", event.sourceModule)
            assertEquals("friend-1", event.friendId)

            core.write(
                WriteRequest(
                    moduleId = "thought",
                    entity = "thoughts",
                    op = WriteOp.UPDATE,
                    data = buildJsonObject {
                        put("id", id)
                        put("content", "updated")
                    },
                ),
            )
            val updated = core.read(
                ReadRequest(
                    moduleId = "thought",
                    entity = "thoughts",
                    filter = mapOf("id" to JsonPrimitive(id)),
                ),
            )
            assertEquals("updated", updated.items.single()["content"]?.let {
                (it as JsonPrimitive).content
            })

            core.write(
                WriteRequest(
                    moduleId = "thought",
                    entity = "thoughts",
                    op = WriteOp.DELETE,
                    data = buildJsonObject { put("id", id) },
                ),
            )
            val deleted = core.read(
                ReadRequest(
                    moduleId = "thought",
                    entity = "thoughts",
                    filter = mapOf("id" to JsonPrimitive(id)),
                ),
            )
            assertTrue(deleted.items.isEmpty())
        } finally {
            core.close()
            Files.deleteIfExists(java.nio.file.Path.of(path))
        }
    }

    @Test
    fun syncsChangesAndTombstones() {
        val pathA = Files.createTempFile("yumecore-a", ".db").toString()
        val pathB = Files.createTempFile("yumecore-b", ".db").toString()
        val a = newCore(pathA, "device-a")
        val b = newCore(pathB, "device-b")
        try {
            a.write(
                WriteRequest(
                    moduleId = "thought",
                    entity = "thoughts",
                    op = WriteOp.CREATE,
                    data = buildJsonObject {
                        put("friend_id", "friend-1")
                        put("content", "from a")
                        put("kind", "casual")
                        put("state", "pending")
                        put("source", "model")
                    },
                ),
            )
            val pullA = a.pull(SyncPullRequest("device-a", null, listOf("thought")))
            b.push(SyncPushRequest("device-b", null, pullA.changes, pullA.tombstones))

            val readB = b.read(
                ReadRequest(
                    moduleId = "thought",
                    entity = "thoughts",
                    filter = mapOf("friend_id" to JsonPrimitive("friend-1")),
                ),
            )
            assertEquals(1, readB.items.size)
            val id = (readB.items.single()["id"] as JsonPrimitive).content

            b.write(
                WriteRequest(
                    moduleId = "thought",
                    entity = "thoughts",
                    op = WriteOp.UPDATE,
                    data = buildJsonObject {
                        put("id", id)
                        put("content", "from b")
                    },
                ),
            )
            val pullB = b.pull(SyncPullRequest("device-b", null, listOf("thought")))
            a.push(SyncPushRequest("device-a", null, pullB.changes, pullB.tombstones))
            val readA = a.read(
                ReadRequest(
                    moduleId = "thought",
                    entity = "thoughts",
                    filter = mapOf("id" to JsonPrimitive(id)),
                ),
            )
            assertEquals("from b", readA.items.single()["content"]?.let {
                (it as JsonPrimitive).content
            })

            b.write(
                WriteRequest(
                    moduleId = "thought",
                    entity = "thoughts",
                    op = WriteOp.DELETE,
                    data = buildJsonObject { put("id", id) },
                ),
            )
            val deletePull = b.pull(SyncPullRequest("device-b", null, listOf("thought")))
            a.push(
                SyncPushRequest(
                    "device-a",
                    null,
                    deletePull.changes,
                    deletePull.tombstones,
                ),
            )
            val afterDelete = a.read(
                ReadRequest(
                    moduleId = "thought",
                    entity = "thoughts",
                    filter = mapOf("id" to JsonPrimitive(id)),
                ),
            )
            assertTrue(afterDelete.items.isEmpty())
            assertNull(afterDelete.nextCursor)
        } finally {
            a.close()
            b.close()
            Files.deleteIfExists(java.nio.file.Path.of(pathA))
            Files.deleteIfExists(java.nio.file.Path.of(pathB))
        }
    }

    @Test
    fun reopensWithoutReapplyingMigration() {
        val path = Files.createTempFile("yumecore-reopen", ".db").toString()
        var core = newCore(path, "device-a")
        try {
            core.write(
                WriteRequest(
                    moduleId = "thought",
                    entity = "thoughts",
                    op = WriteOp.CREATE,
                    data = buildJsonObject {
                        put("friend_id", "friend-1")
                        put("content", "persisted")
                        put("kind", "casual")
                        put("state", "pending")
                        put("source", "model")
                    },
                ),
            )
            core.close()
            core = newCore(path, "device-a")
            val read = core.read(
                ReadRequest(
                    moduleId = "thought",
                    entity = "thoughts",
                    filter = mapOf("friend_id" to JsonPrimitive("friend-1")),
                ),
            )
            assertEquals("persisted", read.items.single()["content"]?.let {
                (it as JsonPrimitive).content
            })
        } finally {
            core.close()
            Files.deleteIfExists(java.nio.file.Path.of(path))
        }
    }

    @Test
    fun enforcesGrantAccessAndFindsAssetReferences() {
        val path = Files.createTempFile("yumecore-grant", ".db").toString()
        val core = newCore(path, "device-a")
        try {
            core.createPeer("peer-other", "other", "device-b", "other", "unknown", "secret")
            assertFailsWith<IllegalArgumentException> {
                core.grant("peer-other", GrantRequest("thought", null, "write"))
            }

            core.createPeer("peer-friend", "yumeFriend", "device-c", "friend", "unknown", "secret")
            core.grant("peer-friend", GrantRequest("thought", null, "write"))
            assertTrue(core.hasGrant("peer-friend", "thought", write = true))

            core.write(
                WriteRequest(
                    moduleId = "thought",
                    entity = "thoughts",
                    op = WriteOp.CREATE,
                    data = buildJsonObject {
                        put("friend_id", "friend-1")
                        put("content", "asset")
                        put("kind", "casual")
                        put("state", "pending")
                        put("source", "model")
                        put("asset_id", "asset-1")
                    },
                ),
            )
            assertEquals(setOf("thought"), core.assetModules("asset-1"))
        } finally {
            core.close()
            Files.deleteIfExists(java.nio.file.Path.of(path))
        }
    }

    @Test
    fun limitsPeerSynchronizationToTheGrantedFriend() {
        val path = Files.createTempFile("yumecore-scoped-grant", ".db")
        val core = newCore(path.toString(), "device-a", testManifest().replace(
            """{ "product_id": "yumeFriend", "permission": "write" }""",
            """{ "product_id": "reader", "permission": "read" }, { "product_id": "writer", "permission": "write" }""",
        ))
        try {
            core.createPeer("reader", "reader", "device-b", "reader", "unknown", "secret")
            core.createPeer("writer", "writer", "device-c", "writer", "unknown", "secret")
            assertFailsWith<IllegalArgumentException> {
                core.grant("reader", GrantRequest("thought", null, "write"))
            }
            core.grant("reader", GrantRequest("thought", "friend-a", "read"))
            core.grant("writer", GrantRequest("thought", "friend-a", "write"))

            for ((id, friend) in listOf("a" to "friend-a", "b" to "friend-b")) {
                core.write(WriteRequest("thought", "thoughts", WriteOp.CREATE, buildJsonObject {
                    put("id", id)
                    put("friend_id", friend)
                    put("content", "thought $id")
                    put("asset_id", "asset-$id")
                    put("kind", "casual")
                    put("state", "pending")
                    put("source", "model")
                }))
            }

            val readerRequest = SyncPullRequest("device-b", moduleIds = listOf("thought"))
            val first = core.pullForPeer("reader", readerRequest)
            assertEquals(listOf("a"), first.changes.map { it.entityId })
            assertTrue(core.peerCanAccessAsset("reader", "asset-a", write = false))
            assertFalse(core.peerCanAccessAsset("reader", "asset-a", write = true))
            assertFalse(core.peerCanAccessAsset("reader", "asset-b", write = false))

            val future = "2030-01-01T00:00:00Z"
            core.pushFromPeer("writer", SyncPushRequest("device-c", tombstones = listOf(
                SyncTombstone("thought", "thoughts", "a", future),
                SyncTombstone("thought", "thoughts", "b", future),
            )))
            assertEquals(listOf(JsonPrimitive("b")), core.read(ReadRequest("thought", "thoughts")).items.map { it["id"] })
            core.write(WriteRequest("thought", "thoughts", WriteOp.DELETE, buildJsonObject { put("id", "b") }))
            assertTrue(core.pullForPeer("reader", readerRequest.copy(cursor = first.cursor)).tombstones.isEmpty())
            core.revokeGrant("reader", "thought", "friend-a")
            assertTrue(core.pullForPeer("reader", readerRequest).changes.isEmpty())
        } finally {
            core.close()
            Files.deleteIfExists(path)
        }
    }

    private fun newCore(path: String, deviceId: String, manifest: String = testManifest()): YumeCore =
        YumeCore(
            modules = listOf(ManifestLoader.load(manifest)),
            database = openDatabase(path),
            deviceId = deviceId,
            productId = "yumeFriend",
        )
}

private fun testManifest(): String =
    """
    {
      "module_id": "thought",
      "version": "0.1.0",
      "entities": [
        {
          "name": "thoughts",
          "key": ["id"],
          "sync": true,
          "assets": true,
          "columns": {
            "id": "TEXT",
            "friend_id": "TEXT",
            "content": "TEXT",
            "asset_id": "TEXT",
            "kind": "TEXT",
            "due_at": "TEXT",
            "schedule_id": "TEXT",
            "state": "TEXT",
            "source": "TEXT",
            "said_at": "TEXT",
            "expires_at": "TEXT",
            "created_at": "TEXT",
            "updated_at": "TEXT",
            "deleted_at": "TEXT",
            "origin_device_id": "TEXT",
            "origin_product_id": "TEXT"
          }
        }
      ],
      "migrations": [
        {
          "version": 1,
          "sql": [
            "CREATE TABLE thoughts (id TEXT PRIMARY KEY, friend_id TEXT NOT NULL, content TEXT NOT NULL, asset_id TEXT, kind TEXT NOT NULL, due_at TEXT, schedule_id TEXT, state TEXT NOT NULL, source TEXT NOT NULL, said_at TEXT, expires_at TEXT, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, deleted_at TEXT, origin_device_id TEXT NOT NULL, origin_product_id TEXT NOT NULL);"
          ]
        }
      ],
      "access": [
        { "product_id": "yumeFriend", "permission": "write" }
      ]
    }
    """.trimIndent()
