import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { createLocalPolicy } from '../src/policy.js';
import { cleanName, FileHandles, assertSafeToOpen } from '../src/host/files.js';
import { libnutKey } from '../src/host/keymap.js';
import { InputInjector } from '../src/host/input.js';

function memStore() {
  const m = new Map();
  return {
    get: (k) => (m.has(k) ? m.get(k) : null),
    set: (k, v) => (v == null ? m.delete(k) : m.set(k, v)),
  };
}

test('Hardened C-2: local host policy defaults to requireApproval=true and cannot be bypassed by server values', () => {
  const policy = createLocalPolicy(memStore());
  assert.deepEqual(policy.get(), { allowControl: true, requireApproval: true });
  assert.equal(policy.canAcceptIncoming(), true);
  assert.equal(policy.mustPromptUser(), true);

  // User turns off remote access locally
  policy.set({ allowControl: false });
  assert.equal(policy.canAcceptIncoming(), false);
  // Policy evaluates strictly from local store regardless of any external/server state
  assert.equal(policy.get().allowControl, false);
});

test('Hardened M-2: assertSafeToOpen blocks dangerous executables and scripts while allowing documents', () => {
  for (const bad of ['payload.exe', 'script.ps1', 'run.bat', 'cmd.cmd', 'drop.vbs', 'setup.msi', 'evil.sh', 'noext']) {
    assert.throws(() => assertSafeToOpen(bad), /blocked/i);
  }
  assert.ok(assertSafeToOpen('report.pdf').endsWith('report.pdf'));
  assert.ok(assertSafeToOpen('notes.txt').endsWith('notes.txt'));
  assert.ok(assertSafeToOpen('photo.png').endsWith('photo.png'));
});

test('cleanName sanitizes traversal, control characters, and Windows reserved device names', () => {
  assert.equal(cleanName('../../etc/passwd'), 'passwd');
  assert.equal(cleanName('...hidden.txt'), 'hidden.txt');
  assert.match(cleanName('CON.txt'), /^file-\d+$/);
  assert.equal(cleanName('hello:world?.pdf'), 'hello_world_.pdf');
});

test('FileHandles isolates transfers per session and prevents overwriting existing files', async () => {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'helmlink-test-'));
  const fh = new FileHandles();
  try {
    const w1 = await fh.openWrite(dir, 'sample.txt', 5, 'sess-1');
    // Another session cannot write to sess-1's handle
    await assert.rejects(() => fh.write(w1.id, Buffer.from('hello'), 'sess-2'), /not found/i);
    await fh.write(w1.id, Buffer.from('hello'), 'sess-1');
    const saved1 = await fh.commit(w1.id, 'sess-1');
    assert.equal(path.basename(saved1), 'sample.txt');

    // Second upload with same name gets renamed to sample (1).txt
    const w2 = await fh.openWrite(dir, 'sample.txt', 5, 'sess-1');
    await fh.write(w2.id, Buffer.from('world'), 'sess-1');
    const saved2 = await fh.commit(w2.id, 'sess-1');
    assert.equal(path.basename(saved2), 'sample (1).txt');
    assert.equal(await fs.readFile(saved1, 'utf8'), 'hello');
    assert.equal(await fs.readFile(saved2, 'utf8'), 'world');
  } finally {
    await fs.rm(dir, { recursive: true, force: true });
  }
});

test('libnutKey maps physical KeyboardEvent codes across platforms', () => {
  assert.equal(libnutKey('KeyA', 'win32'), 'a');
  assert.equal(libnutKey('Digit9', 'win32'), '9');
  assert.equal(libnutKey('MetaLeft', 'win32'), 'win');
  assert.equal(libnutKey('MetaLeft', 'darwin'), 'cmd');
  assert.equal(libnutKey('UnknownKey', 'win32'), null);
});

test('FileHandles enforces upload size cap and per-session open handle quota', async () => {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'helmlink-cap-'));
  const fh = new FileHandles();
  try {
    await assert.rejects(() => fh.openWrite(dir, 'huge.bin', 5 * 1024 * 1024 * 1024, 'sess-cap'), /2 GB/i);
    await assert.rejects(() => fh.openWrite(dir, 'neg.bin', -1, 'sess-cap'), /invalid/i);
    for (let i = 0; i < 32; i++) {
      await fh.openWrite(dir, `f${i}.txt`, 1, 'sess-quota');
    }
    await assert.rejects(() => fh.openWrite(dir, 'overflow.txt', 1, 'sess-quota'), /too many/i);
  } finally {
    await fh.closeAll('sess-quota');
    await fs.rm(dir, { recursive: true, force: true });
  }
});

test('InputInjector coalesces rapid mouse move bursts without dropping final target', () => {
  const inj = new InputInjector();
  const display = { bounds: { x: 0, y: 0, width: 1920, height: 1080 } };
  // Queue a dummy invalid event to inspect coalescing safely without invoking native libnut
  inj.pendingMove = null;
  inj.moveScheduled = true; // prevent async libnut execution in headless CI
  for (let i = 0; i < 50; i++) {
    inj.handle({ t: 'mm', x: i / 50, y: 0.5 }, display);
  }
  assert.equal(inj.pendingMove.x, 49 / 50);
  assert.equal(inj.pendingMove.y, 0.5);
  assert.equal(inj.moveScheduled, true);
});
