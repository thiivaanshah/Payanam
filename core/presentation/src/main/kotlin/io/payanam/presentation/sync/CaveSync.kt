//  SPDX-FileCopyrightText: 2026 Aravinth-Earth
//  SPDX-License-Identifier: AGPL-3.0-or-later
package io.payanam.presentation.sync

import io.payanam.presentation.data.PayanamDataLayer
import io.payanam.shared.logging.AppLogger
import io.payanam.sync.SyncEngine
import io.payanam.sync.SyncStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.LocalDate

/** What the Settings "Cave sync" section shows. */
data class CaveSyncUiState(
    /** False when no database is open (locked) or the platform does not sync. */
    val available: Boolean = false,
    val status: SyncStatus? = null,
    val busy: Boolean = false,
    val message: String? = null,
)

/**
 * Fork-only: runs the Cave sync engine for whichever data layer is installed (docs/sync/DESIGN.md).
 * A cycle runs every [TICK_MS] while the database is open, and on demand from Settings.
 * shortcut: foreground only (no WorkManager job); Android syncs while the app process is alive and unlocked.
 */
object CaveSync {
    private const val SOURCE = "CaveSync"
    private const val TICK_MS = 60_000L
    const val WEB_REASON = "pwa"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val _state = MutableStateFlow(CaveSyncUiState())
    val state: StateFlow<CaveSyncUiState> = _state.asStateFlow()

    @Volatile private var layer: PayanamDataLayer? = null
    @Volatile private var engine: SyncEngine? = null
    private var loop: Job? = null

    /** Called by `LocalDataLayer.install`. Installs triggers now when the database is already open (desktop). */
    @Synchronized
    fun attach(newLayer: PayanamDataLayer) {
        loop?.cancel()
        loop = null
        val port = newLayer.syncPort
        if (port == null) {
            layer = null
            engine = null
            _state.value = CaveSyncUiState()
            return
        }
        val newEngine = SyncEngine(port)
        // Desktop opens the session before installing the layer, so capture starts before any edit.
        // Android installs at process start while locked; its Room open hook installs the triggers instead.
        runCatching { newEngine.ensureInstalled() }
        layer = newLayer
        engine = newEngine
        loop = scope.launch {
            while (isActive) {
                tick(automatic = true)
                delay(TICK_MS)
            }
        }
    }

    suspend fun syncNow() = tick(automatic = false)

    /** Throws on a bad URL, a wrong token or an unreachable server, so the dialog can say why. */
    suspend fun connect(url: String, token: String, passphrase: String) {
        val e = engine ?: error("Unlock the database first")
        withContext(Dispatchers.IO) {
            lock.withLock {
                e.ensureInstalled()
                e.configure(url.trim(), token.trim(), passphrase)
            }
        }
        tick(automatic = false)
    }

    suspend fun disconnect() {
        val e = engine ?: return
        withContext(Dispatchers.IO) { lock.withLock { e.disconnect() } }
        publish(e, message = "Disconnected")
    }

    private suspend fun tick(automatic: Boolean) {
        val e = engine ?: return
        val l = layer ?: return
        withContext(Dispatchers.IO) {
            lock.withLock {
                val status = runCatching {
                    e.ensureInstalled()
                    e.status()
                }.getOrElse {
                    _state.value = CaveSyncUiState(available = false)
                    return@withLock
                }
                if (!status.configured) {
                    _state.value = CaveSyncUiState(available = true, status = status)
                    return@withLock
                }
                _state.value = _state.value.copy(available = true, status = status, busy = true)
                val message = try {
                    val report = e.syncOnce()
                    advanceRecurrenceForWebCheckIns(l, report.appliedOccurrences)
                    recompute(l, report.touchedTaskIds, report.touchedDays)
                    if (report.pushed + report.applied > 0 || !automatic) {
                        AppLogger.current.i(
                            SOURCE,
                            "Sync cycle done",
                            mapOf("pushed" to report.pushed, "applied" to report.applied, "parked" to report.parked),
                        )
                    }
                    "Sent ${report.pushed}, received ${report.applied}" +
                        if (report.parked > 0) ", ${report.parked} waiting (conflict)" else ""
                } catch (t: Exception) {
                    AppLogger.current.w(SOURCE, "Sync cycle failed", mapOf("reason" to t.message))
                    "Sync failed: ${t.message}"
                }
                publish(e, message)
            }
        }
    }

    /**
     * The PWA only records the occurrence row (what `recordOccurrence` writes); advancing a fixed-schedule
     * habit's due date is the app's own RecurrenceManager step, run here by whichever device receives it.
     * Guard: skip when the task's recurrence state is already at or past this check-in, so a second device
     * that received the advanced task row does not advance it again.
     */
    private suspend fun advanceRecurrenceForWebCheckIns(l: PayanamDataLayer, occurrences: List<Map<String, Any?>>) {
        occurrences.filter { it["statusReason"] == WEB_REASON }.forEach { occ ->
            runCatching {
                val task = l.tasks.getTaskById(occ["taskId"] as String) ?: return@runCatching
                if (!task.recurrenceEnabled) return@runCatching
                val at = (occ["completedAt"] ?: occ["createdAt"]) as String? ?: return@runCatching
                val checkInAt = java.time.LocalDateTime.parse(at.removeSuffix("Z"))
                if (task.lastOccurrenceDate?.isBefore(checkInAt) == false) return@runCatching
                val note = occ["note"] as String?
                when (occ["status"]) {
                    "completed" -> l.recurrenceHandler.onTaskCompleted(task, note, WEB_REASON, null)
                    "skipped" -> l.recurrenceHandler.onTaskSkipped(task, note, WEB_REASON, null)
                }
            }.onFailure { AppLogger.current.w(SOURCE, "Recurrence step for web check-in failed", mapOf("reason" to it.message)) }
        }
    }

    private suspend fun recompute(l: PayanamDataLayer, tasks: Set<String>, days: Set<String>) {
        tasks.forEach { id ->
            runCatching { l.scoreRollupTrigger.recalcForRuleChange(id) }
                .onFailure { AppLogger.current.w(SOURCE, "Rollup after sync failed", mapOf("task" to id)) }
        }
        days.mapNotNull { runCatching { LocalDate.parse(it) }.getOrNull() }.forEach { day ->
            runCatching { l.scoreRollupTrigger.recalcDayOnly(day) }
        }
    }

    private fun publish(e: SyncEngine, message: String?) {
        val status = runCatching { e.status() }.getOrNull()
        _state.value = CaveSyncUiState(available = status != null, status = status, busy = false, message = message)
    }
}
