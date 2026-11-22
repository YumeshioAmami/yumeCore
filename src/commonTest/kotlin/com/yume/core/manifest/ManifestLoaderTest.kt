package com.yume.core.manifest

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ManifestLoaderTest {
    @Test
    fun loadsColumnsAndMigrations() {
        val loaded = ManifestLoader.load(testManifest())
        assertEquals("thought", loaded.manifest.moduleId)
        assertEquals(1, loaded.manifest.schemaVersion)
        assertEquals("TEXT", loaded.manifest.entities.single().columns["content"])
    }

    @Test
    fun rejectsMissingKeyColumn() {
        val broken = testManifest().replace("\"key\": [\"id\"]", "\"key\": [\"missing\"]")
        assertFailsWith<IllegalArgumentException> { ManifestLoader.load(broken) }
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
            "content": "TEXT"
          }
        }
      ],
      "migrations": [
        {
          "version": 1,
          "sql": ["CREATE TABLE thoughts (id TEXT PRIMARY KEY, content TEXT NOT NULL);"]
        }
      ]
    }
    """.trimIndent()
