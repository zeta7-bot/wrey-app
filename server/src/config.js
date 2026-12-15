import path from 'node:path';
import { randomToken, serverRoot } from './util.js';

export function loadConfig(env = process.env) {
  const resolveFrom = (p, fallback) => (p ? path.resolve(serverRoot, p) : fallback);
  const port = Number(env.WREY_PORT || 8787);
  // 0 = ephemeral port (used by the integration tests).
  if (!Number.isInteger(port) || port < 0 || port > 65535) {
    throw new Error(`Invalid WREY_PORT: ${env.WREY_PORT}`);
  }
  const config = {
    port,
    token: env.WREY_TOKEN || '',
    modulesDir: resolveFrom(env.WREY_MODULES_DIR, path.join(serverRoot, 'modules')),
    dataDir: resolveFrom(env.WREY_DATA_DIR, path.join(serverRoot, 'app-data')),
    host: env.WREY_HOST || '0.0.0.0',
  };
  return config;
}

/** Ensure a token exists. If WREY_TOKEN is unset, generate one and report it. */
export function ensureToken(config, log) {
  if (config.token) return { token: config.token, generated: false };
  config.token = randomToken();
  log('WREY_TOKEN not set; generated dev token (set WREY_TOKEN for stable use):', config.token);
  return { token: config.token, generated: true };
}
