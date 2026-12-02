import {randomUUID,timingSafeEqual} from 'node:crypto';
import {digest,passwordPolicy} from './auth.mjs';
import {openDatabase} from './db.mjs';
import {defaults} from './dist/core.mjs';
import {ledgerUsage,problem,seedLedger} from './ledger.mjs';

export const TEST_SESSION_MS = 30 * 60 * 1000;
export const TEST_TOKEN_PREFIX = 'demo.';

export function createTestAccounts(now,password) {
  try { passwordPolicy(password); } catch { throw Error('启用测试账号时须设置 12–128 个字符的 TEST_ACCOUNT_PASSWORD'); }
  const passwordDigest = Buffer.from(digest(password),'hex');
  const db = openDatabase(':memory:');
  db.exec('PRAGMA temp_store=MEMORY');
  const ownedTables = [
    'api_sessions', 'idempotency_v1', 'changes_v1', 'transactions_v1',
    'categories_v1', 'ledger_sync_bounds', 'ledger_usage', 'ledger_migrations',
  ];
  const deleteOwned = ownedTables.map(table => db.prepare(`DELETE FROM ${table} WHERE user_id=?`));
  const deleteUser = db.prepare('DELETE FROM users WHERE id=?');

  function discard(userId) {
    for (const remove of deleteOwned) remove.run(userId);
    deleteUser.run(userId);
  }

  function cleanExpired() {
    const expired = db.prepare('SELECT user_id FROM api_sessions WHERE revoked=1 OR refresh_expires<=?');
    for (const {user_id} of expired.all(now())) discard(user_id);
    db.prepare('DELETE FROM rate_limits WHERE started_at<=?').run(now() - 15 * 60 * 1000);
  }

  function create() {
    cleanExpired();
    if (db.prepare('SELECT COUNT(*) AS count FROM users').get().count >= 64) {
      throw problem('TEST_BUSY', '测试账号当前使用人数较多，请稍后再试', 503);
    }
    const id = randomUUID();
    db.prepare('INSERT INTO users VALUES(?,?,?,?)').run(id, id, '', now());
    seedLedger(db, id, {version: 1, records: [], categories: defaults}, new Date(now()).toISOString());
    return {id, username: 'test'};
  }

  function enforceLimits(userId) {
    const {records, categories} = ledgerUsage(db, userId);
    const {count} = db.prepare('SELECT COUNT(*) AS count FROM changes_v1 WHERE user_id=?').get(userId);
    if (records > 100 || categories > 40 || count > 500) {
      throw problem('TEST_LIMIT', '测试账本最多保留 100 笔账目和 40 个分类，总变更不超过 500 条', 413);
    }
  }

  const timer = setInterval(cleanExpired, 60000);
  timer.unref();
  return {
    db, create, discard, enforceLimits,
    verify: candidate => timingSafeEqual(Buffer.from(digest(candidate),'hex'),passwordDigest),
    close() { clearInterval(timer); db.close(); },
  };
}
