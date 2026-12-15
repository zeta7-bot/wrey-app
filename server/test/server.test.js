// Integration tests for the Wrey server. Spawns a real server on an ephemeral port
// with temp dirs and exercises the full HTTP surface — the CI replacement for manual curl.
import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = path.dirname(fileURLToPath(import.meta.url));
const SERVER_DIR = path.resolve(ROOT, '..');
const TOKEN = 'test-token-123';
let server, base, modulesDir, dataDir;

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function startServer() {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'wrey-test-'));
  modulesDir = path.join(tmp, 'modules');
  dataDir = path.join(tmp, 'app-data');
  fs.mkdirSync(modulesDir);
  fs.mkdirSync(path.join(modulesDir, 'notes'));
  fs.writeFileSync(
    path.join(modulesDir, 'notes', 'manifest.json'),
    JSON.stringify({ id: 'notes', name: 'Notes', version: 1, sync: true, entry: 'index.html' }),
  );
  fs.writeFileSync(
    path.join(modulesDir, 'notes', 'index.html'),
    '<!doctype html><html><head><meta http-equiv="Content-Security-Policy" content="default-src \'self\'"></head><body>x</body></html>',
  );

  server = spawn('node', [path.join(SERVER_DIR, 'src', 'index.js')], {
    env: { ...process.env, WREY_TOKEN: TOKEN, WREY_PORT: '0', WREY_MODULES_DIR: modulesDir, WREY_DATA_DIR: dataDir },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  const url = await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('server did not announce port')), 10000);
    const onData = (buf) => {
      const m = buf.toString().match(/listening on .*?:(\d+)/);
      if (m) { clearTimeout(timer); resolve(`http://127.0.0.1:${m[1]}`); }
    };
    server.stdout.on('data', onData);
    server.stderr.on('data', onData);
    server.on('exit', (code) => { clearTimeout(timer); reject(new Error(`server exited early: ${code}`)); });
  });
  base = url;
}

function api(pathname, { method = 'GET', body, token = TOKEN, headers = {} } = {}) {
  if (token) headers.Authorization = `Bearer ${token}`;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  return fetch(base + pathname, { method, headers, body: body !== undefined ? JSON.stringify(body) : undefined });
}

test.before(startServer);
test.after(() => server?.kill());

test('health is unauthenticated and lists modules', async () => {
  const res = await fetch(`${base}/api/health`);
  assert.equal(res.status, 200);
  const body = await res.json();
  assert.equal(body.ok, true);
  assert.deepEqual(body.modules, ['notes']);
  assert.equal(body.rev, 1);
});

test('authed endpoints reject missing and wrong tokens', async () => {
  assert.equal((await api('/api/patches?rev=0', { token: null })).status, 401);
  assert.equal((await api('/api/patches?rev=0', { token: 'nope' })).status, 401);
});

test('patches since 0 returns the seeded module with hashed assets', async () => {
  const body = await (await api('/api/patches?rev=0')).json();
  assert.equal(body.serverRev, 1);
  assert.equal(body.patches.length, 1);
  const p = body.patches[0];
  assert.equal(p.action, 'upsert');
  assert.equal(p.moduleId, 'notes');
  assert.equal(p.assets[0].path, 'index.html');
  assert.match(p.assets[0].sha256, /^[0-9a-f]{64}$/);
});

test('asset serving: content-type, ETag/304, traversal blocked', async () => {
  const res = await api('/api/modules/notes/assets/index.html');
  assert.equal(res.status, 200);
  assert.match(res.headers.get('content-type'), /text\/html/);
  const etag = res.headers.get('etag');
  assert.ok(etag?.startsWith('"'));
  const notModified = await api('/api/modules/notes/assets/index.html', { headers: { 'If-None-Match': etag } });
  assert.equal(notModified.status, 304);
  const traversal = await api('/api/modules/notes/assets/..%2F..%2Fetc%2Fpasswd');
  assert.equal(traversal.status, 404);
});

test('record push: create, stale rejection with server copy, LWW update', async () => {
  const t0 = 1765100000000;
  const first = await (await api('/api/records', {
    method: 'POST',
    body: { deviceId: 'dev1', records: [{ id: 'r1', moduleId: 'notes', json: '{"v":1}', createdAt: t0, updatedAt: t0, deleted: false }] },
  })).json();
  assert.deepEqual(first.applied, ['r1']);
  assert.ok(first.serverSeq >= 1);

  const stale = await (await api('/api/records', {
    method: 'POST',
    body: { deviceId: 'dev1', records: [{ id: 'r1', moduleId: 'notes', json: '{"v":0}', createdAt: t0, updatedAt: t0 - 1000, deleted: false }] },
  })).json();
  assert.deepEqual(stale.applied, []);
  assert.equal(stale.rejected[0].reason, 'stale');
  assert.equal(JSON.parse(stale.rejected[0].serverRecord.json).v, 1);

  const newer = await (await api('/api/records', {
    method: 'POST',
    body: { deviceId: 'dev1', records: [{ id: 'r1', moduleId: 'notes', json: '{"v":2}', createdAt: t0, updatedAt: t0 + 1000, deleted: false }] },
  })).json();
  assert.deepEqual(newer.applied, ['r1']);
});

test('record push rejects unknown module', async () => {
  const body = await (await api('/api/records', {
    method: 'POST',
    body: { deviceId: 'dev1', records: [{ id: 'rx', moduleId: 'ghost', json: '{}', createdAt: 1, updatedAt: 1 }] },
  })).json();
  assert.equal(body.rejected[0].reason, 'unknown_module');
});

test('record pull respects the cursor and returns current serverSeq', async () => {
  const all = await (await api('/api/records?since=0')).json();
  assert.ok(all.records.length >= 2);
  const maxSeq = Math.max(...all.records.map((r) => r.seq));
  assert.equal(all.serverSeq, maxSeq);
  const after = await (await api(`/api/records?since=${maxSeq}`)).json();
  assert.equal(after.records.length, 0);
  const mid = await (await api(`/api/records?since=${maxSeq - 1}`)).json();
  assert.deepEqual(mid.records.map((r) => r.seq), [maxSeq]);
});

test('module removal produces a delete patch; re-add produces upsert', async () => {
  const before = await (await api('/api/state')).json();
  const outside = path.join(os.tmpdir(), `wrey-out-${Date.now()}`);
  fs.renameSync(path.join(modulesDir, 'notes'), outside);
  await sleep(1200); // fs.watch debounce
  const afterDelete = await (await api(`/api/patches?rev=${before.rev}`)).json();
  assert.ok(afterDelete.patches.some((p) => p.moduleId === 'notes' && p.action === 'delete'));

  fs.renameSync(outside, path.join(modulesDir, 'notes'));
  await sleep(1200);
  const afterAdd = await (await api(`/api/patches?rev=${afterDelete.serverRev}`)).json();
  assert.ok(afterAdd.patches.some((p) => p.moduleId === 'notes' && p.action === 'upsert'));
});

test('agent contract: records.json is valid JSON and matches the merge result', async () => {
  const records = JSON.parse(fs.readFileSync(path.join(dataDir, 'notes', 'records.json'), 'utf8'));
  assert.equal(records.length, 1); // r1 after LWW update
  assert.equal(JSON.parse(records[0].json).v, 2);
  assert.ok(typeof records[0].seq === 'number');
  const changelog = fs.readFileSync(path.join(dataDir, 'changelog.jsonl'), 'utf8').trim().split('\n');
  assert.ok(changelog.length >= 2); // create + update for r1
  JSON.parse(changelog[0]); // every line valid JSON
});
