import crypto from 'node:crypto';

export function iceServersFor(cfg, identity, { turn = true } = {}) {
  const servers = [];
  if (cfg.stunUrls.length) servers.push({ urls: cfg.stunUrls });
  if (turn && cfg.turn.secret && cfg.turn.urls.length) {
    const expiry = Math.floor(Date.now() / 1000) + cfg.turn.ttl;
    const username = `${expiry}:${identity}`;
    const credential = crypto.createHmac('sha1', cfg.turn.secret).update(username).digest('base64');
    servers.push({ urls: cfg.turn.urls, username, credential });
  }
  return servers;
}
