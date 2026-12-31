import { createRequire } from 'node:module';
import { libnutKey } from './keymap.js';

const require = createRequire(import.meta.url);
let lib = null;
let electronScreen = null;

function getElectronScreen() {
  if (electronScreen) return electronScreen;
  electronScreen = require('electron').screen;
  return electronScreen;
}

function libnut() {
  if (lib) return lib;
  const pkg =
    { win32: '@nut-tree-fork/libnut-win32', darwin: '@nut-tree-fork/libnut-darwin' }[process.platform] ||
    '@nut-tree-fork/libnut-linux';
  lib = require(pkg);
  lib.setMouseDelay(0);
  lib.setKeyboardDelay(0);
  return lib;
}

const MAX_TEXT = 4000;
const BUTTONS = ['left', 'middle', 'right'];
const STEP = 40;
const clampNum = (v, max) => (Number.isFinite(v) ? Math.max(-max, Math.min(max, v)) : 0);

export class InputInjector {
  constructor() {
    this.queue = Promise.resolve();
    this.heldKeys = new Set();
    this.heldButtons = new Set();
    this.scrollAcc = { x: 0, y: 0 };
    this.pendingMove = null;
    this.moveScheduled = false;
  }

  handle(ev, display) {
    if (!ev || typeof ev.t !== 'string') return this.queue;
    if (ev.t === 'mm') {
      this.pendingMove = { x: ev.x, y: ev.y, display };
      if (!this.moveScheduled) {
        this.moveScheduled = true;
        this.queue = this.queue
          .then(() => this.#flushMove())
          .catch((e) => console.warn('[input]', e.message));
      }
      return this.queue;
    }
    this.queue = this.queue
      .then(() => {
        this.#flushMove();
        this.#apply(ev, display);
      })
      .catch((e) => console.warn('[input]', e.message));
    return this.queue;
  }

  #flushMove() {
    const mv = this.pendingMove;
    if (!mv) {
      this.moveScheduled = false;
      return;
    }
    this.pendingMove = null;
    this.moveScheduled = false;
    const p = this.#toScreen(mv.x, mv.y, mv.display);
    if (p) libnut().moveMouse(p.x, p.y);
  }

  #apply(ev, display) {
    if (!ev || typeof ev.t !== 'string') return;
    const n = libnut();
    switch (ev.t) {
      case 'mm': {
        const p = this.#toScreen(ev.x, ev.y, display);
        if (p) n.moveMouse(p.x, p.y);
        return;
      }
      case 'md':
      case 'mu': {
        const b = BUTTONS[ev.b] ?? 'left';
        if (ev.t === 'md') this.heldButtons.add(b);
        else this.heldButtons.delete(b);
        n.mouseToggle(ev.t === 'md' ? 'down' : 'up', b);
        return;
      }
      case 'wh': {
        this.scrollAcc.y += clampNum(ev.dy, 5000);
        this.scrollAcc.x += clampNum(ev.dx, 5000);
        const ny = Math.trunc(this.scrollAcc.y / STEP);
        const nx = Math.trunc(this.scrollAcc.x / STEP);
        this.scrollAcc.y -= ny * STEP;
        this.scrollAcc.x -= nx * STEP;
        if (ny || nx) n.scrollMouse(nx, -ny);
        return;
      }
      case 'kd':
      case 'ku': {
        const key = libnutKey(ev.code);
        if (!key) return;
        if (ev.t === 'kd') this.heldKeys.add(key);
        else this.heldKeys.delete(key);
        n.keyToggle(key, ev.t === 'kd' ? 'down' : 'up', []);
        return;
      }
      case 'text': {
        const s = String(ev.s ?? '').slice(0, MAX_TEXT);
        if (s) n.typeString(s);
        return;
      }
      default:
    }
  }

  #toScreen(x, y, display) {
    if (!Number.isFinite(x) || !Number.isFinite(y) || !display) return null;
    const b = display.bounds;
    const dip = {
      x: b.x + Math.min(1, Math.max(0, x)) * (b.width - 1),
      y: b.y + Math.min(1, Math.max(0, y)) * (b.height - 1),
    };
    const p = process.platform === 'win32' ? getElectronScreen().dipToScreenPoint(dip) : dip;
    return { x: Math.round(p.x), y: Math.round(p.y) };
  }

  releaseAll() {
    this.queue = this.queue.then(() => {
      if (!lib) return;
      for (const k of this.heldKeys) {
        try {
          lib.keyToggle(k, 'up', []);
        } catch {
          /* ignore */
        }
      }
      for (const b of this.heldButtons) {
        try {
          lib.mouseToggle('up', b);
        } catch {
          /* ignore */
        }
      }
      this.heldKeys.clear();
      this.heldButtons.clear();
    });
    return this.queue;
  }
}
