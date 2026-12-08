import { matchBodyRow, readBodyDay } from './bodyPhotos.js';
import { isOfflineCacheMiss, offlineActive, withOfflineBaseline, withOfflineOwner } from './offline.js';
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

// With no downloaded row, only values explicitly added to the draft can be
// applied. In particular, blank inputs do not represent known deletions.
async function captureWithoutBaseline(owner, day, base, fields, captureId) {
  const metrics = Object.fromEntries(Object.entries(fields.metrics).filter(([key, value]) => value !== base.metrics[key]));
  const note = fields.note === base.note ? null : fields.note;
  if (!Object.keys(metrics).length && note == null) return { fields: base };
  const { error } = await withOfflineOwner(supabase.rpc('offline_body_capture', {
    p_id: captureId ?? crypto.randomUUID(), p_day: day, p_metrics: metrics, p_note: note,
  }), owner);
  if (error?.code === 'PT409') throw new BodyDraftConflict();
  if (error) throw error;
  return { fields };
}

export async function saveBodyDraft({ owner, day, base, fields, captureId }) {
  if (captureId) return captureWithoutBaseline(owner, day, base, fields, captureId);
  for (let attempt = 0; attempt < 3; attempt++) {
    const { data: row, error } = await readBodyDay(owner, day);
    if (isOfflineCacheMiss(error)) return captureWithoutBaseline(owner, day, base, fields, captureId);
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

// The form stages immediately. Recover an unseen capture even when the next
// launch opens a different route before the blur/hide commit had time to finish.
export async function recoverUnseenBodyDrafts(owner) {
  const prefix = storageKey(owner, '');
  let days;
  try {
    days = Object.keys(localStorage).filter(key => key.startsWith(prefix)).map(key => key.slice(prefix.length));
  } catch { return; }
  for (const day of days) {
    const draft = readBodyDraft(owner, day);
    if (!draft?.captureId) continue;
    try {
      const saved = await saveBodyDraft(draft);
      const latest = readBodyDraft(owner, day);
      if (latest?.captureId !== draft.captureId) continue;
      const unchanged = latest.writer === draft.writer && sameBodyFields(latest.base, draft.base) && sameBodyFields(latest.fields, draft.fields);
      // Once accepted, this capture ID belongs to the exact original payload.
      // Any newer same-ID draft keeps its edits with a checked baseline.
      writeBodyDraft(owner, day, unchanged ? null : { ...latest, base: saved.fields, captureId: undefined });
    } catch { /* The draft is still available in Body and conflicts in the shared journal. */ }
  }
}
