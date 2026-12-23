//  SPDX-FileCopyrightText: 2026 Aravinth-Earth
//  SPDX-License-Identifier: AGPL-3.0-or-later
package io.payanam.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64

data class SyncReport(
    val pushed: Int,
    val pulled: Int,
    val applied: Int,
    val parked: Int,
    /** Tasks whose rows or occurrences changed: recompute their rollups. */
    val touchedTaskIds: Set<String>,
    /** ISO dates (yyyy-MM-dd) whose inputs changed: recompute those days. */
    val touchedDays: Set<String>,
    /** task_occurrences rows that arrived (decrypted), so the app can run its own recurrence step for them. */
    val appliedOccurrences: List<Map<String, Any?>> = emptyList(),
)

data class SyncStatus(
    val configured: Boolean,
    val url: String?,
    val device: String,
    val pending: Int,
    val parked: Int,
    val lastSyncAt: Long?,
    val lastError: String?,
)

/**
 * One sync cycle = push the outbox, pull everything since the cursor, apply it, retry parked rows.
 * Blocking; call it off the main thread. The caller serialises calls (one cycle at a time).
 */
class SyncEngine(
    private val db: SqlPort,
    private val transportFactory: (url: String, token: String) -> SyncTransport = ::HttpSyncTransport,
) {
    private val order = SyncSchema.TABLES.withIndex().associate { it.value to it.index }
    private val columnsCache = mutableMapOf<String, List<SyncSchema.Column>>()

    fun install() {
        SyncSchema.install(db)
        columnsCache.clear()
    }

    /** Cheap check (one query) that re-installs only when triggers are missing, e.g. after a migration. */
    fun ensureInstalled() {
        val tables = db.query("SELECT name FROM sqlite_master WHERE type = 'table'").map { it["name"] }.toSet()
        val expected = SyncSchema.TABLES.count { it in tables } * 4
        val present = db.query("SELECT COUNT(*) AS n FROM sqlite_master WHERE type = 'trigger' AND name LIKE 'sync\\_%' ESCAPE '\\'")
            .single()["n"] as Long
        if ("sync_state" !in tables || present.toInt() != expected) install()
    }

    /** Stores the server and the derived key in sync_state, inside the app's encrypted database. */
    fun configure(url: String, token: String, passphrase: String) {
        val salt = transportFactory(url, token).hello()
        val key = SyncCrypto.deriveKey(passphrase, salt)
        db.exec(
            "UPDATE sync_state SET url = ?, token = ?, key_b64 = ?, cursor = 0, last_error = NULL WHERE id = 1",
            listOf(url, token, Base64.getEncoder().encodeToString(key)),
        )
        // Everything already on this device is news to the server.
        enqueueAllRows()
    }

    fun disconnect() {
        db.exec("UPDATE sync_state SET url = NULL, token = NULL, key_b64 = NULL WHERE id = 1")
    }

    fun status(): SyncStatus {
        val s = state()
        return SyncStatus(
            configured = s["url"] != null,
            url = s["url"] as String?,
            device = s["device"] as String,
            pending = count("sync_outbox"),
            parked = count("sync_parked"),
            lastSyncAt = s["last_sync_at"] as Long?,
            lastError = s["last_error"] as String?,
        )
    }

    fun syncOnce(): SyncReport {
        val s = state()
        val url = s["url"] as String? ?: error("sync is not configured")
        val transport = transportFactory(url, s["token"] as String)
        val key = Base64.getDecoder().decode(s["key_b64"] as String)
        val device = s["device"] as String
        try {
            val pushed = push(transport, key, device)
            val touched = Touched()
            var pulled = 0
            var applied = 0
            var cursor = s["cursor"] as Long
            do {
                val page = transport.pull(cursor, PAGE)
                val fresh = page.changes.filter { it.dev != device }.map { decrypt(key, it) }
                applied += applyBatch(fresh, touched)
                pulled += page.changes.size
                if (page.changes.isNotEmpty()) {
                    cursor = page.changes.last().seq
                    db.exec("UPDATE sync_state SET cursor = ? WHERE id = 1", listOf(cursor))
                }
            } while (page.more)
            applied += retryParked(touched)
            db.exec(
                "UPDATE sync_state SET last_sync_at = ?, last_error = NULL WHERE id = 1",
                listOf(System.currentTimeMillis()),
            )
            return SyncReport(pushed, pulled, applied, count("sync_parked"), touched.tasks, touched.days, touched.occurrences)
        } catch (e: Exception) {
            db.exec(
                "UPDATE sync_state SET last_error = ? WHERE id = 1",
                listOf("${e::class.simpleName}: ${e.message}".take(300)),
            )
            throw e
        }
    }

    // ---- push ------------------------------------------------------------------------------------

    private fun push(transport: SyncTransport, key: ByteArray, device: String): Int {
        var total = 0
        while (true) {
            val batch = db.query("SELECT t, k, op, at FROM sync_outbox ORDER BY at LIMIT $PAGE")
            if (batch.isEmpty()) return total
            val wire = batch.map { o ->
                val t = o["t"] as String
                val k = o["k"] as String
                val row = if (o["op"] == "u") readRow(t, k) else null
                val d = row?.let { SyncCrypto.seal(key, t, k, rowToJson(it).toString()) }
                WireChange(t, k, if (d == null) "d" else "u", o["at"] as Long, d)
            }
            transport.push(device, wire)
            db.inTransaction {
                // Only forget entries that did not change while we were sending them.
                batch.forEach { o ->
                    db.exec(
                        "DELETE FROM sync_outbox WHERE t = ? AND k = ? AND at = ?",
                        listOf(o["t"], o["k"], o["at"]),
                    )
                }
            }
            total += wire.size
            if (batch.size < PAGE) return total
        }
    }

    /**
     * Stamps each existing row with its own edit time, not "now": a freshly connected device must not
     * overwrite real edits made elsewhere with its untouched defaults (e.g. the seeded dimensions).
     */
    private fun enqueueAllRows() {
        db.inTransaction {
            SyncSchema.TABLES.filter(::tableExists).forEach { t ->
                val cols = columns(t)
                val pk = SyncSchema.primaryKey(cols)
                val keyExpr = pk.joinToString(",", "json_array(", ")") { "\"$it\"" }
                val stamp = TIME_FIELDS.firstOrNull { f -> cols.any { it.name == f } }
                val stampExpr = stamp?.let { "\"$it\"" } ?: "NULL"
                db.query("SELECT $keyExpr AS k, $stampExpr AS s FROM \"$t\"").forEach { r ->
                    db.exec(
                        "INSERT INTO sync_outbox(t, k, op, at) VALUES(?, ?, 'u', ?) ON CONFLICT(t, k) DO NOTHING",
                        listOf(t, r["k"], parseTimeMs(r["s"])),
                    )
                }
            }
        }
    }

    // ---- apply -----------------------------------------------------------------------------------

    private class Incoming(
        val t: String,
        val k: String,
        val op: String,
        val at: Long,
        val dev: String,
        val data: JsonObject?,
    )

    private class Touched {
        val tasks = mutableSetOf<String>()
        val days = mutableSetOf<String>()
        val occurrences = mutableListOf<Map<String, Any?>>()
    }

    private fun decrypt(key: ByteArray, c: WireChange): Incoming = Incoming(
        c.t, c.k, c.op, c.at, c.dev,
        c.d?.let { Json.parseToJsonElement(SyncCrypto.open(key, c.t, c.k, it)).jsonObject },
    )

    private fun applyBatch(changes: List<Incoming>, touched: Touched): Int {
        if (changes.isEmpty()) return 0
        val known = changes.filter { it.t in order && tableExists(it.t) }
        val upserts = known.filter { it.op == "u" }.sortedBy { order.getValue(it.t) }
        val deletes = known.filter { it.op == "d" }.sortedByDescending { order.getValue(it.t) }
        return (upserts + deletes).count { applyOne(it, touched) }
    }

    private fun retryParked(touched: Touched): Int {
        val parked = db.query("SELECT t, k, op, at, dev, data FROM sync_parked").map {
            Incoming(
                it["t"] as String, it["k"] as String, it["op"] as String, it["at"] as Long, it["dev"] as String,
                (it["data"] as String?)?.let { d -> Json.parseToJsonElement(d).jsonObject },
            )
        }
        if (parked.isEmpty()) return 0
        val sorted = parked.filter { it.op == "u" }.sortedBy { order[it.t] ?: Int.MAX_VALUE } +
            parked.filter { it.op == "d" }.sortedByDescending { order[it.t] ?: -1 }
        return sorted.count { applyOne(it, touched) }
    }

    /**
     * Returns true when the change landed. A row that breaks a constraint is parked, never forced in.
     * One transaction per row, not SAVEPOINTs: Android's SQLiteSession treats any statement starting with
     * ROLLBACK as "end the transaction", and its nested transactions fail the parent when a child fails.
     */
    private fun applyOne(c: Incoming, touched: Touched): Boolean {
        val localAt = db.query("SELECT at FROM sync_outbox WHERE t = ? AND k = ?", listOf(c.t, c.k))
            .firstOrNull()?.get("at") as Long?
        if (localAt != null && localAt >= c.at) {
            // Our pending edit is newer; the server decides when we push it.
            db.exec("DELETE FROM sync_parked WHERE t = ? AND k = ?", listOf(c.t, c.k))
            return false
        }
        try {
            val before = db.inTransaction {
                db.exec("UPDATE sync_state SET applying = 1 WHERE id = 1")
                val before = readRow(c.t, c.k)
                if (c.op == "d") deleteRow(c.t, c.k) else upsertRow(c.t, c.data ?: error("upsert without data"))
                db.exec("UPDATE sync_state SET applying = 0 WHERE id = 1")
                db.exec("DELETE FROM sync_outbox WHERE t = ? AND k = ?", listOf(c.t, c.k))
                db.exec("DELETE FROM sync_parked WHERE t = ? AND k = ?", listOf(c.t, c.k))
                before
            }
            recordTouched(c.t, c.k, c.data, before, touched)
            return true
        } catch (e: Exception) {
            // The transaction rolled back, applying flag included.
            db.exec(
                "INSERT INTO sync_parked(t, k, op, at, dev, data, reason) VALUES(?, ?, ?, ?, ?, ?, ?) " +
                    "ON CONFLICT(t, k) DO UPDATE SET op = excluded.op, at = excluded.at, dev = excluded.dev, " +
                    "data = excluded.data, reason = excluded.reason",
                listOf(c.t, c.k, c.op, c.at, c.dev, c.data?.toString(), (e.message ?: e::class.simpleName)?.take(300)),
            )
            return false
        }
    }

    private fun upsertRow(t: String, data: JsonObject) {
        val cols = columns(t)
        val pk = SyncSchema.primaryKey(cols)
        val present = cols.map { it.name }.filter { it in data } // drop columns this schema does not have
        require(pk.all { it in present }) { "row is missing its primary key" }
        val names = present.joinToString(",") { "\"$it\"" }
        val marks = present.joinToString(",") { "?" }
        val updates = present.filter { it !in pk }
        // ON CONFLICT DO UPDATE, never REPLACE: REPLACE deletes first and would cascade away the children.
        val onConflict = if (updates.isEmpty()) {
            "DO NOTHING"
        } else {
            "DO UPDATE SET " + updates.joinToString(",") { "\"$it\" = excluded.\"$it\"" }
        }
        db.exec(
            "INSERT INTO \"$t\"($names) VALUES($marks) ON CONFLICT(${pk.joinToString(",") { "\"$it\"" }}) $onConflict",
            present.map { jsonToValue(data.getValue(it)) },
        )
    }

    private fun deleteRow(t: String, k: String) {
        val pk = SyncSchema.primaryKey(columns(t))
        db.exec("DELETE FROM \"$t\" WHERE ${pkWhere(pk)}", keyValues(k))
    }

    private fun readRow(t: String, k: String): Map<String, Any?>? {
        val pk = SyncSchema.primaryKey(columns(t))
        return db.query("SELECT * FROM \"$t\" WHERE ${pkWhere(pk)}", keyValues(k)).firstOrNull()
    }

    private fun recordTouched(t: String, k: String, data: JsonObject?, before: Map<String, Any?>?, touched: Touched) {
        val after = data?.mapValues { jsonToValue(it.value) }
        if (t == "task_occurrences" && after != null) touched.occurrences += after
        listOfNotNull(after, before).forEach { row ->
            when (t) {
                "tasks" -> touched.tasks += keyValues(k).first() as String
                "task_occurrences", "task_reschedules" -> (row["taskId"] as? String)?.let(touched.tasks::add)
            }
            DAY_FIELDS.forEach { f -> (row[f] as? String)?.let { DAY.find(it)?.value }?.let(touched.days::add) }
        }
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private fun columns(t: String) = columnsCache.getOrPut(t) { SyncSchema.columns(db, t) }

    private fun tableExists(t: String) = columns(t).isNotEmpty()

    private fun pkWhere(pk: List<String>) = pk.joinToString(" AND ") { "\"$it\" = ?" }

    private fun keyValues(k: String): List<Any?> = Json.parseToJsonElement(k).jsonArray.map(::jsonToValue)

    private fun state() = db.query("SELECT * FROM sync_state WHERE id = 1").single()

    private fun count(table: String) = (db.query("SELECT COUNT(*) AS n FROM $table").single()["n"] as Long).toInt()

    companion object {
        private const val PAGE = 500
        private val DAY_FIELDS = listOf("day_key", "dueDate", "entryDate", "startedAt", "newDueDate", "previousDueDate")
        private val DAY = Regex("""\d{4}-\d{2}-\d{2}""")
        private val TIME_FIELDS = listOf("updatedAt", "updated_at", "createdAt", "created_at")

        /** Epoch ms from an epoch number (s or ms) or ISO-8601 text; 0 when unknown, so any real edit wins. */
        internal fun parseTimeMs(v: Any?): Long {
            val text = v?.toString()?.trim().orEmpty()
            text.toLongOrNull()?.let { return if (it < 100_000_000_000L) it * 1000 else it }
            return runCatching { java.time.Instant.parse(text).toEpochMilli() }
                .recoverCatching { java.time.OffsetDateTime.parse(text).toInstant().toEpochMilli() }
                .recoverCatching {
                    java.time.LocalDateTime.parse(text).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                }
                .getOrDefault(0L)
        }

        internal fun rowToJson(row: Map<String, Any?>): JsonObject = JsonObject(
            row.mapValues { (_, v) ->
                when (v) {
                    null -> JsonNull
                    is Long -> JsonPrimitive(v)
                    is Double -> JsonPrimitive(v)
                    else -> JsonPrimitive(v.toString())
                }
            },
        )

        internal fun jsonToValue(e: JsonElement): Any? {
            if (e is JsonNull) return null
            val p = e.jsonPrimitive
            if (p.isString) return p.content
            return p.content.toLongOrNull() ?: p.content.toDouble()
        }
    }
}
