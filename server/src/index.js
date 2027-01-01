import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import fs from 'node:fs';
import { fileURLToPath } from 'node:url';
import express from 'express';
import QRCode from 'qrcode';
import { createLimiter } from './ratelimit.js';
import { loadConfig } from './config.js';
import { openDb } from './db.js';
import { createApi } from './api.js';
import { Hub } from './signaling.js';
import { makeSealer } from './crypto.js';
import { startDiscovery, getLocalMacAddresses, getTailscaleIp } from './discovery.js';

function isLoopbackIp(ip) {
  const s = String(ip || '');
  return s === '127.0.0.1' || s === '::1' || s === '::ffff:127.0.0.1';
}

// Strict CSP: zero third-party scripts, zero inline scripts, zero frames.
const CSP = [
  "default-src 'self'",
  "script-src 'self'",
  "style-src 'self'",
  "img-src 'self' data: blob:",
  "media-src 'self' blob:",
  "font-src 'self'",
  "connect-src 'self' ws: wss:",
  "frame-ancestors 'none'",
  "base-uri 'none'",
  "form-action 'self'",
].join('; ');

export function createServer(cfg = loadConfig()) {
  const db = openDb(cfg.dbPath);
  const hub = new Hub({ cfg, db });
  const app = express();
  app.disable('x-powered-by');
  if (cfg.trustProxy) app.set('trust proxy', 1);

  app.use((req, res, next) => {
    res.set({
      'X-Content-Type-Options': 'nosniff',
      'Referrer-Policy': 'no-referrer',
      'X-Frame-Options': 'DENY',
      'Permissions-Policy': 'camera=(), microphone=(), geolocation=(), clipboard-read=(self), clipboard-write=(self)',
      'Content-Security-Policy': CSP,
    });
    if (req.secure) res.set('Strict-Transport-Security', 'max-age=31536000; includeSubDomains');
    next();
  });

  app.use('/api', (req, res, next) => {
    const origin = req.get('origin');
    if (origin && cfg.corsOrigins.includes(origin)) {
      res.set({
        'Access-Control-Allow-Origin': origin,
        'Access-Control-Allow-Headers': 'Authorization, Content-Type',
        'Access-Control-Allow-Methods': 'GET, POST, PATCH, DELETE, OPTIONS',
        'Access-Control-Max-Age': '600',
        Vary: 'Origin',
      });
    }
    if (req.method === 'OPTIONS') return res.sendStatus(204);
    next();
  });

  app.get('/healthz', (_req, res) => {
    const tsIp = getTailscaleIp();
    res.json({
      ok: true,
      service: 'helmlink',
      version: '2.1.0',
      name: os.hostname(),
      macs: getLocalMacAddresses(),
      tailscaleIp: tsIp,
      tailscaleUrl: tsIp ? `http://${tsIp}:${cfg.port}` : null,
    });
  });

  // Local-only QR generator (loopback + rate-limited) so HelmLink Control Center
  // can display a scannable LAN URL for the Android app without exposing a DoS endpoint to the network.
  const qrLimiter = createLimiter({ windowMs: 60_000, max: 30 });
  app.get('/api/qr', async (req, res) => {
    if (!isLoopbackIp(req.socket.remoteAddress)) {
      return res.status(403).json({ error: 'loopback_only', message: 'QR endpoint is local-only' });
    }
    if (!qrLimiter.take(req.ip)) {
      return res.status(429).json({ error: 'rate_limited', message: 'Too many QR requests' });
    }
    const raw = String(req.query.url || '').trim();
    if (!/^https?:\/\/[^\s]{3,200}$/.test(raw)) return res.status(400).json({ error: 'invalid_url' });
    try {
      const png = await QRCode.toBuffer(raw, { width: 260, margin: 2, color: { dark: '#0B1118', light: '#FFFFFF' } });
      res.type('image/png').set('Cache-Control', 'no-store').send(png);
    } catch {
      res.status(500).json({ error: 'qr_failed' });
    }
  });

  const api = createApi({ cfg, db, hub, sealer: makeSealer(cfg.dataKey) });
  app.use('/api', api);

  if (fs.existsSync(cfg.webDir)) {
    app.use((req, res, next) => {
      if (req.path === '/test' || req.path.startsWith('/test/')) return res.status(404).end();
      next();
    });
    app.use(
      express.static(cfg.webDir, {
        extensions: ['html'],
        dotfiles: 'ignore',
        maxAge: 0,
        index: 'index.html',
        setHeaders: (res) => res.setHeader('Cache-Control', 'no-cache'),
      }),
    );
  }

  const server = http.createServer(app);
  hub.attach(server);
  const discovery = cfg.discoveryPort > 0 ? startDiscovery({ port: cfg.discoveryPort, serverPort: cfg.port }) : null;

  return {
    app,
    server,
    hub,
    db,
    cfg,
    listen: (port = cfg.port, host = cfg.host) =>
      new Promise((resolve) => server.listen(port, host, () => resolve(server.address()))),
    close: () =>
      new Promise((resolve) => {
        qrLimiter.stop();
        discovery?.close().catch(() => {});
        hub.close();
        api.close();
        server.close(() => {
          db.close();
          resolve();
        });
      }),
  };
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isMain) {
  const srv = createServer();
  srv.listen().then((addr) => console.log(`[helmlink] listening on http://${addr.address}:${addr.port}`));
  const stop = () => srv.close().then(() => process.exit(0));
  process.on('SIGINT', stop);
  process.on('SIGTERM', stop);
}
