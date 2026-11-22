package com.yume.core.storage

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase

private class AndroidDatabase(private val database: SQLiteDatabase) : Database {
    override fun execute(sql: String, args: List<Any?>) {
        database.execSQL(sql, args.toTypedArray())
    }

    override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> {
        val selectionArgs = args.map { it?.toString() }.toTypedArray()
        database.rawQuery(sql, selectionArgs).use { cursor ->
            val columns = cursor.columnNames
            val rows = mutableListOf<Map<String, Any?>>()
            while (cursor.moveToNext()) {
                rows += columns.associateWith { cursor.value(it) }
            }
            return rows
        }
    }

    override fun <T> transaction(block: () -> T): T {
        database.beginTransaction()
        return try {
            val result = block()
            database.setTransactionSuccessful()
            result
        } finally {
            database.endTransaction()
        }
    }

    override fun close() {
        database.close()
    }
}

private fun Cursor.value(column: String): Any? {
    val index = getColumnIndexOrThrow(column)
    return when (getType(index)) {
        Cursor.FIELD_TYPE_NULL -> null
        Cursor.FIELD_TYPE_INTEGER -> getLong(index)
        Cursor.FIELD_TYPE_FLOAT -> getDouble(index)
        Cursor.FIELD_TYPE_BLOB -> getBlob(index)
        else -> getString(index)
    }
}

actual fun openDatabase(path: String): Database =
    AndroidDatabase(SQLiteDatabase.openOrCreateDatabase(path, null))
