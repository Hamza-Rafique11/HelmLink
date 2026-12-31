import { HostSession } from '../js/session.js';
import { createTrust } from '../js/trust.js';
import { createSignal } from '../js/signal.js';

const N = window.helmlinkNative;
const H = N.host;

async function captureScreen(display) {
  return navigator.mediaDevices.getDisplayMedia({
    audio: false,
    video: { width: { max: display.w }, height: { max: display.h }, frameRate: { ideal: 30, max: 60 } },
  });
}

async function run() {
  const init = await H.init();
  const signal = createSignal();

  // Verify controller's Ed25519 key strictly against local root-locked pins & endorsement chain.
  let peerKey;
  try {
    peerKey = await createTrust().keyFor(init.peer.id, init.roster);
  } catch (e) {
    console.warn('Rejecting incoming session:', e.message);
    H.ended('security-check-failed');
    return;
  }

  // Only prompt / accept after peer's identity cryptographically verifies.
  if (!(await H.ready())) return;

  let stream;
  try {
    stream = await captureScreen(init.display);
  } catch (e) {
    console.warn('Screen capture failed:', e?.name, e?.message);
    H.ended('screen-capture-failed');
    return;
  }

  const session = new HostSession({
    signal,
    identity: N.identity,
    iceServers: init.iceServers,
    sessionId: init.sessionId,
    peer: init.peer,
    peerKey,
    stream,
    mode: init.mode,
    handlers: {
      hello: () => H.hello(),
      input: (ev) => H.input(ev),
      rpc: async (method, params) => {
        if (method === 'screen.select') {
          const r = await H.selectScreen(params.id);
          await session.replaceStream(await captureScreen(r.info), r.info);
          return r.info;
        }
        return H.rpc(method, params);
      },
      openRead: async (path) => {
        const f = await H.openRead(path);
        return { name: f.name, size: f.size, read: (off, len) => H.read(f.id, off, len), close: () => H.closeFile(f.id) };
      },
      openWrite: async (dir, name, size) => {
        const f = await H.openWrite(dir, name, size);
        return { write: (chunk) => H.write(f.id, chunk), close: () => H.commit(f.id), abort: () => H.closeFile(f.id) };
      },
    },
  });

  session.on('verified', ({ linkCode }) => H.verified(linkCode));
  session.on('end', (reason) => H.ended(reason));
  session.on('error', (e) => console.warn('Session error:', e.message));
  await session.start();
}

run().catch((e) => {
  console.error(e);
  H.ended('host-error');
});
