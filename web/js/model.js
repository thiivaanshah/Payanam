// SPDX-License-Identifier: AGPL-3.0-or-later
// Reads and writes over the synced rows. Every write mirrors the Kotlin repository it stands in for
// (TaskRepositoryJvm, TaskOccurrenceRepositoryJvm, TimeEntryRepositoryJvm, NoteRepositoryJvm), so the
// apps can read what the web wrote. Date text is ISO_LOCAL_DATE_TIME, the app's PersistedDateTime format.
import { tables, write, keyOf } from './db.js';

export const WEB_REASON = 'pwa'; // CaveSync.WEB_REASON: the Kotlin side advances the habit for these
const pad = (n) => String(n).padStart(2, '0');
export const dayKey = (d = new Date()) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
export const localIso = (d = new Date()) => `${dayKey(d)}T${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
export const parseLocal = (s) => (s ? new Date(s.replace(/Z$/, '')) : null);
const rows = (t) => [...(tables.get(t)?.values() ?? [])];
const uuid = () => crypto.randomUUID();

// ---------- reads
export function dimensions() {
  return rows('life_dimensions').filter((d) => d.isActive === 1 && d.id !== 'dim_unassigned')
    .sort((a, b) => a.sortOrder - b.sortOrder || a.label.localeCompare(b.label));
}
export const dimension = (id) => tables.get('life_dimensions')?.get(keyOf(id ?? 'dim_unassigned'));

/** "3/7" = 3 times in any 7 days (a frequency habit); anything else is a fixed schedule. */
export function frequency(rule) {
  const m = /^(?:FREQ=)?(\d+)\/(\d+)$/.exec((rule ?? '').trim());
  return m ? { times: +m[1], days: +m[2] } : null;
}

const occurrencesOf = (taskId) => rows('task_occurrences').filter((o) => o.taskId === taskId);

/**
 * Habits for today. Fixed schedule: due when its due date is today or earlier.
 * Frequency: listed while the count in the window is short.
 * shortcut: an approximation of RecurrenceManager's due logic; the apps stay the source of truth.
 */
export function habitsToday(today = dayKey()) {
  return rows('tasks')
    .filter((t) => t.recurrenceEnabled === 1 && t.status !== 'archived' && !t.archivedAt)
    .map((t) => {
      const occ = occurrencesOf(t.id);
      const todays = occ.find((o) => o.dueDate.slice(0, 10) === today);
      const doneToday = todays?.status === 'completed';
      const f = frequency(t.recurrenceRule);
      let due; let caption;
      if (f) {
        const since = new Date(today); since.setDate(since.getDate() - (f.days - 1));
        const n = occ.filter((o) => o.status === 'completed' && o.dueDate.slice(0, 10) >= dayKey(since)).length;
        due = n < f.times || doneToday;
        caption = `${n} of ${f.times} in ${f.days} days`;
      } else {
        due = (t.day_key ?? t.dueDate?.slice(0, 10) ?? today) <= today || doneToday;
        caption = (t.recurrenceRule ?? 'daily').toLowerCase().replace(/^freq=/, '');
      }
      return { task: t, due, doneToday, todays, caption, dim: dimension(t.dimension_id) };
    })
    .filter((h) => h.due)
    .sort((a, b) => a.doneToday - b.doneToday || a.task.title.localeCompare(b.task.title));
}

/** One-off tasks due today or overdue, then the ones finished today. Mirrors TODAY_SQL plus overdue. */
export function tasksToday(today = dayKey()) {
  const open = rows('tasks').filter((t) => t.recurrenceEnabled !== 1 && t.status === 'pending'
    && (t.day_key ?? t.dueDate?.slice(0, 10)) && (t.day_key ?? t.dueDate.slice(0, 10)) <= today);
  const done = rows('tasks').filter((t) => t.recurrenceEnabled !== 1 && t.status === 'completed'
    && t.completedAt?.slice(0, 10) === today);
  const byDue = (a, b) => (a.dueDate ?? '').localeCompare(b.dueDate ?? '');
  return [...open.sort(byDue), ...done.sort(byDue)].map((t) => ({
    task: t, dim: dimension(t.dimension_id), overdue: t.status === 'pending' && (t.day_key ?? t.dueDate.slice(0, 10)) < today,
  }));
}

export const activeEntry = () => rows('time_entries').find((e) => !e.endedAt) ?? null;

/** Minutes of each entry that fall inside [from, to). An open entry runs to now. */
export function entriesBetween(from, to) {
  const now = new Date();
  return rows('time_entries').map((e) => {
    const s = parseLocal(e.startedAt); const end = e.endedAt ? parseLocal(e.endedAt) : now;
    const a = Math.max(s, from); const b = Math.min(end, to);
    return { entry: e, start: new Date(a), end: new Date(b), minutes: Math.max(0, (b - a) / 60000), dim: dimension(e.dimension_id) };
  }).filter((x) => x.minutes > 0).sort((x, y) => x.start - y.start);
}

export function dayBounds(d = new Date()) {
  const from = new Date(d.getFullYear(), d.getMonth(), d.getDate());
  return [from, new Date(from.getTime() + 86400000)];
}

/** Minutes per dimension for a list from entriesBetween, largest first; sums to the list's total. */
export function minutesByDimension(list) {
  const m = new Map();
  for (const x of list) {
    const id = x.dim?.id ?? 'dim_unassigned';
    m.set(id, (m.get(id) ?? 0) + x.minutes);
  }
  return [...m].map(([id, minutes]) => ({ dim: dimension(id), id, minutes })).sort((a, b) => b.minutes - a.minutes);
}

export function notes() {
  return rows('journal_notes').sort((a, b) => b.created_at.localeCompare(a.created_at));
}

// ---------- writes

const taskRow = (title, dim, now) => ({
  id: uuid(), title, description: null, status: 'pending',
  dueDate: `${dayKey(now)}T23:59:00`, createdAt: localIso(now), updatedAt: localIso(now),
  completedAt: null, archivedAt: null, recurrenceEnabled: 0, recurrenceRule: null,
  // The defaults TaskRepositoryJvm.createTask applies when the form leaves them empty.
  durationMinutes: 60, impactLevel: 'Moderate Impact', goalAlignment: 'Moderate Alignment',
  energyLevel: 'Moderate', controlLevel: 'Office/Colleagues Dependent',
  lifeIntentionCategory: dim?.label ?? 'Unassigned', dimension_id: dim?.id ?? 'dim_unassigned',
  day_key: dayKey(now), explicitUrgency: null, focusRequired: null, recurrenceStrategy: null,
  blockedReason: null, completionRate: null, externalDependency: null, notificationMode: 'auto',
  customNotificationMinutes: null, taskScore: null, lastOccurrenceDate: null, dayBoundaryHour: 0,
  import_source: null, import_id: null, imported_at: null, import_batch_id: null,
});

export async function addTask(title, dimId, now = new Date()) {
  const row = taskRow(title.trim(), dimension(dimId), now);
  await write('tasks', keyOf(row.id), row);
  return row;
}

/** TaskRepositoryJvm.setStatus: status, completedAt, updatedAt. */
export async function setTaskDone(task, done, now = new Date()) {
  const row = { ...task, status: done ? 'completed' : 'pending', completedAt: done ? localIso(now) : null, updatedAt: localIso(now) };
  await write('tasks', keyOf(row.id), row);
}

/**
 * What recordOccurrence writes for a habit check-in. One row per (task, day): the unique index on
 * (taskId, dueDate) means today's existing row is reused. The due-date advance is the app's own step.
 */
export async function checkIn(habit, now = new Date()) {
  const prior = habit.todays;
  const row = {
    id: prior?.id ?? uuid(), taskId: habit.task.id, dueDate: dayKey(now), completedAt: localIso(now),
    actualCompletedAt: null, actualDurationMinutes: null, status: 'completed', statusReason: WEB_REASON,
    createdAt: prior?.createdAt ?? localIso(now), completionRate: null, note: null,
  };
  await write('task_occurrences', keyOf(row.id), row);
}

/** Undo is offered only for a check-in made here; one the app recorded has app-side effects to undo. */
export const canUndo = (habit) => habit.todays?.statusReason === WEB_REASON;
export async function undoCheckIn(habit) {
  if (canUndo(habit)) await write('task_occurrences', keyOf(habit.todays.id), null);
}

/** TimeEntryRepositoryJvm.startTimeEntry: stop the active entry, then open a new one. */
export async function startTimer(dimId, taskId = null, now = new Date()) {
  await stopTimer(now);
  const dim = dimension(dimId);
  const row = {
    id: uuid(), lifeIntentionCategory: dim?.label ?? 'Unassigned', dimension_id: dim?.id ?? 'dim_unassigned',
    day_key: dayKey(now), taskId, startedAt: localIso(now), endedAt: null, focusRating: null, focusNote: null,
    focusRatedAt: null, import_source: null, import_id: null, imported_at: null, import_batch_id: null,
    createdAt: localIso(now), updatedAt: localIso(now),
  };
  await write('time_entries', keyOf(row.id), row);
}

/** STOP_ENTRY_SQL: endedAt, focusRating 0.0 (stopActiveTimeEntry's default), focusRatedAt, updatedAt. */
export async function stopTimer(now = new Date()) {
  const a = activeEntry();
  if (!a) return;
  const t = localIso(now);
  await write('time_entries', keyOf(a.id), { ...a, endedAt: t, focusRating: 0.0, focusRatedAt: t, updatedAt: t });
}

/** NoteRepositoryJvm.createNote: the journal note plus its legacy shadow row in `notes`, same id. */
export async function addNote(title, details, dimId, now = new Date()) {
  const dim = dimension(dimId);
  const id = uuid();
  const base = { id, title: title.trim(), details: details?.trim() || null, lifeIntentionCategory: dim?.label ?? 'Unassigned', dimension_id: dim?.id ?? 'dim_unassigned', day_key: dayKey(now) };
  await write('journal_notes', keyOf(id), { ...base, created_at: localIso(now), updated_at: localIso(now) });
  await write('notes', keyOf(id), { ...base, createdAt: localIso(now), updatedAt: localIso(now) });
}
