// SPDX-License-Identifier: AGPL-3.0-or-later
// Must match core/sync/.../SyncCrypto.kt byte for byte:
// key = PBKDF2-HMAC-SHA256(passphrase, salt UTF-8, 310000, 256 bit), blob = base64(iv12 || AES-GCM ct+tag), AAD "table|key".
export const ITERATIONS = 310000;
const enc = new TextEncoder();
const dec = new TextDecoder();

export async function deriveKey(passphrase, salt) {
  const base = await crypto.subtle.importKey('raw', enc.encode(passphrase), 'PBKDF2', false, ['deriveKey']);
  // Non-extractable: the key can be stored in IndexedDB and used, but never read back out.
  return crypto.subtle.deriveKey(
    { name: 'PBKDF2', hash: 'SHA-256', salt: enc.encode(salt), iterations: ITERATIONS },
    base, { name: 'AES-GCM', length: 256 }, false, ['encrypt', 'decrypt']);
}

const unb64 = (s) => Uint8Array.from(atob(s), (c) => c.charCodeAt(0));

export async function seal(key, table, k, plaintext) {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const ct = new Uint8Array(await crypto.subtle.encrypt(
    { name: 'AES-GCM', iv, additionalData: enc.encode(`${table}|${k}`) }, key, enc.encode(plaintext)));
  const out = new Uint8Array(12 + ct.length);
  out.set(iv); out.set(ct, 12);
  // Chunked so a large row cannot overflow the argument limit of String.fromCharCode.
  let s = '';
  for (let i = 0; i < out.length; i += 0x8000) s += String.fromCharCode(...out.subarray(i, i + 0x8000));
  return btoa(s);
}

/** Rejects on a wrong key or a tampered blob. */
export async function open(key, table, k, blob) {
  const raw = unb64(blob);
  if (raw.length <= 28) throw new Error('blob too short');
  const pt = await crypto.subtle.decrypt(
    { name: 'AES-GCM', iv: raw.subarray(0, 12), additionalData: enc.encode(`${table}|${k}`) }, key, raw.subarray(12));
  return dec.decode(pt);
}
