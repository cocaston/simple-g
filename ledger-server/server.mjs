import http from 'node:http';import {isIP} from 'node:net';import fs from 'node:fs/promises';import path from 'node:path';import {fileURLToPath} from 'node:url';import {randomUUID} from 'node:crypto';
import {openDatabase} from './db.mjs';import {apiV1} from './api-v1.mjs';import {maintainLedger,problem} from './ledger.mjs';
import {createTestAccounts} from './test-account.mjs';
import {config} from './config.mjs';
const root=path.join(path.dirname(fileURLToPath(import.meta.url)),'dist');
const mime={'.html':'text/html; charset=utf-8','.js':'text/javascript; charset=utf-8','.mjs':'text/javascript; charset=utf-8','.css':'text/css; charset=utf-8','.svg':'image/svg+xml','.txt':'text/plain; charset=utf-8','.json':'application/json; charset=utf-8'};
const loopback=new Set(['localhost','127.0.0.1','[::1]']);
function normalizeIp(value=''){return value.replace(/^::ffff:/i,'');}
export function createApp({db,origin=config.origin,secure=config.secureCookie,now=()=>Date.now(),accessMs=config.accessMs,refreshMs=config.refreshMs,corsOrigins=config.corsOrigins,trustedProxies=config.trustedProxies,retentionDays=config.retentionDays,enableTestAccounts=config.enableTestAccounts,testAccountPassword=config.testAccountPassword}={}){
 const appOrigin=new URL(origin);
 if(!['http:','https:'].includes(appOrigin.protocol)||appOrigin.username||appOrigin.password||appOrigin.pathname!=='/'||appOrigin.search||appOrigin.hash)throw Error('APP_ORIGIN 须为 HTTP 或 HTTPS 来源');
 if(secure?appOrigin.protocol!=='https:':!loopback.has(appOrigin.hostname))throw Error('非本机地址须配置 HTTPS APP_ORIGIN 及 COOKIE_SECURE=true');
 const allowed=new Set([appOrigin.origin,...corsOrigins.map(o=>new URL(o).origin)]);
 const proxies=new Set(trustedProxies.map(normalizeIp));
 if([...proxies].some(ip=>!isIP(ip)))throw Error('TRUSTED_PROXIES 须为逗号分隔的 IP 地址');
 const clientAddress=req=>{
  const peer=normalizeIp(req.socket.remoteAddress);
  const forwarded=typeof req.headers['x-forwarded-for']==='string'?normalizeIp(req.headers['x-forwarded-for'].split(',').at(-1).trim()):'';
  return proxies.has(peer)&&isIP(forwarded)?forwarded:peer;
 };
 if(!Number.isSafeInteger(retentionDays)||retentionDays<1||retentionDays>3650)throw Error('LEDGER_HISTORY_DAYS 须为 1–3650 之间的整数');
 const {requestTimeout,headersTimeout,keepAliveTimeout}=config;
 const testAccounts=enableTestAccounts?createTestAccounts(now,testAccountPassword):undefined;
 const ownDatabase=!db;
 db??=openDatabase();
 const checkReady=()=>{try{db.prepare('SELECT id FROM users LIMIT 1').get();}catch(e){console.error('Database readiness failed:',e.code||e.name);throw problem('DATABASE_UNAVAILABLE','数据库暂时不可用',503);}};
 const api=apiV1({db,origin:appOrigin.origin,secure,now,accessMs,refreshMs,clientAddress,testAccounts});
 const server=http.createServer(async(req,res)=>{const requestId=randomUUID();res.setHeader('X-Request-Id',requestId);res.setHeader('X-Content-Type-Options','nosniff');res.setHeader('Referrer-Policy','same-origin');res.setHeader('X-Frame-Options','DENY');res.setHeader('Content-Security-Policy',"default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'");res.setHeader('Cache-Control','no-store');if(secure)res.setHeader('Strict-Transport-Security','max-age=31536000');try{const url=new URL(req.url,appOrigin),p=url.pathname;if(req.headers.host!==appOrigin.host&&!['/api/health','/api/v1/health'].includes(p))throw problem('HOST_REJECTED','访问地址与 APP_ORIGIN 不匹配');
 if(p.startsWith('/api/')){const requestOrigin=req.headers.origin;if(requestOrigin){if(!allowed.has(requestOrigin))throw problem('ORIGIN_REJECTED','请求来源不被允许',403);res.setHeader('Access-Control-Allow-Origin',requestOrigin);res.setHeader('Access-Control-Allow-Credentials','true');res.setHeader('Vary','Origin');res.setHeader('Access-Control-Expose-Headers','X-Request-Id,Idempotency-Replayed,X-Suiji-User,Retry-After');}if(req.method==='OPTIONS'){res.writeHead(204,{'Access-Control-Allow-Methods':'GET,POST,PATCH,DELETE,OPTIONS','Access-Control-Allow-Headers':'Content-Type,Authorization,Idempotency-Key,X-CSRF-Token,X-Suiji-Refresh,X-Suiji-User','Access-Control-Max-Age':'600'});return res.end();}
 if(['/api/health','/api/v1/health'].includes(p)&&req.method==='GET'){checkReady();res.writeHead(200,{'Content-Type':'application/json'});return res.end(JSON.stringify({ok:true,apiVersion:'v1'}));}if(p.startsWith('/api/v1/'))return await api(req,res,url);throw problem('API_VERSION_REQUIRED','请使用 /api/v1 接口',410);}
 if(!['GET','HEAD'].includes(req.method))throw problem('METHOD_NOT_ALLOWED','不支持的请求方法',405);let decoded;try{decoded=decodeURIComponent(p);}catch{throw problem('INVALID_PATH','地址无效');}const file=path.resolve(root,'.'+(decoded==='/'?'/index.html':decoded));if(!file.startsWith(root+path.sep))throw problem('FORBIDDEN','禁止访问',403);let content;try{content=await fs.readFile(file);}catch{throw problem('NOT_FOUND','文件不存在',404);}res.writeHead(200,{'Content-Type':mime[path.extname(file)]||'application/octet-stream'});res.end(req.method==='HEAD'?undefined:content);
 }catch(e){if(res.destroyed)return;if(res.headersSent){res.destroy();return;}const status=e.status||500;if(status===500)console.error('Request failed:',requestId,e.code||e.name);if(e.retryAfter)res.setHeader('Retry-After',String(e.retryAfter));res.writeHead(status,{'Content-Type':'application/json; charset=utf-8'});res.end(JSON.stringify({error:{code:status===500?'INTERNAL_ERROR':e.code||'BAD_REQUEST',message:status===500?'服务器暂时无法处理请求':e.message,...e.details?{details:e.details}:{}},requestId}));}});
 if(testAccounts)server.on('close',()=>testAccounts.close());
 server.requestTimeout=requestTimeout;server.headersTimeout=headersTimeout;server.keepAliveTimeout=keepAliveTimeout;const timer=setInterval(()=>{try{const n=now();db.prepare('DELETE FROM used_refresh_tokens WHERE expires_at<?').run(n);db.prepare('DELETE FROM api_sessions WHERE refresh_expires<?').run(n-86400000);db.prepare('DELETE FROM idempotency_v1 WHERE created_at<?').run(n-7*86400000);db.prepare('DELETE FROM rate_limits WHERE started_at<?').run(n-86400000);maintainLedger(db,n,retentionDays);}catch(e){console.error('Database maintenance failed:',e.code||e.name);}},600000);timer.unref();server.on('close',()=>{clearInterval(timer);if(ownDatabase)db.close();});return server;
}
if(process.argv[1]&&path.resolve(process.argv[1])===fileURLToPath(import.meta.url)){const {host,port}=config,app=createApp();app.listen(port,host,()=>console.log(`随记统一 API v1 已启动，端口 ${app.address().port}`));for(const signal of ['SIGTERM','SIGINT'])process.on(signal,()=>app.close(()=>process.exit(0)));}
