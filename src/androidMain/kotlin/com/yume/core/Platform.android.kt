package com.yume.core

import java.time.Instant
import java.util.Base64
import java.util.UUID

internal actual fun nowIso8601(): String = Instant.now().toString()

internal actual fun randomUuid(): String = UUID.randomUUID().toString()

internal actual fun encodeBytes(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

internal actual fun decodeBytes(value: String): ByteArray = Base64.getDecoder().decode(value)
