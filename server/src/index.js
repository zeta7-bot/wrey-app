import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { loadConfig, ensureToken } from './config.js';
import { contentTypeFor, normalizeAssetPath, reconcileModules, scanModules, writeAgentManifest } from './modules.js';
import { PULL_PAGE_CAP, RecordStore } from './records.js';
import { log, sha256, tokenEquals, warn } from './util.js';

const BODY_CAP = 2 * 1024 * 1024;
const RECORDS_BATCH_CAP = 1000;

const config = loadConfig(process.env);
const { token } = ensureToken(config, log);
fs.mkdirSync(config.dataDir, { recursive: true });

let store = null;
let moduleState = null;

function refreshModules(reason) {
  const { modules, errors } = scanModules(config.modulesDir, warn);
  const { state, changed } = reconcileModules(config.dataDir, modules);
  moduleState = state;
  if (changed) {
    writeAgentManifest(config.dataDir, state);
    log(`module state changed (${reason}): rev=${state.rev} modules=${Object.keys(state.modules).join(',') || 'none'}`);
  }
  return modules;
}

function knownModulesMap() {
  // module-state stores manifests; map id -> {manifest}
  const out = new Map();
  for (const [id, m] of Object.entries(moduleState.modules)) out.set(id, { manifest: m.manifest });
  return out;
}

refreshModules('startup');
store = new RecordStore(config.dataDir, moduleState, log, warn);
store.load();

// Watch the modules dir for change (hot-reload module state; requires restart if watch fails).
try {
  let timer = null;
  fs.watch(config.modulesDir, { recursive: true }, () => {
    clearTimeout(timer);
    timer = setTimeout(() => refreshModules('watch'), 500);
  });
} catch (err) {
  warn(`fs.watch unavailable (${err.message}); restart the server to pick up module changes`);
}

function sendJson(res, status, body) {
  const data = JSON.stringify(body);
  res.writeHead(status, { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(data) });
  res.end(data);
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > BODY_CAP) {
        reject(Object.assign(new Error('body too large'), { code: 413 }));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => resolve(Buffer.concat(chunks)));
    req.on('error', reject);
  });
}

function authorized(req) {
  const header = req.headers['authorization'] || '';
  const match = /^Bearer (.+)$/.exec(header);
  if (!match) return false;
  return tokenEquals(match[1], token);
}

function patchesSince(since) {
  const patches = [];
  for (const [id, m] of Object.entries(moduleState.modules)) {
    if (m.rev > since) {
      const scanned = scanOne(id);
      if (!scanned) {
        warn(`module ${id} listed in state but unreadable on disk; skipping`);
        continue;
      }
      patches.push({ moduleId: id, version: m.version, action: 'upsert', manifest: m.manifest, assets: scanned.assets });
    }
  }
  for (const [id, d] of Object.entries(moduleState.deleted)) {
    if (d.rev > since) patches.push({ moduleId: id, version: d.version ?? null, action: 'delete' });
  }
  return { serverRev: moduleState.rev, patches };
}

function scanOne(id) {
  const { modules } = scanModules(config.modulesDir, () => {});
  return modules.get(id);
}

const server = http.createServer(async (req, res) => {
  const started = Date.now();
  const url = new URL(req.url, `http://${req.headers.host || 'localhost'}`);
  const route = `${req.method} ${url.pathname}`;
  let status = 500;

  try {
    // Health is intentionally unauthenticated.
    if (req.method === 'GET' && url.pathname === '/api/health') {
      status = 200;
      sendJson(res, 200, {
        ok: true,
        rev: moduleState.rev,
        modules: Object.keys(moduleState.modules),
      });
      return;
    }

    if (!authorized(req)) {
      status = 401;
      res.setHeader('WWW-Authenticate', 'Bearer');
      sendJson(res, 401, { error: 'unauthorized' });
      return;
    }

    if (req.method === 'GET' && url.pathname === '/api/patches') {
      const since = Number(url.searchParams.get('rev'));
      if (!Number.isInteger(since) || since < 0) {
        status = 400;
        sendJson(res, 400, { error: 'rev must be a non-negative integer' });
        return;
      }
      status = 200;
      sendJson(res, 200, patchesSince(since));
      return;
    }

    if (req.method === 'GET' && url.pathname.startsWith('/api/modules/')) {
      const rest = url.pathname.slice('/api/modules/'.length);
      const marker = rest.indexOf('/assets/');
      const moduleId = marker === -1 ? rest.slice(0, rest.indexOf('/')) : rest.slice(0, marker);
      const assetPath = marker === -1 ? '' : rest.slice(marker + '/assets/'.length);
      const safe = normalizeAssetPath(decodeURIComponent(assetPath));
      const mod = moduleState.modules[moduleId];
      if (!safe || !mod) {
        status = 404;
        sendJson(res, 404, { error: 'not found' });
        return;
      }
      const dir = path.join(config.modulesDir, moduleId);
      const file = path.join(dir, ...safe.split('/'));
      if (!file.startsWith(dir + path.sep)) {
        status = 404;
        sendJson(res, 404, { error: 'not found' });
        return;
      }
      let stat;
      try {
        stat = fs.statSync(file);
      } catch {
        status = 404;
        sendJson(res, 404, { error: 'not found' });
        return;
      }
      const etag = `"${sha256(fs.readFileSync(file))}"`;
      if (req.headers['if-none-match'] === etag) {
        status = 304;
        res.writeHead(304, { ETag: etag });
        res.end();
        return;
      }
      status = 200;
      res.writeHead(200, { 'Content-Type': contentTypeFor(file), 'Content-Length': stat.size, ETag: etag });
      fs.createReadStream(file).pipe(res);
      return;
    }

    if (req.method === 'POST' && url.pathname === '/api/records') {
      const body = await readBody(req);
      let parsed;
      try {
        parsed = JSON.parse(body.toString('utf8'));
      } catch {
        status = 400;
        sendJson(res, 400, { error: 'invalid json' });
        return;
      }
      if (!parsed || !Array.isArray(parsed.records)) {
        status = 400;
        sendJson(res, 400, { error: 'records array required' });
        return;
      }
      if (parsed.records.length > RECORDS_BATCH_CAP) {
        status = 413;
        sendJson(res, 413, { error: `records batch cap is ${RECORDS_BATCH_CAP}` });
        return;
      }
      const result = store.applyPush(parsed.records, { knownModules: knownModulesMap() });
      status = 200;
      sendJson(res, 200, { serverRev: moduleState.rev, ...result });
      return;
    }

    if (req.method === 'GET' && url.pathname === '/api/records') {
      const since = Number(url.searchParams.get('since') ?? 0);
      const moduleId = url.searchParams.get('moduleId') || undefined;
      if (moduleId && !moduleState.modules[moduleId]) {
        status = 404;
        sendJson(res, 404, { error: 'unknown module' });
        return;
      }
      const result = store.pull(Number.isInteger(since) && since >= 0 ? since : -1, { moduleId });
      if (result.error) {
        status = 400;
        sendJson(res, 400, { error: result.error });
        return;
      }
      status = 200;
      sendJson(res, 200, result);
      return;
    }

    if (req.method === 'GET' && url.pathname === '/api/state') {
      status = 200;
      sendJson(res, 200, {
        rev: moduleState.rev,
        recordSeq: store.seq,
        pullPageCap: PULL_PAGE_CAP,
        modules: Object.entries(moduleState.modules).map(([id, m]) => ({
          id,
          name: m.manifest.name,
          version: m.version,
          sync: m.manifest.sync,
          recordCount: store.countFor(id),
        })),
      });
      return;
    }

    status = 404;
    sendJson(res, 404, { error: 'not found' });
  } catch (err) {
    if (err.code === 413) {
      status = 413;
      sendJson(res, 413, { error: 'body too large' });
    } else {
      warn(`error on ${route}: ${err.stack || err.message}`);
      try {
        sendJson(res, 500, { error: 'internal' });
      } catch {}
    }
  } finally {
    log(`${route} -> ${status} ${Date.now() - started}ms`);
  }
});

server.listen(config.port, config.host, () => {
  const actualPort = server.address().port; // config.port may be 0 = ephemeral
  log(`wrey server listening on ${config.host}:${actualPort}`);
  log(`modules dir: ${config.modulesDir}`);
  log(`data dir:    ${config.dataDir}`);
});

process.on('SIGINT', () => server.close(() => process.exit(0)));
process.on('SIGTERM', () => server.close(() => process.exit(0)));
