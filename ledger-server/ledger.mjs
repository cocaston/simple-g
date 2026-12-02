import {randomUUID} from 'node:crypto';
import {backupCategory,backupRecord,checkCategory,checkRecord,validateBackup,totalsJSON,groups,validDate,MAX_BACKUP_BYTES,MAX_BACKUP_CATEGORIES,MAX_BACKUP_RECORDS,MAX_OPERATIONS,ENTITY_ID_PATTERN,ENTITIES,OPERATION_RULES} from './dist/core.mjs';
export const problem=(code,message,status=400,details)=>Object.assign(Error(message),{code,status,details});
const entityId=new RegExp(ENTITY_ID_PATTERN);
export const identifier=v=>typeof v==='string'&&entityId.test(v);
export function initializeLedger(db){db.exec(`CREATE TABLE IF NOT EXISTS ledger_migrations(user_id TEXT PRIMARY KEY REFERENCES users(id));
CREATE TABLE IF NOT EXISTS categories_v1(user_id TEXT NOT NULL REFERENCES users(id),id TEXT NOT NULL,name TEXT NOT NULL,type TEXT NOT NULL,version INTEGER NOT NULL,updated_at TEXT NOT NULL,deleted INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(user_id,id));
CREATE TABLE IF NOT EXISTS transactions_v1(user_id TEXT NOT NULL REFERENCES users(id),id TEXT NOT NULL,date TEXT NOT NULL,kind TEXT NOT NULL,cents INTEGER NOT NULL,category TEXT,note TEXT NOT NULL,source TEXT NOT NULL DEFAULT '',external_id TEXT NOT NULL DEFAULT '',created_at TEXT NOT NULL,version INTEGER NOT NULL,updated_at TEXT NOT NULL,deleted INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(user_id,id),FOREIGN KEY(user_id,category) REFERENCES categories_v1(user_id,id));
CREATE INDEX IF NOT EXISTS transaction_date_v1 ON transactions_v1(user_id,deleted,date,id);
CREATE INDEX IF NOT EXISTS transaction_category_v1 ON transactions_v1(user_id,category,deleted);
CREATE TABLE IF NOT EXISTS changes_v1(seq INTEGER PRIMARY KEY AUTOINCREMENT,user_id TEXT NOT NULL REFERENCES users(id),entity TEXT NOT NULL,id TEXT NOT NULL,payload TEXT NOT NULL);
CREATE INDEX IF NOT EXISTS change_user_v1 ON changes_v1(user_id,seq);
CREATE TABLE IF NOT EXISTS idempotency_v1(user_id TEXT NOT NULL REFERENCES users(id),key TEXT NOT NULL,request_hash TEXT NOT NULL,response TEXT NOT NULL,status INTEGER NOT NULL,created_at INTEGER NOT NULL,PRIMARY KEY(user_id,key));`);
 db.exec(`CREATE TABLE IF NOT EXISTS ledger_sync_bounds(user_id TEXT PRIMARY KEY REFERENCES users(id), minimum_cursor INTEGER NOT NULL);
 CREATE TABLE IF NOT EXISTS ledger_usage(user_id TEXT PRIMARY KEY REFERENCES users(id), records INTEGER NOT NULL,categories INTEGER NOT NULL,bytes INTEGER NOT NULL);`);
 db.exec('BEGIN IMMEDIATE');
 try{
  if(!db.prepare('PRAGMA table_info(changes_v1)').all().some(row=>row.name==='occurred_at')){
   db.exec('ALTER TABLE changes_v1 ADD COLUMN occurred_at INTEGER NOT NULL DEFAULT 0');
   db.prepare(`UPDATE changes_v1 SET occurred_at=COALESCE(unixepoch(json_extract(payload,'$.updatedAt'))*1000,?)`).run(Date.now());
  }
  db.exec('CREATE INDEX IF NOT EXISTS changes_age_v1 ON changes_v1(occurred_at)');
  db.exec('COMMIT');
 }catch(error){db.exec('ROLLBACK');throw error;}
 for(const row of db.prepare('SELECT user_id FROM ledgers WHERE user_id NOT IN (SELECT user_id FROM ledger_migrations)').all()){
  db.exec('BEGIN IMMEDIATE');
  try{
   if(!db.prepare('SELECT 1 FROM ledger_migrations WHERE user_id=?').get(row.user_id)){
    const old=db.prepare('SELECT document FROM ledgers WHERE user_id=?').get(row.user_id);
    seedLedger(db,row.user_id,validateBackup(JSON.parse(old.document),{legacy:true}));
   }
   db.exec('COMMIT');
  }catch(error){db.exec('ROLLBACK');throw error;}
 }
}
function backupSize(entity,record){
 if(!record||record.deleted)return 0;
 return Buffer.byteLength(JSON.stringify(entity==='category'?backupCategory(record):backupRecord(record)))+1;
}
export function ledgerUsage(db,user){
 const current=db.prepare('SELECT records,categories,bytes FROM ledger_usage WHERE user_id=?').get(user);
 if(current)return current;
 let records=0,categories=0,bytes=0;
 for(const [entity,table] of [['category','categories_v1'],['transaction','transactions_v1']]){
  for(const row of db.prepare(`SELECT * FROM ${table} WHERE user_id=? AND deleted=0`).iterate(user)){
   bytes+=backupSize(entity,decode(row,entity));
   if(entity==='category')categories++;else records++;
  }
 }
 db.prepare('INSERT OR IGNORE INTO ledger_usage VALUES(?,?,?,?)').run(user,records,categories,bytes);
 return db.prepare('SELECT records,categories,bytes FROM ledger_usage WHERE user_id=?').get(user);
}
const quotas={records:MAX_BACKUP_RECORDS,categories:MAX_BACKUP_CATEGORIES,bytes:MAX_BACKUP_BYTES-4096};
export function checkLedgerCapacity(db,user,previous){
 const usage=ledgerUsage(db,user);
 if(Object.entries(quotas).some(([key,max])=>usage[key]>max&&(!previous||usage[key]>previous[key])))throw problem('LEDGER_CAPACITY','账本超过 JSON 备份容量，请减少活动记录或使用整库 SQLite 备份',413);
}
function trackUsage(db,user,entity,id,record){
 const table=entity==='category'?'categories_v1':'transactions_v1';
 const previous=decode(db.prepare(`SELECT * FROM ${table} WHERE user_id=? AND id=?`).get(user,id),entity);
 const delta=Number(!record.deleted)-Number(Boolean(previous&&!previous.deleted));
 db.prepare('UPDATE ledger_usage SET records=records+?,categories=categories+?,bytes=bytes+? WHERE user_id=?')
  .run(entity==='transaction'?delta:0,entity==='category'?delta:0,backupSize(entity,record)-backupSize(entity,previous),user);
}
export function seedLedger(db,user,data,when=new Date().toISOString()){ledgerUsage(db,user);for(const c of data.categories)writeEntity(db,user,'category',{...c,version:1,updatedAt:when,deleted:false});for(const r of data.records)writeEntity(db,user,'transaction',{...r,createdAt:r.createdAt||when,version:1,updatedAt:when,deleted:false});db.prepare('INSERT INTO ledger_migrations VALUES(?)').run(user);}
function decode(row,entity){if(!row)return null;return entity==='category'?{id:row.id,name:row.name,type:row.type,version:row.version,updatedAt:row.updated_at,deleted:!!row.deleted}:{id:row.id,date:row.date,kind:row.kind,cents:row.cents,category:row.category||'',note:row.note,source:row.source,externalId:row.external_id,createdAt:row.created_at,version:row.version,updatedAt:row.updated_at,deleted:!!row.deleted};}
export function getEntity(db,user,entity,id,includeDeleted=false){if(!identifier(id))throw problem('INVALID_ID','编号格式不正确');const table=entity==='category'?'categories_v1':'transactions_v1';const r=decode(db.prepare(`SELECT * FROM ${table} WHERE user_id=? AND id=?`).get(user,id),entity);if(!r||r.deleted&&!includeDeleted)throw problem('NOT_FOUND','记录不存在',404);return r;}
export const cursor=dbUser=>Number(dbUser||0);
function minimumCursor(db,user){return db.prepare('SELECT minimum_cursor FROM ledger_sync_bounds WHERE user_id=?').get(user)?.minimum_cursor||0;}
export function currentCursor(db,user){return Math.max(minimumCursor(db,user),db.prepare('SELECT COALESCE(MAX(seq),0) AS value FROM changes_v1 WHERE user_id=?').get(user).value);}
export function maintainLedger(db,now,days=30){
 const cutoff=now-days*86400000,before=new Date(cutoff).toISOString();
 db.exec('BEGIN IMMEDIATE');
 try{
  db.prepare(`INSERT INTO ledger_sync_bounds(user_id,minimum_cursor)
   SELECT user_id,MAX(seq) FROM changes_v1 WHERE occurred_at<? GROUP BY user_id
   ON CONFLICT(user_id) DO UPDATE SET minimum_cursor=MAX(minimum_cursor,excluded.minimum_cursor)`).run(cutoff);
  db.prepare('DELETE FROM changes_v1 WHERE occurred_at<?').run(cutoff);
  db.prepare(`UPDATE transactions_v1 SET date='',kind='transfer',cents=0,category=NULL,note='',source='',external_id='',created_at='' WHERE deleted=1 AND date<>'' AND updated_at<?`).run(before);
  db.prepare(`UPDATE categories_v1 SET name='' WHERE deleted=1 AND name<>'' AND updated_at<?`).run(before);
  db.exec('COMMIT');
 }catch(error){db.exec('ROLLBACK');throw error;}
}
export function pruneLegacyLedgerCopies(db){
 return Number(db.prepare('DELETE FROM ledgers WHERE user_id IN (SELECT user_id FROM ledger_migrations)').run().changes);
}
function writeEntity(db,user,entity,o){trackUsage(db,user,entity,o.id,o);if(entity==='category'){db.prepare('INSERT INTO categories_v1 VALUES(?,?,?,?,?,?,?) ON CONFLICT(user_id,id) DO UPDATE SET name=excluded.name,type=excluded.type,version=excluded.version,updated_at=excluded.updated_at,deleted=excluded.deleted').run(user,o.id,o.name,o.type,o.version,o.updatedAt,Number(o.deleted));}else{db.prepare('INSERT INTO transactions_v1 VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(user_id,id) DO UPDATE SET date=excluded.date,kind=excluded.kind,cents=excluded.cents,category=excluded.category,note=excluded.note,source=excluded.source,external_id=excluded.external_id,created_at=excluded.created_at,version=excluded.version,updated_at=excluded.updated_at,deleted=excluded.deleted').run(user,o.id,o.date,o.kind,o.cents,o.category||null,o.note,o.source||'',o.externalId||'',o.createdAt,o.version,o.updatedAt,Number(o.deleted));}const event={entity,id:o.id,data:o};const r=db.prepare('INSERT INTO changes_v1(user_id,entity,id,payload,occurred_at) VALUES(?,?,?,?,?)').run(user,entity,o.id,JSON.stringify(o),Date.parse(o.updatedAt));return{...event,cursor:Number(r.lastInsertRowid)};}
export function categories(db,user,deleted=false){return db.prepare(`SELECT * FROM categories_v1 WHERE user_id=? ${deleted?'':'AND deleted=0'} ORDER BY type,name,id`).all(user).map(r=>decode(r,'category'));}
export function snapshot(db,user,query=new URLSearchParams()){
 const cursor=currentCursor(db,user),page=query.has('limit')||query.has('after')||query.has('cursor');
 if(!page){
  const usage=ledgerUsage(db,user);
  if(usage.bytes>MAX_BACKUP_BYTES*2)throw problem('SNAPSHOT_REQUIRES_PAGING','账本较大，请使用分页快照读取',413);
  return{cursor,data:{version:1,categories:categories(db,user),records:db.prepare('SELECT * FROM transactions_v1 WHERE user_id=? AND deleted=0 ORDER BY date,id').all(user).map(r=>decode(r,'transaction'))}};
 }
 if(query.has('cursor')&&integer(query.get('cursor'),0,Number.MAX_SAFE_INTEGER,'cursor')!==cursor)throw problem('SNAPSHOT_CHANGED','分页期间账本已更新，请重新读取快照',409);
 const after=query.get('after'),limit=integer(query.get('limit')||'1000',1,2000,'limit');
 const rows=after===null?db.prepare('SELECT * FROM transactions_v1 WHERE user_id=? AND deleted=0 ORDER BY id LIMIT ?').all(user,limit+1):db.prepare('SELECT * FROM transactions_v1 WHERE user_id=? AND deleted=0 AND id>? ORDER BY id LIMIT ?').all(user,after,limit+1);
 const records=rows.slice(0,limit).map(row=>decode(row,'transaction'));
 return{cursor,data:{version:1,categories:after===null?categories(db,user):[],records},nextAfter:rows.length>limit?records.at(-1).id:null};
}
export function exportBackup(db,user,now){
 checkLedgerCapacity(db,user);
 const records=db.prepare('SELECT * FROM transactions_v1 WHERE user_id=? AND deleted=0 ORDER BY date,id').all(user).map(row=>backupRecord(decode(row,'transaction')));
 const data={version:1,categories:categories(db,user).map(backupCategory),records,exportedAt:new Date(now).toISOString()};
 try{validateBackup(data);if(!data.categories.every(c=>identifier(c.id))||!records.every(r=>identifier(r.id)))throw Error('账本包含旧版无效编号');}catch(error){throw problem('BACKUP_DATA_INVALID',error.message+'；可先使用整库 SQLite 备份',409);}
 return data;
}
function expectedVersion(current,version){if(!Number.isSafeInteger(version)||version<1)throw problem('VERSION_REQUIRED','修改或删除需要提供正整数 version');if(current.version!==version)throw problem('VERSION_CONFLICT','该记录已在其他设备修改，请读取最新记录后处理',409,{current});}
export function applyOperations(db,user,operations,when=new Date().toISOString()){if(!Array.isArray(operations)||!operations.length||operations.length>MAX_OPERATIONS)throw problem('INVALID_BATCH','每批需要 1–1000 个操作');const events=[];for(let i=0;i<operations.length;i++){try{const op=operations[i];if(!op||!ENTITIES.includes(op.entity)||typeof op.action!=='string'||!Object.hasOwn(OPERATION_RULES,op.action))throw problem('INVALID_OPERATION','操作类型不正确');const entity=op.entity,rule=OPERATION_RULES[op.action],id=op.id===undefined&&!rule.version?randomUUID():op.id;if(!identifier(id))throw problem('INVALID_ID','编号格式不正确');let previous=null;try{previous=getEntity(db,user,entity,id,true);}catch(e){if(e.status!==404)throw e;}
 if(op.action==='create'){if(previous)throw problem('ID_EXISTS','编号已使用，请使用新编号',409);}else{if(!previous||previous.deleted&&op.action!=='restore')throw problem('NOT_FOUND','记录不存在',404);if(op.action==='restore'&&!previous.deleted)throw problem('NOT_DELETED','记录尚未删除',409);if(op.action==='restore'&&!(entity==='category'?previous.name:previous.date))throw problem('RESTORE_EXPIRED','删除记录已超过恢复期限',410);expectedVersion(previous,op.version);}
 if(op.action==='delete'){if(entity==='category'){const used=db.prepare('SELECT * FROM transactions_v1 WHERE user_id=? AND category=? AND deleted=0').all(user,id);if(used.length){if(!op.replacementId)throw problem('CATEGORY_IN_USE','分类仍被账目使用，请提供 replacementId',409);const replacement=getEntity(db,user,'category',op.replacementId);if(replacement.id===id||replacement.type!==previous.type)throw problem('INVALID_REPLACEMENT','迁移分类类型不匹配');for(const row of used){const r=decode(row,'transaction');events.push(writeEntity(db,user,'transaction',{...r,category:replacement.id,version:r.version+1,updatedAt:when}));}}}events.push(writeEntity(db,user,entity,{...previous,version:previous.version+1,updatedAt:when,deleted:true}));continue;}
 const input=op.data;if(!input||typeof input!=='object'||Array.isArray(input))throw problem('INVALID_DATA','缺少有效 data 对象');let next;
 if(entity==='category'){
  try{next=checkCategory({id,name:input.name??previous?.name,type:input.type??previous?.type});}catch(error){throw problem('INVALID_CATEGORY',error.message);}
  if(previous&&next.type!==previous.type)throw problem('CATEGORY_TYPE_IMMUTABLE','分类收支类型不能修改');
  if(db.prepare('SELECT id FROM categories_v1 WHERE user_id=? AND type=? AND name=? AND deleted=0 AND id<>?').get(user,next.type,next.name,id))throw problem('CATEGORY_EXISTS','同类型中已存在此分类名称',409);
 }
 else{next={id,date:input.date??previous?.date,kind:input.kind??previous?.kind,cents:input.cents??previous?.cents,category:input.category??previous?.category??'',note:input.note??previous?.note??'',source:input.source??previous?.source??'',externalId:input.externalId??previous?.externalId??'',createdAt:previous?.createdAt||when};if(next.kind==='transfer')next.category='';
 if(typeof next.category!=='string')throw problem('INVALID_TRANSACTION','分类编号须为字符串');
 const cat=next.category?db.prepare('SELECT id,type FROM categories_v1 WHERE user_id=? AND id=? AND deleted=0').get(user,next.category):null;try{checkRecord(next,cat?[cat]:[]);}catch(e){throw problem('INVALID_TRANSACTION',e.message);}}
 events.push(writeEntity(db,user,entity,{...next,version:(previous?.version||0)+1,updatedAt:when,deleted:false}));
 }catch(e){e.details={...e.details,operationIndex:i};throw e;}}
 return{events,cursor:currentCursor(db,user)};}
export function createTransaction(db,user,input,when){
 const entry={entity:'transaction',action:'create',id:input.id,data:input};
 if(input.categorySnapshot===undefined||input.kind==='transfer'||typeof input.category!=='string'||!identifier(input.category)){
  return applyOperations(db,user,[entry],when);
 }
 const original=db.prepare('SELECT name,type,deleted FROM categories_v1 WHERE user_id=? AND id=?').get(user,input.category);
 if(original&&!original.deleted)return applyOperations(db,user,[entry],when);
 const snapshot=input.categorySnapshot??original;
 if(!snapshot)return applyOperations(db,user,[entry],when);
 let category;
 try{category=checkCategory({name:snapshot.name,type:snapshot.type});}
 catch(error){throw problem('INVALID_TRANSACTION',error.message);}
 const match=db.prepare('SELECT id FROM categories_v1 WHERE user_id=? AND name=? AND type=? AND deleted=0').get(user,category.name,category.type);
 const id=match?.id??randomUUID();
 entry.data={...input,category:id};
 const operations=match?[entry]:[{entity:'category',action:'create',id,data:category},entry];
 return applyOperations(db,user,operations,when);
}
export function queryTransactions(db,user,query){const where=['user_id=?','deleted=0'],args=[user];const add=(clause,value)=>{where.push(clause);args.push(value);};const start=query.get('start'),end=query.get('end');if(start&&!validDate(start)||end&&!validDate(end)||start&&end&&start>end)throw problem('INVALID_DATE_RANGE','日期范围无效');if(start)add('date>=?',start);if(end)add('date<=?',end);const kind=query.get('kind');if(kind){if(!['income','expense','refund','transfer'].includes(kind))throw problem('INVALID_KIND','收支类型无效');add('kind=?',kind);}if(query.get('category'))add('category=?',query.get('category'));const q=query.get('q');if(q){if(q.length>200)throw problem('INVALID_SEARCH','搜索词过长');add('instr(lower(note),lower(?))>0',q);}return{where:where.join(' AND '),args};}
export function listTransactions(db,user,query){const filters=queryTransactions(db,user,query),limit=integer(query.get('limit')||'50',1,200,'limit'),page=integer(query.get('page')||'1',1,100000,'page');const total=db.prepare(`SELECT COUNT(*) AS count FROM transactions_v1 WHERE ${filters.where}`).get(...filters.args).count;const items=db.prepare(`SELECT * FROM transactions_v1 WHERE ${filters.where} ORDER BY date DESC,id DESC LIMIT ? OFFSET ?`).all(...filters.args,limit,(page-1)*limit).map(r=>decode(r,'transaction'));return{items,total,page,limit,hasMore:page*limit<total};}
export function integer(v,min,max,name){if(!/^\d+$/.test(String(v))||!Number.isSafeInteger(Number(v))||Number(v)<min||Number(v)>max)throw problem('INVALID_PARAMETER',`${name} 参数无效`);return Number(v);}
export function syncChanges(db,user,query){const after=integer(query.get('cursor')||'0',0,Number.MAX_SAFE_INTEGER,'cursor'),current=currentCursor(db,user);if(after<minimumCursor(db,user))throw problem('SYNC_RESET_REQUIRED','同步记录已过期，请重新获取快照',409);if(after>current)throw problem('INVALID_CURSOR','同步游标超过当前账本，请重新获取快照',409);const until=query.has('until')?integer(query.get('until'),after,current,'until'):current;const limit=integer(query.get('limit')||'200',1,500,'limit');const rows=db.prepare('SELECT * FROM changes_v1 WHERE user_id=? AND seq>? AND seq<=? ORDER BY seq LIMIT ?').all(user,after,until,limit+1);const more=rows.length>limit,items=rows.slice(0,limit).map(r=>({cursor:r.seq,entity:r.entity,id:r.id,data:JSON.parse(r.payload)}));return{changes:items,nextCursor:more?items.at(-1).cursor:until,until,hasMore:more};}
export function statistics(db,user,query){
 const filters=queryTransactions(db,user,query),level=query.get('level')||'parent',period=query.get('period')||'day';
 if(!['parent','detail'].includes(level)||!['day','month'].includes(period))throw problem('INVALID_PARAMETER','统计层级或周期无效');
 const totalsColumns=`COALESCE(SUM(CASE WHEN kind='income' THEN cents ELSE 0 END),0) income,
  COALESCE(SUM(CASE WHEN kind='expense' THEN cents ELSE 0 END),0) expense,
  COALESCE(SUM(CASE WHEN kind='refund' THEN cents ELSE 0 END),0) refund,
  COUNT(CASE WHEN kind<>'transfer' THEN 1 END) count`;
 const exact=(sql,...args)=>{const query=db.prepare(sql);query.setReadBigInts(true);return query.all(...args);};
 const total=r=>totalsJSON(r.income,r.expense,r.refund,Number(r.count));
 const rows=exact(`SELECT kind,category,SUM(cents) cents,COUNT(*) count FROM transactions_v1 WHERE ${filters.where} AND kind<>'transfer' GROUP BY kind,category`,...filters.args)
  .map(row=>({...row,count:Number(row.count)}));
 const date=period==='month'?'substr(date,1,7)':'date';
 const trend=exact(`SELECT ${date} bucket,${totalsColumns} FROM transactions_v1 WHERE ${filters.where} GROUP BY bucket ORDER BY bucket`,...filters.args);
 const sum=exact(`SELECT ${totalsColumns} FROM transactions_v1 WHERE ${filters.where}`,...filters.args)[0];
 const cats=categories(db,user),group=type=>groups(rows,cats,type,type==='income'?'detail':level).map(g=>({...g,ids:[...g.ids]}));
 return{currency:'CNY',unit:'cent',start:query.get('start'),end:query.get('end'),totals:total(sum),expenseGroups:group('expense'),incomeGroups:group('income'),trend:trend.map(row=>({date:row.bucket,...total(row)})),cursor:currentCursor(db,user)};
}

function previousEntity(db,user,entity,id){
 try{return getEntity(db,user,entity,id,true);}catch(error){if(error.status!==404)throw error;return null;}
}
export function restoreBackup(db,user,input,when=new Date().toISOString()){
 const current=currentCursor(db,user);
 if(input.baseCursor!==current)throw problem('RESTORE_CONFLICT','账本已更新，请重新读取后再恢复备份',409);
 let data;
 try{data=validateBackup(input.data);}catch(error){throw problem('INVALID_BACKUP',error.message);}
 if(!data.categories.every(c=>identifier(c.id))||!data.records.every(r=>identifier(r.id)))throw problem('INVALID_ID','备份中的编号须为不超过 100 位的字母、数字或 _ . : -');
 const recordIds=new Set(data.records.map(r=>r.id)),categoryIds=new Set(data.categories.map(c=>c.id));
 const oldCategories=categories(db,user);
 const oldRecords=db.prepare('SELECT * FROM transactions_v1 WHERE user_id=? AND deleted=0 ORDER BY id').all(user);
 for(const row of oldRecords){
  if(recordIds.has(row.id))continue;
  const r=decode(row,'transaction');
  writeEntity(db,user,'transaction',{...r,version:r.version+1,updatedAt:when,deleted:true});
 }
 for(const c of data.categories){
  const previous=previousEntity(db,user,'category',c.id);
  writeEntity(db,user,'category',{...c,version:(previous?.version||0)+1,updatedAt:when,deleted:false});
 }
 for(const r of data.records){
  const previous=previousEntity(db,user,'transaction',r.id);
  writeEntity(db,user,'transaction',{...r,createdAt:previous?.createdAt||r.createdAt||when,version:(previous?.version||0)+1,updatedAt:when,deleted:false});
 }
 for(const c of oldCategories)if(!categoryIds.has(c.id))writeEntity(db,user,'category',{...c,version:c.version+1,updatedAt:when,deleted:true});
 checkLedgerCapacity(db,user);
 return{cursor:currentCursor(db,user),counts:{records:data.records.length,categories:data.categories.length}};
}
