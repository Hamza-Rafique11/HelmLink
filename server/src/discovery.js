import dgram from 'node:dgram';
import os from 'node:os';
import { createLimiter } from './ratelimit.js';

const MAGIC = 'HELMLINK_DISCOVER_V1';
const ZERO_MAC = '00:00:00:00:00:00';

export function getLocalMacAddresses() {
  const macs = new Set();
  const ifaces = os.networkInterfaces();
  for (const list of Object.values(ifaces)) {
    for (const info of list || []) {
      if (info.internal) continue;
      if (info.family !== 'IPv4' && info.family !== 4) continue;
      const mac = String(info.mac || '').trim().toLowerCase();
      if (!mac || mac === ZERO_MAC) continue;
      macs.add(mac);
    }
  }
  return [...macs];
}

export function getTailscaleIp() {
  const ifaces = os.networkInterfaces();
  for (const [name, list] of Object.entries(ifaces)) {
    const isTsName = /tailscale/i.test(name);
    for (const info of list || []) {
      if (info.internal) continue;
      if (info.family !== 'IPv4' && info.family !== 4) continue;
      const ip = String(info.address || '').trim();
      const parts = ip.split('.').map(Number);
      const isCgnat = parts.length === 4 && parts[0] === 100 && parts[1] >= 64 && parts[1] <= 127;
      if (isTsName || isCgnat) return ip;
    }
  }
  return null;
}

export function startDiscovery({
  port = 48080,
  serverPort = 8080,
  hostName = os.hostname(),
  version = '2.1.0',
} = {}) {
  const socket = dgram.createSocket({ type: 'udp4', reuseAddr: true });
  const limiter = createLimiter({ windowMs: 10_000, max: 10 });

  socket.on('error', (err) => {
    console.warn('[helmlink] LAN discovery warning:', err?.message || err);
  });

  socket.on('message', (msg, rinfo) => {
    if (msg.length > 64) return;
    const text = msg.toString('utf8').trim();
    if (!text.startsWith(MAGIC)) return;
    if (!limiter.take(rinfo.address)) return;

    const tsIp = getTailscaleIp();
    const payload = Buffer.from(
      JSON.stringify({
        service: 'helmlink',
        version,
        name: hostName,
        port: serverPort,
        macs: getLocalMacAddresses(),
        tailscaleIp: tsIp,
        tailscaleUrl: tsIp ? `http://${tsIp}:${serverPort}` : null,
      }),
      'utf8',
    );
    socket.send(payload, rinfo.port, rinfo.address, () => {});
  });

  try {
    socket.bind(port, '0.0.0.0');
  } catch (err) {
    console.warn('[helmlink] Could not bind LAN discovery UDP socket:', err?.message || err);
  }

  return {
    address: () => {
      try {
        return socket.address();
      } catch {
        return null;
      }
    },
    close: () =>
      new Promise((resolve) => {
        limiter.stop();
        try {
          socket.close(() => resolve());
        } catch {
          resolve();
        }
      }),
  };
}
