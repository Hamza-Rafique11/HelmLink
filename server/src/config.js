import crypto from 'node:crypto';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const parseList = (val, fallback = '') =>
  String(val ?? fallback)
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean);

export function loadConfig(env = process.env) {
  const cfg = {
    env: env.NODE_ENV || 'development',
    port: Number(env.PORT ?? 8080),
    host: env.HOST || '0.0.0.0',
    discoveryPort: Number(env.DISCOVERY_PORT ?? (env.NODE_ENV === 'test' ? 0 : 48080)),
    dbPath: env.DB_PATH || path.join(here, '..', 'data', 'helmlink.db'),
    webDir: env.WEB_DIR || path.join(here, '..', '..', 'web'),
    jwtSecret: env.JWT_SECRET || '',
    dataKey: env.DATA_KEY || '',
    allowSignup: env.ALLOW_SIGNUP !== 'false',
    trustProxy: env.TRUST_PROXY === 'true',
    maxDevicesPerUser: Number(env.MAX_DEVICES || 200),
    signupsPerHourPerIp: Number(env.SIGNUP_LIMIT || 10),
    apiRequestsPerMinute: Number(env.API_RATE_LIMIT || 300),
    recoveryDelayMs: Number(env.RECOVERY_DELAY_HOURS ?? 24) * 3600_000,
    historyMaxAgeMs: Number(env.HISTORY_DAYS || 90) * 86400_000,
    corsOrigins: parseList(env.CORS_ORIGINS, 'helmlink://app'),
    stunUrls: parseList(env.STUN_URLS, 'stun:stun.l.google.com:19302,stun:stun1.l.google.com:19302'),
    turn: {
      urls: parseList(env.TURN_URLS),
      secret: env.TURN_SECRET || '',
      ttl: Number(env.TURN_TTL || 4 * 3600),
    },
  };

  if (!cfg.jwtSecret) {
    if (cfg.env === 'production') throw new Error('JWT_SECRET must be set in production');
    cfg.jwtSecret = crypto.randomBytes(32).toString('hex');
    if (cfg.env !== 'test') {
      console.warn('[helmlink] JWT_SECRET not set; using ephemeral secret (sessions reset on restart)');
    }
  }
  if (cfg.jwtSecret.length < 32) throw new Error('JWT_SECRET must be at least 32 characters');

  if (!cfg.dataKey) {
    if (cfg.env === 'production') throw new Error('DATA_KEY must be set in production');
    cfg.dataKey = `${cfg.jwtSecret}:data`;
  }
  return cfg;
}
