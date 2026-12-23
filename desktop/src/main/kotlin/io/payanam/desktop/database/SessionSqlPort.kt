//  SPDX-FileCopyrightText: 2026 Aravinth-Earth
//  SPDX-License-Identifier: AGPL-3.0-or-later
package io.payanam.desktop.database

import io.payanam.database.jvm.PayanamDatabaseSession
import io.payanam.sync.JdbcSqlPort
import io.payanam.sync.SqlPort

/**
 * Fork-only: sync's SQL over the desktop session. Every call holds the session lock (the shared
 * connection is not safe to use concurrently, see [PayanamDatabaseSession.withSerializedAccess]);
 * the lock is NOT held across the network calls between them.
 */
class SessionSqlPort(private val session: PayanamDatabaseSession) : SqlPort {
    override fun query(sql: String, args: List<Any?>) =
        session.withSerializedAccess { JdbcSqlPort(it).query(sql, args) }

    override fun exec(sql: String, args: List<Any?>) =
        session.withSerializedAccess { JdbcSqlPort(it).exec(sql, args) }

    // The monitor is reentrant, so the block's own query/exec calls re-enter it on this thread.
    override fun <T> inTransaction(block: () -> T): T =
        session.withSerializedAccess { JdbcSqlPort(it).inTransaction(block) }
}
