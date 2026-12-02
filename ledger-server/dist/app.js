import {SuijiClient} from './api-client.mjs';
import {showUserManagement} from './admin-ui.mjs';
import {VERSION,kinds,defaults,uid,money,cents,validDate,checkRecord,summarize,groups,duplicateStatus,parseCSV,exportCSV,detectHeader,detectColumns,mapImport,validateBackup,amountJSON,MAX_BACKUP_BYTES} from './core.mjs';
const $=s=>document.querySelector(s),$$=s=>[...document.querySelectorAll(s)];
const esc=v=>String(v??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const paths={book:'M4 4h13a3 3 0 0 1 3 3v14H7a3 3 0 0 1-3-3V4Zm0 13h16M8 8h8M8 12h5',chart:'M4 20h17M7 16v-5m5 5V5m5 11V8',grid:'M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h6v6h-6z',leaf:'M5 20C3 8 12 3 21 4c0 10-4 17-13 14M7 17l9-8',shield:'m12 3 8 3v6c0 5-8 9-8 9s-8-4-8-9V6l8-3Zm-4 9 3 3 5-6',download:'M12 3v12m-5-5 5 5 5-5M4 16v5h16v-5',upload:'M12 16V4m-5 5 5-5 5 5M4 16v5h16v-5',plus:'M12 5v14M5 12h14',check:'m5 12 4 4L19 6',close:'m6 6 12 12M6 18 18 6','chevron-left':'m14 6-6 6 6 6','chevron-right':'m10 6 6 6-6 6',search:'M16 16l5 5M18 10a8 8 0 1 1-16 0 8 8 0 0 1 16 0',calendar:'M4 5h16v16H4zM8 2v6m8-6v6M4 10h16',pencil:'m4 16 11-11 4 4L8 20H4v-4Zm9-9 4 4',trash:'M4 6h16M9 3h6m-9 3 1 15h10l1-15M10 10v7m4-7v7',income:'M12 4v15m-6-6 6 6 6-6',expense:'M12 20V5m-6 6 6-6 6 6',wallet:'M4 5h16v15H4V5Zm11 6h6v5h-6v-5',file:'M5 3h9l5 5v13H5V3Zm9 0v6h5M9 13h6m-6 4h6',info:'M12 11v6m0-10v1M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0'};
const icon=n=>`<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="${paths[n]??paths.book}"/></svg>`;
function hydrate(root=document){root.querySelectorAll('[data-icon]').forEach(e=>e.innerHTML=icon(e.dataset.icon));}
hydrate();
const today=()=>{const d=new Date();return `${d.getFullYear()}-${String(d.getMonth()+1).padStart(2,'0')}-${String(d.getDate()).padStart(2,'0')}`;};
let DRAFT='',loadError='',data={version:VERSION,records:[],categories:structuredClone(defaults)};
let savedData=null,demo=false,page='ledger',month=today().slice(0,7),pagination=1,period='day',drill=null,toastTimer;
let drafts=null,revision=0,session=null,saving=false,accountEpoch=0,ledgerWork=Promise.resolve();
const entityVersions=new Map();
const newDraft=(prev={})=>({id:uid(),kind:prev.kind||'expense',date:prev.date||today(),amount:'',category:'',note:''});
drafts=drafts?.map(d=>({...newDraft(),...d}))??[newDraft(),newDraft(),newDraft()];
let savedDrafts=null;
$('#month').value=month;
function toast(message,error=false,action=null){clearTimeout(toastTimer);const e=$('#toast');e.className=error?'error':'';e.replaceChildren(document.createTextNode(message));if(action){const b=document.createElement('button');b.textContent=action.label;b.onclick=()=>{action.run();e.hidden=true;};e.append(b);}e.hidden=false;toastTimer=setTimeout(()=>e.hidden=true,action?9000:5000);}
async function commit(operations){
 if(demo){applyDemoOperations(operations);return true;}
 if(saving){toast('正在保存，请稍候');return false;}
 const epoch=accountEpoch;
 saving=true;
 try{
  await submitWrite('/batch',{operations});
  sameAccount(epoch);
  $('#sync-status').textContent=session.demo?'已更新临时账本':'已保存到服务器';
  void pullChanges().then(changed=>{if(changed)renderSynced();}).catch(()=>{});
  return true;
 }catch(error){
  if(epoch!==accountEpoch)return false;
  const action=error.status===409&&error.code!=='ACCOUNT_CHANGED'?{label:'载入最新账目',run:()=>reloadLedger().catch(()=>{})}:null;
  toast(error.message,true,action);
  if(error.status===401)showLogin(session?.demo?'测试会话已结束，临时账本已丢弃。':'登录已过期，请重新登录。未保存的草稿仍在此浏览器中。');
  return false;
 }finally{if(epoch===accountEpoch)saving=false;}
}
function change(entity,action,value,{replacementId}={}){
 const existing=entityVersions.get(entity+':'+value.id);
 const result={entity,action,id:value.id};
 if(action!=='create')result.version=value.version??existing?.version;
 if(action!=='delete')result.data=shape(entity,value);
 if(replacementId)result.replacementId=replacementId;
 return result;
}
function createRecords(records){return records.map(value=>change('transaction','create',value));}
function applyDemoOperations(operations){
 for(const op of operations){
  const field=op.entity==='category'?'categories':'records';
  if(op.action==='delete'){
   data[field]=data[field].filter(value=>value.id!==op.id);
   if(op.entity==='category'&&op.replacementId)data.records=data.records.map(record=>record.category===op.id?{...record,category:op.replacementId}:record);
  }else{
   const previous=data[field].find(value=>value.id===op.id);
   const value={...previous,...op.data,id:op.id};
   data[field]=[...data[field].filter(item=>item.id!==op.id),value];
  }
 }
}
function persistDraft(){if(demo||session?.demo){$('#draft-status').textContent='草稿仅在当前页面暂存';return;}try{localStorage.setItem(DRAFT,JSON.stringify(drafts));$('#draft-status').textContent='草稿已保留';}catch{$('#draft-status').textContent='草稿未能保存';}}
function catName(id){return data.categories.find(c=>c.id===id)?.name??'内部转账';}
function catOptions(kind,selected='',empty=true){const type=kind==='income'?'income':'expense';return (empty?'<option value="">选择分类</option>':'')+data.categories.filter(c=>c.type===type).map(c=>`<option value="${esc(c.id)}" ${selected===c.id?'selected':''}>${esc(c.name)}</option>`).join('');}
function kindOptions(selected){return (selected?'':'<option value="">选择收支类型</option>')+Object.entries(kinds).map(([id,n])=>`<option value="${id}" ${id===selected?'selected':''}>${n}</option>`).join('');}
function empty(title,text,ic='book'){return `<div class="empty-state"><div class="empty-symbol">${icon(ic)}</div><h3>${esc(title)}</h3><p>${esc(text)}</p></div>`;}
function monthRecords(){return data.records.filter(r=>r.date.startsWith(month));}
function renderSummary(){const rows=monthRecords(),s=summarize(rows);const expCount=rows.filter(r=>r.kind==='expense').length,incCount=rows.filter(r=>r.kind==='income').length;const label=`${Number(month.slice(5))}月`;$('#summary').innerHTML=[{cls:'income',name:label+'收入',amount:s.income,ic:'income',foot:`共 <b>${incCount}</b> 笔收入`},{cls:'expense',name:label+'支出',amount:s.expense,ic:'expense',foot:`共 <b>${expCount}</b> 笔支出${s.refund?` · 已扣除退款 ¥${money(s.refund)}`:''}`},{cls:'net',name:label+'结余',amount:s.net,ic:'wallet',foot:'所选月份的收入 − 支出'}].map(o=>`<div class="summary-card ${o.cls}"><div class="summary-top"><span>${o.name}</span><span class="summary-icon">${icon(o.ic)}</span></div><div class="summary-value"><small>¥</small>${money(o.amount)}</div><div class="summary-foot">${o.foot}</div></div>`).join('');}
function renderDrafts(){ $('#draft-rows').innerHTML=drafts.map((r,i)=>`<tr data-index="${i}"><td><select data-field="kind" aria-label="第${i+1}行收支类型">${kindOptions(r.kind)}</select></td><td><input type="date" data-field="date" value="${esc(r.date)}" aria-label="第${i+1}行日期"></td><td><input class="amount" inputmode="decimal" data-field="amount" value="${esc(r.amount)}" placeholder="0.00" aria-label="第${i+1}行金额" autocomplete="off"></td><td><select data-field="category" aria-label="第${i+1}行分类" ${r.kind==='transfer'?'disabled':''}>${catOptions(r.kind,r.category)}</select></td><td><input data-field="note" maxlength="500" value="${esc(r.note)}" placeholder="记点什么…" aria-label="第${i+1}行备注"></td><td><button class="icon-btn remove-draft" aria-label="移除第${i+1}行" data-index="${i}">${icon('close')}</button></td></tr>`).join('');}
function renderFilterCats(){const val=$('#filter-cat').value;$('#filter-cat').innerHTML='<option value="">全部分类</option>'+data.categories.map(c=>`<option value="${esc(c.id)}">${esc(c.name)}</option>`).join('');$('#filter-cat').value=val;}
function filtered(){const q=$('#search').value.trim().toLowerCase(),kind=$('#filter-kind').value,cat=$('#filter-cat').value,start=$('#start-date').value,end=$('#end-date').value;return data.records.filter(r=>{if(start||end){if(start&&r.date<start||end&&r.date>end)return false;}else if(!r.date.startsWith(month))return false;if(kind&&r.kind!==kind)return false;if(cat&&r.category!==cat)return false;if(drill?.ids&&!drill.ids.includes(r.category))return false;if(drill?.kind==='expense'&&!['expense','refund'].includes(r.kind))return false;if(drill?.kind==='income'&&r.kind!=='income')return false;return !q||`${catName(r.category)} ${r.note}`.toLowerCase().includes(q);}).sort((a,b)=>b.date.localeCompare(a.date)||(b.createdAt||'').localeCompare(a.createdAt||''));}
const glyph=name=>/餐饮|正餐/.test(name)?'食':/奶茶|咖啡/.test(name)?'饮':/交通|打车/.test(name)?'行':/工资|奖金|兼职/.test(name)?'收':/房|居住/.test(name)?'居':/购物|衣|数码/.test(name)?'物':/娱乐/.test(name)?'乐':'记';
function renderRecords(){const rows=filtered(),pages=Math.max(1,Math.ceil(rows.length/15));pagination=Math.min(pagination,pages);$('#record-count').textContent=`${rows.length} 笔`;$('#records').innerHTML=rows.slice((pagination-1)*15,pagination*15).map(r=>`<tr><td>${esc(r.date)}</td><td title="${esc(catName(r.category))}"><div class="cat-cell"><span class="cat-glyph ${r.kind==='income'?'income':''}">${glyph(catName(r.category))}</span><span>${esc(catName(r.category))}</span></div></td><td class="note" title="${esc(r.note)}">${esc(r.note)||'—'}</td><td><span class="type-pill ${r.kind}">${kinds[r.kind]}</span></td><td class="right"><span class="amount-display ${r.kind}">${r.kind==='expense'?'−':r.kind==='transfer'?'': '+'}${money(r.cents)}</span></td><td class="right"><button class="icon-btn" data-edit="${esc(r.id)}" aria-label="修改${esc(r.date)}的${esc(catName(r.category))}记录">${icon('pencil')}</button><button class="icon-btn" data-delete="${esc(r.id)}" aria-label="删除${esc(r.date)}的${esc(catName(r.category))}记录">${icon('trash')}</button></td></tr>`).join('');$('#records-empty').innerHTML=rows.length?'':empty(data.records.length?'没有符合条件的账目':'从第一笔开始吧',data.records.length?'试试切换月份或调整筛选条件。':'在上方填写收支，也可以导入已有账单。');$('#result-total').textContent=`共 ${rows.length} 笔 · 当前筛选收入 ¥${money(summarize(rows).income)} / 支出 ¥${money(summarize(rows).expense)}`;$('#page-number').textContent=`${pagination} / ${pages}`;$('#prev-page').disabled=pagination<=1;$('#next-page').disabled=pagination>=pages;$('#reset-filter').hidden=!($('#search').value||$('#filter-kind').value||$('#filter-cat').value||$('#start-date').value||$('#end-date').value||drill);$('#drill-banner').hidden=!drill;if(drill)$('#drill-banner').innerHTML=`统计筛选：${esc(drill.name)} <button id="clear-drill">清除统计筛选</button>`;}
function resetFilters(){['search','filter-kind','filter-cat','start-date','end-date'].forEach(id=>$('#'+id).value='');drill=null;pagination=1;$('#range-filter').hidden=true;}
function navigate(p){window.scrollTo({top:0,behavior:'instant'});page=p;['ledger','stats','categories'].forEach(n=>$('#'+n+'-page').hidden=n!==p);$$('[data-page]').forEach(b=>b.classList.toggle('active',b.dataset.page===p));const names={ledger:['日常账目','把琐碎记下来，让每一笔都有迹可循。','账目'],stats:['收支统计','看看钱从哪里来，又花在了哪里。','统计'],categories:['分类设置','按自己的生活习惯，整理每一笔。','分类设置']};$('#page-title').textContent=names[p][0];$('#page-subtitle').textContent=names[p][1];$('#current-page').textContent=names[p][2];$('.month-control').hidden=p==='categories';$('#summary').hidden=p==='categories';if(p==='stats')renderStats();if(p==='categories')renderCategories();}
function renderSynced(){renderSummary();renderFilterCats();renderRecords();if(page==='stats'&&(session||demo))renderStats();if(page==='categories')renderCategories();}
function renderAll(){renderDrafts();renderSynced();}
async function saveDrafts(){const records=[],t=new Date().toISOString();let failed=false;$$('#draft-rows .invalid').forEach(e=>e.classList.remove('invalid'));for(let i=0;i<drafts.length;i++){const d=drafts[i];if(!d.amount&&!d.category&&!d.note)continue;try{records.push(checkRecord({id:d.id||uid(),kind:d.kind,date:d.date,cents:cents(d.amount),category:d.kind==='transfer'?'':d.category,note:d.note,createdAt:t},data.categories));}catch(e){const tr=$(`#draft-rows tr[data-index="${i}"]`);let field=!validDate(d.date)?'date':!d.amount?'amount':!d.category&&d.kind!=='transfer'?'category':'amount';tr.querySelector(`[data-field="${field}"]`).classList.add('invalid');if(!failed){toast(`第 ${i+1} 行：${e.message}`,true);tr.querySelector(`[data-field="${field}"]`).focus();}failed=true;}}if(failed)return;if(!records.length){toast('先填写一笔金额和分类');return;}if(!await commit(createRecords(records)))return;const last=drafts.filter(d=>d.amount||d.category||d.note).at(-1);drafts=[newDraft(last),newDraft(last),newDraft(last)];persistDraft();if(!records.some(r=>r.date.startsWith(month))){month=records.at(-1).date.slice(0,7);$('#month').value=month;}resetFilters();renderAll();toast(`已保存 ${records.length} 笔账目${demo?'（示例）':''}`);}
$('#draft-rows').addEventListener('input',e=>{const f=e.target.dataset.field;if(!f)return;const i=Number(e.target.closest('tr').dataset.index);drafts[i][f]=e.target.value;e.target.classList.remove('invalid');persistDraft();});
$('#draft-rows').addEventListener('change',e=>{if(e.target.dataset.field==='kind'){const i=Number(e.target.closest('tr').dataset.index);drafts[i].kind=e.target.value;drafts[i].category='';persistDraft();renderDrafts();$(`#draft-rows tr[data-index="${i}"] [data-field="category"]`).focus();}});
$('#draft-rows').addEventListener('click',e=>{const b=e.target.closest('.remove-draft');if(!b)return;drafts.splice(Number(b.dataset.index),1);if(!drafts.length)drafts.push(newDraft());persistDraft();renderDrafts();});
$('#draft-rows').addEventListener('keydown',e=>{if(e.key!=='Enter'||e.isComposing||e.target.tagName==='SELECT')return;e.preventDefault();if(e.ctrlKey||e.metaKey){saveDrafts();return;}const i=Number(e.target.closest('tr').dataset.index);if(i===drafts.length-1)drafts.push(newDraft(drafts[i]));else if(!drafts[i+1].amount&&!drafts[i+1].category&&!drafts[i+1].note){drafts[i+1].date=drafts[i].date;drafts[i+1].kind=drafts[i].kind;}persistDraft();renderDrafts();$(`#draft-rows tr[data-index="${i+1}"] [data-field="amount"]`).focus();});
$('#add-row').onclick=()=>{if(drafts.length>=1000){toast('每批最多 1000 行，请先保存',true);return;}drafts.push(newDraft(drafts.at(-1)));persistDraft();renderDrafts();$('#draft-rows tr:last-child [data-field="amount"]').focus();};$('#save-drafts').onclick=saveDrafts;
$$('[data-page]').forEach(b=>b.onclick=()=>navigate(b.dataset.page));
['search','filter-kind','filter-cat','start-date','end-date'].forEach(id=>$('#'+id).addEventListener(id==='search'?'input':'change',()=>{pagination=1;renderRecords();}));
$('#reset-filter').onclick=()=>{resetFilters();renderRecords();};$('#date-filter').onclick=()=>$('#range-filter').hidden=!$('#range-filter').hidden;
$('#drill-banner').onclick=e=>{if(e.target.closest('#clear-drill')){resetFilters();renderRecords();}};
$('#prev-page').onclick=()=>{pagination--;renderRecords();};$('#next-page').onclick=()=>{pagination++;renderRecords();};
function changeMonth(value){if(!/^\d{4}-\d{2}$/.test(value))return;month=value;$('#month').value=month;resetFilters();renderSummary();renderRecords();if(page==='stats')renderStats();}
$('#month').onchange=e=>changeMonth(e.target.value);function stepMonth(n){const [y,m]=month.split('-').map(Number),d=new Date(y,m-1+n,1);changeMonth(`${d.getFullYear()}-${String(d.getMonth()+1).padStart(2,'0')}`);}$('#prev-month').onclick=()=>stepMonth(-1);$('#next-month').onclick=()=>stepMonth(1);$('#this-month').onclick=()=>changeMonth(today().slice(0,7));
function modal(title,body,footer='',wide=false){const d=$('#modal');d.classList.toggle('wide',wide);$('#modal-content').innerHTML=`<div class="modal-head"><h2>${esc(title)}</h2><button class="icon-btn" data-close aria-label="关闭弹窗">${icon('close')}</button></div><div class="modal-body">${body}</div>${footer?`<div class="modal-foot">${footer}</div>`:''}`;if(!d.open)d.showModal();}
function closeModal(){$('#modal').close();}
$('#modal').addEventListener('click',e=>{if(e.target.closest('[data-close]'))closeModal();if(e.target===$('#modal')){const r=e.target.getBoundingClientRect();if(e.clientX<r.left||e.clientX>r.right||e.clientY<r.top||e.clientY>r.bottom)closeModal();}});
function editRecord(id){const r=data.records.find(r=>r.id===id);if(!r)return;modal('修改账目',`<form id="edit-form"><div class="form-grid"><label class="form-field">收支类型<select id="edit-kind">${kindOptions(r.kind)}</select></label><label class="form-field">日期<input id="edit-date" type="date" value="${r.date}" required></label><label class="form-field">金额（元）<input id="edit-amount" inputmode="decimal" value="${(r.cents/100).toFixed(2)}" required></label><label class="form-field">分类<select id="edit-cat" ${r.kind==='transfer'?'disabled':''}>${catOptions(r.kind,r.category)}</select></label><label class="form-field full">备注<input id="edit-note" maxlength="500" value="${esc(r.note)}"></label></div><p id="edit-error" class="form-error" role="alert"></p><button type="submit" hidden>保存</button></form>`,`<button class="btn secondary" data-close>取消</button><button class="btn primary" id="edit-save">保存修改</button>`);$('#edit-kind').onchange=()=>{const k=$('#edit-kind').value;$('#edit-cat').innerHTML=catOptions(k);$('#edit-cat').disabled=k==='transfer';};const save=async e=>{e?.preventDefault();try{const next=checkRecord({...r,kind:$('#edit-kind').value,date:$('#edit-date').value,cents:cents($('#edit-amount').value),category:$('#edit-kind').value==='transfer'?'':$('#edit-cat').value,note:$('#edit-note').value},data.categories);if(await commit([change('transaction','update',next)])){closeModal();renderAll();toast('修改已保存');}}catch(e){$('#edit-error').textContent=e.message;}};$('#edit-form').onsubmit=save;$('#edit-save').onclick=save;}
$('#records').onclick=async e=>{const edit=e.target.closest('[data-edit]'),del=e.target.closest('[data-delete]');if(edit)editRecord(edit.dataset.edit);if(del){const r=data.records.find(r=>r.id===del.dataset.delete);if(!r)return;if(await commit([change('transaction','delete',r)])){const deletedVersion=demo?0:entityVersions.get('transaction:'+r.id)?.version;renderAll();toast('已删除这笔账目',false,{label:'撤销',run:async()=>{if(!data.records.some(o=>o.id===r.id)&&await commit([change('transaction','restore',{...r,version:deletedVersion})])){renderAll();toast('已恢复账目');}}});}}};
const palette=['#63866a','#97af7c','#c4cda6','#b8a67f','#7eaaa2','#d9bc8b','#a2b6b8','#889c8c','#c8a99b','#859875','#b3be9b','#d0d7bc'];
function drillTo({name,ids,kind,start,end}){resetFilters();drill={name,ids,kind};if(start||end){$('#start-date').value=start??'';$('#end-date').value=end??'';$('#range-filter').hidden=false;}navigate('ledger');renderRecords();$('.records-panel').scrollIntoView({behavior:'smooth',block:'start'});}
let statsRequest=0,trendRequest=0;async function statisticsFromServer(start,end,period='day',level='parent'){try{return await api('/api/v1/statistics?start='+start+'&end='+end+'&period='+period+'&level='+level);}catch(e){toast('统计暂时无法加载：'+e.message,true);return null;}}
async function renderStats(){const ticket=++statsRequest,rows=monthRecords(),level=$('#category-level').value;const end=month+'-'+new Date(Number(month.slice(0,4)),Number(month.slice(5)),0).getDate();const remote=demo?null:await statisticsFromServer(month+'-01',end,'day',level);if(ticket!==statsRequest||!demo&&!remote)return;for(const type of ['expense','income']){const g=remote?(type==='expense'?remote.expenseGroups:remote.incomeGroups).map(o=>({...o,ids:new Set(o.ids)})):groups(rows,data.categories,type,type==='income'?'detail':level),total=amountJSON(g.reduce((s,o)=>s+BigInt(o.amount),0n)),positive=g.reduce((s,o)=>s+Math.max(0,Number(o.amount)),0),target=$('#'+type+'-chart');if(!g.length){target.innerHTML=empty(type==='expense'?'这个月还没有支出':'这个月还没有收入','保存账目后，分类统计就会出现在这里。','chart');continue;}const list=g.map((o,i)=>`<button class="category-bar" data-stat-type="${type}" data-stat-index="${i}" title="查看${esc(o.name)}的明细"><div class="bar-label"><span>${esc(o.name)}</span><b>¥${money(o.amount)}</b></div><div class="bar-track"><div class="bar-fill" style="width:${positive?Math.max(0,o.amount)/positive*100:0}%;background:${type==='income'?'#86ad93':palette[i%palette.length]}"></div></div><span class="bar-meta">${o.count} 笔${total>0&&o.amount>=0?' · '+(Number(o.amount)/Number(total)*100).toFixed(1)+'%':''}${o.amount<0?' · 本月退款超过消费':''}</span></button>`).join('');if(type==='expense'){let current=0;const stops=g.filter(o=>o.amount>0).map((o,i)=>{const start=current;current+=o.amount/positive*100;return `${palette[g.indexOf(o)%palette.length]} ${start}% ${current}%`;}).join(',');target.innerHTML=`<div class="donut-wrap"><div class="donut" role="img" aria-label="支出分类占比图" style="background:${stops?`conic-gradient(${stops})`:'#edf2e7'}"><div class="donut-center"><span>净支出（元）</span><b>${money(total)}</b></div></div><div class="chart-list">${list}</div></div>${g.some(o=>o.amount<0)?'<p class="stats-note" style="padding:0 24px">环形图按正值绘制，退款净额请查看列表。</p>':''}`;}else target.innerHTML=`<div class="income-list">${list}</div>`;target.querySelectorAll('[data-stat-index]').forEach(b=>b.onclick=()=>{const o=g[Number(b.dataset.statIndex)];drillTo({name:o.name,ids:[...o.ids],kind:type});});}renderTrend();}
async function renderTrend(){const ticket=++trendRequest;const [y,m]=month.split('-').map(Number);let buckets=[];if(period==='day'){const days=new Date(y,m,0).getDate();buckets=Array.from({length:days},(_,i)=>{const key=`${month}-${String(i+1).padStart(2,'0')}`;return{key,label:String(i+1),rows:data.records.filter(r=>r.date===key),start:key,end:key};});$('#trend-title').textContent=`${Number(month.slice(5))}月每日收支`;}else{buckets=Array.from({length:12},(_,i)=>{const d=new Date(y,m-12+i,1),key=`${d.getFullYear()}-${String(d.getMonth()+1).padStart(2,'0')}`;return{key,label:`${d.getMonth()+1}月`,rows:data.records.filter(r=>r.date.startsWith(key)),start:key+'-01',end:key+'-'+new Date(d.getFullYear(),d.getMonth()+1,0).getDate()};});$('#trend-title').textContent='近12个月收支';}const remote=demo?null:await statisticsFromServer(buckets[0].start,buckets.at(-1).end,period);if(ticket!==trendRequest||!demo&&!remote)return;const byDate=new Map(remote?.trend.map(o=>[o.date,o])||[]);const sums=buckets.map(b=>remote?(byDate.get(b.key)||summarize([])):summarize(b.rows)),absolute=v=>{const n=BigInt(v);return n<0n?-n:n;},max=sums.flatMap(s=>[BigInt(s.income),absolute(s.expense)]).reduce((a,b)=>a>b?a:b,1n);$('#trend-chart').innerHTML=`<div class="trend-scroll"><div class="trend-scale"><span>最高 ¥${money(max===1n&&!buckets.some(b=>b.rows.length)?0:max)}</span><span>${period==='day'?'日期':'月份'}</span></div><div class="trend-plot">${buckets.map((b,i)=>{const s=sums[i];return `<button class="trend-column" data-bucket="${i}" aria-label="${b.key}，收入${money(s.income)}元，支出${money(s.expense)}元，查看明细"><span class="trend-tooltip">${b.key}<br>收入 ¥${money(s.income)}<br>支出 ¥${money(s.expense)}<br>结余 ¥${money(s.net)}</span><span class="trend-bars"><span class="trend-bar" style="height:${Number(s.income)/Number(max)*172}px"></span><span class="trend-bar expense ${s.expense<0?'negative':''}" style="height:${Number(absolute(s.expense))/Number(max)*172}px"></span></span><span class="trend-label">${b.label}</span></button>`;}).join('')}</div></div>`;$$('[data-bucket]').forEach(b=>b.onclick=()=>{const o=buckets[Number(b.dataset.bucket)];drillTo({name:o.key+'的收支',start:o.start,end:o.end});});}
$$('[data-period]').forEach(b=>b.onclick=()=>{period=b.dataset.period;$$('[data-period]').forEach(x=>x.classList.toggle('active',x===b));renderTrend();});$('#category-level').onchange=renderStats;
function renderCategories(){$('#category-lists').innerHTML=['expense','income'].map(type=>`<section class="panel"><div class="panel-heading"><h2>${type==='income'?'收入':'支出'}分类 <span class="count">${data.categories.filter(c=>c.type===type).length} 个</span></h2></div>${data.categories.filter(c=>c.type===type).map(c=>`<div class="category-item"><span class="cat-glyph ${type==='income'?'income':''}">${glyph(c.name)}</span><span class="cat-name">${esc(c.name)}</span><small>${data.records.filter(r=>r.category===c.id).length} 笔</small><button class="icon-btn" data-edit-cat="${esc(c.id)}" aria-label="修改分类${esc(c.name)}">${icon('pencil')}</button><button class="icon-btn" data-delete-cat="${esc(c.id)}" aria-label="删除分类${esc(c.name)}">${icon('trash')}</button></div>`).join('')}</section>`).join('');}
function categoryForm(id){const newId=id||uid();const c=data.categories.find(c=>c.id===id);modal(c?'修改分类':'新增分类',`<form id="category-form"><div class="form-grid"><label class="form-field">类型<select id="cat-type" ${c?'disabled':''}><option value="expense">支出</option><option value="income" ${c?.type==='income'?'selected':''}>收入</option></select></label><label class="form-field full">分类名称<input id="cat-name" placeholder="例如：餐饮 / 早餐" maxlength="80" value="${esc(c?.name??'')}" required></label></div><p class="form-error" id="cat-error" role="alert"></p><button hidden type="submit">保存</button></form>`,`<button class="btn secondary" data-close>取消</button><button class="btn primary" id="cat-save">保存分类</button>`);const save=async e=>{e?.preventDefault();const name=$('#cat-name').value.trim().replace(/\s*[/／]\s*/g,' / '),type=$('#cat-type').value;if(!name){$('#cat-error').textContent='请填写分类名称';return;}if(data.categories.some(x=>x.id!==id&&x.type===type&&x.name===name)){$('#cat-error').textContent='这个分类已经存在';return;}const next={...c,id:newId,name,type};if(await commit([change('category',c?'update':'create',next)])){closeModal();renderAll();toast('分类已保存');}};$('#cat-save').onclick=save;$('#category-form').onsubmit=save;$('#cat-name').focus();}
$('#add-category').onclick=()=>categoryForm();
$('#category-lists').onclick=e=>{const edit=e.target.closest('[data-edit-cat]'),del=e.target.closest('[data-delete-cat]');if(edit)categoryForm(edit.dataset.editCat);if(del){const c=data.categories.find(c=>c.id===del.dataset.deleteCat),count=data.records.filter(r=>r.category===c.id).length,options=data.categories.filter(o=>o.id!==c.id&&o.type===c.type);modal('删除分类',count?`<p>“${esc(c.name)}”已有 ${count} 笔账目。请选择这些账目迁移到的分类，历史金额会完整保留。</p><label class="form-field">迁移到<select id="merge-cat"><option value="">选择目标分类</option>${options.map(o=>`<option value="${esc(o.id)}">${esc(o.name)}</option>`).join('')}</select></label><p id="merge-error" class="form-error" role="alert"></p>`:`<p>确定删除分类“${esc(c.name)}”吗？</p>`,`<button class="btn secondary" data-close>取消</button><button class="btn danger" id="confirm-delete-cat">删除分类</button>`);$('#confirm-delete-cat').onclick=async()=>{const target=$('#merge-cat')?.value;if(count&&!target){$('#merge-error').textContent='请先选择迁移分类；也可以取消后新增一个分类。';return;}if(await commit([change('category','delete',c,{replacementId:target})])){closeModal();renderAll();toast('分类已删除');}};}};
function download(content,name,type='application/json'){const blob=new Blob([content],{type}),url=URL.createObjectURL(blob),a=document.createElement('a');a.href=url;a.download=name;document.body.append(a);a.click();a.remove();setTimeout(()=>URL.revokeObjectURL(url),1000);}
async function backup(format='json'){
 try{
  const value=demo?{...data,exportedAt:new Date().toISOString()}:await api('/api/v1/backups/export');
  if(format==='csv'){download(exportCSV(value.records,value.categories),`随记-全部账目-${today()}.csv`,'text/csv;charset=utf-8');toast('已导出全部账目');}
  else{download(JSON.stringify(value),`随记-完整备份-${today()}.json`);toast('已导出完整备份');}
 }catch(error){toast(error.message,true);}
}
$('#export-btn').onclick=()=>{modal('导出与备份',`<p>完整备份包含全部已保存账目和分类，可在“导入账单”中恢复。CSV 明细可用 Excel 打开。</p><button id="backup-all" class="backup-option">${icon('shield')}<span><b>完整备份 · JSON</b><small>全部 ${data.records.length} 笔账目和 ${data.categories.length} 个分类</small></span>${icon('download')}</button><button id="backup-csv" class="backup-option">${icon('file')}<span><b>全部账目 · CSV</b><small>适合在 Excel 中查看和分析</small></span>${icon('download')}</button>`);$('#backup-all').onclick=()=>{backup();closeModal();};$('#backup-csv').onclick=()=>{void backup('csv');closeModal();};};
$('#export-csv').onclick=()=>{const rows=filtered();if(!rows.length){toast('当前筛选没有可导出的账目');return;}download(exportCSV(rows,data.categories),`随记-账目明细-${month}.csv`,'text/csv;charset=utf-8');toast(`已导出当前筛选的 ${rows.length} 笔账目`);};
$('#storage-help').onclick=()=>{modal('服务器保存与备份','<p>已保存的账目存放在服务器数据库中。同一账号在不同设备登录后，可以载入同一份账本。未保存的草稿仅保留在当前浏览器。</p><p>如果其他设备已修改账本，保存时会提示先载入最新账目。完整备份可以用于迁移，恢复时会替换当前账号的账本。</p>','<button class="btn secondary" data-close>知道了</button><button class="btn primary" id="help-backup">导出完整备份</button>');$('#help-backup').onclick=()=>{backup();closeModal();};};
let importState=null;
function importIntro(){modal('导入账单',`<p>导入后先预览，再决定保存哪些账目。可修改日期、收支类型、分类和备注。</p><div class="upload-zone">${icon('upload')}<p>支持 CSV、TSV 和随记 JSON 备份<br><span class="muted">微信、支付宝账单可自动识别常见表头</span></p><button class="btn primary" id="choose-file">选择文件</button></div><div class="import-notes">· CSV、TSV 文件最大 10 MB，每次最多导入 1000 笔。JSON 备份上限为 32 MiB。<br>· 内部转账、失败和关闭的交易默认不勾选。<br>· 同日同额同类型账目会提示可能重复，可自行勾选保留。</div><button id="template-csv" class="text-btn">${icon('download')}下载标准 CSV 模板</button>`);$('#choose-file').onclick=()=>$('#file-input').click();$('#template-csv').onclick=()=>download('\uFEFF日期,收支类型,金额,分类,备注\r\n2026-11-30,支出,18.00,餐饮 / 正餐,午饭\r\n2026-11-30,收入,8000.00,工资,11月工资\r\n', '随记-导入模板.csv','text/csv;charset=utf-8');}
$('#import-btn').onclick=importIntro;
$('#file-input').onchange=async e=>{const file=e.target.files[0];e.target.value='';if(!file)return;const isBackup=file.name.toLowerCase().endsWith('.json'),maxBytes=isBackup?MAX_BACKUP_BYTES:10*1024*1024;if(file.size>maxBytes){toast('文件超过 '+(isBackup?'32 MiB':'10 MB')+' 上限',true);return;}const baseCursor=revision,epoch=accountEpoch,wasDemo=demo;try{const buf=await file.arrayBuffer();sameAccount(epoch);if(wasDemo!==demo)return;if(isBackup){const restored=validateBackup(JSON.parse(new TextDecoder().decode(buf)));modal('恢复完整备份',`<p>备份包含 <strong>${restored.records.length} 笔账目</strong> 和 <strong>${restored.categories.length} 个分类</strong>。</p><p>恢复会替换当前${demo?'示例':''}账本的 ${data.records.length} 笔账目和分类。建议先导出当前账本的完整备份。</p><button id="pre-restore-backup" class="text-btn">${icon('download')}先备份当前账本</button>`,`<button class="btn secondary" data-close>取消</button><button class="btn primary" id="restore-confirm">确认替换并恢复</button>`);$('#pre-restore-backup').onclick=()=>backup();$('#restore-confirm').onclick=async()=>{try{const result=await restoreServerBackup(restored,baseCursor);if(!result)return;closeModal();if(!result.loaded){toast(`已恢复 ${result.counts.records} 笔账目，最新账本暂未载入`,true);return;}loadError='';resetFilters();const latest=data.records.map(r=>r.date).sort().at(-1);if(latest)changeMonth(latest.slice(0,7));renderAll();toast(`已恢复 ${result.counts.records} 笔账目`);}catch(error){toast(error.message,true);}};return;}
if(!/\.(csv|tsv)$/i.test(file.name))throw Error('请选择 CSV、TSV 或随记 JSON 备份文件');
let text=new TextDecoder('utf-8').decode(buf);if(text.includes('\uFFFD'))text=new TextDecoder('gb18030').decode(buf);
importState={file:file.name,rows:parseCSV(text,/\.tsv$/i.test(file.name)?'\t':undefined)};setupImport();}catch(err){if(err.code!=='ACCOUNT_CHANGED')toast('无法导入：'+err.message,true);}};
function setupImport(){const s=importState;const h=detectHeader(s.rows);if(h<0)throw Error('未找到包含日期和金额的表头，请使用标准模板');s.header=s.rows[h].map(String);const heading=s.rows.slice(0,h+1).flat().join(' ');s.source=/微信支付/.test(heading)?'wechat':/支付宝/.test(heading)?'alipay':'file';s.body=s.rows.slice(h+1).filter(r=>r.some(c=>String(c).trim()));if(s.body.length>1000)throw Error('账单超过 1000 行，请按时间拆分文件后导入');s.columns=detectColumns(s.header);s.preview=mapImport(s.body,s.columns,data.categories,s.source);setImportDuplicates();renderImport();}
function setImportDuplicates(){const prior=[];for(const r of importState.preview){if(!r.id)r.id=uid();let n;try{n=cents(r.amount);}catch{n=0;}const rec={...r,cents:n};r.isDuplicate=n>0?duplicateStatus(rec,[...data.records,...prior]):null;if(r.isDuplicate==='exact')r.selected=false;prior.push(rec);}}
function mappingSelect(key,name){return `<label class="form-field">${name}<select data-mapping="${key}"><option value="-1">${['date','amount'].includes(key)?'请选择':'无此列'}</option>${importState.header.map((h,i)=>`<option value="${i}" ${importState.columns[key]===i?'selected':''}>${esc(h||`第${i+1}列`)}</option>`).join('')}</select></label>`;}
function renderImport(){const s=importState;modal('核对导入账单',`<div class="import-meta"><strong>${esc(s.file)}</strong><span>共 ${s.preview.length} 行</span><span class="muted">未识别的分类需要手动选择</span></div><details><summary style="font-size:13px;cursor:pointer;margin-bottom:14px">调整列对应关系</summary><div class="mapping-grid">${mappingSelect('date','日期列')}${mappingSelect('amount','金额列')}${mappingSelect('kind','收支类型列（无此列时请核对）')}${mappingSelect('category','分类列')}${mappingSelect('note','备注列')}</div><button class="btn secondary" id="update-mapping">按新列对应关系重新预览</button><p class="muted" style="margin-top:10px">重新预览会重置下方的修改。</p></details><div class="import-actions"><label><input type="checkbox" id="select-all-import">全选</label><button class="text-btn" id="exclude-duplicates">取消勾选疑似重复项</button><select id="bulk-category" aria-label="为勾选行批量分类"><option value="">批量设置分类…</option><optgroup label="支出 / 退款">${catOptions('expense','',false)}</optgroup><optgroup label="收入">${catOptions('income','',false)}</optgroup></select></div><div class="preview-scroll"><table class="import-table"><thead><tr><th style="width:40px">选</th><th style="width:130px">日期</th><th style="width:115px">类型</th><th style="width:100px">金额</th><th style="width:180px">分类</th><th>备注 / 原交易状态</th></tr></thead><tbody id="import-preview"></tbody></table></div><p class="form-error" id="import-error" role="alert"></p>`,`<span id="import-selected" class="muted"></span><button class="btn secondary" data-close>取消</button><button class="btn primary" id="confirm-import">保存选中账目</button>`,true);renderImportRows();
$('#update-mapping').onclick=()=>{const columns={...s.columns};$$('[data-mapping]').forEach(e=>columns[e.dataset.mapping]=Number(e.value));if(columns.date<0||columns.amount<0){$('#import-error').textContent='请对应日期列和金额列';return;}s.columns=columns;s.preview=mapImport(s.body,s.columns,data.categories,s.source);setImportDuplicates();renderImportRows();$('#import-error').textContent='';};
$('#select-all-import').onchange=e=>{s.preview.forEach(r=>r.selected=e.target.checked);renderImportRows();};$('#exclude-duplicates').onclick=()=>{s.preview.filter(r=>r.isDuplicate).forEach(r=>r.selected=false);renderImportRows();};$('#bulk-category').onchange=e=>{const c=data.categories.find(c=>c.id===e.target.value);if(!c)return;let n=0;for(const r of s.preview){if(r.selected&&r.kind!=='transfer'&&(r.kind==='income'?'income':'expense')===c.type){r.category=c.id;n++;}}renderImportRows();e.target.value='';toast(`已为 ${n} 笔匹配类型的账目设置分类`);};
$('#import-preview').oninput=e=>{const el=e.target,field=el.dataset.importField;if(!field)return;const r=s.preview[Number(el.closest('tr').dataset.importIndex)];r[field]=field==='selected'?el.checked:el.value;el.classList.remove('invalid');if(field==='selected'){el.closest('tr').classList.toggle('unselected',!r.selected);updateImportCount();}};
$('#import-preview').onchange=e=>{if(e.target.dataset.importField==='kind'){const r=s.preview[Number(e.target.closest('tr').dataset.importIndex)];r.kind=e.target.value;r.category='';renderImportRows();}};$('#confirm-import').onclick=saveImport;
}
function updateImportCount(){const rows=importState.preview,n=rows.filter(r=>r.selected).length;$('#import-selected').textContent=`已选 ${n} / ${rows.length} 笔 · 疑似重复 ${rows.filter(r=>r.isDuplicate).length} 笔`;$('#select-all-import').checked=n===rows.length&&n>0;$('#select-all-import').indeterminate=n>0&&n<rows.length;}
function renderImportRows(){$('#import-preview').innerHTML=importState.preview.map((r,i)=>`<tr data-import-index="${i}" class="${r.selected?'':'unselected'}"><td><input type="checkbox" data-import-field="selected" ${r.selected?'checked':''} aria-label="选择第${i+1}笔"></td><td><input data-import-field="date" type="date" value="${esc(r.date)}" aria-label="导入第${i+1}笔日期"></td><td><select data-import-field="kind" aria-label="导入第${i+1}笔收支类型">${kindOptions(r.kind)}</select></td><td><input data-import-field="amount" inputmode="decimal" value="${esc(r.amount)}" aria-label="导入第${i+1}笔金额">${r.isDuplicate?'<span class="duplicate-label">'+(r.isDuplicate==='exact'?'交易单号重复':'可能重复，请核对')+'</span>':''}</td><td><select data-import-field="category" aria-label="导入第${i+1}笔分类" ${r.kind==='transfer'?'disabled':''}>${catOptions(r.kind,r.category)}</select></td><td><input data-import-field="note" maxlength="500" value="${esc(r.note)}" aria-label="导入第${i+1}笔备注">${r.status?`<span class="muted">${esc(r.status)}</span>`:''}</td></tr>`).join('');updateImportCount();}
async function saveImport(){const selected=importState.preview.map((r,i)=>({...r,index:i})).filter(r=>r.selected),records=[];if(!selected.length){$('#import-error').textContent='请至少勾选一笔账目';return;}$$('#import-preview .invalid').forEach(e=>e.classList.remove('invalid'));for(const d of selected){try{records.push(checkRecord({id:d.id||uid(),date:d.date,kind:d.kind,cents:cents(d.amount),category:d.kind==='transfer'?'':d.category,note:d.note,externalId:d.externalId,source:d.source,createdAt:new Date().toISOString()},data.categories));}catch(e){$('#import-error').textContent=`第 ${d.index+1} 行：${e.message}。请修改或取消勾选这一行。`;const tr=$(`#import-preview tr[data-import-index="${d.index}"]`);tr.classList.add('has-error');const field=!validDate(d.date)?'date':!d.kind?'kind':!d.category&&d.kind!=='transfer'?'category':'amount';const input=tr.querySelector(`[data-import-field="${field}"]`);input.classList.add('invalid');input.focus();return;}}if(await commit(createRecords(records))){const latest=records.map(r=>r.date).sort().at(-1);changeMonth(latest.slice(0,7));closeModal();navigate('ledger');renderAll();toast(`已导入 ${records.length} 笔账目${demo?'（示例）':''}`);importState=null;}}
function enterDemo(){savedData=data;savedDrafts=drafts;demo=true;data={version:VERSION,categories:structuredClone(defaults),records:[]};const dayMax=new Date(Number(month.slice(0,4)),Number(month.slice(5)),0).getDate();const items=[['income',1,12500,'salary','本月工资'],['income',15,1200,'parttime','周末设计兼职'],['expense',2,2800,'house','房租'],['expense',3,26,'food','午饭'],['expense',3,18,'drink','拿铁'],['expense',4,12.8,'snack','水果和零食'],['expense',5,48,'grocery','纸巾、洗衣液'],['expense',6,35,'taxi','下雨打车回家'],['expense',7,168,'clothes','换季衬衫'],['expense',8,6,'bus','地铁'],['expense',9,89,'fun','周末电影'],['expense',10,32,'food','晚饭'],['expense',12,22,'drink','下午茶'],['expense',18,42,'food','和朋友吃面'],['expense',20,320,'digital','无线键盘'],['refund',22,168,'clothes','衬衫退货'],['expense',25,68,'health','常备药']];data.records=items.map(([kind,day,amount,category,note])=>({id:uid(),kind,date:month+'-'+String(Math.min(day,dayMax)).padStart(2,'0'),cents:cents(amount),category,note,createdAt:new Date().toISOString()}));drafts=[newDraft(),newDraft(),newDraft()];$('#demo-banner').hidden=false;$('#demo-btn').textContent='退出示例';resetFilters();renderAll();toast('已进入示例账本，操作不会影响你的账目');}
function exitDemo(){demo=false;data=savedData;drafts=savedDrafts;savedData=null;savedDrafts=null;$('#demo-banner').hidden=true;$('#demo-btn').textContent='看看示例';resetFilters();renderAll();toast('已返回你的账本');}
$('#demo-btn').onclick=()=>{if(saving||pulling){toast('正在同步，请稍候');return;}if(demo)exitDemo();else enterDemo();};$('#exit-demo').onclick=exitDemo;
$('.brand').onclick=e=>{e.preventDefault();navigate('ledger');};
renderAll();
const accountError=()=>Object.assign(Error('当前会话账号已变化，已清除旧账本'),{status:409,code:'ACCOUNT_CHANGED'});
function sameAccount(epoch){if(epoch!==accountEpoch)throw accountError();}
async function api(url,options={}){
 const epoch=accountEpoch,userId=session?.userId;
 try{
  const result=await webClient.request(url.replace('/api/v1',''),{...options,expectedUserId:userId});
  sameAccount(epoch);
  if(result.csrfToken)webClient.csrfToken=result.csrfToken;
  return result;
 }catch(error){
  if(epoch!==accountEpoch)throw accountError();
  if(error.code==='ACCOUNT_CHANGED')changeAccount();
  if(error.message==='Failed to fetch')throw Error('无法连接服务器，请稍后重试。',{cause:error});
  throw error;
 }
}
function showLogin(message=''){
 accountEpoch++;webClient.invalidate();session=null;DRAFT='';revision=0;ledgerWork=Promise.resolve();pulling=null;saving=false;
 testPending.clear();setTestAccountUI(false);adminButton.hidden=true;
 entityVersions.clear();demo=false;savedData=null;savedDrafts=null;importState=null;
 data={version:VERSION,records:[],categories:structuredClone(defaults)};drafts=[newDraft(),newDraft(),newDraft()];
 document.body.classList.add('auth-pending');$('#login-screen').hidden=false;$('#login-error').textContent=message;
 $('#login-password').value='';$('#demo-banner').hidden=true;$('#demo-btn').textContent='看看示例';
 $('#account-btn').textContent='账号';$('#toast').hidden=true;
 for(const id of ['expense-chart','income-chart','trend-chart'])$('#'+id)?.replaceChildren();
 if($('#modal').open)closeModal();
 $('#modal-content').replaceChildren();
 navigate('ledger');renderAll();
}
function queueLedger(work){
 const epoch=accountEpoch;
 const task=ledgerWork.then(()=>{sameAccount(epoch);return work(epoch);});
 ledgerWork=task.catch(()=>{});
 return task;
}
async function fetchSnapshot(){
 for(let attempt=0;attempt<3;attempt++){
  try{
   let page=await api('/api/v1/snapshot?limit=1500');
   const result={cursor:page.cursor,data:{...page.data,records:[...page.data.records]}};
   while(page.nextAfter!=null){
    page=await api('/api/v1/snapshot?limit=1500&cursor='+result.cursor+'&after='+encodeURIComponent(page.nextAfter));
    result.data.records.push(...page.data.records);
   }
   return result;
  }catch(error){if(error.code!=='SNAPSHOT_CHANGED'||attempt===2)throw error;}
 }
}
async function loadSnapshot(epoch,reset=false){
 const result=await fetchSnapshot();
 sameAccount(epoch);
 if(!reset&&result.cursor<revision)throw Error('服务端返回的快照早于当前游标');
 entityVersions.clear();
 for(const c of result.data.categories)entityVersions.set('category:'+c.id,c);
 for(const r of result.data.records)entityVersions.set('transaction:'+r.id,r);
 data=result.data;revision=result.cursor;
 renderAll();$('#sync-status').textContent='已载入最新账目';
}
async function reloadLedger(){
 try{await queueLedger(loadSnapshot);}catch(error){
  if(error.status===401)showLogin('登录已过期，请重新登录');
  else if(error.code!=='ACCOUNT_CHANGED')toast(error.message,true);
  throw error;
 }
}
function loadUserDrafts(){if(session.demo){drafts=[newDraft(),newDraft(),newDraft()];return;}DRAFT='suiji.server.drafts.'+session.userId;try{const value=JSON.parse(localStorage.getItem(DRAFT)||'null');drafts=Array.isArray(value)&&value.length<=1000?value.map(d=>({...newDraft(),...d})):[newDraft(),newDraft(),newDraft()];}catch{drafts=[newDraft(),newDraft(),newDraft()];}}
function setTestAccountUI(active){
 $('#test-account-notice').hidden=!active;
 for(const id of ['demo-btn','export-btn','import-btn','export-csv','storage-help'])$('#'+id).hidden=active;
 $('#draft-status').textContent=active?'草稿仅在当前页面暂存':'草稿自动保留';
}
async function enterAccount(info){const epoch=accountEpoch;session=info;loadUserDrafts();await reloadLedger();sameAccount(epoch);setTestAccountUI(info.demo===true);adminButton.hidden=info.role!=='admin';$('#account-btn').textContent=info.username;$('#login-password').value='';$('#login-screen').hidden=true;document.body.classList.remove('auth-pending');navigate('ledger');renderAll();void recoverPending();}
async function boot(){const epoch=accountEpoch;try{const info=await api('/api/v1/auth/me');sameAccount(epoch);await enterAccount(info);}catch(e){if(epoch===accountEpoch)showLogin(e.status===401?'':e.message);}}
$('#login-form').onsubmit=async event=>{
 event.preventDefault();
 const button=$('#login-submit');
 if(button.disabled)return;
 const label=button.textContent,epoch=accountEpoch;
 button.disabled=true;
 button.textContent='正在登录…';
 $('#login-error').textContent='';
 try{
  const username=$('#login-user').value.trim(),password=$('#login-password').value;
  const info=await cookieLock(()=>{sameAccount(epoch);return webClient.login(username,password,'网页');});
  sameAccount(epoch);announceAccountChange();await enterAccount(info);
 }catch(error){
  if(epoch===accountEpoch){
   if(error.code==='LOGIN_BUSY')$('#login-error').textContent=error.message;
   else showLogin(error.message);
  }
 }finally{button.textContent=label;button.disabled=false;}
};
$('#account-btn').onclick=()=>{modal('账号与登录',`<p>当前账号：<strong>${esc(session?.username)}</strong></p><p>登录凭证由服务器通过安全 Cookie 管理，退出或修改密码后失效。未保存草稿仅保留在当前设备。</p><button id="reload-ledger" class="backup-option">${icon('download')}<span><b>载入服务器最新账目</b><small>保留当前未保存草稿</small></span></button><button id="retry-pending" class="backup-option">${icon('check')}<span><b>确认上次保存结果</b><small>安全重试尚未确认的操作</small></span></button><button id="change-password" class="backup-option">${icon('shield')}<span><b>修改密码</b><small>修改后所有设备需要重新登录</small></span></button>`,`<button class="btn secondary" data-close>关闭</button><button id="logout-btn" class="btn primary">退出登录</button>`);$('#reload-ledger').onclick=async()=>{if(demo)exitDemo();try{await reloadLedger();closeModal();toast('已载入服务器最新账目');}catch{}};$('#logout-btn').onclick=async()=>{try{await api('/api/v1/auth/logout',{method:'POST',body:{}});announceAccountChange();if(demo){demo=false;savedData=null;savedDrafts=null;$('#demo-banner').hidden=true;$('#demo-btn').textContent='看看示例';}data={version:VERSION,records:[],categories:structuredClone(defaults)};drafts=[newDraft(),newDraft(),newDraft()];renderAll();showLogin('已安全退出登录');}catch(e){toast(e.message,true);}};$('#retry-pending').onclick=()=>recoverPending(true);$('#change-password').onclick=passwordForm;};
function passwordForm(){modal('修改密码','<form id="password-form"><div class="form-grid"><label class="form-field full">当前密码<input id="old-password" type="password" autocomplete="current-password" required maxlength="128"></label><label class="form-field full">新密码（12–128 字符）<input id="new-password" type="password" autocomplete="new-password" required minlength="12" maxlength="128"></label><label class="form-field full">再次输入新密码<input id="confirm-password" type="password" autocomplete="new-password" required maxlength="128"></label></div><p id="password-error" class="form-error" role="alert"></p><button type="submit" hidden>保存</button></form>','<button class="btn secondary" data-close>取消</button><button id="save-password" class="btn primary">修改并重新登录</button>');const save=async e=>{e?.preventDefault();const password=$('#new-password').value;if(password!==$('#confirm-password').value){$('#password-error').textContent='两次新密码不同';return;}$('#save-password').disabled=true;try{await api('/api/v1/auth/password',{method:'POST',body:{currentPassword:$('#old-password').value,newPassword:password}});announceAccountChange();showLogin('密码已修改，请重新登录');}catch(e){$('#password-error').textContent=e.message;if(e.status===401)showLogin(e.message);}finally{if($('#save-password'))$('#save-password').disabled=false;}};$('#password-form').onsubmit=save;$('#save-password').onclick=save;}

const webClient=new SuijiClient({mode:'cookie',baseUrl:new URL('.',import.meta.url).pathname});
const adminButton=document.createElement('button');
adminButton.className='text-btn';
adminButton.textContent='用户管理';
adminButton.hidden=true;
adminButton.onclick=()=>showUserManagement({api,modal,escape:esc});
$('#account-btn').before(adminButton);
$('#account-btn').addEventListener('click',event=>{
 if(!session?.demo)return;
 event.stopImmediatePropagation();
 modal('测试账号','<p>此账本仅在当前测试会话中有效，退出后会清空。</p><button id="test-retry-pending" class="text-btn">确认上次保存结果</button>','<button class="btn secondary" data-close>关闭</button><button id="test-logout-btn" class="btn primary">退出登录</button>');
 $('#test-retry-pending').onclick=()=>recoverPending(true);
 $('#test-logout-btn').onclick=async()=>{
  try{await api('/api/v1/auth/logout',{method:'POST',body:{}});announceAccountChange();showLogin('已退出测试账号，临时账本已清空。');}
  catch(error){if(error.status===401)showLogin('测试会话已结束。');else toast(error.message,true);}
 };
},true);
const originalRefresh=webClient.refresh.bind(webClient);
const cookieLock=work=>navigator.locks?navigator.locks.request('suiji-cookie-refresh',work):work();
webClient.refresh=expectedUserId=>{
 const generation=webClient.generation;
 return cookieLock(async()=>{
  webClient.checkGeneration(generation);
  try{
   const info=await webClient.request('/auth/me',{retry:false,expectedUserId});
   await webClient.acceptTokens(info,generation);
   return info;
  }catch(error){
   if(error.status!==401)throw error;
   webClient.checkGeneration(generation);
   return originalRefresh(expectedUserId);
  }
 });
};
const accountSignal='suiji.account.changed';
const accountChannel=globalThis.BroadcastChannel?new BroadcastChannel(accountSignal):null;
function announceAccountChange(){
 if(accountChannel){accountChannel.postMessage('changed');return;}
 try{localStorage.setItem(accountSignal,uid());}catch{}
}
function changeAccount(){showLogin('账号已变化，正在重新载入');void boot();}
if(accountChannel)accountChannel.onmessage=changeAccount;
else addEventListener('storage',event=>{if(event.key===accountSignal)changeAccount();});

function applyEvents(events){
 if(!events.length)return;
 const items={category:new Map(data.categories.map(o=>[o.id,o])),transaction:new Map(data.records.map(o=>[o.id,o]))};
 for(const {data:value,entity,id} of events){
  const key=entity+':'+id,old=entityVersions.get(key);
  if(old&&old.version>=value.version)continue;
  entityVersions.set(key,value);
  if(value.deleted)items[entity].delete(id);else items[entity].set(id,value);
 }
 data={...data,categories:[...items.category.values()],records:[...items.transaction.values()]};
}
let pulling=null;
function pullChanges(){
 if(pulling)return pulling;
 const work=queueLedger(async epoch=>{
  let until,more=true,changed=false;
  while(more){
   let result;
   try{result=await api('/api/v1/sync?cursor='+revision+'&limit=500'+(until===undefined?'':'&until='+until));}
   catch(error){if(!['SYNC_RESET_REQUIRED','INVALID_CURSOR'].includes(error.code))throw error;await loadSnapshot(epoch,true);return true;}
   sameAccount(epoch);
   if(result.nextCursor<revision)throw Error('服务端返回的游标早于当前游标');
   applyEvents(result.changes);changed||=result.changes.length>0;revision=result.nextCursor;until=result.until;more=result.hasMore;
  }
  return changed;
 }).finally(()=>{if(pulling===work)pulling=null;});
 pulling=work;
 return work;
}
function shape(entity,o){return entity==='category'?{name:o.name,type:o.type}:{date:o.date,kind:o.kind,cents:o.cents,category:o.kind==='transfer'?'':o.category,note:o.note||'',source:o.source||'',externalId:o.externalId||''};}
const testPending=new Map();
async function accessPending(owner,action,temporary){
 if(temporary){
  let record=testPending.get(owner);
  if(action?.create&&!record){record=action.create;testPending.set(owner,record);}
  if(action?.remove===record?.key)testPending.delete(owner);
  return record;
 }
 return new Promise((resolve,reject)=>{
  const request=indexedDB.open('suiji-pending-v1',1);
  request.onupgradeneeded=()=>request.result.createObjectStore('writes');
  request.onerror=()=>reject(request.error);
  request.onsuccess=()=>{
   const db=request.result,transaction=db.transaction('writes','readwrite'),store=transaction.objectStore('writes');
   let result;
   transaction.oncomplete=()=>{db.close();resolve(result);};
   transaction.onabort=()=>{db.close();reject(transaction.error);};
   const read=store.get(owner);
   read.onsuccess=()=>{
    const record=read.result;
    result=record;
    if(action?.create&&!record){result=action.create;store.add(result,owner);}
    if(action?.remove&&record?.key===action.remove)store.delete(owner);
   };
  };
 });
}
function pendingError(message='保存结果待确认，请在账号菜单重试。'){
 return Object.assign(Error(message),{code:'WRITE_PENDING'});
}
async function submitWrite(path,body){
 const epoch=accountEpoch,owner=session?.userId,temporary=session?.demo;
 if(!owner)throw accountError();
 const record={path,body,key:uid(),createdAt:Date.now()};
 let persisted;
 try{persisted=await accessPending(owner,{create:record},temporary);}catch(error){throw Error('无法在浏览器记录本次操作，请释放存储空间后重试。',{cause:error});}
 sameAccount(epoch);
 if(persisted.key!==record.key){
  if(persisted.path!==path||JSON.stringify(persisted.body)!==JSON.stringify(body))throw pendingError();
  return confirmWrite(owner,persisted,epoch,temporary);
 }
 return confirmWrite(owner,record,epoch,temporary);
}
async function confirmWrite(owner,record,epoch,temporary){
 if(Date.now()-record.createdAt>=7*86400000)throw pendingError('上次保存已超过安全重试期限，请先核对账本。');
 sameAccount(epoch);
 let result;
 try{result=await api('/api/v1'+record.path,{method:'POST',body:record.body,key:record.key});}
 catch(error){
  const terminal=error.status>=400&&error.status<500&&![401,408,429].includes(error.status)&&error.code!=='ACCOUNT_CHANGED';
  if(terminal)await accessPending(owner,{remove:record.key},temporary);
  if(terminal||error.status===401||error.code==='ACCOUNT_CHANGED')throw error;
  $('#sync-status').textContent='保存结果待确认';
  throw pendingError();
 }
 try{await accessPending(owner,{remove:record.key},temporary);}
 catch{throw pendingError('服务端已确认提交，浏览器未能清除待确认状态，请在账号菜单重试。');}
 sameAccount(epoch);
 if(record.path==='/backups/restore'){
  try{await reloadLedger();return {...result,loaded:true};}catch(error){if(error.code==='ACCOUNT_CHANGED')throw error;return {...result,loaded:false};}
 }
 await queueLedger(()=>applyEvents(result.events||[]));
 return result;
}
async function recoverPending(explicit=false){
 const epoch=accountEpoch,owner=session?.userId,temporary=session?.demo;
 if(!owner||saving||demo)return;
 let ownsSaving=false;
 try{
  const record=await accessPending(owner,undefined,temporary);
  sameAccount(epoch);
  if(!record){if(explicit)toast('没有待确认的保存');return;}
  if(saving)return;
  ownsSaving=saving=true;
  if(explicit&&Date.now()-record.createdAt>=7*86400000){
   if(confirm('上次保存已过安全重试期限。确认核对过账本后，清除这条待确认状态？'))await accessPending(owner,{remove:record.key},temporary);
   return;
  }
  const result=await confirmWrite(owner,record,epoch,temporary);
  sameAccount(epoch);
  const created=new Set(result.events?.filter(e=>e.entity==='transaction'&&!e.data.deleted).map(e=>e.id));
  if(drafts.some(d=>created.has(d.id))){drafts=drafts.filter(d=>!created.has(d.id));if(!drafts.length)drafts=[newDraft()];persistDraft();}
  renderAll();
  toast(result.loaded===false?'已确认备份恢复，最新账本暂未载入':'已确认上次保存结果',result.loaded===false);
 }catch(error){if(error.code!=='ACCOUNT_CHANGED')toast(error.message,true);}
 finally{if(ownsSaving&&epoch===accountEpoch)saving=false;}
}
async function restoreServerBackup(restored,baseCursor){
 if(demo){data=restored;return{loaded:true,counts:{records:restored.records.length}};}
 if(saving){toast('正在保存，请稍候');return null;}
 const epoch=accountEpoch;
 saving=true;
 try{return await submitWrite('/backups/restore',{baseCursor,data:restored});}
 catch(error){if(epoch===accountEpoch)toast(error.message,true);return null;}
 finally{if(epoch===accountEpoch)saving=false;}
}
setInterval(async()=>{
 if(!session||demo||saving||document.hidden||$('#modal').open)return;
 try{if(await pullChanges())renderSynced();}catch(e){if(e.status===401)showLogin('登录已过期，请重新登录');}
},30000);
boot();
