package com.yume.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yume.core.manifest.ManifestLoader
import com.yume.core.storage.openDatabase
import java.io.File
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidYumeCoreTest {
    @Test
    fun readsWritesAndMigrates() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.filesDir, "yumecore-test.db")
        file.delete()
        val core = YumeCore(
            modules = listOf(ManifestLoader.load(testManifest())),
            database = openDatabase(file.absolutePath),
            deviceId = "android-device",
            productId = "yumeFriend",
        )
        try {
            val created = core.write(
                WriteRequest(
                    moduleId = "thought",
                    entity = "thoughts",
                    op = WriteOp.CREATE,
                    data = buildJsonObject {
                        put("friend_id", "friend-1")
                        put("content", "android")
                        put("kind", "casual")
                        put("state", "pending")
                        put("source", "model")
                    },
                ),
            )
            val id = assertNotNull(created.record?.get("id")?.let { (it as JsonPrimitive).contentOrNull })
            val read = core.read(
                ReadRequest(
                    moduleId = "thought",
                    entity = "thoughts",
                    filter = mapOf("id" to JsonPrimitive(id)),
                ),
            )
            assertEquals(1, read.items.size)
            assertEquals("android", read.items.single()["content"]?.let {
                (it as JsonPrimitive).content
            })
        } finally {
            core.close()
            file.delete()
        }
    }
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
          "assets": false,
          "columns": {
            "id": "TEXT",
            "friend_id": "TEXT",
            "content": "TEXT",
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
            "CREATE TABLE thoughts (id TEXT PRIMARY KEY, friend_id TEXT NOT NULL, content TEXT NOT NULL, kind TEXT NOT NULL, due_at TEXT, schedule_id TEXT, state TEXT NOT NULL, source TEXT NOT NULL, said_at TEXT, expires_at TEXT, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, deleted_at TEXT, origin_device_id TEXT NOT NULL, origin_product_id TEXT NOT NULL);"
          ]
        }
      ]
    }
    """.trimIndent()
