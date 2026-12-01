import {randomBytes,scrypt,timingSafeEqual,createHash} from 'node:crypto';
import {promisify} from 'node:util';
const derive=promisify(scrypt);
const maxConcurrentHashes=2, maxWaitingHashes=12, maxWaitMs=4000;
const waitingHashes=[];
let inflight=0;
const busy=()=>Object.assign(Error('登录服务繁忙，请等待 2 秒后重试'),{code:'LOGIN_BUSY',status:503,retryAfter:2});

function acquireHashSlot(){
 if(inflight<maxConcurrentHashes){inflight++;return;}
 if(waitingHashes.length>=maxWaitingHashes)throw busy();
 return new Promise((resolve,reject)=>{
  const entry={resolve,timer:setTimeout(()=>{
   waitingHashes.splice(waitingHashes.indexOf(entry),1);
   reject(busy());
  },maxWaitMs)};
  waitingHashes.push(entry);
 });
}

function releaseHashSlot(){
 const next=waitingHashes.shift();
 if(next){clearTimeout(next.timer);next.resolve();}
 else inflight--;
}
export const randomToken=()=>randomBytes(32).toString('base64url');
export const digest=v=>createHash('sha256').update(v).digest('hex');
export function passwordPolicy(password){if(typeof password!=='string'||password.length<12||password.length>128)throw Object.assign(Error('密码须为 12–128 个字符'),{status:400});}
async function key(password,salt,beforeHash){
 await acquireHashSlot();
 try{
  beforeHash?.();
  return await derive(password,salt,64,{N:131072,r:8,p:1,maxmem:256*1024*1024});
 }finally{releaseHashSlot();}
}
export async function hashPassword(password){passwordPolicy(password);const salt=randomBytes(16).toString('hex');return `scrypt:${salt}:${(await key(password,salt)).toString('hex')}`;}
const dummy=`scrypt:${'0'.repeat(32)}:${'0'.repeat(128)}`;
export async function verifyPassword(password,encoded=dummy,beforeHash){if(typeof password!=='string'||password.length>128)return false;const [scheme,salt,hash]=encoded.split(':');if(scheme!=='scrypt'||!salt||!hash)return false;const actual=await key(password,salt,beforeHash);const expected=Buffer.from(hash,'hex');return expected.length===actual.length&&timingSafeEqual(actual,expected);}
