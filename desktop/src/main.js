// HelmLink Desktop Main Process (Hardened)
// - Bundles web UI under helmlink://app (never loads remote JS).
// - Enforces allowControl & requireApproval strictly from local encrypted vault (C-2 fix).
// - Preserves local Ed25519 trust pins on server disconnect/revoke codes (H-1 fix).
// - Blocks executable/script execution via fs.open (M-2 fix).
// - Checks accepted+control state on host:select-screen (L-1 fix).

import {
  app,
  BrowserWindow,
  protocol,
  net,
  ipcMain,
  Tray,
  Menu,
  nativeImage,
  screen,
  desktopCapturer,
  shell,
  clipboard,
  powerMonitor,
  Notification,
  session,
} from 'electron';
import path from 'node:path';
import os from 'node:os';
import fs from 'node:fs';
import crypto from 'node:crypto';
import { spawn } from 'node:child_process';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { store, getIdentity, resetIdentity } from './store.js';
import { createLocalPolicy } from './policy.js';
import { MainSignal } from './signal.js';
import { InputInjector } from './host/input.js';
import { FileHandles, roots as fsRoots, list as fsList, assertSafeToOpen } from './host/files.js';
import { listApps, resolveApp } from './host/apps.js';

const here = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.join(here, '..');
const WEB_DIR = path.join(ROOT, 'web-bundle');
const RENDERER_DIR = path.join(here, 'renderer');
const PLATFORM = { win32: 'windows', darwin: 'macos' }[process.platform] || 'linux';
const CAPS = { host: true, control: true, input: 'desktop', clipboard: true, files: true, apps: true };

const appConfig = JSON.parse(fs.readFileSync(path.join(ROOT, 'app-config.json'), 'utf8'));
const SERVER = (process.env.HELMLINK_SERVER || store.get('desktop.server') || appConfig.serverUrl).replace(/\/$/, '');
const SERVER_ORIGIN = new URL(SERVER).origin;
const WS_ORIGIN = SERVER_ORIGIN.replace(/^http/, 'ws');

protocol.registerSchemesAsPrivileged([
  {
    scheme: 'helmlink',
    privileges: { standard: true, secure: true, supportFetchAPI: true, corsEnabled: true, stream: true },
  },
]);
app.commandLine.appendSwitch('disable-renderer-backgrounding');
app.commandLine.appendSwitch('disable-background-timer-throttling');
if (process.platform === 'win32') app.setAppUserModelId('local.helmlink.desktop');

if (!app.requestSingleInstanceLock()) {
  app.quit();
} else {
  app.on('second-instance', () => showMain());
}

let mainWin = null;
let tray = null;
let bannerWin = null;
let quitting = false;
let roster = { devices: [], revokedKeys: [] };

const policy = createLocalPolicy(store);
const signal = new MainSignal(SERVER);
const injector = new InputInjector();
const files = new FileHandles();
const sessions = new Map();
const prompts = new Map();

const settings = () => ({ openAtLogin: false, closeHint: true, ...(store.get('desktop.settings') || {}) });
const setSettings = (patch) => store.set('desktop.settings', { ...settings(), ...patch });

function deviceRecord() {
  return store.get('hl.device');
}

function myDevice() {
  const id = deviceRecord()?.device?.id;
  return roster.devices.find((d) => d.id === id) || deviceRecord()?.device || null;
}

async function deviceApi(method, p, body) {
  const token = deviceRecord()?.deviceToken;
  if (!token) throw new Error('This computer is not signed in');
  const res = await fetch(`${SERVER}/api${p}`, {
    method,
    headers: { authorization: `Device ${token}`, 'content-type': 'application/json' },
    body: body ? JSON.stringify(body) : undefined,
  });
  const json = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(json.message || `Request failed (${res.status})`);
  return json;
}

async function refreshRoster() {
  try {
    roster = await deviceApi('GET', '/devices');
  } catch {
    /* offline */
  }
  updateTray();
}

function broadcast(kind, payload) {
  for (const w of BrowserWindow.getAllWindows()) {
    if (!w.isDestroyed() && w.__wantsSignal) w.webContents.send('signal', kind, payload);
  }
}

function makeTrayIcon() {
  const p = path.join(ROOT, 'build', 'tray.png');
  if (fs.existsSync(p)) return nativeImage.createFromPath(p);
  // Minimal 16x16 cyan dot PNG fallback so tray always renders cleanly without external icon assets.
  const svg = `<svg xmlns="http://www.w3.org/2000/svg" width="16" height="16"><circle cx="8" cy="8" r="6" fill="#38bdf8"/><circle cx="8" cy="8" r="2.2" fill="#0b1118"/></svg>`;
  return nativeImage.createFromDataURL(`data:image/svg+xml;base64,${Buffer.from(svg).toString('base64')}`);
}

const CSP = [
  "default-src 'self'",
  "script-src 'self'",
  "style-src 'self'",
  "img-src 'self' data: blob:",
  "media-src 'self' blob: mediastream:",
  "font-src 'self'",
  `connect-src 'self' ${SERVER_ORIGIN} ${WS_ORIGIN}`,
  "base-uri 'none'",
  "form-action 'self'",
].join('; ');

function registerCapture() {
  session.defaultSession.setDisplayMediaRequestHandler(async (request, callback) => {
    try {
      const wc =
        request.frame &&
        BrowserWindow.getAllWindows().find((w) => !w.isDestroyed() && w.webContents.mainFrame === request.frame.top);
      const s = wc && sessions.get(wc.__sessionId);
      if (!s || !s.accepted) return callback({});
      const sources = await desktopCapturer.getSources({ types: ['screen'], thumbnailSize: { width: 0, height: 0 } });
      const src = sources.find((x) => String(x.display_id) === String(s.display.id)) || sources[0];
      callback(src ? { video: src } : {});
    } catch {
      callback({});
    }
  });
}

function registerProtocol() {
  protocol.handle('helmlink', async (req) => {
    const url = new URL(req.url);
    if (url.host !== 'app') return new Response('Not found', { status: 404 });
    let rel = decodeURIComponent(url.pathname);
    if (rel === '/test' || rel.startsWith('/test/')) return new Response('Not found', { status: 404 });
    let base = WEB_DIR;
    if (rel.startsWith('/desktop/')) {
      base = RENDERER_DIR;
      rel = rel.slice('/desktop'.length);
    }
    if (rel === '/' || rel === '') rel = '/index.html';
    let file = path.normalize(path.join(base, rel));
    if (!path.extname(file) && fs.existsSync(`${file}.html`)) file = `${file}.html`;
    if (!file.startsWith(base + path.sep) || !fs.existsSync(file)) return new Response('Not found', { status: 404 });
    const res = await net.fetch(pathToFileURL(file).toString());
    const headers = new Headers(res.headers);
    headers.set('Content-Security-Policy', CSP);
    headers.set('X-Content-Type-Options', 'nosniff');
    return new Response(res.body, { status: res.status, headers });
  });
}

function lockDown(win) {
  win.webContents.setWindowOpenHandler(({ url }) => {
    if (/^https?:/.test(url)) shell.openExternal(url);
    return { action: 'deny' };
  });
  win.webContents.on('will-navigate', (e, url) => {
    if (!url.startsWith('helmlink://app/')) e.preventDefault();
  });
  win.webContents.session.setPermissionRequestHandler((_wc, permission, cb) => {
    cb(['clipboard-read', 'clipboard-sanitized-write', 'fullscreen', 'keyboardLock', 'pointerLock', 'media', 'display-capture'].includes(permission));
  });
}

function showMain() {
  if (mainWin && !mainWin.isDestroyed()) {
    if (mainWin.isMinimized()) mainWin.restore();
    mainWin.show();
    mainWin.focus();
    return;
  }
  mainWin = new BrowserWindow({
    width: 1120,
    height: 780,
    minWidth: 420,
    minHeight: 560,
    title: 'HelmLink',
    backgroundColor: '#0b1118',
    show: false,
    autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(here, 'preload.cjs'),
      contextIsolation: true,
      sandbox: true,
      nodeIntegration: false,
    },
  });
  mainWin.__wantsSignal = true;
  lockDown(mainWin);
  mainWin.loadURL('helmlink://app/app.html');
  mainWin.once('ready-to-show', () => mainWin.show());
  mainWin.on('close', (e) => {
    if (quitting) return;
    e.preventDefault();
    mainWin.hide();
    if (settings().closeHint && Notification.isSupported()) {
      new Notification({
        title: 'HelmLink is running in the tray',
        body: 'Quit from the tray menu to stop remote access.',
      }).show();
      setSettings({ closeHint: false });
    }
  });
}

function updateTray() {
  if (!tray) return;
  const pol = policy.get();
  const online = signal.state === 'online';
  const statusText = !deviceRecord()
    ? 'Not signed in'
    : online
      ? sessions.size
        ? `In session with ${[...sessions.values()].map((s) => s.peer.name).join(', ')}`
        : pol.allowControl
          ? 'Ready (local policy active)'
          : 'Remote access disabled locally'
      : 'Offline, reconnecting';

  const menu = Menu.buildFromTemplate([
    { label: statusText, enabled: false },
    { type: 'separator' },
    { label: 'Open HelmLink', click: showMain },
    {
      label: 'Allow remote access (local)',
      type: 'checkbox',
      checked: pol.allowControl,
      click: (i) => updateLocalPolicy({ allowControl: i.checked }),
    },
    {
      label: 'Ask before each connection (local)',
      type: 'checkbox',
      checked: pol.requireApproval,
      click: (i) => updateLocalPolicy({ requireApproval: i.checked }),
    },
    {
      label: process.platform === 'darwin' ? 'Open at login' : 'Start with Windows',
      visible: process.platform !== 'linux',
      type: 'checkbox',
      checked: settings().openAtLogin,
      click: (i) => setLogin(i.checked),
    },
    ...(sessions.size ? [{ type: 'separator' }, { label: 'End all sessions', click: endAllSessions }] : []),
    { type: 'separator' },
    {
      label: 'Quit HelmLink',
      click: () => {
        quitting = true;
        app.quit();
      },
    },
  ]);
  tray.setContextMenu(menu);
  tray.setToolTip(`HelmLink: ${statusText}`);
}

async function updateLocalPolicy(patch) {
  const next = policy.set(patch);
  if (next.allowControl === false) endAllSessions();
  // Mirror to server purely as an informational status hint for controllers;
  // local enforcement always reads policy.get() from encrypted vault.bin.
  if (deviceRecord()?.deviceToken) {
    deviceApi('PATCH', '/devices/self', next).catch(() => {});
  }
  updateTray();
  return next;
}

function setLogin(on) {
  setSettings({ openAtLogin: on });
  app.setLoginItemSettings({ openAtLogin: on, args: ['--hidden'] });
  updateTray();
}

// ---------- Signaling ----------
signal.on('state', (s) => {
  broadcast('state', s);
  updateTray();
  if (s === 'unauthorized' || s === 'revoked') {
    // Hardened H-1: stop active sessions and drop device token, but NEVER clear hl.pins!
    store.set('hl.device', null);
    endAllSessions();
  }
});

signal.on('message', (msg) => {
  broadcast('message', msg);
  switch (msg.type) {
    case 'hello':
      roster = { devices: msg.devices, revokedKeys: msg.revokedKeys || [] };
      updateTray();
      syncCapsAndPolicyMirror();
      break;
    case 'devices.changed':
    case 'device.trusted':
      refreshRoster();
      break;
    case 'presence': {
      const d = roster.devices.find((x) => x.id === msg.deviceId);
      if (d) d.online = msg.online;
      break;
    }
    case 'session.incoming':
      onIncoming(msg);
      break;
    case 'session.end':
      prompts.get(msg.sessionId)?.(false);
      break;
    default:
  }
});

function syncCapsAndPolicyMirror() {
  const me = myDevice();
  if (!me) return;
  const pol = policy.get();
  const dirty =
    JSON.stringify(me.caps) !== JSON.stringify(CAPS) ||
    me.platform !== PLATFORM ||
    me.allowControl !== pol.allowControl ||
    me.requireApproval !== pol.requireApproval;
  if (dirty) {
    deviceApi('PATCH', '/devices/self', { platform: PLATFORM, caps: CAPS, ...pol }).catch(() => {});
  }
}

// ---------- Hosting ----------
async function onIncoming(m) {
  // Hardened C-2: check LOCAL encrypted policy FIRST — ignore server's allowControl value!
  if (!policy.canAcceptIncoming()) {
    return signal.send({ type: 'session.reject', sessionId: m.sessionId, reason: 'disabled' });
  }
  await refreshRoster();
  openSessionWindow(m);
}

ipcMain.handle('host:ready', async (e) => {
  const s = sessionFor(e);
  if (!s) return false;
  if (!policy.canAcceptIncoming()) {
    sessions.delete(s.id);
    signal.send({ type: 'session.reject', sessionId: s.id, reason: 'disabled' });
    if (!s.win.isDestroyed()) s.win.destroy();
    return false;
  }
  // Hardened C-2: prompt decision comes EXCLUSIVELY from local encrypted policy!
  if (policy.mustPromptUser()) {
    const ok = await askToAccept({ from: s.peer, mode: s.mode, sessionId: s.id });
    if (!ok || !sessions.has(s.id)) {
      sessions.delete(s.id);
      signal.send({ type: 'session.reject', sessionId: s.id, reason: 'declined' });
      if (!s.win.isDestroyed()) s.win.destroy();
      return false;
    }
  }
  signal.send({ type: 'session.accept', sessionId: s.id });
  s.accepted = true;
  updateBanner();
  updateTray();
  return true;
});

function askToAccept(m) {
  return new Promise((resolve) => {
    const { workArea } = screen.getPrimaryDisplay();
    const w = new BrowserWindow({
      width: 400,
      height: 220,
      x: workArea.x + workArea.width - 420,
      y: workArea.y + workArea.height - 240,
      frame: false,
      resizable: false,
      alwaysOnTop: true,
      skipTaskbar: true,
      show: false,
      backgroundColor: '#121b26',
      webPreferences: { preload: path.join(here, 'preload-prompt.cjs'), contextIsolation: true, sandbox: true },
    });
    w.setAlwaysOnTop(true, 'screen-saver');
    lockDown(w);
    let done = false;
    const finish = (ok) => {
      if (done) return;
      done = true;
      prompts.delete(m.sessionId);
      clearTimeout(timer);
      if (!w.isDestroyed()) w.close();
      resolve(ok);
    };
    const timer = setTimeout(() => finish(false), 40_000);
    prompts.set(m.sessionId, finish);
    w.__prompt = { from: m.from, mode: m.mode, sessionId: m.sessionId };
    w.on('closed', () => finish(false));
    w.loadURL('helmlink://app/desktop/prompt.html');
    w.once('ready-to-show', () => {
      w.showInactive();
      shell.beep();
    });
  });
}

ipcMain.handle('prompt:info', (e) => BrowserWindow.fromWebContents(e.sender)?.__prompt);
ipcMain.on('prompt:answer', (e, ok) => {
  const p = BrowserWindow.fromWebContents(e.sender)?.__prompt;
  if (p) prompts.get(p.sessionId)?.(!!ok);
});

function displayInfo(d, i) {
  return {
    id: String(d.id),
    name: d.label || (d.id === screen.getPrimaryDisplay().id ? 'Primary screen' : `Screen ${i + 1}`),
    w: Math.round(d.size.width * d.scaleFactor),
    h: Math.round(d.size.height * d.scaleFactor),
    primary: d.id === screen.getPrimaryDisplay().id,
  };
}

function openSessionWindow(m) {
  const display = screen.getPrimaryDisplay();
  const win = new BrowserWindow({
    show: false,
    width: 320,
    height: 200,
    skipTaskbar: true,
    webPreferences: {
      preload: path.join(here, 'preload-host.cjs'),
      contextIsolation: true,
      sandbox: true,
      backgroundThrottling: false,
    },
  });
  win.__wantsSignal = true;
  lockDown(win);
  const s = { id: m.sessionId, win, peer: m.from, mode: m.mode, display, accepted: false, verified: false };
  sessions.set(m.sessionId, s);
  win.__sessionId = m.sessionId;
  win.on('closed', () => endSession(m.sessionId, 'host-stopped', { windowGone: true }));
  win.loadURL('helmlink://app/desktop/host.html');
  updateTray();
}

function endSession(id, reason = 'host-stopped', { windowGone = false } = {}) {
  const s = sessions.get(id);
  if (!s) return;
  sessions.delete(id);
  signal.send({ type: 'session.end', sessionId: id, reason });
  if (!windowGone && !s.win.isDestroyed()) s.win.destroy();
  files.closeAll(id);
  if (!sessions.size) injector.releaseAll();
  updateBanner();
  updateTray();
}
function endAllSessions() {
  for (const id of [...sessions.keys()]) endSession(id);
}

const sessionFor = (e) => sessions.get(BrowserWindow.fromWebContents(e.sender)?.__sessionId);

ipcMain.handle('host:init', async (e) => {
  const s = sessionFor(e);
  if (!s) throw new Error('No session');
  await refreshRoster();
  const ice = await deviceApi('GET', '/ice').catch(() => ({ iceServers: signal.hello?.iceServers || [] }));
  return {
    sessionId: s.id,
    peer: s.peer,
    mode: s.mode,
    iceServers: ice.iceServers,
    roster,
    display: displayInfo(s.display, 0),
  };
});

ipcMain.handle('host:hello', (e) => {
  const s = sessionFor(e);
  if (!s || !s.accepted) throw new Error('No accepted session');
  return {
    platform: PLATFORM,
    name: myDevice()?.name || os.hostname(),
    caps: s.mode === 'control' ? CAPS : { ...CAPS, input: 'none' },
    screen: displayInfo(s.display, 0),
  };
});

ipcMain.on('host:input', (e, ev) => {
  const s = sessionFor(e);
  if (!s || !s.accepted || s.mode !== 'control') return;
  injector.handle(ev, s.display);
});

ipcMain.on('host:verified', (e, linkCode) => {
  const s = sessionFor(e);
  if (s) {
    s.verified = true;
    s.linkCode = linkCode;
    updateBanner();
  }
});

ipcMain.on('host:ended', (e, reason) => {
  const s = sessionFor(e);
  if (s) endSession(s.id, reason || 'ended');
});

ipcMain.handle('host:rpc', async (e, method, p = {}) => {
  const s = sessionFor(e);
  if (!s || !s.accepted) throw new Error('No accepted session');
  if (s.mode !== 'control') throw new Error('View-only session');
  switch (method) {
    case 'clip.get': {
      const img = clipboard.readImage();
      if (!img.isEmpty()) {
        const png = img.toPNG();
        if (png.length < 12 * 1024 * 1024) return { png: png.toString('base64') };
      }
      return { text: clipboard.readText() };
    }
    case 'clip.set':
      if (typeof p.text === 'string') clipboard.writeText(p.text.slice(0, 2_000_000));
      else if (typeof p.png === 'string' && p.png.length <= 16 * 1024 * 1024) {
        const img = nativeImage.createFromBuffer(Buffer.from(p.png, 'base64'));
        if (!img.isEmpty()) clipboard.writeImage(img);
      }
      return {};
    case 'fs.roots':
      return fsRoots();
    case 'fs.list':
      return fsList(p.path);
    case 'fs.open': {
      // Hardened M-2: block executable/script extensions via fs.open.
      const safePath = assertSafeToOpen(p.path);
      const err = await shell.openPath(safePath);
      if (err) throw new Error(err);
      return {};
    }
    case 'apps.list':
      return listApps();
    case 'apps.open': {
      const a = await resolveApp(p.id);
      if (!a) throw new Error('Application is not in the installed apps list');
      if (process.platform === 'linux') {
        spawn('gio', ['launch', a.id], { detached: true, stdio: 'ignore' }).unref();
      } else {
        const err = await shell.openPath(a.id);
        if (err) throw new Error(err);
      }
      return {};
    }
    case 'screen.list':
      return screen.getAllDisplays().map(displayInfo);
    case 'power.lock':
      if (process.platform === 'win32') spawn('rundll32.exe', ['user32.dll,LockWorkStation'], { detached: true, stdio: 'ignore' });
      else if (process.platform === 'darwin') spawn('pmset', ['displaysleepnow'], { detached: true, stdio: 'ignore' });
      else spawn('loginctl', ['lock-session'], { detached: true, stdio: 'ignore' });
      return {};
    case 'power.sleep':
      if (process.platform === 'win32') spawn('rundll32.exe', ['powrprof.dll,SetSuspendState', '0,1,0'], { detached: true, stdio: 'ignore' });
      else if (process.platform === 'darwin') spawn('pmset', ['sleepnow'], { detached: true, stdio: 'ignore' });
      else spawn('systemctl', ['suspend'], { detached: true, stdio: 'ignore' });
      return {};
    case 'power.restart':
      if (process.platform === 'win32') spawn('shutdown', ['/r', '/t', '2'], { detached: true, stdio: 'ignore' });
      else if (process.platform === 'darwin') spawn('osascript', ['-e', 'tell app "System Events" to restart'], { detached: true, stdio: 'ignore' });
      else spawn('systemctl', ['reboot'], { detached: true, stdio: 'ignore' });
      return {};
    default:
      throw new Error(`Unsupported method: ${method}`);
  }
});

// Hardened L-1: enforce accepted + control mode in main process before switching capture display.
ipcMain.handle('host:select-screen', async (e, id) => {
  const s = sessionFor(e);
  if (!s || !s.accepted) throw new Error('No accepted session');
  if (s.mode !== 'control') throw new Error('View-only session');
  const displays = screen.getAllDisplays();
  const i = displays.findIndex((d) => String(d.id) === String(id));
  if (i < 0) throw new Error('Display not found');
  s.display = displays[i];
  return { info: displayInfo(s.display, i) };
});

function fileSession(e) {
  const s = sessionFor(e);
  if (!s || !s.accepted) throw new Error('No accepted session');
  if (s.mode !== 'control') throw new Error('View-only session');
  return s.id;
}

ipcMain.handle('host:open-read', (e, p) => files.openRead(p, fileSession(e)));
ipcMain.handle('host:read', (e, id, off, len) => files.read(id, off, len, fileSession(e)));
ipcMain.handle('host:close-file', (e, id) => files.close(id, fileSession(e)));
ipcMain.handle('host:open-write', (e, dir, name, size) => files.openWrite(dir, name, size, fileSession(e)));
ipcMain.handle('host:write', (e, id, chunk) => files.write(id, chunk, fileSession(e)));
ipcMain.handle('host:commit', (e, id) => files.commit(id, fileSession(e)));

// ---------- Active session banner ----------
function updateBanner() {
  const active = [...sessions.values()].filter((s) => s.accepted);
  if (!active.length) {
    if (bannerWin && !bannerWin.isDestroyed()) bannerWin.close();
    bannerWin = null;
    return;
  }
  if (!bannerWin || bannerWin.isDestroyed()) {
    const { workArea } = screen.getPrimaryDisplay();
    bannerWin = new BrowserWindow({
      width: 520,
      height: 52,
      x: Math.round(workArea.x + workArea.width / 2 - 260),
      y: workArea.y + 8,
      frame: false,
      resizable: false,
      alwaysOnTop: true,
      skipTaskbar: true,
      focusable: true,
      show: false,
      backgroundColor: '#121b26',
      hasShadow: true,
      webPreferences: { preload: path.join(here, 'preload-prompt.cjs'), contextIsolation: true, sandbox: true },
    });
    bannerWin.setAlwaysOnTop(true, 'screen-saver');
    bannerWin.setContentProtection(true);
    lockDown(bannerWin);
    bannerWin.loadURL('helmlink://app/desktop/banner.html');
    bannerWin.once('ready-to-show', () => bannerWin?.showInactive());
  }
  bannerWin.__banner = active.map((s) => ({
    id: s.id,
    name: s.peer.name,
    mode: s.mode,
    verified: s.verified,
    linkCode: s.linkCode,
  }));
  bannerWin.webContents.send('banner', bannerWin.__banner);
}

ipcMain.handle('banner:info', () => bannerWin?.__banner || []);
ipcMain.on('banner:end', (_e, id) => (id ? endSession(id, 'host-stopped') : endAllSessions()));

// ---------- Main window bridge ----------
ipcMain.on('native:info', (e) => {
  e.returnValue = {
    apiBase: SERVER,
    platform: PLATFORM,
    caps: CAPS,
    publicKey: getIdentity().publicKey,
    defaultName: os.hostname().replace(/\.local$/, ''),
    version: app.getVersion(),
  };
});

const SIGNABLE = /^helmlink\/(endorse|dtls)\/v1\|/;
ipcMain.handle('identity:sign', (_e, msg) => {
  if (!SIGNABLE.test(String(msg))) throw new Error('Refusing to sign unrecognized message');
  return getIdentity().sign(msg);
});
ipcMain.handle('identity:verify', (_e, publicKeyB64u, message, signatureB64u) => {
  try {
    const key = crypto.createPublicKey({ key: { kty: 'OKP', crv: 'Ed25519', x: String(publicKeyB64u) }, format: 'jwk' });
    const sig = Buffer.from(String(signatureB64u), 'base64url');
    if (sig.length !== 64) return false;
    return crypto.verify(null, Buffer.from(String(message), 'utf8'), key, sig);
  } catch {
    return false;
  }
});
ipcMain.handle('identity:reset', () => {
  resetIdentity();
  return getIdentity().publicKey;
});
ipcMain.handle('policy:get', () => policy.get());
ipcMain.handle('policy:set', (_e, patch) => updateLocalPolicy(patch));
ipcMain.handle('window:toggle-fullscreen', (e) => {
  const win = BrowserWindow.fromWebContents(e.sender);
  if (!win || win.isDestroyed()) return false;
  const next = !win.isFullScreen();
  win.setFullScreen(next);
  return next;
});

ipcMain.handle('store:get', (_e, k) => (/^hl\./.test(k) ? store.get(k) : null));
ipcMain.handle('store:set', (_e, k, v) => {
  if (!/^hl\./.test(k)) return;
  store.set(k, v);
  if (k === 'hl.device') {
    if (v?.deviceToken) signal.start(v.deviceToken);
    else {
      signal.stop();
      endAllSessions();
      roster = { devices: [], revokedKeys: [] };
    }
    updateTray();
  }
});
ipcMain.on('pins:get', (e) => {
  e.returnValue = store.get('hl.pins');
});
ipcMain.on('pins:set', (e, v) => {
  store.set('hl.pins', v);
  e.returnValue = true;
});
ipcMain.on('signal:send', (e, msg) => {
  e.returnValue = signal.send(msg);
});
ipcMain.on('signal:state', (e) => {
  e.returnValue = signal.state;
});
ipcMain.on('signal:hello', (e) => {
  e.returnValue = signal.hello;
});
ipcMain.on('roster', (_e, r) => {
  if (r?.devices) {
    roster = r;
    updateTray();
  }
});

// ---------- Lifecycle ----------
app.whenReady().then(() => {
  registerProtocol();
  registerCapture();
  getIdentity();
  if (process.platform !== 'linux') {
    app.setLoginItemSettings({ openAtLogin: settings().openAtLogin, args: ['--hidden'] });
  }
  tray = new Tray(makeTrayIcon());
  tray.on('click', showMain);
  updateTray();

  const dev = deviceRecord();
  if (dev?.deviceToken) signal.start(dev.deviceToken);
  if (!process.argv.includes('--hidden')) showMain();

  powerMonitor.on('resume', () => signal.nudge());
  powerMonitor.on('unlock-screen', () => signal.nudge());
  screen.on('display-removed', () => {
    for (const s of sessions.values()) {
      if (!screen.getAllDisplays().some((d) => d.id === s.display.id)) s.display = screen.getPrimaryDisplay();
    }
  });
});

app.on('window-all-closed', (e) => {
  e.preventDefault?.();
});
app.on('before-quit', () => {
  quitting = true;
  endAllSessions();
});
app.on('activate', showMain);
