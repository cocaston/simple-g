import {problem} from './ledger.mjs';

export const TODO_MAX_BYTES = 8 * 1024 * 1024;
const ID = /^[a-zA-Z0-9_-]{1,80}$/;
const DATE = /^\d{4}-\d{2}-\d{2}$/;
const TIME = /^(?:[01]\d|2[0-3]):[0-5]\d(?::[0-5]\d(?:\.\d{1,9})?)?$/;
const INSTANT = /^\d{4}-\d{2}-\d{2}T(?:[01]\d|2[0-3]):[0-5]\d:[0-5]\d(?:\.\d{1,9})?Z$/;
const GROUP_ICONS = new Set(['CALENDAR','BRIEFCASE','HOME','BOOK','BAG','PLANE','HEALTH','MUSIC','SPORT','NOTE']);

export function initializeTodos(db) {
  db.exec(`CREATE TABLE IF NOT EXISTS todo_books (
    user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    revision INTEGER NOT NULL,
    document TEXT NOT NULL
  )`);
}

function invalid(message) {
  return problem('INVALID_TODOS', message);
}

function validDay(value) {
  if (!DATE.test(value)) return false;
  const day = new Date(value + 'T00:00:00Z');
  return !Number.isNaN(day.getTime()) && day.toISOString().slice(0, 10) === value;
}

function tags(input) {
  if (!Array.isArray(input)) throw invalid('标签须为列表');
  const names = new Map();
  for (const value of input) {
    if (typeof value !== 'string' || !value.trim() || value.length > 500) throw invalid('标签格式无效');
    const name = value.trim();
    const key = name.normalize('NFKC').toLowerCase();
    if (!names.has(key)) names.set(key, name);
  }
  return [...names.values()];
}

function groups(input) {
  if (!Array.isArray(input) || input.some(name => typeof name !== 'string' || name.length > 40)) {
    throw invalid('待办分组格式无效');
  }
  return tags(input);
}

function normalizeDocument(input, previous) {
  if (!Array.isArray(input.items)) throw invalid('待办须为列表');
  const extended = Object.hasOwn(input, 'groups');
  const oldItems = new Map((previous?.items ?? []).map(item => [item.id, item]));
  const knownGroups = groups(extended ? input.groups : previous?.groups ?? []);
  const byId = new Map();
  for (const item of input.items) {
    if (!item || typeof item !== 'object' || Array.isArray(item)) throw invalid('待办格式无效');
    const {id, title, parentId, notes, date, time, completed, completedAt} = item;
    if (typeof id !== 'string' || !ID.test(id) || byId.has(id) || typeof parentId !== 'string' ||
        (parentId && !ID.test(parentId))) throw invalid('待办编号无效或重复');
    if (typeof title !== 'string' || !title.trim() || title.length > 100 || typeof notes !== 'string' || notes.length > 2000) {
      throw invalid('待办标题或备注长度无效');
    }
    if (typeof date !== 'string' || (date && !validDay(date)) || typeof time !== 'string' || (time && (!date || !TIME.test(time)))) {
      throw invalid('待办日期或提醒时间无效');
    }
    if (typeof completed !== 'boolean' || typeof completedAt !== 'string' ||
        (completedAt && (!completed || !INSTANT.test(completedAt) || !validDay(completedAt.slice(0, 10))))) {
      throw invalid('待办完成时间无效');
    }
    const old = oldItems.get(id);
    const group = extended ? item.group ?? '' : old?.group ?? '';
    const priority = extended ? item.priority ?? '' : old?.priority ?? '';
    const completedBy = extended ? item.completedBy ?? '' :
      (old?.completed === completed && old.completedAt === completedAt ? old.completedBy ?? '' : '');
    if (typeof group !== 'string' || group.length > 40 || (group && !group.trim()) ||
        !['', 'HIGH', 'MEDIUM', 'LOW'].includes(priority) ||
        typeof completedBy !== 'string' || (completedBy && (!completed || !ID.test(completedBy)))) {
      throw invalid('待办分组、优先级或完成来源无效');
    }
    byId.set(id, {id, title: title.trim(), parentId, notes, date, time, completed, completedAt, tags: tags(item.tags),
      ...(group && {group: group.trim()}), ...(priority && {priority}), ...(completedBy && {completedBy})});
  }
  const checked = new Map();
  for (const id of byId.keys()) {
    const path = new Set();
    let current = id;
    for (; current && !checked.has(current); current = byId.get(current).parentId) {
      if (path.has(current) || !byId.has(current)) throw invalid('待办的上级关系无效');
      path.add(current);
    }
    let {depth, unchanged} = checked.get(current) ?? {depth: 0, unchanged: true};
    for (const id of [...path].reverse()) {
      depth++;
      unchanged = unchanged && oldItems.get(id)?.parentId === byId.get(id).parentId;
      if (depth > 3 && !unchanged) throw invalid('待办最多三级（含主任务）');
      checked.set(id, {depth, unchanged});
    }
  }
  const items = [...byId.values()];
  for (const item of items) {
    if (!item.completedBy) continue;
    let parent = byId.get(item.parentId);
    while (parent && parent.id !== item.completedBy) parent = byId.get(parent.parentId);
    if (!parent?.completed) {
      if (extended) throw invalid('批量完成来源须为已完成的上级待办');
      delete item.completedBy;
    }
  }
  const catalog = groups([...knownGroups, ...items.flatMap(item => item.group ? [item.group] : [])]);
  const groupIcons = Object.hasOwn(input, 'groupIcons') ? input.groupIcons : previous?.groupIcons ?? {};
  if (!groupIcons || typeof groupIcons !== 'object' || Array.isArray(groupIcons)) throw invalid('待办分组图标格式无效');
  const groupKeys = new Set(catalog.map(name => name.normalize('NFKC').toLowerCase()));
  const iconEntries = Object.entries(groupIcons);
  if (iconEntries.some(([group, icon]) => !groupKeys.has(group) || !GROUP_ICONS.has(icon))) {
    throw invalid('待办分组图标无效');
  }
  return {items, tags: tags([...tags(input.tags), ...items.flatMap(item => item.tags)]),
    ...(catalog.length && {groups: catalog}), ...(iconEntries.length && {groupIcons})};
}

export function readTodos(db, user, since, format) {
  if (since !== null && (!/^\d+$/.test(since) || !Number.isSafeInteger(Number(since)))) throw invalid('同步版本无效');
  const row = db.prepare('SELECT revision,document FROM todo_books WHERE user_id=?').get(user);
  const revision = row?.revision ?? 0;
  const checkpoint = format === '2' ? {revision, format: 2} : {revision};
  if (since !== null && Number(since) === revision) return checkpoint;
  return {...checkpoint, ...(row ? JSON.parse(row.document) : {items: [], tags: []})};
}

export function saveTodos(db, user, input, authorize) {
  const {revision} = input;
  if (!Number.isSafeInteger(revision) || revision < 0) throw invalid('同步版本无效');
  db.exec('BEGIN IMMEDIATE');
  try {
    authorize();
    const current = db.prepare('SELECT revision,document FROM todo_books WHERE user_id=?').get(user);
    if ((current?.revision ?? 0) !== revision) throw problem('TODO_REVISION_CHANGED', '待办已在另一台设备更新', 409);
    const document = JSON.stringify(normalizeDocument(input, current ? JSON.parse(current.document) : null));
    if (Buffer.byteLength(document) >= TODO_MAX_BYTES) throw problem('TODO_CAPACITY', '待办超过同步容量', 413);
    const next = current?.document === document ? revision : revision + 1;
    if (next !== revision) db.prepare(`INSERT INTO todo_books(user_id,revision,document) VALUES (?,?,?)
      ON CONFLICT(user_id) DO UPDATE SET revision=excluded.revision,document=excluded.document`).run(user, next, document);
    db.exec('COMMIT');
    return {revision: next};
  } catch (error) {
    db.exec('ROLLBACK');
    throw error;
  }
}
