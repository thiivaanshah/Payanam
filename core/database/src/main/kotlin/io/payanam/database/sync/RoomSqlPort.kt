//  SPDX-FileCopyrightText: 2026 Aravinth-Earth
//  SPDX-License-Identifier: AGPL-3.0-or-later
package io.payanam.database.sync

import android.database.Cursor
import androidx.room.RoomDatabase
import androidx.sqlite.db.SimpleSQLiteQuery
import io.payanam.sync.SqlPort

/**
 * Fork-only: sync's SQL over the open Room database. [database] resolves the CURRENT session at call time
 * and throws while it is locked. Transactions go through [RoomDatabase.runInTransaction], whose end
 * refreshes Room's invalidation tracker, so observed queries see rows a sync applied.
 */
class RoomSqlPort(private val database: () -> RoomDatabase) : SqlPort {
    override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> =
        // The raw handle, not RoomDatabase.query: install runs inside openDatabase, which MainActivity calls on
        // the main thread (runBlocking) for an unencrypted database, and Room's query refuses the main thread.
        database().openHelper.writableDatabase.query(SimpleSQLiteQuery(sql, args.toTypedArray())).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add((0 until c.columnCount).associate { i -> c.getColumnName(i) to value(c, i) })
                }
            }
        }

    override fun exec(sql: String, args: List<Any?>) {
        val db = database().openHelper.writableDatabase
        if (args.isEmpty()) db.execSQL(sql) else db.execSQL(sql, args.toTypedArray())
    }

    override fun <T> inTransaction(block: () -> T): T = database().runInTransaction<T> { block() }

    private fun value(c: Cursor, i: Int): Any? = when (c.getType(i)) {
        Cursor.FIELD_TYPE_NULL -> null
        Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
        Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
        else -> c.getString(i)
    }
}
