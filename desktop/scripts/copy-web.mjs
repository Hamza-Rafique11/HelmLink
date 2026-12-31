import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.join(path.dirname(fileURLToPath(import.meta.url)), '..');
const src = path.join(root, '..', 'web');
const dst = path.join(root, 'web-bundle');

fs.rmSync(dst, { recursive: true, force: true });
fs.cpSync(src, dst, { recursive: true, filter: (p) => !p.includes(`${path.sep}test`) });
console.log(`[helmlink] bundled web UI -> ${path.relative(root, dst)}`);
