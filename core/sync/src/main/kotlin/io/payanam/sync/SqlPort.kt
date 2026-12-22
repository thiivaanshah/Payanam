//  SPDX-FileCopyrightText: 2026 Aravinth-Earth
//  SPDX-License-Identifier: AGPL-3.0-or-later
package io.payanam.sync

import java.sql.Connection

/**
 * The few SQL calls sync needs, so one engine runs over Android's SupportSQLiteDatabase and desktop JDBC.
 * Values are Long, Double, String or null (the schema has no BLOB columns).
 */
interface SqlPort {
    fun query(sql: String, args: List<Any?> = emptyList()): List<Map<String, Any?>>

    fun exec(sql: String, args: List<Any?> = emptyList())

    fun <T> inTransaction(block: () -> T): T
}

/** Desktop adapter over the app's open JDBC connection. */
class JdbcSqlPort(private val connection: Connection) : SqlPort {
    override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> =
        connection.prepareStatement(sql).use { st ->
            args.forEachIndexed { i, v -> st.setObject(i + 1, v) }
            st.executeQuery().use { rs ->
                val meta = rs.metaData
                buildList {
                    while (rs.next()) {
                        add(
                            (1..meta.columnCount).associate { c ->
                                meta.getColumnLabel(c) to normalise(rs.getObject(c))
                            },
                        )
                    }
                }
            }
        }

    override fun exec(sql: String, args: List<Any?>) {
        connection.prepareStatement(sql).use { st ->
            args.forEachIndexed { i, v -> st.setObject(i + 1, v) }
            st.execute()
        }
    }

    override fun <T> inTransaction(block: () -> T): T {
        val wasAuto = connection.autoCommit
        connection.autoCommit = false
        try {
            val result = block()
            connection.commit()
            return result
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = wasAuto
        }
    }
}

internal fun normalise(v: Any?): Any? = when (v) {
    null -> null
    is Int -> v.toLong()
    is Short -> v.toLong()
    is Float -> v.toDouble()
    is Boolean -> if (v) 1L else 0L
    is Long, is Double, is String -> v
    else -> v.toString()
}
