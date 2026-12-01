export const VERSION=1;
export const MAX_BACKUP_BYTES=32*1024*1024;
export const MAX_BACKUP_RECORDS=100000;
export const MAX_BACKUP_CATEGORIES=1000;
export const MAX_OPERATIONS=1000;
export const MAX_TRANSACTION_CENTS=999999999999;
export const MAX_CATEGORY_NAME=80;
export const MAX_NOTE_LENGTH=500;
export const MAX_SOURCE_LENGTH=100;
export const MAX_EXTERNAL_ID_LENGTH=200;
export const ENTITY_ID_PATTERN='^(?!\\.{1,2}$)[A-Za-z0-9_.:-]{1,100}$';
export const ENTITIES=['category','transaction'];
export const OPERATION_RULES={
 create:{version:false,data:true},update:{version:true,data:true},delete:{version:true,data:false},restore:{version:true,data:true},
};
export const kinds={expense:'支出',income:'收入',refund:'退款',transfer:'内部转账'};
export const defaults=[['food','餐饮 / 正餐','expense'],['drink','餐饮 / 奶茶咖啡','expense'],['snack','餐饮 / 零食','expense'],['grocery','生活 / 日用品','expense'],['clothes','购物 / 衣物','expense'],['digital','购物 / 数码','expense'],['bus','交通 / 公共交通','expense'],['taxi','交通 / 打车','expense'],['house','居住 / 房租水电','expense'],['fun','娱乐','expense'],['health','医疗健康','expense'],['other-exp','其他支出','expense'],['salary','工资','income'],['bonus','奖金','income'],['parttime','兼职','income'],['other-inc','其他收入','income']].map(([id,name,type])=>({id,name,type}));
export const uid=()=>globalThis.crypto.randomUUID();
export function money(c){
 const value=BigInt(c),absolute=value<0n?-value:value;
 return (value<0n?'-':'')+(absolute/100n).toLocaleString('zh-CN')+'.'+String(absolute%100n).padStart(2,'0');
}
export const amountJSON=value=>value<=BigInt(Number.MAX_SAFE_INTEGER)&&value>=BigInt(Number.MIN_SAFE_INTEGER)?Number(value):String(value);
export function cents(v){const s=String(v??'').replace(/[¥￥,\s]/g,'');if(!/^\d+(\.\d{1,2})?$/.test(s))throw Error('金额须大于 0，最多两位小数');const [a,b='']=s.split('.');const n=Number(a)*100+Number(b.padEnd(2,'0'));if(!Number.isSafeInteger(n)||n<=0||n>MAX_TRANSACTION_CENTS)throw Error('金额超出范围');return n;}
export function validDate(s){if(typeof s!=='string'||!/^\d{4}-\d{2}-\d{2}$/.test(s))return false;const d=new Date(s+'T12:00:00Z');return !isNaN(d)&&d.toISOString().slice(0,10)===s&&Number(s.slice(0,4))>=1900;}
export function normalizeDate(s){s=String(s??'').trim();const m=s.match(/^(\d{4})[-/年](\d{1,2})[-/月](\d{1,2})/);if(m){const d=`${m[1]}-${m[2].padStart(2,'0')}-${m[3].padStart(2,'0')}`;return validDate(d)?d:'';}return validDate(s)?s:'';}
export function checkRecord(r,categories,{legacy=false}={}){if(!validDate(r.date))throw Error('请填写有效日期');if(typeof r.kind!=='string'||!Object.hasOwn(kinds,r.kind))throw Error('请选择收支类型');if(!Number.isSafeInteger(r.cents)||r.cents<=0||r.cents>MAX_TRANSACTION_CENTS)throw Error('金额须大于 0，最多两位小数');if(r.kind!=='transfer'&&!categories.some(c=>c.id===r.category&&c.type===(r.kind==='income'?'income':'expense')))throw Error('请选择匹配的分类');if(typeof r.note!=='string'||r.note.length>MAX_NOTE_LENGTH)throw Error('备注最多 500 字');if(!legacy&&(r.source!==undefined&&(typeof r.source!=='string'||r.source.length>MAX_SOURCE_LENGTH)||r.externalId!==undefined&&(typeof r.externalId!=='string'||r.externalId.length>MAX_EXTERNAL_ID_LENGTH)))throw Error('来源或外部单号无效');return r;}
export function checkCategory(c){
 if(!c||typeof c.name!=='string'||!c.name.trim()||c.name.trim().length>MAX_CATEGORY_NAME||!['income','expense'].includes(c.type))throw Error('分类名称或类型无效');
 return {...c,name:c.name.trim()};
}
export function totalsJSON(income,expense,refund,count){
 return{income:amountJSON(income),expense:amountJSON(expense-refund),refund:amountJSON(refund),net:amountJSON(income-expense+refund),count};
}
export function summarize(records){
 let income=0n,expense=0n,refund=0n,count=0;
 for(const r of records){
  if(r.kind==='income'){income+=BigInt(r.cents);count++;}
  if(r.kind==='expense'){expense+=BigInt(r.cents);count++;}
  if(r.kind==='refund'){refund+=BigInt(r.cents);count++;}
 }
 return totalsJSON(income,expense,refund,count);
}
export function groups(records,categories,type='expense',level='parent'){
 const map=new Map(),names=new Map(categories.map(c=>[c.id,c.name]));
 for(const r of records){
  if(type==='income'?r.kind!=='income':!['expense','refund'].includes(r.kind))continue;
  const name=names.get(r.category)??'未分类',key=level==='parent'?name.split(/\s*\/\s*/)[0]:name;
  const group=map.get(key)??{name:key,amount:0n,count:0,ids:new Set()};
  const amount=BigInt(r.cents);
  group.amount+=r.kind==='refund'?-amount:amount;
  group.count+=r.count??1;group.ids.add(r.category);map.set(key,group);
 }
 return [...map.values()].sort((a,b)=>a.amount===b.amount?0:a.amount>b.amount?-1:1).map(g=>({...g,amount:amountJSON(g.amount)}));
}
export function duplicateStatus(r,records){
 if(r.externalId&&r.source&&r.source!=='file'&&records.some(o=>r.externalId===o.externalId&&r.source===o.source))return'exact';
 if(r.kind&&records.some(o=>o.date===r.date&&o.cents===r.cents&&o.kind===r.kind))return'heuristic';
 return null;
}
export const duplicate=(r,records)=>Boolean(duplicateStatus(r,records));
export function parseCSV(input,delimiter){let text=String(input).replace(/^\uFEFF/,'');const delim=delimiter??((text.split(/\r?\n/).find(l=>l.includes('金额'))??text.split(/\r?\n/)[0]).includes('\t')?'\t':',');const rows=[];let row=[],field='',quoted=false;for(let i=0;i<text.length;i++){const c=text[i];if(c==='"'){if(quoted&&text[i+1]==='"'){field+='"';i++;}else quoted=!quoted;}else if(c===delim&&!quoted){row.push(field.trim());field='';}else if((c==='\n'||c==='\r')&&!quoted){if(c==='\r'&&text[i+1]==='\n')i++;row.push(field.trim());if(row.some(Boolean))rows.push(row);row=[];field='';}else field+=c;}if(quoted)throw Error('文件中有未闭合的引号，请检查 CSV 格式');row.push(field.trim());if(row.some(Boolean))rows.push(row);return rows;}
export function csvCell(value){
 const text=String(value??'');
 const normalized=text.normalize('NFKC').replace(/^[\s\p{Cc}\p{Cf}]+/u,'');
 // A literal typography character survives spreadsheet re-export as plain text.
 const guarded=/^[=+@\-−]/.test(normalized)||/^[\p{Cc}\p{Cf}]/u.test(text)?'’'+text:text;
 return '"'+guarded.replaceAll('"','""')+'"';
}
export function exportCSV(records,cats){return '\uFEFF'+[['日期','收支类型','金额','分类','备注'],...records.map(r=>[r.date,kinds[r.kind],(r.cents/100).toFixed(2),cats.find(c=>c.id===r.category)?.name??'',r.note])].map(row=>row.map(csvCell).join(',')).join('\r\n');}
export function detectHeader(rows){return rows.findIndex(row=>row.some(c=>/金额/.test(c))&&row.some(c=>/时间|日期/.test(c)));}
export function detectColumns(header){const find=rx=>header.findIndex(h=>rx.test(String(h).trim()));return{date:find(/交易时间|交易创建时间|付款时间|^日期$|^时间$/),amount:find(/金额/),kind:find(/^收支类型$|^收.?支$|^资金流向$/),category:find(/^分类$|^消费分类$/),note:find(/^备注$|^商品说明$|^商品名称$|^商品$/),counterparty:find(/^交易对方$|^对方$/),status:find(/^交易状态$|^当前状态$/),transaction:find(/^交易类型$/),externalId:find(/^交易订单号$|^交易号$|^交易单号$/)};}
export function mapImport(rows,columns,categories,source='file'){
 const at=(r,key)=>columns[key]>=0?String(r[columns[key]]??'').trim():'';
 return rows.filter(row=>at(row,'date')||at(row,'amount')).map(row=>{
  const k=at(row,'kind').toLowerCase(),t=at(row,'transaction'),status=at(row,'status'),catName=at(row,'category');
  const note=at(row,'note')||at(row,'counterparty')||t,raw=at(row,'amount').normalize('NFKC');
  let kind='';
  if(/不计|转账|中性|其他|transfer/.test(k))kind='transfer';
  else if(/退款|refund/.test(k+t.toLowerCase()))kind='refund';
  else if(/收入|income/.test(k))kind=/退款/.test(note)?'refund':'income';
  else if(/支出|expense/.test(k))kind='expense';
  else if(!k&&/^[+−-]/.test(raw))kind=raw[0]==='+'?'income':'expense';
  const matching=kind?categories.find(c=>c.name===catName&&c.type===(kind==='income'?'income':'expense')):null;
  return{date:normalizeDate(at(row,'date')),kind,amount:raw.replace(/^[+−-]/,''),category:matching?.id??'',note:note.slice(0,500),source,externalId:at(row,'externalId'),selected:kind!=='transfer'&&!/关闭|失败|撤销/.test(status),status};
 });
}
export function backupRecord(r){
 return{id:r.id,kind:r.kind,date:r.date,cents:r.cents,category:r.kind==='transfer'?'':r.category,note:r.note,createdAt:r.createdAt||'',source:r.source??'',externalId:r.externalId??''};
}
export const backupCategory=c=>({id:c.id,name:c.name,type:c.type});
export function validateBackup(data,{legacy=false}={}){
 if(data?.version!==VERSION||!Array.isArray(data.records)||!Array.isArray(data.categories))throw Error('不是有效的随记备份文件');
 if(data.categories.length>MAX_BACKUP_CATEGORIES||data.records.length>MAX_BACKUP_RECORDS)throw Error('备份文件内容过多');
 const ids=new Set(),names=new Set(),categories=data.categories.map(c=>{
  if(!c||typeof c.id!=='string'||!c.id||ids.has(c.id))throw Error('备份中的分类无效');
  const checked=checkCategory(c),normalized=backupCategory(legacy?c:checked),key=normalized.type+'\u0000'+normalized.name;
  if(!legacy&&names.has(key))throw Error('备份中有同类型的重复分类名称');
  ids.add(c.id);names.add(key);
  return normalized;
 });
 const byId=new Map(categories.map(c=>[c.id,c])),rids=new Set(),records=data.records.map(r=>{
  if(typeof r?.id!=='string'||!r.id||rids.has(r.id))throw Error('备份中的账目编号无效');
  const c=byId.get(r.category);
  checkRecord(r,c?[c]:[],{legacy});
  if(!legacy&&r.createdAt!==undefined&&(typeof r.createdAt!=='string'||r.createdAt.length>64))throw Error('备份中的创建时间无效');
  rids.add(r.id);
  return backupRecord(legacy?{...r,createdAt:typeof r.createdAt==='string'?r.createdAt:'',source:typeof r.source==='string'?r.source:'',externalId:typeof r.externalId==='string'?r.externalId:''}:r);
 });
 return{version:VERSION,records,categories};
}
