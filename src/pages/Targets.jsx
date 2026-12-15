import { useDraftDismissal } from '../lib/useDraftDismissal.jsx';
import { createPortal } from 'react-dom';
import { useModalFocus } from '../lib/useModalFocus.js';
import { useEffect, useId, useRef, useState } from 'react';
import { History, ChevronLeft, ChevronDown, Trash2 } from 'lucide-react';
import { hasConfiguredRules, storedPhaseRules } from '../lib/phaseRules.js';
import { subscribeOffline, withOfflineBaseline } from '../lib/offline.js';
import { supabase } from '../lib/supabase.js';
import { getSessionCache } from '../lib/cache.js';
import { useToast } from '../lib/useToast.js';
import { useSectionAdd } from '../lib/sectionMenu.js';
import { MICROS, microGroups, PHASE_GOALS, goalLabel, todayISO, addDaysISO, resolveTarget, phaseValidUntil, numOrNull, cleanMicros, cleanBounds, cleanRules, draftToRows, targetValueError, impliedBounds, SODIUM_FLOOR_MG } from '../lib/domain.js';
import { t, useLang, getLang, locale } from '../lib/i18n.js';
import SwipeToDelete from '../components/SwipeToDelete.jsx';
import ConfirmSheet from '../components/ConfirmSheet.jsx';
import UndoToast from '../components/UndoToast.jsx';
import PageSkeleton from '../components/PageSkeleton.jsx';
import RulesEditor from '../components/RulesEditor.jsx';

// ===== Pure helpers (grouping §2.1, dates §5) =====
// dow 0=Sunday (column contract). Visual display order Mon→Sun.
const DOW_SHORT_ES = ['DOM', 'LUN', 'MAR', 'MIÉ', 'JUE', 'VIE', 'SÁB'];
const DOW_SHORT_EN = ['SUN', 'MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT'];
const dowShort = () => (getLang() === 'en' ? DOW_SHORT_EN : DOW_SHORT_ES);
const VISUAL_ORDER = [1, 2, 3, 4, 5, 6, 0];

// Tailwind v3 does not generate opacity classes over var() tokens (bg-x/20 = no-op),
// so alpha tints are applied via inline color-mix.
const tint = (token, pct) => `color-mix(in srgb, var(${token}) ${pct}%, transparent)`;

let _uid = 0;
const uid = () => `g${++_uid}`;

// Signature of a day by deep equality of {kcal, macros, micros}, used for grouping.
function rowSig(r) {
  return JSON.stringify({
    kcal: numOrNull(r?.kcal),
    protein_g: numOrNull(r?.protein_g),
    carbs_g: numOrNull(r?.carbs_g),
    fat_g: numOrNull(r?.fat_g),
    micros: cleanMicros(r?.micros),
    bounds: cleanBounds(r?.bounds),
  });
}

// week: rows indexed by dow 0..6 (or null). Groups by iterating in visual
// Mon→Sun order, so each group carries `dows` already sorted for the chips.
function groupWeek(week) {
  const groups = [];
  for (const dow of VISUAL_ORDER) {
    const sig = rowSig(week[dow]);
    let g = groups.find((x) => x.sig === sig);
    if (!g) {
      g = { sig, dows: [], values: week[dow] };
      groups.push(g);
    }
    g.dows.push(dow);
  }
  return groups;
}

// Chips for a group: a contiguous range in visual order → a single «LUN – VIE» chip;
// otherwise, individual chips. Saturday→Sunday is contiguous (VISUAL_ORDER ends at 0).
function chipLabels(dows) {
  const idxs = dows.map((d) => VISUAL_ORDER.indexOf(d)).sort((a, b) => a - b);
  const contiguous = idxs.every((v, i) => i === 0 || v === idxs[i - 1] + 1);
  if (dows.length >= 2 && contiguous) {
    const s = dowShort();
    return [`${s[VISUAL_ORDER[idxs[0]]]} – ${s[VISUAL_ORDER[idxs[idxs.length - 1]]]}`];
  }
  return dows.map((d) => dowShort()[d]);
}

function daysBetween(aIso, bIso) {
  return Math.round((new Date(bIso + 'T00:00:00') - new Date(aIso + 'T00:00:00')) / 86400000);
}

// «12 may» / «1 oct 2026» (year only when it differs from the current one). Date
// built with T00:00:00 to avoid the UTC offset (weekdayOf pattern).
function fmtShort(iso) {
  const d = new Date(iso + 'T00:00:00');
  const s = d.toLocaleDateString(locale(), { day: 'numeric', month: 'short' }).replace(/\./g, '');
  const y = d.getFullYear();
  return y === new Date().getFullYear() ? s : `${s} ${y}`;
}

// «Mié 8 jul» for the override cards.
function fmtDow(iso) {
  const d = new Date(iso + 'T00:00:00');
  let wd = d.toLocaleDateString(locale(), { weekday: 'short' }).replace(/\./g, '');
  wd = wd.charAt(0).toUpperCase() + wd.slice(1);
  return `${wd} ${fmtShort(iso)}`;
}

// «Miércoles 8 de julio» (+ « de AAAA» when it is not the current year) for the override meta.
function fmtFull(iso) {
  const d = new Date(iso + 'T00:00:00');
  let s = d.toLocaleDateString(locale(), { weekday: 'long', day: 'numeric', month: 'long' });
  if (d.getFullYear() !== new Date().getFullYear()) {
    s += getLang() === 'en' ? `, ${d.getFullYear()}` : ` de ${d.getFullYear()}`;
  }
  return s.charAt(0).toUpperCase() + s.slice(1);
}

const dayWord = (n) => (n === 1 ? t('día') : t('días'));

const relDaysLabel = (n) =>
  n === 0
    ? t('hoy')
    : n > 0
      ? t('en %n %d').replace('%n', n).replace('%d', dayWord(n))
      : t('hace %n %d').replace('%n', -n).replace('%d', dayWord(-n));

// Values of a DB row → editable object (null → '' for the inputs).
function valuesOf(row) {
  return {
    kcal: row?.kcal ?? '',
    protein_g: row?.protein_g ?? '',
    carbs_g: row?.carbs_g ?? '',
    fat_g: row?.fat_g ?? '',
    micros: { ...(row?.micros || {}) },
    bounds: { ...(row?.bounds || {}) },
  };
}

// Editable bounds: values.bounds = { key: { min, max } } as typed ('' = open side).
// A key with both sides empty is dropped, so "has bounds" = non-empty object.
function withBound(values, key, side, val) {
  const bounds = { ...(values.bounds || {}) };
  const b = { ...(bounds[key] || {}), [side]: val };
  if ((b.min ?? '') === '' && (b.max ?? '') === '') delete bounds[key];
  else bounds[key] = b;
  return { ...values, bounds };
}
const hasAnyBound = (values) => Object.keys(values?.bounds || {}).length > 0;

// ===== Rules prose (targets.rules, migration 021) =====
function ruleKindLabel(kind) {
  return { ritmo_alto: t('Ritmo alto'), estancamiento: t('Estancamiento'), techo_peso: t('Techo de peso'), ritmo_lento: t('Ritmo lento') }[kind] || kind;
}
function ruleProseLines(rules) {
  const lines = [];
  for (const it of rules?.items || []) {
    const dcg = it.delta_carbs_g;
    const dcgTxt = dcg != null ? `${dcg > 0 ? '+' : '−'}${Math.abs(dcg)} g carbs` : '';
    if (it.kind === 'ritmo_alto') lines.push(`${ruleKindLabel(it.kind)}: >${it.value} kg/sem × ${it.weeks} ${t('sem')} → ${dcgTxt}`);
    else if (it.kind === 'ritmo_lento') lines.push(`${ruleKindLabel(it.kind)}: <${it.value} kg/sem × ${it.weeks} ${t('sem')} → ${dcgTxt}`);
    else if (it.kind === 'estancamiento') lines.push(`${ruleKindLabel(it.kind)}: ${it.days} ${t('días')} → ${dcgTxt}`);
    else if (it.kind === 'techo_peso') lines.push(`${ruleKindLabel(it.kind)}: ≥${it.value} kg → ${t('mantenimiento')}`);
  }
  if (rules?.kcal_min != null || rules?.kcal_max != null) lines.push(`${t('Límite kcal')}: ${rules.kcal_min ?? '–'}–${rules.kcal_max ?? '–'}`);
  if (rules?.paused_until) lines.push(`${t('Pausadas hasta')} ${rules.paused_until}`);
  return lines;
}

function draftFromWeek(week) {
  return groupWeek(week).map((g) => ({ id: uid(), dows: [...g.dows], values: valuesOf(g.values) }));
}

function emptyWeekGroups() {
  return [{ id: uid(), dows: [...VISUAL_ORDER], values: valuesOf(null) }];
}

function sortGroups(groups) {
  const key = (g) => Math.min(...g.dows.map((d) => VISUAL_ORDER.indexOf(d)));
  return [...groups].sort((a, b) => key(a) - key(b));
}

function friendly(error, dupMsg) {
  if (!error) return null;
  if (error.code === '23505') return dupMsg;
  if (error.code === 'PT409') return t('Los objetivos cambiaron en otra sesión. Tu borrador sigue abierto. Cierra el editor y recarga la página para revisar la versión actual.');
  if (error.code === 'PT422') return t('Añade un objetivo o límite para esta fecha.');
  if (error.code === '22023') return t('Revisa la fecha y los valores de los objetivos.');
  return error.message || t('No se pudo guardar.');
}

// lg+ switches sheet→inline editing/creation (§A.2, §A.3 of the desktop proposal).
function useLgUp() {
  const [lg, setLg] = useState(() => typeof window !== 'undefined' && window.matchMedia('(min-width: 1024px)').matches);
  useEffect(() => {
    const mq = window.matchMedia('(min-width: 1024px)');
    const onChange = (e) => setLg(e.matches);
    mq.addEventListener('change', onChange);
    return () => mq.removeEventListener('change', onChange);
  }, []);
  return lg;
}

// ===== Page =====
export default function Targets() {
  const { cacheGet, cacheSet } = getSessionCache();
  useLang();
  // SWR: paints the session cache instantly while the background load() refreshes.
  // The 'targets' key is shared with Today (same select('*') query).
  const [targets, setTargets] = useState(() => cacheGet('targets') || []);
  const [loading, setLoading] = useState(() => !cacheGet('targets'));
  const [userId, setUserId] = useState(null);
  const [toast, showToast] = useToast();
  const [undoOverride, setUndoOverride] = useState(null); // { row, timer } after deleting a specific date, for the "Undo" action
  const [sheet, setSheet] = useState(null); // discriminated union by .type
  const [vigVer, setVigVer] = useState(0); // forces the current-phase card to remount into read mode after saving
  const lgUp = useLgUp();
  const [expandedVf, setExpandedVf] = useState(null); // scheduled phase in inline editing (lg+)
  const [expandedOverrideId, setExpandedOverrideId] = useState(null); // override in inline editing (lg+)
  const [newOverrideInline, setNewOverrideInline] = useState(false); // inline override creation (lg+)
  const programadaRowRefs = useRef(new Map());
  const overrideRowRefs = useRef(new Map());
  const newOverrideBtnRef = useRef(null);
  useSectionAdd('/targets', () => setSheet({ type: 'newPhase' }), !loading && !sheet);

  useEffect(() => {
    load();
  // Mount-only: the page loads once and every later refresh goes through load() by hand.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  function collapseProgramada(vf) {
    setExpandedVf(null);
    requestAnimationFrame(() => programadaRowRefs.current.get(vf)?.focus());
  }
  function collapseOverride(id) {
    setExpandedOverrideId(null);
    requestAnimationFrame(() => overrideRowRefs.current.get(id)?.focus());
  }
  function collapseNewOverride() {
    setNewOverrideInline(false);
    requestAnimationFrame(() => newOverrideBtnRef.current?.focus());
  }

  // Esc collapses the inline editing/creation (lg+) without saving; focus returns to the row.
  useEffect(() => {
    function onKeyDown(e) {
      if (e.key !== 'Escape') return;
      if (expandedVf) collapseProgramada(expandedVf);
      else if (expandedOverrideId) collapseOverride(expandedOverrideId);
      else if (newOverrideInline) collapseNewOverride();
    }
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [expandedVf, expandedOverrideId, newOverrideInline]);

  async function load() {
    if (!cacheGet('targets')) setLoading(true);
    const { data: { session } } = await supabase.auth.getSession();
    setUserId(session?.user?.id || null);
    const { data, error } = await supabase.rpc('target_edit_rows');
    if (error) { showToast(t('No se pudieron cargar los objetivos — revisa tu conexión.')); setLoading(false); return; }
    setTargets(cacheSet('targets', data || []));
    setLoading(false);
  }

  useEffect(() => subscribeOffline(change => {
    if (change && change.type !== 'queued' && change.op.mutation.p_resource.includes('target')) load();
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }), []);

  const today = todayISO();
  const phaseRows = targets.filter((t) => t.dow != null);
  const overrides = targets.filter((t) => t.day != null).sort((a, b) => (a.day < b.day ? -1 : 1));
  const phaseVfs = [...new Set(phaseRows.map((t) => t.valid_from))].sort();
  const vigenteVf = [...phaseVfs].reverse().find((vf) => vf <= today) || null;
  const programadaVfs = phaseVfs.filter((vf) => vf > today);
  const previaVfs = vigenteVf ? phaseVfs.filter((vf) => vf < vigenteVf) : [];
  const nextVfOf = (vf) => phaseVfs.find((x) => x > vf) || null;

  const weekOf = (vf) => {
    const w = Array(7).fill(null);
    for (const t of phaseRows) if (t.valid_from === vf) w[t.dow] = t;
    return w;
  };
  const labelOf = (vf) => phaseRows.find((t) => t.valid_from === vf && t.label)?.label || '';
  const descOf = (vf) => phaseRows.find((t) => t.valid_from === vf && t.description)?.description || '';
  const goalOf = (vf) => phaseRows.find((t) => t.valid_from === vf && t.goal)?.goal || '';
  const rulesOf = (vf) => storedPhaseRules(weekOf(vf)) || { items: [] };
  const weekGroupOptions = (vf) => groupWeek(weekOf(vf)).map((g) => ({ label: chipLabels(g.dows).join(' '), dows: g.dows }));
  const faseFor = (day) => resolveTarget(phaseRows, day); // resolution against phase rows (excludes overrides)

  // ---- persistence ----
  function afterVigenteSave() {
    setSheet(null);
    setVigVer((v) => v + 1);
    load();
  }

  async function writePhase(rows, newVf, original = null, baseline = []) {
    const errorKey = rows.map((row) => targetValueError(row)).find(Boolean);
    if (errorKey) return t(errorKey);
    const end = phaseValidUntil(rows[0]?.rules);
    if (end && end < newVf) return t('La fecha final debe ser igual o posterior a la fecha de inicio.');
    const { error } = await supabase.rpc('save_target_phase_checked', {
      p_old_valid_from: original, p_new_valid_from: newVf, p_rows: rows, p_expected: baseline.map((row) => row._revision ?? null),
    });
    return friendly(error, t('Ya existe una fase que aplica desde esa fecha.'));
  }

  async function corregirFase(draft) {
    const original = draft.original;
    const rows = draftToRows(draft.groups, { validFrom: original, label: draft.label, description: draft.description, goal: draft.goal, owner: userId, rules: draft.rules });
    const error = await writePhase(rows, original, original, draft.baseline);
    if (!error) afterVigenteSave();
    return error;
  }
  async function nuevaFaseDesdeHoy(draft) {
    const validUntil = draft.rules?.valid_until !== rulesOf(draft.original).valid_until ? draft.rules?.valid_until : null;
    const rows = draftToRows(draft.groups, { validFrom: today, label: draft.label, description: draft.description, goal: draft.goal, owner: userId, rules: { valid_until: validUntil } });
    const error = await writePhase(rows, today);
    if (!error) afterVigenteSave();
    return error;
  }
  async function saveNewPhase(draft) {
    const rows = draftToRows(draft.groups, { validFrom: draft.validFrom, label: draft.label, description: draft.description, goal: draft.goal, owner: userId, rules: draft.rules });
    const error = await writePhase(rows, draft.validFrom);
    if (!error) { setSheet(null); load(); }
    return error;
  }
  async function saveProgramada(oldVf, draft) {
    const rows = draftToRows(draft.groups, { validFrom: draft.validFrom, label: draft.label, description: draft.description, goal: draft.goal, owner: userId, rules: draft.rules });
    const error = await writePhase(rows, draft.validFrom, oldVf, draft.baseline);
    if (!error) { setSheet(null); load(); }
    return error;
  }
  // The only edit allowed on a past phase: its goal. The values are never
  // touched (rewriting them would recompute historical adherence), but without
  // this the history could never be filtered by regimen in the Dashboard.
  async function saveGoal(vf, goal) {
    const baseline = phaseRows.filter(row => row.valid_from === vf);
    const { error } = await withOfflineBaseline(supabase.from('targets').update({ goal: goal || null }).eq('valid_from', vf).not('dow', 'is', null), baseline);
    if (error) { showToast(t('Error al guardar.')); return; }
    load();
  }
  // "Editar reglas" (vigente only): patches the `rules` column in-place on the 7
  // dow rows of that valid_from — it does NOT create a new phase version.
  async function saveRulesFor(vf, draftRules) {
    const baseline = phaseRows.filter(row => row.valid_from === vf);
    const { error } = await withOfflineBaseline(supabase.from('targets').update({ rules: cleanRules(draftRules) }).eq('valid_from', vf).not('dow', 'is', null), baseline);
    if (error) { showToast(t('No se pudieron guardar las reglas.')); return; }
    setSheet(null);
    load();
  }
  async function deletePhase(vf) {
    const baseline = phaseRows.filter(row => row.valid_from === vf);
    const { error } = await withOfflineBaseline(supabase.from('targets').delete().eq('valid_from', vf).not('dow', 'is', null), baseline);
    if (error) { showToast(t('Error al borrar.')); return; }
    setSheet(null);
    load();
  }
  async function saveOverride(draft) {
    const rawError = targetValueError(draft.values, true);
    if (rawError) return t(rawError);
    const payload = {
      day: draft.day,
      label: draft.label.trim() || null,
      kcal: numOrNull(draft.values.kcal),
      protein_g: numOrNull(draft.values.protein_g),
      carbs_g: numOrNull(draft.values.carbs_g),
      fat_g: numOrNull(draft.values.fat_g),
      micros: cleanMicros(draft.values.micros),
      bounds: cleanBounds(draft.values.bounds),
    };
    const errorKey = targetValueError(payload, true);
    if (errorKey) return t(errorKey);
    const { error } = await supabase.rpc('save_target_override_checked', {
      p_row: payload, p_expected: draft.baseline && { id: draft.baseline.id, _revision: draft.baseline._revision },
    });
    if (error) return friendly(error, t('Ya existe una fecha específica para ese día.'));
    setSheet(null);
    load();
    return null;
  }
  async function deleteOverride(id) {
    const { data: snapshot, error } = await supabase.rpc('delete_target_override', { p_id: id });
    if (error || !snapshot) {
      load();
      return;
    }
    setTargets((ts) => ts.filter((target) => target.id !== id));
    setUndoOverride((prev) => {
      if (prev?.timer) clearTimeout(prev.timer);
      const timer = setTimeout(() => setUndoOverride(null), 5000);
      return { snapshot, timer };
    });
  }

  async function undoDeleteOverride() {
    if (!undoOverride) return;
    clearTimeout(undoOverride.timer);
    const { snapshot } = undoOverride;
    setUndoOverride(null);
    const { error } = await supabase.rpc('restore_target_override', { p_snapshot: snapshot });
    if (error) showToast(t('No se pudo deshacer.'));
    load();
  }

  if (loading) return <PageSkeleton />;

  return (
    <div className="px-4 py-4 flex flex-col gap-6">
      <h1 className="font-display text-xl">{t('Objetivos')}</h1>

      <div className="flex flex-col gap-6 lg:grid lg:grid-cols-[minmax(0,7fr)_minmax(0,5fr)] lg:gap-6 lg:items-start">
        <div className="flex flex-col gap-6">
          {/* Current phase (hero) */}
          {vigenteVf ? (
            <PhaseCard
              key={`vig-${vigenteVf}-${vigVer}`}
              variant="vigente"
              validFrom={vigenteVf}
              label={labelOf(vigenteVf)}
              description={descOf(vigenteVf)}
              goal={goalOf(vigenteVf)}
              week={weekOf(vigenteVf)}
              nextVf={nextVfOf(vigenteVf)}
              onSave={(draft) => {
                setSheet({ type: 'decision', draft });
                return null; // opens the decision sheet; does not persist yet
              }}
              onEditRules={() => setSheet({ type: 'rules', vf: vigenteVf })}
            />
          ) : (
            <div className="rounded-2xl bg-surface border border-border p-4 flex flex-col gap-3">
              <Kicker variant="vigente" />
              <p className="text-text-2 text-sm">{t('Sin fase vigente. Programa una fase para empezar.')}</p>
              <button
                onClick={() => setSheet({ type: 'newPhase' })}
                className="min-h-[44px] rounded-xl bg-accent-deep text-on-accent font-medium press"
              >
                {t('Crear fase')}
              </button>
            </div>
          )}

          {/* Scheduled phases */}
          <section className="flex flex-col gap-3">
            <div className="flex items-center justify-between">
              <h2 className="text-sm font-medium">{t('Fases programadas')}</h2>
              <button
                onClick={() => setSheet({ type: 'newPhase' })}
                className="text-[13px] text-accent min-h-[44px] px-2 rounded-lg hover:bg-surface-2 press"
              >
                + {t('Programar')}
              </button>
            </div>

            {programadaVfs.length === 0 ? (
              <p className="text-[13px] text-text-2">{t('Sin fases programadas')}</p>
            ) : (
              <div className="flex flex-col gap-2">
                {programadaVfs.map((vf) => {
                  const nvf = nextVfOf(vf);
                  const d = daysBetween(today, vf);

                  if (lgUp && expandedVf === vf) {
                    return (
                      <div key={vf} className="reveal-in">
                      <PhaseCard
                        variant="programada"
                        validFrom={vf}
                        label={labelOf(vf)}
                        description={descOf(vf)}
                        goal={goalOf(vf)}
                        week={weekOf(vf)}
                        nextVf={nvf}
                        initialEditing
                        forceCollapse
                        onSave={async (draft) => {
                          const err = await saveProgramada(vf, draft);
                          if (!err) collapseProgramada(vf);
                          return err;
                        }}
                        onCancel={() => collapseProgramada(vf)}
                      />
                      </div>
                    );
                  }

                  return (
                    <div key={vf} className="relative group">
                      <SwipeToDelete
                        nodeRef={(node) => {
                          if (node) programadaRowRefs.current.set(vf, node);
                        }}
                        radius="rounded-xl"
                        resetOnDelete
                        onDelete={() => setSheet({ type: 'confirmDeletePhase', vf })}
                        onTap={() => (lgUp ? setExpandedVf(vf) : setSheet({ type: 'phase', vf }))}
                        className="rounded-xl bg-surface border border-border px-3.5 py-3.5"
                      >
                        <p className="font-medium text-sm leading-tight flex items-center gap-1.5" style={{ margin: 0 }}>
                          <span>{labelOf(vf) || t('Sin nombre')}</span>
                          {goalOf(vf) && <Chip text={t(goalLabel(goalOf(vf)))} />}
                        </p>
                        <p className="font-mono text-[11.5px] text-text-3 mt-1" style={{ margin: 0 }}>
                          {fmtShort(vf)} → {nvf ? fmtShort(addDaysISO(nvf, -1)) : t('sin fin')} · {t('en %n %d').replace('%n', d).replace('%d', dayWord(d))}
                        </p>
                      </SwipeToDelete>
                      <div className="hidden lg:group-hover:flex lg:group-focus-within:flex absolute right-3 top-1/2 -translate-y-1/2 gap-1 bg-surface rounded-lg">
                        <button
                          onPointerDown={(ev) => ev.stopPropagation()}
                          onClick={(ev) => {
                            ev.stopPropagation();
                            setSheet({ type: 'confirmDeletePhase', vf });
                          }}
                          className="p-1.5 text-text-2 hover:text-danger"
                          aria-label={t('Borrar fase')}
                        >
                          <Trash2 size={16} />
                        </button>
                      </div>
                    </div>
                  );
                })}
              </div>
            )}

            {previaVfs.length > 0 && (
              <button
                onClick={() => setSheet({ type: 'previas' })}
                className="flex items-center justify-center gap-2 min-h-[44px] rounded-xl border border-border text-text-2 text-[13px] press"
              >
                <History size={15} /> {t('Fases previas')} ({previaVfs.length})
              </button>
            )}
          </section>
        </div>

        {/* Specific dates */}
        <section className="flex flex-col gap-3">
          <div className="flex items-center justify-between">
            <h2 className="text-sm font-medium">{t('Fechas específicas')}</h2>
            <button
              ref={newOverrideBtnRef}
              onClick={() => (lgUp ? setNewOverrideInline(true) : setSheet({ type: 'newOverride' }))}
              className="text-[13px] text-accent min-h-[44px] px-2 rounded-lg hover:bg-surface-2 press"
            >
              + {t('Añadir')}
            </button>
          </div>

          {lgUp && newOverrideInline && (
            <div className="reveal-in">
            <OverrideCard
              variant="newOverride"
              override={null}
              faseFor={faseFor}
              initialEditing
              forceCollapse
              onSave={async (d) => {
                const err = await saveOverride(d);
                if (!err) collapseNewOverride();
                return err;
              }}
              onCancel={collapseNewOverride}
            />
            </div>
          )}

          {overrides.length === 0 ? (
            <p className="text-[13px] text-text-2">{t('Sin fechas específicas aún')}</p>
          ) : (
            <div className="flex flex-col gap-2">
              {overrides.map((ov) => {
                const fase = faseFor(ov.day);
                const delta = ov.kcal != null && fase?.kcal != null ? Number(ov.kcal) - Number(fase.kcal) : null;

                if (lgUp && expandedOverrideId === ov.id) {
                  return (
                    <div key={ov.id} className="reveal-in">
                    <OverrideCard
                      variant="override"
                      override={ov}
                      faseFor={faseFor}
                      initialEditing
                      forceCollapse
                      onSave={async (d) => {
                        const err = await saveOverride(d);
                        if (!err) collapseOverride(ov.id);
                        return err;
                      }}
                      onCancel={() => collapseOverride(ov.id)}
                    />
                    </div>
                  );
                }

                return (
                  <div key={ov.id} className="relative group">
                    <SwipeToDelete
                      nodeRef={(node) => {
                        if (node) overrideRowRefs.current.set(ov.id, node);
                      }}
                      radius="rounded-xl"
                      onDelete={() => deleteOverride(ov.id)}
                      onTap={() => (lgUp ? setExpandedOverrideId(ov.id) : setSheet({ type: 'override', id: ov.id }))}
                      className="rounded-xl bg-surface border border-border px-3.5 py-3 flex items-center justify-between gap-3"
                    >
                      <span className="min-w-0">
                        <span className="block text-[13.5px] font-medium leading-tight truncate">
                          {fmtDow(ov.day)}
                          {ov.label ? <span className="text-text-2 font-normal"> · {ov.label}</span> : null}
                        </span>
                        <span className="block font-mono text-[11.5px] text-text-3 mt-0.5">{ov.kcal == null ? '–' : ov.kcal} kcal</span>
                      </span>
                      {delta != null && (
                        <span
                          className="shrink-0 font-mono text-[11px] px-2 py-1 rounded-md"
                          style={{ background: tint('--warn', 14), color: 'var(--warn)' }}
                        >
                          {delta > 0 ? '+' : '−'}
                          {Math.abs(delta)} {t('vs fase')}
                        </span>
                      )}
                    </SwipeToDelete>
                    <div className="hidden lg:group-hover:flex lg:group-focus-within:flex absolute right-3 top-1/2 -translate-y-1/2 gap-1 bg-surface rounded-lg">
                      <button
                        onPointerDown={(ev) => ev.stopPropagation()}
                        onClick={(ev) => {
                          ev.stopPropagation();
                          deleteOverride(ov.id);
                        }}
                        className="p-1.5 text-text-2 hover:text-danger"
                        aria-label={t('Borrar fecha específica')}
                      >
                        <Trash2 size={16} />
                      </button>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </section>
      </div>

      {/* ===== Sheets ===== */}
      {sheet?.type === 'phase' && (
        <PhaseCard
          asSheet
          variant="programada"
          validFrom={sheet.vf}
          label={labelOf(sheet.vf)}
          description={descOf(sheet.vf)}
          goal={goalOf(sheet.vf)}
          week={weekOf(sheet.vf)}
          nextVf={nextVfOf(sheet.vf)}
          onSave={(draft) => saveProgramada(sheet.vf, draft)}
          onCancel={() => setSheet(null)}
        />
      )}

      {sheet?.type === 'newPhase' && (
        <PhaseCard
          asSheet
          variant="new"
          validFrom={addDaysISO(today, 1)}
          label=""
          description=""
          goal=""
          week={null}
          copyWeek={vigenteVf ? weekOf(vigenteVf) : null}
          initialEditing
          onSave={saveNewPhase}
          onCancel={() => setSheet(null)}
        />
      )}

      {sheet?.type === 'override' &&
        (() => {
          const ov = overrides.find((o) => o.id === sheet.id);
          if (!ov) return null;
          return (
            <OverrideCard asSheet variant="override" override={ov} faseFor={faseFor} onSave={(d) => saveOverride(d)} onCancel={() => setSheet(null)} />
          );
        })()}

      {sheet?.type === 'newOverride' && (
        <OverrideCard asSheet variant="newOverride" override={null} faseFor={faseFor} initialEditing onSave={(d) => saveOverride(d)} onCancel={() => setSheet(null)} />
      )}

      {sheet?.type === 'rules' && (
        <RulesSheet
          initial={rulesOf(sheet.vf)}
          scopeOptions={weekGroupOptions(sheet.vf)}
          onSave={(draft) => saveRulesFor(sheet.vf, draft)}
          onClose={() => setSheet(null)}
        />
      )}

      {sheet?.type === 'decision' && (
        <DecisionSheet
          validFrom={vigenteVf}
          onCorregir={() => corregirFase(sheet.draft)}
          onNueva={() => nuevaFaseDesdeHoy(sheet.draft)}
          onClose={() => setSheet(null)}
        />
      )}

      {sheet?.type === 'confirmDeletePhase' && (
        <ConfirmSheet
          title={t('¿Borrar "%n"?').replace('%n', labelOf(sheet.vf) || t('Sin nombre'))}
          body={t('Se eliminarán sus 7 objetivos diarios. Esta acción no se puede deshacer.')}
          confirmLabel={t('Borrar fase')}
          onConfirm={() => deletePhase(sheet.vf)}
          onClose={() => setSheet(null)}
        />
      )}

      {sheet?.type === 'previas' && (
        <PreviasSheet
          previaVfs={previaVfs}
          labelOf={labelOf}
          descOf={descOf}
          goalOf={goalOf}
          onGoalChange={saveGoal}
          weekOf={weekOf}
          nextVfOf={nextVfOf}
          onClose={() => setSheet(null)}
        />
      )}

      {undoOverride && <UndoToast message={t('Objetivo borrado')} onUndo={undoDeleteOverride} />}

      {!undoOverride && toast && (
        <div
          role="status"
          aria-live="polite"
          className="fixed bottom-24 left-4 right-4 mx-auto max-w-sm rounded-xl bg-surface-3 border border-border px-4 py-3 text-center text-sm lg:left-auto lg:right-6 lg:bottom-6"
        >
          {toast}
        </div>
      )}
    </div>
  );
}

// ===== Phase card (read + edit), mirrored between the current-phase hero and the sheets (§2.1, §3) =====
function PhaseCard({ asSheet = false, variant, validFrom, label = '', description = '', goal = '', week, nextVf, copyWeek, initialEditing = false, forceCollapse = false, onSave, onCancel, onEditRules }) {
  const today = todayISO();
  const editable = variant === 'vigente' || variant === 'programada' || variant === 'new';
  const showValidFrom = variant === 'programada' || variant === 'new';
  const appliedRule = week ? week.find((r) => r?.applied_rule)?.applied_rule || null : null;
  const phaseRules = storedPhaseRules(week);
  const phaseEnd = phaseValidUntil(phaseRules);
  const [editing, setEditing] = useState(initialEditing);
  const [draft, setDraft] = useState(makeDraft);
  const [initialDraft, setInitialDraft] = useState(draft);
  const [expanded, setExpanded] = useState(null);
  const [saveError, setSaveError] = useState('');
  const [busy, setBusy] = useState(false);

  function makeDraft() {
    return {
      label: label || '',
      description: description || '',
      goal: goal || '',
      validFrom: validFrom || todayISO(),
      groups: week ? draftFromWeek(week) : emptyWeekGroups(),
      baseline: (week || []).filter(Boolean),
      original: validFrom,
      rules: phaseRules,
    };
  }
  function startEdit() {
    const next = makeDraft();
    setInitialDraft(next);
    setDraft(next);
    setExpanded(null);
    setSaveError('');
    setEditing(true);
  }
  function cancel() {
    if (variant === 'new' || forceCollapse) return onCancel?.();
    setEditing(false);
    setSaveError('');
  }
  async function save() {
    setBusy(true);
    const rawError = draft.rules?.valid_until && !phaseValidUntil(draft.rules)
      ? 'La fecha final debe ser igual o posterior a la fecha de inicio.'
      : draft.groups?.map(({ values }) => targetValueError(values)).find(Boolean);
    const err = rawError ? t(rawError) : await onSave(draft);
    setBusy(false);
    if (err) setSaveError(typeof err === 'string' ? err : t('No se pudo guardar.'));
  }

  const setGroups = (fn) => setDraft((d) => ({ ...d, groups: fn(d.groups) }));
  const setField = (gid, key, val) =>
    setGroups((gs) => gs.map((g) => (g.id === gid ? { ...g, values: { ...g.values, [key]: val } } : g)));
  const setMicro = (gid, key, val) =>
    setGroups((gs) =>
      gs.map((g) => {
        if (g.id !== gid) return g;
        const micros = { ...g.values.micros };
        if (val === '') delete micros[key];
        else micros[key] = val;
        return { ...g, values: { ...g.values, micros } };
      })
    );
  const setBound = (gid, key, side, val) => setGroups((gs) => gs.map((g) => (g.id === gid ? { ...g, values: withBound(g.values, key, side, val) } : g)));
  function splitDay(gid, dow) {
    setGroups((gs) => {
      const src = gs.find((g) => g.id === gid);
      const out = gs.map((g) => (g.id === gid ? { ...g, dows: g.dows.filter((d) => d !== dow) } : g));
      out.push({ id: uid(), dows: [dow], values: { ...src.values, micros: { ...src.values.micros }, bounds: { ...(src.values.bounds || {}) } } });
      return sortGroups(out);
    });
    setExpanded(null);
  }
  const copyVigente = () => copyWeek && setDraft((d) => ({ ...d, groups: draftFromWeek(copyWeek) }));

  const groups = editing ? draft.groups : groupWeek(week || []);

  const card = (
    <div className="rounded-2xl bg-surface border border-border p-4 flex flex-col gap-3">
      <div className="flex items-start justify-between gap-3">
        {variant === 'vigente' && phaseEnd && phaseEnd < today
          ? <span className="text-xs text-text-2">{t('Fase vencida')}</span>
          : <Kicker variant={variant} />}
        {!editing && (
          <div className="flex items-center gap-2 shrink-0">
            {variant === 'vigente' && onEditRules && (
              <button onClick={onEditRules} className="min-h-[44px] px-2 text-[12.5px] text-accent press">
                {t('Editar reglas')}
              </button>
            )}
            {editable && <EditPill onClick={startEdit} />}
          </div>
        )}
      </div>

      {!editing ? (
        <div className="flex flex-col gap-1">
          <div className="flex items-baseline gap-2 flex-wrap">
            <h2 className="font-display text-[19px] leading-tight">{label || <span className="text-text-2">{t('Sin nombre')}</span>}</h2>
            {goal && <Chip text={t(goalLabel(goal))} />}
          </div>
          {description && (
            <p className="text-[12.5px] text-text-2" style={{ margin: 0 }}>
              {description}
            </p>
          )}
        </div>
      ) : (
        <div className="flex flex-col gap-2">
          <TextField label={t('Nombre de fase')} value={draft.label} onChange={(v) => setDraft((d) => ({ ...d, label: v }))} placeholder={t('p. ej. Bulk único')} />
          <TextField label={t('Descripción')} value={draft.description} onChange={(v) => setDraft((d) => ({ ...d, description: v }))} placeholder={t('Objetivo de la fase')} />
          <GoalField value={draft.goal} onChange={(v) => setDraft((d) => ({ ...d, goal: v }))} />
          {showValidFrom && <DateField label={t('Aplica desde')} value={draft.validFrom} onChange={(v) => setDraft((d) => ({ ...d, validFrom: v }))} />}
          <DateField label={t('Último día de vigencia (opcional)')} value={draft.rules?.valid_until || ''}
            onChange={(v) => setDraft((d) => ({ ...d, rules: { ...d.rules, valid_until: v || undefined } }))} />
          {draft.rules?.valid_until && <button type="button" className="min-h-[44px] self-start px-2 text-xs text-text-2"
            onClick={() => setDraft((d) => ({ ...d, rules: { ...d.rules, valid_until: undefined } }))}>{t('Quitar fecha final')}</button>}
        </div>
      )}

      {!editing && <PhaseMeta variant={variant} validFrom={validFrom} nextVf={nextVf} validUntil={phaseEnd} today={today} />}

      {!editing && (appliedRule || hasConfiguredRules(phaseRules)) && (
        <div className="flex flex-col gap-1 border-t border-border pt-2">
          {appliedRule && (
            <p className="text-[12px]" style={{ margin: 0 }}>
              <span className="px-1.5 py-0.5 rounded-full bg-surface-3 text-[10px] text-accent-glass mr-1.5">{t('auto')}</span>
              <span className="text-text-2">{appliedRule}</span>
            </p>
          )}
          {hasConfiguredRules(phaseRules) && (
            <ul className="text-[12px] text-text-2 list-disc pl-4" style={{ margin: 0 }}>
              {ruleProseLines(phaseRules).map((l, i) => (
                <li key={i}>{l}</li>
              ))}
            </ul>
          )}
        </div>
      )}

      <div className="border-t border-border pt-3 flex flex-col gap-2">
        <div className="flex items-center justify-between">
          <span className="text-xs font-medium text-text-2">{t('Semana de la fase')}</span>
          {editing ? (
            variant === 'new' && copyWeek ? (
              <button onClick={copyVigente} className="text-xs text-accent min-h-[44px] press">
                {t('Copiar semana vigente')}
              </button>
            ) : null
          ) : (
            <span className="text-[11px] text-text-3">
              {groups.length} {groups.length === 1 ? t('tipo de día') : t('tipos de día')}
            </span>
          )}
        </div>

        <div className="flex flex-col gap-2">
          {!editing
            ? groups.map((g, i) => <GroupReadBlock key={i} values={g.values || {}} dows={g.dows} />)
            : draft.groups.map((g) => (
                <div key={g.id} className="rounded-xl" style={{ outline: `1.5px solid ${tint('--accent', 45)}`, outlineOffset: '-1.5px' }}>
                  <button type="button" onClick={() => setExpanded(expanded === g.id ? null : g.id)} className="w-full text-left">
                    <GroupReadBlock values={g.values} dows={g.dows} />
                  </button>
                  {expanded === g.id && (
                    <GroupEditor group={g} goal={draft.goal} onField={(k, v) => setField(g.id, k, v)} onMicro={(k, v) => setMicro(g.id, k, v)} onBound={(k, side, v) => setBound(g.id, k, side, v)} onSplit={(d) => splitDay(g.id, d)} />
                  )}
                </div>
              ))}
        </div>
      </div>

      {editing && (
        <>
          {saveError && <p className="text-xs text-danger">{saveError}</p>}
          <div className="flex gap-2 pt-1">
            <button onClick={cancel} className="flex-1 min-h-[44px] rounded-xl border border-border text-text-2 press">
              {t('Cancelar')}
            </button>
            <button
              onClick={save}
              disabled={busy}
              className="flex-1 min-h-[44px] rounded-xl bg-accent-deep text-on-accent font-medium press disabled:opacity-60"
            >
              {busy ? t('Guardando…') : t('Guardar')}
            </button>
          </div>
        </>
      )}
    </div>
  );
  if (!asSheet) return card;
  return <Sheet onClose={onCancel} hasDraft={editing && JSON.stringify(draft) !== JSON.stringify(initialDraft)}>{card}</Sheet>;
}

// ===== Specific-date card (override) =====
function OverrideCard({ asSheet = false, variant, override, faseFor, initialEditing = false, forceCollapse = false, onSave, onCancel }) {
  const today = todayISO();
  const [editing, setEditing] = useState(initialEditing);
  function makeDraft() {
    return { day: override?.day || today, label: override?.label || '', values: valuesOf(override), baseline: override ?? null };
  }
  const [draft, setDraft] = useState(makeDraft);
  const [initialDraft, setInitialDraft] = useState(draft);
  const [saveError, setSaveError] = useState('');
  const [busy, setBusy] = useState(false);

  function startEdit() {
    const next = makeDraft();
    setInitialDraft(next);
    setDraft(next);
    setSaveError('');
    setEditing(true);
  }
  function cancel() {
    if (variant === 'newOverride' || forceCollapse) return onCancel?.();
    setEditing(false);
    setSaveError('');
  }
  async function save() {
    setBusy(true);
    const err = await onSave(draft);
    setBusy(false);
    if (err) setSaveError(typeof err === 'string' ? err : t('No se pudo guardar.'));
  }
  const setVal = (k, v) => setDraft((d) => ({ ...d, values: { ...d.values, [k]: v } }));
  const setMicro = (k, v) =>
    setDraft((d) => {
      const micros = { ...d.values.micros };
      if (v === '') delete micros[k];
      else micros[k] = v;
      return { ...d, values: { ...d.values, micros } };
    });
  const setBound = (k, side, v) => setDraft((d) => ({ ...d, values: withBound(d.values, k, side, v) }));
  const [range, setRange] = useState(false);
  const showRange = range || hasAnyBound(draft?.values);

  const day = editing ? draft.day : override?.day || today;
  const fase = faseFor(day);
  const kcalV = editing ? draft.values.kcal : override?.kcal;
  const delta = kcalV != null && kcalV !== '' && fase?.kcal != null ? Number(kcalV) - Number(fase.kcal) : null;

  const card = (
    <div className="rounded-2xl bg-surface border border-border p-4 flex flex-col gap-3">
      <div className="flex items-start justify-between gap-3">
        <Kicker variant="override" />
        {!editing && <EditPill onClick={startEdit} />}
      </div>

      {!editing ? (
        <>
          <div className="flex flex-col gap-1">
            <h2 className="font-display text-[19px] leading-tight">{override?.label || <span className="text-text-2">{t('Sin motivo')}</span>}</h2>
            {fase && fase.kcal != null && (
              <p className="text-[12.5px] text-text-2" style={{ margin: 0 }}>
                {t('Sustituye a "%n" ese día (%m kcal)').replace('%n', fase.label || t('la fase')).replace('%m', fase.kcal)}
              </p>
            )}
          </div>
          <p className="font-mono text-[11px] text-text-3" style={{ margin: 0 }}>
            {fmtFull(day)} · {relDaysLabel(daysBetween(today, day))}
          </p>
          <div className="border-t border-border pt-3">
            <div className="bg-surface-2 rounded-xl p-3 flex flex-col gap-2">
              <div className="flex items-start justify-between gap-2">
                <Chip text={t('DÍA ÚNICO')} />
                <div className="flex items-center gap-2 shrink-0">
                  {delta != null && (
                    <span className="font-mono text-[11px] px-2 py-1 rounded-md" style={{ background: tint('--warn', 14), color: 'var(--warn)' }}>
                      {delta > 0 ? '+' : '−'}
                      {Math.abs(delta)} {t('vs fase')}
                    </span>
                  )}
                  <span className="font-mono text-[15px]">{override?.kcal == null ? '–' : override.kcal}</span>
                </div>
              </div>
              <MacroBar p={override?.protein_g} c={override?.carbs_g} f={override?.fat_g} />
              <MacroLine p={override?.protein_g} c={override?.carbs_g} f={override?.fat_g} />
              <BoundsLine bounds={override?.bounds} />
            </div>
          </div>
        </>
      ) : (
        <>
          <DateField label={t('Fecha')} value={draft.day} onChange={(v) => setDraft((d) => ({ ...d, day: v }))} />
          <TextField label={t('Motivo')} value={draft.label} onChange={(v) => setDraft((d) => ({ ...d, label: v }))} placeholder={t('p. ej. Cumpleaños')} />
          <MacroFields values={draft.values} goal={fase?.goal} range={showRange} onField={setVal} onBound={setBound} />
          {delta != null && (
            <p className="font-mono text-[11px]" style={{ color: 'var(--warn)', margin: 0 }}>
              {delta > 0 ? '+' : '−'}
              {Math.abs(delta)} {t('kcal vs fase ese día')}
            </p>
          )}
          <RangeToggle open={showRange} locked={hasAnyBound(draft.values)} onToggle={() => setRange((r) => !r)} />
          <MicrosEditor values={draft.values} goal={fase?.goal} range={showRange} onMicro={setMicro} onBound={setBound} />
          {saveError && <p className="text-xs text-danger">{saveError}</p>}
          <div className="flex gap-2 pt-1">
            <button onClick={cancel} className="flex-1 min-h-[44px] rounded-xl border border-border text-text-2 press">
              {t('Cancelar')}
            </button>
            <button
              onClick={save}
              disabled={busy}
              className="flex-1 min-h-[44px] rounded-xl bg-accent-deep text-on-accent font-medium press disabled:opacity-60"
            >
              {busy ? t('Guardando…') : t('Guardar')}
            </button>
          </div>
        </>
      )}
    </div>
  );
  if (!asSheet) return card;
  return <Sheet onClose={onCancel} hasDraft={editing && JSON.stringify(draft) !== JSON.stringify(initialDraft)}>{card}</Sheet>;
}

function PhaseMeta({ variant, validFrom, nextVf, validUntil, today }) {
  const start = fmtShort(validFrom);
  const end = [nextVf && addDaysISO(nextVf, -1), validUntil].filter(Boolean).sort()[0];
  const endStr = end ? fmtShort(end) : t('sin fin');

  if (variant === 'programada' || variant === 'new') {
    const d = daysBetween(today, validFrom);
    return (
      <div className="flex flex-col gap-1.5">
        <p className="font-mono text-[11px] text-text-3" style={{ margin: 0 }}>
          {start} → {endStr} · {t('inicia en %n %d').replace('%n', d).replace('%d', dayWord(d))}
        </p>
        <ProgressBar pct={0} />
      </div>
    );
  }
  if (variant === 'previa') {
    const d = end ? daysBetween(validFrom, end) + 1 : 0;
    return (
      <div className="flex flex-col gap-1.5">
        <p className="font-mono text-[11px] text-text-3" style={{ margin: 0 }}>
          {start} → {endStr} · {t('duró %n %d').replace('%n', d).replace('%d', dayWord(d))}
        </p>
        <ProgressBar pct={100} color="var(--text-3)" />
      </div>
    );
  }
  // 'vigente' variant (current phase)
  const M = end ? daysBetween(validFrom, end) + 1 : null;
  const N = Math.min(daysBetween(validFrom, today) + 1, M ?? Infinity);
  const pct = M ? Math.min(100, Math.max(0, (N / M) * 100)) : 0;
  return (
    <div className="flex flex-col gap-1.5">
      <div className="flex items-center justify-between gap-2">
        <p className="font-mono text-[11px] text-text-3" style={{ margin: 0 }}>
          {start} → {endStr}
        </p>
        <p className="font-mono text-[11px] text-text-3" style={{ margin: 0 }}>
          {t('día %n').replace('%n', N)}
          {M ? ` / ${M}` : ''}
        </p>
      </div>
      <ProgressBar pct={pct} />
    </div>
  );
}

function ProgressBar({ pct, color = 'var(--accent)' }) {
  return (
    <div className="h-[5px] rounded-full bg-surface-2 overflow-hidden">
      {pct > 0 && <div className="h-full rounded-full" style={{ width: `${pct}%`, background: color }} />}
    </div>
  );
}

function GroupReadBlock({ values, dows }) {
  const kcal = values.kcal;
  return (
    <div className="bg-surface-2 rounded-xl p-3 flex flex-col gap-2">
      <div className="flex items-start justify-between gap-2">
        <span className="flex flex-wrap gap-1.5">
          {chipLabels(dows).map((c) => (
            <Chip key={c} text={c} />
          ))}
        </span>
        <span className="font-mono text-[15px] shrink-0">{kcal == null || kcal === '' ? '–' : kcal}</span>
      </div>
      <MacroBar p={values.protein_g} c={values.carbs_g} f={values.fat_g} />
      <MacroLine p={values.protein_g} c={values.carbs_g} f={values.fat_g} />
      <BoundsLine bounds={values.bounds} />
    </div>
  );
}

function GroupEditor({ group, goal, onField, onMicro, onBound, onSplit }) {
  const [splitting, setSplitting] = useState(false);
  const [range, setRange] = useState(false);
  const showRange = range || hasAnyBound(group.values);
  return (
    <div className="bg-surface-3 rounded-b-xl p-3 flex flex-col gap-3">
      <MacroFields values={group.values} goal={goal} range={showRange} onField={onField} onBound={onBound} />
      <RangeToggle open={showRange} locked={hasAnyBound(group.values)} onToggle={() => setRange((r) => !r)} />
      <MicrosEditor values={group.values} goal={goal} range={showRange} onMicro={onMicro} onBound={onBound} />
      {group.dows.length > 1 && (
        <div>
          <button type="button" onClick={() => setSplitting((s) => !s)} className="text-xs text-accent min-h-[44px] press">
            {t('Separar un día')}
          </button>
          {splitting && (
            <div className="flex flex-wrap gap-2 pt-1">
              {group.dows.map((d) => (
                <button key={d} type="button" onClick={() => onSplit(d)} className="min-h-[44px] px-3 rounded-full bg-surface-2 border border-border text-xs">
                  {dowShort()[d]}
                </button>
              ))}
            </div>
          )}
        </div>
      )}
    </div>
  );
}

const MACRO_FIELDS = [
  ['kcal', 'Kcal'],
  ['protein_g', 'Prot'],
  ['carbs_g', 'Carbs'],
  ['fat_g', 'Grasa'],
];

function MacroFields({ values, goal, range, onField, onBound }) {
  return (
    <div className="grid grid-cols-4 gap-2">
      {MACRO_FIELDS.map(([k, label]) => (
        <MiniNumberField key={k} nutrientKey={k} goal={goal} label={t(label)} value={values[k]} onChange={(v) => onField(k, v)} range={range} bound={values.bounds?.[k]} onBound={(side, v) => onBound(k, side, v)} />
      ))}
    </div>
  );
}

// Progressive disclosure of the mín/máx per nutrient: hidden until the user asks
// (or a bound already exists — then it stays open so nothing is silently hidden).
function RangeToggle({ open, locked, onToggle }) {
  return (
    <div className="flex flex-col gap-0.5">
      <button type="button" onClick={locked ? undefined : onToggle} className={`text-xs text-accent min-h-[44px] press text-left flex items-center gap-1 ${locked ? 'cursor-default' : ''}`}>
        <ChevronDown size={14} className={`transition-transform ${open ? 'rotate-180' : ''}`} />
        {open ? t('Mín/máx por nutriente') : t('Ajustar mín/máx por nutriente')}
      </button>
      {open && <p className="text-[11px] text-text-3" style={{ margin: 0 }}>{t('Vacío = el límite que la app asume hoy (en gris) y que sigue aplicando. Hoy y el Dashboard clasifican contra tu mín/máx cuando lo fijas.')}</p>}
    </div>
  );
}

function MicrosEditor({ values, goal, range, onMicro, onBound }) {
  const micros = values.micros || {};
  return (
    <details>
      <summary className="cursor-pointer text-xs text-text-3 min-h-[44px] flex items-center">{t('Micros')}</summary>
      {microGroups(MICROS).map(({ cat, items }) => (
        <div key={cat}>
          <p className="text-xs uppercase tracking-wide text-text-3 pt-4 pb-1">{t(cat)}</p>
          <div className="grid grid-cols-4 gap-2">
            {items.map((m) => (
              <MiniNumberField key={m.key} nutrientKey={m.key} goal={goal} label={t(m.label)} value={micros[m.key] ?? ''} onChange={(v) => onMicro(m.key, v)} range={range} bound={values.bounds?.[m.key]} onBound={(side, v) => onBound(m.key, side, v)} />
            ))}
          </div>
        </div>
      ))}
    </details>
  );
}

// "kcal 1900–2100 · P ≥150 · +2 micros": explicit bounds of a day type, read mode.
function BoundsLine({ bounds }) {
  const keys = Object.keys(bounds || {});
  if (!keys.length) return null;
  const fmt = (b) => (b.min != null && b.max != null ? `${b.min}–${b.max}` : b.min != null ? `≥${b.min}` : `≤${b.max}`);
  const short = { kcal: 'kcal', protein_g: 'P', carbs_g: 'C', fat_g: 'G' };
  const macros = MACRO_FIELDS.map(([k]) => k).filter((k) => bounds[k]).map((k) => `${short[k]} ${fmt(bounds[k])}`);
  const nMicros = keys.filter((k) => !short[k]).length;
  const parts = [...macros, ...(nMicros ? [`+${nMicros} ${nMicros === 1 ? t('micro') : t('micros')}`] : [])];
  return (
    <p className="font-mono text-[11px] text-text-3" style={{ margin: 0 }}>
      {t('mín/máx')}: {parts.join(' · ')}
    </p>
  );
}

function MacroBar({ p, c, f }) {
  if (p == null || p === '' || c == null || c === '' || f == null || f === '') return null;
  const pk = Number(p) * 4, ck = Number(c) * 4, fk = Number(f) * 9, tot = pk + ck + fk;
  if (!(tot > 0)) return null;
  const w = (x) => `${(x / tot) * 100}%`;
  return (
    <div className="flex h-1.5 rounded-full overflow-hidden bg-surface-3">
      <div className="bg-d-prot" style={{ width: w(pk) }} />
      <div className="bg-d-carb" style={{ width: w(ck) }} />
      <div className="bg-d-fat" style={{ width: w(fk) }} />
    </div>
  );
}

function MacroLine({ p, c, f }) {
  const val = (v) => (v == null || v === '' ? '–' : Number(v));
  return (
    <p className="font-mono text-[11.5px]" style={{ margin: 0 }}>
      <span className="text-d-prot">P {val(p)}</span>
      <span className="text-text-3"> · </span>
      <span className="text-d-carb">C {val(c)}</span>
      <span className="text-text-3"> · </span>
      <span className="text-d-fat">G {val(f)}</span>
    </p>
  );
}

function Chip({ text }) {
  return <span className="px-2 py-0.5 rounded-full bg-surface-3 text-[11px] text-text-2 whitespace-nowrap">{text}</span>;
}

function Kicker({ variant }) {
  const dot = {
    vigente: <span className="w-[7px] h-[7px] rounded-full bg-ok" />,
    programada: <span className="w-[7px] h-[7px] rounded-full border-[1.5px] border-accent" />,
    new: <span className="w-[7px] h-[7px] rounded-full border-[1.5px] border-accent" />,
    previa: <span className="w-[7px] h-[7px] rounded-full bg-text-3" />,
    override: <span className="w-[7px] h-[7px] rounded-full bg-warn" />,
    newOverride: <span className="w-[7px] h-[7px] rounded-full bg-warn" />,
  };
  const text = {
    vigente: t('FASE VIGENTE'),
    programada: t('FASE PROGRAMADA'),
    new: t('NUEVA FASE'),
    previa: t('FASE PREVIA'),
    override: t('FECHA ESPECÍFICA'),
    newOverride: t('NUEVA FECHA'),
  };
  return (
    <div className="flex items-center gap-1.5">
      {dot[variant] || dot.vigente}
      <span className="text-[11px] tracking-[0.14em] text-text-2 font-medium">{text[variant] || text.vigente}</span>
    </div>
  );
}

function EditPill({ onClick }) {
  return (
    <button
      onClick={onClick}
      style={{ border: `1px solid ${tint('--accent', 55)}` }}
      className="shrink-0 min-h-[44px] px-4 inline-flex items-center rounded-full text-accent text-xs hover:bg-surface-2 press"
    >
      {t('Editar')}
    </button>
  );
}

const MINI_INPUT = 'min-h-[44px] w-full rounded-lg bg-surface-2 border border-border px-2 text-text font-mono tabular-nums focus:outline-none focus:ring-2 focus:ring-accent placeholder:text-text-3';

// Objective input; with `range`, the mín/máx pair stacked below it. Placeholders =
// the bounds the app assumes today for that objective (impliedBounds), so the user
// sees the default and only types what differs. Non-blocking ⚠ for an objective
// outside its own range, mín > máx, or a sodium minimum under the operational floor
// (cleanBounds raises it on save).
function MiniNumberField({ label, value, onChange, nutrientKey, goal, range, bound, onBound }) {
  const id = useId();
  const has = bound && ((bound.min ?? '') !== '' || (bound.max ?? '') !== '');
  let warn = null;
  if (range) {
    const v = numOrNull(value), mn = numOrNull(bound?.min), mx = numOrNull(bound?.max);
    if (nutrientKey === 'sodio_mg' && mn != null && mn < SODIUM_FLOOR_MG) warn = t('Piso operativo de sodio: %s mg.').replace('%s', SODIUM_FLOOR_MG.toLocaleString(locale()));
    else if (mn != null && mx != null && mn > mx) warn = t('mín > máx');
    else if (v != null && ((mn != null && v < mn) || (mx != null && v > mx))) warn = t('objetivo fuera del rango');
  }
  const implied = range ? impliedBounds(nutrientKey, numOrNull(value), goal) : null;
  const ph = (sign, x) => (x == null ? '—' : `${sign} ${Math.round(x * 10) / 10}`);
  return (
    <div className="flex flex-col gap-1 min-w-0">
      <label htmlFor={id} className="text-xs text-text-3 truncate">
        {label}
        {has && <span aria-hidden="true" className="text-accent"> •</span>}
      </label>
      <input id={id} type="number" inputMode="decimal" step="any" value={value} onChange={(e) => onChange(e.target.value)} className={`${MINI_INPUT} text-sm`} />
      {range && (
        <>
          <input type="number" inputMode="decimal" step="any" aria-label={`${label} ${t('mín')}`} placeholder={ph('≥', implied.min)} value={bound?.min ?? ''} onChange={(e) => onBound('min', e.target.value)} className={`${MINI_INPUT} text-xs`} />
          <input type="number" inputMode="decimal" step="any" aria-label={`${label} ${t('máx')}`} placeholder={ph('≤', implied.max)} value={bound?.max ?? ''} onChange={(e) => onBound('max', e.target.value)} className={`${MINI_INPUT} text-xs`} />
          {warn && <p className="text-[10px] text-warn leading-tight" style={{ margin: 0 }}>⚠ {warn}</p>}
        </>
      )}
    </div>
  );
}

function TextField({ label, value, onChange, placeholder }) {
  const id = useId();
  return (
    <div className="flex flex-col gap-1">
      <label htmlFor={id} className="text-xs text-text-3">{label}</label>
      <input
        id={id}
        value={value}
        onChange={(e) => onChange(e.target.value)}
        placeholder={placeholder}
        className="input placeholder:text-text-3"
      />
    </div>
  );
}

// Phase goal: the Dashboard's regimen filter reads this column, so
// "Sin especificar" ('' → null) is a legitimate value, not a silent default.
function GoalField({ value, onChange }) {
  const id = useId();
  return (
    <div className="flex flex-col gap-1">
      <label htmlFor={id} className="text-xs text-text-3">{t('Meta')}</label>
      <select id={id} value={value} onChange={(e) => onChange(e.target.value)} className="input">
        <option value="">{t('Sin especificar')}</option>
        {PHASE_GOALS.map((g) => (
          <option key={g.key} value={g.key}>
            {t(g.label)}
          </option>
        ))}
      </select>
    </div>
  );
}

function DateField({ label, value, onChange }) {
  const id = useId();
  return (
    <div className="flex flex-col gap-1">
      <label htmlFor={id} className="text-xs text-text-3">{label}</label>
      <input
        id={id}
        type="date"
        value={value}
        onChange={(e) => onChange(e.target.value)}
        className="input"
      />
    </div>
  );
}

// Bottom sheet (scrim ~72 %, 20 px top radius, 36×4 handle, closed by tapping the scrim).
function Sheet({ children, onClose, hasDraft = false }) {
  const { requestClose, confirmation } = useDraftDismissal(hasDraft, onClose);
  const cardRef = useModalFocus(requestClose);
  return createPortal(
    <div className="fixed inset-0 z-50 flex items-end sm:items-center justify-center backdrop-in" style={{ background: 'rgba(0,0,0,0.72)' }} onClick={(e) => { e.stopPropagation(); requestClose(); }}>
      <div ref={cardRef} role="dialog" aria-modal="true" aria-label={t('Objetivos')} tabIndex={-1} onClick={(e) => e.stopPropagation()} className="w-full sm:max-w-md bg-bg rounded-t-[20px] sm:rounded-[20px] max-h-[88dvh] overflow-y-auto sheet-in">
        <div className="flex justify-center pt-2.5 pb-1">
          <div className="h-1 w-9 rounded-full bg-surface-3" />
        </div>
        <div className="px-4 pb-6 pt-1">{children}</div>
      </div>
      {confirmation}
    </div>,
    document.body,
  );
}

function DecisionSheet({ validFrom, onCorregir, onNueva, onClose }) {
  const [err, setErr] = useState('');
  const [busy, setBusy] = useState(false);
  async function run(fn) {
    setErr('');
    setBusy(true);
    const e = await fn();
    setBusy(false);
    if (e) setErr(e);
  }
  return (
    <Sheet onClose={onClose}>
      <div className="flex flex-col gap-3">
        <h2 className="font-display text-[19px]">{t('Guardar cambios')}</h2>
        <button onClick={() => run(onCorregir)} disabled={busy} className="text-left rounded-xl border border-border p-3.5 press disabled:opacity-60">
          <span className="block font-medium">{t('Corregir la fase')}</span>
          <span className="block text-xs text-warn mt-1">
            {t('Reescribe el objetivo desde el %n. La adherencia pasada se recalcula.').replace('%n', fmtShort(validFrom))}
          </span>
        </button>
        <button onClick={() => run(onNueva)} disabled={busy} className="text-left rounded-xl border border-border p-3.5 press disabled:opacity-60">
          <span className="block font-medium">{t('Nueva fase desde hoy')}</span>
          <span className="block text-xs text-text-2 mt-1">{t('Conserva el histórico intacto.')}</span>
        </button>
        {err && <p className="text-xs text-danger">{err}</p>}
        <button onClick={onClose} disabled={busy} className="min-h-[44px] rounded-xl text-text-2 press">
          {t('Cancelar')}
        </button>
      </div>
    </Sheet>
  );
}

// Sheet for "Editar reglas" (vigente only): patches targets.rules in-place on the
// 7 dow rows of that valid_from — see the prose/chip readout inside PhaseCard itself.
function ruleDraftSignature(rules) {
  // A cleared optional field and a number retyped with the same value are unchanged.
  return JSON.stringify(rules, (_key, value) => {
    if (value === '') return undefined;
    return typeof value === 'number' ? String(value) : value;
  });
}

function RulesSheet({ initial, scopeOptions, onSave, onClose }) {
  const [draft, setDraft] = useState(initial);
  const [busy, setBusy] = useState(false);
  return (
    <Sheet onClose={onClose} hasDraft={ruleDraftSignature(draft) !== ruleDraftSignature(initial)}>
      <div className="flex flex-col gap-3">
        <h2 className="font-display text-[19px]">{t('Reglas de fase')}</h2>
        <RulesEditor rules={draft} onChange={setDraft} scopeOptions={scopeOptions} />
        <div className="flex gap-2 pt-1">
          <button onClick={onClose} className="flex-1 min-h-[44px] rounded-xl border border-border text-text-2 press">
            {t('Cancelar')}
          </button>
          <button
            onClick={async () => {
              setBusy(true);
              await onSave(draft);
              setBusy(false);
            }}
            disabled={busy}
            className="flex-1 min-h-[44px] rounded-xl bg-accent-deep text-on-accent font-medium press disabled:opacity-60"
          >
            {busy ? t('Guardando…') : t('Guardar')}
          </button>
        </div>
      </div>
    </Sheet>
  );
}

function PreviasSheet({ previaVfs, labelOf, descOf, goalOf, onGoalChange, weekOf, nextVfOf, onClose }) {
  const [viewVf, setViewVf] = useState(null);

  if (viewVf) {
    return (
      <Sheet onClose={onClose}>
        <button onClick={() => setViewVf(null)} className="flex items-center gap-1 text-sm text-accent min-h-[44px] press">
          <ChevronLeft size={16} /> {t('Fases previas')}
        </button>
        <div className="pt-2 flex flex-col gap-3">
          <PhaseCard variant="previa" validFrom={viewVf} label={labelOf(viewVf)} description={descOf(viewVf)} goal={goalOf(viewVf)} week={weekOf(viewVf)} nextVf={nextVfOf(viewVf)} />
          <GoalField value={goalOf(viewVf)} onChange={(v) => onGoalChange(viewVf, v)} />
        </div>
      </Sheet>
    );
  }

  const byYear = new Map();
  for (const vf of [...previaVfs].sort().reverse()) {
    const y = vf.slice(0, 4);
    if (!byYear.has(y)) byYear.set(y, []);
    byYear.get(y).push(vf);
  }
  const years = [...byYear.keys()].sort().reverse();
  const curYear = String(new Date().getFullYear());

  return (
    <Sheet onClose={onClose}>
      <h2 className="font-display text-[17px] mb-2">{t('Fases previas')}</h2>
      <div className="flex flex-col gap-3">
        {years.map((y) => (
          <YearGroup key={y} year={y} vfs={byYear.get(y)} inert={y === curYear} labelOf={labelOf} nextVfOf={nextVfOf} onOpen={setViewVf} />
        ))}
      </div>
    </Sheet>
  );
}

function YearGroup({ year, vfs, inert, labelOf, nextVfOf, onOpen }) {
  const [open, setOpen] = useState(false);
  const showCards = inert || open;
  const counter = (
    <>
      <span className="font-mono text-xs font-medium text-text-2">{year}</span>
      <span className="text-[11px] text-text-3">
        {vfs.length} {vfs.length === 1 ? t('fase') : t('fases')}
      </span>
    </>
  );
  return (
    <div className="flex flex-col gap-2">
      {inert ? (
        <div className="flex items-center gap-2">{counter}</div>
      ) : (
        <button onClick={() => setOpen((o) => !o)} className="flex items-center gap-2 min-h-[44px] press">
          <ChevronDown size={16} className={`text-text-3 transition-transform duration-150 ${open ? '' : '-rotate-90'}`} />
          {counter}
        </button>
      )}
      {showCards &&
        vfs.map((vf) => {
          const nvf = nextVfOf(vf);
          const d = daysBetween(vf, nvf);
          return (
            <button key={vf} onClick={() => onOpen(vf)} className="text-left rounded-xl bg-surface border border-border px-3.5 py-3 press">
              <span className="block font-medium text-sm">{labelOf(vf) || t('Sin nombre')}</span>
              <span className="block font-mono text-[11.5px] text-text-3 mt-1">
                {fmtShort(vf)} → {fmtShort(addDaysISO(nvf, -1))} · {d} {dayWord(d)}
              </span>
            </button>
          );
        })}
    </div>
  );
}
