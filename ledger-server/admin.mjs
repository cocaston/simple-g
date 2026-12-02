import readline from 'node:readline';import {Writable} from 'node:stream';import {randomUUID} from 'node:crypto';import {openDatabase,createUser} from './db.mjs';import {hashPassword} from './auth.mjs';
import {pruneLegacyLedgerCopies} from './ledger.mjs';
import {accessSync} from 'node:fs';
import {DatabaseSync} from 'node:sqlite';
import {config} from './config.mjs';
const [command='create-user', confirmation]=process.argv.slice(2);
if(!['create-admin','create-user','reset-password','prune-legacy'].includes(command))throw Error('用法：node admin.mjs create-admin、create-user、reset-password 或 prune-legacy --after-backup');
if(command==='prune-legacy'){
 if(confirmation!=='--after-backup')throw Error('验证整库备份和迁移数据后，使用 prune-legacy --after-backup');
 const filename=config.databasePath;
 accessSync(filename);
 const db=new DatabaseSync(filename);
 try{db.exec('PRAGMA busy_timeout=5000; PRAGMA secure_delete=ON');console.log(`已清理 ${pruneLegacyLedgerCopies(db)} 份已迁移旧账本副本`);}finally{db.close();}
}else{
 if(command==='create-admin'&&!process.stdin.isTTY)throw Error('请在交互式终端运行 create-admin，并在提示中输入密码');
 let muted=false;
 const output=new Writable({write(chunk,enc,cb){if(!muted)process.stdout.write(chunk);cb();}});
 const rl=readline.createInterface({input:process.stdin,output,terminal:!!process.stdin.isTTY});
 const question=(prompt,secret=false)=>new Promise((resolve,reject)=>{
   const onClose=()=>reject(Error('输入已取消'));
   rl.once('close',onClose);
   muted=false;
   rl.question(prompt,value=>{
     rl.off('close',onClose);
     muted=false;
     if(secret)process.stdout.write('\n');
     resolve(value);
   });
   muted=secret;
 });
 let db;
 try{
   const username=(await question('用户名（3–40 位英文字母或数字等）：')).trim().toLowerCase();
   const password=await question('密码（12–128 字符，不显示）：',true);
   const confirmation=await question('再次输入密码：',true);
   if(password!==confirmation)throw Error('两次密码不同');
   const passwordHash=await hashPassword(password);
   db=openDatabase();
   if(command==='reset-password'){
     const user=db.prepare('SELECT id FROM users WHERE username=?').get(username);
     if(!user)throw Error('账号不存在');
     db.exec('BEGIN IMMEDIATE');
     try{
       db.prepare('UPDATE users SET password_hash=? WHERE id=?').run(passwordHash,user.id);
       db.prepare('DELETE FROM sessions WHERE user_id=?').run(user.id);
       db.prepare('UPDATE api_sessions SET revoked=1 WHERE user_id=?').run(user.id);
       db.exec('COMMIT');
     }catch(error){db.exec('ROLLBACK');throw error;}
     console.log('密码已重置，所有登录已失效。');
   }else{
     const administrator=command==='create-admin';
     createUser(db,{id:randomUUID(),username,passwordHash,administrator});
     console.log(administrator?'管理员已创建。登录后点「用户管理」。':'账号已创建，可使用浏览器登录。');
   }
 }catch(error){
   console.error(error.message);
   process.exitCode=1;
 }finally{
   rl.close();
   db?.close();
 }
}
