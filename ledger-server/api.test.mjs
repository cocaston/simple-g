import test from 'node:test';import assert from 'node:assert/strict';import http from 'node:http';import fs from 'node:fs';import path from 'node:path';import {createHash,generateKeyPairSync,randomUUID,sign} from 'node:crypto';import {DatabaseSync} from 'node:sqlite';
import {createApp} from './server.mjs';import {openDatabase,createUser} from './db.mjs';import {hashPassword,randomToken} from './auth.mjs';import {SuijiClient,PersistentOutbox} from './dist/api-client.mjs';import {defaults} from './dist/core.mjs';
import {spawnSync} from 'node:child_process';
import {authService} from './api-auth.mjs';
const password=randomToken(),passwordHash=await hashPassword(password);
async function fixture(t, options={}){const root=path.resolve(process.env.TEST_WORK_DIR||'work');fs.mkdirSync(root,{recursive:true});const dir=fs.mkdtempSync(path.join(root,'v1-test-')),db=openDatabase(path.join(dir,'app.sqlite'));createUser(db,{id:'alice',username:'alice',passwordHash});createUser(db,{id:'bob',username:'bob',passwordHash});let clock=Date.now();const app=createApp({db,origin:'http://localhost',secure:false,now:()=>clock,accessMs:1000,refreshMs:10000,corsOrigins:['https://web.example.com'],...options});await new Promise(r=>app.listen(0,'127.0.0.1',r));const port=app.address().port;t.after(async()=>{await new Promise(r=>app.close(r));db.close();if(dir.startsWith(root+path.sep))fs.rmSync(dir,{recursive:true,force:true});});
 const request=(method,p,body,headers={})=>new Promise((resolve,reject)=>{const binary=Buffer.isBuffer(body),encoded=body===undefined?undefined:binary?body:JSON.stringify(body);const r=http.request({host:'127.0.0.1',port,path:p,method,headers:{Host:'localhost',...encoded!==undefined?{'Content-Type':binary?'application/octet-stream':'application/json','Content-Length':Buffer.byteLength(encoded)}:{},...headers}},res=>{let text='';res.on('data',c=>text+=c);res.on('end',()=>{let data;try{data=JSON.parse(text);}catch{data=text;}resolve({status:res.statusCode,data,headers:res.headers});});});r.on('error',reject);r.end(encoded);});
 async function login(username='alice',mode='token'){const r=await request('POST','/api/v1/auth/login',{username,password,mode,device:'test'},mode==='cookie'?{Origin:'http://localhost'}:{});assert.equal(r.status,200,JSON.stringify(r.data));return r;}
 const auth=r=>({Authorization:'Bearer '+r.data.accessToken});const write=(r,key=randomUUID())=>({...auth(r),'Idempotency-Key':key});return{db,request,login,auth,write,advance:n=>clock+=n,dir,port};}
const transaction=(extra={})=>({id:randomUUID(),date:'2026-11-30',kind:'expense',cents:1250,category:'food',note:'午饭',...extra});
test('online speech authenticates and sends just one validated wave file to DeepSeek',async t=>{
 const route='/api/v1/speech/transcribe';
 const wav=Buffer.from('524946462800000057415645666d74201000000001000100803e0000007d00000200100064617461040000000080ff7f','hex');
 let calls=0,fail=false;
 const request=async (url,options)=>{
  calls++;
  assert.equal(url,'https://api.deepseek.com/v1/tools/asr');
  assert.equal(options.method,'POST');
  assert.deepEqual(options.headers,{Authorization:'Bearer test-server-key'});
  assert.equal(options.redirect,'error');
  assert.deepEqual([...options.body.keys()],['file']);
  const file=options.body.get('file');
  assert.equal(file.name,'speech.wav');
  assert.equal(file.type,'audio/wav');
  assert.deepEqual(Buffer.from(await file.arrayBuffer()),wav);
  return fail?Response.json({error:'private provider error'}, {status:503}):
   Response.json({request_id:'provider-id',text:' 午饭二十五元 ',duration_ms:1});
 };
 const f=await fixture(t,{accessMs:120_000,refreshMs:180_000,speech:{apiKey:'test-server-key',request}});
 const auth=f.auth(await f.login());
 const headers={...auth,'Content-Type':'audio/wav'};
 assert.equal((await f.request('POST',route,wav,{'Content-Type':'audio/wav'})).status,401);
 assert.equal((await f.request('POST',route,wav,{...headers,'X-Suiji-User':'bob'})).status,409);
 assert.equal((await f.request('POST',route,wav,auth)).status,415);
 assert.equal((await f.request('POST',route,Buffer.from('bad wav'),headers)).status,400);
 assert.equal((await f.request('POST',route,Buffer.alloc(1_920_045),headers)).status,413);
 assert.equal(calls,0);
 const result=await f.request('POST',route,wav,headers);
 assert.deepEqual(result.data,{text:'午饭二十五元'});
 assert.equal(result.headers['cache-control'],'no-store');
 assert.equal(calls,1);
 fail=true;
 const failure=await f.request('POST',route,wav,headers);
 assert.equal(failure.status,502);
 assert.equal(failure.data.error.code,'SPEECH_UNAVAILABLE');
 assert.ok(!JSON.stringify(failure.data).includes('private provider error'));
 assert.equal(calls,2);
 f.db.prepare('UPDATE rate_limits SET attempts=60 WHERE key=?').run('speech:alice');
 assert.equal((await f.request('POST',route,wav,headers)).status,429);
 assert.equal(calls,2);

 const previous=f.db.prepare('SELECT last_seen FROM api_sessions WHERE user_id=?').get('alice').last_seen;
 f.advance(61_000);
 const upload=http.request({host:'127.0.0.1',port:f.port,path:route,method:'POST',
  headers:{Host:'localhost',...headers,'Content-Length':wav.length}});
 const status=new Promise(resolve=>{
  upload.on('response',incoming=>{
   incoming.resume();
   resolve(incoming.statusCode);
  });
  upload.on('error',()=>resolve(0));
 });
 try {
  upload.write(wav.subarray(0,44));
  const authenticated=()=>f.db.prepare('SELECT last_seen FROM api_sessions WHERE user_id=?').get('alice').last_seen>previous;
  for(let tries=0;tries<100&&!authenticated();tries++) await new Promise(resolve=>setTimeout(resolve,10));
  assert.ok(authenticated(),'请求已通过首次鉴权，尚未上传完整录音');
  f.db.prepare('UPDATE api_sessions SET revoked=1 WHERE user_id=?').run('alice');
  upload.end(wav.subarray(44));
  assert.equal(await status,401);
  assert.equal(calls,2);
 } finally {
  upload.destroy();
 }
});

test('online speech stays disabled when the server key is absent',async t=>{
 const f=await fixture(t,{speech:{apiKey:'',request:()=>assert.fail('provider called without a key')}});
 const auth=f.auth(await f.login());
 const result=await f.request('POST','/api/v1/speech/transcribe',Buffer.from('example'),{...auth,'Content-Type':'audio/wav'});
 assert.equal(result.status,503);
 assert.equal(result.data.error.code,'SPEECH_DISABLED');
});

test('Android releases are signed and restricted to the configured accounts',async t=>{
 const root=path.resolve(process.env.TEST_WORK_DIR||'work');
 fs.mkdirSync(root,{recursive:true});
 const directory=fs.mkdtempSync(path.join(root,'android-releases-'));
 t.after(()=>fs.rmSync(directory,{recursive:true,force:true}));
 const {privateKey,publicKey}=generateKeyPairSync('rsa',{modulusLength:2048});
 const f=await fixture(t,{accessMs:60_000,refreshMs:120_000,
  updates:{directory,publicKey:publicKey.export({type:'spki',format:'der'}).toString('base64')}});
 createUser(f.db,{id:'publisher',username:'publisher',passwordHash,administrator:true});
 const publisher=await f.login('publisher','cookie'), alice=await f.login(), bob=await f.login('bob');
 const admin={Cookie:publisher.headers['set-cookie'].map(cookie=>cookie.split(';')[0]).join('; '),
  Origin:'http://localhost','X-CSRF-Token':publisher.data.csrfToken};
 const packageName='org.example.suiji', releases='/api/v1/admin/android-releases';
 const rootRoute='/api/v1/app-updates/android';
 const check=(since=11,sdk=35,id=packageName)=>`${rootRoute}?packageName=${id}&versionCode=${since}&sdk=${sdk}`;
 const apk=code=>`${rootRoute}/${code}/apk`;
 const publish=(code,accountNumbers,audience='selected',enabled=true)=>f.request('PATCH',`${releases}/${code}`,{audience,enabled,accountNumbers},admin);
 const payload=code=>`test package ${code}`;
 const stage=(versionCode,minSdk,valid=true)=>{
  const bytes=Buffer.from(payload(versionCode));
  const data=Buffer.from(JSON.stringify({packageName,versionCode,versionName:`1.8.${versionCode-11}`,minSdk,
   size:bytes.length,sha256:createHash('sha256').update(bytes).digest('hex'),notes:'测试'}));
  fs.writeFileSync(path.join(directory,`${versionCode}.apk`),bytes);
  fs.writeFileSync(path.join(directory,`${versionCode}.json`),JSON.stringify({manifest:data.toString('base64'),
   signature:(valid ? sign('sha256',data,privateKey) : Buffer.alloc(256)).toString('base64')}));
 };
 for (const [code,sdk] of [[12,26],[13,36]]) {
  stage(code,sdk);
  assert.equal((await f.request('POST',releases,{versionCode:code},admin)).status,201);
 }
 stage(14,26,false);
 assert.equal((await f.request('POST',releases,{versionCode:14},admin)).data.error.code,'INVALID_UPDATE_SIGNATURE');
 stage(14,26);
 fs.writeFileSync(path.join(directory,'14.apk'),Buffer.from(payload(14).replace('test','fake')));
 assert.equal((await f.request('POST',releases,{versionCode:14},admin)).data.error.code,'INVALID_UPDATE_APK');
 assert.equal((await f.request('POST',releases,{versionCode:15},f.auth(alice))).status,403);
 assert.equal((await f.request('PATCH',`${releases}/12`,{audience:'all',enabled:true,accountNumbers:[]},
  {...admin,'X-CSRF-Token':''})).status,403);
 assert.deepEqual((await f.request('GET',check(),undefined,f.auth(alice))).data,{update:null});
 const aliceNumber=alice.data.accountNumber;
 const recipientRoute=releases+'/recipient', uploadRoute=releases+'/upload';
 assert.equal((await f.request('POST',recipientRoute,{accountNumber:aliceNumber},f.auth(bob))).status,403);
 assert.deepEqual((await f.request('POST',recipientRoute,{accountNumber:aliceNumber},admin)).data,
  {recipient:{accountNumber:aliceNumber,displayName:null}});
 assert.deepEqual((await f.request('POST',recipientRoute,{accountNumber:'90000000'},admin)).data,{recipient:null});
 stage(15,26,false);
 const uploadBody=()=>Buffer.concat([fs.readFileSync(path.join(directory,'15.json')),Buffer.from('\n'+payload(15))]);
 assert.equal((await f.request('POST',uploadRoute,uploadBody())).status,401);
 assert.equal((await f.request('POST',uploadRoute,uploadBody(),f.auth(alice))).status,403);
 assert.equal((await f.request('POST',uploadRoute,uploadBody(),{...admin,'X-CSRF-Token':''})).status,403);
 assert.equal((await f.request('POST',uploadRoute,Buffer.alloc(33*1024),admin)).status,413);
 assert.equal((await f.request('POST',uploadRoute,uploadBody(),admin)).data.error.code,'INVALID_UPDATE_SIGNATURE');
 stage(15,26);
 const file=uploadBody(), tampered=Buffer.from(file);
 tampered[tampered.length-1]^=1;
 assert.equal((await f.request('POST',uploadRoute,tampered,admin)).data.error.code,'INVALID_UPDATE_APK');
 assert.equal((await f.request('POST',uploadRoute,file.subarray(0,-1),admin)).data.error.code,'INVALID_UPDATE_APK');
 const hasPartialUpload=()=>fs.readdirSync(directory).some(name=>name.startsWith('.upload-'));
 const waitUntil=async predicate=>{
  for (let attempts=0;attempts<100&&!predicate();attempts++) await new Promise(resolve=>setTimeout(resolve,10));
  assert.ok(predicate());
 };
 const interrupted=http.request({host:'127.0.0.1',port:f.port,path:uploadRoute,method:'POST',
  headers:{Host:'localhost','Content-Type':'application/octet-stream','Content-Length':file.length,...admin}});
 interrupted.on('error',()=>{});
 try {
  interrupted.write(file.subarray(0,-1));
  await waitUntil(hasPartialUpload);
 } finally { interrupted.destroy(); }
 await waitUntil(()=>!hasPartialUpload());
 assert.ok(fs.readdirSync(directory).every(name=>!name.startsWith('.upload-')&&!name.startsWith('15-')));
 fs.unlinkSync(path.join(directory,'15.apk'));
 fs.unlinkSync(path.join(directory,'15.json'));
 const uploaded=await f.request('POST',uploadRoute,file,admin);
 assert.equal(uploaded.status,201,JSON.stringify(uploaded.data));
 assert.equal(uploaded.data.release.enabled,false);
 assert.deepEqual(uploaded.data.release.accountNumbers,[]);
 assert.equal((await f.request('GET',apk(15),undefined,f.auth(alice))).status,404);
 assert.equal((await f.request('POST',uploadRoute,file,admin)).status,409);
 const uploadedFile=fs.readdirSync(directory).find(name=>name.startsWith('15-'));
 assert.equal(fs.statSync(path.join(directory,uploadedFile)).mode&0o777,0o600);
 assert.equal((await f.request('GET','/'+uploadedFile)).status,404);
 const lookup=`/api/v1/admin/users?accountNumber=${aliceNumber}`;
 assert.equal((await f.request('GET',lookup,undefined,f.auth(bob))).status,403);
 assert.deepEqual((await f.request('GET',lookup,undefined,admin)).data.items.map(user=>user.id),[alice.data.userId]);
 assert.equal((await publish(12,['90000000'])).data.error.code,'UNKNOWN_ACCOUNT_NUMBER');
 assert.equal((await publish(12,[aliceNumber,aliceNumber])).status,200);
 assert.equal((await publish(13,[aliceNumber])).status,200);
 const offer=async (target,since=11,sdk=35,pkg=packageName)=>{
  const result=await f.request('GET',check(since,sdk,pkg),undefined,f.auth(target));
  assert.equal(result.status,200);
  assert.equal(result.headers['cache-control'],'no-store');
  const update=result.data.update;
  return update && JSON.parse(Buffer.from(update.manifest,'base64')).versionCode;
 };
 assert.equal(await offer(alice),12);
 assert.equal(await offer(alice,11,36),13);
 assert.equal(await offer(alice,12,35),null);
 assert.equal(await offer(alice,11,35,'org.example.other'),null);
 assert.equal(await offer(bob),null);
 assert.equal((await f.request('GET',apk(12))).status,401);
 assert.equal((await f.request('GET',apk(12),undefined,f.auth(bob))).status,404);
 assert.equal((await f.request('GET',apk(12),undefined,{...f.auth(bob),'X-Suiji-User':alice.data.userId})).status,409);
 const download=await f.request('GET',apk(12),undefined,f.auth(alice));
 assert.equal(download.status,200);
 assert.equal(download.data,payload(12));
 assert.equal(download.headers['content-type'],'application/vnd.android.package-archive');
 assert.equal(download.headers['x-suiji-user'],alice.data.userId);
 assert.equal((await publish(12,[],'all')).status,200);
 assert.equal(await offer(bob),12);
 assert.equal((await publish(12,[],'all',false)).status,200);
 assert.equal(await offer(bob),null);
 assert.equal((await f.request('GET',apk(12),undefined,f.auth(alice))).status,404);
 assert.equal((await publish(15,[aliceNumber])).status,200);
 assert.equal(await offer(alice),15);
 assert.equal(await offer(bob),null);
 assert.equal((await f.request('GET',apk(15),undefined,f.auth(bob))).status,404);
 assert.equal((await f.request('GET',apk(15),undefined,f.auth(alice))).data,payload(15));
 assert.equal((await publish(15,[],'selected',false)).status,200);
});
test('profile display names can repeat without changing account IDs or login names',async t=>{
 const f=await fixture(t);
 const alice=await f.login(),bob=await f.login('bob');
 const me='/api/v1/auth/me',profile='/api/v1/auth/profile';
 assert.equal(alice.data.displayName,'alice');
 assert.match(alice.data.accountNumber,/^[1-9][0-9]{7}$/);
 assert.match(bob.data.accountNumber,/^[1-9][0-9]{7}$/);
 assert.notEqual(alice.data.accountNumber,bob.data.accountNumber);
 assert.equal((await f.request('GET',me,undefined,f.auth(alice))).data.accountNumber,alice.data.accountNumber);
 assert.equal((await f.request('POST',profile,{displayName:'小记'})).status,401);
 assert.equal((await f.request('POST',profile,{displayName:'  '},f.auth(alice))).status,400);
 assert.equal((await f.request('POST',profile,{displayName:'小记'},{...f.auth(alice),'X-Suiji-User':'bob'})).status,409);
 const updated=await f.request('POST',profile,{displayName:' 小记 ',userId:'bob'},f.auth(alice));
 assert.equal(updated.status,200);
 assert.equal(updated.data.userId,alice.data.userId);
 assert.equal(updated.data.accountNumber,alice.data.accountNumber);
 assert.equal(updated.data.username,alice.data.username);
 assert.equal(updated.data.displayName,'小记');
 assert.equal((await f.request('GET',me,undefined,f.auth(bob))).data.displayName,'bob');
 assert.equal((await f.request('POST',profile,{displayName:'小记'},f.auth(bob))).data.displayName,'小记');
 const signedInAgain=await f.login();
 assert.equal(signedInAgain.data.displayName,'小记');
 assert.equal(signedInAgain.data.accountNumber,alice.data.accountNumber);
 assert.notEqual(signedInAgain.data.userId,bob.data.userId);
});
test('database upgrade assigns one permanent number to each existing or new user',t=>{
 const root=path.resolve(process.env.TEST_WORK_DIR||'work');
 fs.mkdirSync(root,{recursive:true});
 const dir=fs.mkdtempSync(path.join(root,'user-numbers-')),file=path.join(dir,'old.sqlite');
 t.after(()=>fs.rmSync(dir,{recursive:true,force:true}));
 const old=new DatabaseSync(file);
 old.exec('CREATE TABLE users(id TEXT PRIMARY KEY,username TEXT NOT NULL UNIQUE,password_hash TEXT NOT NULL,created_at INTEGER NOT NULL)');
 const add=old.prepare('INSERT INTO users VALUES(?,?,?,?)');
 add.run('legacy-a','legacy-a',passwordHash,0);
 add.run('legacy-b','legacy-b',passwordHash,1);
 old.close();

 const db=openDatabase(file);
 const numbers=()=>db.prepare('SELECT user_id,number FROM user_numbers ORDER BY number').all();
 const previous=numbers();
 assert.deepEqual(previous.map(row=>row.user_id),['legacy-a','legacy-b']);
 assert.notEqual(previous[0].number,previous[1].number);
 assert.throws(()=>db.prepare('INSERT INTO user_numbers(user_id) VALUES(?)').run('legacy-a'),/UNIQUE constraint failed/);
 createUser(db,{id:'new-user',username:'new-user',passwordHash});
 const updated=numbers();
 assert.deepEqual(updated.slice(0,2),previous);
 assert.equal(updated[2].user_id,'new-user');
 assert.equal(new Set(updated.map(row=>row.number)).size,3);
 db.close();

 const reopened=openDatabase(file);
 try{
  assert.deepEqual(reopened.prepare('SELECT user_id,number FROM user_numbers ORDER BY number').all(),updated);
 }finally{reopened.close();}
});
test('administrators create and disable regular users without gaining ledger access',async t=>{
 const f=await fixture(t);
 createUser(f.db,{id:'administrator',username:'administrator',passwordHash,administrator:true});
 const regular=await f.login();
 const admin=await f.login('administrator','cookie');
 const cookie=admin.headers['set-cookie'].map(value=>value.split(';')[0]).join('; ');
 const adminHeaders={Cookie:cookie,Origin:'http://localhost','X-CSRF-Token':admin.data.csrfToken};
 assert.equal(admin.data.role,'admin');
 assert.equal(regular.data.role,'user');
 const accounts='/api/v1/admin/users';
 assert.equal((await f.request('GET',accounts)).status,401);
 assert.equal((await f.request('GET',accounts,undefined,f.auth(regular))).status,403);
 const page=await f.request('GET',accounts+'?limit=1',undefined,adminHeaders);
 assert.equal(page.status,200);
 assert.equal(page.data.items.length,1);
 assert.equal(page.data.items[0].username,page.data.nextAfter);
 const following=await f.request('GET',accounts+'?after='+page.data.nextAfter,undefined,adminHeaders);
 assert.equal(following.data.items.length,2);
 assert.ok(!JSON.stringify(following.data).includes(passwordHash));
 assert.equal((await f.request('POST',accounts,{username:'added',password},{Cookie:cookie,Origin:'http://localhost'})).status,403);
 const create=await f.request('POST',accounts,{username:'added',password,administrator:true,role:'admin'},adminHeaders);
 assert.equal(create.status,201);
 assert.equal(create.data.user.role,'user');
 assert.equal((await f.request('POST',accounts,{username:'added',password},adminHeaders)).status,409);
 assert.match(f.db.prepare('SELECT password_hash FROM users WHERE username=?').get('added').password_hash,/^scrypt:/);
 const added=await f.login('added');
 const row=transaction();
 assert.equal((await f.request('POST','/api/v1/transactions',row,f.write(added))).status,201);
 assert.equal((await f.request('GET','/api/v1/transactions/'+row.id,undefined,adminHeaders)).status,404);
 assert.equal((await f.request('PATCH',accounts+'/administrator',{disabled:true},adminHeaders)).status,403);
 const target=accounts+'/'+create.data.user.id;
 assert.equal((await f.request('PATCH',target,{disabled:true},adminHeaders)).data.user.disabled,true);
 assert.equal((await f.request('GET','/api/v1/snapshot',undefined,f.auth(added))).status,401);
 assert.equal((await f.request('POST','/api/v1/auth/refresh',{mode:'token',refreshToken:added.data.refreshToken})).status,401);
 assert.equal((await f.request('POST','/api/v1/auth/login',{mode:'token',username:'added',password})).status,401);
 assert.equal((await f.request('PATCH',target,{disabled:false},adminHeaders)).data.user.disabled,false);
 const fresh=await f.login('added');
 assert.equal((await f.request('GET','/api/v1/transactions/'+row.id,undefined,f.auth(fresh))).status,200);
 assert.equal((await f.request('GET','/api/v1/auth/me',undefined,f.auth(added))).status,401);
});
test('obsolete public login and session tokens cannot open a ledger', async t=>{
 const f=await fixture(t,{enableTestAccounts:true,testAccountPassword:password});
 assert.throws(()=>createUser(f.db,{id:'reserved',username:'TEST',passwordHash}),/用户名不可用/);
 for(const mode of ['cookie','token']){
  const response=await f.request('POST','/api/v1/auth/login',{username:'test',password,mode},{Origin:'http://localhost'});
  assert.equal(response.status,401);
  assert.equal(response.data.error.code,'INVALID_CREDENTIALS');
  assert.equal(response.headers['set-cookie'],undefined);
 }
 const oldToken='demo.'+randomToken();
 assert.equal((await f.request('GET','/api/v1/snapshot',undefined,{Authorization:'Bearer '+oldToken})).status,401);
 assert.equal((await f.request('POST','/api/v1/auth/refresh',{mode:'token',refreshToken:oldToken})).status,401);
 assert.equal(f.db.prepare('SELECT COUNT(*) AS count FROM api_sessions').get().count,0);
 assert.equal((await f.login()).data.role,'user');
});
test('web and native clients share transactions, cents-based statistics and pagination',async t=>{const f=await fixture(t),native=await f.login(),web=await f.login('alice','cookie'),cookie=web.headers['set-cookie'].map(v=>v.split(';')[0]).join('; '),webHeaders={Cookie:cookie,Origin:'http://localhost','X-CSRF-Token':web.data.csrfToken,'Idempotency-Key':randomUUID()};assert.equal(web.data.accessToken,undefined);assert.match(web.headers['set-cookie'][0],/HttpOnly.*SameSite=Strict/);const row=transaction();assert.equal((await f.request('POST','/api/v1/transactions',row,webHeaders)).status,201);const other=[transaction({kind:'income',cents:100000,category:'salary'}),transaction({kind:'refund',cents:250}),transaction({kind:'transfer',cents:50000,category:''})];for(const o of other)assert.equal((await f.request('POST','/api/v1/transactions',o,f.write(native))).status,201);const list=await f.request('GET','/api/v1/transactions?limit=2&page=1',undefined,f.auth(native));assert.equal(list.data.total,4);assert.equal(list.data.hasMore,true);assert.equal(list.data.items.length,2);assert.equal((await f.request('GET','/api/v1/transactions?kind=refund',undefined,f.auth(native))).data.items.length,1);const stats=await f.request('GET','/api/v1/statistics?start=2026-11-01&end=2026-11-30&period=day',undefined,f.auth(native));assert.equal(stats.data.totals.income,100000);assert.equal(stats.data.totals.expense,1000);assert.equal(stats.data.totals.net,99000);assert.equal(stats.data.expenseGroups[0].name,'餐饮');assert.equal((await f.request('GET','/api/v1/snapshot',undefined,{Cookie:cookie})).data.data.records.length,4);});
test('idempotency, version conflicts, atomic batches and per-user isolation',async t=>{const f=await fixture(t),a=await f.login(),b=await f.login('bob'),row=transaction(),key=randomUUID();const first=await f.request('POST','/api/v1/transactions',row,f.write(a,key)),again=await f.request('POST','/api/v1/transactions',row,f.write(a,key));assert.equal(first.status,201);assert.equal(again.headers['idempotency-replayed'],'true');assert.equal((await f.request('GET','/api/v1/transactions',undefined,f.auth(a))).data.total,1);assert.equal((await f.request('POST','/api/v1/transactions',{...row,cents:100},f.write(a,key))).status,409);assert.equal((await f.request('GET','/api/v1/transactions/'+row.id,undefined,f.auth(b))).status,404);assert.equal((await f.request('GET','/api/v1/transactions?userId=alice',undefined,f.auth(b))).data.total,0);const changed=await f.request('PATCH','/api/v1/transactions/'+row.id,{version:1,cents:1500},f.write(a));assert.equal(changed.data.data.version,2);const conflict=await f.request('PATCH','/api/v1/transactions/'+row.id,{version:1,cents:2000},f.write(a));assert.equal(conflict.status,409);assert.equal(conflict.data.error.code,'VERSION_CONFLICT');assert.equal(conflict.data.error.details.current.cents,1500);const valid=transaction(),invalid=transaction({category:'missing'});assert.equal((await f.request('POST','/api/v1/batch',{operations:[{entity:'transaction',action:'create',id:valid.id,data:valid},{entity:'transaction',action:'create',id:invalid.id,data:invalid}]},f.write(a))).status,400);assert.equal((await f.request('GET','/api/v1/transactions/'+valid.id,undefined,f.auth(a))).status,404);assert.equal((await f.request('POST','/api/v1/transactions',transaction(),f.auth(a))).status,400);});
test('incremental sync preserves tombstones and fixed page bounds; deleted records can be restored',async t=>{const f=await fixture(t),a=await f.login(),base=(await f.request('GET','/api/v1/snapshot',undefined,f.auth(a))).data.cursor,row=transaction();await f.request('POST','/api/v1/transactions',row,f.write(a));await f.request('PATCH','/api/v1/transactions/'+row.id,{version:1,note:'改过'},f.write(a));const del=await f.request('DELETE','/api/v1/transactions/'+row.id,{version:2},f.write(a));assert.equal(del.data.data.deleted,true);const first=await f.request('GET',`/api/v1/sync?cursor=${base}&limit=1`,undefined,f.auth(a));assert.equal(first.data.changes.length,1);assert.equal(first.data.hasMore,true);const extra=transaction();await f.request('POST','/api/v1/transactions',extra,f.write(a));let cursor=first.data.nextCursor,events=[...first.data.changes],more=true;while(more){const result=await f.request('GET',`/api/v1/sync?cursor=${cursor}&until=${first.data.until}&limit=1`,undefined,f.auth(a));events.push(...result.data.changes);cursor=result.data.nextCursor;more=result.data.hasMore;}assert.equal(events.length,3);assert.equal(events.at(-1).data.deleted,true);assert.equal((await f.request('GET',`/api/v1/sync?cursor=${cursor}`,undefined,f.auth(a))).data.changes[0].id,extra.id);assert.equal((await f.request('POST','/api/v1/transactions/'+row.id+'/restore',{version:3},f.write(a))).data.data.version,4);assert.equal((await f.request('GET','/api/v1/transactions/'+row.id,undefined,f.auth(a))).status,200);});
test('refresh rotation, replay revocation, session revocation and absolute expiry',async t=>{const f=await fixture(t),a=await f.login();f.advance(1001);assert.equal((await f.request('GET','/api/v1/auth/me',undefined,f.auth(a))).data.error.code,'ACCESS_EXPIRED');const refreshed=await f.request('POST','/api/v1/auth/refresh',{mode:'token',refreshToken:a.data.refreshToken});assert.equal(refreshed.status,200);assert.notEqual(refreshed.data.accessToken,a.data.accessToken);assert.equal((await f.request('GET','/api/v1/auth/me',undefined,f.auth(refreshed))).status,200);assert.equal((await f.request('POST','/api/v1/auth/refresh',{mode:'token',refreshToken:a.data.refreshToken})).data.error.code,'REFRESH_REUSED');assert.equal((await f.request('GET','/api/v1/auth/me',undefined,f.auth(refreshed))).status,401);const second=await f.login(),third=await f.login();const sessions=await f.request('GET','/api/v1/auth/sessions',undefined,f.auth(third));assert.equal(sessions.data.items.length,2);await f.request('DELETE','/api/v1/auth/sessions/'+second.data.sessionId,{},f.auth(third));assert.equal((await f.request('GET','/api/v1/auth/me',undefined,f.auth(second))).status,401);f.advance(10001);assert.equal((await f.request('POST','/api/v1/auth/refresh',{mode:'token',refreshToken:third.data.refreshToken})).status,401);});
test('cookie CSRF, origin checks, uniform errors, password revocation and login rate limits',async t=>{const f=await fixture(t),web=await f.login('alice','cookie'),native=await f.login(),cookie=web.headers['set-cookie'].map(v=>v.split(';')[0]).join('; ');const denied=await f.request('POST','/api/v1/transactions',transaction(),{Cookie:cookie,Origin:'http://localhost','Idempotency-Key':randomUUID()});assert.equal(denied.status,403);assert.equal(denied.data.error.code,'CSRF_REJECTED');assert.ok(denied.data.requestId);assert.equal((await f.request('POST','/api/v1/auth/login',{username:'alice',password,mode:'token'},{Origin:'https://evil.invalid'})).status,403);assert.equal((await f.request('OPTIONS','/api/v1/transactions',undefined,{Origin:'https://web.example.com'})).headers['access-control-allow-origin'],'https://web.example.com');assert.equal((await f.request('POST','/api/v1/auth/refresh',{mode:'cookie'},{Cookie:cookie,Origin:'http://localhost'})).status,403);const newPassword=randomToken();assert.equal((await f.request('POST','/api/v1/auth/password',{currentPassword:password,newPassword},f.auth(native))).status,200);assert.equal((await f.request('GET','/api/v1/auth/me',undefined,{Cookie:cookie})).status,401);assert.equal((await f.request('POST','/api/v1/auth/refresh',{mode:'token',refreshToken:native.data.refreshToken})).status,401);for(let i=0;i<11;i++){const result=await f.request('POST','/api/v1/auth/login',{username:'unknown-user',password:'wrong-password-here',mode:'token'});if(i===10)assert.equal(result.status,429);}});
test('category migration, backup restore and SDK refresh use the same API',async t=>{const f=await fixture(t);let tokens=null;const sdk=new SuijiClient({baseUrl:'http://localhost',getTokens:()=>tokens,setTokens:t=>tokens=t,makeId:randomUUID,transport:async({url,method,headers,body})=>{const p=new URL(url);const r=await f.request(method,p.pathname+p.search,body,headers);return{status:r.status,data:r.data};}});await sdk.login('alice',password,'小程序测试');const row=transaction();await sdk.batch([{entity:'transaction',action:'create',id:row.id,data:row}]);f.advance(1001);const snap=await sdk.snapshot();assert.equal(snap.data.records.length,1);const category=await sdk.request('/categories',{method:'POST',body:{id:'breakfast',name:'餐饮 / 早餐',type:'expense'},key:randomUUID()});assert.equal(category.status,undefined);const foodVersion=snap.data.categories.find(c=>c.id==='food').version;await sdk.request('/categories/food',{method:'DELETE',body:{version:foodVersion,replacementId:'breakfast'},key:randomUUID()});const migrated=await sdk.snapshot();assert.equal(migrated.data.records[0].category,'breakfast');assert.equal(migrated.data.records[0].version,2);const backup=await sdk.request('/backups/export');const cursor=(await sdk.snapshot()).cursor;await sdk.request('/backups/restore',{method:'POST',body:{baseCursor:cursor,data:backup},key:randomUUID()});await assert.rejects(()=>sdk.request('/backups/restore',{method:'POST',body:{baseCursor:cursor,data:backup},key:randomUUID()}),e=>e.status===409);let seen=[];const finalCursor=await sdk.pull(0,items=>seen.push(...items));assert.ok(seen.length>16);assert.ok(finalCursor>0);await sdk.logout();assert.equal(tokens,null);});
test('legacy JSON ledger migrates once to normalized tables without losing cents or ids',t=>{const root=path.resolve(process.env.TEST_WORK_DIR||'work');fs.mkdirSync(root,{recursive:true});const dir=fs.mkdtempSync(path.join(root,'migration-')),file=path.join(dir,'old.sqlite');const old=new DatabaseSync(file),row=transaction();old.exec('CREATE TABLE users(id TEXT PRIMARY KEY,username TEXT UNIQUE,password_hash TEXT,created_at INTEGER);CREATE TABLE ledgers(user_id TEXT PRIMARY KEY,revision INTEGER DEFAULT 0,document TEXT)');old.prepare('INSERT INTO users VALUES(?,?,?,?)').run('old','olduser',passwordHash,0);old.prepare('INSERT INTO ledgers VALUES(?,?,?)').run('old',5,JSON.stringify({version:1,records:[row],categories:defaults}));old.close();let db=openDatabase(file);assert.equal(db.prepare('SELECT cents FROM transactions_v1').get().cents,1250);assert.equal(db.prepare('SELECT id FROM transactions_v1').get().id,row.id);const n=db.prepare('SELECT count(*) AS n FROM changes_v1').get().n;db.close();db=openDatabase(file);assert.equal(db.prepare('SELECT count(*) AS n FROM changes_v1').get().n,n);db.close();if(dir.startsWith(root+path.sep))fs.rmSync(dir,{recursive:true,force:true});});

test('durable outbox retries lost responses exactly once and keeps account ownership',async t=>{const f=await fixture(t);let tokens=null,stored=[],lose=true;const sdk=new SuijiClient({baseUrl:'http://localhost',getTokens:()=>tokens,setTokens:value=>tokens=value,makeId:randomUUID,transport:async({url,method,headers,body})=>{const parsed=new URL(url),r=await f.request(method,parsed.pathname+parsed.search,body,headers);if(parsed.pathname.endsWith('/batch')&&lose&&r.status===200){lose=false;throw Error('simulated response loss');}return{status:r.status,data:r.data};}});await sdk.login('alice',password);const queue=new PersistentOutbox({client:sdk,ownerId:'alice',getUserId:()=>tokens?.userId,load:async()=>structuredClone(stored),save:async value=>{stored=structuredClone(value);}});const row=transaction();await queue.enqueue({entity:'transaction',action:'create',id:row.id,data:row});await assert.rejects(()=>queue.flush(),/response loss/);assert.equal(stored.length,1);assert.equal((await queue.flush()).saved,1);assert.equal((await sdk.request('/transactions')).total,1);await Promise.all(Array.from({length:3},()=>{const item=transaction();return queue.enqueue({entity:'transaction',action:'create',id:item.id,data:item});}));await Promise.all([queue.flush(),queue.flush()]);assert.equal(stored.length,0);assert.equal((await sdk.request('/transactions')).total,4);await queue.enqueue({entity:'transaction',action:'create',id:randomUUID(),data:transaction()});await sdk.login('bob',password);await assert.rejects(()=>queue.flush(),/其他账号/);assert.equal(stored.length,1);assert.equal((await sdk.request('/transactions')).total,0);});
test('OpenAPI references resolve and mini-program SDK matches the tested source',()=>{const spec=JSON.parse(fs.readFileSync('dist/openapi.json','utf8'));assert.equal(spec.openapi,'3.1.0');assert.ok(spec.paths['/sync'].get);assert.ok(spec.paths['/transactions/{id}'].patch);assert.ok(spec.paths['/auth/refresh'].post);function walk(o){if(!o||typeof o!=='object')return;if(o.$ref){let value=spec;for(const part of o.$ref.slice(2).split('/'))value=value?.[part];assert.ok(value,'unresolved '+o.$ref);}for(const value of Object.values(o))walk(value);}walk(spec);assert.equal(fs.readFileSync('clients/miniprogram/sdk.js','utf8'),fs.readFileSync('dist/api-client.mjs','utf8'));});

test('the published page supports text imports without an Excel parser', async t => {
  const f = await fixture(t);
  const page = await f.request('GET', '/');
  assert.equal(page.status, 200);
  assert.match(page.data, /id="file-input" accept="\.csv,\.tsv,\.json"/);
  assert.doesNotMatch(page.data, /xlsx|SheetJS/i);
  assert.doesNotMatch(page.data, /测试账号|<code>test<\/code>/);
  assert.equal((await f.request('GET', '/vendor/xlsx.full.min.js')).status, 404);
});

test('offline entries recreate missing categories atomically and reuse a matching category', async t => {
 const f=await fixture(t);
 const login=await f.login();
 const authenticate=f.auth(login);
 const deleted=await f.request('DELETE','/api/v1/categories/food',{version:1},f.write(login));
 assert.equal(deleted.status,200);
 const row=transaction({category:'food'});
 assert.equal((await f.request('POST','/api/v1/transactions',row,f.write(login))).status,400);
 const input={...row,categorySnapshot:{name:'餐饮 / 正餐',type:'expense'}};
 const headers=f.write(login);
 const created=await f.request('POST','/api/v1/transactions',input,headers);
 assert.equal(created.status,201);
 const category=created.data.data.category;
 assert.notEqual(category,'food');
 assert.equal((await f.request('POST','/api/v1/transactions',input,headers)).headers['idempotency-replayed'],'true');
 const oldQueueEntry=await f.request('POST','/api/v1/transactions',{...transaction(),categorySnapshot:null},f.write(login));
 assert.equal(oldQueueEntry.status,201);
 assert.equal(oldQueueEntry.data.data.category,category);
 assert.equal((await f.request('GET','/api/v1/transactions',undefined,authenticate)).data.total,2);
 assert.equal(f.db.prepare('SELECT deleted FROM categories_v1 WHERE user_id=? AND id=?').get('alice','food').deleted,1);
 const list=await f.request('GET','/api/v1/categories',undefined,authenticate);
 assert.deepEqual(list.data.items.filter(item=>item.name==='餐饮 / 正餐').map(item=>item.id),[category]);
});

test('offline category creation rolls back with an invalid entry', async t => {
 const f=await fixture(t);
 const login=await f.login();
 const row=transaction({cents:0,category:'not-on-server',categorySnapshot:{name:'自定义旧分类',type:'expense'}});
 assert.equal((await f.request('POST','/api/v1/transactions',row,f.write(login))).status,400);
 const list=await f.request('GET','/api/v1/categories',undefined,f.auth(login));
 assert.ok(!list.data.items.some(item=>item.name==='自定义旧分类'));
 const corrected=await f.request('POST','/api/v1/transactions',{...row,cents:100},f.write(login));
 assert.equal(corrected.status,201);
 const created=f.db.prepare('SELECT name FROM categories_v1 WHERE user_id=? AND id=?').get('alice',corrected.data.data.category);
 assert.equal(created.name,'自定义旧分类');
});

test('HTTP cookie configuration is limited to local development', async t => {
  const db = openDatabase(':memory:');
  try {
    assert.throws(() => createApp({db, origin:'http://ledger.example.com', secure:false}));
    assert.throws(() => createApp({db, origin:'https://ledger.example.com', secure:false}));
  } finally {
    db.close();
  }

  const host = 'ledger.example.com';
  const origin = `https://${host}`;
  const f = await fixture(t, {origin, secure:true});
  const login = await f.request('POST', '/api/v1/auth/login', {username:'alice',password,mode:'cookie'}, {
    Host:host, Origin:origin,
  });
  assert.equal(login.status, 200);
  assert.ok(login.headers['strict-transport-security']);
  for (const cookie of login.headers['set-cookie']) {
    assert.match(cookie, /^__Host-suiji_(access|refresh)=/);
    assert.match(cookie, /; HttpOnly; Secure; SameSite=Strict; Path=\//);
  }
});

test('authenticated requests confirm the expected account before returning the ledger', async t => {
  const f = await fixture(t);
  const login = await f.login('alice', 'cookie');
  const cookie = login.headers['set-cookie'].map(value => value.split(';')[0]).join('; ');
  const headers = {Cookie:cookie, 'X-Suiji-User':'alice'};
  const snapshot = await f.request('GET', '/api/v1/snapshot', undefined, headers);
  assert.equal(snapshot.status, 200);
  assert.equal(snapshot.headers['x-suiji-user'], 'alice');
  const mismatch = await f.request('GET', '/api/v1/snapshot', undefined, {
    ...headers, 'X-Suiji-User':'bob',
  });
  assert.equal(mismatch.status, 409);
  assert.equal(mismatch.data.error.code, 'ACCOUNT_CHANGED');
  assert.equal(mismatch.data.data, undefined);
});

test('the transaction-time session guard recognizes a normal sign-out', async t => {
  const time = Date.now();
  const f = await fixture(t, {now:() => time});
  const login = await f.login();
  const headers = f.auth(login);
  const service = authService({db:f.db, now:() => time, origin:'http://localhost', secure:false});
  const session = service.authenticate({headers:{authorization:headers.Authorization}});
  assert.doesNotThrow(() => service.assertSession(session));
  assert.equal((await f.request('POST', '/api/v1/auth/logout', {}, headers)).status, 200);
  f.db.exec('BEGIN IMMEDIATE');
  try {
    assert.throws(() => service.assertSession(session), {code:'INVALID_TOKEN', status:401});
  } finally {
    f.db.exec('ROLLBACK');
  }
});

test('only failed logins count toward limits and forwarded IPs require a configured proxy', async t => {
  for (const [trustedProxies, expected] of [[[], [2,2]], [['127.0.0.1'], [1,1,1,1]]]) {
    const f = await fixture(t, {trustedProxies});
    for (const address of ['192.0.2.10','192.0.2.11']) {
      const failed = await f.request('POST', '/api/v1/auth/login', {
        username:'alice',password:randomToken(),mode:'token',
      }, {'X-Forwarded-For':address});
      assert.equal(failed.status, 401);
      const result = await f.request('POST', '/api/v1/auth/login', {
        username:'alice',password,mode:'token',
      }, {'X-Forwarded-For':address});
      assert.equal(result.status, 200);
    }
    const counts = f.db.prepare('SELECT attempts FROM rate_limits ORDER BY attempts').all();
    assert.deepEqual(counts.map(row => row.attempts), expected);
  }
});

test('concurrent valid logins from one address wait and each starts its own session', async t => {
  const f = await fixture(t);
  const usernames = ['first-user', 'second-user', 'third-user', 'fourth-user'];
  for (const username of usernames) createUser(f.db, {id:username, username, passwordHash});
  const responses = await Promise.all(usernames.map(username => f.login(username)));
  assert.deepEqual(responses.map(response => response.data.userId), usernames);
  assert.equal(new Set(responses.map(response => response.data.sessionId)).size, usernames.length);
  assert.equal(f.db.prepare('SELECT COUNT(*) AS count FROM rate_limits').get().count, 0);
});

test('full login queue returns a retry time and starts accepting logins again after draining', async t => {
  const f = await fixture(t);
  const usernames = Array.from({length:16}, (_, index) => 'queued-user-'+index);
  for (const username of usernames) createUser(f.db, {id:username, username, passwordHash});
  const logins = await Promise.all(usernames.map(username => f.request('POST','/api/v1/auth/login',{username,password,mode:'token'})));
  assert.ok(logins.some(response => response.status===200));
  const busy = logins.filter(response => response.status!==200);
  assert.ok(busy.length>0);
  for (const response of busy) {
    assert.equal(response.status,503);
    assert.equal(response.data.error.code,'LOGIN_BUSY');
    assert.equal(response.headers['retry-after'],'2');
  }
  await f.login(usernames[logins.findIndex(response => response.status===503)]);
  assert.equal(f.db.prepare('SELECT COUNT(*) AS count FROM rate_limits').get().count, 0);
});

test('a successful restore can be confirmed through the same idempotency key', async t => {
  const f = await fixture(t);
  const login = await f.login();
  const row = transaction();
  await f.request('POST', '/api/v1/transactions', row, f.write(login));
  const exported = await f.request('GET', '/api/v1/backups/export', undefined, f.auth(login));
  const base = await f.request('GET', '/api/v1/snapshot', undefined, f.auth(login));
  const body = {baseCursor:base.data.cursor, data:exported.data};
  const headers = f.write(login);
  const first = await f.request('POST', '/api/v1/backups/restore', body, headers);
  const retry = await f.request('POST', '/api/v1/backups/restore', body, headers);
  assert.equal(first.status, 200);
  assert.equal(retry.headers['idempotency-replayed'], 'true');
  assert.deepEqual(retry.data, first.data);
  const snapshot = await f.request('GET', '/api/v1/snapshot', undefined, f.auth(login));
  assert.equal(snapshot.data.cursor, first.data.cursor);
  assert.deepEqual(snapshot.data.data.records.map(record => record.id), [row.id]);
});

test('ordinary writes and restores both reject ledger records with overlong sources', async t => {
  const f = await fixture(t);
  const login = await f.login();
  const auth = f.auth(login);
  const initial = await f.request('GET', '/api/v1/snapshot', undefined, auth);
  const invalid = transaction({source:'a'.repeat(101)});

  const created = await f.request('POST', '/api/v1/transactions', invalid, f.write(login));
  const malformedCategory = await f.request('POST', '/api/v1/transactions', {
    ...invalid, source:'', category:{id:'food'},
  }, f.write(login));
  const restored = await f.request('POST', '/api/v1/backups/restore', {
    baseCursor:initial.data.cursor,
    data:{...initial.data.data, records:[invalid]},
  }, f.write(login));
  assert.equal(created.status, 400);
  assert.equal(malformedCategory.status, 400);
  assert.equal(restored.status, 400);
  assert.deepEqual((await f.request('GET', '/api/v1/snapshot', undefined, auth)).data, initial.data);
});

test('a full ledger export over the ordinary API body limit can be restored', async t => {
  const f = await fixture(t);
  const login = await f.login();
  const auth = f.auth(login);
  const insert = f.db.prepare('INSERT INTO transactions_v1 VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)');
  const count = 20_000;
  const note = 'a'.repeat(500);
  const date = '2026-11-30';
  f.db.exec('BEGIN');
  for (let index = 0; index < count; index++) {
    insert.run('alice', `exported-${index}`, date, 'expense', 1, 'food', note, '', '', date, 1, date, 0);
  }
  f.db.prepare('DELETE FROM ledger_usage WHERE user_id=?').run('alice');
  f.db.exec('COMMIT');

  const exported = await f.request('GET', '/api/v1/backups/export', undefined, auth);
  assert.equal(exported.status, 200);
  assert.ok(Buffer.byteLength(JSON.stringify(exported.data)) > 10 * 1024 * 1024);
  const deleted = await f.request('DELETE', '/api/v1/transactions/exported-0', {version:1}, f.write(login));
  assert.equal(deleted.status, 200);
  const base = await f.request('GET', '/api/v1/sync?cursor=0', undefined, auth);
  const body = {baseCursor:base.data.until, data:exported.data};

  const restored = await f.request('POST', '/api/v1/backups/restore', body, f.write(login));
  assert.equal(restored.status, 200);
  assert.equal(f.db.prepare("SELECT COUNT(*) AS count FROM transactions_v1 WHERE user_id=?").get('alice').count, count);
  const restoredRow = await f.request('GET', '/api/v1/transactions/exported-0', undefined, auth);
  assert.equal(restoredRow.data.data.note, note);
});

test('expired history is cleared while the current snapshot remains available', async t => {
  const {maintainLedger} = await import('./ledger.mjs');
  const f = await fixture(t);
  const login = await f.login();
  const original = await f.request('GET', '/api/v1/snapshot', undefined, f.auth(login));
  const active = transaction({note:'active row'});
  const removed = transaction({note:'temporary row', source:'temporary source'});
  for (const row of [active, removed]) {
    assert.equal((await f.request('POST', '/api/v1/transactions', row, f.write(login))).status, 201);
  }
  const deletion = await f.request('DELETE', `/api/v1/transactions/${removed.id}`, {version:1}, f.write(login));
  assert.equal(deletion.status, 200);

  const elapsed = 31 * 86_400_000;
  maintainLedger(f.db, Date.now() + elapsed, 30);
  f.advance(elapsed);
  const fresh = await f.login();
  const stale = await f.request('GET', `/api/v1/sync?cursor=${original.data.cursor}`, undefined, f.auth(fresh));
  assert.equal(stale.status, 409);
  assert.equal(stale.data.error.code, 'SYNC_RESET_REQUIRED');
  assert.equal(f.db.prepare('SELECT COUNT(*) AS count FROM changes_v1 WHERE id=?').get(removed.id).count, 0);
  const tombstone = f.db.prepare('SELECT date, note, cents, source, deleted FROM transactions_v1 WHERE id=?').get(removed.id);
  assert.deepEqual({...tombstone}, {date:'', note:'', cents:0, source:'', deleted:1});

  const restore = await f.request('POST', `/api/v1/transactions/${removed.id}/restore`, {version:2}, f.write(fresh));
  assert.equal(restore.status, 410);
  assert.equal(restore.data.error.code, 'RESTORE_EXPIRED');

  const snapshot = await f.request('GET', '/api/v1/snapshot', undefined, f.auth(fresh));
  assert.ok(snapshot.data.cursor >= deletion.data.cursor);
  assert.deepEqual(snapshot.data.data.records.map(row => row.id), [active.id]);
  const caughtUp = await f.request('GET', `/api/v1/sync?cursor=${snapshot.data.cursor}`, undefined, f.auth(fresh));
  assert.equal(caughtUp.status, 200);
  assert.deepEqual(caughtUp.data.changes, []);
});

test('paged snapshots hold one ledger version and request a restart after a normal write', async t => {
  const f = await fixture(t);
  const login = await f.login();
  const auth = f.auth(login);
  for (const id of ['page-first','page-second']) {
    const created = await f.request('POST', '/api/v1/transactions', transaction({id}), f.write(login));
    assert.equal(created.status, 201);
  }
  const first = await f.request('GET', '/api/v1/snapshot?limit=1', undefined, auth);
  assert.equal(first.status, 200);
  assert.deepEqual(first.data.data.records.map(row => row.id), ['page-first']);
  assert.ok(first.data.data.categories.length);
  const continuation = `/api/v1/snapshot?limit=1&cursor=${first.data.cursor}&after=${first.data.nextAfter}`;
  const next = await f.request('GET', continuation, undefined, auth);
  assert.equal(next.status, 200);
  assert.equal(next.data.cursor, first.data.cursor);
  assert.deepEqual(next.data.data.categories, []);
  assert.deepEqual(next.data.data.records.map(row => row.id), ['page-second']);
  assert.equal(next.data.nextAfter, null);

  const updated = await f.request('PATCH', '/api/v1/transactions/page-second', {version:1, cents:1200}, f.write(login));
  assert.equal(updated.status, 200);
  const stale = await f.request('GET', continuation, undefined, auth);
  assert.equal(stale.status, 409);
  assert.equal(stale.data.error.code, 'SNAPSHOT_CHANGED');
});

test('database backup is private and contains a readable current snapshot', async t => {
  const f = await fixture(t);
  const login = await f.login();
  const row = transaction();
  await f.request('POST', '/api/v1/transactions', row, f.write(login));
  const destination = path.join(f.dir, 'backup.sqlite');
  fs.writeFileSync(destination, 'previous development fixture', {mode:0o644});
  const result = spawnSync(process.execPath, ['backup-db.mjs', destination], {
    env:{...process.env, DB_PATH:path.join(f.dir, 'app.sqlite')}, encoding:'utf8',
  });
  assert.equal(result.status, 0, result.stderr);
  if (process.platform !== 'win32') assert.equal(fs.statSync(destination).mode & 0o777, 0o600);
  const backup = new DatabaseSync(destination, {readOnly:true});
  try {
    assert.equal(backup.prepare('SELECT cents FROM transactions_v1 WHERE id=?').get(row.id).cents, row.cents);
  } finally {
    backup.close();
  }
});

test('removing migrated legacy storage is explicit and preserves the current ledger', async t => {
  const f = await fixture(t);
  const login = await f.login();
  const row = transaction();
  assert.equal((await f.request('POST', '/api/v1/transactions', row, f.write(login))).status, 201);
  const oldCopy = f.db.prepare('INSERT INTO ledgers(user_id,revision,document) VALUES (?,?,?)');
  oldCopy.run('alice', 1, JSON.stringify({version:1, categories:defaults, records:[row]}));
  oldCopy.run('bob', 0, JSON.stringify({version:1, categories:defaults, records:[]}));
  const legacyCount = () => f.db.prepare('SELECT COUNT(*) AS count FROM ledgers').get().count;
  assert.equal(legacyCount(), 2);
  const options = {env:{...process.env, DB_PATH:path.join(f.dir, 'app.sqlite')}, encoding:'utf8'};
  const rejected = spawnSync(process.execPath, ['admin.mjs', 'prune-legacy'], options);
  assert.notEqual(rejected.status, 0);
  assert.equal(legacyCount(), 2);

  const file = path.join(f.dir, 'before-prune.sqlite');
  const copied = spawnSync(process.execPath, ['backup-db.mjs', file], options);
  assert.equal(copied.status, 0, copied.stderr);
  const confirmed = spawnSync(process.execPath, ['admin.mjs', 'prune-legacy', '--after-backup'], options);
  assert.equal(confirmed.status, 0, confirmed.stderr);
  assert.equal(legacyCount(), 0);
  assert.equal(f.db.prepare('SELECT id FROM transactions_v1 WHERE id=?').get(row.id).id, row.id);
  const backup = new DatabaseSync(file, {readOnly:true});
  try {
    assert.equal(backup.prepare('SELECT COUNT(*) AS count FROM ledgers').get().count, 2);
  } finally {
    backup.close();
  }
});

test('statistics keep integer cents beyond the JSON safe integer range', async t => {
  const f = await fixture(t);
  const login = await f.login();
  const cents = 999_999_999_999;
  const count = 10_000;
  const insert = f.db.prepare('INSERT INTO transactions_v1 VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)');
  const date = '2026-11-30';
  f.db.exec('BEGIN');
  for (let index = 0; index < count; index++) {
    insert.run('alice', `precise-${index}`, date, 'expense', cents, 'food', '', '', '', date, 1, date, 0);
  }
  f.db.exec('COMMIT');

  const stats = await f.request('GET', '/api/v1/statistics', undefined, f.auth(login));
  assert.equal(stats.status, 200);
  const expected = (BigInt(count) * BigInt(cents)).toString();
  assert.equal(stats.data.totals.expense, expected);
  assert.equal(stats.data.totals.net, `-${expected}`);
  assert.equal(stats.data.expenseGroups[0].amount, expected);
  assert.equal(stats.data.trend[0].expense, expected);
});

test('health reports whether the database can be read', async t => {
  const f = await fixture(t);
  for (const route of ['/api/health','/api/v1/health']) {
    const health = await f.request('GET', route);
    assert.equal(health.status, 200);
    assert.equal(health.data.ok, true);
  }

  const prepare = f.db.prepare;
  f.db.prepare = () => { throw Error('simulated database outage'); };
  try {
    for (const route of ['/api/health','/api/v1/health']) {
      const health = await f.request('GET', route);
      assert.equal(health.status, 503);
      assert.equal(health.data.error.code, 'DATABASE_UNAVAILABLE');
    }
  } finally {
    f.db.prepare = prepare;
  }
});

test('incremental SDK pages expose the checkpoint alongside their changes', async () => {
  const requests = [];
  const client = new SuijiClient({transport:async ({url}) => {
    const query = new URL(url, 'http://localhost').searchParams;
    requests.push(Object.fromEntries(query));
    const first = requests.length === 1;
    return {status:200, data:{changes:[{id:first ? 'created' : 'updated'}],
      nextCursor:first ? 2 : 3, until:3, hasMore:first}};
  }});

  const persisted = [];
  const result = await client.pull(1, async (changes, cursor) => {
    persisted.push({changes, cursor});
  });
  assert.equal(result, 3);
  assert.deepEqual(requests, [{cursor:'1', limit:'200'}, {cursor:'2', limit:'200', until:'3'}]);
  assert.deepEqual(persisted, [
    {changes:[{id:'created'}], cursor:2},
    {changes:[{id:'updated'}], cursor:3},
  ]);
});

test('two SDK instances sharing one session rotate its refresh token once', {timeout:5000}, async t => {
  const f = await fixture(t);
  let tokens, refreshRequests = 0, expiredReads = 0;
  let pauseStorage = false;
  const writeStarted = Promise.withResolvers();
  const storageReady = Promise.withResolvers();
  const secondExpiredRead = Promise.withResolvers();
  t.after(storageReady.resolve);
  const options = {
    baseUrl:'http://localhost', getTokens:() => tokens, setTokens:value => { tokens = value; },
    transport:async ({url, method, headers, body}) => {
      const parsed = new URL(url);
      if (parsed.pathname.endsWith('/auth/refresh')) refreshRequests++;
      const response = await f.request(method, parsed.pathname + parsed.search, body, headers);
      if (parsed.pathname.endsWith('/snapshot') && response.status === 401 && ++expiredReads === 2) {
        secondExpiredRead.resolve();
      }
      return {status:response.status, data:response.data, userId:response.headers['x-suiji-user']};
    },
  };
  const first = new SuijiClient({...options, setTokens:async value => {
    if (pauseStorage) {
      pauseStorage = false;
      writeStarted.resolve();
      await storageReady.promise;
    }
    tokens = value;
  }});
  const second = new SuijiClient(options);
  await first.login('alice', password);
  const before = tokens.refreshToken;
  f.advance(1001);
  pauseStorage = true;
  const firstRead = first.snapshot();
  await writeStarted.promise;
  const secondRead = second.snapshot();
  await secondExpiredRead.promise;
  setImmediate(storageReady.resolve);
  await Promise.all([firstRead, secondRead]);
  assert.equal(refreshRequests, 1);
  assert.notEqual(tokens.refreshToken, before);
});

test('mini-program local credentials and offline drafts are isolated by server and account', async t => {
  const previous = globalThis.wx;
  const data = new Map();
  globalThis.wx = {
    getStorageSync:key => data.get(key),
    setStorageSync:(key,value) => data.set(key, structuredClone(value)),
    removeStorageSync:key => data.delete(key),
  };
  t.after(() => { if (previous === undefined) delete globalThis.wx; else globalThis.wx = previous; });

  const {createClient, createOutbox} = await import('./clients/miniprogram/api.js');
  const one = createClient('https://ONE.example:443/');
  const two = createClient('https://two.example');
  const underPath = createClient('https://ONE.example:443/simple-g/');
  assert.equal(createClient('https://one.example'), one);
  assert.equal(createClient('https://one.example/simple-g'), underPath);
  assert.equal(underPath.baseUrl, 'https://one.example/simple-g');
  await one.setTokens({userId:'account', accessToken:'first-server'});
  await two.setTokens({userId:'account', accessToken:'second-server'});
  assert.equal(one.getTokens().accessToken, 'first-server');
  assert.equal(two.getTokens().accessToken, 'second-server');
  assert.equal(underPath.getTokens(), null);

  const oneQueue = createOutbox(one, 'account');
  const twoQueue = createOutbox(two, 'account');
  const draft = {entity:'transaction', action:'create', id:randomUUID(), data:transaction()};
  await oneQueue.enqueue(draft);
  assert.deepEqual((await oneQueue.load()).map(item => item.operation), [draft]);
  assert.equal((await twoQueue.load()).length, 0);
  await one.setTokens({userId:'other-account', accessToken:'third-session'});
  assert.equal((await createOutbox(one, 'other-account').load()).length, 0);
  await assert.rejects(() => oneQueue.flush(), /其他账号/);
  assert.equal((await oneQueue.load()).length, 1);

  assert.throws(()=>one.acceptTokens({userId:'temporary-account',demo:true,accessToken:'temporary-token'}),
    error=>error.code==='ACCOUNT_UNSUPPORTED');
  assert.equal(one.getTokens().userId,'other-account');
  assert.ok(![...data].some(([key,value])=>key.includes('temporary-account')||JSON.stringify(value).includes('temporary-token')));
});

test('OpenAPI documents required batch fields and guarded operation failures', () => {
  const spec = JSON.parse(fs.readFileSync('dist/openapi.json', 'utf8'));
  assert.equal(new URL(spec.servers[0].url, 'https://example.org/simple-g/openapi.json').pathname, '/simple-g/api/v1');
  for (const code of ['409','413','415']) {
    assert.ok(spec.paths['/backups/restore'].post.responses[code]);
  }
  assert.ok(spec.paths['/health'].get.responses['503']);
  assert.ok(spec.paths['/transactions/{id}/restore'].post.responses['410']);

  const branches = spec.components.schemas.Operation.oneOf;
  for (const [action, fields] of Object.entries({
    create:['entity','action','data'], update:['entity','action','id','version','data'],
    delete:['entity','action','id','version'], restore:['entity','action','id','version'],
  })) {
    const matches = branches.filter(branch => branch.properties.action.const === action);
    assert.ok(matches.length, `${action} must have a dedicated request schema`);
    for (const branch of matches) {
      assert.ok(fields.every(field => branch.required.includes(field)));
    }
  }
});
