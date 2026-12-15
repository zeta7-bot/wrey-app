import fs from 'node:fs';
import path from 'node:path';
import {
  atomicWriteFile,
  nowIso,
  readJsonIfExists,
  sha256,
} from './util.js';

export const MODULE_ID_RE = /^[a-z0-9][a-z0-9_-]{0,63}$/;
const DEFAULT_ENTRY = 'index.html';

const CONTENT_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.htm': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.gif': 'image/gif',
  '.svg': 'image/svg+xml',
  '.webp': 'image/webp',
  '.ico': 'image/x-icon',
  '.woff': 'font/woff',
  '.woff2': 'font/woff2',
  '.ttf': 'font/ttf',
  '.txt': 'text/plain; charset=utf-8',
  '.md': 'text/plain; charset=utf-8',
};

export function contentTypeFor(filePath) {
  return CONTENT_TYPES[path.extname(filePath).toLowerCase()] || 'application/octet-stream';
}

/**
 * Scan the modules directory. Returns { modules: Map<id, {manifest, assets, dir}>, errors: [] }.
 * assets: [{ path, sha256, size }] with '/'-separated relative paths (manifest.json excluded).
 */
export function scanModules(modulesDir, warn) {
  const modules = new Map();
  const errors = [];
  let dirents;
  try {
    dirents = fs.readdirSync(modulesDir, { withFileTypes: true });
  } catch (err) {
    if (err.code === 'ENOENT') return { modules, errors };
    throw err;
  }
  for (const dirent of dirents) {
    if (!dirent.isDirectory()) continue;
    if (!MODULE_ID_RE.test(dirent.name)) {
      errors.push(`skipping directory with invalid module id: ${dirent.name}`);
      continue;
    }
    const dir = path.join(modulesDir, dirent.name);
    try {
      const manifest = readJsonIfExists(path.join(dir, 'manifest.json'));
      if (!manifest) {
        errors.push(`${dirent.name}: missing manifest.json`);
        continue;
      }
      const entry = typeof manifest.entry === 'string' && manifest.entry ? manifest.entry : DEFAULT_ENTRY;
      if (typeof manifest.name !== 'string' || !manifest.name.trim()) {
        errors.push(`${dirent.name}: manifest.name missing`);
        continue;
      }
      if (!Number.isInteger(manifest.version) || manifest.version < 1) {
        errors.push(`${dirent.name}: manifest.version must be an integer >= 1`);
        continue;
      }
      const assets = [];
      walk(dir, dir, (rel, stat) => {
        if (rel === 'manifest.json') return;
        const buf = fs.readFileSync(path.join(dir, rel));
        assets.push({ path: rel.split(path.sep).join('/'), sha256: sha256(buf), size: buf.length });
      });
      if (!assets.some((a) => a.path === entry)) {
        errors.push(`${dirent.name}: entry asset "${entry}" missing`);
        continue;
      }
      modules.set(dirent.name, {
        manifest: {
          id: dirent.name,
          name: manifest.name,
          version: manifest.version,
          icon: typeof manifest.icon === 'string' ? manifest.icon : 'extension',
          sync: manifest.sync !== false,
          entry,
          order: Number.isInteger(manifest.order) ? manifest.order : 0,
        },
        assets,
        dir,
      });
    } catch (err) {
      errors.push(`${dirent.name}: ${err.message}`);
    }
  }
  if (warn && errors.length) errors.forEach((e) => warn(e));
  return { modules, errors };
}

function walk(root, dir, fn) {
  for (const dirent of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, dirent.name);
    if (dirent.isDirectory()) walk(root, full, fn);
    else if (dirent.isFile()) fn(path.relative(root, full), dirent);
  }
}

/**
 * Reconcile scanned modules against persisted state.
 * State file: data/module-state.json { rev, modules: {id:{version,manifest,rev}}, deleted: {id:{version,rev}} }.
 * Returns { state, changed } where changed is true when rev advanced.
 */
export function reconcileModules(dataDir, scanned) {
  const statePath = path.join(dataDir, 'module-state.json');
  const state = readJsonIfExists(statePath) || { rev: 0, modules: {}, deleted: {} };
  state.modules ||= {};
  state.deleted ||= {};
  const before = { rev: state.rev, modules: { ...state.modules }, deleted: { ...state.deleted } };

  for (const [id, mod] of scanned) {
    const existing = state.modules[id];
    if (!existing) {
      state.modules[id] = { version: mod.manifest.version, manifest: mod.manifest, rev: ++state.rev };
      delete state.deleted[id];
    } else if (existing.version !== mod.manifest.version) {
      existing.version = mod.manifest.version;
      existing.manifest = mod.manifest;
      existing.rev = ++state.rev;
    }
  }
  for (const id of Object.keys(state.modules)) {
    if (!scanned.has(id)) {
      state.deleted[id] = { version: state.modules[id].version, rev: ++state.rev };
      delete state.modules[id];
    }
  }

  const changed =
    state.rev !== before.rev ||
    JSON.stringify(state.modules) !== JSON.stringify(before.modules) ||
    JSON.stringify(state.deleted) !== JSON.stringify(before.deleted);
  if (changed) atomicWriteFile(statePath, JSON.stringify(state, null, 2) + '\n');
  return { state, changed };
}

/** Write the agent-facing app-data/manifest.json. */
export function writeAgentManifest(dataDir, state) {
  atomicWriteFile(
    path.join(dataDir, 'manifest.json'),
    JSON.stringify(
      {
        updatedAt: nowIso(),
        rev: state.rev,
        modules: Object.entries(state.modules).map(([id, m]) => ({
          id,
          name: m.manifest.name,
          version: m.version,
          sync: m.manifest.sync,
        })),
      },
      null,
      2,
    ) + '\n',
  );
}

/**
 * Serve-safe asset path resolution: rejects traversal, dot segments, empty names.
 * Returns a '/'-separated normalized path or null.
 */
export function normalizeAssetPath(rawPath) {
  const segments = rawPath.split('/').filter((s) => s.length > 0);
  if (!segments.length) return null;
  for (const seg of segments) {
    if (seg === '.' || seg === '..' || seg.startsWith('.')) return null;
    if (seg.includes('\\') || seg.includes('\0')) return null;
  }
  return segments.join('/');
}
