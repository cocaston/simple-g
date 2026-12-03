export class ApiError extends Error {
 constructor(status,error,requestId){super(error?.message||'请求失败');this.status=status;this.code=error?.code;this.details=error?.details;this.requestId=requestId;}
}

const accountChanged=()=>new ApiError(409,{code:'ACCOUNT_CHANGED',message:'当前会话账号已变化，请重新载入账本'});
const binaryBody=body=>typeof Blob!=='undefined'&&body instanceof Blob;
const tokenRefreshes=new Map();
function shareRefresh(key,work,accept){
 if(!key)return Promise.resolve().then(work).then(accept);
 if(!tokenRefreshes.has(key))tokenRefreshes.set(key,{network:Promise.resolve().then(work),waiters:0});
 const entry=tokenRefreshes.get(key);
 entry.waiters++;
 return entry.network.then(accept).finally(()=>{
  if(--entry.waiters===0)tokenRefreshes.delete(key);
 });
}

// 传入 transport 即可适配 fetch、wx.request 或手机原生网络库。
export class SuijiClient {
 constructor({baseUrl='',transport,mode='token',getTokens=()=>null,setTokens=()=>{},makeId=()=>crypto.randomUUID()}={}){
  this.baseUrl=baseUrl.replace(/\/$/,'');this.mode=mode;this.getTokens=getTokens;this.setTokens=setTokens;this.makeId=makeId;
  this.generation=0;this.refreshing=null;this.tokenWrites=Promise.resolve();this.csrfToken='';
  this.transport=transport||(async({url,method,headers,body})=>{
   const binary=binaryBody(body);
   const r=await fetch(url,{method,headers,credentials:'include',body:body===undefined||binary?body:JSON.stringify(body)});
   let data;
   try{data=await r.json();}
   catch(error){
    if(!binary||r.ok)throw error;
    data={error:{message:r.status===413?'上传超过服务器大小限制':r.status===408||r.status===504?'上传超时，请重试':'上传失败，请重试'}};
   }
   return{status:r.status,data,userId:r.headers.get('X-Suiji-User')};
  });
 }
 checkGeneration(generation){if(generation!==this.generation)throw accountChanged();}
 invalidate(){this.generation++;this.refreshing=null;this.csrfToken='';}
 async updateTokens(tokens,generation,csrfToken=''){
  const next=this.tokenWrites.then(async()=>{
   this.checkGeneration(generation);
   if(this.mode==='token')await this.setTokens(tokens);
   this.checkGeneration(generation);
   this.csrfToken=csrfToken;
  });
  this.tokenWrites=next.catch(()=>{});
  await next;
 }
 async request(path,{method='GET',body,key,retry=true,expectedUserId}={}){
  const generation=this.generation,tokens=this.mode==='token'?await this.getTokens():null;
  this.checkGeneration(generation);
  if(expectedUserId&&this.mode==='token'&&tokens?.userId!==expectedUserId)throw accountChanged();
  const userId=expectedUserId||tokens?.userId;
  const headers={};
  if(body!==undefined)headers['Content-Type']=binaryBody(body)?'application/octet-stream':'application/json';
  if(key)headers['Idempotency-Key']=key;
  if(this.mode==='token'&&tokens?.accessToken)headers.Authorization='Bearer '+tokens.accessToken;
  if(this.mode==='cookie'&&method!=='GET'&&this.csrfToken)headers['X-CSRF-Token']=this.csrfToken;
  if(userId&&path!=='/auth/login')headers['X-Suiji-User']=userId;
  const r=await this.transport({url:this.baseUrl+'/api/v1'+path,method,headers,body});
  this.checkGeneration(generation);
  if(r.status===401&&retry&&!['/auth/login','/auth/refresh'].includes(path)){
   const current=this.mode==='token'?await this.getTokens():null;
   this.checkGeneration(generation);
   if(current?.userId!==tokens?.userId||current?.sessionId!==tokens?.sessionId)throw accountChanged();
   if(!current||current.accessToken===tokens?.accessToken)await this.refresh(userId);
   this.checkGeneration(generation);
   return this.request(path,{method,body,key,retry:false,expectedUserId:userId});
  }
  if(r.status<200||r.status>=300)throw new ApiError(r.status,r.data?.error,r.data?.requestId);
  if(userId&&path!=='/auth/login'&&(r.userId!=null&&r.userId!==userId||this.mode==='cookie'&&r.userId!==userId))throw accountChanged();
  if(this.mode==='token'&&path!=='/auth/login'){
   const current=await this.getTokens();
   this.checkGeneration(generation);
   if(current?.userId!==tokens?.userId||current?.sessionId!==tokens?.sessionId)throw accountChanged();
  }
  return r.data;
 }
 async login(username,password,device='客户端'){
  this.invalidate();
  const generation=this.generation;
  const result=await this.request('/auth/login',{method:'POST',body:{username,password,mode:this.mode,device},retry:false});
  await this.acceptTokens(result,generation);
  return result;
 }
 acceptTokens(value,generation=this.generation){
  if(value.demo===true)throw new ApiError(403,{code:'ACCOUNT_UNSUPPORTED',message:'请使用正式账号登录'});
  return this.updateTokens({accessToken:value.accessToken,refreshToken:value.refreshToken,userId:value.userId,sessionId:value.sessionId},generation,value.csrfToken||'');
 }
 async refresh(expectedUserId){
  if(this.refreshing)return this.refreshing;
  const generation=this.generation;
  const work=(async()=>{
   const tokens=this.mode==='token'?await this.getTokens():null;
   this.checkGeneration(generation);
   if(expectedUserId&&this.mode==='token'&&tokens?.userId!==expectedUserId)throw accountChanged();
   const userId=expectedUserId||tokens?.userId;
   const headers={'Content-Type':'application/json','X-Suiji-Refresh':'1'};
   if(userId)headers['X-Suiji-User']=userId;
   const body={mode:this.mode,...this.mode==='token'?{refreshToken:tokens?.refreshToken}:{}};
   const key=tokens?.refreshToken?this.baseUrl+' '+tokens.refreshToken:null;
   const send=()=>this.transport({url:this.baseUrl+'/api/v1/auth/refresh',method:'POST',headers,body});
   return shareRefresh(key,send,async r=>{
    this.checkGeneration(generation);
    if(this.mode==='token'){
     const current=await this.getTokens();
     this.checkGeneration(generation);
     if(current?.userId!==tokens?.userId||current?.sessionId&&tokens?.sessionId&&current.sessionId!==tokens.sessionId)throw accountChanged();
     if(current?.refreshToken!==tokens?.refreshToken&&current?.refreshToken!==r.data?.refreshToken)throw accountChanged();
    }
    if(r.status!==200){
     if([401,403].includes(r.status))await this.updateTokens(null,generation);
     throw new ApiError(r.status,r.data?.error,r.data?.requestId);
    }
    if(userId&&r.data?.userId!==userId)throw accountChanged();
    await this.acceptTokens(r.data,generation);
    return r.data;
   });
  })();
  this.refreshing=work;
  try{return await work;}finally{if(this.refreshing===work)this.refreshing=null;}
 }
 async logout(allSessions=false){
  const generation=this.generation;
  await this.request('/auth/logout',{method:'POST',body:{allSessions}});
  this.checkGeneration(generation);
  this.invalidate();
  await this.updateTokens(null,this.generation);
 }
 snapshot({limit,after,cursor}={}){
  const query=[];
  for(const [name,value] of Object.entries({limit,after,cursor}))if(value!=null)query.push(name+'='+encodeURIComponent(value));
  return this.request('/snapshot'+(query.length?'?'+query.join('&'):''));
 }
 batch(operations,key=this.makeId(),expectedUserId){return this.request('/batch',{method:'POST',body:{operations},key,expectedUserId});}
 async pull(cursor=0,onChanges=()=>{}){
  let until,hasMore=true;
  const generation=this.generation,userId=this.mode==='token'?(await this.getTokens())?.userId:undefined;
  this.checkGeneration(generation);
  while(hasMore){
   this.checkGeneration(generation);
   const params='cursor='+encodeURIComponent(cursor)+'&limit=200'+(until===undefined?'':'&until='+encodeURIComponent(until));
   const result=await this.request('/sync?'+params,{expectedUserId:userId});
   this.checkGeneration(generation);
   await onChanges(result.changes,result.nextCursor);
   this.checkGeneration(generation);
   cursor=result.nextCursor;until=result.until;hasMore=result.hasMore;
  }
  return cursor;
 }
}

export class PersistentOutbox{
 constructor({client,ownerId,load,save,getUserId}){this.client=client;this.ownerId=ownerId;this.load=load;this.save=save;this.getUserId=getUserId;this.running=null;this.storageLock=Promise.resolve();}
 mutate(work,save=true){const result=this.storageLock.then(async()=>{const queue=await this.load()||[],value=work(queue);if(save)await this.save(queue);return value;});this.storageLock=result.catch(()=>{});return result;}
 async enqueue(operation,key=this.client.makeId()){await this.mutate(queue=>{if(queue.length>=1000)throw Error('离线队列已满，请先同步');queue.push({key,operation});});return key;}
 async flush(onResult=()=>{}){if(this.running)return this.running;this.running=(async()=>{let saved=0;for(;;){if(await this.getUserId()!==this.ownerId)throw Error('离线队列属于其他账号，请切换到对应账号');const item=await this.mutate(q=>q[0],false);if(!item)return{saved};const result=await this.client.batch([item.operation],item.key,this.ownerId);await onResult(result);await this.mutate(q=>{if(q[0]?.key===item.key)q.shift();});saved++;}})();try{return await this.running;}finally{this.running=null;}}
}
