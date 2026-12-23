# Cave sync — design (fork only)

Personal fork. Upstream (`Aravinth-Earth/Payanam`, `dev` @ b006d385, 2026-12-22) has **no sync code**:
`docs/VISION.md` lists "Sync (e2ee, cross-device)" as planned, with no branch, issue or PR.

## Decision: who covers what

| Device | Client | Why |
|---|---|---|
| Laptop | existing Compose desktop app, made adaptive | It already has the full feature set (habits, lenses, day plans, scoring). A web app would trail it for months. |
| Android | existing app | same engine as desktop |
| iPhone | new PWA (plain HTML/JS), served by the sync server | Kotlin/JVM domain code cannot run in Safari |

Order: sync server → Kotlin engine → wire desktop + Android → PWA → laptop UI.
Sync is the foundation; the PWA is just another sync client; laptop UI is independent.

## Shape

```
 Android (Room) ─┐                       ┌─ PWA (IndexedDB, iPhone/any browser)
                 ├── HTTPS (tailscale serve) ── cave-sync (Python stdlib + SQLite) ── c4v3
 Desktop (JDBC) ─┘
```

* **The server is a dumb relay.** It stores the newest version of every row as an encrypted blob plus
  metadata `(table, pk, op, at, device, seq)`. It cannot read the data (end-to-end encryption).
* **Change capture = SQLite triggers**, installed on open (`CREATE TRIGGER IF NOT EXISTS`, column list read
  live from `PRAGMA table_info`, so a Room migration that rebuilds a table just gets its triggers back
  on the next open). Android Room and desktop JDBC write the same schema (desktop checks Room's identity hash),
  so one installer covers both. Triggers write to `sync_outbox(tbl, pk, op, at)`; one row per pk (latest wins).
  Deletes write an outbox row with op `d`: that is the **tombstone** the schema lacks.
* **Echo guard**: triggers skip when `sync_state.applying = 1`, which the engine sets while it applies pulled rows.
* **Conflicts**: last-writer-wins per row on `at` (device clock, ms). Ties broken by device id.
  `shortcut: wall-clock LWW, skewed clocks can lose an edit; upgrade to a hybrid logical clock if that bites.`

## Protocol (JSON over HTTPS, `Authorization: Bearer <token>`)

| Call | Body / query | Returns |
|---|---|---|
| `GET /api/hello` | – | `{v:1, salt}` (salt for the key derivation) |
| `POST /api/push` | `{device, changes:[{t,k,op,at,d}]}` | `{accepted, rejected, seq}` |
| `GET /api/pull` | `?since=<seq>&limit=500` | `{changes:[{seq,t,k,op,at,dev,d}], more}` |

`t` table, `k` primary key as a JSON array string (`["uuid"]`, `["task","tag"]`), `op` `u`|`d`,
`d` = base64(iv12 ‖ AES-256-GCM(row JSON)), null for deletes. Key = PBKDF2-SHA256(passphrase, salt, 310k).
Visible to the server: table names, opaque ids, timestamps, row counts. Not visible: any content.

## Client cycle

1. **Push**: read outbox, for `u` read the current row as JSON, encrypt, send. Delete outbox rows whose `at`
   did not change meanwhile.
2. **Pull** since the stored cursor, decrypt, apply in one transaction with `applying = 1`:
   * upserts in parent→child table order with `INSERT … ON CONFLICT(pk) DO UPDATE` — **never `REPLACE`**,
     which deletes first and would `ON DELETE CASCADE` away the children;
   * deletes in child→parent order;
   * skip a pulled change if the local outbox holds a newer one for that pk;
   * each row in a SAVEPOINT; a row that breaks a UNIQUE natural key (journal date, tag name, occurrence
     task+date, …) or a FK is parked in `sync_parked` and retried next cycle. Nothing is deleted to make
     room for it. Parked count is shown in Settings.
3. **Recompute** scores for touched tasks/days through the app's own `ScoreRollupTrigger`.

## What syncs

Synced (user data): `life_dimensions, tags, day_plan_templates, import_batches, tasks, notes, journal_notes,
day_journal_entries, time_goals, time_rules, scoring_config, time_entries, task_occurrences, task_reschedules,
day_journal_responses, task_tags, note_tags, time_entry_tags, day_plan_template_allocations,
day_plan_allocations, day_plan_policies, day_type_template_preferences` (in that apply order).

Local only: `habit_metrics, dimension_metrics, day_metrics, daily_insights` (derived, recomputed),
`app_settings, user_preferences` (per-device), `scheduled_notifications` (per-device alarms),
`lens_reflections` (`shortcut: generated per device, would duplicate; sync it once ids are deterministic`).

## Not in v1
Multi-user, sharing, server-side search, sync of settings, history/undo beyond latest version.

## MCP-ready (not built, not exposed)
Decision 2026-12-23: keep the code shaped so an MCP server (the protocol an AI assistant uses to call an
app's features as tools) can be added later; build and expose nothing until the app's purpose is settled.

- **Where it would run:** as one more sync client on a trusted device (the laptop, or c4v3 next to the relay),
  holding the sync passphrase like the PWA does. Never inside `cave_sync.py`: the relay only sees ciphertext,
  and that must stay true.
- **The tool boundary already exists:** `web/js/model.js` is the action layer and uses no browser APIs
  (`crypto.js` uses Web Crypto, which Node also has). Only `web/js/db.js` is browser storage (IndexedDB). A
  later MCP process swaps `db.js` for a file-backed store with the same exports (`tables`, `write`, `keyOf`,
  `syncOnce`) and maps tools 1:1:

  | MCP tool | model.js |
  |---|---|
  | `today` (read) | `habitsToday`, `tasksToday`, `activeEntry` |
  | `time_summary` (read) | `entriesBetween`, `minutesByDimension` |
  | `list_notes` (read) | `notes` |
  | `add_task` / `complete_task` | `addTask`, `setTaskDone` |
  | `check_in_habit` | `checkIn` (habit advance still done by the Kotlin apps) |
  | `start_timer` / `stop_timer` | `startTimer`, `stopTimer` |
  | `add_note` | `addNote` |
- **Keep it so:** no DOM or IndexedDB calls in `model.js`; every write goes through `db.write` (so it syncs and
  is captured); new features add a model function first, UI second.
- **When exposed:** local stdio first (no network port); write tools behind a confirm; a separate token from
  the relay's.
