import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const androidDir = path.resolve(__dirname, '..', 'android');
const env = { ...process.env };

if (!env.JAVA_HOME || !fs.existsSync(path.join(env.JAVA_HOME, 'bin', 'java.exe'))) {
  const fallbackJdk = 'C:\\Users\\nprac\\.jdks\\jbr-21.0.11';
  if (fs.existsSync(path.join(fallbackJdk, 'bin', 'java.exe'))) {
    env.JAVA_HOME = fallbackJdk;
  }
}

const gradle = process.platform === 'win32' ? 'gradlew.bat' : './gradlew';
const res = spawnSync(gradle, ['assembleDebug'], {
  cwd: androidDir,
  stdio: 'inherit',
  shell: process.platform === 'win32',
  env,
});

process.exit(res.status ?? 1);
