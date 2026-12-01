import test from 'node:test';import assert from 'node:assert/strict';
import {cents,validDate,normalizeDate,summarize,groups,defaults,parseCSV,csvCell,exportCSV,detectHeader,detectColumns,mapImport,duplicate,duplicateStatus,validateBackup,checkRecord} from './dist/core.mjs';
const rec=(kind,amount,category='food',date='2026-11-30')=>({id:kind+amount,kind,cents:cents(amount),category,date,note:''});
test('amounts use integer cents and reject ambiguous precision',()=>{assert.equal(cents('￥1,234.50'),123450);assert.equal(cents('0.29'),29);for(const x of ['-2','0','1.001','1e3','NaN','','Infinity'])assert.throws(()=>cents(x));});
test('calendar validation includes leap years and imported Chinese dates',()=>{assert.ok(validDate('2024-02-29'));assert.equal(validDate('2026-02-29'),false);assert.equal(validDate('2026-04-31'),false);assert.equal(normalizeDate('2026/1/2 16:22:00'),'2026-01-02');assert.equal(normalizeDate('2026年11月30日'),'2026-11-30');});
test('refund reduces expense while transfers do not change totals',()=>{const rows=[rec('income','1000','salary'),rec('expense','0.10'),rec('expense','0.20'),rec('refund','0.10'),rec('transfer','500','')];assert.deepEqual(summarize(rows),{income:100000,expense:20,refund:10,net:99980,count:4});const g=groups(rows,defaults);assert.equal(g[0].name,'餐饮');assert.equal(g[0].amount,20);assert.equal(groups([rec('refund','20')],defaults)[0].amount,-2000);});
test('CSV preserves quotes, embedded lines and commas',()=>{const rows=Array.from({length:2},(_,i)=>({...rec(i?'income':'expense',i?'100':'12.80',i?'salary':'food'),note:'午饭, "店名"\n第二行'}));const csv=exportCSV(rows,defaults),parsed=parseCSV(csv);assert.equal(parsed.length,3);assert.equal(parsed[1][4],rows[0].note);const mapped=mapImport(parsed.slice(1),detectColumns(parsed[0]),defaults);assert.equal(mapped[0].category,'food');assert.equal(mapped[1].kind,'income');assert.equal(mapped[1].amount,'100.00');});
test('WeChat preamble and tab separated exports are detected',()=>{const text='微信支付账单明细\n导出时间：2026-11-30\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号\n2026-11-30 12:00:00,商户消费,面馆,午饭,支出,￥18.00,零钱,支付成功,123\n2026-11-30 13:00:00,充值,银行卡,充值,不计收支,200,银行卡,支付成功,124';const rows=parseCSV(text),h=detectHeader(rows);assert.equal(h,2);const r=mapImport(rows.slice(h+1),detectColumns(rows[h]),defaults);assert.equal(r[0].date,'2026-11-30');assert.equal(cents(r[0].amount),1800);assert.equal(r[0].externalId,'123');assert.equal(r[1].selected,false);assert.equal(r[1].kind,'transfer');assert.equal(parseCSV('日期\t收支类型\t金额\n2026-11-30\t收入\t100')[1][2],'100');});
test('duplicate detection is a warning for same day, kind and amount',()=>{assert.ok(duplicate(rec('expense','12.80'),[rec('expense','12.80')]));assert.ok(!duplicate(rec('income','12.80','salary'),[rec('expense','12.80')]));assert.ok(!duplicate(rec('expense','12.80','food','2026-11-29'),[rec('expense','12.80')]));});
test('backup restore rejects invalid categories, ids and calendar data',()=>{const b={version:1,categories:defaults,records:[rec('expense','18')]};assert.equal(validateBackup(b).records.length,1);assert.throws(()=>validateBackup({...b,records:[{...b.records[0],category:'salary'}]}));assert.throws(()=>validateBackup({...b,records:[{...b.records[0],date:'2026-02-30'}]}));assert.throws(()=>validateBackup({...b,records:[...b.records,...b.records]}));assert.throws(()=>checkRecord({...b.records[0],cents:1.1},defaults));});

test('CSV exports spreadsheet-sensitive leading text as a literal value', () => {
  for (const label of ['＋商家','\t-备注','\n＠分类']) {
    assert.ok(csvCell(label).startsWith('"’'));
  }
  assert.equal(csvCell('午饭, "门店"'), '"午饭, ""门店"""');
});

test('CSV amounts with no direction column infer explicit signs, leaving unsigned rows undecided', () => {
  const columns = detectColumns(['日期','金额']);
  const imported = mapImport([
    ['2026-11-30','+12.34'], ['2026-11-30','-5.60'], ['2026-11-30','7.89'],
  ], columns, defaults);
  assert.deepEqual(imported.map(row => [row.kind, row.amount]), [
    ['income','12.34'], ['expense','5.60'], ['','7.89'],
  ]);
});

test('import deduplication distinguishes source identifiers from a similar payment', () => {
  const first = {...rec('expense','12.34'), source:'wechat', externalId:'receipt-45'};
  assert.equal(duplicateStatus({...first, note:'same receipt'}, [first]), 'exact');
  assert.equal(duplicateStatus({...first, source:'alipay'}, [first]), 'heuristic');
  assert.equal(duplicateStatus({...first, externalId:'receipt-46'}, [first]), 'heuristic');
  assert.equal(duplicateStatus({...first, source:'alipay', cents:900}, [first]), null);
});
