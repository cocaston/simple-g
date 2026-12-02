import {MAX_BACKUP_BYTES} from './dist/core.mjs';
import {digest} from './auth.mjs';import {authService,requestToken} from './api-auth.mjs';import {problem,applyOperations,createTransaction,listTransactions,categories,getEntity,snapshot,syncChanges,statistics,restoreBackup,exportBackup,ledgerUsage,checkLedgerCapacity} from './ledger.mjs';
import {TEST_SESSION_MS,TEST_TOKEN_PREFIX} from './test-account.mjs';
import {accountAdmin} from './account-admin.mjs';
 async function body(req,max=10*1024*1024){if(!/^application\/json(?:;|$)/i.test(req.headers['content-type']||''))throw problem('JSON_REQUIRED','请使用 application/json',415);if(Number(req.headers['content-length'])>max)throw problem('PAYLOAD_TOO_LARGE','请求超过大小限制',413);let size=0,chunks=[];for await(const c of req){size+=c.length;if(size>max)throw problem('PAYLOAD_TOO_LARGE','请求超过大小限制',413);chunks.push(c);}let value;try{value=JSON.parse(Buffer.concat(chunks).toString('utf8'));}catch{throw problem('INVALID_JSON','JSON 格式不正确');}if(!value||typeof value!=='object'||Array.isArray(value))throw problem('INVALID_JSON','请求内容须为对象');return value;}
export function apiV1(options){
 const {testAccounts,secure}=options;
 const normal=createHandler({...options,testAccounts:undefined});
 const temporary=testAccounts&&createHandler({...options,db:testAccounts.db,tokenPrefix:TEST_TOKEN_PREFIX,refreshMs:Math.min(options.refreshMs??Infinity,TEST_SESSION_MS)});
 return async (req,res,url)=>{
  if(req.method==='POST'&&url.pathname==='/api/v1/auth/login'){
   const input=await body(req,4096);
   const isTest=typeof input.username==='string'&&input.username.trim().toLowerCase()==='test';
   if(isTest&&!temporary)throw problem('TEST_DISABLED','此服务器未启用公开测试账号',403);
   return (isTest?temporary:normal)(req,res,url,input);
  }
  const input=req.method==='POST'&&url.pathname==='/api/v1/auth/refresh'?await body(req,2048):undefined;
  const credential=requestToken(req,secure,input);
  const handler=temporary&&typeof credential==='string'&&credential.startsWith(TEST_TOKEN_PREFIX)?temporary:normal;
  return handler(req,res,url,input);
 };
}
function createHandler(options){const {db,now,testAccounts}=options,auth=authService(options);
 const admin=testAccounts?null:accountAdmin(db,auth);
 const readWriteBody=req=>body(req,testAccounts?256*1024:undefined);
 function send(res,status,data,max){if(res.destroyed)return;const encoded=JSON.stringify(data);if(max&&Buffer.byteLength(encoded)>max)throw problem('LEDGER_CAPACITY','账本超过 JSON 备份容量，请减少活动记录或使用整库 SQLite 备份',413);res.writeHead(status,{'Content-Type':'application/json; charset=utf-8'});res.end(encoded);}
 function write(req,res,s,b,status,work){const key=req.headers['idempotency-key'];if(typeof key!=='string'||!/^[A-Za-z0-9_.:-]{8,100}$/.test(key))throw problem('IDEMPOTENCY_REQUIRED','请提供 8–100 位 Idempotency-Key');const hash=digest(req.method+' '+req.url+' '+JSON.stringify(b));db.exec('BEGIN IMMEDIATE');try{auth.assertSession(s);const previous=db.prepare('SELECT * FROM idempotency_v1 WHERE user_id=? AND key=?').get(s.user_id,key);if(previous){if(previous.request_hash!==hash)throw problem('IDEMPOTENCY_CONFLICT','此幂等键已用于不同请求',409);db.exec('COMMIT');res.setHeader('Idempotency-Replayed','true');return send(res,previous.status,JSON.parse(previous.response));}const usage=ledgerUsage(db,s.user_id);const result=work();checkLedgerCapacity(db,s.user_id,usage);testAccounts?.enforceLimits(s.user_id);db.prepare('INSERT INTO idempotency_v1 VALUES(?,?,?,?,?,?)').run(s.user_id,key,hash,JSON.stringify(result),status,now());db.exec('COMMIT');return send(res,status,result);}catch(e){if(db.isTransaction)db.exec('ROLLBACK');throw e;}}
 return async function handle(req,res,url,input){const p=url.pathname.slice('/api/v1'.length),method=req.method;
 if(p==='/health'&&method==='GET')return send(res,200,{ok:true,apiVersion:'v1'});
 if(p==='/auth/login'&&method==='POST')return send(res,200,await auth.login(req,res,input));
 if(p==='/auth/refresh'&&method==='POST')return send(res,200,auth.refresh(req,res,input));
 const s=auth.authenticate(req,!['GET','HEAD'].includes(method)),user=s.user_id;res.setHeader('X-Suiji-User',user);
 if(p==='/auth/me'&&method==='GET')return send(res,200,auth.info(s));
 if(p==='/auth/logout'&&method==='POST'){const b=await body(req,1024);return send(res,200,auth.logout(req,res,s,b.allSessions===true));}
 if(testAccounts&&!['/snapshot','/sync','/statistics','/batch'].includes(p)&&!/^\/(transactions|categories)(\/[^/]+(\/restore)?)?$/.test(p))throw problem('TEST_RESTRICTED','测试账号仅可使用临时账目、分类和统计',403);
 if(admin&&p.startsWith('/admin/')){
  const result=await admin(req,s,p,url.searchParams,body);
  return send(res,result.status,result.data);
 }
 if(p==='/auth/password'&&method==='POST')return send(res,200,await auth.password(req,res,s,await body(req,2048)));
 if(p==='/auth/sessions'&&method==='GET')return send(res,200,{items:db.prepare('SELECT id,device,mode,last_seen,created_at FROM api_sessions WHERE user_id=? AND revoked=0 AND refresh_expires>? ORDER BY created_at DESC').all(user,now()).map(r=>({id:r.id,device:r.device,mode:r.mode,lastSeen:r.last_seen,createdAt:r.created_at,current:r.id===s.id}))});
 const sessionMatch=p.match(/^\/auth\/sessions\/([^/]+)$/);if(sessionMatch&&method==='DELETE'){db.exec('BEGIN IMMEDIATE');try{auth.assertSession(s);const result=db.prepare('UPDATE api_sessions SET revoked=1 WHERE id=? AND user_id=?').run(sessionMatch[1],user);if(!result.changes)throw problem('NOT_FOUND','会话不存在',404);db.exec('COMMIT');}catch(error){db.exec('ROLLBACK');throw error;}return send(res,200,{ok:true});}
 if(p==='/snapshot'&&method==='GET')return send(res,200,snapshot(db,user,url.searchParams));
 if(p==='/sync'&&method==='GET')return send(res,200,syncChanges(db,user,url.searchParams));
 if(p==='/statistics'&&method==='GET')return send(res,200,statistics(db,user,url.searchParams));
 if(p==='/categories'&&method==='GET')return send(res,200,{items:categories(db,user)});
 if(p==='/transactions'&&method==='GET')return send(res,200,listTransactions(db,user,url.searchParams));
 const restoreMatch=p.match(/^\/(transactions|categories)\/([^/]+)\/restore$/);if(restoreMatch&&method==='POST'){const b=await readWriteBody(req),entity=restoreMatch[1]==='categories'?'category':'transaction';return write(req,res,s,b,200,()=>{const result=applyOperations(db,user,[{entity,id:restoreMatch[2],action:'restore',version:b.version,data:b}],new Date(now()).toISOString());return{data:result.events.at(-1).data,cursor:result.cursor};});}
 const match=p.match(/^\/(transactions|categories)(?:\/([^/]+))?$/);
 if(p==='/transactions'&&method==='POST'){
  const b=await readWriteBody(req);
  return write(req,res,s,b,201,()=>{
   const result=createTransaction(db,user,b,new Date(now()).toISOString());
   return{data:result.events.at(-1).data,cursor:result.cursor};
  });
 }
 if(match){const entity=match[1]==='categories'?'category':'transaction',id=match[2];if(id&&method==='GET')return send(res,200,{data:getEntity(db,user,entity,id)});if((!id&&method==='POST')||(id&&['PATCH','DELETE'].includes(method))){const b=await readWriteBody(req),status=method==='POST'?201:200;return write(req,res,s,b,status,()=>{const result=applyOperations(db,user,[{entity,action:method==='POST'?'create':method==='PATCH'?'update':'delete',id:id||b.id,version:b.version,data:b,replacementId:b.replacementId}],new Date(now()).toISOString());const event=result.events.at(-1);return{data:event.data,cursor:result.cursor};});}}
 if(p==='/batch'&&method==='POST'){const b=await readWriteBody(req);if(testAccounts&&b.operations?.length>100)throw problem('TEST_LIMIT','测试账号每批最多 100 个操作',413);return write(req,res,s,b,200,()=>applyOperations(db,user,b.operations,new Date(now()).toISOString()));}
 if(p==='/backups/export'&&method==='GET')return send(res,200,exportBackup(db,user,now()),MAX_BACKUP_BYTES-256);
 if(p==='/backups/restore'&&method==='POST'){const b=await body(req,MAX_BACKUP_BYTES);return write(req,res,s,b,200,()=>restoreBackup(db,user,b,new Date(now()).toISOString()));}
 throw problem('NOT_FOUND','API 接口不存在',404);
 };
}
