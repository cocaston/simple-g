import {randomUUID} from 'node:crypto';
import {setTimeout as pause} from 'node:timers/promises';import {hashPassword,verifyPassword,passwordPolicy,randomToken,digest} from './auth.mjs';import {problem} from './ledger.mjs';
import {config} from './config.mjs';
export function initializeAuth(db){db.exec(`CREATE TABLE IF NOT EXISTS api_sessions(id TEXT PRIMARY KEY,user_id TEXT NOT NULL REFERENCES users(id),mode TEXT NOT NULL,access_hash TEXT NOT NULL UNIQUE,refresh_hash TEXT NOT NULL UNIQUE,csrf TEXT NOT NULL,access_expires INTEGER NOT NULL,refresh_expires INTEGER NOT NULL,last_seen INTEGER NOT NULL,created_at INTEGER NOT NULL,device TEXT NOT NULL,revoked INTEGER NOT NULL DEFAULT 0);
CREATE INDEX IF NOT EXISTS api_session_user ON api_sessions(user_id);
CREATE TABLE IF NOT EXISTS used_refresh_tokens(token_hash TEXT PRIMARY KEY,session_id TEXT NOT NULL REFERENCES api_sessions(id) ON DELETE CASCADE,expires_at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS user_profiles(user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,display_name TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS user_numbers(number INTEGER PRIMARY KEY AUTOINCREMENT,user_id TEXT NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE);
CREATE TRIGGER IF NOT EXISTS assign_user_number AFTER INSERT ON users BEGIN
 INSERT INTO user_numbers(user_id) VALUES(NEW.id);
END;
INSERT INTO user_numbers(user_id)
 SELECT id FROM users WHERE NOT EXISTS(SELECT 1 FROM user_numbers WHERE user_id=users.id)
 ORDER BY created_at,id;`);}
function cookieName(kind,secure){return `${secure?'__Host-':''}suiji_${kind}`;}
function readCookie(req,name){return (req.headers.cookie||'').split(';').map(v=>v.trim()).find(v=>v.startsWith(name+'='))?.slice(name.length+1);}
function requestToken(req,secure,refreshBody){
 if(refreshBody)return refreshBody.mode==='token'?refreshBody.refreshToken:readCookie(req,cookieName('refresh',secure));
 const header=req.headers.authorization;
 return header?header.match(/^Bearer (\S+)$/)?.[1]:readCookie(req,cookieName('access',secure));
}
export function authService({db,origin,secure,now,accessMs=config.accessMs,refreshMs=config.refreshMs,clientAddress=req=>req.socket.remoteAddress||''}){
 const accessName=cookieName('access',secure),refreshName=cookieName('refresh',secure);
 const tokenOk=v=>typeof v==='string'&&/^[A-Za-z0-9_-]{43}$/.test(v);
 function setCookies(res,access,refresh,clear=false){const cookie=(name,value,age)=>`${name}=${value}; HttpOnly; ${secure?'Secure; ':''}SameSite=Strict; Path=/; Max-Age=${clear?0:Math.floor(age/1000)}`;res.setHeader('Set-Cookie',[cookie(accessName,access,accessMs),cookie(refreshName,refresh,refreshMs)]);}
 function requireOrigin(req){if(req.headers.origin!==origin)throw problem('ORIGIN_REJECTED','请求来源不匹配',403);}
 const rateWindow=15*60000;
 const readAttempts=db.prepare('SELECT attempts,started_at FROM rate_limits WHERE key=?');
 const addAttempt=db.prepare(`INSERT INTO rate_limits VALUES(?,?,1) ON CONFLICT(key) DO UPDATE SET
  started_at=CASE WHEN started_at<=? THEN excluded.started_at ELSE started_at END,
  attempts=CASE WHEN started_at<=? THEN 1 ELSE attempts+1 END`);
 function recordAttempt(key,n){
  addAttempt.run(key,n,n-rateWindow,n-rateWindow);
  return readAttempts.get(key);
 }
 function rateError(row,n){
  const retryAfter=Math.max(1,Math.ceil((row.started_at+rateWindow-n)/1000));
  return Object.assign(problem('RATE_LIMITED','尝试次数过多，请稍后重试',429),{retryAfter});
 }
 function checkLoginLimit(key,limit,n){
  const row=readAttempts.get(key);
  if(row&&row.started_at>n-rateWindow&&row.attempts>=limit)throw rateError(row,n);
 }
 function rate(key,limit){
  const n=now(),row=recordAttempt(key,n);
  if(row.attempts>limit)throw rateError(row,n);
 }
 const disabled=db.prepare('SELECT 1 FROM disabled_users WHERE user_id=?');
 const admin=db.prepare('SELECT 1 FROM admin_users WHERE user_id=?');
 const readProfile=db.prepare(`SELECT display_name,CAST(number+10000000 AS TEXT) AS account_number
  FROM user_numbers LEFT JOIN user_profiles USING(user_id) WHERE user_id=?`);
 function info(s){
  const role=admin.get(s.user_id)?'admin':'user';
  const username=s.username??db.prepare('SELECT username FROM users WHERE id=?').get(s.user_id).username;
  const profile=readProfile.get(s.user_id);
  return{userId:s.user_id,accountNumber:profile?.account_number,username,displayName:profile?.display_name??username,role,sessionId:s.id,mode:s.mode,expiresAt:s.access_expires,...s.mode==='cookie'?{csrfToken:s.csrf}:{}};
 }
 function changeProfile(s,b){
  const displayName=typeof b.displayName==='string'?b.displayName.trim():'';
  if(!displayName||[...displayName].length>40||/[\u0000-\u001F\u007F-\u009F\u2028\u2029]/u.test(displayName)){
   throw problem('INVALID_DISPLAY_NAME','用户名须为 1–40 个字符，并保持单行');
  }
  db.exec('BEGIN IMMEDIATE');
  try{
   assertSession(s);
   db.prepare(`INSERT INTO user_profiles(user_id,display_name) VALUES(?,?)
    ON CONFLICT(user_id) DO UPDATE SET display_name=excluded.display_name`).run(s.user_id,displayName);
   const updated=info(s);
   db.exec('COMMIT');
   return updated;
  }catch(error){db.exec('ROLLBACK');throw error;}
 }
 function issue(res,s,access,refresh){res.setHeader('X-Suiji-User',s.user_id);if(s.mode==='cookie'){setCookies(res,access,refresh);return info(s);}return{...info(s),tokenType:'Bearer',accessToken:access,refreshToken:refresh,refreshExpiresAt:s.refresh_expires};}
 async function login(req,res,b){
  const mode=b.mode||'cookie';
  if(!['cookie','token'].includes(mode))throw problem('INVALID_AUTH_MODE','mode 必须是 cookie 或 token');
  if(mode==='cookie')requireOrigin(req);
  const username=typeof b.username==='string'?b.username.trim().toLowerCase():'';
  if(!/^[a-z0-9_\-.]{3,40}$/.test(username)||typeof b.password!=='string'||b.password.length>128)throw problem('INVALID_CREDENTIALS','用户名或密码错误',401);
  const address=clientAddress(req),ip='v3-login-ip:'+digest(address),pair='v3-login-pair:'+digest(address+' '+username);
  const checkLimits=()=>{
   if(res.destroyed)throw problem('LOGIN_CANCELLED','登录请求已取消');
   const n=now();
   checkLoginLimit(ip,60,n);
   checkLoginLimit(pair,10,n);
  };
  checkLimits();
  const u=db.prepare('SELECT * FROM users WHERE username=?').get(username);
  const valid=await verifyPassword(b.password,u?.password_hash,checkLimits)&&u&&!disabled.get(u.id);
  if(!valid){
   const n=now();
   recordAttempt(ip,n);
   const {attempts}=recordAttempt(pair,n);
   if(attempts>3&&!res.destroyed)await pause(Math.min((attempts-3)*100,600));
   throw problem('INVALID_CREDENTIALS','用户名或密码错误',401);
  }
  if(res.destroyed)return;
  const access=randomToken(),refresh=randomToken(),n=now();
  const device=typeof b.device==='string'?b.device.slice(0,100):mode==='cookie'?'网页':'客户端';
  let s;
  db.exec('BEGIN IMMEDIATE');
  try{
   if(db.prepare('SELECT password_hash FROM users WHERE id=?').get(u.id)?.password_hash!==u.password_hash)throw problem('CREDENTIALS_CHANGED','密码已变更，请重新登录',401);
   else if(disabled.get(u.id))throw problem('INVALID_CREDENTIALS','用户名或密码错误',401);
   s={id:randomUUID(),user_id:u.id,mode,csrf:randomToken(),access_expires:n+Math.min(accessMs,refreshMs),refresh_expires:n+refreshMs,username:u.username};
   db.prepare('INSERT INTO api_sessions VALUES(?,?,?,?,?,?,?,?,?,?,?,0)').run(s.id,u.id,mode,digest(access),digest(refresh),s.csrf,s.access_expires,s.refresh_expires,n,n,device);
   db.prepare('UPDATE api_sessions SET revoked=1 WHERE user_id=? AND revoked=0 AND id NOT IN (SELECT id FROM api_sessions WHERE user_id=? AND revoked=0 ORDER BY created_at DESC,rowid DESC LIMIT 10)').run(u.id,u.id);
   db.exec('COMMIT');
  }catch(error){db.exec('ROLLBACK');throw error;}
  return issue(res,s,access,refresh);
 }
 function authenticate(req,write=false){const mode=req.headers.authorization?'token':'cookie',token=requestToken(req,secure);if(!tokenOk(token))throw mode==='token'?problem('INVALID_TOKEN','无效的访问凭证',401):problem('UNAUTHENTICATED','请先登录',401);const s=db.prepare('SELECT s.*,u.username FROM api_sessions s JOIN users u ON u.id=s.user_id WHERE access_hash=?').get(digest(token));if(!s||s.revoked||s.mode!==mode||s.refresh_expires<=now())throw problem('INVALID_TOKEN','登录凭证已失效',401);if(s.access_expires<=now())throw problem('ACCESS_EXPIRED','访问凭证已过期，请刷新',401);requireAccount(req,s);if(write&&mode==='cookie'){requireOrigin(req);if(req.headers['x-csrf-token']!==s.csrf)throw problem('CSRF_REJECTED','请求校验失败',403);}if(s.last_seen<now()-60000)db.prepare('UPDATE api_sessions SET last_seen=? WHERE id=? AND last_seen<?').run(now(),s.id,now()-60000);return s;}
 function requireAccount(req,s){
  const expected=req.headers['x-suiji-user'];
  if(expected!==undefined&&expected!==s.user_id)throw problem('ACCOUNT_CHANGED','当前会话账号已变化，请重新载入账本',409);
 }
 function assertSession(s){
  const active=db.prepare('SELECT 1 FROM api_sessions WHERE id=? AND user_id=? AND mode=? AND access_hash=? AND revoked=0 AND access_expires>? AND refresh_expires>?').get(s.id,s.user_id,s.mode,s.access_hash,now(),now());
  if(!active||disabled.get(s.user_id))throw problem('INVALID_TOKEN','登录凭证已失效',401);
 }
 function requireAdmin(s){
  if(!admin.get(s.user_id))throw problem('ADMIN_REQUIRED','需要管理员权限',403);
 }
 function refresh(req,res,b){const mode=b.mode||'cookie';if(!['cookie','token'].includes(mode))throw problem('INVALID_AUTH_MODE','mode 无效');if(mode==='cookie'){requireOrigin(req);if(req.headers['x-suiji-refresh']!=='1')throw problem('CSRF_REJECTED','缺少刷新请求标记',403);}const token=requestToken(req,secure,b);if(!tokenOk(token))throw problem('INVALID_REFRESH','刷新凭证无效',401);const hash=digest(token),n=now();
  db.exec('BEGIN IMMEDIATE');
  try{
   const s=db.prepare('SELECT * FROM api_sessions WHERE refresh_hash=?').get(hash);
   if(!s){
    const used=db.prepare('SELECT t.*,s.user_id,s.mode FROM used_refresh_tokens t JOIN api_sessions s ON s.id=t.session_id WHERE t.token_hash=? AND t.expires_at>?').get(hash,n);
    if(used&&used.mode===mode){
     requireAccount(req,used);
     db.prepare('UPDATE api_sessions SET revoked=1 WHERE id=?').run(used.session_id);
     db.exec('COMMIT');
     if(mode==='cookie')setCookies(res,'','',true);
     throw problem('REFRESH_REUSED','刷新凭证被重复使用，此设备会话已撤销',401);
    }
    throw problem('INVALID_REFRESH','刷新凭证已失效',401);
   }
   if(s.revoked||s.mode!==mode||s.refresh_expires<=n||disabled.get(s.user_id))throw problem('INVALID_REFRESH','刷新凭证已失效',401);
   requireAccount(req,s);
   const access=randomToken(),refresh=randomToken(),expires=Math.min(n+accessMs,s.refresh_expires);
   db.prepare('INSERT INTO used_refresh_tokens VALUES(?,?,?)').run(hash,s.id,s.refresh_expires);
   db.prepare('UPDATE api_sessions SET access_hash=?,refresh_hash=?,access_expires=?,last_seen=? WHERE id=?').run(digest(access),digest(refresh),expires,n,s.id);
   db.exec('COMMIT');
   return issue(res,{...s,access_expires:expires},access,refresh);
  }catch(e){if(db.isTransaction)db.exec('ROLLBACK');throw e;}
 }
 function logout(req,res,s,all=false){db.exec('BEGIN IMMEDIATE');try{assertSession(s);if(all)db.prepare('UPDATE api_sessions SET revoked=1 WHERE user_id=?').run(s.user_id);else db.prepare('UPDATE api_sessions SET revoked=1 WHERE id=?').run(s.id);db.exec('COMMIT');}catch(e){db.exec('ROLLBACK');throw e;}if(s.mode==='cookie')setCookies(res,'','',true);return{ok:true};}
 async function password(req,res,s,b){rate('v1-password:'+s.user_id,10);try{passwordPolicy(b.newPassword);}catch(e){throw problem('INVALID_PASSWORD',e.message);}const u=db.prepare('SELECT password_hash FROM users WHERE id=?').get(s.user_id);if(!await verifyPassword(b.currentPassword,u.password_hash))throw problem('INVALID_PASSWORD','当前密码错误');const hash=await hashPassword(b.newPassword);db.exec('BEGIN IMMEDIATE');try{assertSession(s);if(!db.prepare('UPDATE users SET password_hash=? WHERE id=? AND password_hash=?').run(hash,s.user_id,u.password_hash).changes)throw problem('CREDENTIALS_CHANGED','密码已修改，请重新登录',409);db.prepare('UPDATE api_sessions SET revoked=1 WHERE user_id=?').run(s.user_id);db.prepare('DELETE FROM sessions WHERE user_id=?').run(s.user_id);db.exec('COMMIT');}catch(e){db.exec('ROLLBACK');throw e;}if(s.mode==='cookie')setCookies(res,'','',true);return{ok:true};}
 const limitSpeech=s=>rate('speech:'+s.user_id,60);
 return{login,refresh,authenticate,assertSession,requireAdmin,logout,password,info,changeProfile,limitSpeech};
}
