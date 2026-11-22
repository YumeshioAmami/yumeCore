package com.yume.core.storage

interface Database {
    fun execute(sql: String, args: List<Any?> = emptyList())

    fun query(sql: String, args: List<Any?> = emptyList()): List<Map<String, Any?>>

    fun <T> transaction(block: () -> T): T

    fun close()
}

expect fun openDatabase(path: String): Database
