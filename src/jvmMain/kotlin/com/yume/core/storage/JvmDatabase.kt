package com.yume.core.storage

import java.sql.Connection
import java.sql.DriverManager

private class JvmDatabase(path: String) : Database {
    private val connection: Connection = DriverManager.getConnection("jdbc:sqlite:$path")

    override fun execute(sql: String, args: List<Any?>) {
        connection.prepareStatement(sql).use { statement ->
            args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.execute()
        }
    }

    override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> {
        connection.prepareStatement(sql).use { statement ->
            args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { result ->
                val columns = (1..result.metaData.columnCount).map {
                    result.metaData.getColumnLabel(it)
                }
                val rows = mutableListOf<Map<String, Any?>>()
                while (result.next()) {
                    rows += columns.associateWith { result.getObject(it) }
                }
                return rows
            }
        }
    }

    override fun <T> transaction(block: () -> T): T {
        connection.autoCommit = false
        return try {
            val result = block()
            connection.commit()
            result
        } catch (error: Throwable) {
            connection.rollback()
            throw error
        } finally {
            connection.autoCommit = true
        }
    }

    override fun close() {
        connection.close()
    }
}

actual fun openDatabase(path: String): Database = JvmDatabase(path)
