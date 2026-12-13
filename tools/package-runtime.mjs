#!/usr/bin/env node
/**
 * Package the Android runtime:
 *   - ELF binaries and shared libraries -> jniLibs (installer extracts them,
 *     the only location Android allows execve from for targetSdk 35).
 *   - DSH JS runtime + profile home + Termux data -> assets/runtime/payload.tar.
 *   - A manifest maps each runtime path to its nativeLibraryDir soname.
 */
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { patchTaskEvents } from './task-events.mjs';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const runtime = path.join(root, 'runtime');
const appMain = path.join(root, 'app-shell/app/src/main');
const jniDir = path.join(appMain, 'jniLibs/arm64-v8a');
const assetsRuntime = path.join(appMain, 'assets/runtime');
const home = path.join(runtime, 'dsh/home');

function rm(p) { fs.rmSync(p, { recursive: true, force: true }); }
function mkdir(p) { fs.mkdirSync(p, { recursive: true }); }

patchTaskEvents(path.join(runtime, 'dsh/node_modules'));

// Clean per-install state from the shipped home.
for (const name of ['.compile-cache', '.credentials.yaml', '.anonymous-user-id', 'sessions', 'logs', 'storages/workspace.json']) {
  rm(path.join(home, name));
}
for (const name of ['storages', 'workspace', 'tmp']) mkdir(path.join(home, name));

rm(assetsRuntime);
mkdir(assetsRuntime);
rm(jniDir);
mkdir(jniDir);

// Payload: JS runtime + data-only parts of the Termux prefix.
// NOTE: AGP's mergeDebugAssets transparently gunzips any asset ending in .gz.
// Keep the gzip data but use a neutral extension so it survives merging.
const payload = path.join(assetsRuntime, 'runtime-payload.bin');
const tar = spawnSync('tar', [
  '--format=gnutar', '-czf', payload, '-C', runtime,
  'dsh', 'usr/etc', 'usr/libexec'
], { env: { ...process.env, COPYFILE_DISABLE: '1' }, stdio: 'inherit' });
if (tar.status !== 0) throw new Error('tar failed');
const digest = crypto.createHash('sha256').update(fs.readFileSync(payload)).digest('hex');
console.log(`payload: ${(fs.statSync(payload).size / 1048576).toFixed(1)} MiB`);

// Native runtime: usr/bin + shared libraries in usr/lib.
const links = [];
const copied = new Map(); // content sha256 -> soname (dedupe identical libraries)
function sonameFor(rel) {
  return 'lib' + rel.replace(/[^A-Za-z0-9]/g, '_') + '.so';
}
function packageFile(rel, realPath) {
  const real = fs.realpathSync(realPath);
  const hash = crypto.createHash('sha256').update(fs.readFileSync(real)).digest('hex');
  let soname = copied.get(hash);
  if (!soname) {
    soname = sonameFor(rel);
    fs.copyFileSync(real, path.join(jniDir, soname));
    copied.set(hash, soname);
  }
  links.push({ path: rel, soname });
}
function walk(relDir, filter) {
  const dir = path.join(runtime, relDir);
  if (!fs.existsSync(dir)) return;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    if (entry.name === 'pkgconfig' || entry.name.endsWith('.a') || entry.name.endsWith('.pc') || entry.name.endsWith('.h')) continue;
    const rel = `${relDir}/${entry.name}`;
    const abs = path.join(dir, entry.name);
    if (entry.isDirectory()) { walk(rel, filter); continue; }
    if (filter && !filter(entry.name)) continue;
    if (entry.isSymbolicLink()) {
      const target = fs.realpathSync(abs);
      packageFile(rel, target);
    } else {
      packageFile(rel, abs);
    }
  }
}
walk('usr/bin');
walk('usr/lib', (name) => name.includes('.so'));

links.sort((a, b) => a.path.localeCompare(b.path));
const manifest = { version: 1, payloadSha256: digest, links };
fs.writeFileSync(path.join(assetsRuntime, 'runtime-manifest.json'), JSON.stringify(manifest, null, 2) + '\n');
console.log(`native files: ${links.length}, jniLibs: ${(fs.readdirSync(jniDir).reduce((n, f) => n + fs.statSync(path.join(jniDir, f)).size, 0) / 1048576).toFixed(1)} MiB`);

// Mobile adaptation assets.
for (const name of ['mobile.css', 'mobile-glass.css', 'mobile.js', 'mobile-extra.css', 'mobile-extra.js']) {
  const dst = path.join(appMain, 'assets', name);
  const src = path.join(root, 'tools', name);
  if (fs.existsSync(src)) fs.copyFileSync(src, dst);
}
// App icon.
const iconSrc = '/Applications/DeepSeek Harness.app/Contents/Resources/icon.png';
const iconDst = path.join(appMain, 'res/mipmap-xxxhdpi/ic_launcher.png');
if (fs.existsSync(iconSrc)) {
  mkdir(path.dirname(iconDst));
  fs.copyFileSync(iconSrc, iconDst);
  fs.copyFileSync(iconSrc, path.join(appMain, 'res/mipmap-xxxhdpi/ic_launcher_round.png'));
}
console.log('done');
