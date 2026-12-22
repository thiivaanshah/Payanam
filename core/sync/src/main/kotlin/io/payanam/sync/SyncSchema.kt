//  SPDX-FileCopyrightText: 2026 Aravinth-Earth
//  SPDX-License-Identifier: AGPL-3.0-or-later
package io.payanam.sync

/** Which tables sync, in parent-to-child apply order (see docs/sync/DESIGN.md "What syncs"). */
object SyncSchema {
    val TABLES: List<String> = listOf(
        "life_dimensions", "tags", "day_plan_templates", "import_batches",
        "tasks", "notes", "journal_notes", "day_journal_entries", "time_goals", "time_rules", "scoring_config",
        "time_entries", "task_occurrences", "task_reschedules", "day_journal_responses",
        "task_tags", "note_tags", "time_entry_tags",
        "day_plan_template_allocations", "day_plan_allocations", "day_plan_policies",
        "day_type_template_preferences",
    )

    private const val NOW_MS = "CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)"
    private const val NOT_APPLYING = "(SELECT applying FROM sync_state WHERE id = 1) = 0"

    data class Column(val name: String, val pkPosition: Int)

    fun columns(db: SqlPort, table: String): List<Column> =
        db.query("PRAGMA table_info(\"$table\")").map {
            Column(it["name"] as String, (it["pk"] as Long).toInt())
        }

    fun primaryKey(cols: List<Column>): List<String> =
        cols.filter { it.pkPosition > 0 }.sortedBy { it.pkPosition }.map { it.name }

    /**
     * Idempotent: creates the sync tables and (re)creates triggers on every open, so a migration that
     * rebuilt a table, or a restored backup, gets them back. Column lists come from the live schema.
     */
    fun install(db: SqlPort) {
        db.exec(
            "CREATE TABLE IF NOT EXISTS sync_state(id INTEGER PRIMARY KEY CHECK (id = 1), " +
                "applying INTEGER NOT NULL DEFAULT 0, cursor INTEGER NOT NULL DEFAULT 0, " +
                "device TEXT NOT NULL, url TEXT, token TEXT, key_b64 TEXT, last_sync_at INTEGER, last_error TEXT)",
        )
        db.exec(
            "INSERT OR IGNORE INTO sync_state(id, device) VALUES(1, lower(hex(randomblob(8))))",
        )
        // A crash mid-apply must not leave capture switched off for good.
        db.exec("UPDATE sync_state SET applying = 0 WHERE id = 1")
        db.exec(
            "CREATE TABLE IF NOT EXISTS sync_outbox(t TEXT NOT NULL, k TEXT NOT NULL, op TEXT NOT NULL, " +
                "at INTEGER NOT NULL, PRIMARY KEY(t, k))",
        )
        db.exec(
            "CREATE TABLE IF NOT EXISTS sync_parked(t TEXT NOT NULL, k TEXT NOT NULL, op TEXT NOT NULL, " +
                "at INTEGER NOT NULL, dev TEXT NOT NULL, data TEXT, reason TEXT, PRIMARY KEY(t, k))",
        )
        val existing = db.query("SELECT name FROM sqlite_master WHERE type = 'table'").map { it["name"] }.toSet()
        TABLES.filter { it in existing }.forEach { table -> installTriggers(db, table) }
    }

    private fun installTriggers(db: SqlPort, table: String) {
        val pk = primaryKey(columns(db, table))
        require(pk.isNotEmpty()) { "table $table has no primary key" }
        fun key(prefix: String) = pk.joinToString(",", "json_array(", ")") { "$prefix.\"$it\"" }
        fun record(prefix: String, op: String) =
            "INSERT INTO sync_outbox(t, k, op, at) VALUES('$table', ${key(prefix)}, '$op', $NOW_MS) " +
                "ON CONFLICT(t, k) DO UPDATE SET op = excluded.op, at = excluded.at;"
        val pkChanged = pk.joinToString(" OR ") { "OLD.\"$it\" IS NOT NEW.\"$it\"" }
        // Drop first so a changed column list or primary key is picked up.
        listOf("i", "u", "k", "d").forEach { db.exec("DROP TRIGGER IF EXISTS sync_${it}_$table") }
        db.exec(
            "CREATE TRIGGER sync_i_$table AFTER INSERT ON \"$table\" WHEN $NOT_APPLYING " +
                "BEGIN ${record("NEW", "u")} END",
        )
        db.exec(
            "CREATE TRIGGER sync_u_$table AFTER UPDATE ON \"$table\" WHEN $NOT_APPLYING " +
                "BEGIN ${record("NEW", "u")} END",
        )
        db.exec(
            "CREATE TRIGGER sync_k_$table AFTER UPDATE ON \"$table\" WHEN $NOT_APPLYING AND ($pkChanged) " +
                "BEGIN ${record("OLD", "d")} END",
        )
        db.exec(
            "CREATE TRIGGER sync_d_$table AFTER DELETE ON \"$table\" WHEN $NOT_APPLYING " +
                "BEGIN ${record("OLD", "d")} END",
        )
    }
}
