import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const appRoot = path.resolve(__dirname, '..');
const repoRoot = path.resolve(appRoot, '..');
const wwwDir = path.join(appRoot, 'www');

fs.rmSync(wwwDir, { recursive: true, force: true });
fs.mkdirSync(wwwDir, { recursive: true });

for (const file of ['index.html', 'manifest.webmanifest']) {
  const src = path.join(repoRoot, file);
  const dst = path.join(wwwDir, file);
  fs.copyFileSync(src, dst);
}

const iconsSrc = path.join(repoRoot, 'icons');
const iconsDst = path.join(wwwDir, 'icons');
fs.cpSync(iconsSrc, iconsDst, { recursive: true });

console.log('Synced web assets into', wwwDir);
