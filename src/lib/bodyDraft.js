import { matchBodyRow, readBodyDay } from './bodyPhotos.js';
import { offlineActive, withOfflineBaseline } from './offline.js';
import { supabase } from './supabase.js';

const storageKey = (owner, day) => `nutri.bodyDraft:${owner}:${day}`;

export const bodyFields = (row) => ({ metrics: row?.metrics ?? {}, note: row?.note ?? null });

export function sameBodyFields(left, right) {
  const keys = Object.keys(left.metrics);
  return left.note === right.note && keys.length === Object.keys(right.metrics).length
    && keys.every((key) => Object.hasOwn(right.metrics, key) && left.metrics[key] === right.metrics[key]);
}

export function readBodyDraft(owner, day) {
  try {
    const draft = JSON.parse(localStorage.getItem(storageKey(owner, day)));
    return draft?.owner === owner && draft.day === day && draft.base?.metrics && draft.fields?.metrics ? draft : null;
  } catch { return null; }
}

export function writeBodyDraft(owner, day, draft) {
  try {
    if (draft) localStorage.setItem(storageKey(owner, day), JSON.stringify(draft));
    else localStorage.removeItem(storageKey(owner, day));
    return true;
  } catch { return false; }
}

export class BodyDraftConflict extends Error {}

export async function saveBodyDraft({ owner, day, base, fields }) {
  for (let attempt = 0; attempt < 3; attempt++) {
    const { data: row, error } = await readBodyDay(owner, day);
    if (error) throw error;
    const current = bodyFields(row);
    if (sameBodyFields(current, fields)) return { fields };
    if (!sameBodyFields(current, base)) throw new BodyDraftConflict();

    const table = supabase.from('body_metrics');
    const deleting = row && !Object.keys(fields.metrics).length && !fields.note && !row.photo_paths?.length;
    const query = row
      ? offlineActive()
        ? withOfflineBaseline((deleting ? table.delete() : table.update(fields)).eq('id', row.id).eq('owner', owner).eq('day', day), { ...row, owner, day })
        : matchBodyRow(deleting ? table.delete() : table.update(fields), owner, day, row,
          deleting ? ['metrics', 'note', 'photo_paths'] : ['metrics', 'note'])
      : table.insert({ owner, day, ...fields });
    const { data, error: writeError } = await query.select('id');
    if (!row && writeError?.code === '23505' && !offlineActive()) continue;
    if (writeError?.code === 'PT409') throw new BodyDraftConflict();
    if (writeError) throw writeError;
    if (data?.length) return { fields, deleted: deleting ? row : null };
  }
  throw new BodyDraftConflict();
}
