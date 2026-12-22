//  SPDX-FileCopyrightText: 2026 Aravinth-Earth
//  SPDX-License-Identifier: AGPL-3.0-or-later
package io.payanam.sync

import com.google.common.truth.Truth.assertThat
import io.payanam.database.jvm.schema.PayanamDatabaseSchemaDdl
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import javax.crypto.AEADBadTagException

/** In-memory stand-in for sync-server/cave_sync.py with the same last-writer-wins rule. */
private class FakeServer {
    val salt = "test-salt"
    val rows = linkedMapOf<Pair<String, String>, WireChange>()
    var seq = 0L

    fun transport() = object : SyncTransport {
        override fun hello() = salt

        override fun push(device: String, changes: List<WireChange>) {
            changes.forEach { c ->
                val old = rows[c.t to c.k]
                if (old != null && compareValues(c.at to device, old.at to old.dev) <= 0) return@forEach
                rows[c.t to c.k] = c.copy(seq = ++seq, dev = device)
            }
        }

        override fun pull(since: Long, limit: Int): PullPage {
            val all = rows.values.filter { it.seq > since }.sortedBy { it.seq }
            return PullPage(all.take(limit), all.size > limit)
        }

        private fun compareValues(a: Pair<Long, String>, b: Pair<Long, String>) =
            compareBy<Pair<Long, String>>({ it.first }, { it.second }).compare(a, b)
    }
}

private class Device(server: FakeServer, passphrase: String = "correct horse") {
    val file = Files.createTempFile("payanam-sync", ".db")
    val conn: Connection = DriverManager.getConnection("jdbc:sqlcipher:$file").apply {
        createStatement().use { st ->
            PayanamDatabaseSchemaDdl.TABLES.values.forEach(st::execute)
            PayanamDatabaseSchemaDdl.INDICES.values.forEach(st::execute)
            st.execute("PRAGMA foreign_keys = ON")
        }
    }
    val db = JdbcSqlPort(conn)
    val engine = SyncEngine(db) { _, _ -> server.transport() }.also {
        it.install()
        it.configure("https://cave.test", "token", passphrase)
    }

    /** Inserts a row, filling NOT NULL columns the test does not care about. */
    fun insert(table: String, vararg values: Pair<String, Any?>) {
        val given = values.toMap()
        val filler = db.query("PRAGMA table_info(\"$table\")")
            .filter { it["notnull"] == 1L && it["dflt_value"] == null && it["name"] !in given }
            .associate { col ->
                col["name"] as String to when ((col["type"] as String).uppercase()) {
                    "INTEGER" -> 0L
                    "REAL" -> 0.0
                    else -> "x"
                }
            }
        val all = filler + given
        db.exec(
            "INSERT INTO \"$table\"(${all.keys.joinToString(",") { "\"$it\"" }}) VALUES(${all.keys.joinToString(",") { "?" }})",
            all.values.toList(),
        )
    }

    fun one(sql: String, vararg args: Any?) = db.query(sql, args.toList()).firstOrNull()

    fun count(table: String) = (one("SELECT COUNT(*) AS n FROM $table")!!["n"] as Long).toInt()

    fun close() {
        conn.close()
        Files.deleteIfExists(file)
    }
}

class SyncEngineTest {
    private val server = FakeServer()
    private val devices = mutableListOf<Device>()

    private fun device(pass: String = "correct horse") = Device(server, pass).also(devices::add)

    @After
    fun tearDown() = devices.forEach(Device::close)

    @Test
    fun `triggers capture insert, update, delete and primary-key changes`() {
        val a = device()
        a.engine.syncOnce() // flush the configure-time snapshot (empty here)
        a.insert("tasks", "id" to "t1", "title" to "Run")
        assertThat(a.one("SELECT op FROM sync_outbox WHERE k = '[\"t1\"]'")!!["op"]).isEqualTo("u")
        a.db.exec("UPDATE tasks SET id = 't2' WHERE id = 't1'")
        assertThat(a.one("SELECT op FROM sync_outbox WHERE k = '[\"t1\"]'")!!["op"]).isEqualTo("d")
        assertThat(a.one("SELECT op FROM sync_outbox WHERE k = '[\"t2\"]'")!!["op"]).isEqualTo("u")
        a.db.exec("DELETE FROM tasks WHERE id = 't2'")
        assertThat(a.one("SELECT op FROM sync_outbox WHERE k = '[\"t2\"]'")!!["op"]).isEqualTo("d")
        // Local-only tables are not captured.
        a.insert("day_metrics", "dayKey" to "2026-12-22")
        assertThat(a.count("sync_outbox")).isEqualTo(2)
    }

    @Test
    fun `rows travel between devices encrypted, children after parents, without echo`() {
        val a = device()
        val b = device()
        a.insert("life_dimensions", "id" to "dim_x", "key" to "x", "label" to "X")
        a.insert("tasks", "id" to "t1", "title" to "Run", "dimension_id" to "dim_x")
        a.insert("task_occurrences", "id" to "o1", "taskId" to "t1", "dueDate" to "2026-12-22", "status" to "done")
        a.engine.syncOnce()

        assertThat(server.rows.values.none { it.d?.contains("Run") == true }).isTrue() // server sees ciphertext
        val report = b.engine.syncOnce()

        assertThat(b.one("SELECT title FROM tasks WHERE id = 't1'")!!["title"]).isEqualTo("Run")
        assertThat(b.one("SELECT status FROM task_occurrences WHERE id = 'o1'")!!["status"]).isEqualTo("done")
        assertThat(b.count("sync_outbox")).isEqualTo(0) // applying rows did not echo into the outbox
        assertThat(report.touchedTaskIds).containsExactly("t1")
        assertThat(report.touchedDays).contains("2026-12-22")
        assertThat(report.parked).isEqualTo(0)
    }

    @Test
    fun `a delete reaches the other device and cascades there`() {
        val a = device()
        val b = device()
        a.insert("tasks", "id" to "t1", "title" to "Run")
        a.insert("task_occurrences", "id" to "o1", "taskId" to "t1", "dueDate" to "2026-12-22")
        a.engine.syncOnce()
        b.engine.syncOnce()
        a.db.exec("DELETE FROM tasks WHERE id = 't1'") // cascades o1 locally, both become tombstones
        a.engine.syncOnce()
        b.engine.syncOnce()
        assertThat(b.count("tasks")).isEqualTo(0)
        assertThat(b.count("task_occurrences")).isEqualTo(0)
    }

    @Test
    fun `updating a parent from another device keeps its children (no REPLACE cascade)`() {
        val a = device()
        val b = device()
        a.insert("tasks", "id" to "t1", "title" to "Run")
        a.insert("task_occurrences", "id" to "o1", "taskId" to "t1", "dueDate" to "2026-12-22")
        a.engine.syncOnce()
        b.engine.syncOnce()
        b.db.exec("UPDATE tasks SET title = 'Run 5k' WHERE id = 't1'")
        b.engine.syncOnce()
        a.engine.syncOnce()
        assertThat(a.one("SELECT title FROM tasks WHERE id = 't1'")!!["title"]).isEqualTo("Run 5k")
        assertThat(a.count("task_occurrences")).isEqualTo(1)
    }

    @Test
    fun `newest edit wins on both devices`() {
        val a = device()
        val b = device()
        a.insert("notes", "id" to "n1", "title" to "v0")
        a.engine.syncOnce()
        b.engine.syncOnce()
        a.db.exec("UPDATE notes SET title = 'from a' WHERE id = 'n1'")
        Thread.sleep(5)
        b.db.exec("UPDATE notes SET title = 'from b' WHERE id = 'n1'")
        a.engine.syncOnce()
        b.engine.syncOnce()
        a.engine.syncOnce()
        assertThat(a.one("SELECT title FROM notes WHERE id = 'n1'")!!["title"]).isEqualTo("from b")
        assertThat(b.one("SELECT title FROM notes WHERE id = 'n1'")!!["title"]).isEqualTo("from b")
    }

    @Test
    fun `a natural-key clash is parked and nothing local is deleted`() {
        val a = device()
        val b = device()
        a.insert("day_journal_entries", "id" to "ja", "entryDate" to "2026-12-22")
        b.insert("day_journal_entries", "id" to "jb", "entryDate" to "2026-12-22")
        a.engine.syncOnce()
        val report = b.engine.syncOnce()
        assertThat(report.parked).isEqualTo(1)
        assertThat(b.one("SELECT id FROM day_journal_entries")!!["id"]).isEqualTo("jb")
        assertThat(b.engine.status().parked).isEqualTo(1)
        // Once the clash is resolved locally, the parked row lands on the next cycle.
        b.db.exec("DELETE FROM day_journal_entries WHERE id = 'jb'")
        assertThat(b.engine.syncOnce().parked).isEqualTo(0)
        assertThat(b.one("SELECT id FROM day_journal_entries")!!["id"]).isEqualTo("ja")
    }

    @Test
    fun `connecting a second device does not overwrite newer edits with its seeded defaults`() {
        val a = device()
        a.insert("life_dimensions", "id" to "dim_x", "key" to "x", "label" to "Edited", "updatedAt" to "2026-12-22T10:00:00Z")
        a.engine.syncOnce()
        // b already holds the seeded default from long before a's edit, then connects.
        val b = Device(server).also(devices::add)
        b.engine.disconnect()
        b.db.exec("UPDATE sync_state SET applying = 1")
        b.insert("life_dimensions", "id" to "dim_x", "key" to "x", "label" to "Default", "updatedAt" to "2026-01-01T00:00:00Z")
        b.db.exec("UPDATE sync_state SET applying = 0")
        b.engine.configure("https://cave.test", "token", "correct horse")
        b.engine.syncOnce()
        a.engine.syncOnce()
        assertThat(a.one("SELECT label FROM life_dimensions")!!["label"]).isEqualTo("Edited")
        assertThat(b.one("SELECT label FROM life_dimensions")!!["label"]).isEqualTo("Edited")
    }

    @Test
    fun `wrong passphrase cannot read, and blobs are bound to their row`() {
        val key = SyncCrypto.deriveKey("correct horse", "salt")
        val blob = SyncCrypto.seal(key, "tasks", "[\"t1\"]", "{\"title\":\"secret\"}")
        assertThat(SyncCrypto.open(key, "tasks", "[\"t1\"]", blob)).isEqualTo("{\"title\":\"secret\"}")
        assertThrows(AEADBadTagException::class.java) {
            SyncCrypto.open(SyncCrypto.deriveKey("wrong", "salt"), "tasks", "[\"t1\"]", blob)
        }
        assertThrows(AEADBadTagException::class.java) { SyncCrypto.open(key, "tasks", "[\"t2\"]", blob) }
    }

    @Test
    fun `time stamps parse from epoch and ISO text`() {
        assertThat(SyncEngine.parseTimeMs("1766400000")).isEqualTo(1_766_400_000_000L)
        assertThat(SyncEngine.parseTimeMs(1_766_400_000_000L)).isEqualTo(1_766_400_000_000L)
        assertThat(SyncEngine.parseTimeMs("2026-12-22T10:00:00Z")).isEqualTo(1_797_933_600_000L)
        assertThat(SyncEngine.parseTimeMs("garbage")).isEqualTo(0L)
        assertThat(SyncEngine.parseTimeMs(null)).isEqualTo(0L)
    }
}
