import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import WebSocket from 'ws';
import { createServer } from '../src/index.js';
import { loadConfig } from '../src/config.js';
import { endorsementMessage, totpAt } from '../src/crypto.js';

function makeKeypair() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync('ed25519');
  return {
    pub: publicKey.export({ format: 'jwk' }).x,
    sign: (msg) => crypto.sign(null, Buffer.from(msg, 'utf8'), privateKey).toString('base64url'),
  };
}

async function startTestServer() {
  const cfg = loadConfig({
    NODE_ENV: 'test',
    DB_PATH: ':memory:',
    JWT_SECRET: 'test-secret-key-at-least-32-characters-long',
    DATA_KEY: 'test-data-key-at-least-32-characters-long',
    RECOVERY_DELAY_HOURS: '0',
  });
  const srv = createServer(cfg);
  const addr = await srv.listen(0, '127.0.0.1');
  const base = `http://127.0.0.1:${addr.port}`;
  const wsBase = `ws://127.0.0.1:${addr.port}/ws`;
  const req = async (method, path, body, auth) => {
    const res = await fetch(`${base}/api${path}`, {
      method,
      headers: {
        'content-type': 'application/json',
        ...(auth ? { authorization: auth } : {}),
      },
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
    const json = await res.json().catch(() => ({}));
    return { status: res.status, json };
  };
  return { srv, base, wsBase, req };
}

test('Hardened M-1: password change immediately invalidates prior access JWTs and optionally revokes other devices', async () => {
  const { srv, req } = await startTestServer();
  try {
    const s = await req('POST', '/auth/signup', { email: 'alice@example.com', password: 'Strong!Password99', name: 'Alice' });
    assert.equal(s.status, 201);
    const oldToken = s.json.accessToken;

    const kp1 = makeKeypair();
    const kp2 = makeKeypair();
    const d1 = await req('POST', '/devices', { name: 'Laptop', platform: 'windows', caps: { host: true, input: 'desktop' }, publicKey: kp1.pub }, `Bearer ${oldToken}`);
    const d2 = await req('POST', '/devices', { name: 'Phone', platform: 'web', caps: {}, publicKey: kp2.pub }, `Bearer ${oldToken}`);
    assert.equal(d1.status, 201);
    assert.equal(d2.status, 201);

    // Change password and revoke other devices
    const ch = await req(
      'PATCH',
      '/me',
      {
        currentPassword: 'Strong!Password99',
        newPassword: 'BrandNew!Password88',
        revokeOtherDevices: true,
        keepDeviceId: d1.json.device.id,
      },
      `Bearer ${oldToken}`,
    );
    assert.equal(ch.status, 200);
    assert.ok(ch.json.accessToken);

    // Old access JWT must be rejected immediately (401)
    const oldMe = await req('GET', '/me', undefined, `Bearer ${oldToken}`);
    assert.equal(oldMe.status, 401);

    // New access JWT works
    const newMe = await req('GET', '/me', undefined, `Bearer ${ch.json.accessToken}`);
    assert.equal(newMe.status, 200);

    // Revoked device d2 token is rejected, kept device d1 still works
    const d2Check = await req('GET', '/devices', undefined, `Device ${d2.json.deviceToken}`);
    const d1Check = await req('GET', '/devices', undefined, `Device ${d1.json.deviceToken}`);
    assert.equal(d2Check.status, 401);
    assert.equal(d1Check.status, 200);
  } finally {
    await srv.close();
  }
});

test('Hardened C-2 (server-side): PATCH /devices/:id access toggles reject bare user JWT without password confirmation', async () => {
  const { srv, req } = await startTestServer();
  try {
    const s = await req('POST', '/auth/signup', { email: 'bob@example.com', password: 'Strong!Password99', name: 'Bob' });
    const jwt = `Bearer ${s.json.accessToken}`;
    const kp1 = makeKeypair();
    const d1 = await req('POST', '/devices', { name: 'PC', platform: 'windows', caps: { host: true, input: 'desktop' }, publicKey: kp1.pub }, jwt);
    assert.equal(d1.json.device.requireApproval, true);

    // Bare user JWT cannot flip requireApproval=false without password
    const bad = await req('PATCH', `/devices/${d1.json.device.id}`, { requireApproval: false }, jwt);
    assert.equal(bad.status, 401);

    // With password confirmation, it succeeds
    const good = await req('PATCH', `/devices/${d1.json.device.id}`, { requireApproval: false, password: 'Strong!Password99' }, jwt);
    assert.equal(good.status, 200);
    assert.equal(good.json.device.requireApproval, false);
  } finally {
    await srv.close();
  }
});

test('Hardened L-1: WebSocket rejects ?token= query param and authenticates via auth frame; end-to-end device approval & signaling relay', async () => {
  const { srv, wsBase, req } = await startTestServer();
  try {
    const s = await req('POST', '/auth/signup', { email: 'carol@example.com', password: 'Strong!Password99', name: 'Carol' });
    const jwt = `Bearer ${s.json.accessToken}`;
    const kpHost = makeKeypair();
    const kpCtrl = makeKeypair();

    const host = await req('POST', '/devices', { name: 'HostPC', platform: 'windows', caps: { host: true, input: 'desktop' }, publicKey: kpHost.pub }, jwt);
    const ctrl = await req('POST', '/devices', { name: 'PhoneWeb', platform: 'web', caps: {}, publicKey: kpCtrl.pub }, jwt);
    assert.equal(host.json.device.trusted, true);
    assert.equal(ctrl.json.device.trusted, false);

    // Reject query-string token
    const closeCode = await new Promise((resolve) => {
      const ws = new WebSocket(`${wsBase}?token=${host.json.deviceToken}`);
      ws.on('close', (code) => resolve(code));
    });
    assert.equal(closeCode, 4001);

    // Approve controller using host's Ed25519 signature
    const sig = kpHost.sign(endorsementMessage(ctrl.json.device.id, kpCtrl.pub));
    const appRes = await req('POST', `/devices/${ctrl.json.device.id}/approve`, { signature: sig }, `Device ${host.json.deviceToken}`);
    assert.equal(appRes.status, 200);
    assert.equal(appRes.json.device.trusted, true);

    // Connect both over WS using first-frame auth
    const connectWs = (token) =>
      new Promise((resolve, reject) => {
        const ws = new WebSocket(wsBase);
        ws.on('open', () => ws.send(JSON.stringify({ type: 'auth', token })));
        ws.once('message', (d) => {
          const msg = JSON.parse(d.toString());
          if (msg.type === 'hello') resolve({ ws, hello: msg });
          else reject(new Error(msg.message || 'auth failed'));
        });
      });

    const hConn = await connectWs(host.json.deviceToken);
    const cConn = await connectWs(ctrl.json.deviceToken);

    const incomingP = new Promise((r) => hConn.ws.on('message', (d) => { const m = JSON.parse(d.toString()); if (m.type === 'session.incoming') r(m); }));
    const acceptedP = new Promise((r) => cConn.ws.on('message', (d) => { const m = JSON.parse(d.toString()); if (m.type === 'session.accepted') r(m); }));

    cConn.ws.send(JSON.stringify({ type: 'session.request', to: host.json.device.id, mode: 'control', ref: 'r1' }));
    const inc = await incomingP;
    assert.equal(inc.from.id, ctrl.json.device.id);

    hConn.ws.send(JSON.stringify({ type: 'session.accept', sessionId: inc.sessionId }));
    const acc = await acceptedP;
    assert.equal(acc.sessionId, inc.sessionId);

    hConn.ws.close();
    cConn.ws.close();
  } finally {
    await srv.close();
  }
});

test('2FA TOTP setup, replay blocking, and recovery code verification', async () => {
  const { srv, req } = await startTestServer();
  try {
    const s = await req('POST', '/auth/signup', { email: 'dave@example.com', password: 'Strong!Password99', name: 'Dave' });
    const jwt = `Bearer ${s.json.accessToken}`;
    const setup = await req('POST', '/me/2fa/setup', { password: 'Strong!Password99' }, jwt);
    assert.equal(setup.status, 200);

    const step = Math.floor(Date.now() / 30000);
    const code = totpAt(setup.json.secret, step);
    const en = await req('POST', '/me/2fa/enable', { code }, jwt);
    assert.equal(en.status, 200);
    assert.equal(en.json.recoveryCodes.length, 10);

    // Replaying the same TOTP step must fail
    const replay = await req('POST', '/auth/login', { email: 'dave@example.com', password: 'Strong!Password99', totp: code });
    assert.equal(replay.status, 401);

    // Next step or recovery code succeeds
    const recLogin = await req('POST', '/auth/login', {
      email: 'dave@example.com',
      password: 'Strong!Password99',
      totp: en.json.recoveryCodes[0],
    });
    assert.equal(recLogin.status, 200);
  } finally {
    await srv.close();
  }
});
