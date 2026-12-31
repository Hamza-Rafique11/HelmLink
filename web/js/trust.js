// Hardened Ed25519 Chain-of-Trust verifier (Fixes Audit Findings C-1 & H-1).
//
// Security invariants:
// 1. State stores { rootId: string|null, pins: { [deviceId]: publicKey } }.
// 2. Once ANY rootId is locked locally (e.g. first device registration, or after
//    bootstrapping our own endorsement ancestry), NO OTHER unendorsed device
//    (endorsedBy == null) is EVER accepted — regardless of what the server
//    claims about other devices' endorsedBy fields or which devices it omits.
// 3. Even when rootId is not yet set (a newly added 2nd device whose only local
//    pin is itself), an unendorsed device R is ONLY accepted if R is a verified
//    cryptographic ancestor that endorsed an already-pinned device (bootstrapped
//    strictly via valid Ed25519 signatures pointing to our pinned key).
// 4. Local pins are NEVER wiped automatically by server disconnect/revoke codes.

import { verifySignature, endorsementMessage } from './identity.js';

const PIN_KEY = 'hl.pins';

export class TrustError extends Error {
  constructor(message, code) {
    super(message);
    this.code = code;
  }
}

function defaultStorage() {
  return globalThis.helmlinkNative?.pinStore || globalThis.localStorage;
}

export function createTrust({ storage = defaultStorage() } = {}) {
  const load = () => {
    try {
      const raw = JSON.parse(storage.getItem(PIN_KEY) || 'null');
      if (raw && typeof raw === 'object' && raw.pins && typeof raw.pins === 'object') {
        return { rootId: typeof raw.rootId === 'string' ? raw.rootId : null, pins: { ...raw.pins } };
      }
      return { rootId: null, pins: {} };
    } catch {
      return { rootId: null, pins: {} };
    }
  };

  const save = (state) => storage.setItem(PIN_KEY, JSON.stringify(state));

  // If this device was added as a secondary device (pins has our own key, rootId is still null),
  // walk upward from our already-pinned device(s) following valid Ed25519 endorsements to discover
  // and lock the legitimate account root once.
  async function bootstrapRootFromPinned(all, state) {
    if (state.rootId) return;
    const pinnedIds = Object.keys(state.pins);
    if (pinnedIds.length === 0) return;

    for (const startId of pinnedIds) {
      const startDev = all.find((d) => d.id === startId);
      if (!startDev || startDev.publicKey !== state.pins[startId]) continue;
      if (!startDev.endorsedBy) {
        // Our own pinned device is unendorsed -> lock it as root.
        state.rootId = startDev.id;
        return;
      }

      // Walk upward verifying each endorsement signature strictly.
      const chain = [];
      const seen = new Set([startDev.id]);
      let cur = startDev;
      let valid = true;
      while (cur.endorsedBy) {
        if (seen.has(cur.endorsedBy)) {
          valid = false;
          break;
        }
        seen.add(cur.endorsedBy);
        const parent = all.find((d) => d.id === cur.endorsedBy);
        if (!parent || !parent.trusted) {
          valid = false;
          break;
        }
        if (state.pins[parent.id] && state.pins[parent.id] !== parent.publicKey) {
          valid = false;
          break;
        }
        const ok = await verifySignature(parent.publicKey, endorsementMessage(cur.id, cur.publicKey), cur.endorsement);
        if (!ok) {
          valid = false;
          break;
        }
        chain.push(parent);
        cur = parent;
      }

      if (valid && chain.length > 0 && !cur.endorsedBy) {
        for (const ancestor of chain) {
          state.pins[ancestor.id] = ancestor.publicKey;
        }
        state.rootId = cur.id;
        return;
      }
    }
  }

  async function verifyChain(deviceId, all, state, seen) {
    const dev = all.find((d) => d.id === deviceId);
    if (!dev) throw new TrustError('Device is not on this account', 'unknown');

    if (state.pins[deviceId]) {
      if (state.pins[deviceId] !== dev.publicKey) {
        throw new TrustError(
          `The security key for "${dev.name}" has changed. Remove and re-approve it if you reinstalled HelmLink.`,
          'key_changed',
        );
      }
      return dev.publicKey;
    }

    if (!dev.trusted) throw new TrustError(`"${dev.name}" is awaiting approval`, 'untrusted');
    if (seen.has(deviceId)) throw new TrustError('Approval chain contains a loop', 'loop');
    seen.add(deviceId);

    if (dev.endorsedBy) {
      const approverKey = await verifyChain(dev.endorsedBy, all, state, seen);
      const ok = await verifySignature(approverKey, endorsementMessage(dev.id, dev.publicKey), dev.endorsement);
      if (!ok) throw new TrustError(`The approval signature for "${dev.name}" is invalid`, 'bad_endorsement');
    } else {
      // Unendorsed device (endorsedBy == null).
      // Security fix (C-1): NEVER trust server-reported endorsedBy fields on other devices to decide
      // whether a root exists. Only allow an unendorsed device if:
      //   (a) local pin store is completely empty (initial TOFU), OR
      //   (b) deviceId matches our already-locked local rootId.
      const hasAnyPin = Object.keys(state.pins).length > 0;
      if (state.rootId && state.rootId !== deviceId) {
        throw new TrustError(`"${dev.name}" has no valid approval from a trusted device`, 'no_endorsement');
      }
      if (!state.rootId && hasAnyPin) {
        throw new TrustError(`"${dev.name}" has no valid approval from a trusted device`, 'no_endorsement');
      }
      state.rootId = deviceId;
    }

    state.pins[deviceId] = dev.publicKey;
    return dev.publicKey;
  }

  return {
    async keyFor(deviceId, roster) {
      const active = (roster?.devices || []).find((d) => d.id === deviceId);
      if (!active) throw new TrustError('That device has been removed', 'unknown');
      const state = load();
      const all = [...roster.devices, ...(roster.revokedKeys || [])];
      await bootstrapRootFromPinned(all, state);
      const key = await verifyChain(deviceId, all, state, new Set());
      save(state);
      return key;
    },

    pinSelf(deviceId, publicKey, { isRoot = false } = {}) {
      const state = load();
      state.pins[deviceId] = publicKey;
      if (isRoot && !state.rootId) state.rootId = deviceId;
      save(state);
    },

    pin(deviceId, publicKey) {
      const state = load();
      state.pins[deviceId] = publicKey;
      save(state);
    },

    getState: () => load(),
    isPinned: (deviceId) => !!load().pins[deviceId],

    async check(roster) {
      const bad = [];
      for (const d of roster.devices || []) {
        if (!d.trusted) continue;
        try {
          await this.keyFor(d.id, roster);
        } catch (e) {
          bad.push({ id: d.id, error: e });
        }
      }
      return bad;
    },

    clear() {
      storage.removeItem(PIN_KEY);
    },
  };
}
