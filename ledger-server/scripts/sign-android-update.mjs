import {execFileSync} from 'node:child_process';
import {createHash, createPrivateKey, sign} from 'node:crypto';
import {constants, createReadStream} from 'node:fs';
import {copyFile, mkdir, readFile, stat, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {validateUpdateManifest} from '../app-updates.mjs';

const [apk, keyFile, output, notesFile] = process.argv.slice(2);
if (!apk || !keyFile || !output) {
  throw Error('用法：node scripts/sign-android-update.mjs APK 清单签名私钥.pem 输出目录 [更新说明.txt]');
}
execFileSync(process.env.APKSIGNER || 'apksigner', ['verify', apk]);
const badging = execFileSync(process.env.AAPT || 'aapt', ['dump', 'badging', apk], {encoding:'utf8'});
const details = badging.match(/^package: name='([^']+)' versionCode='(\d+)' versionName='([^']*)'/m);
const minSdk = badging.match(/^sdkVersion:'(\d+)'/m);
if (!details || !minSdk) throw Error('无法读取 APK 的包名、版本或最低 Android SDK');
const hash = createHash('sha256');
for await (const chunk of createReadStream(apk)) hash.update(chunk);
const manifest = validateUpdateManifest({
  packageName:details[1], versionCode:Number(details[2]), versionName:details[3], minSdk:Number(minSdk[1]),
  size:(await stat(apk)).size, sha256:hash.digest('hex'), notes:notesFile ? await readFile(notesFile,'utf8') : '',
});
const key = createPrivateKey(await readFile(keyFile));
if (key.asymmetricKeyType !== 'rsa' || key.asymmetricKeyDetails.modulusLength < 2048) throw Error('请使用至少 2048 位的 RSA 私钥');
const payload = Buffer.from(JSON.stringify(manifest), 'utf8');
const envelope = {manifest:payload.toString('base64'), signature:sign('sha256',payload,key).toString('base64')};
await mkdir(output,{recursive:true,mode:0o700});
await copyFile(apk,path.join(output,`${manifest.versionCode}.apk`),constants.COPYFILE_EXCL);
await writeFile(path.join(output,`${manifest.versionCode}.json`),JSON.stringify(envelope)+'\n',{flag:'wx',mode:0o600});
console.log(`已生成 ${manifest.versionCode}.apk 和 ${manifest.versionCode}.json`);
