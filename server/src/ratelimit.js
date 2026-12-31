export function createLimiter({ windowMs, max }) {
  const hits = new Map();
  const timer = setInterval(() => {
    const cutoff = Date.now() - windowMs;
    for (const [k, v] of hits) {
      if (v.start < cutoff) hits.delete(k);
    }
  }, windowMs).unref();

  return {
    take(key) {
      const now = Date.now();
      const entry = hits.get(key);
      if (!entry || now - entry.start >= windowMs) {
        hits.set(key, { start: now, n: 1 });
        return true;
      }
      entry.n += 1;
      return entry.n <= max;
    },
    reset: (key) => hits.delete(key),
    stop: () => clearInterval(timer),
  };
}
