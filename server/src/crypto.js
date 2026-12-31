import crypto from 'node:crypto';
import { promisify } from 'node:util';

const scrypt = promisify(crypto.scrypt);
const SCRYPT = { N: 16384, r: 8, p: 1, keylen: 64 };
const b64u = (buf) => Buffer.from(buf).toString('base64url');

// ---------- Passwords ----------
export async function hashPassword(password) {
  const salt = crypto.randomBytes(16);
  const hash = await scrypt(password.normalize('NFKC'), salt, SCRYPT.keylen, {
    N: SCRYPT.N,
    r: SCRYPT.r,
    p: SCRYPT.p,
    maxmem: 64 * 1024 * 1024,
  });
  return ['scrypt', SCRYPT.N, SCRYPT.r, SCRYPT.p, b64u(salt), b64u(hash)].join('$');
}

export async function verifyPassword(password, stored) {
  const [alg, N, r, p, salt, hash] = String(stored).split('$');
  if (alg !== 'scrypt') return false;
  const expected = Buffer.from(hash, 'base64url');
  const actual = await scrypt(password.normalize('NFKC'), Buffer.from(salt, 'base64url'), expected.length, {
    N: Number(N),
    r: Number(r),
    p: Number(p),
    maxmem: 64 * 1024 * 1024,
  });
  return actual.length === expected.length && crypto.timingSafeEqual(actual, expected);
}

export const DUMMY_HASH = `scrypt$16384$8$1$AAAAAAAAAAAAAAAAAAAAAA$${b64u(Buffer.alloc(64))}`;

// ---------- AES-256-GCM sealing ----------
export function makeSealer(dataKey) {
  const key = crypto.createHash('sha256').update(String(dataKey)).digest();
  return {
    seal(plain) {
      const iv = crypto.randomBytes(12);
      const cipher = crypto.createCipheriv('aes-256-gcm', key, iv);
      const enc = Buffer.concat([cipher.update(String(plain), 'utf8'), cipher.final()]);
      return ['v1', b64u(iv), b64u(cipher.getAuthTag()), b64u(enc)].join('.');
    },
    open(sealed) {
      const [v, iv, tag, enc] = String(sealed).split('.');
      if (v !== 'v1') throw new Error('Unknown sealed payload version');
      const decipher = crypto.createDecipheriv('aes-256-gcm', key, Buffer.from(iv, 'base64url'));
      decipher.setAuthTag(Buffer.from(tag, 'base64url'));
      return Buffer.concat([decipher.update(Buffer.from(enc, 'base64url')), decipher.final()]).toString('utf8');
    },
  };
}

// ---------- TOTP (RFC 6238, SHA-1, 6 digits, 30s) ----------
const B32 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';
export function base32Encode(buf) {
  let bits = 0;
  let value = 0;
  let out = '';
  for (const byte of buf) {
    value = (value << 8) | byte;
    bits += 8;
    while (bits >= 5) {
      out += B32[(value >>> (bits - 5)) & 31];
      bits -= 5;
    }
  }
  if (bits > 0) out += B32[(value << (5 - bits)) & 31];
  return out;
}

export function base32Decode(str) {
  const clean = String(str).toUpperCase().replace(/[^A-Z2-7]/g, '');
  let bits = 0;
  let value = 0;
  const out = [];
  for (const ch of clean) {
    value = (value << 5) | B32.indexOf(ch);
    bits += 5;
    if (bits >= 8) {
      out.push((value >>> (bits - 8)) & 255);
      bits -= 8;
    }
  }
  return Buffer.from(out);
}

export function totpAt(secretB32, counter) {
  const msg = Buffer.alloc(8);
  msg.writeBigUInt64BE(BigInt(counter));
  const digest = crypto.createHmac('sha1', base32Decode(secretB32)).update(msg).digest();
  const offset = digest[digest.length - 1] & 15;
  const num =
    ((digest[offset] & 127) << 24) |
    (digest[offset + 1] << 16) |
    (digest[offset + 2] << 8) |
    digest[offset + 3];
  return String(num % 1e6).padStart(6, '0');
}

export function matchTotp(secretB32, code, at = Date.now()) {
  const c = String(code || '').replace(/\s/g, '');
  if (!/^\d{6}$/.test(c)) return null;
  const step = Math.floor(at / 30000);
  for (const delta of [0, -1, 1]) {
    const expected = totpAt(secretB32, step + delta);
    if (crypto.timingSafeEqual(Buffer.from(expected), Buffer.from(c))) return step + delta;
  }
  return null;
}

export const newTotpSecret = () => base32Encode(crypto.randomBytes(20));

// ---------- Ed25519 Device Identities ----------
export function isValidPublicKey(b64) {
  try {
    return typeof b64 === 'string' && /^[A-Za-z0-9_-]{43}$/.test(b64) && Buffer.from(b64, 'base64url').length === 32;
  } catch {
    return false;
  }
}

export function verifyEd25519(publicKeyB64u, message, signatureB64u) {
  try {
    const key = crypto.createPublicKey({ key: { kty: 'OKP', crv: 'Ed25519', x: publicKeyB64u }, format: 'jwk' });
    const sig = Buffer.from(String(signatureB64u), 'base64url');
    if (sig.length !== 64) return false;
    return crypto.verify(null, Buffer.from(message, 'utf8'), key, sig);
  } catch {
    return false;
  }
}

export const endorsementMessage = (deviceId, publicKey) => `helmlink/endorse/v1|${deviceId}|${publicKey}`;

export function pairCode(publicKeyB64u) {
  const h = crypto.createHash('sha256').update(Buffer.from(publicKeyB64u, 'base64url')).digest();
  const s = String(h.readUInt32BE(0) % 1e8).padStart(8, '0');
  return `${s.slice(0, 4)} ${s.slice(4)}`;
}

export const randomToken = (bytes = 32) => b64u(crypto.randomBytes(bytes));
export const sha256 = (s) => crypto.createHash('sha256').update(String(s)).digest('hex');

// ---------- HS256 JWT ----------
export function signJwt(payload, secret, ttlSeconds) {
  const now = Math.floor(Date.now() / 1000);
  const header = b64u(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));
  const body = b64u(JSON.stringify({ ...payload, iat: now, exp: now + ttlSeconds }));
  const sig = b64u(crypto.createHmac('sha256', secret).update(`${header}.${body}`).digest());
  return `${header}.${body}.${sig}`;
}

export function verifyJwt(token, secret) {
  const parts = String(token || '').split('.');
  if (parts.length !== 3) return null;
  const [header, body, sig] = parts;
  try {
    const h = JSON.parse(Buffer.from(header, 'base64url').toString());
    if (h.alg !== 'HS256') return null;
    const expected = crypto.createHmac('sha256', secret).update(`${header}.${body}`).digest();
    const given = Buffer.from(sig, 'base64url');
    if (given.length !== expected.length || !crypto.timingSafeEqual(given, expected)) return null;
    const payload = JSON.parse(Buffer.from(body, 'base64url').toString());
    if (typeof payload.exp !== 'number' || payload.exp < Math.floor(Date.now() / 1000)) return null;
    return payload;
  } catch {
    return null;
  }
}
