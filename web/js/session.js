// End-to-end encrypted WebRTC session (ControllerSession & HostSession).
// Both sides sign their SDP DTLS fingerprints with their Ed25519 device key
// and verify the peer's signature against its pinned/verified key before
// accepting any media or data channel traffic.

import { handshakeMessage, verifySignature, linkCode } from './identity.js';

const CHUNK = 16 * 1024;
const HIGH_WATER = 1024 * 1024;
const RPC_TIMEOUT = 30_000;

export class SessionError extends Error {
  constructor(message, code) {
    super(message);
    this.code = code;
  }
}

function frame(xid, chunk) {
  const out = new Uint8Array(4 + chunk.byteLength);
  new DataView(out.buffer).setUint32(0, xid);
  out.set(chunk instanceof Uint8Array ? chunk : new Uint8Array(chunk), 4);
  return out;
}

function waitDrain(dc) {
  if (dc.bufferedAmount < HIGH_WATER) return Promise.resolve();
  return new Promise((resolve) => {
    const done = () => {
      dc.removeEventListener('bufferedamountlow', done);
      dc.removeEventListener('close', done);
      resolve();
    };
    dc.addEventListener('bufferedamountlow', done);
    dc.addEventListener('close', done);
  });
}

async function sendStream(dc, xid, size, read, onProgress) {
  dc.bufferedAmountLowThreshold = 256 * 1024;
  let off = 0;
  while (off < size) {
    if (dc.readyState !== 'open') throw new SessionError('Connection closed during transfer', 'closed');
    await waitDrain(dc);
    const chunk = await read(off, Math.min(CHUNK, size - off));
    if (!chunk || chunk.byteLength === 0) throw new SessionError('File ended early', 'short_read');
    dc.send(frame(xid, chunk));
    off += chunk.byteLength;
    onProgress?.(off, size);
  }
}

class Rpc {
  constructor(send) {
    this.send = send;
    this.next = 1;
    this.pending = new Map();
  }
  call(m, p = {}, timeout = RPC_TIMEOUT) {
    const id = this.next++;
    return new Promise((resolve, reject) => {
      const t = setTimeout(() => {
        this.pending.delete(id);
        reject(new SessionError(`${m} timed out`, 'timeout'));
      }, timeout);
      this.pending.set(id, { resolve, reject, t });
      this.send({ t: 'req', id, m, p });
    });
  }
  settle(msg) {
    const p = this.pending.get(msg.id);
    if (!p) return;
    clearTimeout(p.t);
    this.pending.delete(msg.id);
    msg.ok ? p.resolve(msg.r) : p.reject(new SessionError(msg.e || 'Request failed', 'remote'));
  }
  failAll(err) {
    for (const p of this.pending.values()) {
      clearTimeout(p.t);
      p.reject(err);
    }
    this.pending.clear();
  }
}

class Base extends EventTarget {
  constructor({ signal, identity, iceServers }) {
    super();
    this.signal = signal;
    this.identity = identity;
    this.iceServers = iceServers;
    this.pc = null;
    this.channels = {};
    this.pendingCandidates = [];
    this.remoteSet = false;
    this.closed = false;
    this.offSignal = [];
  }

  emit(type, detail) {
    this.dispatchEvent(new CustomEvent(type, { detail }));
  }
  on(type, fn) {
    const h = (e) => fn(e.detail);
    this.addEventListener(type, h);
    return () => this.removeEventListener(type, h);
  }

  makePc() {
    const pc = new RTCPeerConnection({ iceServers: this.iceServers });
    pc.onicecandidate = (e) => {
      if (e.candidate) {
        this.signal.send({ type: 'signal', sessionId: this.sessionId, data: { candidate: e.candidate.toJSON() } });
      }
    };
    pc.onconnectionstatechange = () => {
      this.emit('connection', pc.connectionState);
      if (pc.connectionState === 'failed') this.end('connection-failed');
    };
    pc.oniceconnectionstatechange = () => {
      this.emit('ice', pc.iceConnectionState);
    };
    this.pc = pc;
    return pc;
  }

  async addCandidate(c) {
    if (!this.remoteSet) {
      this.pendingCandidates.push(c);
      return;
    }
    try {
      await this.pc.addIceCandidate(c);
    } catch {
      /* stale candidate */
    }
  }

  async flushCandidates() {
    this.remoteSet = true;
    for (const c of this.pendingCandidates.splice(0)) await this.addCandidate(c);
  }

  sendCtl(obj) {
    const dc = this.channels.ctl;
    if (dc?.readyState === 'open') dc.send(JSON.stringify(obj));
  }

  listenSignals() {
    this.offSignal.push(
      this.signal.on('signal', (m) => {
        if (m.sessionId === this.sessionId) this.onSignal(m.data);
      }),
    );
    this.offSignal.push(
      this.signal.on('session.end', (m) => {
        if (m.sessionId === this.sessionId) this.end(m.reason || 'ended', { remote: true });
      }),
    );
  }

  async verifyPeer(role, sdp, sig) {
    const msg = handshakeMessage(this.sessionId, role, sdp);
    let ok = false;
    let detail = '';
    if (!sig) {
      detail = `missing ${role} signature`;
    } else if (!this.peerKey) {
      detail = `missing peerKey for ${role}`;
    } else {
      try {
        ok = await verifySignature(this.peerKey, msg, sig);
        if (!ok) detail = `${role} Ed25519 verify returned false (key=${this.peerKey.slice(0, 8)}…, fp=${msg.split('|')[3].slice(0, 24)}…)`;
      } catch (err) {
        detail = `${role} verify threw: ${err?.message || err}`;
      }
    }
    if (!ok) {
      this.lastSecurityDetail = detail;
      console.warn('[helmlink] verifyPeer failed:', detail);
      const shortCode = !sig ? 'no-sig' : !this.peerKey ? 'no-key' : 'bad-sig';
      this.end(`security-check-failed:${role}:${shortCode}`.slice(0, 64));
      throw new SessionError(`Security check failed (${detail}). Session terminated.`, 'security');
    }
  }

  async stats() {
    if (!this.pc) return null;
    const report = await this.pc.getStats();
    const out = { rtt: null, fps: null, kbps: null, relay: false, codec: null };
    let pairId;
    report.forEach((s) => {
      if (s.type === 'transport' && s.selectedCandidatePairId) pairId = s.selectedCandidatePairId;
    });
    report.forEach((s) => {
      if (s.type === 'candidate-pair' && (s.id === pairId || (!pairId && s.nominated && s.state === 'succeeded'))) {
        if (s.currentRoundTripTime != null) out.rtt = Math.round(s.currentRoundTripTime * 1000);
        const local = report.get(s.localCandidateId);
        const remote = report.get(s.remoteCandidateId);
        out.relay = local?.candidateType === 'relay' || remote?.candidateType === 'relay';
      }
      if (s.type === 'inbound-rtp' && s.kind === 'video') {
        out.fps = s.framesPerSecond ?? null;
        if (this._lastIn && s.bytesReceived != null) {
          const dt = (s.timestamp - this._lastIn.t) / 1000;
          if (dt > 0) out.kbps = Math.round(((s.bytesReceived - this._lastIn.b) * 8) / dt / 1000);
        }
        this._lastIn = { t: s.timestamp, b: s.bytesReceived };
        const codec = report.get(s.codecId);
        out.codec = codec?.mimeType?.split('/')[1] ?? null;
      }
    });
    return out;
  }

  end(reason = 'ended', { remote = false } = {}) {
    if (this.closed) return;
    this.closed = true;
    if (!remote) this.signal.send({ type: 'session.end', sessionId: this.sessionId, reason });
    this.offSignal.forEach((f) => f());
    this.rpc?.failAll(new SessionError('Session ended', 'closed'));
    try {
      this.pc?.close();
    } catch {
      /* ignore */
    }
    this.emit('end', reason);
  }
}

export class ControllerSession extends Base {
  constructor({ signal, identity, iceServers, target, peerKey, mode = 'control' }) {
    super({ signal, identity, iceServers });
    this.target = target;
    this.peerKey = peerKey;
    this.mode = mode;
    this.hostInfo = null;
    this.downloads = new Map();
    this.rpc = new Rpc((o) => this.sendCtl(o));
  }

  async start() {
    const ref = Math.random().toString(36).slice(2);
    const sent = this.signal.send({ type: 'session.request', to: this.target.id, mode: this.mode, ref });
    if (!sent) throw new SessionError('Not connected to the HelmLink server', 'offline');
    this.emit('status', 'requesting');

    const first = await this.signal
      .waitFor((m) => m.ref === ref && (m.type === 'session.pending' || m.type === 'session.rejected'), 15_000)
      .catch(() => {
        throw new SessionError('Server did not respond in time.', 'server-timeout');
      });
    if (first.type === 'session.rejected') throw new SessionError(first.message || rejectText(first.reason), first.reason);
    this.sessionId = first.sessionId;
    this.emit('status', this.target.requireApproval ? 'awaiting-approval' : 'waiting');

    this.listenSignals();
    const decided = await this.signal
      .waitFor(
        (m) =>
          m.sessionId === this.sessionId &&
          (m.type === 'session.accepted' || m.type === 'session.rejected' || m.type === 'session.end'),
        60_000,
      )
      .catch(() => ({ type: 'session.rejected', reason: 'timeout' }));
    if (decided.type !== 'session.accepted') {
      this.end(decided.reason || 'rejected', { remote: true });
      throw new SessionError(rejectText(decided.reason), decided.reason);
    }
    this.emit('status', 'connecting');

    const pc = this.makePc();
    pc.ontrack = (e) => {
      if (e.receiver) {
        if ('playoutDelayHint' in e.receiver) e.receiver.playoutDelayHint = 0;
        if ('jitterBufferTarget' in e.receiver) e.receiver.jitterBufferTarget = 0;
      }
      const stream = e.streams[0] || new MediaStream([e.track]);
      this.stream = stream;
      this.emit('stream', stream);
    };
    pc.ondatachannel = (e) => this.#bindChannel(e.channel);

    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        if (!this.hostInfo && !this.closed) this.end('connect-timeout');
      }, 45_000);
      const offEnd = this.on('end', (r) => {
        clearTimeout(timer);
        offReady();
        reject(new SessionError(rejectText(r), r));
      });
      const offReady = this.on('ready', () => {
        clearTimeout(timer);
        offEnd();
        offReady();
        resolve(this);
      });
    });
  }

  async onSignal(data) {
    try {
      if (data.sdp?.type === 'offer') {
        await this.verifyPeer('offer', data.sdp.sdp, data.sig);
        await this.pc.setRemoteDescription(data.sdp);
        await this.flushCandidates();
        const answer = await this.pc.createAnswer();
        await this.pc.setLocalDescription(answer);
        const sdp = this.pc.localDescription.sdp;
        const sig = await this.identity.sign(handshakeMessage(this.sessionId, 'answer', sdp));
        this.signal.send({ type: 'signal', sessionId: this.sessionId, data: { sdp: { type: 'answer', sdp }, sig } });
        this.linkCode = await linkCode(data.sdp.sdp, sdp);
        this.emit('verified', { linkCode: this.linkCode });
      } else if (data.candidate) {
        await this.addCandidate(data.candidate);
      }
    } catch (e) {
      this.emit('error', e);
    }
  }

  #bindChannel(dc) {
    dc.binaryType = 'arraybuffer';
    this.channels[dc.label] = dc;
    if (dc.label === 'ctl') {
      dc.onmessage = (e) => {
        let m;
        try {
          m = JSON.parse(e.data);
        } catch {
          return;
        }
        if (m.t === 'hello') {
          this.hostInfo = m;
          this.emit('hello', m);
          this.#maybeReady();
        } else if (m.t === 'res') this.rpc.settle(m);
        else if (m.t === 'evt') this.emit(m.e, m.r);
      };
    }
    if (dc.label === 'file') dc.onmessage = (e) => this.#onFileFrame(e.data);
    dc.onopen = () => this.#maybeReady();
    if (dc.readyState === 'open') this.#maybeReady();
    dc.onclose = () => {
      if (!this.closed && dc.label === 'ctl') this.end('channel-closed', { remote: true });
    };
  }

  #maybeReady() {
    const ok = ['ctl', 'input', 'file'].every((l) => this.channels[l]?.readyState === 'open');
    if (ok && this.hostInfo && !this.ready) {
      this.ready = true;
      this.emit('ready', this.hostInfo);
    }
  }

  call(m, p, timeout) {
    return this.rpc.call(m, p, timeout);
  }

  input(ev) {
    const dc = this.channels.input;
    if (dc?.readyState === 'open') dc.send(JSON.stringify(ev));
  }

  async download(path, onProgress) {
    const meta = await this.call('fs.download', { path });
    return new Promise((resolve, reject) => {
      const offErr = this.on('fx.error', (r) => {
        if (r?.xid === meta.xid && this.downloads.has(meta.xid)) {
          offErr();
          this.downloads.delete(meta.xid);
          reject(new SessionError(r.e || 'Download failed', 'remote'));
        }
      });
      this.downloads.set(meta.xid, { meta, parts: [], got: 0, resolve, reject, onProgress, offErr });
      if (meta.size === 0) this.#finishDownload(meta.xid);
    });
  }

  #onFileFrame(buf) {
    const xid = new DataView(buf).getUint32(0);
    const d = this.downloads.get(xid);
    if (!d) return;
    const chunk = new Uint8Array(buf, 4);
    d.parts.push(chunk.slice());
    d.got += chunk.byteLength;
    d.onProgress?.(d.got, d.meta.size);
    if (d.got >= d.meta.size) this.#finishDownload(xid);
  }

  #finishDownload(xid) {
    const d = this.downloads.get(xid);
    if (!d) return;
    d.offErr?.();
    this.downloads.delete(xid);
    d.resolve({ name: d.meta.name, blob: new Blob(d.parts) });
  }

  end(reason, opts) {
    for (const d of this.downloads.values()) {
      d.offErr?.();
      d.reject(new SessionError('Session ended during download', 'closed'));
    }
    this.downloads.clear();
    super.end(reason, opts);
  }

  async upload(dir, file, onProgress) {
    const { xid } = await this.call('fs.upload', { dir, name: file.name, size: file.size });
    const saved = new Promise((resolve, reject) => {
      const offOk = this.on('fx.saved', (r) => {
        if (r?.xid === xid) {
          offOk();
          offErr();
          resolve(r);
        }
      });
      const offErr = this.on('fx.error', (r) => {
        if (r?.xid === xid) {
          offOk();
          offErr();
          reject(new SessionError(r.e, 'remote'));
        }
      });
    });
    await sendStream(
      this.channels.file,
      xid,
      file.size,
      async (off, len) => new Uint8Array(await file.slice(off, off + len).arrayBuffer()),
      onProgress,
    );
    return saved;
  }
}

export function rejectText(reason) {
  if (typeof reason === 'string' && reason.startsWith('security-check-failed:')) {
    return `Security check failed: device identity could not be verified (${reason.slice('security-check-failed:'.length)}).`;
  }
  return (
    {
      declined: 'The request was declined on the host device.',
      timeout: 'No response on the host device.',
      offline: 'That device is offline.',
      disabled: 'Remote access is turned off locally on that device.',
      untrusted_source: 'Approve this device from a trusted device first.',
      untrusted_target: 'That device is still awaiting approval.',
      not_host: 'That device cannot host remote sessions.',
      busy: 'Too many pending requests on that device.',
      'peer-disconnected': 'The remote device disconnected.',
      'connection-failed': 'Peer-to-peer connection failed. Configure a TURN relay for strict NATs.',
      'connect-timeout': 'Timed out establishing encrypted WebRTC link.',
      'security-check-failed': 'Security check failed: device identity could not be verified.',
      'channel-closed': 'The session closed.',
      'host-stopped': 'The session was ended on the host device.',
      'screen-capture-failed': 'The host could not capture its screen.',
      ended: 'Session ended.',
    }[reason] || `Session ended (${reason}).`
  );
}

const VIEW_SAFE = new Set(['quality.set', 'screen.list']);

export class HostSession extends Base {
  constructor({ signal, identity, iceServers, sessionId, peer, peerKey, stream, handlers, mode = 'control' }) {
    super({ signal, identity, iceServers });
    this.sessionId = sessionId;
    this.peer = peer;
    this.peerKey = peerKey;
    this.stream = stream;
    this.handlers = handlers;
    this.mode = mode;
    this.nextXid = 1;
    this.uploads = new Map();
  }

  async start() {
    this.listenSignals();
    const pc = this.makePc();
    const vTrack = this.stream.getVideoTracks()[0];
    if (vTrack && 'contentHint' in vTrack) vTrack.contentHint = 'motion';
    this.sender = pc.addTrack(vTrack, this.stream);
    this.#preferCodecs();
    for (const label of ['ctl', 'input', 'file']) {
      const dc = pc.createDataChannel(label, { ordered: true });
      dc.binaryType = 'arraybuffer';
      this.channels[label] = dc;
    }
    this.channels.ctl.onopen = async () => {
      try {
        this.sendCtl({ t: 'hello', ...(await this.handlers.hello()) });
      } catch (e) {
        console.warn('[helmlink] host hello failed:', e?.message || e);
      }
    };
    this.channels.ctl.onmessage = (e) => this.#onCtl(e.data);
    this.channels.input.onmessage = (e) => {
      if (this.mode !== 'control') return;
      let ev;
      try {
        ev = JSON.parse(e.data);
      } catch {
        return;
      }
      this.handlers.input(ev);
    };
    this.channels.file.onmessage = (e) => this.#onFileFrame(e.data);
    this.channels.ctl.onclose = () => {
      if (!this.closed) this.end('channel-closed', { remote: true });
    };

    const offer = await pc.createOffer();
    await pc.setLocalDescription(offer);
    const sdp = pc.localDescription.sdp;
    this.offerSdp = sdp;
    const sig = await this.identity.sign(handshakeMessage(this.sessionId, 'offer', sdp));
    this.signal.send({ type: 'signal', sessionId: this.sessionId, data: { sdp: { type: 'offer', sdp }, sig } });
    // Default to Adaptive Ultra-Smooth 720p @ 60 fps (1.5x downscale from 1080p capture).
    this.setQuality({ maxBitrate: 3_500_000, maxFps: 60, scaleDown: 1.5 });
  }

  #preferCodecs() {
    const tr = this.pc.getTransceivers().find((t) => t.sender === this.sender);
    const caps = RTCRtpSender.getCapabilities?.('video');
    if (!tr?.setCodecPreferences || !caps) return;
    const order = ['video/H264', 'video/VP8', 'video/VP9', 'video/AV1'];
    const sorted = [...caps.codecs].sort((a, b) => {
      const ia = order.indexOf(a.mimeType);
      const ib = order.indexOf(b.mimeType);
      return (ia < 0 ? 99 : ia) - (ib < 0 ? 99 : ib);
    });
    try {
      tr.setCodecPreferences(sorted);
    } catch {
      /* keep defaults */
    }
  }

  async onSignal(data) {
    try {
      if (data.sdp?.type === 'answer') {
        await this.verifyPeer('answer', data.sdp.sdp, data.sig);
        await this.pc.setRemoteDescription(data.sdp);
        await this.flushCandidates();
        this.linkCode = await linkCode(this.offerSdp, data.sdp.sdp);
        this.emit('verified', { linkCode: this.linkCode });
      } else if (data.candidate) {
        await this.addCandidate(data.candidate);
      }
    } catch (e) {
      this.emit('error', e);
    }
  }

  async setQuality({ maxBitrate, maxFps, scaleDown }) {
    const params = this.sender.getParameters();
    if (!params.encodings?.length) params.encodings = [{}];
    if (maxBitrate) params.encodings[0].maxBitrate = maxBitrate;
    if (maxFps) params.encodings[0].maxFramerate = maxFps;
    if (scaleDown != null) params.encodings[0].scaleResolutionDownBy = Math.max(1, Number(scaleDown) || 1);
    params.encodings[0].networkPriority = 'high';
    params.encodings[0].priority = 'high';
    params.degradationPreference = 'maintain-framerate';
    const vTrack = this.stream?.getVideoTracks?.()[0];
    if (vTrack && 'contentHint' in vTrack && maxBitrate) {
      vTrack.contentHint = maxBitrate >= 7_000_000 ? 'detail' : 'motion';
    }
    try {
      await this.sender.setParameters(params);
    } catch {
      /* optional fields */
    }
  }

  async replaceStream(stream, info) {
    const old = this.stream;
    this.stream = stream;
    await this.sender.replaceTrack(stream.getVideoTracks()[0]);
    old?.getTracks().forEach((t) => t.stop());
    if (info) this.sendCtl({ t: 'evt', e: 'screen', r: info });
  }

  async #onCtl(data) {
    let m;
    try {
      m = JSON.parse(data);
    } catch {
      return;
    }
    if (m.t !== 'req') return;
    const reply = (ok, r, e) => this.sendCtl({ t: 'res', id: m.id, ok, r, e });
    try {
      if (this.mode !== 'control' && !VIEW_SAFE.has(m.m)) throw new Error('This is a view-only session');
      if (m.m === 'quality.set') {
        await this.setQuality(m.p || {});
        return reply(true, {});
      }
      if (m.m === 'fs.download') return reply(true, await this.#startDownload(m.p?.path));
      if (m.m === 'fs.upload') return reply(true, await this.#startUpload(m.p || {}));
      reply(true, await this.handlers.rpc(m.m, m.p || {}, this));
    } catch (e) {
      reply(false, undefined, e?.message || String(e));
    }
  }

  async #startDownload(path) {
    const src = await this.handlers.openRead(path);
    const xid = this.nextXid++;
    queueMicrotask(async () => {
      try {
        await sendStream(this.channels.file, xid, src.size, src.read);
      } catch (e) {
        this.sendCtl({ t: 'evt', e: 'fx.error', r: { xid, e: e.message } });
      } finally {
        src.close?.();
      }
    });
    return { xid, name: src.name, size: src.size };
  }

  async #startUpload({ dir, name, size }) {
    if (!name || typeof size !== 'number' || size < 0) throw new Error('Invalid upload request');
    const dest = await this.handlers.openWrite(dir, name, size);
    const xid = this.nextXid++;
    const u = { dest, size, got: 0, chain: Promise.resolve() };
    this.uploads.set(xid, u);
    if (size === 0) this.#finishUpload(xid);
    return { xid };
  }

  #onFileFrame(buf) {
    if (buf.byteLength < 4) return;
    const xid = new DataView(buf).getUint32(0);
    const u = this.uploads.get(xid);
    if (!u || u.failed) return;
    const chunk = new Uint8Array(buf.slice(4));
    if (u.got + chunk.byteLength > u.size) {
      u.failed = true;
      this.uploads.delete(xid);
      u.dest.abort?.();
      this.sendCtl({ t: 'evt', e: 'fx.error', r: { xid, e: 'Upload exceeded declared size' } });
      return;
    }
    u.got += chunk.byteLength;
    u.chain = u.chain.then(() => u.dest.write(chunk)).catch((e) => {
      if (u.failed) return;
      u.failed = true;
      this.uploads.delete(xid);
      u.dest.abort?.();
      this.sendCtl({ t: 'evt', e: 'fx.error', r: { xid, e: e?.message || 'Write failed' } });
    });
    if (u.got >= u.size) this.#finishUpload(xid);
  }

  #finishUpload(xid) {
    const u = this.uploads.get(xid);
    if (!u) return;
    this.uploads.delete(xid);
    u.chain
      .then(() => u.dest.close())
      .then((path) => this.sendCtl({ t: 'evt', e: 'fx.saved', r: { xid, path } }))
      .catch((e) => {
        u.dest.abort?.();
        this.sendCtl({ t: 'evt', e: 'fx.error', r: { xid, e: e.message } });
      });
  }

  end(reason, opts) {
    for (const u of this.uploads.values()) u.dest.abort?.();
    this.uploads.clear();
    super.end(reason, opts);
  }
}
