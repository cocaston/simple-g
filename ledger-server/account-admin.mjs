import {randomUUID} from 'node:crypto';
import {hashPassword, passwordPolicy} from './auth.mjs';
import {createUser, normalizeUsername} from './db.mjs';
import {integer, problem} from './ledger.mjs';

function account(row) {
  return {
    id: row.id, username: row.username, accountNumber: row.account_number, createdAt: row.created_at,
    role: row.is_admin ? 'admin' : 'user', disabled: Boolean(row.disabled),
  };
}

export function accountAdmin(db, auth) {
  const select = `SELECT u.id,u.username,u.created_at,CAST(n.number+10000000 AS TEXT) AS account_number,
    a.user_id IS NOT NULL AS is_admin, d.user_id IS NOT NULL AS disabled
    FROM users u JOIN user_numbers n ON n.user_id=u.id LEFT JOIN admin_users a ON a.user_id=u.id
    LEFT JOIN disabled_users d ON d.user_id=u.id`;
  const list = db.prepare(select + ' WHERE u.username>? ORDER BY u.username LIMIT ?');
  const lookup = db.prepare(select + ' WHERE u.id=?');
  const byNumber = db.prepare(select + ' WHERE n.number=CAST(? AS INTEGER)-10000000');
  const revoke = db.prepare('UPDATE api_sessions SET revoked=1 WHERE user_id=? AND revoked=0');
  const deleteLegacySessions = db.prepare('DELETE FROM sessions WHERE user_id=?');
  const disable = db.prepare('INSERT OR IGNORE INTO disabled_users VALUES(?)');
  const enable = db.prepare('DELETE FROM disabled_users WHERE user_id=?');

  return async function handle(req, session, route, query, readJson) {
    auth.requireAdmin(session);
    const authorize = () => {
      auth.assertSession(session);
      auth.requireAdmin(session);
    };
    if (route === '/admin/users' && req.method === 'GET') {
      const number = query.get('accountNumber');
      if (number !== null) {
        if (!/^[1-9]\d{7,17}$/.test(number)) throw problem('INVALID_ACCOUNT_NUMBER', '用户 ID 格式无效');
        const user = byNumber.get(number);
        return {status: 200, data: {items: user ? [account(user)] : [], nextAfter: null}};
      }
      const after = query.get('after') ?? '';
      if (after && !/^[a-z0-9_.-]{3,40}$/.test(after)) throw problem('INVALID_CURSOR', '账号列表游标无效');
      const limit = integer(query.get('limit') ?? '50', 1, 100, 'limit');
      const users = list.all(after, limit + 1);
      const items = users.slice(0, limit).map(account);
      return {status: 200, data: {items, nextAfter: users.length > limit ? items.at(-1).username : null}};
    }
    if (route === '/admin/users' && req.method === 'POST') {
      const input = await readJson(req, 2048);
      const username = normalizeUsername(input.username);
      try {
        passwordPolicy(input.password);
      } catch (error) {
        throw problem('INVALID_PASSWORD', error.message);
      }
      authorize();
      const passwordHash = await hashPassword(input.password);
      const user = createUser(db, {id: randomUUID(), username, passwordHash, authorize});
      return {status: 201, data: {user:account(lookup.get(user.id))}};
    }
    const target = route.match(/^\/admin\/users\/([^/]+)$/);
    if (target && req.method === 'PATCH') {
      const input = await readJson(req, 1024);
      if (typeof input.disabled !== 'boolean') throw problem('INVALID_STATUS', 'disabled 须为布尔值');
      db.exec('BEGIN IMMEDIATE');
      try {
        authorize();
        const user = lookup.get(target[1]);
        if (!user) throw problem('NOT_FOUND', '账号不存在', 404);
        if (user.is_admin) throw problem('ADMIN_PROTECTED', '管理员账号不可在此停用', 403);
        if (input.disabled) {
          disable.run(user.id);
          revoke.run(user.id);
          deleteLegacySessions.run(user.id);
        } else {
          enable.run(user.id);
        }
        const data = {user: account(lookup.get(user.id))};
        db.exec('COMMIT');
        return {status: 200, data};
      } catch (error) {
        db.exec('ROLLBACK');
        throw error;
      }
    }
    throw problem('NOT_FOUND', 'API 接口不存在', 404);
  };
}
