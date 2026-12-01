import readline from 'node:readline';import {Writable} from 'node:stream';import {randomUUID} from 'node:crypto';import {openDatabase,createUser} from './db.mjs';import {hashPassword} from './auth.mjs';
import {pruneLegacyLedgerCopies} from './ledger.mjs';
import {accessSync} from 'node:fs';
import {DatabaseSync} from 'node:sqlite';
const [command='create-user', confirmation]=process.argv.slice(2);
if(!['create-user','reset-password','prune-legacy'].includes(command))throw Error('用法：node admin.mjs create-user、reset-password 或 prune-legacy --after-backup');
if(command==='prune-legacy'){
 if(confirmation!=='--after-backup')throw Error('验证整库备份和迁移数据后，使用 prune-legacy --after-backup');
 const filename=process.env.DB_PATH||'./data/suiji.sqlite';
 accessSync(filename);
 const db=new DatabaseSync(filename);
 try{db.exec('PRAGMA busy_timeout=5000; PRAGMA secure_delete=ON');console.log(`已清理 ${pruneLegacyLedgerCopies(db)} 份已迁移旧账本副本`);}finally{db.close();}
}else{
let muted=false;const output=new Writable({write(chunk,enc,cb){if(!muted)process.stdout.write(chunk);cb();}});const rl=readline.createInterface({input:process.stdin,output,terminal:!!process.stdin.isTTY});const question=(s,secret=false)=>new Promise(resolve=>{muted=false;rl.question(s,v=>{muted=false;if(secret)process.stdout.write('\n');resolve(v);});muted=secret;});
let db;try{const username=(await question('用户名（3–40 位英文字母或数字等）：')).trim().toLowerCase();const password=await question('密码（12–128 字符，不显示）：',true),confirm=await question('再次输入密码：',true);if(password!==confirm)throw Error('两次密码不同');const passwordHash=await hashPassword(password);db=openDatabase();if(command==='create-user'){createUser(db,{id:randomUUID(),username,passwordHash});console.log('账号已创建，可使用浏览器登录。');}else{const u=db.prepare('SELECT id FROM users WHERE username=?').get(username);if(!u)throw Error('账号不存在');db.exec('BEGIN IMMEDIATE');try{db.prepare('UPDATE users SET password_hash=? WHERE id=?').run(passwordHash,u.id);db.prepare('DELETE FROM sessions WHERE user_id=?').run(u.id);db.prepare('UPDATE api_sessions SET revoked=1 WHERE user_id=?').run(u.id);db.exec('COMMIT');}catch(e){db.exec('ROLLBACK');throw e;}console.log('密码已重置，所有登录已失效。');}}catch(e){console.error(e.code?.includes('CONSTRAINT')?'用户名已存在':e.message);process.exitCode=1;}finally{rl.close();db?.close();}
}
