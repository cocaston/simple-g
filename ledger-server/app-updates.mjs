import {createHash, createPublicKey, verify} from 'node:crypto';
import {constants, createWriteStream, renameSync} from 'node:fs';
import {mkdir, mkdtemp, open, rm} from 'node:fs/promises';
import path from 'node:path';
import {pipeline} from 'node:stream/promises';
import {integer, problem} from './ledger.mjs';

const maxApkSize = 512 * 1024 * 1024;
const maxManifestSize = 32 * 1024;
const packagePattern = /^[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+$/;
const accountNumberPattern = /^[1-9]\d{7,17}$/;
const manifestFields = new Set(['packageName','versionCode','versionName','minSdk','size','sha256','notes']);
const version = value => integer(value, 1, 2_100_000_000, 'versionCode');

export function initializeUpdates(db) {
  db.exec(`CREATE TABLE IF NOT EXISTS android_releases (
    version_code INTEGER PRIMARY KEY, package_name TEXT NOT NULL, min_sdk INTEGER NOT NULL,
    manifest TEXT NOT NULL, signature TEXT NOT NULL, enabled INTEGER NOT NULL DEFAULT 0,
    audience TEXT NOT NULL DEFAULT 'selected',
    CHECK (enabled IN (0,1)), CHECK (audience IN ('selected','all'))
  );
  CREATE TABLE IF NOT EXISTS android_release_users (
    version_code INTEGER NOT NULL REFERENCES android_releases(version_code),
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    PRIMARY KEY(version_code,user_id)
  );`);
}

export function validateUpdateManifest(data) {
  if (!data || typeof data !== 'object' || Object.keys(data).some(field => !manifestFields.has(field)) ||
      !packagePattern.test(data.packageName ?? '') ||
      typeof data.packageName !== 'string' || data.packageName.length > 255 ||
      !Number.isInteger(data.versionCode) || data.versionCode < 1 || data.versionCode > 2_100_000_000 ||
      typeof data.versionName !== 'string' || !data.versionName.trim() || data.versionName.length > 40 ||
      !Number.isInteger(data.minSdk) || data.minSdk < 26 || data.minSdk > 1000 ||
      !Number.isInteger(data.size) || data.size < 1 || data.size > maxApkSize ||
      typeof data.sha256 !== 'string' || !/^[a-f0-9]{64}$/.test(data.sha256) ||
      typeof data.notes !== 'string' || data.notes.length > 2000) {
    throw problem('INVALID_UPDATE_MANIFEST', '更新清单字段无效');
  }
  return data;
}

async function readUploadManifest(input) {
  const chunks = [];
  let size = 0;
  for (let next = await input.next(); !next.done; next = await input.next()) {
    const chunk = next.value;
    const separator = chunk.indexOf(10);
    const end = separator < 0 ? chunk.length : separator;
    size += end;
    if (size > maxManifestSize) throw problem('PAYLOAD_TOO_LARGE','更新清单超过大小限制',413);
    chunks.push(chunk.subarray(0,end));
    if (separator >= 0) return {manifest:Buffer.concat(chunks,size),apkStart:chunk.subarray(separator+1)};
  }
  throw problem('INVALID_UPDATE_MANIFEST','缺少更新清单');
}

export function appUpdates(db, auth, {directory, publicKey}) {
  const key = publicKey && createPublicKey({key: Buffer.from(publicKey, 'base64'), format: 'der', type: 'spki'});
  if (key && (key.asymmetricKeyType !== 'rsa' || key.asymmetricKeyDetails.modulusLength < 2048)) {
    throw Error('ANDROID_UPDATE_PUBLIC_KEY 须为至少 2048 位的 RSA 公钥');
  }
  const get = db.prepare('SELECT * FROM android_releases WHERE version_code=?');
  const list = db.prepare('SELECT * FROM android_releases WHERE version_code<? ORDER BY version_code DESC LIMIT 51');
  const targets = db.prepare(`SELECT CAST(n.number+10000000 AS TEXT) AS account_number
    FROM android_release_users r JOIN user_numbers n USING(user_id) WHERE version_code=? ORDER BY n.number`);
  const accountId = db.prepare('SELECT user_id FROM user_numbers WHERE number=CAST(? AS INTEGER)-10000000');
  const recipient = db.prepare(`SELECT p.display_name AS displayName FROM user_numbers n
    LEFT JOIN user_profiles p ON p.user_id=n.user_id
    WHERE n.number=CAST(? AS INTEGER)-10000000`);
  const allowed = `(r.audience='all' OR EXISTS(SELECT 1 FROM android_release_users a
    WHERE a.version_code=r.version_code AND a.user_id=?))`;
  const find = db.prepare(`SELECT r.* FROM android_releases r WHERE r.enabled=1 AND ${allowed}
    AND r.package_name=? AND r.min_sdk<=? AND r.version_code>? ORDER BY r.version_code DESC LIMIT 1`);
  const eligible = db.prepare(`SELECT r.* FROM android_releases r WHERE r.enabled=1 AND ${allowed} AND r.version_code=?`);
  const getSummary = row => ({...JSON.parse(row.manifest), enabled: Boolean(row.enabled), audience: row.audience,
    accountNumbers: targets.all(row.version_code).map(item => item.account_number)});
  const envelope = row => ({manifest: Buffer.from(row.manifest, 'utf8').toString('base64'), signature: row.signature});
  const uploadedApk = (code, sha256) => path.join(directory, `${code}-${sha256}.apk`);
  const readOnly = constants.O_RDONLY | constants.O_NOFOLLOW;
  let uploading = false;

  async function artifact(code, extension) {
    try {
      return await open(path.join(directory, `${code}.${extension}`), readOnly);
    } catch (error) {
      if (!['ENOENT','ELOOP','ENOTDIR'].includes(error.code)) throw error;
      throw problem('UPDATE_FILE_MISSING', '更新文件尚未部署', 404);
    }
  }

  function signedManifest(bytes) {
    let manifest, signature, parsed;
    try {
      const value = JSON.parse(bytes.toString('utf8'));
      const payload = Buffer.from(value.manifest, 'base64');
      signature = Buffer.from(value.signature, 'base64');
      if (!verify('sha256', payload, key, signature)) throw Error();
      manifest = payload.toString('utf8');
      if (!Buffer.from(manifest, 'utf8').equals(payload)) throw Error();
      parsed = JSON.parse(manifest);
    } catch {
      throw problem('INVALID_UPDATE_SIGNATURE', '更新清单签名无效');
    }
    return {parsed:validateUpdateManifest(parsed), manifest, signature:signature.toString('base64')};
  }

  async function importRelease(code) {
    const file = await artifact(code, 'json');
    let release;
    try {
      const info = await file.stat();
      if (!info.isFile() || info.size > maxManifestSize) throw problem('INVALID_UPDATE_MANIFEST', '更新清单超过大小限制');
      const bytes = Buffer.alloc(maxManifestSize + 1);
      const {bytesRead} = await file.read(bytes, 0, bytes.length, 0);
      if (bytesRead > maxManifestSize) throw problem('INVALID_UPDATE_MANIFEST', '更新清单超过大小限制');
      release = signedManifest(bytes.subarray(0,bytesRead));
    } finally { await file.close(); }
    const {parsed} = release;
    if (parsed.versionCode !== code) throw problem('INVALID_UPDATE_MANIFEST', '版本号与文件名不一致');
    const apk = await artifact(code, 'apk');
    try {
      const info = await apk.stat();
      if (!info.isFile() || info.size !== parsed.size) throw problem('INVALID_UPDATE_APK', '安装包大小不匹配');
      const hash = createHash('sha256');
      for await (const chunk of apk.createReadStream({autoClose:false, end: parsed.size - 1})) hash.update(chunk);
      if (hash.digest('hex') !== parsed.sha256) throw problem('INVALID_UPDATE_APK', '安装包校验失败');
    } finally { await apk.close(); }
    return release;
  }

  function transaction(session, work) {
    db.exec('BEGIN IMMEDIATE');
    try {
      auth.assertSession(session);
      auth.requireAdmin(session);
      const result = work();
      db.exec('COMMIT');
      return result;
    } catch (error) {
      db.exec('ROLLBACK');
      throw error;
    }
  }

  function register(session, {manifest, signature, parsed}, temporaryApk) {
    return transaction(session, () => {
      const code = parsed.versionCode;
      const result = db.prepare(`INSERT INTO android_releases(version_code,package_name,min_sdk,manifest,signature)
        VALUES(?,?,?,?,?) ON CONFLICT(version_code) DO NOTHING`).run(code,parsed.packageName,parsed.minSdk,manifest,signature);
      if (!result.changes) throw problem('UPDATE_EXISTS','此版本已登记',409);
      if (temporaryApk) renameSync(temporaryApk,uploadedApk(code,parsed.sha256));
      return {release:getSummary(get.get(code))};
    });
  }

  async function upload(req, session) {
    if (req.headers['content-type'] !== 'application/octet-stream' || req.headers['content-encoding'])
      throw problem('BINARY_REQUIRED','请上传原始 APK 和更新清单',415);
    const length = req.headers['content-length'];
    if (Number(length) > maxManifestSize+1+maxApkSize) throw problem('PAYLOAD_TOO_LARGE','安装包最大为 512 MiB',413);
    if (uploading) throw problem('UPLOAD_BUSY','已有版本正在上传，请稍后重试',429);
    uploading = true;
    const input = req.iterator({destroyOnReturn:false});
    let temporary;
    try {
      const {manifest,apkStart} = await readUploadManifest(input);
      const release = signedManifest(manifest);
      const {parsed} = release;
      if (get.get(parsed.versionCode)) throw problem('UPDATE_EXISTS','此版本已登记',409);
      if (length !== undefined && Number(length) !== manifest.length+1+parsed.size)
        throw problem('INVALID_UPDATE_APK','安装包大小不匹配');

      await mkdir(directory,{recursive:true,mode:0o700});
      temporary = await mkdtemp(path.join(directory,'.upload-'));
      const apk = path.join(temporary,'release.apk');
      const hash = createHash('sha256');
      let received = 0;
      async function* checkedApk() {
        for (let chunk = {value:apkStart}; !chunk.done; chunk = await input.next()) {
          received += chunk.value.length;
          if (received > parsed.size) throw problem('INVALID_UPDATE_APK','安装包大小不匹配');
          hash.update(chunk.value);
          yield chunk.value;
        }
        if (received !== parsed.size || hash.digest('hex') !== parsed.sha256)
          throw problem('INVALID_UPDATE_APK','安装包大小或 SHA-256 不匹配');
      }
      await pipeline(checkedApk(),createWriteStream(apk,{flags:'wx',mode:0o600}));
      return register(session,release,apk);
    } finally {
      try {
        await input.return();
      } finally {
        try { if (temporary) await rm(temporary,{recursive:true,force:true}); }
        finally { uploading = false; }
      }
    }
  }

  async function admin(req, session, route, query, body) {
    auth.requireAdmin(session);
    if (!key) throw problem('UPDATES_DISABLED', '服务器尚未配置更新清单公钥', 503);
    if (route === '/admin/android-releases/upload' && req.method === 'POST') return upload(req,session);
    if (route === '/admin/android-releases/recipient' && req.method === 'POST') {
      const {accountNumber} = await body(req,1024);
      if (typeof accountNumber !== 'string' || !accountNumberPattern.test(accountNumber))
        throw problem('INVALID_ACCOUNT_NUMBER','用户 ID 格式无效');
      auth.assertSession(session);
      auth.requireAdmin(session);
      const match = recipient.get(accountNumber);
      return {recipient:match ? {accountNumber,displayName:match.displayName} : null};
    }
    if (route === '/admin/android-releases' && req.method === 'GET') {
      const before = query.get('before');
      const rows = list.all(before === null ? 2_100_000_001 : version(before));
      return {items: rows.slice(0,50).map(getSummary), nextBefore: rows.length > 50 ? rows[49].version_code : null};
    }
    if (route === '/admin/android-releases' && req.method === 'POST') {
      const code = version((await body(req,1024)).versionCode);
      if (get.get(code)) throw problem('UPDATE_EXISTS', '此版本已登记', 409);
      return register(session,await importRelease(code));
    }
    const match = route.match(/^\/admin\/android-releases\/(\d+)$/);
    if (!match || req.method !== 'PATCH') throw problem('NOT_FOUND', 'API 接口不存在', 404);
    const code = version(match[1]);
    const {enabled, audience, accountNumbers} = await body(req, 16*1024);
    if (typeof enabled !== 'boolean' || !['selected','all'].includes(audience) || !Array.isArray(accountNumbers) ||
        accountNumbers.length > 500 || accountNumbers.some(number => typeof number !== 'string' || !/^[1-9]\d{7,17}$/.test(number)) ||
        (enabled && audience === 'selected' && !accountNumbers.length)) {
      throw problem('INVALID_UPDATE_AUDIENCE','请选择发布范围，并填写有效的用户 ID');
    }
    return transaction(session, () => {
      if (!get.get(code)) throw problem('NOT_FOUND','更新版本不存在',404);
      const ids = [...new Set(accountNumbers)].map(number => {
        const account = accountId.get(number);
        if (!account) throw problem('UNKNOWN_ACCOUNT_NUMBER', `用户 ID ${number} 不存在`);
        return account.user_id;
      });
      db.prepare('UPDATE android_releases SET enabled=?,audience=? WHERE version_code=?').run(Number(enabled),audience,code);
      db.prepare('DELETE FROM android_release_users WHERE version_code=?').run(code);
      const add = db.prepare('INSERT INTO android_release_users VALUES(?,?)');
      for (const user of ids) add.run(code,user);
      return {release:getSummary(get.get(code))};
    });
  }

  function check(session, query) {
    if (!key) return {update:null};
    const packageName = query.get('packageName') ?? '';
    if (!packagePattern.test(packageName) || packageName.length > 255) throw problem('INVALID_PACKAGE','应用包名无效');
    const row = find.get(session.user_id, packageName, integer(query.get('sdk'),26,1000,'sdk'),version(query.get('versionCode')));
    return {update:row ? envelope(row) : null};
  }

  async function download(res, session, code) {
    const selected = key && eligible.get(session.user_id,code);
    if (!selected) throw problem('NOT_FOUND','更新版本不可下载',404);
    const {size,sha256} = JSON.parse(selected.manifest);
    const apk = await open(uploadedApk(code,sha256),readOnly).catch(error => {
      if (error.code !== 'ENOENT') throw error;
      return artifact(code,'apk');
    });
    try {
      const info = await apk.stat();
      if (!info.isFile() || info.size !== size) throw problem('UPDATE_FILE_MISSING','更新文件暂不可用',404);
      auth.assertSession(session);
      if (!eligible.get(session.user_id,code)) throw problem('NOT_FOUND','更新版本不可下载',404);
      res.writeHead(200, {'Content-Type':'application/vnd.android.package-archive','Content-Length':size});
      await pipeline(apk.createReadStream({autoClose:false, end:size-1}), res);
    } finally { await apk.close(); }
  }

  return {admin,check,download};
}
