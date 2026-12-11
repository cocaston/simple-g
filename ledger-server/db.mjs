import {DatabaseSync} from 'node:sqlite';import {mkdirSync,chmodSync} from 'node:fs';import path from 'node:path';
import {defaults} from './dist/core.mjs';
import {initializeLedger,problem,seedLedger} from './ledger.mjs';
import {initializeAuth} from './api-auth.mjs';
import {initializeUpdates} from './app-updates.mjs';
import {initializeTodos} from './todos.mjs';
import {config} from './config.mjs';
export function openDatabase(filename=config.databasePath){const inMemory=filename===':memory:';if(!inMemory)mkdirSync(path.dirname(filename),{recursive:true,mode:0o700});const db=new DatabaseSync(filename);if(!inMemory){try{chmodSync(filename,0o600);}catch{}}db.exec(`PRAGMA journal_mode=WAL; PRAGMA foreign_keys=ON; PRAGMA secure_delete=ON; PRAGMA busy_timeout=5000;
CREATE TABLE IF NOT EXISTS users(id TEXT PRIMARY KEY,username TEXT NOT NULL UNIQUE,password_hash TEXT NOT NULL,created_at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS admin_users(user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE);
CREATE TABLE IF NOT EXISTS disabled_users(user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE);
CREATE TABLE IF NOT EXISTS ledgers(user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,revision INTEGER NOT NULL DEFAULT 0,document TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS sessions(token_hash TEXT PRIMARY KEY,user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,csrf TEXT NOT NULL,expires_at INTEGER NOT NULL,last_seen INTEGER NOT NULL,created_at INTEGER NOT NULL);
CREATE INDEX IF NOT EXISTS session_user ON sessions(user_id);
CREATE TABLE IF NOT EXISTS rate_limits(key TEXT PRIMARY KEY,started_at INTEGER NOT NULL,attempts INTEGER NOT NULL);`);initializeAuth(db);initializeLedger(db);initializeUpdates(db);initializeTodos(db);return db;}
export function normalizeUsername(username){
  const value=typeof username==='string'?username.trim().toLowerCase():'';
  if(!/^[a-z0-9_.-]{3,40}$/.test(value))throw problem('INVALID_USERNAME','用户名须为 3–40 位英文字母、数字、下划线、点或连字符');
  if(value==='test')throw problem('RESERVED_USERNAME','用户名不可用');
  return value;
}

export function createUser(db,{id,username,passwordHash,administrator=false,authorize}){
  username=normalizeUsername(username);
  db.exec('BEGIN IMMEDIATE');
  try{
    authorize?.();
    if(db.prepare('SELECT 1 FROM users WHERE username=?').get(username))throw problem('USERNAME_EXISTS','用户名已存在',409);
    const createdAt=Date.now();
    db.prepare('INSERT INTO users VALUES(?,?,?,?)').run(id,username,passwordHash,createdAt);
    if(administrator)db.prepare('INSERT INTO admin_users VALUES(?)').run(id);
    seedLedger(db,id,{version:1,records:[],categories:defaults});
    db.exec('COMMIT');
    return {id,username,createdAt,role:administrator?'admin':'user',disabled:false};
  }catch(error){
    db.exec('ROLLBACK');
    throw error;
  }
}
