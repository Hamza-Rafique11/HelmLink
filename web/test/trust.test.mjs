import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { createTrust } from '../js/trust.js';
import { endorsementMessage } from '../js/identity.js';

function memStorage() {
  const m = new Map();
  return {
    getItem: (k) => (m.has(k) ? m.get(k) : null),
    setItem: (k, v) => m.set(k, String(v)),
    removeItem: (k) => m.delete(k),
  };
}

function makeKeypair() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync('ed25519');
  const pub = publicKey.export({ format: 'jwk' }).x;
  const sign = (msg) => crypto.sign(null, Buffer.from(msg, 'utf8'), privateKey).toString('base64url');
  return { pub, sign };
}

test('Hardened C-1: blocks malicious server root injection even when server tampers with our endorsedBy', async () => {
  const devA = makeKeypair();
  const attackerX = makeKeypair();
  const trust = createTrust({ storage: memStorage() });

  // Device A registered as the account's first device -> rootId locked locally to 'A'
  trust.pinSelf('A', devA.pub, { isRoot: true });

  // Malicious server fabricates attacker X (endorsedBy: null) AND lies about A.endorsedBy = 'X'
  const evilRoster = {
    devices: [
      { id: 'A', name: 'Laptop', publicKey: devA.pub, trusted: true, endorsedBy: 'X', endorsement: null },
      { id: 'X', name: 'Evil', publicKey: attackerX.pub, trusted: true, endorsedBy: null, endorsement: null },
    ],
    revokedKeys: [],
  };

  await assert.rejects(() => trust.keyFor('X', evilRoster), (err) => err.code === 'no_endorsement');
  assert.equal(trust.isPinned('X'), false);
});

test('Hardened C-1: blocks malicious server root injection when server omits pinned root from roster', async () => {
  const devA = makeKeypair();
  const attackerX = makeKeypair();
  const trust = createTrust({ storage: memStorage() });
  trust.pinSelf('A', devA.pub, { isRoot: true });

  const evilRoster = {
    devices: [
      { id: 'X', name: 'Evil', publicKey: attackerX.pub, trusted: true, endorsedBy: null, endorsement: null },
    ],
    revokedKeys: [],
  };

  await assert.rejects(() => trust.keyFor('X', evilRoster), (err) => err.code === 'no_endorsement');
});

test('Hardened C-1: secondary device rejects unrelated unendorsed device X, accepts its true endorser A, then locks rootId=A', async () => {
  const devA = makeKeypair();
  const devB = makeKeypair();
  const attackerX = makeKeypair();
  const sigAB = devA.sign(endorsementMessage('B', devB.pub));

  const trustOnB = createTrust({ storage: memStorage() });
  // Device B is registered second -> pins itself, rootId starts null
  trustOnB.pinSelf('B', devB.pub, { isRoot: false });

  // Case 1: Malicious server injects unrelated unendorsed X without valid endorsement to B
  const rosterOnlyEvil = {
    devices: [
      { id: 'B', name: 'Phone', publicKey: devB.pub, trusted: true, endorsedBy: 'A', endorsement: sigAB },
      { id: 'X', name: 'Evil', publicKey: attackerX.pub, trusted: true, endorsedBy: null, endorsement: null },
    ],
    revokedKeys: [],
  };
  await assert.rejects(() => trustOnB.keyFor('X', rosterOnlyEvil), (err) => err.code === 'no_endorsement');

  // Case 2: Legitimate roster with real root A (which cryptographically signed B)
  const realRoster = {
    devices: [
      { id: 'A', name: 'Laptop', publicKey: devA.pub, trusted: true, endorsedBy: null, endorsement: null },
      { id: 'B', name: 'Phone', publicKey: devB.pub, trusted: true, endorsedBy: 'A', endorsement: sigAB },
      { id: 'X', name: 'Evil', publicKey: attackerX.pub, trusted: true, endorsedBy: null, endorsement: null },
    ],
    revokedKeys: [],
  };
  const keyA = await trustOnB.keyFor('A', realRoster);
  assert.equal(keyA, devA.pub);
  assert.equal(trustOnB.getState().rootId, 'A');

  // After rootId is locked to A, X is still rejected
  await assert.rejects(() => trustOnB.keyFor('X', realRoster), (err) => err.code === 'no_endorsement');
});

test('Multi-hop endorsement chain with tombstoned intermediate device verifies cleanly, and rejects forged signatures & key swaps', async () => {
  const devA = makeKeypair();
  const devB = makeKeypair();
  const devC = makeKeypair();
  const devFake = makeKeypair();

  const sigAB = devA.sign(endorsementMessage('B', devB.pub));
  const sigBC = devB.sign(endorsementMessage('C', devC.pub));
  const badSig = devFake.sign(endorsementMessage('D', devFake.pub));

  const trust = createTrust({ storage: memStorage() });
  trust.pinSelf('A', devA.pub, { isRoot: true });

  const roster = {
    devices: [
      { id: 'A', name: 'Root', publicKey: devA.pub, trusted: true, endorsedBy: null, endorsement: null },
      { id: 'C', name: 'Tablet', publicKey: devC.pub, trusted: true, endorsedBy: 'B', endorsement: sigBC },
      { id: 'D', name: 'Forged', publicKey: devFake.pub, trusted: true, endorsedBy: 'A', endorsement: badSig },
    ],
    revokedKeys: [
      { id: 'B', name: 'Old Phone', publicKey: devB.pub, trusted: true, endorsedBy: 'A', endorsement: sigAB, revoked: true },
    ],
  };

  // Valid chain A -> (revoked B) -> C succeeds
  assert.equal(await trust.keyFor('C', roster), devC.pub);

  // Forged endorsement fails
  await assert.rejects(() => trust.keyFor('D', roster), (err) => err.code === 'bad_endorsement');

  // Key swap on pinned C fails
  const swappedRoster = {
    ...roster,
    devices: roster.devices.map((d) => (d.id === 'C' ? { ...d, publicKey: devFake.pub } : d)),
  };
  await assert.rejects(() => trust.keyFor('C', swappedRoster), (err) => err.code === 'key_changed');
});
