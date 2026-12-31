// HelmLink main UI: device roster, hardened Ed25519 approvals, local host policy,
// security settings (2FA, password rotation, trust pins), and session viewer.

import { $, h, svgIcon, toast, dialog, timeAgo, platformName } from './util.js';
import {
  loadState,
  isSignedIn,
  currentUser,
  currentDevice,
  saveDevice,
  logout,
  api,
  updateMe,
  setUser,
  ApiError,
  API_BASE,
} from './api.js';
import { getIdentity, resetIdentity, pairCode, endorsementMessage } from './identity.js';
import { createTrust } from './trust.js';
import { createSignal } from './signal.js';
import { openViewer } from './viewer.js';

const native = globalThis.helmlinkNative;
const root = $('#root');

const app = {
  identity: null,
  trust: createTrust(),
  signal: null,
  roster: { devices: [], revokedKeys: [] },
  me: null,
  localPolicy: null,
  viewer: null,
  pendingToasts: new Map(),
};

async function boot() {
  await loadState();
  if (!isSignedIn()) return location.replace('index.html');
  try {
    app.identity = await getIdentity();
  } catch (e) {
    root.replaceChildren(h('main.page', h('div.card', h('h1', 'Browser lacks Ed25519 support'), h('p', e.message))));
    return;
  }
  if (native?.localPolicy) app.localPolicy = await native.localPolicy.get();
  await ensureDevice();
  connectSignal();
  window.addEventListener('hashchange', route);
  route();
}

function guessName() {
  if (native?.defaultName) return native.defaultName;
  const ua = navigator.userAgent;
  const browser = /Edg\//.test(ua) ? 'Edge' : /Firefox\//.test(ua) ? 'Firefox' : /Chrome\//.test(ua) ? 'Chrome' : /Safari\//.test(ua) ? 'Safari' : 'Browser';
  const os = /Windows/.test(ua) ? 'Windows' : /Android/.test(ua) ? 'Android' : /iPhone|iPad/.test(ua) ? 'iOS' : /Mac OS X/.test(ua) ? 'macOS' : /Linux/.test(ua) ? 'Linux' : 'Device';
  return `${browser} on ${os}`;
}

async function ensureDevice() {
  const stored = currentDevice();
  if (stored?.deviceToken && stored.device?.publicKey === app.identity.publicKey) return;
  const r = await api.post('/devices', {
    name: guessName(),
    platform: native?.platform || 'web',
    caps: native?.caps || { host: false, control: true, input: 'none' },
    publicKey: app.identity.publicKey,
    requireApproval: app.localPolicy?.requireApproval ?? true,
  });
  await saveDevice({ device: r.device, deviceToken: r.deviceToken });
  // Hardened C-1: lock local rootId immediately when registered as the account's first device.
  app.trust.pinSelf(r.device.id, app.identity.publicKey, { isRoot: !!r.device.trusted && !r.device.endorsedBy });
}

function connectSignal() {
  const sig = createSignal(currentDevice().deviceToken);
  app.signal = sig;
  sig.on('hello', (m) => {
    app.me = m.device;
    app.roster = { devices: m.devices, revokedKeys: m.revokedKeys || [] };
    native?.onRoster?.(app.roster);
    render();
  });
  sig.on('presence', (m) => {
    const d = app.roster.devices.find((x) => x.id === m.deviceId);
    if (d) {
      d.online = m.online;
      if (!m.online) d.lastSeenAt = Date.now();
    }
    render();
  });
  sig.on('devices.changed', refreshRoster);
  sig.on('device.trusted', async () => {
    await refreshRoster();
    toast('This device is now approved.', { kind: 'success' });
  });
  sig.on('device.pending', (m) => {
    if (app.me?.trusted) {
      app.pendingToasts.set(
        m.device.id,
        toast(`${m.device.name} wants to join your account.`, {
          action: { label: 'Review', run: () => approveFlow(m.device) },
          ms: 12000,
        }),
      );
    }
  });

  // Hardened H-1: NEVER wipe local key pins (hl.pins) on server-initiated revoked/unauthorized codes!
  // A malicious server must not be able to force a TOFU reset. Only clear device token and require explicit user action.
  sig.on('revoked', async () => {
    await saveDevice(null);
    toast('This device was removed from the account. Local trust pins were preserved.', { kind: 'error', ms: 8000 });
    render();
  });
  sig.on('state', (s) => {
    renderConnState();
    if (s === 'unauthorized') {
      toast('Device token was rejected by the server. Sign out and sign in again if you removed this device.', { kind: 'error', ms: 8000 });
    }
  });

  if (!native?.signalBridge) sig.connect();
  else if (sig.hello) sig.dispatchEvent(new CustomEvent('hello', { detail: sig.hello }));
}

async function refreshRoster() {
  try {
    const r = await api.get('/devices', { as: 'device' });
    app.roster = { devices: r.devices, revokedKeys: r.revokedKeys || [] };
    app.me = r.devices.find((d) => d.id === currentDevice()?.device?.id) || app.me;
    if (native?.localPolicy) app.localPolicy = await native.localPolicy.get();
    for (const [id, el] of app.pendingToasts) {
      const d = r.devices.find((x) => x.id === id);
      if (!d || d.trusted) {
        el.remove();
        app.pendingToasts.delete(id);
      }
    }
    native?.onRoster?.(app.roster);
    render();
  } catch (e) {
    if (e.status !== 401) toast(e.message, { kind: 'error' });
  }
}

function route() {
  const hash = location.hash || '#/devices';
  const [, view, id] = hash.split('/');
  if (view !== 'connect' && app.viewer) {
    app.viewer.close();
    app.viewer = null;
  }
  if (view === 'connect' && id) return showViewer(id);
  if (view === 'settings') return renderSettings();
  render();
}

function render() {
  const [, view] = (location.hash || '#/devices').split('/');
  if (view === 'connect') {
    app.viewer?.updateRoster?.(app.roster);
    return;
  }
  if (view === 'settings') return;
  renderDevices();
}

function topbar() {
  const user = currentUser();
  return h(
    'header.topbar',
    h('a.wordmark', { href: '#/devices' }, svgIcon('helm'), 'HelmLink'),
    h(
      'nav',
      h('span.conn-state', { id: 'conn-state' }),
      h('a.quiet.btn-link', { href: '#/devices' }, 'Devices'),
      h('a.quiet.btn-link', { href: '#/settings' }, svgIcon('settings'), h('span', user?.name || 'Security')),
      h('button.quiet.danger-text', { onclick: signOutFlow }, 'Sign out'),
    ),
  );
}

function renderConnState() {
  const el = $('#conn-state');
  if (!el) return;
  const s = app.signal?.state;
  const map = { online: ['on', 'Connected'], connecting: ['wait', 'Connecting'], offline: ['stop', 'Reconnecting'], idle: ['off', 'Offline'] };
  const [cls, text] = map[s] || ['off', 'Disconnected'];
  el.replaceChildren(h(`i.light.${cls}`), h('span', text));
}

async function signOutFlow() {
  const choice = await dialog({
    title: 'Sign out of HelmLink?',
    body: 'Signing out removes this device from the server and clears local trust pins on this device.',
    actions: [
      { label: 'Cancel', value: false },
      { label: 'Sign out', value: true, danger: true },
    ],
  });
  if (!choice) return;
  app.signal?.close?.();
  await logout({ removeDevice: true });
  app.trust.clear();
  await resetIdentity();
  location.replace('index.html');
}

function renderDevices() {
  if (!app.me) {
    root.replaceChildren(topbar(), h('main.page', h('p.empty', 'Connecting to your HelmLink server…')));
    renderConnState();
    return;
  }
  if (!app.me.trusted) return renderAwaitingApproval();

  const devices = app.roster.devices;
  const waiting = devices.filter((d) => !d.trusted);
  const fleet = devices.filter((d) => d.trusted);

  const main = h('main.page');
  main.append(
    h(
      'div.page-head',
      h('div', h('h1', 'Your devices'), h('p.desc', `${fleet.filter((d) => d.online).length} of ${fleet.length} online • Self-hosted (${new URL(API_BASE).host})`)),
    ),
  );

  // Desktop local policy bar (Hardened C-2: enforced locally in OS encrypted vault!)
  if (native?.localPolicy && app.localPolicy) {
    const allowSw = h('input', { type: 'checkbox', role: 'switch', checked: !!app.localPolicy.allowControl });
    const askSw = h('input', { type: 'checkbox', role: 'switch', checked: !!app.localPolicy.requireApproval });
    allowSw.onchange = async () => {
      app.localPolicy = await native.localPolicy.set({ allowControl: allowSw.checked });
      toast(allowSw.checked ? 'Local remote access enabled.' : 'Local remote access disabled (active sessions ended).', { kind: 'success' });
      refreshRoster();
    };
    askSw.onchange = async () => {
      app.localPolicy = await native.localPolicy.set({ requireApproval: askSw.checked });
      toast(askSw.checked ? 'Will prompt locally before every session.' : 'Trusted devices can connect without a prompt.', { kind: 'success' });
      refreshRoster();
    };
    main.append(
      h(
        'section.policy-card',
        h('div', h('h2', 'This computer’s local security policy'), h('p.desc', 'Stored and enforced in this computer’s encrypted OS vault — the signaling server cannot override these switches.')),
        h('div.policy-switches', h('label.switch', h('span', 'Allow remote access'), allowSw), h('label.switch', h('span', 'Ask before each connection'), askSw)),
      ),
    );
  }

  if (waiting.length) {
    main.append(
      h(
        'section.waiting',
        h('h2', waiting.length === 1 ? '1 device awaiting approval' : `${waiting.length} devices awaiting approval`),
        h('p.desc', 'Verify the 8-digit pairing code directly on the new device before approving.'),
        waiting.map((d) =>
          h(
            'div.item',
            h('span', h('strong', d.name), ' ', h('span.desc', `${platformName(d.platform)} • added ${timeAgo(d.createdAt)}`)),
            h(
              'div.row',
              h('button.quiet', { onclick: () => removeFlow(d) }, 'Remove'),
              h('button.primary', { onclick: () => approveFlow(d) }, 'Review & approve'),
            ),
          ),
        ),
      ),
    );
  }

  const list = h('ul.roster');
  const meId = app.me.id;
  const sorted = [...fleet].sort((a, b) => b.online - a.online || (a.id === meId) - (b.id === meId) || a.name.localeCompare(b.name));
  for (const d of sorted) list.append(deviceRow(d));
  main.append(list);

  main.append(historySection());
  root.replaceChildren(topbar(), main);
  renderConnState();
  loadHistory();
}

function deviceRow(d) {
  const isMe = d.id === app.me.id;
  const canHost = d.caps.host;
  const viewOnly = canHost && d.caps.input === 'none';
  const row = h(`li.vessel-row${d.online ? '' : '.offline'}`);
  row.append(h('div.glyph', svgIcon(d.platform)));

  const meta = h(
    'div.vessel-meta',
    h('span.status', h(`i.light.${d.online ? 'on' : 'off'}`), d.online ? 'Online' : `Last seen ${timeAgo(d.lastSeenAt)}`),
    h('span', platformName(d.platform)),
  );
  if (isMe) meta.append(h('span.tag.here', 'This device'));
  if (app.trust.isPinned(d.id)) meta.append(h('span.tag.ok', 'Key pinned'));
  if (viewOnly) meta.append(h('span.tag', 'View only'));
  if (canHost && !d.allowControl) meta.append(h('span.tag', 'Remote access off'));
  if (canHost && d.requireApproval) meta.append(h('span.tag', 'Asks before connecting'));
  row.append(h('div', h('div.vessel-name', d.name), meta));

  const actions = h('div.vessel-actions');
  if (canHost && !isMe) {
    const reason = !d.online ? `${d.name} is offline` : !d.allowControl ? 'Remote access is turned off' : '';
    actions.append(
      h(
        'button.primary',
        { disabled: !!reason, title: reason || undefined, onclick: () => { location.hash = `#/connect/${d.id}`; } },
        viewOnly ? 'View screen' : 'Connect',
      ),
    );
  }
  actions.append(h('button.quiet', { onclick: () => renameFlow(d) }, 'Rename'));
  if (!isMe) actions.append(h('button.quiet.danger-text', { onclick: () => removeFlow(d) }, 'Remove'));
  row.append(actions);
  return row;
}

async function renameFlow(d) {
  const input = h('input', { value: d.name, maxlength: 60, name: 'name' });
  const ok = await dialog({
    title: 'Rename device',
    body: h('label.field', 'Device name', input),
    actions: [{ label: 'Cancel', value: false }, { label: 'Save', value: true, primary: true }],
  });
  if (!ok) return;
  const name = input.value.trim();
  if (!name || name === d.name) return;
  try {
    await api.patch(`/devices/${d.id}`, { name }, { as: 'device' });
    toast('Device renamed.', { kind: 'success' });
  } catch (e) {
    toast(e.message, { kind: 'error' });
  }
}

async function removeFlow(d) {
  const ok = await dialog({
    title: `Remove ${d.name}?`,
    body: `${d.name} will be immediately disconnected and revoked.`,
    actions: [{ label: 'Cancel', value: false }, { label: 'Remove', value: true, danger: true }],
  });
  if (!ok) return;
  try {
    await api.del(`/devices/${d.id}`, { as: 'device' });
    toast(`${d.name} removed.`);
  } catch (e) {
    toast(e.message, { kind: 'error' });
  }
}

async function approveFlow(dev) {
  const d = app.roster.devices.find((x) => x.id === dev.id) || dev;
  if (d.trusted) return toast(`${d.name} is already approved.`);
  const code = await pairCode(d.publicKey);
  const ok = await dialog({
    title: `Approve ${d.name}?`,
    body: h(
      'div',
      h('p', `Confirm that ${d.name} displays this exact 8-digit security code:`),
      h('div.pair-code', code),
      h('p.desc', 'Your device will cryptographically sign this device’s Ed25519 key.'),
    ),
    actions: [
      { label: 'Codes do not match', value: 'nomatch' },
      { label: 'Codes match — approve', value: true, primary: true },
    ],
  });
  if (ok === 'nomatch') {
    await removeFlow(d);
    return;
  }
  if (!ok) return;
  try {
    const signature = await app.identity.sign(endorsementMessage(d.id, d.publicKey));
    await api.post(`/devices/${d.id}/approve`, { signature }, { as: 'device' });
    app.trust.pin(d.id, d.publicKey);
    toast(`${d.name} approved and pinned.`, { kind: 'success' });
    refreshRoster();
  } catch (e) {
    toast(e.message, { kind: 'error' });
  }
}

async function renderAwaitingApproval() {
  const code = await pairCode(app.identity.publicKey);
  const approvers = app.roster.devices.filter((d) => d.trusted && d.id !== app.me.id);
  const recovering = app.me.recoveryUntil && app.me.recoveryUntil > Date.now();
  const inner = recovering
    ? [
        h('h1', 'Account recovery wait'),
        h('p', `No approved devices remain on your account. “${app.me.name}” will become trusted on ${new Date(app.me.recoveryUntil).toLocaleString()}.`),
        h('a.button', { href: '#/settings' }, 'Account & security'),
      ]
    : [
        h('h1', 'Approve this device'),
        h('p', `Open HelmLink on an already-trusted device (${approvers.map((d) => d.name).join(', ') || 'your first device'}) and confirm this code:`),
        h('div.pair-code', code),
        h('p.desc', 'This screen updates automatically once approved.'),
        h('button.link', { onclick: lostDevicesFlow }, 'Lost access to all trusted devices?'),
      ];
  root.replaceChildren(topbar(), h('main.page', h('div.card.await', inner)));
  renderConnState();
}

async function lostDevicesFlow() {
  const others = app.roster.devices.filter((d) => d.trusted && d.id !== app.me.id);
  const pw = h('input', { type: 'password', autocomplete: 'current-password' });
  const code = h('input', { inputmode: 'numeric', autocomplete: 'one-time-code' });
  const ok = await dialog({
    title: 'Recover account with this device?',
    body: h(
      'div',
      h('p', 'This removes all existing trusted devices and starts a recovery wait before trusting this device.'),
      h('label.field', 'Password', pw),
      currentUser()?.twoFactor ? h('label.field', 'Authenticator code', code) : null,
    ),
    actions: [{ label: 'Cancel', value: false }, { label: 'Remove old devices & start wait', value: true, danger: true }],
  });
  if (!ok) return;
  try {
    for (const d of others) {
      await api.del(`/devices/${d.id}`, { body: { password: pw.value, totp: code.value || undefined } });
    }
    await api.del(`/devices/${app.me.id}`, { as: 'device' }).catch(() => {});
    await saveDevice(null);
    app.trust.clear();
    location.reload();
  } catch (e) {
    toast(e.message, { kind: 'error' });
  }
}

function historySection() {
  return h('section.history', { id: 'history' }, h('h2', 'Recent sessions'), h('p.desc', 'Loading…'));
}

async function loadHistory() {
  try {
    const { sessions } = await api.get('/sessions');
    const el = $('#history');
    if (!el) return;
    if (!sessions.length) {
      el.replaceChildren(h('h2', 'Recent sessions'), h('p.desc', 'No sessions yet.'));
      return;
    }
    const rows = sessions.slice(0, 12).map((s) =>
      h(
        'tr',
        h('td', `${s.fromName || 'Removed'} → ${s.toName || 'Removed'}`),
        h('td', s.status),
        h('td', s.endedAt ? `${Math.max(1, Math.round((s.endedAt - s.startedAt) / 1000))}s` : 'active'),
        h('td', timeAgo(s.startedAt)),
      ),
    );
    el.replaceChildren(
      h('h2', 'Recent sessions'),
      h('table', h('thead', h('tr', h('th', 'Connection'), h('th', 'Status'), h('th', 'Duration'), h('th', 'Started'))), h('tbody', rows)),
    );
  } catch {
    /* optional */
  }
}

function showViewer(id) {
  if (app.viewer?.deviceId === id) return;
  app.viewer?.close();
  const target = app.roster.devices.find((d) => d.id === id);
  if (!target) {
    if (!app.me) {
      setTimeout(() => showViewer(id), 300);
      return;
    }
    toast('Device not found.', { kind: 'error' });
    location.hash = '#/devices';
    return;
  }
  app.viewer = openViewer({
    root,
    target,
    app,
    onExit: () => {
      app.viewer = null;
      location.hash = '#/devices';
    },
  });
}

async function renderSettings() {
  const user = currentUser();
  const main = h('main.page.settings');
  main.append(h('div.page-head', h('div', h('h1', 'Account & security'), h('p.desc', user.email))));

  // Password change (Hardened M-1: invalidates all JWTs immediately + optional device revocation)
  const revokeCb = h('input', { type: 'checkbox' });
  const pwForm = h(
    'form',
    h('label.field', 'Current password', h('input', { name: 'current', type: 'password', autocomplete: 'current-password' })),
    h('label.field', 'New password (10+ characters)', h('input', { name: 'next', type: 'password', autocomplete: 'new-password', minlength: 10 })),
    h('label.check-line', revokeCb, h('span', 'Also revoke and disconnect all other devices')),
    h('button.primary', { type: 'submit' }, 'Change password'),
  );
  pwForm.onsubmit = async (e) => {
    e.preventDefault();
    try {
      await updateMe({
        currentPassword: pwForm.current.value,
        newPassword: pwForm.next.value,
        revokeOtherDevices: revokeCb.checked,
        keepDeviceId: currentDevice()?.device?.id,
      });
      pwForm.reset();
      toast('Password updated and previous access tokens revoked.', { kind: 'success' });
    } catch (err) {
      toast(err.message, { kind: 'error' });
    }
  };
  main.append(h('section.card', h('h2', 'Password'), pwForm));

  // Two-step sign-in (TOTP)
  const tfa = h('div');
  const drawTfa = () => {
    const on = currentUser().twoFactor;
    tfa.replaceChildren(
      h('p.desc', on ? 'Two-step sign-in (TOTP) is enabled.' : 'Add an authenticator app for extra sign-in security.'),
      h('button', { class: on ? 'danger' : 'primary', onclick: on ? disableTfa : enableTfa }, on ? 'Disable 2FA' : 'Enable 2FA'),
    );
  };
  async function enableTfa() {
    const pw = h('input', { type: 'password', autocomplete: 'current-password' });
    if (!(await dialog({ title: 'Confirm password', body: h('label.field', 'Password', pw), actions: [{ label: 'Cancel', value: false }, { label: 'Continue', value: true, primary: true }] }))) return;
    let setup;
    try {
      setup = await api.post('/me/2fa/setup', { password: pw.value });
    } catch (e) {
      return toast(e.message, { kind: 'error' });
    }
    const code = h('input', { inputmode: 'numeric', maxlength: 6, placeholder: '123456' });
    const go = await dialog({
      title: 'Add to authenticator app',
      body: h(
        'div',
        h('p.desc', 'Enter this secret key into your authenticator app (TOTP, 6 digits, 30s):'),
        h('p.secret', setup.secret.match(/.{1,4}/g).join(' ')),
        h('label.field', '6-digit verification code', code),
      ),
      actions: [{ label: 'Cancel', value: false }, { label: 'Enable 2FA', value: true, primary: true }],
    });
    if (!go) return;
    try {
      const r = await api.post('/me/2fa/enable', { code: code.value });
      await setUser(r.user);
      drawTfa();
      await dialog({
        title: 'Save recovery codes',
        body: h('div', h('p.desc', 'Each code works once if you lose your authenticator app:'), h('div.codes', r.recoveryCodes.map((c) => h('span', c)))),
      });
    } catch (e) {
      toast(e.message, { kind: 'error' });
    }
  }
  async function disableTfa() {
    const pw = h('input', { type: 'password' });
    const code = h('input', { inputmode: 'numeric' });
    if (!(await dialog({ title: 'Disable 2FA?', body: h('div', h('label.field', 'Password', pw), h('label.field', 'Code or recovery code', code)), actions: [{ label: 'Cancel', value: false }, { label: 'Disable', value: true, danger: true }] }))) return;
    try {
      const r = await api.post('/me/2fa/disable', { password: pw.value, code: code.value });
      await setUser(r.user, r);
      drawTfa();
      toast('Two-step sign-in disabled.');
    } catch (e) {
      toast(e.message, { kind: 'error' });
    }
  }
  drawTfa();
  main.append(h('section.card', h('h2', 'Two-step sign-in (TOTP)'), tfa));

  // Local Trust Pins inspection
  const pinState = app.trust.getState();
  const pinCount = Object.keys(pinState.pins).length;
  main.append(
    h(
      'section.card',
      h('h2', 'Cryptographic trust store'),
      h('p.desc', `Pinned device keys: ${pinCount} • Locked root ID: ${pinState.rootId ? pinState.rootId.slice(0, 8) + '…' : 'pending'}`),
      h('p.desc', 'HelmLink locks your account root locally and refuses unendorsed devices or server-initiated pin wipes.'),
    ),
  );

  // Security activity
  const events = h('ul.events', h('li', h('span.desc', 'Loading…')));
  main.append(h('section.card', h('h2', 'Security activity'), events));

  // Delete account
  main.append(
    h(
      'section.card',
      h('h2', 'Delete account'),
      h('p.desc', 'Permanently erases your account, devices, tokens, and logs from this server.'),
      h('button.danger', { onclick: deleteAccountFlow }, 'Delete account'),
    ),
  );

  root.replaceChildren(topbar(), main);
  renderConnState();
  try {
    const r = await api.get('/me/events');
    events.replaceChildren(...r.events.slice(0, 30).map((ev) => h('li', h('span', `${ev.kind}${ev.detail ? `: ${ev.detail}` : ''}${ev.ip ? ` (${ev.ip})` : ''}`), h('span.desc', timeAgo(ev.created_at)))));
  } catch {
    events.replaceChildren(h('li', h('span.desc', 'Could not load activity.')));
  }
}

async function deleteAccountFlow() {
  const pw = h('input', { type: 'password' });
  const code = h('input', { inputmode: 'numeric' });
  const ok = await dialog({
    title: 'Delete your HelmLink account?',
    body: h('div', h('label.field', 'Password', pw), currentUser()?.twoFactor ? h('label.field', 'Authenticator code', code) : null),
    actions: [{ label: 'Cancel', value: false }, { label: 'Delete permanently', value: true, danger: true }],
  });
  if (!ok) return;
  try {
    await api.del('/me', { body: { password: pw.value, totp: code.value || undefined } });
    app.signal?.close?.();
    await logout({ removeDevice: true });
    app.trust.clear();
    await resetIdentity();
    location.replace('index.html?deleted=1');
  } catch (e) {
    toast(e.message, { kind: 'error' });
  }
}

boot().catch((e) => {
  console.error(e);
  if (e instanceof ApiError && e.status === 401) return location.replace('index.html');
  root.replaceChildren(h('main.page', h('div.card', h('h1', 'HelmLink could not start'), h('p', e.message), h('button.primary', { onclick: () => location.reload() }, 'Retry'))));
});
