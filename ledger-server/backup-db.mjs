import {backup} from 'node:sqlite';
import {chmod, mkdir, mkdtemp, open, realpath, rename, rm} from 'node:fs/promises';
import path from 'node:path';
import {openDatabase} from './db.mjs';
import {config} from './config.mjs';

const target=process.argv[2];
if(!target)throw Error('用法：node backup-db.mjs /app/data/backups/suiji.sqlite');
const original=path.resolve(config.databasePath);
const requested=path.resolve(target);
if(requested===original)throw Error('备份路径不能覆盖正在使用的数据库');
await mkdir(path.dirname(requested),{recursive:true,mode:0o700});
const directory=await realpath(path.dirname(requested));
const destination=path.join(directory,path.basename(requested));
const db=openDatabase();
let temporary;
try{
 if(destination===await realpath(original))throw Error('备份路径不能覆盖正在使用的数据库');
 temporary=await mkdtemp(path.join(directory,'.suiji-backup-'));
 const staged=path.join(temporary,'backup.sqlite');
 const fd=await open(staged,'wx',0o600);
 await fd.close();
 await backup(db,staged);
 await chmod(staged,0o600);
 await rename(staged,destination);
 console.log('数据库备份完成');
}finally{
 db.close();
 if(temporary)await rm(temporary,{recursive:true,force:true});
}
