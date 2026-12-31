// Local Host Security Policy (Fixes Audit Finding C-2).
//
// allowControl and requireApproval are authoritative ONLY from local encrypted
// storage. The signaling server's /api/devices response is treated as untrusted
// for host enforcement decisions: a compromised server cannot enable remote
// control or bypass the local approval prompt.

export const DEFAULT_POLICY = Object.freeze({
  allowControl: true,
  requireApproval: true, // Safe-by-default: require explicit approval on the host
});

export function createLocalPolicy(backingStore) {
  const KEY = 'desktop.policy';

  function get() {
    const saved = backingStore.get(KEY);
    return {
      allowControl: saved && typeof saved.allowControl === 'boolean' ? saved.allowControl : DEFAULT_POLICY.allowControl,
      requireApproval: saved && typeof saved.requireApproval === 'boolean' ? saved.requireApproval : DEFAULT_POLICY.requireApproval,
    };
  }

  function set(patch = {}) {
    const cur = get();
    const next = {
      allowControl: patch.allowControl !== undefined ? !!patch.allowControl : cur.allowControl,
      requireApproval: patch.requireApproval !== undefined ? !!patch.requireApproval : cur.requireApproval,
    };
    backingStore.set(KEY, next);
    return next;
  }

  return {
    get,
    set,
    // Strictly ignore any server-supplied device fields; evaluate local policy only.
    canAcceptIncoming: () => get().allowControl === true,
    mustPromptUser: () => get().requireApproval === true,
  };
}
