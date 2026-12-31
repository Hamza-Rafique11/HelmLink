// Ed25519 device identity backed by non-extractable WebCrypto keys in IndexedDB
// (or native OS secure storage when running inside the HelmLink desktop app).

import { b64u, fromB64u, utf8, sha256 } from './util.js';

const DB = 'helmlink-identity';
const STORE = 'keys';
const SIGNABLE = /^helmlink\/(endorse|dtls)\/v1\|/;

function openIdb() {
  return new Promise((resolve, reject) => {
    const req = indexedDB.open(DB, 1);
    req.onupgradeneeded = () => req.result.createObjectStore(STORE);
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
}

async function idbOp(mode, fn) {
  const db = await openIdb();
  return new Promise((resolve, reject) => {
    const tx = db.transaction(STORE, mode);
    const req = fn(tx.objectStore(STORE));
    tx.oncomplete = () => {
      db.close();
      resolve(req?.result);
    };
    tx.onerror = () => {
      db.close();
      reject(tx.error);
    };
  });
}

let cached;

export async function getIdentity() {
  if (globalThis.helmlinkNative?.identity) return globalThis.helmlinkNative.identity;
  if (cached) return cached;
  if (!crypto?.subtle) {
    throw new Error('This browser requires HTTPS (or localhost) to create a device key.');
  }
  let kp = await idbOp('readonly', (s) => s.get('device'));
  if (!kp) {
    try {
      kp = await crypto.subtle.generateKey({ name: 'Ed25519' }, false, ['sign', 'verify']);
    } catch {
      throw new Error('This browser does not support WebCrypto Ed25519. Use Chrome, Edge, Firefox, or Safari 17+.');
    }
    await idbOp('readwrite', (s) => s.put(kp, 'device'));
  }
  const raw = new Uint8Array(await crypto.subtle.exportKey('raw', kp.publicKey));
  cached = {
    publicKey: b64u(raw),
    sign: async (message) => {
      if (!SIGNABLE.test(String(message))) throw new Error('Refusing to sign an unrecognized message format');
      return b64u(new Uint8Array(await crypto.subtle.sign({ name: 'Ed25519' }, kp.privateKey, utf8(message))));
    },
  };
  return cached;
}

export async function resetIdentity() {
  cached = null;
  if (globalThis.helmlinkNative?.resetIdentity) return globalThis.helmlinkNative.resetIdentity();
  await idbOp('readwrite', (s) => s.delete('device'));
}

export async function verifySignature(publicKeyB64u, message, signatureB64u) {
  if (globalThis.helmlinkNative?.identity?.verify) {
    return await globalThis.helmlinkNative.identity.verify(publicKeyB64u, message, signatureB64u);
  }
  try {
    const key = await crypto.subtle.importKey('raw', fromB64u(publicKeyB64u), { name: 'Ed25519' }, false, ['verify']);
    return await crypto.subtle.verify({ name: 'Ed25519' }, key, fromB64u(signatureB64u), utf8(message));
  } catch (err) {
    console.warn('[helmlink] verifySignature error:', err?.name, err?.message);
    return false;
  }
}

export async function pairCode(publicKeyB64u) {
  const h = await sha256(fromB64u(publicKeyB64u));
  const n = ((h[0] << 24) >>> 0) + (h[1] << 16) + (h[2] << 8) + h[3];
  const s = String(n % 1e8).padStart(8, '0');
  return `${s.slice(0, 4)} ${s.slice(4)}`;
}

export const endorsementMessage = (deviceId, publicKey) => `helmlink/endorse/v1|${deviceId}|${publicKey}`;

export function sdpFingerprints(sdp) {
  const out = new Set();
  for (const line of String(sdp).split(/\r?\n/)) {
    const m = /^a=fingerprint:(\S+)\s+(\S+)/.exec(line.trim());
    if (m) out.add(`${m[1].toLowerCase()} ${m[2].toUpperCase()}`);
  }
  return [...out].sort().join(',');
}

export const handshakeMessage = (sessionId, role, sdp) =>
  `helmlink/dtls/v1|${sessionId}|${role}|${sdpFingerprints(sdp)}`;

export async function linkCode(offerSdp, answerSdp) {
  const h = await sha256(utf8(`${sdpFingerprints(offerSdp)}|${sdpFingerprints(answerSdp)}`));
  const n = ((h[0] << 24) >>> 0) + (h[1] << 16) + (h[2] << 8) + h[3];
  const s = String(n % 1e6).padStart(6, '0');
  return `${s.slice(0, 3)} ${s.slice(3)}`;
}
