import {readFileSync} from 'node:fs';
import {parseEnv} from 'node:util';

function readEnv(file, optional = false) {
  try {
    return parseEnv(readFileSync(file, 'utf8'));
  } catch (error) {
    if (optional && error.code === 'ENOENT') return {};
    throw error;
  }
}

const defaults = readEnv(new URL('./.env.example', import.meta.url));
const localFile = process.env.SUIJI_ENV_FILE;
const local = readEnv(localFile || new URL('./.env', import.meta.url), !localFile);

function setting(key) {
  return process.env[key] ?? local[key] ?? defaults[key];
}

function integer(key, min, max = 2_147_483_647) {
  const raw = setting(key);
  const value = Number(raw);
  if (!/^\d+$/.test(raw) || !Number.isSafeInteger(value) || value < min || value > max) {
    throw Error(`${key} 须为 ${min}–${max} 之间的整数`);
  }
  return value;
}

function list(key) {
  return setting(key).split(',').map(value => value.trim()).filter(Boolean);
}

function boolean(key) {
  const value = setting(key);
  if (value !== 'true' && value !== 'false') throw Error(`${key} 须为 true 或 false`);
  return value === 'true';
}

export const config = {
  get host() { return setting('HOST'); },
  get port() { return integer('PORT', 0, 65_535); },
  get origin() { return setting('APP_ORIGIN'); },
  get secureCookie() { return boolean('COOKIE_SECURE'); },
  get corsOrigins() { return list('CORS_ORIGINS'); },
  get trustedProxies() { return list('TRUSTED_PROXIES'); },
  get updatePublicKey() { return setting('ANDROID_UPDATE_PUBLIC_KEY').trim(); },
  get deepSeekApiKey() { return setting('DEEPSEEK_API_KEY').trim(); },
  get retentionDays() { return integer('LEDGER_HISTORY_DAYS', 1, 3650); },
  get databasePath() {
    const value = setting('DB_PATH');
    if (!value) throw Error('DB_PATH 须为数据库文件路径');
    return value;
  },
  get accessMs() { return integer('ACCESS_TOKEN_TTL_SECONDS', 1) * 1000; },
  get refreshMs() { return integer('REFRESH_TOKEN_TTL_SECONDS', 1) * 1000; },
  get requestTimeout() { return integer('HTTP_REQUEST_TIMEOUT_MS', 1); },
  get headersTimeout() { return integer('HTTP_HEADERS_TIMEOUT_MS', 1); },
  get keepAliveTimeout() { return integer('HTTP_KEEP_ALIVE_TIMEOUT_MS', 1); },
};
