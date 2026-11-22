package com.yume.core

internal expect fun nowIso8601(): String

internal expect fun randomUuid(): String

internal expect fun encodeBytes(bytes: ByteArray): String

internal expect fun decodeBytes(value: String): ByteArray
