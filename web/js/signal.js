// Signaling WebSocket client (or bridge to Electron main-process socket).
// Always authenticates via the first JSON frame ({ type: 'auth', token }), never via URL query string.

import { API_BASE } from './api.js';

export class Signal extends EventTarget {
  constructor(token) {
    super();
    this.token = token;
    this.ws = null;
    this.state = 'idle';
    this.retry = 0;
    this.closedByUser = false;
    this.hello = null;
  }

  connect() {
    this.closedByUser = false;
    const url = `${API_BASE.replace(/^http/, 'ws')}/ws`;
    this.#setState('connecting');
    const ws = new WebSocket(url);
    this.ws = ws;
    ws.onopen = () => ws.send(JSON.stringify({ type: 'auth', token: this.token }));
    ws.onmessage = (e) => {
      let msg;
      try {
        msg = JSON.parse(e.data);
      } catch {
        return;
      }
      if (msg.type === 'hello') {
        this.retry = 0;
        this.hello = msg;
        this.#setState('online');
      }
      this.dispatchEvent(new CustomEvent(msg.type, { detail: msg }));
      this.dispatchEvent(new CustomEvent('message', { detail: msg }));
    };
    ws.onclose = (e) => {
      if (this.ws !== ws) return;
      this.ws = null;
      if (e.code === 4003) return this.#setState('revoked');
      if (e.code === 4001) return this.#setState('unauthorized');
      if (e.code === 4002) return this.#setState('replaced');
      if (this.closedByUser) return this.#setState('idle');
      this.#setState('offline');
      const delay = Math.min(30_000, 500 * 2 ** this.retry++) * (0.75 + Math.random() / 2);
      this.reconnectTimer = setTimeout(() => this.connect(), delay);
    };
    clearInterval(this.pinger);
    this.pinger = setInterval(() => this.send({ type: 'ping', t: Date.now() }), 20_000);
  }

  #setState(s) {
    this.state = s;
    this.dispatchEvent(new CustomEvent('state', { detail: s }));
  }

  send(msg) {
    if (this.ws?.readyState === WebSocket.OPEN) {
      this.ws.send(JSON.stringify(msg));
      return true;
    }
    return false;
  }

  close() {
    this.closedByUser = true;
    clearTimeout(this.reconnectTimer);
    clearInterval(this.pinger);
    this.ws?.close(1000);
  }

  on(type, fn) {
    const h = (e) => fn(e.detail);
    this.addEventListener(type, h);
    return () => this.removeEventListener(type, h);
  }

  waitFor(pred, ms = 30_000) {
    return new Promise((resolve, reject) => {
      const off = this.on('message', (m) => {
        if (pred(m)) {
          clearTimeout(t);
          off();
          resolve(m);
        }
      });
      const t = setTimeout(() => {
        off();
        reject(new Error('timeout'));
      }, ms);
    });
  }
}

class NativeSignal extends EventTarget {
  constructor(bridge) {
    super();
    this.bridge = bridge;
    bridge.subscribe((kind, payload) => {
      if (kind === 'state') {
        this.dispatchEvent(new CustomEvent('state', { detail: payload }));
        return;
      }
      this.dispatchEvent(new CustomEvent(payload.type, { detail: payload }));
      this.dispatchEvent(new CustomEvent('message', { detail: payload }));
    });
  }
  get state() {
    return this.bridge.state();
  }
  get hello() {
    return this.bridge.hello();
  }
  connect() {}
  close() {}
  send(msg) {
    return this.bridge.send(msg);
  }
  on(type, fn) {
    const h = (e) => fn(e.detail);
    this.addEventListener(type, h);
    return () => this.removeEventListener(type, h);
  }
  waitFor(pred, ms = 30_000) {
    return Signal.prototype.waitFor.call(this, pred, ms);
  }
}

let nativeSignal;
export function createSignal(token) {
  const bridge = globalThis.helmlinkNative?.signalBridge;
  if (bridge) return (nativeSignal ??= new NativeSignal(bridge));
  return new Signal(token);
}
