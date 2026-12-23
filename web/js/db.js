// SPDX-License-Identifier: AGPL-3.0-or-later
// Local replica in IndexedDB + the Cave sync protocol (docs/sync/DESIGN.md). Same rules as SyncEngine.kt:
// push the outbox, pull since the cursor, skip a pulled change when our pending edit is newer.
import { deriveKey, seal, open } from './crypto.js';

const DB_NAME = 'payanam-cave';
let idb;

function req(r) {
  return new Promise((ok, fail) => { r.onsuccess = () => ok(r.result); r.onerror = () => fail(r.error); });
}

async function idbOpen() {
  if (idb) return idb;
  const r = indexedDB.open(DB_NAME, 1);
  r.onupgradeneeded = () => {
    const d = r.result;
    d.createObjectStore('rows');   // key "t|k" -> { t, k, data }
    d.createObjectStore('outbox'); // key "t|k" -> { t, k, op, at }
    d.createObjectStore('meta');   // url, token, key (CryptoKey), device, cursor, lastSyncAt, lastError
  };
  idb = await req(r);
  return idb;
}

const tx = async (store, mode = 'readonly') => (await idbOpen()).transaction(store, mode).objectStore(store);
export const meta = {
  get: async (k) => req((await tx('meta')).get(k)),
  set: async (k, v) => req((await tx('meta', 'readwrite')).put(v, k)),
};

/** In-memory view of every synced row, by table: Map<table, Map<k, data>>. */
export const tables = new Map();
const table = (t) => tables.get(t) ?? tables.set(t, new Map()).get(t);

export async function load() {
  tables.clear();
  const all = await req((await tx('rows')).getAll());
  for (const r of all) table(r.t).set(r.k, r.data);
}

/** A local write: the row, plus an outbox entry the next push sends. */
export async function write(t, k, data) {
  const at = Date.now();
  const d = await idbOpen();
  const w = d.transaction(['rows', 'outbox'], 'readwrite');
  if (data === null) w.objectStore('rows').delete(`${t}|${k}`);
  else w.objectStore('rows').put({ t, k, data }, `${t}|${k}`);
  w.objectStore('outbox').put({ t, k, op: data === null ? 'd' : 'u', at }, `${t}|${k}`);
  await new Promise((ok, fail) => { w.oncomplete = ok; w.onerror = () => fail(w.error); });
  if (data === null) table(t).delete(k); else table(t).set(k, data);
  scheduleSync();
}

export const keyOf = (...pk) => JSON.stringify(pk); // same text SQLite's json_array() makes for ids

async function api(path, body) {
  const [url, token] = [await meta.get('url'), await meta.get('token')];
  const r = await fetch(url.replace(/\/$/, '') + path, {
    method: body ? 'POST' : 'GET',
    headers: { Authorization: `Bearer ${token}`, ...(body ? { 'Content-Type': 'application/json' } : {}) },
    body: body ? JSON.stringify(body) : undefined,
  });
  if (!r.ok) throw new Error(r.status === 401 ? 'The server refused the token' : `Server said ${r.status}`);
  return r.json();
}

export async function connect(url, token, passphrase) {
  url = url.trim().replace(/\/$/, '');
  await meta.set('url', url);
  await meta.set('token', token.trim());
  const hello = await api('/api/hello');
  if (hello.v !== 1) throw new Error(`Unsupported sync protocol v${hello.v}`);
  await meta.set('key', await deriveKey(passphrase, hello.salt));
  if (!(await meta.get('device'))) await meta.set('device', 'web-' + crypto.randomUUID().slice(0, 8));
  await meta.set('cursor', 0);
  await meta.set('lastError', null);
  return syncOnce();
}

export async function forget() {
  idb?.close(); idb = undefined;
  await req(indexedDB.deleteDatabase(DB_NAME));
  tables.clear();
}

export const isConnected = async () => Boolean(await meta.get('key'));

let running = null;
const listeners = new Set();
export const onChange = (fn) => listeners.add(fn);
const emit = (s) => listeners.forEach((fn) => fn(s));

export function syncOnce() {
  running ??= (async () => {
    emit({ busy: true });
    try {
      const key = await meta.get('key');
      const device = await meta.get('device');
      if (!key) return { pushed: 0, received: 0 };
      // ---- push
      const outbox = await req((await tx('outbox')).getAll());
      for (let i = 0; i < outbox.length; i += 500) {
        const batch = outbox.slice(i, i + 500);
        const changes = await Promise.all(batch.map(async (o) => {
          const data = table(o.t).get(o.k);
          if (o.op === 'u' && data) return { t: o.t, k: o.k, op: 'u', at: o.at, d: await seal(key, o.t, o.k, JSON.stringify(data)) };
          return { t: o.t, k: o.k, op: 'd', at: o.at, d: null };
        }));
        await api('/api/push', { device, changes });
        const ob = await tx('outbox', 'readwrite');
        for (const o of batch) {
          const now = await req(ob.get(`${o.t}|${o.k}`));
          if (now && now.at === o.at) ob.delete(`${o.t}|${o.k}`); // only if not edited meanwhile
        }
      }
      // ---- pull
      let cursor = (await meta.get('cursor')) ?? 0;
      let received = 0;
      for (;;) {
        const page = await api(`/api/pull?since=${cursor}&limit=500`);
        for (const c of page.changes) {
          if (c.dev === device) continue;
          const pending = await req((await tx('outbox')).get(`${c.t}|${c.k}`));
          if (pending && pending.at >= c.at) continue; // our newer edit wins at the server
          const data = c.op === 'u' ? JSON.parse(await open(key, c.t, c.k, c.d)) : null;
          const w = (await idbOpen()).transaction(['rows', 'outbox'], 'readwrite');
          if (data) w.objectStore('rows').put({ t: c.t, k: c.k, data }, `${c.t}|${c.k}`);
          else w.objectStore('rows').delete(`${c.t}|${c.k}`);
          if (pending) w.objectStore('outbox').delete(`${c.t}|${c.k}`);
          await new Promise((ok, fail) => { w.oncomplete = ok; w.onerror = () => fail(w.error); });
          if (data) table(c.t).set(c.k, data); else table(c.t).delete(c.k);
          received++;
        }
        if (page.changes.length) { cursor = page.changes.at(-1).seq; await meta.set('cursor', cursor); }
        if (!page.more) break;
      }
      await meta.set('lastSyncAt', Date.now());
      await meta.set('lastError', null);
      return { pushed: outbox.length, received };
    } catch (e) {
      // A wrong passphrase shows up here as an OperationError from AES-GCM.
      const msg = e.name === 'OperationError' ? 'Could not decrypt: the sync passphrase differs from your other devices' : e.message;
      await meta.set('lastError', msg);
      throw new Error(msg);
    } finally {
      running = null;
      emit({ busy: false });
    }
  })();
  return running;
}

let timer;
export function scheduleSync(ms = 1500) {
  clearTimeout(timer);
  timer = setTimeout(() => { if (navigator.onLine) syncOnce().catch(() => {}); }, ms);
}

export const pendingCount = async () => req((await tx('outbox')).count());
