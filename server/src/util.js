import { createHash, randomBytes, timingSafeEqual } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

export function sha256(buf) {
  return createHash('sha256').update(buf).digest('hex');
}

/** Constant-time string equality (hashes first to normalize length). */
export function tokenEquals(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string') return false;
  const ha = Buffer.from(sha256(a), 'hex');
  const hb = Buffer.from(sha256(b), 'hex');
  return timingSafeEqual(ha, hb);
}

/** Atomic write: temp file + rename in the same directory. */
export function atomicWriteFile(filePath, data) {
  const dir = path.dirname(filePath);
  fs.mkdirSync(dir, { recursive: true });
  const tmp = path.join(dir, `.${path.basename(filePath)}.tmp-${process.pid}-${Date.now()}`);
  fs.writeFileSync(tmp, data);
  fs.renameSync(tmp, filePath);
}

export function readJsonIfExists(filePath) {
  try {
    return JSON.parse(fs.readFileSync(filePath, 'utf8'));
  } catch (err) {
    if (err && (err.code === 'ENOENT' || err.code === 'ENOTDIR')) return null;
    throw err;
  }
}

export function nowIso() {
  return new Date().toISOString();
}

export function log(...args) {
  console.log(new Date().toISOString(), ...args);
}

export function warn(...args) {
  console.warn(new Date().toISOString(), 'WARN', ...args);
}

export function randomToken() {
  return `wrey_${randomBytes(24).toString('hex')}`;
}

export const serverRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
