package com.yume.core.manifest

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

object ManifestLoader {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    fun load(text: String): LoadedModule {
        val manifest = json.decodeFromString<ModuleManifest>(text)
        ManifestValidator.validate(manifest)
        return LoadedModule(manifest, text)
    }
}
