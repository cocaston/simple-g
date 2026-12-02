import {SuijiClient,PersistentOutbox} from './sdk.js';
// 用 HTTPS 服务地址（含部署路径）调用 createClient，并配置对应的 request 合法域名。
const clients=new Map();
const makeId=()=>Date.now().toString(36)+'-'+Math.random().toString(36).slice(2)+'-'+Math.random().toString(36).slice(2);
export function createClient(baseUrl){
 const address=String(baseUrl).trim().replace(/\/+$/,'');
 const parsed=address.match(/^https:\/\/([a-z0-9.-]+(?::[0-9]+)?)((?:\/[a-z0-9_-]+)*)$/i);
 if(!parsed)throw Error('请填写随记服务器的 HTTPS 地址');
 const server='https://'+parsed[1].toLowerCase().replace(/:443$/,'')+parsed[2];
 if(clients.has(server))return clients.get(server);
 const prefix='suiji:'+encodeURIComponent(server)+':';
 const activeKey=prefix+'active';
 const credentialKey=userId=>prefix+'tokens:'+encodeURIComponent(userId);
 let temporaryTokens=null;
 const client=new SuijiClient({baseUrl:server,mode:'token',makeId,
  getTokens:()=>{if(temporaryTokens)return temporaryTokens;const userId=wx.getStorageSync(activeKey);return userId?wx.getStorageSync(credentialKey(userId))||null:null;},
  setTokens:value=>{
   if(temporaryTokens?.userId!==value?.userId&&temporaryTokens)outboxes.get(client)?.delete(temporaryTokens.userId);
   temporaryTokens=value?.demo?value:null;
   const active=wx.getStorageSync(activeKey);
   if(active&&active!==value?.userId)wx.removeStorageSync(credentialKey(active));
   if(value&&!temporaryTokens){
    wx.setStorageSync(credentialKey(value.userId),value);
    wx.setStorageSync(activeKey,value.userId);
   }else wx.removeStorageSync(activeKey);
  },
  transport:({url,method,headers,body})=>new Promise((resolve,reject)=>wx.request({
   url,method,header:headers,data:body,timeout:15000,
   success:r=>resolve({status:r.statusCode,data:r.data,userId:r.header?.['X-Suiji-User']||r.header?.['x-suiji-user']}),fail:reject,
  })),
 });
 clients.set(server,client);
 return client;
}
const outboxes=new WeakMap();
export function createOutbox(client,userId){
 if(!outboxes.has(client))outboxes.set(client,new Map());
 const queue=outboxes.get(client);
 if(!queue.has(userId)){
  const key='suiji:'+encodeURIComponent(client.baseUrl)+':outbox:'+encodeURIComponent(userId);
  const active=client.getTokens();
  if(active?.userId!==userId)throw Error('请先登录对应账号');
  const temporary=active.demo===true;
  let temporaryQueue=[];
  queue.set(userId,new PersistentOutbox({client,ownerId:userId,getUserId:()=>client.getTokens()?.userId,
   load:()=>temporary?temporaryQueue:wx.getStorageSync(key)||[],
   save:value=>{if(temporary)temporaryQueue=value;else wx.setStorageSync(key,value);},
  }));
 }
 return queue.get(userId);
}
// 使用示例（由你的页面调用，不包含账号或密码）：
// const api = createClient('https://你的域名');
// const me = await api.login(username, password, '微信小程序');
// const queue = createOutbox(api, me.userId);
// await queue.enqueue({entity:'transaction',action:'create',id:makeId(),data:{date:'2026-12-01',kind:'expense',cents:650,category:'snack',note:'零食'}});
// await queue.flush(result => { /* 把服务端返回的 version 写回本地缓存 */ });
// const stats = await api.request('/statistics?start=2026-12-01&end=2026-12-31');
// 409 冲突时队列会停止并保留原操作；展示 error.details.current，让用户决定如何修改。
