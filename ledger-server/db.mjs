import {DatabaseSync} from 'node:sqlite';import {mkdirSync,chmodSync} from 'node:fs';import path from 'node:path';
import {defaults} from './dist/core.mjs';
import {initializeLedger,seedLedger} from './ledger.mjs';
import {initializeAuth} from './api-auth.mjs';
export function openDatabase(filename=process.env.DB_PATH||'./data/suiji.sqlite'){mkdirSync(path.dirname(filename),{recursive:true,mode:0o700});const db=new DatabaseSync(filename);try{chmodSync(filename,0o600);}catch{}db.exec(`PRAGMA journal_mode=WAL; PRAGMA foreign_keys=ON; PRAGMA secure_delete=ON; PRAGMA busy_timeout=5000;
CREATE TABLE IF NOT EXISTS users(id TEXT PRIMARY KEY,username TEXT NOT NULL UNIQUE,password_hash TEXT NOT NULL,created_at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS ledgers(user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,revision INTEGER NOT NULL DEFAULT 0,document TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS sessions(token_hash TEXT PRIMARY KEY,user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,csrf TEXT NOT NULL,expires_at INTEGER NOT NULL,last_seen INTEGER NOT NULL,created_at INTEGER NOT NULL);
CREATE INDEX IF NOT EXISTS session_user ON sessions(user_id);
CREATE TABLE IF NOT EXISTS rate_limits(key TEXT PRIMARY KEY,started_at INTEGER NOT NULL,attempts INTEGER NOT NULL);`);initializeAuth(db);initializeLedger(db);return db;}
export function createUser(db,{id,username,passwordHash}){if(!/^[a-zA-Z0-9_\-.]{3,40}$/.test(username))throw Error('用户名须为 3–40 位英文字母、数字、下划线、点或连字符');db.exec('BEGIN IMMEDIATE');try{db.prepare('INSERT INTO users VALUES(?,?,?,?)').run(id,username.toLowerCase(),passwordHash,Date.now());seedLedger(db,id,{version:1,records:[],categories:defaults});db.exec('COMMIT');}catch(e){db.exec('ROLLBACK');throw e;}}
