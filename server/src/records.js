import fs from 'node:fs';
import path from 'node:path';
import { MODULE_ID_RE } from './modules.js';
import { atomicWriteFile, nowIso, readJsonIfExists } from './util.js';

export const RECORD_JSON_CAP = 256 * 1024; // 256 KB serialized
export const PULL_PAGE_CAP = 500;
const MODULE_RE = MODULE_ID_RE;

/**
 * Authoritative record store.
 * Backed by app-data/<moduleId>/records.json (also the agent contract) plus data/seq.json for the record cursor.
 */
export class RecordStore {
  constructor(dataDir, moduleState, log, warn) {
    this.dataDir = dataDir;
    this.log = log;
    this.warn = warn;
    this.seqPath = path.join(dataDir, 'seq.json');
    this.moduleState = moduleState;
    this.byModule = new Map(); // moduleId -> Map<id, record>
    this.seq = 0;
  }

  load() {
    const seqState = readJsonIfExists(this.seqPath);
    this.seq = seqState && Number.isInteger(seqState.records) ? seqState.records : 0;

    // Load records for every directory under dataDir (including modules that later vanished).
    let dirents = [];
    try {
      dirents = fs.readdirSync(this.dataDir, { withFileTypes: true });
    } catch {
      // dataDir may not exist yet
    }
    for (const dirent of dirents) {
      if (!dirent.isDirectory() || !MODULE_RE.test(dirent.name)) continue;
      const file = path.join(this.dataDir, dirent.name, 'records.json');
      const list = readJsonIfExists(file);
      if (!Array.isArray(list)) continue;
      const map = new Map();
      for (const rec of list) {
        if (!rec || typeof rec.id !== 'string' || !rec.id) continue;
        map.set(rec.id, {
          id: rec.id,
          json: typeof rec.json === 'string' ? rec.json : JSON.stringify(rec.json ?? null),
          createdAt: Number(rec.createdAt) || 0,
          updatedAt: Number(rec.updatedAt) || 0,
          deleted: !!rec.deleted,
          seq: Number.isInteger(rec.seq) ? rec.seq : 0,
        });
      }
      this.byModule.set(dirent.name, map);
    }
    this.log(`records loaded: ${[...this.byModule.values()].reduce((n, m) => n + m.size, 0)}, recordSeq=${this.seq}`);
  }

  saveSeq() {
    atomicWriteFile(this.seqPath, JSON.stringify({ records: this.seq }) + '\n');
  }

  /** Persist one module's records.json atomically (sorted by seq). */
  saveModuleRecords(moduleId) {
    const map = this.byModule.get(moduleId);
    const list = map
      ? [...map.values()].sort((a, b) => a.seq - b.seq).map(({ id, json, createdAt, updatedAt, deleted, seq }) => ({ id, json, createdAt, updatedAt, deleted, seq }))
      : [];
    atomicWriteFile(path.join(this.dataDir, moduleId, 'records.json'), JSON.stringify(list, null, 2) + '\n');
  }

  /**
   * Apply an incoming push. Returns { applied: [id], rejected: [{id, reason, serverRecord?}] }.
   * Does NOT persist — call persist() after collecting affected modules, or use persist=true.
   */
  applyPush(records, { knownModules }) {
    const applied = [];
    const rejected = [];
    const touched = new Set();
    const changelog = [];

    for (const rec of records) {
      const fail = (reason, serverRecord) => {
        const out = { id: rec && rec.id, reason };
        if (serverRecord) out.serverRecord = serverRecord;
        rejected.push(out);
      };
      if (!rec || typeof rec !== 'object') {
        rejected.push({ id: null, reason: 'bad_shape' });
        continue;
      }
      if (typeof rec.id !== 'string' || !rec.id || rec.id.length > 64) { rejected.push({ id: null, reason: 'bad_shape' }); continue; }
      if (!MODULE_RE.test(rec.moduleId)) { rejected.push({ id: rec.id, reason: 'bad_shape' }); continue; }
      const mod = knownModules.get(rec.moduleId);
      if (!mod) { rejected.push({ id: rec.id, reason: 'unknown_module' }); continue; }
      if (mod.manifest.sync === false) { rejected.push({ id: rec.id, reason: 'sync_disabled' }); continue; }
      let json = rec.json;
      if (typeof json !== 'string') {
        if (json === undefined || json === null) { rejected.push({ id: rec.id, reason: 'bad_shape' }); continue; }
        try {
          json = JSON.stringify(json);
        } catch {
          rejected.push({ id: rec.id, reason: 'bad_shape' }); continue;
        }
      }
      if (Buffer.byteLength(json, 'utf8') > RECORD_JSON_CAP) { rejected.push({ id: rec.id, reason: 'too_large' }); continue; }
      const createdAt = Number(rec.createdAt);
      const updatedAt = Number(rec.updatedAt);
      if (!Number.isFinite(createdAt) || createdAt <= 0 || !Number.isFinite(updatedAt) || updatedAt <= 0) {
        rejected.push({ id: rec.id, reason: 'bad_shape' });
        continue;
      }

      let map = this.byModule.get(rec.moduleId);
      if (!map) {
        map = new Map();
        this.byModule.set(rec.moduleId, map);
      }
      const local = map.get(rec.id);
      if (local && updatedAt <= local.updatedAt) {
        fail('stale', local);
        continue;
      }
      const action = local ? (rec.deleted ? 'delete' : 'update') : (rec.deleted ? 'delete' : 'create');
      map.set(rec.id, {
        id: rec.id,
        json,
        createdAt: Math.floor(createdAt),
        updatedAt: Math.floor(updatedAt),
        deleted: !!rec.deleted,
        seq: ++this.seq,
      });
      touched.add(rec.moduleId);
      applied.push(rec.id);
      changelog.push({ at: nowIso(), module: rec.moduleId, action, id: rec.id, source: 'device' });
    }

    this.persist(touched, changelog);
    return { applied, rejected, serverSeq: this.seq };
  }

  persist(touched, changelog) {
    for (const moduleId of touched) this.saveModuleRecords(moduleId);
    if (touched.size) this.saveSeq();
    if (changelog.length) {
      const lines = changelog.map((c) => JSON.stringify(c)).join('\n') + '\n';
      fs.mkdirSync(this.dataDir, { recursive: true });
      fs.appendFileSync(path.join(this.dataDir, 'changelog.jsonl'), lines);
    }
  }

  /** Records with seq > since, ascending, capped. Returns { serverSeq, records, hasMore } . */
  pull(since, { moduleId } = {}) {
    if (!Number.isInteger(since) || since < 0) return { error: 'bad_since' };
    const out = [];
    const ids = [...this.byModule.keys()].sort();
    for (const mid of ids) {
      if (moduleId && mid !== moduleId) continue;
      for (const rec of this.byModule.get(mid).values()) {
        if (rec.seq > since) out.push({ moduleId: mid, ...rec });
      }
    }
    out.sort((a, b) => a.seq - b.seq);
    const page = out.slice(0, PULL_PAGE_CAP);
    return {
      serverSeq: this.seq,
      records: page,
      hasMore: out.length > PULL_PAGE_CAP,
    };
  }

  countFor(moduleId) {
    return this.byModule.get(moduleId)?.size ?? 0;
  }
}
