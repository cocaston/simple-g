import fs from 'node:fs';
import {ENTITY_ID_PATTERN, ENTITIES, OPERATION_RULES, MAX_OPERATIONS, MAX_BACKUP_BYTES, MAX_BACKUP_RECORDS,
 MAX_BACKUP_CATEGORIES, MAX_CATEGORY_NAME, MAX_TRANSACTION_CENTS, MAX_NOTE_LENGTH, MAX_SOURCE_LENGTH,
 MAX_EXTERNAL_ID_LENGTH, kinds} from '../dist/core.mjs';
const ref=n=>({$ref:'#/components/schemas/'+n}),idParameter={name:'id',in:'path',required:true,schema:{type:'string',pattern:ENTITY_ID_PATTERN}},keyParameter={name:'Idempotency-Key',in:'header',required:true,schema:{type:'string',minLength:8,maxLength:100},description:'同一逻辑请求重试时保留相同 Key 和内容；至少保留 7 天。'};
const scalar={id:{type:'string',pattern:ENTITY_ID_PATTERN},version:{type:'integer',minimum:1},date:{type:'string',format:'date'},kind:{type:'string',enum:Object.keys(kinds)},cents:{type:'integer',minimum:1,maximum:MAX_TRANSACTION_CENTS},category:{type:'string'},note:{type:'string',maxLength:MAX_NOTE_LENGTH},source:{type:'string',maxLength:MAX_SOURCE_LENGTH},externalId:{type:'string',maxLength:MAX_EXTERNAL_ID_LENGTH}};
const response=schema=>({description:'成功',content:{'application/json':{schema}}});const request=schema=>({required:true,content:{'application/json':{schema}}});
const accountParameter={name:'X-Suiji-User',in:'header',schema:{type:'string'},description:'本地缓存所属账号 ID，若与实际会话不一致返回 409 ACCOUNT_CHANGED。认证响应也返回此账号标识。'};
const paths={};function add(path,method,summary,{body,result={type:'object'},parameters=[],publicRoute=false,status='200',description=''}={}){paths[path]??={};paths[path][method]={summary,description,security:publicRoute?[]:[{bearerAuth:[]},{cookieAuth:[]}],parameters:publicRoute?parameters:[...parameters,accountParameter],...body?{requestBody:request(body)}:{},responses:{[status]:response(result),400:{$ref:'#/components/responses/Error'},401:{$ref:'#/components/responses/Error'},403:{$ref:'#/components/responses/Error'},404:{$ref:'#/components/responses/Error'},409:{$ref:'#/components/responses/Error'},...body?{413:{$ref:'#/components/responses/Error'},415:{$ref:'#/components/responses/Error'}}:{},429:{$ref:'#/components/responses/Error'}}};}
add('/health','get','服务健康状态',{publicRoute:true,description:'检查数据库读取。无法读取时返回 503 DATABASE_UNAVAILABLE。'});paths['/health'].get.responses[503]={$ref:'#/components/responses/Error'};
add('/auth/login','post','账号密码登录',{publicRoute:true,body:{type:'object',required:['username','password'],properties:{username:{type:'string'},password:{type:'string',format:'password'},mode:{type:'string',enum:['cookie','token'],default:'cookie'},device:{type:'string',maxLength:100}}},result:ref('Auth'),description:'网页使用 cookie，小程序和手机使用 mode=token。Cookie Token 不返回到响应体。'});
const loginRetry=(description)=>({description,headers:{'Retry-After':{description:'再次尝试前建议等待的秒数',schema:{type:'integer',minimum:1}}},content:{'application/json':{schema:ref('Error')}}});
paths['/auth/login'].post.responses[429]=loginRetry('密码失败次数超过限额。');
paths['/auth/login'].post.responses[503]=loginRetry('密码校验队列已满或排队超时。');
add('/auth/refresh','post','旋转刷新凭证',{publicRoute:true,body:{type:'object',properties:{mode:{type:'string',enum:['cookie','token']},refreshToken:{type:'string'}}},result:ref('Auth'),parameters:[accountParameter],description:'token 模式发送 refreshToken；cookie 模式发送 X-Suiji-Refresh: 1，并通过 Origin 校验。旧刷新凭证复用会撤销该设备会话。'});
add('/auth/me','get','当前账号及会话',{result:ref('Auth')});add('/auth/logout','post','退出当前或全部设备',{body:{type:'object',properties:{allSessions:{type:'boolean',default:false}}}});add('/auth/password','post','修改密码并撤销全部会话',{body:{type:'object',required:['currentPassword','newPassword'],properties:{currentPassword:{type:'string',format:'password'},newPassword:{type:'string',minLength:12,maxLength:128,format:'password'}}}});add('/auth/sessions','get','列出登录设备');add('/auth/sessions/{id}','delete','撤销指定设备会话',{parameters:[idParameter]});
paths['/auth/password'].post.responses[503]=loginRetry('密码校验队列已满或排队超时。');
add('/auth/profile','post','修改当前账号的资料用户名',{body:{type:'object',required:['displayName'],properties:{displayName:{type:'string',minLength:1,maxLength:40}}},result:ref('Auth'),parameters:[accountParameter],description:'资料用户名可重复。账号继续由 userId 唯一标识，登录名不变。'});
const todoRevision={type:'integer',minimum:0};
const todoFields={id:{type:'string'},title:{type:'string',minLength:1,maxLength:100},parentId:{type:'string'},notes:{type:'string',maxLength:2000},
 date:{type:'string'},time:{type:'string'},completed:{type:'boolean'},completedAt:{type:'string'},tags:{type:'array',items:{type:'string'}}};
const todoDetails={group:{type:'string',maxLength:40},priority:{type:'string',enum:['','HIGH','MEDIUM','LOW']},completedBy:{type:'string'}};
const todoBook={type:'object',required:['revision','items','tags'],properties:{revision:todoRevision,
 items:{type:'array',items:{type:'object',required:Object.keys(todoFields),properties:{...todoFields,...todoDetails}}},
 tags:{type:'array',items:{type:'string'}},groups:{type:'array',items:{type:'string',maxLength:40}},
 groupIcons:{type:'object',additionalProperties:{type:'string',enum:['CALENDAR','BRIEFCASE','HOME','BOOK','BAG','PLANE','HEALTH','MUSIC','SPORT','NOTE']}},
 format:{type:'integer',const:2}}};
const todoCheckpoint={type:'object',required:['revision'],properties:{revision:todoRevision,format:{type:'integer',const:2}}};
add('/todos','get','读取当前账号的待办、标签和分组',{parameters:[{name:'since',in:'query',schema:todoRevision},
 {name:'format',in:'query',schema:{type:'integer',const:2}}],
 result:{anyOf:[todoBook,todoCheckpoint]},description:'返回待办快照。since 与当前版本一致时省略快照。请求 format=2 时回传 format=2。'});
add('/todos','post','按版本保存待办快照',{body:todoBook,result:todoCheckpoint,
 description:'revision 须与最新版本一致，否则返回 409 TODO_REVISION_CHANGED。新增层级含主任务最多三级。提交 groups（可以为空）时应用分组、优先级和批量完成来源。'});
add('/speech/transcribe','post','转写一段语音录音',{
 result:{type:'object',required:['text'],properties:{text:{type:'string',maxLength:500}}},
 description:'须登录。随记服务器将录音送到 DeepSeek 并返回文字，录音不落盘。服务端配置密钥后可用。',
});
const transcribe=paths['/speech/transcribe'].post;
transcribe.requestBody={required:true,content:{'audio/wav':{schema:{
 type:'string',format:'binary',description:'16 kHz、单声道、16 位 PCM WAV，最多 60 秒（1,920,044 字节含文件头）。',
}}}};
for(const status of [413,415,502,503])transcribe.responses[status]={$ref:'#/components/responses/Error'};
const managedUser={type:'object',properties:{user:ref('ManagedUser')}};
add('/admin/users','get','管理员查看账号列表',{
 parameters:[{name:'after',in:'query',schema:{type:'string'}},{name:'limit',in:'query',schema:{type:'integer',minimum:1,maximum:100}},
  {name:'accountNumber',in:'query',schema:{type:'string',pattern:'^[1-9][0-9]{7,17}$'},description:'按资料用户 ID 精确查询，返回至多一个账号。'}],
 description:'服务端校验管理员角色。列表仅包含账号状态，不含密码哈希或账目。',
 result:{type:'object',properties:{items:{type:'array',items:ref('ManagedUser')},nextAfter:{type:['string','null']}}},
});
add('/admin/users','post','管理员创建普通账号',{
 body:{type:'object',required:['username','password'],properties:{username:{type:'string',minLength:3,maxLength:40},password:{type:'string',format:'password',minLength:12,maxLength:128}}},
 result:managedUser,status:'201',description:'管理员角色仅可通过服务器终端创建。网页 Cookie 请求须带 X-CSRF-Token。',
});
add('/admin/users/{id}','patch','管理员停用或恢复普通账号',{
 parameters:[idParameter],body:{type:'object',required:['disabled'],properties:{disabled:{type:'boolean'}}},result:managedUser,
 description:'停用后撤销现有登录会话。不能停用管理员。网页 Cookie 请求须带 X-CSRF-Token。',
});
const updateVersion={type:'integer',minimum:1,maximum:2_100_000_000};
const updatePathVersion={name:'versionCode',in:'path',required:true,schema:updateVersion};
const updateAudience={type:'object',required:['enabled','audience','accountNumbers'],properties:{
 enabled:{type:'boolean'},audience:{type:'string',enum:['selected','all']},
 accountNumbers:{type:'array',maxItems:500,items:{type:'string',pattern:'^[1-9][0-9]{7,17}$'}},
}};
const releaseResult={type:'object',required:['release'],properties:{release:ref('AndroidRelease')}};
add('/app-updates/android','get','检查当前账号的 Android 更新',{
 parameters:[{name:'packageName',in:'query',required:true,schema:{type:'string'}},
  {name:'versionCode',in:'query',required:true,schema:updateVersion},
  {name:'sdk',in:'query',required:true,schema:{type:'integer',minimum:26,maximum:1000}}],
 result:{type:'object',required:['update'],properties:{update:{oneOf:[ref('AndroidReleaseEnvelope'),{type:'null'}]}}},
 description:'从当前登录账号有权取得的版本中选择最新兼容版本。',
});
add('/app-updates/android/{versionCode}/apk','get','下载当前账号有权限获取的 Android 安装包',{
 parameters:[updatePathVersion],description:'每次下载重新核对发布范围，暂停或未分配时返回 404。',
});
paths['/app-updates/android/{versionCode}/apk'].get.responses[200]={description:'APK',
 content:{'application/vnd.android.package-archive':{schema:{type:'string',format:'binary'}}}};
add('/admin/android-releases','get','管理员查看 Android 发布记录',{
 parameters:[{name:'before',in:'query',schema:updateVersion}],
 result:{type:'object',properties:{items:{type:'array',items:ref('AndroidRelease')},nextBefore:{type:['integer','null']}}},
});
add('/admin/android-releases','post','管理员登记已部署的签名安装包',{
 body:{type:'object',required:['versionCode'],properties:{versionCode:updateVersion}},result:releaseResult,status:'201',
 description:'验清单签名及 APK 摘要后登记为暂停分发。',
});
add('/admin/android-releases/upload','post','管理员上传并登记签名安装包',{
 result:releaseResult,status:'201',
 description:'先验证更新清单签名，再以流式方式校验 APK 大小和 SHA-256。新版本登记后默认暂停分发。网页 Cookie 请求须带 X-CSRF-Token。',
});
const releaseUpload=paths['/admin/android-releases/upload'].post;
releaseUpload.requestBody={required:true,content:{'application/octet-stream':{schema:{
 type:'string',format:'binary',description:'单行 UTF-8 签名清单 JSON（最大 32 KiB），随后是一个 LF 字节和 APK 原始字节（最大 512 MiB）。',
}}}};
for(const status of [413,415])releaseUpload.responses[status]={$ref:'#/components/responses/Error'};
add('/admin/android-releases/recipient','post','管理员按用户 ID 查找更新接收人',{
 body:{type:'object',required:['accountNumber'],properties:{accountNumber:{type:'string',pattern:'^[1-9][0-9]{7,17}$'}}},
 result:{type:'object',properties:{recipient:{oneOf:[{type:'object',properties:{
  accountNumber:{type:'string'},displayName:{type:['string','null']},
 }},{type:'null'}]}}},
 description:'用户 ID 放在请求正文。只返回用于选人的用户 ID 和已设置的资料名。',
});
add('/admin/android-releases/{versionCode}','patch','管理员配置 Android 版本的发布范围和状态',{
 parameters:[updatePathVersion],body:updateAudience,result:releaseResult,
});
for(const operations of Object.entries(paths).filter(([route])=>route.startsWith('/admin/android-releases')).map(([,operations])=>operations)){
 for(const operation of Object.values(operations))operation.responses[503]={$ref:'#/components/responses/Error'};
}
for(const [route,name] of [['transactions','Transaction'],['categories','Category']]){const input=ref(name+'Input');add('/'+route,'get',route==='transactions'?'筛选与分页查询账目':'列出当前分类',{parameters:route==='transactions'?['start','end','kind','category','q','page','limit'].map(n=>({name:n,in:'query',schema:n==='page'||n==='limit'?{type:'integer',minimum:1,...n==='limit'?{maximum:200}:{}}:{type:'string'}})):[]});add('/'+route,'post','创建'+name,{body:input,parameters:[keyParameter],status:'201',description:'建议客户端提供稳定 id，避免网络超时后重复创建。'});add('/'+route+'/{id}','get','读取单条'+name,{parameters:[idParameter]});add('/'+route+'/{id}','patch','修改'+name,{body:{allOf:[input,{type:'object',required:['version'],properties:{version:scalar.version}}]},parameters:[idParameter,keyParameter],description:'PATCH 只需发送待修改字段和 version。version 冲突返回 409 及 current。'});add('/'+route+'/{id}','delete','软删除'+name,{body:{type:'object',required:['version'],properties:{version:scalar.version,...route==='categories'?{replacementId:{type:'string',description:'分类被账目使用时必须指定同类型迁移分类'}}:{}}},parameters:[idParameter,keyParameter]});add('/'+route+'/{id}/restore','post','恢复已删除'+name,{body:{type:'object',required:['version'],properties:{version:scalar.version}},parameters:[idParameter,keyParameter]});}
add('/batch','post','原子批量修改',{body:{type:'object',required:['operations'],properties:{operations:{type:'array',minItems:1,maxItems:MAX_OPERATIONS,items:ref('Operation')}}},parameters:[keyParameter],description:'全部成功才提交；失败时全部回滚。操作按数组顺序执行。返回所有 changes events 与当前 cursor。'});
add('/snapshot','get','获取当前完整账本和同步起点',{description:'首次登录或本地缓存丢失时使用。返回 data.categories、data.records（含 version）和 cursor；后续使用增量同步。较大账本可使用分页快照。第一页指定 limit，后续带 cursor 和上一页 nextAfter。并发写入时返回 409 SNAPSHOT_CHANGED，应从第一页重新读取。',parameters:[{name:'limit',in:'query',schema:{type:'integer',minimum:1,maximum:2000}},{name:'cursor',in:'query',schema:{type:'integer',minimum:0}},{name:'after',in:'query',schema:{type:'string'}}]});
add('/sync','get','按游标拉取增量变化',{parameters:['cursor','until','limit'].map(n=>({name:n,in:'query',schema:{type:'integer',minimum:n==='limit'?1:0,...n==='limit'?{maximum:500}:{}}})),description:'首次请求固定 until；后续页携带相同 until。按 changes 顺序写入缓存，deleted=true 删除缓存记录。持久化本页后推进 nextCursor。游标早于服务端留存下界时返回 409 SYNC_RESET_REQUIRED，请重新读取快照。'});
add('/statistics','get','各端共用收支统计',{parameters:['start','end','kind','category','q','period','level'].map(n=>({name:n,in:'query',schema:{type:'string',...n==='period'?{enum:['day','month']}:n==='level'?{enum:['parent','detail']}:{}}})),description:'金额单位分，安全整数范围内为 JSON 整数，超出范围为精确的十进制字符串。返回 totals、expenseGroups、incomeGroups、trend、cursor；支出扣除退款，转账不计入收支。无记录日期不产生 trend 项。'});
add('/backups/export','get','导出当前账号 JSON 备份');add('/backups/restore','post','原子恢复备份',{body:{type:'object',required:['baseCursor','data'],properties:{baseCursor:{type:'integer'},data:ref('Backup')}},parameters:[keyParameter],description:`替换当前账号账本，必须提供最新快照 cursor。请求上限为 ${MAX_BACKUP_BYTES/(1024*1024)} MiB。恢复产生同步事件。`});
// PATCH 使用可选字段结构，POST 所需字段在各 POST 操作内指定。
const transactionInput={type:'object',properties:scalar},categoryInput={type:'object',properties:{id:scalar.id,name:{type:'string',minLength:1,maxLength:MAX_CATEGORY_NAME},type:{type:'string',enum:['expense','income']}}};const createInput={
 transaction:{allOf:[ref('TransactionInput'),{required:['date','kind','cents'],if:{properties:{kind:{not:{const:'transfer'}}}},then:{required:['category']}}]},
 category:{allOf:[ref('CategoryInput'),{required:['name','type']}]},
};
paths['/transactions'].post.requestBody.content['application/json'].schema={allOf:[createInput.transaction,{
 properties:{categorySnapshot:{oneOf:[{type:'object',required:['name','type'],properties:{
  name:categoryInput.properties.name,type:categoryInput.properties.type,
 }},{type:'null'}],description:'离线新增可提供原分类的名称和收支类型。null 使用服务端仍保留的删除前分类信息。'}},
}]};
paths['/transactions'].post.description+=' 提供 categorySnapshot 时，缺失分类按同名称和类型复用或创建，并与账目在同一事务中保存。';
paths['/categories'].post.requestBody.content['application/json'].schema=createInput.category;
for(const [route,name] of [['transactions','Transaction'],['categories','Category']]){
 const restore=paths['/'+route+'/{id}/restore'].post;
 restore.requestBody.content['application/json'].schema={allOf:[ref(name+'Input'),{required:['version']}]};
 restore.responses[410]={$ref:'#/components/responses/Error'};
}
paths['/snapshot'].get.responses[413]={$ref:'#/components/responses/Error'};
paths['/backups/export'].get.responses[413]={$ref:'#/components/responses/Error'};


const schemas={TransactionInput:transactionInput,CategoryInput:categoryInput};
const metadata={version:scalar.version,updatedAt:{type:'string',format:'date-time'},deleted:{type:'boolean'}};
schemas.Transaction={allOf:[ref('TransactionInput'),{type:'object',required:['id','date','kind','cents','version','updatedAt','deleted'],properties:{...metadata,createdAt:{type:'string',format:'date-time'}}}]};
schemas.Category={allOf:[ref('CategoryInput'),{type:'object',required:['id','name','type','version','updatedAt','deleted'],properties:metadata}]};
schemas.Operation={oneOf:Object.entries(OPERATION_RULES).map(([action,rule])=>({
 type:'object',
 required:['entity','action',...(rule.version?['id','version']:[]),...(rule.data?['data']:[])],
 properties:{entity:{enum:ENTITIES},action:{const:action},id:scalar.id,version:scalar.version,data:{type:'object'},replacementId:scalar.id},
 ...(rule.data?{allOf:ENTITIES.map(entity=>({
  if:{required:['entity'],properties:{entity:{const:entity}}},
  then:{properties:{data:action==='create'?createInput[entity]:ref(entity==='category'?'CategoryInput':'TransactionInput')}},
 }))}:{}),
}))};
schemas.Backup={type:'object',required:['version','records','categories'],properties:{
 version:{const:1},
 records:{type:'array',maxItems:MAX_BACKUP_RECORDS,items:{allOf:[createInput.transaction,{required:['id','note'],properties:{createdAt:{type:'string',maxLength:64}}}]}},
 categories:{type:'array',maxItems:MAX_BACKUP_CATEGORIES,items:{allOf:[createInput.category,{required:['id']}]}},
 exportedAt:{type:'string',format:'date-time'},
}};
schemas.Auth={type:'object',properties:{userId:{type:'string',description:'账本和会话使用的内部用户 ID'},accountNumber:{type:'string',pattern:'^[1-9][0-9]{7,}$',description:'正式账号的唯一资料编号'},username:{type:'string',description:'登录名'},displayName:{type:'string',description:'可重复的资料用户名'},role:{enum:['admin','user']},sessionId:{type:'string'},mode:{enum:['cookie','token']},csrfToken:{type:'string'},accessToken:{type:'string'},refreshToken:{type:'string'},expiresAt:{type:'integer',description:'毫秒 Unix 时间戳'},refreshExpiresAt:{type:'integer'}}};
schemas.ManagedUser={type:'object',required:['id','username','accountNumber','role','disabled','createdAt'],properties:{id:{type:'string'},username:{type:'string'},accountNumber:{type:'string'},role:{enum:['admin','user']},disabled:{type:'boolean'},createdAt:{type:'integer'}}};
schemas.AndroidReleaseEnvelope={type:'object',required:['manifest','signature'],properties:{
 manifest:{type:'string',contentEncoding:'base64',description:'签名覆盖的原始 UTF-8 JSON'},
 signature:{type:'string',contentEncoding:'base64',description:'RSA SHA-256 签名'},
}};
schemas.AndroidRelease={allOf:[updateAudience,{type:'object',required:['packageName','versionCode','versionName','minSdk','size','sha256','notes'],properties:{
 packageName:{type:'string'},versionCode:updateVersion,versionName:{type:'string'},minSdk:{type:'integer'},
 size:{type:'integer'},sha256:{type:'string',pattern:'^[a-f0-9]{64}$'},notes:{type:'string'},
}}]};
schemas.Error={type:'object',required:['error','requestId'],properties:{error:{type:'object',required:['code','message'],properties:{code:{type:'string'},message:{type:'string'},details:{type:'object'}}},requestId:{type:'string'}}};
const securitySchemes={bearerAuth:{type:'http',scheme:'bearer',bearerFormat:'opaque token'},cookieAuth:{type:'apiKey',in:'cookie',name:'__Host-suiji_access'}};
const schema={openapi:'3.1.0',info:{title:'随记统一 API',version:'1.0.0',description:'网页端、小程序与手机 App 共用同一业务 API。CNY 整数分；自然日期 YYYY-MM-DD。认证区分 Cookie 与 Bearer 传输方式，业务接口相同。'},servers:[{url:'./api/v1'}],paths,components:{securitySchemes,parameters:{IdempotencyKey:keyParameter},responses:{Error:response(ref('Error'))},schemas}};

schemas.Event={type:'object',required:['entity','id','data','cursor'],properties:{entity:{enum:['category','transaction']},id:scalar.id,cursor:{type:'integer'},data:{oneOf:[ref('Category'),ref('Transaction')]}}};
schemas.ExactCents={oneOf:[{type:'integer',minimum:Number.MIN_SAFE_INTEGER,maximum:Number.MAX_SAFE_INTEGER},{type:'string',pattern:'^-?[0-9]+$'}]};
schemas.Totals={type:'object',properties:{...Object.fromEntries(['income','expense','refund','net'].map(k=>[k,ref('ExactCents')])),count:{type:'integer'}}};
schemas.Snapshot={type:'object',required:['cursor','data'],properties:{cursor:{type:'integer'},nextAfter:{type:['string','null']},data:{type:'object',properties:{version:{const:1},categories:{type:'array',items:ref('Category')},records:{type:'array',items:ref('Transaction')}}}}};
schemas.Sync={type:'object',properties:{changes:{type:'array',items:ref('Event')},nextCursor:{type:'integer'},until:{type:'integer'},hasMore:{type:'boolean'}}};
schemas.Group={type:'object',properties:{name:{type:'string'},amount:ref('ExactCents'),count:{type:'integer'},ids:{type:'array',items:{type:'string'}}}};
schemas.Statistics={type:'object',properties:{currency:{const:'CNY'},unit:{const:'cent'},totals:ref('Totals'),expenseGroups:{type:'array',items:ref('Group')},incomeGroups:{type:'array',items:ref('Group')},trend:{type:'array',items:{allOf:[ref('Totals'),{type:'object',properties:{date:{type:'string'}}}]}},cursor:{type:'integer'}}};
const setResponse=(p,m,schema,status='200')=>paths[p][m].responses[status]=response(schema);
setResponse('/backups/export','get',ref('Backup'));
setResponse('/snapshot','get',ref('Snapshot'));setResponse('/sync','get',ref('Sync'));setResponse('/statistics','get',ref('Statistics'));
setResponse('/batch','post',{type:'object',properties:{events:{type:'array',items:ref('Event')},cursor:{type:'integer'}}});
setResponse('/transactions','get',{type:'object',properties:{items:{type:'array',items:ref('Transaction')},total:{type:'integer'},page:{type:'integer'},limit:{type:'integer'},hasMore:{type:'boolean'}}});
setResponse('/categories','get',{type:'object',properties:{items:{type:'array',items:ref('Category')}}});
for(const [route,name] of [['transactions','Transaction'],['categories','Category']]){const result={type:'object',properties:{data:ref(name),cursor:{type:'integer'}}};setResponse('/'+route,'post',result,'201');setResponse('/'+route+'/{id}','get',{type:'object',required:['data'],properties:{data:ref(name)}});for(const method of ['patch','delete'])setResponse('/'+route+'/{id}',method,result);setResponse('/'+route+'/{id}/restore','post',result);}
fs.writeFileSync('dist/openapi.json',JSON.stringify(schema,null,2));fs.mkdirSync('clients/miniprogram',{recursive:true});fs.copyFileSync('dist/api-client.mjs','clients/miniprogram/sdk.js');
