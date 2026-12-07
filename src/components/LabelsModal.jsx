import { useCallback, useEffect, useRef, useState } from 'react';
import { X, ArrowUp, ArrowDown, Trash2 } from 'lucide-react';
import { supabase } from '../lib/supabase.js';
import { reorderLabels } from '../lib/domain.js';
import { t, useLang } from '../lib/i18n.js';
import UndoToast from './UndoToast.jsx';

const readLabels = () => supabase.from('meal_labels').select('*').order('sort_order');

export default function LabelsModal({ onClose }) {
  useLang();
  const [rows, setRows] = useState([]);
  const [name, setName] = useState('');
  const [error, setError] = useState('');
  const [adding, setAdding] = useState(false);
  const [undoLabel, setUndoLabel] = useState(null);
  const loadedNames = useRef(new Map());
  const labels = rows.filter((row) => !row.archived_at);

  const applyLabels = useCallback(({ data }) => {
    if (!data) return;
    loadedNames.current = new Map(data.map((row) => [row.id, row.name]));
    setRows(data);
    // The Today page renders its per-label sections without remounting when this modal changes something.
    window.dispatchEvent(new Event('labels-changed'));
  }, []);

  const load = async () => applyLabels(await readLabels());
  useEffect(() => {
    let active = true;
    readLabels().then(result => { if (active) applyLabels(result); });
    return () => { active = false; };
  }, [applyLabels]);

  async function addLabel(e) {
    e.preventDefault();
    const nm = name.trim();
    if (!nm || adding) return;
    setError('');
    const existing = rows.find((label) => label.name === nm);
    if (existing && !existing.archived_at) { setError(t('Ya existe una etiqueta con ese nombre.')); return; }
    const maxOrder = labels.reduce((m, l) => Math.max(m, l.sort_order ?? 0), 0);
    setAdding(true);
    try {
      // Restoring the archived row keeps the ID that historical entries use.
      const { error } = existing
        ? await supabase.from('meal_labels').update({ archived_at: null, sort_order: maxOrder + 1 }).eq('id', existing.id)
        : await supabase.from('meal_labels').insert({ name: nm, sort_order: maxOrder + 1 });
      if (error) { setError(t('No se pudo guardar.')); return; }
      setName('');
      await load();
    } finally { setAdding(false); }
  }

  async function rename(id, newName) {
    const previous = loadedNames.current.get(id);
    if (!newName.trim()) {
      setRows((current) => current.map((row) => row.id === id ? { ...row, name: previous } : row));
      return;
    }
    if (newName === previous) return;
    const { error } = await supabase.from('meal_labels').update({ name: newName.trim() }).eq('id', id);
    if (error) { setError(t('No se pudo guardar.')); return; }
    setError('');
    load();
  }

  // Archive, do not delete: the FK entries.meal_label_id is ON DELETE SET NULL, so
  // a delete would rewrite all of the label's historical entries. Once archived, it
  // disappears from the list and its entries fall under "Sin etiqueta" (groupByLabel
  // routes any id absent from labels there) — same visible effect, reversible.
  async function archive(id) {
    const { error } = await supabase.from('meal_labels').update({ archived_at: new Date().toISOString() }).eq('id', id);
    if (error) { setError(t('No se pudo guardar.')); return; }
    load();
    setUndoLabel((prev) => {
      if (prev?.timer) clearTimeout(prev.timer);
      const timer = setTimeout(() => setUndoLabel(null), 5000);
      return { id, timer };
    });
  }

  async function undoArchive() {
    if (!undoLabel) return;
    const { id, timer } = undoLabel;
    const { error } = await supabase.from('meal_labels').update({ archived_at: null }).eq('id', id);
    if (error) { setError(t('No se pudo deshacer.')); return; }
    clearTimeout(timer);
    setUndoLabel(null);
    load();
  }

  async function move(index, dir) {
    const updates = reorderLabels(labels, index, dir);
    if (updates.length === 0) return;
    const results = await Promise.all(updates.map((u) => supabase.from('meal_labels').update({ sort_order: u.sort_order }).eq('id', u.id)));
    if (results.some(({ error }) => error)) setError(t('No se pudo guardar.'));
    load();
  }

  return (
    <div onClick={onClose} className="fixed inset-0 bg-black/40 backdrop-blur-sm flex items-end sm:items-center justify-center z-50 backdrop-in">
      <div onClick={(e) => e.stopPropagation()} className="w-full sm:max-w-sm bg-surface-3 rounded-t-2xl sm:rounded-2xl p-4 flex flex-col gap-4 max-h-[80dvh] overflow-y-auto sheet-in">
        <div className="flex items-center justify-between">
          <h2 className="font-display text-lg">{t('Etiquetas')}</h2>
          <button onClick={onClose} className="p-2 -mr-2 press" aria-label={t('Cerrar')}>
            <X size={20} />
          </button>
        </div>

        <form onSubmit={addLabel} className="flex gap-2">
          <input
            value={name}
            onChange={(e) => setName(e.target.value)}
            placeholder={t('Nueva etiqueta')}
            className="flex-1 input"
          />
          <button
            type="submit"
            disabled={adding}
            className="min-h-[44px] px-4 rounded-xl bg-accent-deep text-on-accent font-medium press disabled:opacity-60"
          >
            {t('Añadir')}
          </button>
        </form>

        {error && <p role="alert" className="text-sm text-danger">{error}</p>}
        {labels.length === 0 && <p className="text-text-2 text-center py-4">{t('Sin etiquetas aún')}</p>}

        <div className="flex flex-col gap-2">
          {labels.map((l, i) => (
            <div key={l.id} className="flex items-center gap-2 rounded-xl bg-surface-2 border border-border px-3 py-2">
              <input
                value={l.name}
                onChange={(e) => setRows((ls) => ls.map((x) => (x.id === l.id ? { ...x, name: e.target.value } : x)))}
                onBlur={(e) => rename(l.id, e.target.value)}
                className="flex-1 bg-transparent text-text focus:outline-none"
              />
              <button onClick={() => move(i, -1)} disabled={i === 0} className="p-1 text-text-2 disabled:opacity-30" aria-label={t('Subir')}>
                <ArrowUp size={16} />
              </button>
              <button
                onClick={() => move(i, 1)}
                disabled={i === labels.length - 1}
                className="p-1 text-text-2 disabled:opacity-30"
                aria-label={t('Bajar')}
              >
                <ArrowDown size={16} />
              </button>
              <button onClick={() => archive(l.id)} className="p-1 text-danger" aria-label={t('Borrar')}>
                <Trash2 size={16} />
              </button>
            </div>
          ))}
        </div>
      </div>

      {undoLabel && (
        <div onClick={(e) => e.stopPropagation()}>
          <UndoToast message={t('Etiqueta borrada')} onUndo={undoArchive} />
        </div>
      )}
    </div>
  );
}
