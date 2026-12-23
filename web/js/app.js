// SPDX-License-Identifier: AGPL-3.0-or-later
// Payanam web companion: Today, Time, Notes, Settings over the Cave-synced rows.
// All text goes in through textContent (h() below), never innerHTML: synced data is never markup.
import * as db from './db.js';
import * as m from './model.js';

const $main = document.getElementById('main');
const $navSync = document.getElementById('nav-sync');

function h(tag, attrs = {}, ...kids) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs ?? {})) {
    if (v == null || v === false) continue;
    if (k.startsWith('on')) el.addEventListener(k.slice(2), v);
    else if (k === 'class') el.className = v;
    else if (k === 'style') Object.assign(el.style, v);
    else el.setAttribute(k, v === true ? '' : v);
  }
  for (const c of kids.flat(Infinity)) if (c != null && c !== false) el.append(c instanceof Node ? c : String(c));
  return el;
}
const svg = (tag, attrs = {}) => {
  const el = document.createElementNS('http://www.w3.org/2000/svg', tag);
  for (const [k, v] of Object.entries(attrs)) el.setAttribute(k, v);
  return el;
};

const fmtMin = (min) => {
  const t = Math.round(min);
  const hh = Math.floor(t / 60); const mm = t % 60;
  return hh ? `${hh} h ${String(mm).padStart(2, '0')} m` : `${mm} m`;
};
const plural = (n, one, many = one + 's') => `${n} ${n === 1 ? one : many}`;
const dimMark = (dim) => h('span', { class: 'mark', style: { background: dim?.color ?? 'var(--control)' }, 'aria-hidden': 'true' });
const dimDot = (dim) => h('span', { class: 'dot', style: { background: dim?.color ?? 'var(--control)' }, 'aria-hidden': 'true' });
const timeOf = (d) => d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });

/** Runs a write and re-renders; a failure is shown where the user acted, never swallowed. */
async function act(fn, errEl) {
  try { await fn(); render(); } catch (e) { if (errEl) { errEl.textContent = e.message; errEl.hidden = false; } else alert(e.message); }
}

// ---------------------------------------------------------------- connect (first run and Settings)
function connectForm({ compact = false } = {}) {
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  const url = h('input', { type: 'url', id: 'c-url', value: location.origin, autocomplete: 'url', required: true });
  const token = h('input', { type: 'password', id: 'c-token', autocomplete: 'off', required: true, 'aria-describedby': 'c-token-help' });
  const pass = h('input', { type: 'password', id: 'c-pass', autocomplete: 'off', required: true, minlength: 8, 'aria-describedby': 'c-pass-help' });
  const btn = h('button', { class: 'btn primary', type: 'submit' }, 'Connect');
  return h('form', {
    onsubmit: async (e) => {
      e.preventDefault();
      btn.disabled = true; btn.textContent = 'Connecting… (deriving the key)'; err.hidden = true;
      try { await db.connect(url.value, token.value, pass.value); await db.load(); location.hash = '#today'; render(); }
      catch (x) { err.textContent = x.message; err.hidden = false; }
      finally { btn.disabled = false; btn.textContent = 'Connect'; }
    },
  },
  h('div', { class: 'field' }, h('label', { for: 'c-url' }, 'Server URL'), url),
  h('div', { class: 'field' }, h('label', { for: 'c-token' }, 'Server token'), token,
    h('span', { class: 'help', id: 'c-token-help' }, 'The PAYANAM_SYNC_TOKEN set on the server.')),
  h('div', { class: 'field' }, h('label', { for: 'c-pass' }, 'Sync passphrase'), pass,
    h('span', { class: 'help', id: 'c-pass-help' }, 'The same passphrase as in the apps (Settings, Cave sync). At least 8 characters. It never leaves this device.')),
  err, btn, compact ? null : null);
}

function firstRun() {
  return h('div', { class: 'col' },
    h('header', { class: 'greeting' }, h('h1', {}, 'Payanam'), h('p', {}, 'Connect this browser to your Cave server to see today.')),
    h('div', { class: 'grid' }, h('section', { class: 'panel s6', 'aria-labelledby': 'fr' },
      h('div', { class: 'panel-head' }, h('h2', { id: 'fr' }, 'Connect')),
      connectForm())));
}

// ---------------------------------------------------------------- Today
function today() {
  const now = new Date();
  const habits = m.habitsToday();
  const tasks = m.tasksToday();
  const [from, to] = m.dayBounds(now);
  const entries = m.entriesBetween(from, to);
  const byDim = m.minutesByDimension(entries);
  const tracked = byDim.reduce((s, x) => s + x.minutes, 0); // one total, used by the tile, the line and the panel
  const habitsDone = habits.filter((x) => x.doneToday).length;
  const habitsLeft = habits.length - habitsDone;
  const openTasks = tasks.filter((x) => x.task.status === 'pending');
  const overdue = openTasks.filter((x) => x.overdue).length;
  const notesToday = m.notes().filter((n) => n.day_key === m.dayKey(now)).length;

  const left = [habitsLeft && plural(habitsLeft, 'habit'), openTasks.length && plural(openTasks.length, 'task')].filter(Boolean);
  const finding = (left.length ? `${left.join(' and ')} left` : 'Everything for today is done') + ` · ${fmtMin(tracked)} tracked`;

  return h('div', { class: 'col' },
    h('header', { class: 'greeting' },
      h('h1', {}, now.toLocaleDateString([], { weekday: 'long', day: 'numeric', month: 'long' })),
      h('p', {}, finding)),
    h('div', { class: 'grid' },
      tile('Habits done', h('span', { class: 'num' }, habitsDone, h('small', {}, ` of ${habits.length}`)), habits.length ? 'Due today' : 'None due today'),
      tile('Tasks left', h('span', { class: 'num' }, openTasks.length), overdue ? `${overdue} overdue` : 'Due today'),
      tile('Tracked today', h('span', { class: 'num' }, fmtMin(tracked)), byDim[0] ? `Most: ${byDim[0].dim?.label ?? 'Unassigned'}` : 'Nothing tracked yet'),
      tile('Notes today', h('span', { class: 'num' }, notesToday), notesToday ? 'Written today' : 'Nothing written yet')),
    h('div', { class: 'grid' }, habitsPanel(habits), timerPanel('s3 side')),
    h('div', { class: 'grid' }, tasksPanel(tasks), dayPanel(entries, byDim, tracked, from, to)));
}

const tile = (label, value, cap) => h('div', { class: 'tile s3' }, h('span', { class: 'label' }, label), h('span', { class: 'value' }, value), h('span', { class: 'cap' }, cap));

function habitsPanel(habits) {
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  return h('section', { class: 'panel s9', 'aria-labelledby': 'hp' },
    h('div', { class: 'panel-head' }, h('h2', { id: 'hp' }, 'Habits'), h('span', { class: 'count num' }, habits.length)),
    err,
    habits.length ? h('ul', { class: 'rows' }, habits.map((x) => h('li', { class: 'row' + (x.doneToday ? ' done' : '') },
      dimMark(x.dim),
      h('span', { class: 'body' }, h('span', { class: 'title' }, x.task.title),
        h('span', { class: 'sub' }, [x.caption, x.dim?.label].filter(Boolean).join(' · '))),
      h('button', {
        class: 'check', 'aria-pressed': String(x.doneToday),
        disabled: x.doneToday && !m.canUndo(x),
        'aria-label': x.doneToday ? (m.canUndo(x) ? `Undo ${x.task.title}` : `${x.task.title} done`) : `Done: ${x.task.title}`,
        title: x.doneToday && !m.canUndo(x) ? 'Checked in on another device' : null,
        onclick: () => act(() => (x.doneToday ? m.undoCheckIn(x) : m.checkIn(x)), err),
      }, h('span', {})))))
      : h('p', { class: 'empty' }, 'No habits due today. Habits you add in the app show up here.'));
}

function tasksPanel(tasks) {
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  const input = h('input', { type: 'text', id: 'nt', placeholder: 'Add a task for today', required: true, maxlength: 200 });
  const dims = dimSelect('nt-dim');
  return h('section', { class: 'panel s6', 'aria-labelledby': 'tp' },
    h('div', { class: 'panel-head' }, h('h2', { id: 'tp' }, 'Tasks'), h('span', { class: 'count num' }, tasks.filter((x) => x.task.status === 'pending').length)),
    h('form', { class: 'inline', style: { marginBottom: '12px' }, onsubmit: (e) => { e.preventDefault(); act(() => m.addTask(input.value, dims.value), err); } },
      h('label', { for: 'nt', class: 'sr' }, 'New task'), input, h('label', { for: 'nt-dim', class: 'sr' }, 'Dimension'), dims,
      h('button', { class: 'btn', type: 'submit' }, 'Add')),
    err,
    tasks.length ? h('ul', { class: 'rows' }, tasks.slice(0, 6).map((x) => {
      const done = x.task.status === 'completed';
      return h('li', { class: 'row' + (done ? ' done' : '') }, dimMark(x.dim),
        h('span', { class: 'body' }, h('span', { class: 'title' }, x.task.title), h('span', { class: 'sub' }, x.dim?.label ?? 'Unassigned')),
        x.overdue ? h('span', { class: 'pill neg' }, 'Overdue') : null,
        h('button', { class: 'check', 'aria-pressed': String(done), 'aria-label': done ? `Mark ${x.task.title} not done` : `Done: ${x.task.title}`,
          onclick: () => act(() => m.setTaskDone(x.task, !done), err) }, h('span', {})));
    })) : h('p', { class: 'empty' }, 'No tasks due today.'),
    tasks.length > 6 ? h('p', { class: 'notice', style: { margin: '10px 0 0' } }, `${tasks.length - 6} more in the app`) : null);
}

function dimSelect(id, selected) {
  return h('select', { id }, m.dimensions().map((d) => h('option', { value: d.id, selected: d.id === selected }, d.label)),
    h('option', { value: 'dim_unassigned', selected: !selected && !m.dimensions().length }, 'Unassigned'));
}

function timerPanel(span) {
  const a = m.activeEntry();
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  if (a) {
    const dim = m.dimension(a.dimension_id);
    const mins = (Date.now() - m.parseLocal(a.startedAt)) / 60000;
    return h('section', { class: `panel timer ${span}`, 'aria-labelledby': 'tm' },
      h('div', { class: 'panel-head' }, h('h2', { id: 'tm' }, 'Tracking')),
      h('p', { class: 'big num' }, fmtMin(mins)),
      h('p', { class: 'what' }, dimDot(dim), dim?.label ?? 'Unassigned', ` · since ${timeOf(m.parseLocal(a.startedAt))}`),
      err,
      h('button', { class: 'btn primary', onclick: () => act(() => m.stopTimer(), err) }, 'Stop'));
  }
  const dims = dimSelect('tm-dim');
  return h('section', { class: `panel timer ${span}`, 'aria-labelledby': 'tm' },
    h('div', { class: 'panel-head' }, h('h2', { id: 'tm' }, 'Timer')),
    h('p', { class: 'what' }, 'Not tracking'),
    h('form', { onsubmit: (e) => { e.preventDefault(); act(() => m.startTimer(dims.value), err); } },
      h('label', { for: 'tm-dim', class: 'sr' }, 'Dimension to track'), dims, err,
      h('button', { class: 'btn primary', type: 'submit' }, 'Start')));
}

/** When time was tracked today: one hue (the accent); which dimension is named in the list beside it. */
function dayPanel(entries, byDim, tracked, from, to) {
  const span = to - from;
  const s = svg('svg', { viewBox: '0 0 1000 44', preserveAspectRatio: 'none', role: 'img',
    'aria-label': entries.length ? `Tracked ${fmtMin(tracked)} today in ${plural(entries.length, 'session')}` : 'Nothing tracked today' });
  s.append(svg('rect', { x: 0, y: 18, width: 1000, height: 8, rx: 4, fill: 'var(--active)' }));
  for (const x of entries) {
    const r = svg('rect', { x: ((x.start - from) / span) * 1000, y: 6, width: Math.max(3, ((x.end - x.start) / span) * 1000), height: 32, rx: 3, fill: 'var(--accent)' });
    const t = svg('title', {}); t.textContent = `${x.dim?.label ?? 'Unassigned'} · ${timeOf(x.start)}–${timeOf(x.end)} · ${fmtMin(x.minutes)}`;
    r.append(t); s.append(r);
  }
  const nowX = ((Date.now() - from) / span) * 1000;
  s.append(svg('rect', { x: nowX - 1, y: 0, width: 2, height: 44, fill: 'var(--text)' }));
  const max = byDim[0]?.minutes || 1;
  return h('section', { class: 'panel s6', 'aria-labelledby': 'dp' },
    h('div', { class: 'panel-head' }, h('h2', { id: 'dp' }, 'Today\u2019s time'), h('span', { class: 'end num', style: { color: 'var(--muted)' } }, fmtMin(tracked)),
      h('a', { href: '#time' }, 'View week')),
    h('div', { class: 'strip' }, s, h('div', { class: 'axis', 'aria-hidden': 'true' }, ['00:00', '06:00', '12:00', '18:00', '24:00'].map((x) => h('span', {}, x)))),
    byDim.length ? h('ul', { class: 'bars' }, byDim.map((x) => h('li', {},
      h('span', { class: 'name' }, dimDot(x.dim), x.dim?.label ?? 'Unassigned'), h('span', { class: 'num' }, fmtMin(x.minutes)),
      h('span', { class: 'track', 'aria-hidden': 'true' }, h('span', { class: 'fill', style: { width: `${(x.minutes / max) * 100}%` } })))))
      : h('p', { class: 'empty' }, 'Start the timer to see today\u2019s time here.'));
}

// ---------------------------------------------------------------- Time
function time() {
  const now = new Date();
  const days = [...Array(7)].map((_, i) => { const d = new Date(now); d.setDate(d.getDate() - i); return d; });
  const perDay = days.map((d) => { const [f, t] = m.dayBounds(d); const list = m.entriesBetween(f, t); return { d, list, total: list.reduce((s, x) => s + x.minutes, 0) }; });
  const weekList = perDay.flatMap((x) => x.list);
  const byDim = m.minutesByDimension(weekList);
  const week = perDay.reduce((s, x) => s + x.total, 0); // equals the sum of byDim: same entries
  const max = byDim[0]?.minutes || 1;
  return h('div', { class: 'col' },
    h('header', { class: 'greeting' }, h('h1', {}, 'Time'), h('p', {}, `${fmtMin(week)} tracked in the last 7 days`)),
    h('div', { class: 'grid' },
      timerPanel('s3 side'),
      h('section', { class: 'panel s9', 'aria-labelledby': 'wd' },
        h('div', { class: 'panel-head' }, h('h2', { id: 'wd' }, 'By dimension'), h('span', { class: 'end num', style: { color: 'var(--muted)' } }, fmtMin(week))),
        byDim.length ? h('ul', { class: 'bars' }, byDim.map((x) => h('li', {},
          h('span', { class: 'name' }, dimDot(x.dim), x.dim?.label ?? 'Unassigned'),
          h('span', { class: 'num' }, `${fmtMin(x.minutes)} · ${Math.round((x.minutes / (week || 1)) * 100)}%`),
          h('span', { class: 'track', 'aria-hidden': 'true' }, h('span', { class: 'fill', style: { width: `${(x.minutes / max) * 100}%` } })))))
          : h('p', { class: 'empty' }, 'Nothing tracked in the last 7 days.'))),
    h('div', { class: 'grid' }, h('section', { class: 'panel s12', 'aria-labelledby': 'dd' },
      h('div', { class: 'panel-head' }, h('h2', { id: 'dd' }, 'Days')),
      h('ul', { class: 'rows' }, perDay.map((x) => h('li', { class: 'row', style: { paddingLeft: '16px' } },
        h('span', { class: 'body' }, h('span', { class: 'title' }, x.d.toLocaleDateString([], { weekday: 'long', day: 'numeric', month: 'short' })),
          h('span', { class: 'sub' }, x.list.length ? plural(x.list.length, 'session') : 'No sessions')),
        h('span', { class: 'num', style: { color: x.total ? 'var(--text)' : 'var(--muted)' } }, fmtMin(x.total))))))));
}

// ---------------------------------------------------------------- Notes
function notes() {
  const all = m.notes();
  const err = h('p', { class: 'error', role: 'alert', hidden: true });
  const title = h('input', { type: 'text', id: 'n-title', required: true, maxlength: 200 });
  const details = h('textarea', { id: 'n-details', maxlength: 20000 });
  const dims = dimSelect('n-dim');
  return h('div', { class: 'col' },
    h('header', { class: 'greeting' }, h('h1', {}, 'Notes'), h('p', {}, all.length ? `${plural(all.length, 'note')}, newest first` : 'Nothing written yet')),
    h('div', { class: 'grid' },
      h('section', { class: 'panel s3 side', 'aria-labelledby': 'nn' },
        h('div', { class: 'panel-head' }, h('h2', { id: 'nn' }, 'New note')),
        h('form', { class: 'composer', onsubmit: (e) => { e.preventDefault(); act(() => m.addNote(title.value, details.value, dims.value), err); } },
          h('div', { class: 'field' }, h('label', { for: 'n-title' }, 'Title'), title),
          h('div', { class: 'field' }, h('label', { for: 'n-details' }, 'Details'), details),
          h('div', { class: 'field' }, h('label', { for: 'n-dim' }, 'Dimension'), dims),
          err, h('button', { class: 'btn primary', type: 'submit' }, 'Save note'))),
      h('section', { class: 'panel s9 notes-list', 'aria-labelledby': 'nl' },
        h('div', { class: 'panel-head' }, h('h2', { id: 'nl' }, 'All notes'), h('span', { class: 'count num' }, all.length)),
        all.length ? h('ul', { class: 'rows' }, all.slice(0, 50).map((n) => { const dim = m.dimension(n.dimension_id); return h('li', { class: 'row' }, dimMark(dim),
          h('span', { class: 'body' }, h('span', { class: 'title' }, n.title),
            h('span', { class: 'sub' }, `${m.parseLocal(n.created_at).toLocaleDateString([], { day: 'numeric', month: 'short' })} · ${dim?.label ?? 'Unassigned'}`),
            n.details ? h('span', { class: 'details' }, n.details) : null)); }))
          : h('p', { class: 'empty' }, 'Notes you write here or in the app show up here.'))));
}

// ---------------------------------------------------------------- Settings
async function settings() {
  const [url, device, last, error, pending, connected] = await Promise.all([
    db.meta.get('url'), db.meta.get('device'), db.meta.get('lastSyncAt'), db.meta.get('lastError'), db.pendingCount(), db.isConnected()]);
  const err = h('p', { class: 'error', role: 'alert', hidden: !error }, error ?? '');
  const syncBtn = h('button', { class: 'btn primary', onclick: async () => {
    syncBtn.disabled = true; syncBtn.textContent = 'Syncing…';
    try { await db.syncOnce(); } catch { /* shown via lastError */ }
    render();
  } }, 'Sync now');
  return h('div', { class: 'col' },
    h('header', { class: 'greeting' }, h('h1', {}, 'Settings'), h('p', {}, connected ? `Synced through ${new URL(url).host}` : 'Not connected')),
    h('section', { class: 'set', 'aria-labelledby': 'st1' },
      h('div', {}, h('h2', { id: 'st1' }, 'Cave sync'),
        h('p', { class: 'desc' }, 'End-to-end encrypted. The server stores only ciphertext; this browser decrypts with your sync passphrase.')),
      h('div', { class: 'panel' }, connected ? [
        h('dl', { class: 'kv' },
          h('dt', {}, 'Server'), h('dd', {}, url),
          h('dt', {}, 'Last sync'), h('dd', {}, last ? new Date(last).toLocaleString() : 'Never'),
          h('dt', {}, 'Waiting to send'), h('dd', { class: 'num' }, plural(pending, 'change')),
          h('dt', {}, 'This device'), h('dd', {}, device)),
        err, syncBtn,
      ] : connectForm())),
    connected ? h('section', { class: 'set', 'aria-labelledby': 'st2' },
      h('div', {}, h('h2', { id: 'st2' }, 'Forget this device'),
        h('p', { class: 'desc' }, 'Deletes the local copy and the key from this browser. Your data stays on your other devices and the server.')),
      h('div', { class: 'panel' },
        pending ? h('p', { class: 'notice' }, `${plural(pending, 'change')} not sent yet will be lost.`) : null,
        h('button', { class: 'btn danger', onclick: async () => {
          if (!confirm(`Forget this browser's copy of Payanam${pending ? ` and lose ${plural(pending, 'unsent change')}` : ''}?`)) return;
          await db.forget(); location.hash = '#today'; render();
        } }, 'Forget this device'))) : null);
}

// ---------------------------------------------------------------- router
const routes = { today, time, notes, settings };
let rendering = false;
async function render() {
  if (rendering) return; rendering = true;
  try {
    const route = (location.hash.slice(1) || 'today').split('?')[0];
    for (const a of document.querySelectorAll('.nav a[data-route]')) a.toggleAttribute('aria-current', a.dataset.route === route) && a.setAttribute('aria-current', 'page');
    const connected = await db.isConnected();
    const view = !connected && route !== 'settings' ? firstRun() : await (routes[route] ?? today)();
    // Keep focus and typing when a background refresh redraws the same screen.
    const focused = document.activeElement?.id;
    const typed = focused && document.activeElement.value;
    $main.replaceChildren(view);
    if (focused) { const el = document.getElementById(focused); if (el) { if (typed != null && 'value' in el) el.value = typed; el.focus(); } }
    const last = await db.meta.get('lastSyncAt');
    $navSync.textContent = connected ? (last ? `Synced ${new Date(last).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}` : 'Not synced yet') : '';
  } finally { rendering = false; }
}

db.onChange((s) => { if (!s.busy) render(); });
window.addEventListener('hashchange', () => { render(); $main.focus(); });
document.addEventListener('visibilitychange', () => { if (!document.hidden) db.scheduleSync(0); });
window.addEventListener('online', () => db.scheduleSync(0));
setInterval(() => { if (!document.hidden) render(); }, 30000); // running timer and the "now" line
setInterval(() => db.scheduleSync(0), 60000);

await db.load();
render();
if (await db.isConnected()) db.scheduleSync(0);
if ('serviceWorker' in navigator) navigator.serviceWorker.register('sw.js').catch(() => {});
