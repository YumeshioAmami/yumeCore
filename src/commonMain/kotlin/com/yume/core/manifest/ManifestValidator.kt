package com.yume.core.manifest

private val identifier = Regex("[A-Za-z_][A-Za-z0-9_]*")
private val columnTypes = setOf("TEXT", "INTEGER", "REAL", "BLOB")

object ManifestValidator {
    fun validate(manifest: ModuleManifest) {
        require(manifest.moduleId.isNotBlank()) { "module_id is blank" }
        require(manifest.version.isNotBlank()) { "module version is blank" }

        val entityNames = manifest.entities.map { it.name }
        require(entityNames.size == entityNames.toSet().size) { "duplicate entity" }

        manifest.entities.forEach { entity ->
            require(identifier.matches(entity.name)) { "invalid entity name: ${entity.name}" }
            require(entity.key.isNotEmpty()) { "entity ${entity.name} has no key" }
            require(entity.columns.isNotEmpty()) { "entity ${entity.name} has no columns" }

            entity.columns.forEach { (name, type) ->
                require(identifier.matches(name)) { "invalid column name: $name" }
                require(type.uppercase() in columnTypes) { "invalid column type: $type" }
            }
            entity.key.forEach { key ->
                require(key in entity.columns) { "missing key column: $key" }
            }
        }

        val versions = manifest.migrations.map { it.version }
        require(versions.size == versions.toSet().size) { "duplicate migration version" }
        require(versions == versions.sorted()) { "migrations must be ordered by version" }
        manifest.migrations.forEach { migration ->
            require(migration.version > 0) { "migration version must be positive" }
            require(migration.sql.isNotEmpty()) { "migration ${migration.version} has no sql" }
            require(migration.sql.none { it.isBlank() }) { "migration sql is blank" }
        }

        require(manifest.access.all { it.permission == "read" || it.permission == "write" }) {
            "invalid access permission"
        }
    }
}
