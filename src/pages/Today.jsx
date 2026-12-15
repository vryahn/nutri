import { useDraftDismissal } from '../lib/useDraftDismissal.jsx';
import { createPortal } from 'react-dom';
import { useModalFocus } from '../lib/useModalFocus.js';
import { lazy, Suspense, useEffect, useId, useMemo, useRef, useState, useSyncExternalStore } from 'react';
import { useNavigate, useLocation } from 'react-router-dom';
import { ChevronLeft, ChevronRight, ChevronDown, ChevronUp, Plus, X, GlassWater, Settings, Pencil, Trash2, History, Copy, ClipboardPaste, ArrowLeftRight, Upload, Bookmark, CloudOff, Target, ArrowUpToLine } from 'lucide-react';
import { subscribeOffline } from '../lib/offline.js';
import { supabase } from '../lib/supabase.js';
import { getSessionCache } from '../lib/cache.js';
import { setSectionMenu, useSectionAdd } from '../lib/sectionMenu.js';
import { openDatePicker } from '../lib/datePicker.js';
import { outboxOps, onOutbox, queueInsert, queueInsertMany, queueUpdate, queueDelete, queueDeleteDay, queueReorder, cachedEntryDay, applyOutbox, flushOutbox } from '../lib/outbox.js';
import { prefetchFrequent, refreshFrequent, getFrequent, cachedFrequent, cachedFrequency } from '../lib/frequent.js';
import {
  prefetchCatalog, searchCatalog, normalizeCatalogQuery, catalogItemKey,
  appendCatalogResults, getCatalogSnapshot, subscribeCatalog, getCatalogSession, RECIPE_NUTRIENTS,
} from '../lib/catalog.js';
import { useToast } from '../lib/useToast.js';
import { t, useLang, locale, useUnits, fmtG, fmtMl, mlToFlOz, flOzToMl, useAdherenceBands } from '../lib/i18n.js';
import SwipeToDelete from '../components/SwipeToDelete.jsx';
import ConfirmSheet from '../components/ConfirmSheet.jsx';
import UndoToast from '../components/UndoToast.jsx';
import AmountField from '../components/AmountField.jsx';
import {
  todayISO,
  addDaysISO,
  targetResolution,
  coupledBandMacros,
  nutrientKind,
  effectiveBound,
  impliedBounds,
  sodiumIsLow,
  sodiumIsHigh,
  SODIUM_FLOOR_MG,
  SODIUM_CEILING_MG,
  SODIUM_HIGH_MG,
  POTASSIUM_HIGH_MG,
  round,
  entryNutrients,
  isWaterEntry,
  isWaterSentinel,
  lastWaterEntry,
  potentialDuplicateEntryIds,
  microCoverage,
  knownMicros,
  MICROS,
  MICROS_DEFAULT,
  microGroups,
  evalRules,
} from '../lib/domain.js';
import { goalBounds, goalScale, goalTone } from '../lib/goalDisplay.js';
import { todayNutrientAssessment, todayNutrients, TODAY_MACROS } from '../lib/todayNutrients.js';
import { DndContext, DragOverlay, MouseSensor, TouchSensor, closestCenter, closestCorners, pointerWithin, useDroppable, useSensor, useSensors } from '@dnd-kit/core';
import { SortableContext, arrayMove, useSortable, verticalListSortingStrategy } from '@dnd-kit/sortable';

const ImportSheet = lazy(() => import('../components/ImportSheet.jsx'));

// ponytail: matchMedia instead of a custom resize observer; it already covers the only
// breakpoint we care about (lg = 2-zone layout vs. mobile flow).
function useIsLgUp() {
  const [isLg, setIsLg] = useState(() => window.matchMedia('(min-width: 1024px)').matches);
  useEffect(() => {
    const mq = window.matchMedia('(min-width: 1024px)');
    const handler = () => setIsLg(mq.matches);
    mq.addEventListener('change', handler);
    return () => mq.removeEventListener('change', handler);
  }, []);
  return isLg;
}

const statusColor = { ok: 'text-ok', warn: 'text-warn', danger: 'text-danger' };

// --- Summary card configuration (prefs.data.today_card) ---
// Three layouts ('estado' | 'objetivos' | 'mini'; the card's arrows cycle
// through them), each with its own config:
// - mode = the primary variable the layout features:
//   'delta' = absolute remainder (−N to the target), 'pct' = remainder in %,
//   'meta' = current value and its target, no delta.
// - items = nutrient keys in visual order (in 'objetivos' the position
//   assigns the slot: 1st ring, 2nd–4th bars, rest tiles).
// today_card.sync = true replicates every edit to all three layouts. When
// everything is absent, the defaults replicate the original layouts.
const BASE_ITEMS = [...TODAY_MACROS, 'sodio_mg', 'potasio_mg'];
const CARD_DEFAULTS = {
  estado: { mode: 'meta', items: BASE_ITEMS, showRanges: false },
  objetivos: { mode: 'delta', items: BASE_ITEMS, showRanges: false },
  mini: { mode: 'delta', items: BASE_ITEMS, showRanges: false },
};
const VIEW_CYCLE = ['estado', 'objetivos', 'mini'];
// Per-100 g of the user's own "Agua" food: grams = ml, no macros. Lets a queued glass
// render without a round-trip to read the food back.
const QUEUE_ERROR = 'No se pudo guardar en este dispositivo. Intenta de nuevo.';
const WATER_META = { kcal: 0, protein_g: 0, carbs_g: 0, fat_g: 0, micros: { agua_ml: 100 } };
const VIEW_NAMES = { estado: 'Estado actual', objetivos: 'Objetivos', mini: 'Mini' };

function cardCfg(prefs, view) {
  return { ...CARD_DEFAULTS[view], ...(prefs.today_card?.[view] || {}) };
}

// Macro metadata (micros come from MICROS). The adherence archetype
// (diana/piso/rango/techo/sodio/meta) is NOT declared here: it is resolved by
// nutrientKind(key) in domain.js — single source, so that Hoy and the Dashboard
// do not diverge. nutrientMeta attaches it as `kind`.
const MACRO_META = {
  kcal: { key: 'kcal', label: 'Kcal', unit: 'kcal', decimals: 0, color: 'text-d-kcal' },
  protein_g: { key: 'protein_g', label: 'Prot', unit: 'g', decimals: 1, color: 'text-d-prot' },
  carbs_g: { key: 'carbs_g', label: 'Carbs', unit: 'g', decimals: 1, color: 'text-d-carb' },
  fat_g: { key: 'fat_g', label: 'Grasa', unit: 'g', decimals: 1, color: 'text-d-fat' },
};
// Short label for chips in the mini layout (chemical symbol where unambiguous;
// P/C/G = the section headers' convention). Everything else: full label.
const SHORT_LABEL = { kcal: 'kcal', protein_g: 'P', carbs_g: 'C', fat_g: 'G', sodio_mg: 'Na', potasio_mg: 'K', magnesio_mg: 'Mg', calcio_mg: 'Ca', hierro_mg: 'Fe', zinc_mg: 'Zn' };

function nutrientMeta(key) {
  const base = MACRO_META[key] || (() => {
    const m = MICROS.find((x) => x.key === key);
    if (!m) return null; // stale/unknown key in prefs: ignored, does not break
    return { key, label: m.label, unit: m.unit, decimals: m.unit === 'g' ? 1 : 0, color: null };
  })();
  return base && { ...base, kind: nutrientKind(key) };
}

function shortLabel(key) {
  return SHORT_LABEL[key] ? t(SHORT_LABEL[key]) : t(nutrientMeta(key)?.label || key);
}

function targetFor(key, target) {
  if (!target) return null;
  const v = MACRO_META[key] ? target[key] : target.micros?.[key];
  return v > 0 ? Number(v) : null;
}

// Renderable state of a nutrient. The effective bound classifies and measures
// deviations; explicitBound is the user-entered interval shown in the card.
function itemState(key, totals, target, hasFood) {
  const meta = nutrientMeta(key);
  if (!meta) return null;
  const goal = target?.goal ?? null;
  const coverage = totals.__coverage[key];
  const value = coverage === 'unknown' ? null : totals[key];
  const tgt = targetFor(key, target);
  const coupled = target?.rules?.transition?.kind === 'coupled_band' && (key === 'carbs_g' || key === 'fat_g');
  const explicitBound = target?.bounds?.[key];
  const bound = effectiveBound(key, tgt, goal, explicitBound);
  const pct = coverage === 'complete' && tgt ? Math.round((value / tgt) * 100) : null;
  const assessment = todayNutrientAssessment(key, value, coverage, tgt, { goal, hasFood, bounds: bound });
  const status = coupled ? null : assessment.status;
  let color;
  if (coverage !== 'complete') color = status === 'danger' ? 'text-danger' : 'text-text-3';
  else if (key === 'potasio_mg' && !bound && value < impliedBounds(key, tgt, goal)?.min) color = 'text-text-3';
  else if (meta.kind === 'sodio') color = statusColor[status] || 'text-text';
  else if (meta.kind !== 'meta' || bound) color = statusColor[status] || meta.color;
  else if (meta.color) color = meta.color;
  else color = tgt != null && value >= tgt ? 'text-ok' : 'text-warn';
  // "On target": within the explicit bound, or per archetype (band ok / floor
  // reached / ceiling respected). Sodium is rendered separately (dual).
  let met = false;
  if (coverage === 'complete' && hasFood && !coupled && (bound || meta.kind === 'sodio')) met = status === 'ok';
  else if (coverage === 'complete' && hasFood && !coupled && tgt != null) met = meta.kind === 'techo' ? value <= tgt : meta.kind === 'diana' || meta.kind === 'rango' ? status === 'ok' : value >= tgt;
  return { meta, value, tgt, bound, explicitBound, pct, color, goal, status, met, coupled, coverage,
    aboveCeiling: !coupled && assessment.aboveCeiling, showDeviation: assessment.showDeviation,
  };
}

// "1,900–2,100" / "≥ 150" / "≤ 20": explicit bound of a nutrient, for the labels.
function boundText(bound, d) {
  if (!bound) return null;
  const f = (x) => round(x, d);
  if (bound.min != null && bound.max != null) return `${f(bound.min)}–${f(bound.max)}`;
  return bound.min != null ? `≥ ${f(bound.min)}` : `≤ ${f(bound.max)}`;
}

function rangeLabel(state, includeContext = true) {
  const { explicitBound: bound, meta } = state;
  if (!bound) return null;
  const f = (n) => round(n, meta.decimals);
  const label = bound.min != null && bound.max != null
    ? `${f(bound.min)}–${f(bound.max)} ${meta.unit}`
    : bound.min != null ? `${t('Mín.')} ${f(bound.min)} ${meta.unit}` : `${t('Máx.')} ${f(bound.max)} ${meta.unit}`;
  return state.coupled && includeContext ? `${label} · ${t('según energía')}` : label;
}

function deviation(state, mode) {
  if (state.coupled || state.value == null || !state.showDeviation) return null;
  const { value, tgt, bound, meta } = state;
  const limit = bound ? value < bound.min ? bound.min : value > bound.max ? bound.max : null
    : meta.kind === 'sodio' ? value < SODIUM_FLOOR_MG ? SODIUM_FLOOR_MG : SODIUM_CEILING_MG : tgt;
  if (!(limit > 0)) return null;
  return deltaText(mode, value - limit, limit, meta.decimals);
}

function statusText(state, hasFood) {
  if (!hasFood) return null;
  if (state.coverage === 'unknown') return t('Sin dato');
  if (state.coverage === 'partial') return t('Datos parciales');
  if (state.coupled) return t('Según energía');
  if (state.met) return t('En rango');
  if (state.status === 'danger' || state.status === 'warn') {
    const limit = state.bound ? state.value < state.bound.min ? state.bound.min : state.bound.max
      : state.meta.kind === 'sodio' ? state.value < SODIUM_FLOOR_MG ? SODIUM_FLOOR_MG : SODIUM_CEILING_MG : state.tgt;
    return t(state.value < limit ? 'Por debajo' : 'Por encima');
  }
  return null;
}

function BandGuide({ target }) {
  const [energy, setEnergy] = useState('');
  const inputId = useId();
  const transition = target?.rules?.transition;
  if (transition?.kind !== 'coupled_band') return null;
  const band = target.bounds?.kcal;
  const macros = coupledBandMacros(target, energy);
  if (!band) return null;
  return (
    <details className="border-t border-border pt-1 text-xs text-text-2">
      <summary className="min-h-[44px] flex items-center cursor-pointer">{t('Ver relación')}</summary>
      <div className="pb-1">
        <p>{t('Carbohidratos y grasa cambian juntos con la energía que elijas.')}</p>
        <label className="block mt-2" htmlFor={inputId}>{t('Consulta macros para tu energía elegida')} ({boundText(band, 0)} kcal)</label>
        <input id={inputId} type="number" inputMode="decimal" min={band.min} max={band.max} step="any" value={energy} onChange={(e) => setEnergy(e.target.value)} placeholder={`${band.min}–${band.max}`} className="mt-1 min-h-[44px] w-full bg-surface-2 border border-border rounded-xl px-3 font-mono" />
        <p className="text-xs text-text-2 mt-2" aria-live="polite">
          {macros ? `P ${round(macros.protein_g, 1)} g · C ${round(macros.carbs_g, 1)} g · G ${round(macros.fat_g, 1)} g` : energy !== '' ? t('Elige una energía dentro de la banda.') : ''}
        </p>
        <p className="text-xs text-text-3 mt-2">{t('Consulta orientativa; no registra ingesta ni cambia tu plan.')}</p>
      </div>
    </details>
  );
}

// Delta to the target formatted per the mode: absolute (−318) or in % (−18%).
function deltaText(mode, delta, base, decimals) {
  const sign = delta < 0 ? '−' : '+';
  if (mode === 'pct') return `${sign}${Math.abs(Math.round((delta / base) * 100))}%`;
  return `${sign}${Math.abs(round(delta, decimals))}`;
}

// Pending items (chips of the mini layout and of the fixed mini-summary). base = the
// target (or the sodium floor) against which the % is computed in 'pct' mode. Sodium
// below the operational floor is ALWAYS included, even if the user removed it from their
// items — safety rule, not configurable.
function pendingFor(items, totals, target, hasFood) {
  const sodium = Number(totals.sodio_mg || 0);
  const sodLow = sodiumIsLow(sodium, hasFood);
  const sodiumState = itemState('sodio_mg', totals, target, hasFood);
  const sodViolation = sodiumState?.status && sodiumState.status !== 'ok';
  const sodPending = () => {
    if (!sodiumState.showDeviation) return { key: 'sodio_mg', critical: true };
    const b = sodiumState.bound;
    const limit = b ? sodium < b.min ? b.min : b.max : sodLow ? SODIUM_FLOOR_MG : SODIUM_CEILING_MG;
    return { key: 'sodio_mg', critical: sodLow || sodiumState.status === 'danger', delta: sodium - limit, base: limit };
  };
  const pending = [];
  for (const key of items) {
    const s = itemState(key, totals, target, hasFood);
    if (!s) continue;
    const { meta, value, tgt, bound, status } = s;
    if (s.coupled) continue;
    if (s.coverage !== 'complete') {
      if (status === 'danger') pending.push({ key, critical: true });
      continue;
    }
    if (meta.kind === 'sodio') {
      if (sodViolation) pending.push(sodPending());
    } else if (bound) {
      // Explicit bound: the delta points at the violated side.
      if (status && status !== 'ok') {
        const b = value < bound.min ? bound.min : bound.max;
        pending.push({ key, critical: status === 'danger', delta: value - b, base: b });
      }
    } else if (meta.kind === 'diana' || meta.kind === 'rango' || meta.kind === 'techo') {
      if (status && status !== 'ok') pending.push({ key, critical: status === 'danger', delta: value - tgt, base: tgt });
    } else if (meta.kind === 'piso') {
      if (status === 'danger') pending.push({ key, critical: true, delta: value - tgt, base: tgt });
    } else if (tgt != null && value < tgt) {
      pending.push({ key, critical: false, delta: value - tgt, base: tgt });
    }
  }
  if (sodViolation && !items.includes('sodio_mg')) pending.push(sodPending());
  // A delta that rounds to 0 counts as met: showing "−0" as pending
  // (worse still, as critical) would contradict the displayed figure.
  return pending.filter((s) => s.delta == null || Math.abs(round(s.delta, 0)) >= 1);
}

// Today's summary, layout selectable by the user (prefs.today_view) and applied
// at every screen size. The toggle cycles through the 3 layouts; the gear
// opens the customization sheet (items + per-layout toggles).
function SummaryCard({ view, cfg, onToggleView, onConfig, ...props }) {
  const next = VIEW_CYCLE[(VIEW_CYCLE.indexOf(view) + 1) % VIEW_CYCLE.length];
  return (
    <div className="rounded-2xl bg-surface border border-border p-4 lg:p-5 flex flex-col gap-3">
      <div className="flex items-center justify-between">
        <p className="text-[10px] uppercase tracking-wide text-text-3">{t(VIEW_NAMES[view])}</p>
        <div className="flex items-center">
          <button
            onClick={onConfig}
            className="w-11 h-11 -my-2.5 flex items-center justify-center text-text-3 press"
            aria-label={t('Personalizar resumen')}
          >
            <Settings size={16} />
          </button>
          <button
            onClick={onToggleView}
            className="w-11 h-11 -my-2.5 -mr-2.5 flex items-center justify-center text-text-3 press"
            aria-label={`${t('Ver')} ${t(VIEW_NAMES[next]).toLowerCase()}`}
          >
            <ArrowLeftRight size={16} />
          </button>
        </div>
      </div>
      {view === 'objetivos' ? <GoalSummary cfg={cfg} {...props} /> : view === 'mini' ? <MiniGrid cfg={cfg} {...props} /> : <StateSummary cfg={cfg} {...props} />}
      <BandGuide key={props.target?.id || 'none'} target={props.target} />
    </div>
  );
}

function StateSummary({ cfg, totals, target, hasFood }) {
  return (
    <div className="grid grid-cols-3 gap-2 text-center">
      {cfg.items.map((key) => {
        const s = itemState(key, totals, target, hasFood);
        return s && <Stat key={key} state={s} mode={cfg.mode} showRanges={cfg.showRanges} hasFood={hasFood} />;
      })}
    </div>
  );
}

// Goal-oriented layout: hero with ring (items[0]), bars (items[1..3])
// and tiles (items[4..]). The position within items assigns the slot.
function GoalSummary({ cfg, totals, target, hasFood }) {
  const hero = cfg.items[0] ? itemState(cfg.items[0], totals, target, hasFood) : null;
  const rails = cfg.items.slice(1, 4).map((k) => itemState(k, totals, target, hasFood)).filter(Boolean);
  const tiles = cfg.items.slice(4).map((k) => itemState(k, totals, target, hasFood)).filter(Boolean);
  return (
    <div className="flex flex-col gap-4">
      {hero && <HeroRing state={hero} mode={cfg.mode} showRanges={cfg.showRanges} hasFood={hasFood} hasTarget={!!target} />}
      {rails.length > 0 && (
        <>
          <div className="h-px bg-border" />
          <div className="flex flex-col gap-3">
            {rails.map((s) => <RailStat key={s.meta.key} state={s} mode={cfg.mode} showRanges={cfg.showRanges} hasFood={hasFood} hasTarget={!!target} />)}
          </div>
        </>
      )}
      {tiles.length > 0 && (
        <>
          <div className="h-px bg-border" />
          <div className="grid grid-cols-2 gap-2">
            {tiles.map((s) => <Tile key={s.meta.key} state={s} mode={cfg.mode} hasFood={hasFood} showRanges={cfg.showRanges} hasTarget={!!target} />)}
          </div>
        </>
      )}
    </div>
  );
}

function NutrientDetail({ state, mode, showRanges, hasFood, hideCoupled = false }) {
  const { meta, value, tgt, bound, met, coverage } = state;
  const lowSodium = value != null && meta.kind === 'sodio' && sodiumIsLow(value, hasFood);
  const highSodium = value != null && meta.kind === 'sodio' && sodiumIsHigh(value, hasFood, bound?.max ?? SODIUM_CEILING_MG);
  const status = statusText(state, hasFood);
  const diff = !met && hasFood && mode !== 'meta' ? deviation(state, mode) : null;
  return (
    <span className="text-xs text-text-2">
      {coverage === 'partial' && <span className="block">{t('Parcial')}{state.aboveCeiling && ` · ${t('sobre el techo')}`}</span>}
      {status && coverage !== 'partial' && !hideCoupled && (state.coupled
        ? <span>{status}</span>
        : <span className="sr-only">{status}</span>)}
      {diff && <span className="font-mono tabular-nums">{diff}{mode === 'delta' ? ` ${meta.unit}` : ''}{lowSodium ? ` ${t('al piso')}` : highSodium ? ` ${t('sobre el techo')}` : ''}</span>}
      {coverage === 'complete' && !met && !diff && !lowSodium && !state.coupled && tgt != null && !bound && <span>{t('meta')} {round(tgt, meta.decimals)} {meta.unit}</span>}
      {showRanges && bound && <span className="block text-text-3">{rangeLabel(state, !hideCoupled)}</span>}
    </span>
  );
}

function GoalProgress({ state, hasTarget, hasFood, showRanges, compact = false }) {
  if (state.coverage !== 'complete') return null;
  const scale = goalScale(state, hasTarget);
  if (!scale) return null;
  const { bound, end, target, at } = scale;
  const current = at(state.value) * 100;
  const floor = bound.min != null ? at(bound.min) * 100 : null;
  const hasFloorReference = floor != null && bound.min < end;
  const targetMark = target != null && target < end ? at(target) * 100 : null;
  const hasReference = hasFloorReference || targetMark != null;
  const floorLabel = bound.min != null ? `${t('Mín.')} ${round(bound.min, state.meta.decimals)} ${state.meta.unit}` : null;
  const ceilingLabel = bound.max != null ? `${round(bound.max, state.meta.decimals)} ${state.meta.unit}` : null;
  const floorLabelLeft = hasFloorReference
    ? `clamp(0px, calc(${floor}% - ${floorLabel.length}ch), calc(100% - ${floorLabel.length + (ceilingLabel?.length ?? 0) + 1}ch))`
    : undefined;
  const description = [
    bound.min != null && `${t('Mín.')} ${round(bound.min, state.meta.decimals)} ${state.meta.unit}`,
    bound.max != null && `${t('Máx.')} ${round(bound.max, state.meta.decimals)} ${state.meta.unit}`,
    target != null && `${t('meta')} ${round(target, state.meta.decimals)} ${state.meta.unit}`,
  ].filter(Boolean).join('; ');
  return <div className={`relative ${compact ? hasReference || showRanges && state.explicitBound ? 'mt-6' : 'mt-2' : hasReference ? 'mt-[17px] mb-1' : 'mt-2 mb-1'}`} style={{ color: goalTone(state, hasTarget, hasFood) }} role="img" aria-label={`${t(state.meta.label)}: ${round(state.value, state.meta.decimals)} ${state.meta.unit}${description ? `; ${description}` : ''}`}>
    <div className="relative h-2 rounded-full" style={{ background: 'color-mix(in srgb, currentColor 16%, transparent)' }}>
      <div className="h-full rounded-full bg-current" style={{ width: `${current}%` }} />
      {hasFloorReference && <span className="absolute -top-1.5 right-0 h-0.5 rounded-sm" style={{ left: `${floor}%`, background: 'currentColor', opacity: 0.55 }} aria-hidden="true">{targetMark == null || target !== bound.min ? <span className="absolute -top-0.5 left-0 h-1.5 w-0.5 rounded-sm" style={{ background: 'var(--text)' }} /> : null}</span>}
      {targetMark != null && <span className="absolute -top-2 size-1.5 -translate-x-1/2 rotate-45 border border-current bg-surface" style={{ left: `${targetMark}%` }} aria-hidden="true" />}
      {current < 100 && <span className="absolute top-1/2 size-3 rounded-full bg-current -translate-x-1/2 -translate-y-1/2" style={{ left: `${current}%` }} />}
    </div>
    {showRanges && !compact && <div className="relative h-4 mt-1 text-[10px] text-text-3 font-mono tabular-nums">
      {floorLabel && <span className={`absolute whitespace-nowrap ${hasFloorReference ? '' : 'right-0'}`} style={hasFloorReference ? { left: floorLabelLeft } : undefined}>{floorLabel}</span>}
      {ceilingLabel && <span className="absolute right-0 whitespace-nowrap">{ceilingLabel}</span>}
    </div>}
  </div>;
}

function HeroRing({ state, mode, showRanges, hasFood, hasTarget }) {
  const { meta, value, tgt } = state;
  const scale = state.coverage === 'complete' ? goalScale(state, hasTarget) : null;
  const bound = scale?.bound ?? goalBounds(state, hasTarget);
  const end = scale?.end;
  const progress = end > 0 ? scale.at(value) : null;
  const arc = progress != null ? 326.726 * (1 - progress) : null;
  const marker = (fraction, radius = 52) => ({ cx: 60 + radius * Math.sin(2 * Math.PI * fraction), cy: 60 - radius * Math.cos(2 * Math.PI * fraction) });
  const hasRange = bound?.min != null && bound?.max != null && end > 0;
  const hasFloorReference = bound?.min != null && end > bound.min;
  const floorFraction = hasFloorReference ? scale.at(bound.min) : null;
  const targetFraction = scale?.target != null && scale.target < end ? scale.at(scale.target) : null;
  const rangeLength = hasRange ? 257.611 * ((bound.max - bound.min) / end) : null;
  const floorEdge = hasFloorReference && !(targetFraction != null && scale.target === bound.min) ? [marker(floorFraction, 59), marker(floorFraction, 40.5)] : null;
  const targetPoint = targetFraction == null ? null : marker(targetFraction, hasRange ? 41 : 52);
  return (
    <div className="flex items-center gap-4">
      <div className="relative w-[104px] h-[104px] flex-none" style={{ color: state.status === 'danger' ? 'var(--danger)' : goalTone(state, hasTarget, hasFood && state.coverage === 'complete') }}>
        <svg viewBox="0 0 120 120" className="w-full h-full overflow-visible" role="img" aria-label={`${t(meta.label)}: ${value == null ? t('Sin dato') : round(value, meta.decimals)} ${meta.unit}${end > 0 ? `; ${bound?.max != null ? `${t('Máx.')} ${round(bound.max, meta.decimals)}` : scale?.target != null ? `${t('meta')} ${round(scale.target, meta.decimals)}` : `${t('Mín.')} ${round(end, meta.decimals)}`} ${meta.unit}${scale?.target != null && scale.target < end ? `; ${t('meta')} ${round(scale.target, meta.decimals)} ${meta.unit}` : ''}` : ''}`}>
          <circle cx="60" cy="60" r="52" fill="none" stroke="var(--surface-2)" strokeWidth="11" />
          {arc != null && <circle cx="60" cy="60" r="52" fill="none" stroke="currentColor" strokeWidth="11" strokeLinecap="round" strokeDasharray="326.726" strokeDashoffset={arc} transform="rotate(-90 60 60)" />}
          {hasRange && <circle cx="60" cy="60" r="41" fill="none" stroke="currentColor" strokeWidth="5.5" opacity="0.9" strokeDasharray={`${rangeLength} ${257.611 - rangeLength}`} strokeDashoffset={-257.611 * floorFraction} transform="rotate(-90 60 60)" />}
          {floorEdge && <line x1={floorEdge[0].cx} y1={floorEdge[0].cy} x2={floorEdge[1].cx} y2={floorEdge[1].cy} stroke="var(--text)" strokeWidth="2" strokeLinecap="round" />}
          {targetPoint && <rect x={targetPoint.cx - 3} y={targetPoint.cy - 3} width="6" height="6" fill="var(--surface)" stroke="currentColor" strokeWidth="1.5" transform={`rotate(45 ${targetPoint.cx} ${targetPoint.cy})`} />}
          {progress != null && progress < 1 && <circle {...marker(progress)} r="6" fill="currentColor" />}
        </svg>
        <div className="absolute inset-0 flex flex-col items-center justify-center">
          <span className="font-mono tabular-nums text-2xl leading-none">{value == null ? t('Sin dato') : round(value, meta.decimals)}</span>
          <span className="text-[10px] text-text-3 mt-0.5">{meta.unit}</span>
        </div>
      </div>
      <div className="min-w-0">
        <p className="text-xs text-text-3">{t(meta.label)}</p>
        <NutrientDetail state={state} mode={mode} showRanges={showRanges} hasFood={hasFood} hideCoupled />
        {hasFood && state.coverage === 'complete' && state.status && !state.coupled && <span className="inline-block mt-1 rounded-full px-2 py-0.5 text-[10px] text-text-2" style={{ background: 'color-mix(in srgb, currentColor 15%, transparent)' }}>{statusText(state, hasFood)}</span>}
        {!tgt && !state.bound && <p className="text-xs text-text-3">{t('sin meta de')} {t(meta.label).toLowerCase()}</p>}
      </div>
    </div>
  );
}

function Tile({ state, mode, hasFood, showRanges, hasTarget }) {
  const { meta, value } = state;
  return (
    <div className="rounded-xl bg-surface-2 p-3 min-w-0">
      <p className="text-[10px] uppercase tracking-wide text-text-3">{t(meta.label)}</p>
      <p className="font-mono tabular-nums text-lg mt-1" style={{ color: state.status === 'danger' ? 'var(--danger)' : goalTone(state, hasTarget, hasFood && state.coverage === 'complete') }}>{value == null ? t('Sin dato') : round(value, meta.decimals)} <span className="text-xs">{meta.unit}</span></p>
      <NutrientDetail state={state} mode={mode} showRanges={showRanges} hasFood={hasFood} hideCoupled />
      <GoalProgress state={state} hasTarget={hasTarget} hasFood={hasFood} showRanges={showRanges} compact />
    </div>
  );
}

// Mini layout also powers the fixed summary. Compact modes show pending items;
// enabling ranges shows each configured item and its explicit limits.
function MiniGrid({ cfg, totals, target, hasFood, fixed = false }) {
  const pending = pendingFor(cfg.items, totals, target, hasFood);
  const keys = cfg.showRanges || cfg.mode === 'meta'
    ? [...cfg.items, ...pending.filter((p) => !cfg.items.includes(p.key)).map((p) => p.key)]
    : pending.length > 0 ? pending.map((p) => p.key) : hasFood && target ? cfg.items : [];
  const fixedKeys = pending.map((p) => p.key).sort((a, b) => (a === 'sodio_mg' ? -1 : b === 'sodio_mg' ? 1 : 0));
  const fixedShown = fixedKeys.length > 0 ? fixedKeys : hasFood && target ? cfg.items : [];
  const shown = fixed ? fixedShown.slice(0, 3) : keys;
  if (shown.length === 0) {
    const emptyMessage = !hasFood ? 'Sin registros' : !target ? 'Sin objetivos' : target.rules?.transition?.kind === 'coupled_band' ? 'C/G según energía' : null;
    return emptyMessage && <p className="text-sm text-text-2">{t(emptyMessage)}</p>;
  }
  return (
    <div className="flex flex-wrap items-start gap-x-4 gap-y-2">
      {shown.map((key) => {
        const state = itemState(key, totals, target, hasFood);
        return state && <MiniStat key={key} state={state} mode={cfg.mode} showRanges={cfg.showRanges} hasFood={hasFood} fixed={fixed} />;
      })}
      {fixed && fixedShown.length > shown.length && <span className="text-xs text-text-2 self-center">+{fixedShown.length - shown.length} · {t('Ver resumen')}</span>}
    </div>
  );
}

// Fixed mini-summary (<lg) uses the same renderer and preferences as the card.
function MiniStat({ state, mode, showRanges, hasFood, fixed }) {
  const label = shortLabel(state.meta.key);
  if (fixed) {
    const status = statusText(state, hasFood);
    return <span className="text-xs text-text-2 whitespace-nowrap">
      <span className={`font-mono tabular-nums ${state.color}`}>{state.value == null ? t('Sin dato') : round(state.value, state.meta.decimals)}</span> {label}
      {status && (state.coupled || state.coverage === 'partial'
        ? <span> · {state.coverage === 'partial' ? t('Parcial') : status}{state.aboveCeiling && ` · ${t('sobre el techo')}`}</span> : <span className="sr-only">{status}</span>)}
    </span>;
  }
  return (
    <span className="flex flex-col min-w-0">
      <span className="flex items-baseline gap-1">
        <span className={`font-mono tabular-nums text-sm ${state.color}`}>{state.value == null ? t('Sin dato') : round(state.value, state.meta.decimals)}</span>
        <span className="text-[11px] text-text-3">{label}{label !== state.meta.unit && ` ${state.meta.unit}`}</span>
      </span>
      <NutrientDetail state={state} mode={mode} showRanges={showRanges} hasFood={hasFood} />
    </span>
  );
}

// The fixed summary shows up to three pending items, with sodium first, and opens
// the full card for all configured items and ranges.
function MiniSummary({ visible, top, cfg, totals, target, hasFood, onTap }) {
  // With no targets and no entries there is nothing to summarize.
  if (target == null && !hasFood) return null;
  return (
    <button
      id="mini-summary"
      type="button"
      onClick={onTap}
      aria-hidden={!visible}
      tabIndex={visible ? 0 : -1}
      style={{ top }}
      className={`lg:hidden fixed left-0 right-0 md:left-52 z-20 flex flex-wrap items-center justify-center gap-x-4 gap-y-1 px-4 py-2 min-h-[44px] bg-bg border-b border-border transition-opacity motion-reduce:transition-none ${visible ? 'opacity-100' : 'opacity-0 pointer-events-none'}`}
    >
      <MiniGrid cfg={cfg} totals={totals} target={target} hasFood={hasFood} fixed />
    </button>
  );
}

// Meal templates sheet: lists the saved ones (add / delete) and allows saving
// the current day as a new one. Glass + close on scrim tap (BIBLIA).
function MealTemplatesSheet({ templates, canSave, onSave, onAdd, onDelete, onClose, undo, onUndo }) {
  const [name, setName] = useState('');
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState(false);
  return (
    <DraftSheet title={t('Plantillas de comida')} onClose={onClose} hasDraft={!!name.trim()} showClose>
      {templates.length === 0 && (
        <p className="text-sm text-text-2" style={{ margin: 0 }}>
          {t('Aún no tienes plantillas. Guarda el día actual como una para reutilizarla en cualquier fecha.')}
        </p>
      )}
      {templates.map((tp) => (
        <div key={tp.id} className="flex items-center gap-2 rounded-xl border border-border p-2">
          <div className="flex-1 min-w-0">
            <p className="text-sm truncate">{tp.name}</p>
            <p className="text-xs text-text-3">{t('%n alimentos').replace('%n', tp.items.length)}</p>
          </div>
          <button
            onClick={() => onAdd(tp)}
            className="px-3 min-h-[40px] rounded-lg bg-accent-deep text-on-accent text-sm font-medium press"
          >
            {t('Añadir')}
          </button>
          <button onClick={() => onDelete(tp.id)} aria-label={t('Borrar')} className="p-2 min-h-[40px] text-text-3 press">
            <Trash2 size={18} />
          </button>
        </div>
      ))}
      <div className="border-t border-border pt-3 flex flex-col gap-2">
        <input
          value={name}
          onChange={(e) => { setName(e.target.value); setSaveError(false); }}
          placeholder={t('Nombre de la plantilla')}
          disabled={saving}
          data-initial-focus
          className="rounded-xl border border-border bg-surface-2 px-3 min-h-[44px] outline-none"
        />
        <button
          disabled={!canSave || !name.trim() || saving}
          onClick={async () => {
            setSaving(true);
            try {
              const saved = await onSave(name);
              setSaveError(!saved);
              if (saved) setName('');
            }
            finally { setSaving(false); }
          }}
          className="min-h-[44px] rounded-xl bg-accent-deep text-on-accent font-medium press disabled:opacity-60"
        >
          {t('Guardar el día actual como plantilla')}
        </button>
        {saveError && <p className="text-sm text-danger" role="alert">{t('Error al guardar.')}</p>}
        {!canSave && (
          <p className="text-xs text-text-3" style={{ margin: 0 }}>
            {t('Este día no tiene alimentos que guardar.')}
          </p>
        )}
      </div>
      {undo && <UndoToast message={t('Plantilla borrada')} onUndo={onUndo} />}
    </DraftSheet>
  );
}

export default function Today({ userId }) {
  const { cacheGet, cacheSet, cacheSetIfCurrent } = getSessionCache();
  const lang = useLang();
  const location = useLocation();
  useUnits();
  useAdherenceBands(); // re-renders when the bands change in Configuración
  const [date, setDate] = useState(todayISO());
  // SWR: renders the session cache instantly and the background refetch updates it.
  // Entries cached per date; 'targets' is shared with the Metas page.
  const [entries, setEntries] = useState(() => cachedEntryDay(date, userId) ?? []);
  const dayRequest = useRef(0);
  const [entriesDate, setEntriesDate] = useState(() => cachedEntryDay(date, userId) ? date : null);
  const [labels, setLabels] = useState(() => cacheGet('labels') || []);
  const [targets, setTargets] = useState(() => cacheGet('targets') || []);
  const [loading, setLoading] = useState(() => !cachedEntryDay(date, userId));
  const [adding, setAdding] = useState(null); // { labelId } | null
  const [importing, setImporting] = useState(false);
  const [editing, setEditing] = useState(null); // entry being edited
  // "Calculator" preview: the add/edit form reports { meta(per-100g),
  // grams, minus(entry to be replaced|null) }; the summary reflects how the day
  // would end up if saved. Cleared when the form unmounts (cancel/save/close).
  const [preview, setPreview] = useState(null);
  const [toast, showToast] = useToast();
  const [prefs, setPrefs] = useState({ water_glass_ml: 1000, water_food_id: null, today_view: 'estado' });
  const [waterSettingsOpen, setWaterSettingsOpen] = useState(false);
  const [cardConfigOpen, setCardConfigOpen] = useState(false);
  // Outbox: writes queued locally (see src/lib/outbox.js). They render as entries
  // right away — the day is the queue applied on top of the server rows.
  const pendingOps = useSyncExternalStore(onOutbox, outboxOps);
  const [undoData, setUndoData] = useState(null); // { entry, timer } after a delete, for "Deshacer"
  const [undoTpl, setUndoTpl] = useState(null); // { list, timer }: prefs.meal_templates prior to deleting a template, for "Deshacer"
  // Phase rules (migration 021): recent weight + intake signals for evalRules.
  const [bodyMetrics35, setBodyMetrics35] = useState([]);
  const [dailyTotals35, setDailyTotals35] = useState([]);
  // Rules are review signals. A new target requires a documented decision in
  // the master plan before it is entered through Targets.
  const ruleDay = todayISO();
  const ruleResult = useMemo(
    () => (userId && targets.length ? evalRules({ targets, bodyMetrics: bodyMetrics35, dailyTotals: dailyTotals35, todayISO: ruleDay }) : null),
    [targets, bodyMetrics35, dailyTotals35, userId, ruleDay]
  );
  const [activeEntry, setActiveEntry] = useState(null); // entry being dragged (for the DragOverlay ghost)
  const [dragOverSection, setDragOverSection] = useState(null); // label id (or 'none') under a dragged card
  const [draggingSection, setDraggingSection] = useState(null); // id of the section being dragged (dims the others)
  const [quickAddKey, setQuickAddKey] = useState(0); // bumped to reset the inline quick-add after logging
  const [quickAddInitialLabel, setQuickAddInitialLabel] = useState(null);
  const [logItem, setLogItem] = useState(null); // { id, name, type } preselected after "Guardar y registrar" from Alimentos
  const quickAddInputRef = useRef(null);
  const isLg = useIsLgUp();
  // Mini-summary (<lg): visible when the summary card leaves the viewport.
  const summaryCardRef = useRef(null);
  const [miniVisible, setMiniVisible] = useState(false);
  const [miniTop, setMiniTop] = useState(0);
  // Day copied for "Pegar" (localStorage: survives date changes and reloads).
  const [copiedDay, setCopiedDay] = useState(() => localStorage.getItem('nutri.today.copiedDay') || null);
  const [confirmingDeleteDay, setConfirmingDeleteDay] = useState(false);
  const [templatesOpen, setTemplatesOpen] = useState(false);
  // Collapsed sections: Set of keys (String(labelId) or 'none'), persisted in
  // localStorage — survives reloads without a remote write (ponytail: no DB).
  const [collapsed, setCollapsed] = useState(() => {
    try { return new Set(JSON.parse(localStorage.getItem('nutri.today.collapsed') || '[]')); }
    catch { return new Set(); }
  });
  // On dropping a section, the browser fires a click on the element where the
  // pointer ended up — if the drag started in the toggle zone, that ghost click
  // would collapse the just-reordered section. Grace window after each drag.
  const lastSectionDragRef = useRef(0);
  function toggleCollapsed(key) {
    if (Date.now() - lastSectionDragRef.current < 250) return;
    setCollapsed((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key); else next.add(key);
      localStorage.setItem('nutri.today.collapsed', JSON.stringify([...next]));
      return next;
    });
  }

  // MouseSensor + TouchSensor, NOT PointerSensor: with touch-action pan-y (required
  // for swipe-to-delete) PointerSensor cannot block scrolling and iOS cancels the
  // drag with pointercancel; TouchSensor does preventDefault the touchmove on activation.
  const DRAG_ACTIVATION = { delay: 150, tolerance: 8 };
  const sensors = useSensors(
    useSensor(MouseSensor, { activationConstraint: DRAG_ACTIVATION }),
    useSensor(TouchSensor, { activationConstraint: DRAG_ACTIVATION })
  );

  useEffect(() => {
    // On date change, render the new day's cache BEFORE the refetch —
    // without this, the previous day's entries would show while loading.
    const cached = cachedEntryDay(date, userId);
    // Paints the new day's cache BEFORE the refetch; without it the previous day's rows stay on screen while loading.
    // eslint-disable-next-line react-hooks/set-state-in-effect
    if (cached) { setEntries(cached); setEntriesDate(date); setLoading(false); }
    else setEntriesDate(null);
    loadDay();
  // `loadDay` is rebuilt every render: the day is the dependency on purpose.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [date]);

  // The queue drains on its own (on 'online' and on returning to the app); here we
  // re-render with it, and refetch once something actually lands so the server's
  // numbers replace the locally computed ones.
  useEffect(() => onOutbox(({ synced, dropped, conflicted, failedBatches, storageError, deletedDays = [], changedDays }) => {
    if (changedDays?.has(date)) {
      setEntries(cacheGet(`entries:${date}`));
      setEntriesDate(date);
    }
    for (const batch of deletedDays) {
      const cached = cacheGet(`entries:${batch.day}`);
      const ids = new Set(batch.ids);
      if (cached) cacheSet(`entries:${batch.day}`, cached.filter((entry) => !ids.has(entry.id)));
    }
    const ids = new Set(deletedDays.filter((batch) => batch.day === date).flatMap((batch) => batch.ids));
    if (ids.size) {
      setEntries((entries) => entries.filter((entry) => !ids.has(entry.id)));
      showToast(t('%n registros borrados.').replace('%n', ids.size));
    }
    if (synced || conflicted || deletedDays.length) loadDay(true);
    if (storageError) showToast(t('No se pudo actualizar la cola local. La sincronización se reintentará.'));
    else if (failedBatches) showToast(t('Error al borrar.'));
    else if (dropped) showToast(t('No se pudo guardar un registro — se descartó.'));
  // Re-subscribes only when the day changes; loadDay/showToast are rebuilt every render and would resubscribe on each one.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }), [date]);

  useEffect(() => subscribeOffline(change => {
    if (!change || change.type === 'queued') return;
    const resource = change.op.mutation.p_resource;
    if (['entries', 'edit_entry', 'reorder_entries'].includes(resource)) loadDay(true);
    if (resource === 'meal_labels') loadLabels();
    if (resource === 'targets' || resource.includes('target')) loadTargets();
    if (resource === 'merge_prefs') loadPrefs();
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }), [date]);

  useEffect(() => {
    const el = summaryCardRef.current;
    if (!el || typeof IntersectionObserver === 'undefined') return;
    const obs = new IntersectionObserver(([entry]) => {
      // The mobile header is sticky: the mini-summary anchors right below it.
      setMiniTop(document.querySelector('header')?.offsetHeight || 0);
      setMiniVisible(!entry.isIntersecting);
    });
    obs.observe(el);
    return () => obs.disconnect();
  }, []);

  function scrollToSummary() {
    const reduce = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    window.scrollTo({ top: 0, behavior: reduce ? 'auto' : 'smooth' });
  }

  // After saving an entry, leave its section bar at the top (below the sticky
  // header). setTimeout 0: waits for the re-render with the new entry before
  // measuring (rAF does not run in frameless tabs, e.g. in the background).
  function scrollToSection(labelId) {
    setTimeout(() => {
      const el = document.getElementById(labelId ? `sec-${labelId}` : 'sec-none');
      if (!el) return;
      const header = document.querySelector('header')?.offsetHeight || 0;
      // The mini-summary is fixed below the header (z-20) and may wrap onto 2
      // rows: its actual height also covers the section bar. On lg+ it is
      // display:none (offsetHeight 0), it offsets nothing.
      const mini = document.getElementById('mini-summary')?.offsetHeight || 0;
      const reduce = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
      window.scrollTo({
        top: el.getBoundingClientRect().top + window.scrollY - header - mini - 8,
        behavior: reduce ? 'auto' : 'smooth',
      });
    }, 0);
  }

  useEffect(() => {
    loadLabels();
    loadTargets();
    loadRuleSignals();
    loadPrefs();
    flushOutbox();
    function refreshCatalog(event) {
      if (document.visibilityState === 'visible') void prefetchCatalog({ restart: event?.type === 'online' });
    }
    refreshCatalog();
    document.addEventListener('visibilitychange', refreshCatalog);
    window.addEventListener('online', refreshCatalog);
    // LabelsModal lives in App.jsx above this page: no remount, it notifies via an event.
    window.addEventListener('labels-changed', loadLabels);
    return () => {
      window.removeEventListener('labels-changed', loadLabels);
      document.removeEventListener('visibilitychange', refreshCatalog);
      window.removeEventListener('online', refreshCatalog);
    };
  // Mount-only: the initial load and the labels-changed listener are set up once per session.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    prefetchFrequent(userId, date).catch(() => {});
  }, [userId, date]);

  // Keyboard shortcuts lg+: ←/→ change the day, "/" focuses the quick-add, Esc
  // closes panel/sheet — inactive when focus is on a form field.
  useEffect(() => {
    function onKeyDown(e) {
      if (e.key === 'Escape') {
        if (editing) setEditing(null);
        else if (adding) setAdding(null);
        return;
      }
      const active = document.activeElement;
      if (active?.closest('[aria-modal="true"]')) return;
      const tag = active?.tagName;
      if (tag === 'INPUT' || tag === 'SELECT' || tag === 'TEXTAREA') return;
      if (e.key === 'ArrowLeft') setDate((d) => addDaysISO(d, -1));
      else if (e.key === 'ArrowRight') setDate((d) => addDaysISO(d, 1));
      else if (e.key === '/') {
        e.preventDefault();
        quickAddInputRef.current?.focus();
      }
    }
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [editing, adding]);

  async function loadPrefs() {
    const { data } = await supabase.from('prefs').select('data').maybeSingle();
    if (data?.data) setPrefs((p) => ({ ...p, ...data.data }));
  }

  async function savePrefs(patch) {
    const next = { ...prefs, ...patch };
    setPrefs(next);
    // merge_prefs (migration 014): writes ONLY the patch's keys server-side.
    // The previous upsert replaced the entire jsonb from this partial local
    // state and could clobber unrelated keys (e.g. the Dashboard's dashboards).
    const { error } = await supabase.rpc('merge_prefs', { patch });
    return !error;
  }

  function toggleTodayView() {
    const cur = VIEW_CYCLE.includes(prefs.today_view) ? prefs.today_view : 'estado';
    savePrefs({ today_view: VIEW_CYCLE[(VIEW_CYCLE.indexOf(cur) + 1) % VIEW_CYCLE.length] });
  }

  // Saves a config patch for the `view` layout; with sync enabled the patch
  // (applied on top of that layout's config) is replicated to all three.
  function saveCardCfg(view, patch) {
    const tc = prefs.today_card || {};
    const next = { ...cardCfg(prefs, view), ...patch };
    savePrefs({
      today_card: tc.sync
        ? { ...tc, estado: next, objetivos: next, mini: next }
        : { ...tc, [view]: next },
    });
  }

  // Turning sync on copies the active layout's config to all three (identical
  // starting point); turning it off leaves each with the latest and they diverge.
  function setCardSync(on, view) {
    const tc = prefs.today_card || {};
    const cur = cardCfg(prefs, view);
    savePrefs({
      today_card: on
        ? { ...tc, sync: true, estado: cur, objetivos: cur, mini: cur }
        : { ...tc, sync: false },
    });
  }

  // Water is logged as entries of the user's own water sentinel (micros {agua_ml:100},
  // grams = ml). Find-or-create filtering by owner: the catalog is shared for
  // reading and the other user's "Agua" would not be editable by this one.
  async function getWaterFood() {
    const started = getCatalogSession();
    // Validate the cache: a catalog import/cleanup may have deleted the food and
    // left the id dead (inserts would silently fail on the FK).
    if (prefs.water_food_id) {
      const { data, error } = await supabase.from('foods').select('id,kcal,protein_g,carbs_g,fat_g,micros').eq('id', prefs.water_food_id).maybeSingle();
      // Offline the check cannot run: trust the cached id (the insert is queued anyway).
      if (error) return { ...WATER_META, id: prefs.water_food_id };
      if (data && isWaterSentinel(data)) return data;
    }
    const { data: own, error } = await supabase.from('foods').select('id,kcal,protein_g,carbs_g,fat_g,micros').eq('owner', userId).eq('kcal', 0).order('id');
    if (error || started !== getCatalogSession()) return null;
    let food = own?.find(isWaterSentinel);
    if (!food) {
      ({ data: food } = await supabase
        .from('foods')
        .insert({ name: 'Agua', kcal: 0, protein_g: 0, carbs_g: 0, fat_g: 0, micros: { agua_ml: 100 }, source: 'manual' })
        .select('id,kcal,protein_g,carbs_g,fat_g,micros')
        .single());
    }
    if (!food || started !== getCatalogSession()) return null;
    await savePrefs({ water_food_id: food.id });
    return food;
  }

  async function addWater(ml) {
    if (!userId || !(ml > 0)) return;
    const created_at = new Date().toISOString();
    const started = getCatalogSession();
    const food = await getWaterFood();
    if (started !== getCatalogSession()) return;
    if (!food) {
      showToast(t('Error al registrar agua.'));
      return;
    }
    const payload = { id: crypto.randomUUID(), day: date, grams: ml, meal_label_id: null, food_id: food.id, recipe_id: null, created_at };
    if (!await queueInsert(payload, entryNutrients(payload, { ...WATER_META, ...food }, { item: 'Agua' }), userId)) showToast(t(QUEUE_ERROR));
  }

  function undoWater() {
    const last = lastWaterEntry(waterEntries);
    if (last) deleteEntry(last);
  }

  async function loadTargets() {
    const started = getCatalogSession();
    const { data, error } = await supabase.from('targets').select('*');
    if (started !== getCatalogSession()) return;
    if (error) { showToast(t('No se pudieron cargar los objetivos — revisa tu conexión.')); return; }
    setTargets(cacheSet('targets', data || []));
  }

  // Recent weight + intake, for evalRules (phase rules, migration 021). Not cached
  // (cache.js's persisted whitelist is for cold-start data, not this signal window).
  async function loadRuleSignals() {
    const start = addDaysISO(todayISO(), -34);
    const [{ data: bm }, { data: dt }] = await Promise.all([
      supabase.from('body_metrics').select('day,metrics').gte('day', start),
      supabase.from('daily_totals').select('day,kcal').gte('day', start),
    ]);
    setBodyMetrics35(bm || []);
    setDailyTotals35(dt || []);
  }

  // silent: refetch after a mutation without going through the skeleton — unmounting
  // the list collapses the page height and the browser clamps the scroll to the top.
  async function loadDay(silent = false) {
    const started = getCatalogSession();
    const request = ++dayRequest.current;
    const key = `entries:${date}`;
    const previous = cacheGet(key);
    if (!silent && !cachedEntryDay(date, userId)) setLoading(true);
    const { data, error } = await supabase
      .from('entry_nutrients')
      .select('*')
      .eq('day', date)
      .order('sort_order')
      .order('created_at');
    if (request !== dayRequest.current || started !== getCatalogSession()) return;
    if (error) { showToast(t('No se pudo cargar el día — revisa tu conexión.')); setLoading(false); return; }
    // A queued write can be acknowledged while the diary request is in flight.
    setEntries(cacheSetIfCurrent(key, previous, data || []) ?? []);
    setEntriesDate(date);
    setLoading(false);
  }

  async function loadLabels() {
    const started = getCatalogSession();
    const { data, error } = await supabase.from('meal_labels').select('*').is('archived_at', null).order('sort_order');
    if (started !== getCatalogSession()) return;
    if (error) { showToast(t('No se pudieron cargar las etiquetas — revisa tu conexión.')); return; }
    setLabels(cacheSet('labels', data || []));
  }

  async function persistLabelOrder(reordered) {
    setLabels(reordered);
    await Promise.all(reordered.map((l, i) => supabase.from('meal_labels').update({ sort_order: i }).eq('id', l.id)));
    loadLabels();
  }

  function handleDragStart({ active }) {
    if (active.data.current?.type === 'card') {
      setActiveEntry(foodEntries.find((e) => e.id === active.data.current.entryId) || null);
    } else if (active.data.current?.type === 'section') {
      setDraggingSection(active.data.current.labelId);
    }
  }

  function handleDragOver({ active, over }) {
    if (active?.data?.current?.type !== 'card') return;
    if (!over) {
      setDragOverSection(null);
      return;
    }
    const labelId = over.data.current?.labelId;
    setDragOverSection(labelId == null ? 'none' : labelId);
  }

  async function handleDragEnd({ active, over }) {
    setActiveEntry(null);
    setDragOverSection(null);
    setDraggingSection(null);
    if (active.data.current?.type === 'section') lastSectionDragRef.current = Date.now();
    if (!over) return;
    const data = active.data.current;
    if (data?.type === 'section') {
      if (active.id === over.id) return;
      const oldIndex = labels.findIndex((l) => `section-${l.id}` === active.id);
      const newIndex = labels.findIndex((l) => `section-${l.id}` === over.id);
      if (oldIndex === -1 || newIndex === -1) return;
      persistLabelOrder(arrayMove(labels, oldIndex, newIndex));
      return;
    }
    const target = over.data.current;
    if (data?.type !== 'card' || !target || over.id === active.id) return;
    const from = groups.find((group) => group.id === data.labelId);
    const to = groups.find((group) => group.id === target.labelId);
    const moving = from?.items.find((entry) => entry.id === data.entryId);
    if (!moving || !to) return;

    const fromIndex = from.items.indexOf(moving);
    const toIndex = target.type === 'section' ? to.items.length : to.items.findIndex((entry) => entry.id === target.entryId);
    if (toIndex === -1) return;
    let sections;
    if (from === to) {
      const index = Math.min(toIndex, from.items.length - 1);
      if (fromIndex === index) return;
      sections = [arrayMove(from.items, fromIndex, index)];
    } else {
      const destination = [...to.items];
      destination.splice(toIndex, 0, moving);
      sections = [from.items.filter((entry) => entry.id !== moving.id), destination];
    }
    const positions = sections.flatMap((rows) => rows.flatMap((entry, index) => {
      const changedLabel = entry.id === moving.id && from !== to;
      if (entry.sort_order === index && !changedLabel) return [];
      return [{ id: entry.id, sort_order: index, ...(changedLabel ? { meal_label_id: to.id } : {}) }];
    }));
    const baseRows = entriesDate === date ? entries : cachedEntryDay(date, userId) ?? [];
    if (positions.length && !await queueReorder(date, positions, baseRows, userId)) {
      showToast(t(QUEUE_ERROR));
    }
  }

  function handleDragCancel() {
    setActiveEntry(null);
    setDragOverSection(null);
    setDraggingSection(null);
    lastSectionDragRef.current = Date.now();
  }

  // Unified delete (swipe/hover icon in Hoy and the editor's "Borrar" button): optimistic
  // UI + toast with "Deshacer" for 5 s that reinserts the entry exactly as it was.
  async function deleteEntry(entry) {
    if (!await queueDelete(entry.id, entry.day, userId)) {
      showToast(t(QUEUE_ERROR));
      return false;
    }
    setUndoData((prev) => {
      if (prev?.timer) clearTimeout(prev.timer);
      const timer = setTimeout(() => setUndoData(null), 5000);
      return { entry, timer };
    });
    return true;
  }

  // Restore the same UUID, capture time and position, even with deletion still queued.
  async function handleUndo() {
    if (!undoData) return;
    const { id, day, grams, meal_label_id, food_id, recipe_id, sort_order, created_at, edit_revision } = undoData.entry;
    const payload = { id, day, grams, meal_label_id, food_id, recipe_id, sort_order: sort_order ?? 0, created_at, edit_revision };
    if (!await queueInsert(payload, undoData.entry, userId)) {
      showToast(t(QUEUE_ERROR));
      return;
    }
    clearTimeout(undoData.timer);
    setUndoData(null);
  }

  // Inserts `sourceDay`'s entries into the current date. Reused by "Ayer"
  // (sourceDay = date-1) and "Pegar" (sourceDay = copiedDay). Water is not copied:
  // it is logged with the day's glasses.
  async function copyEntriesFrom(sourceDay) {
    const { data, error } = await supabase.from('entry_nutrients').select('*').eq('day', sourceDay).order('sort_order').order('created_at');
    const cached = data ?? cachedEntryDay(sourceDay, userId);
    if (error && !cached) {
      showToast(t('Abre el día de origen con conexión antes de copiarlo.'));
      return;
    }
    const toCopy = applyOutbox(cached || [], sourceDay, outboxOps(), userId).filter((entry) => !isWaterEntry(entry, prefs.water_food_id));
    if (!toCopy.length) {
      showToast(t('Ese día no tiene registros.'));
      return;
    }
    const items = toCopy.map(({ meal_label_id, food_id, recipe_id, grams, ...meta }, sort_order) => {
      const payload = { id: crypto.randomUUID(), meal_label_id, food_id, recipe_id, grams, day: date, sort_order, created_at: new Date().toISOString() };
      return { payload, row: { ...meta, ...payload, edit_revision: null } };
    });
    if (!await queueInsertMany(items, userId)) { showToast(t(QUEUE_ERROR)); return; }
    showToast(t('%n registros copiados.').replace('%n', items.length));
  }

  function handleCopyDay() {
    setCopiedDay(date);
    localStorage.setItem('nutri.today.copiedDay', date);
    showToast(t('Día copiado.'));
  }

  // Meal templates (MFP's "Meals"): a set of foods saved under a name in
  // prefs.data.meal_templates (no migration) and reinsertable on any date.
  // Water is not included (foodEntries already excludes it).
  async function saveTemplate(name) {
    const nm = name.trim();
    if (!nm) return false;
    const items = foodEntries.map((e) => ({
      meal_label_id: e.meal_label_id ?? null,
      food_id: e.food_id ?? null,
      recipe_id: e.recipe_id ?? null,
      grams: Number(e.grams),
    }));
    if (!items.length) {
      showToast(t('Este día no tiene alimentos.'));
      return false;
    }
    const previous = prefs.meal_templates || [];
    const next = [...previous, { id: crypto.randomUUID(), name: nm, items }];
    if (!await savePrefs({ meal_templates: next })) {
      setPrefs((current) => ({ ...current, meal_templates: previous }));
      showToast(t('Error al guardar.'));
      return false;
    }
    showToast(t('Plantilla guardada.'));
    return true;
  }

  async function deleteTemplate(id) {
    const prevList = prefs.meal_templates || [];
    if (!await savePrefs({ meal_templates: prevList.filter((tp) => tp.id !== id) })) {
      setPrefs(current => ({ ...current, meal_templates: prevList }));
      showToast(t('Error al guardar.'));
      return;
    }
    setUndoTpl((prev) => {
      if (prev?.timer) clearTimeout(prev.timer);
      const timer = setTimeout(() => setUndoTpl(null), 5000);
      return { list: prevList, timer };
    });
  }

  // The template lives in a prefs array: undo = rewrite the previous array.
  async function undoDeleteTemplate() {
    if (!undoTpl) return;
    clearTimeout(undoTpl.timer);
    const { list } = undoTpl;
    setUndoTpl(null);
    await savePrefs({ meal_templates: list });
  }

  // Inserts the template on the current date. Filters out items whose food/recipe no
  // longer exists (a single SELECT per type): a deleted id would break the entire
  // insert via the FK, so they are discarded and the count is reported.
  async function addTemplate(tpl) {
    const foodIds = tpl.items.filter((item) => item.food_id).map((item) => item.food_id);
    const recipeIds = tpl.items.filter((item) => item.recipe_id).map((item) => item.recipe_id);
    const { foods: cachedFoods, recipes: cachedRecipes, complete } = getCatalogSnapshot();
    const [foodResult, recipeResult] = await Promise.all([
      foodIds.length ? supabase.from('foods').select('id,name,kcal,protein_g,carbs_g,fat_g,micros,brand').in('id', foodIds) : { data: [] },
      recipeIds.length ? supabase.from('recipes').select('id,name').in('id', recipeIds) : { data: [] },
    ]);
    if (!complete && (foodResult.error || recipeResult.error)) {
      showToast(t('Descarga el catálogo con conexión antes de usar esta plantilla.'));
      return;
    }
    const foods = foodResult.data ?? cachedFoods.filter(row => foodIds.includes(row.id));
    const recipes = recipeResult.data ?? cachedRecipes.filter(row => recipeIds.includes(row.id));
    const byFood = new Map(foods.filter(row => row.id !== prefs.water_food_id && !isWaterSentinel(row)).map(row => [row.id, row]));
    const byRecipe = new Map(recipes.map(row => [row.id, { ...cachedRecipes.find(meta => meta.id === row.id), ...row }]));
    const items = tpl.items.flatMap((row, sort_order) => {
      const meta = row.food_id ? byFood.get(row.food_id) : byRecipe.get(row.recipe_id);
      if (!meta) return [];
      const payload = { id: crypto.randomUUID(), day: date, sort_order, created_at: new Date().toISOString(),
        food_id: row.food_id ?? null, recipe_id: row.recipe_id ?? null, meal_label_id: row.meal_label_id ?? null, grams: row.grams };
      return [{ payload, row: { ...entryNutrients(payload, meta, { item: meta.name, brand: meta.brand }), sort_order } }];
    });
    if (!items.length) { showToast(t('Las comidas de esta plantilla ya no existen.')); return; }
    if (!await queueInsertMany(items, userId)) { showToast(t(QUEUE_ERROR)); return; }
    const dropped = tpl.items.length - items.length;
    showToast(dropped ? t('%n añadidos · %m omitidos').replace('%n', items.length).replace('%m', dropped)
      : t('%n registros copiados.').replace('%n', items.length));
    setTemplatesOpen(false);
  }

  // Deletes the day's foods (not water, which is tracked by glasses). Destructive
  // and irreversible: confirms first with ConfirmSheet.
  function handleDeleteDay() {
    if (!foodEntries.length) {
      showToast(t(deletingDay ? 'El borrado del día está pendiente de sincronización.' : 'Este día no tiene alimentos.'));
      return;
    }
    setConfirmingDeleteDay(true);
  }

  async function doDeleteDay() {
    setConfirmingDeleteDay(false);
    if (!await queueDeleteDay(date, foodEntries.map((entry) => entry.id), userId)) {
      showToast(t(QUEUE_ERROR));
      return;
    }
    if (editing && foodEntries.some((entry) => entry.id === editing.id)) setEditing(null);
  }

  // Publishes Ayer/Copiar/Pegar in the layout's "Más opciones" button (App.jsx).
  // "Ayer" only when the date is today; "Pegar" only with a copied day.
  useEffect(() => {
    const actions = [];
    if (date === todayISO()) {
      actions.push({ key: 'ayer', label: t('Ayer'), icon: History, onClick: () => copyEntriesFrom(addDaysISO(date, -1)) });
    }
    actions.push({ key: 'copiar', label: t('Copiar'), icon: Copy, onClick: handleCopyDay });
    if (copiedDay) {
      actions.push({
        key: 'pegar',
        label: t('Pegar %n').replace('%n', new Date(copiedDay + 'T00:00').toLocaleDateString(locale(), { day: 'numeric', month: 'short' })),
        icon: ClipboardPaste,
        onClick: () => copyEntriesFrom(copiedDay),
      });
    }
    actions.push({ key: 'plantillas', label: t('Plantillas'), icon: Bookmark, onClick: () => setTemplatesOpen(true) });
    actions.push({ key: 'importar', label: t('Importar'), icon: Upload, onClick: () => setImporting(true) });
    actions.push({ key: 'borrar', label: t('Borrar día'), icon: Trash2, onClick: handleDeleteDay });
    setSectionMenu(actions);
    return () => setSectionMenu([]);
  // The handlers are rebuilt every render; the menu depends on the data it shows, not on their identity.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [date, copiedDay, prefs.water_food_id, entries, entriesDate, pendingOps, userId, lang]);

  // "Guardar y registrar" from Alimentos: /  arrives with state.logFood, preselecting
  // it in the add-entry form (rail on lg+, sheet on <lg). Read once at mount, then
  // clear the history state so a refresh does not reopen it.
  useEffect(() => {
    const state = location.state;
    if (!state?.logFood) return;
    // Mount-only: consumes once the navigation state from "Guardar y registrar" and then clears it.
    // eslint-disable-next-line react-hooks/set-state-in-effect
    if (state.date) setDate(state.date);
    setLogItem({ id: state.logFood.id, name: state.logFood.name, type: 'food' });
    if (isLg) {
      setQuickAddInitialLabel(state.labelId ?? null);
      setQuickAddKey((k) => k + 1);
    } else {
      setAdding({ labelId: state.labelId ?? null });
    }
    window.history.replaceState({}, '');
  // Mount-only, as above: re-running on isLg/location.state would reopen the form.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // Section "+": on lg+ it does not open the sheet (replaced by the inline quick-add),
  // it only prefills its label and remounts the form (focus via autoFocus); on <lg
  // it keeps the current sheet.
  function handleSectionAdd(labelId) {
    if (isLg) {
      setQuickAddInitialLabel(labelId);
      setQuickAddKey((k) => k + 1);
    } else {
      setAdding({ labelId });
    }
  }
  useSectionAdd('/', () => handleSectionAdd(null), !adding && !editing && !importing);

  // Owner-filtered: another account's unsynced ops stay queued but never render here.
  const dayEntries = useMemo(
    () => applyOutbox(entriesDate === date ? entries : cachedEntryDay(date, userId) ?? [], date, pendingOps, userId),
    [entries, entriesDate, date, pendingOps, userId],
  );
  const frequentDayEntries = dayEntries;
  const waterEntries = dayEntries.filter((e) => isWaterEntry(e, prefs.water_food_id));
  const foodEntries = dayEntries.filter((e) => !isWaterEntry(e, prefs.water_food_id));
  const duplicateEntryIds = useMemo(() => potentialDuplicateEntryIds(dayEntries, prefs.water_food_id), [dayEntries, prefs.water_food_id]);
  const deletingDay = pendingOps.some((op) => op.op === 'delete-many' && op.day === date && op.owner === userId);
  const waterMl = waterEntries.reduce((s, e) => s + Number(e.grams), 0); // density 1: grams = ml

  // Config of the active layout and of the mini (the fixed mini-summary shares it).
  // Totals are summed once for the union of the keys in use; sodium is
  // always included (medical rule) and the base keys come for free.
  const activeView = VIEW_CYCLE.includes(prefs.today_view) ? prefs.today_view : 'estado';
  const viewCfg = cardCfg(prefs, activeView);
  const miniCfg = cardCfg(prefs, 'mini');
  const totalKeys = [...new Set([...BASE_ITEMS, ...viewCfg.items, ...miniCfg.items])];
  const displayTotals = todayNutrients(totalKeys, foodEntries, waterEntries, preview);

  const { target, expiredUntil } = targetResolution(targets, date);
  const expiredReference = expiredUntil
    ? t('Referencia vencida. Último día de vigencia %n.').replace('%n', expiredUntil)
    : null;

  // The sheet's live difference keeps configured order; the fixed mini-summary
  // and the main card retain their own renderers and semantics.
  const hasPreviewFood = preview != null;
  const hasSummaryFood = foodEntries.length > 0 || hasPreviewFood;
  const lowSummarySodium = displayTotals.__coverage?.sodio_mg !== 'unknown' && sodiumIsLow(displayTotals.sodio_mg, hasSummaryFood);
  const summaryKeys = [...miniCfg.items];
  if (lowSummarySodium && !summaryKeys.includes('sodio_mg')) summaryKeys.push('sodio_mg');
  const summaryStates = target && hasSummaryFood ? summaryKeys.map((key) => {
    const state = itemState(key, displayTotals, target, hasSummaryFood);
    if (!state) return null;
    const bound = state.bound || impliedBounds(key, state.tgt, state.goal);
    if (!state.coupled && bound.min == null && bound.max == null) return null;
    const difference = state.coverage !== 'complete' ? null : bound.min != null && state.value < bound.min ? state.value - bound.min
      : bound.max != null && state.value > bound.max ? state.value - bound.max : 0;
    const label = { kcal: 'Energía', protein_g: 'Proteína', carbs_g: 'Carbohidratos', fat_g: 'Grasa' }[key] || state.meta.label;
    return { ...state, difference, label };
  }).filter(Boolean) : [];
  const daySummaryStrip = (
    <div>
      <p className="mb-2 text-[11px] uppercase tracking-wide text-text-3">{t('Hoy')} · {t('Diferencia en vivo')}</p>
      {expiredReference ? <p className="text-sm text-text-2">{expiredReference}</p>
        : !hasSummaryFood ? <p className="text-sm text-text-2">{t('Sin registros')}</p>
        : !target || summaryStates.length === 0 ? <p className="text-sm text-text-2">{t('Sin objetivos')}</p>
          : <div className="grid grid-cols-2 rounded-xl bg-surface-2 px-3 py-1">
              {summaryStates.map((state, index) => {
                const partial = state.coverage === 'partial';
                const amount = partial ? state.value : state.difference;
                return (
                  <div key={state.meta.key} className={`min-w-0 py-2.5 ${index % 2 ? 'border-l border-border pl-3' : 'pr-3'} ${index > 1 ? 'border-t border-border' : ''}`}>
                    <span className="block text-xs leading-tight text-text-3">{t(state.label)}</span>
                    {state.coupled ? <span className={`block mt-1 text-sm ${state.color}`}>{t('Según energía')}</span>
                      : <>
                          <span className={`block mt-1 font-mono tabular-nums text-lg leading-tight whitespace-nowrap ${state.color}`}>
                            {amount == null ? t('Sin dato') : <>{!partial && amount > 0 ? '+' : ''}{round(amount, state.meta.decimals)} <span className="text-xs">{state.meta.unit}</span></>}
                          </span>
                          {partial && amount != null && <span className="block text-xs text-text-3">{t('Parcial')}</span>}
                        </>}
                  </div>
                );
              })}
            </div>}
    </div>
  );

  const groups = groupByLabel(foodEntries, labels, activeEntry != null);

  return (
    <div className="px-4 pt-4 pb-20 grid grid-cols-1 gap-4 lg:gap-x-6 lg:grid-cols-[1fr_320px] lg:grid-rows-[auto_auto_auto_1fr] lg:items-start">
      {importing && (
        <Suspense fallback={null}>
          <ImportSheet
            kind="entries"
            onClose={() => setImporting(false)}
            onDone={(n) => { setImporting(false); showToast(t('%n registros importados.').replace('%n', n)); loadDay(true); }}
          />
        </Suspense>
      )}
      <div className="flex items-center justify-between lg:col-start-1">
        <button onClick={() => setDate(addDaysISO(date, -1))} className="w-11 h-11 grid place-items-center press" aria-label={t('Día anterior')}>
          <ChevronLeft size={22} />
        </button>
        <div className="relative flex-1 flex items-center justify-center min-h-[44px]">
          <input
            type="date"
            value={date}
            onChange={(e) => e.target.value && setDate(e.target.value)}
            onClick={openDatePicker}
            className="absolute inset-0 w-full opacity-0 cursor-pointer"
            aria-label={t('Elegir fecha')}
          />
          <span className="pointer-events-none font-display text-lg">
            {date === todayISO()
              ? t('Hoy')
              : new Date(date + 'T00:00').toLocaleDateString(locale(), { weekday: 'short', day: 'numeric', month: 'short' })}
          </span>
        </div>
        <button onClick={() => setDate(addDaysISO(date, 1))} className="w-11 h-11 grid place-items-center press" aria-label={t('Día siguiente')}>
          <ChevronRight size={22} />
        </button>
      </div>

      {deletingDay && <p className="text-sm text-warn lg:col-start-1" role="status">{t('El borrado del día está pendiente de sincronización.')}</p>}

      {/* Inline quick-add: lg+ only, replaces the FAB+sheet flow. */}
      <div className="hidden lg:block lg:col-start-1">
        <div className="rounded-2xl bg-surface border border-border p-4">
          <AddEntryForm
            key={quickAddKey}
            date={date}
            userId={userId}
            dayEntries={frequentDayEntries}
            dayEntriesReady={entriesDate === date}
            labels={labels}
            waterFoodId={prefs.water_food_id}
            initialLabelId={quickAddInitialLabel}
            initialItem={logItem}
            inputRef={quickAddInputRef}
            autoFocus={quickAddKey > 0}
            onPreview={setPreview}
            onAdded={(labelId) => {
              setQuickAddKey((k) => k + 1);
              setQuickAddInitialLabel(labelId);
              setLogItem(null);
              scrollToSection(labelId);
            }}
          />
        </div>
      </div>

      <MiniSummary
        visible={miniVisible}
        top={miniTop}
        cfg={miniCfg}
        totals={displayTotals}
        target={target}
        hasFood={hasSummaryFood}
        onTap={scrollToSummary}
      />

      <div className="lg:hidden flex flex-col gap-4" ref={summaryCardRef}>
        <SummaryCard
          view={activeView}
          cfg={viewCfg}
          onToggleView={toggleTodayView}
          onConfig={() => setCardConfigOpen(true)}
          totals={displayTotals}
          target={target}
          hasFood={hasSummaryFood}
        />
      </div>

      {expiredReference ? (
        <p role="status" className="rounded-2xl bg-surface border border-border p-4 text-sm text-text-2 lg:col-start-1">
          {expiredReference}
        </p>
      ) : ruleResult && (
        <div className="rounded-2xl bg-surface border border-border p-4 flex items-start justify-between gap-3 lg:col-start-1">
          <div className="min-w-0">
            <p className="text-[13.5px] font-medium" style={{ margin: 0 }}>{t('Regla de fase')}</p>
            <p className="text-[12.5px] text-text-2 mt-0.5" style={{ margin: 0 }}>{ruleResult.why.text}</p>
          </div>
          <p className="text-xs text-text-2">{t('Propuesta pendiente de revisión en el plan maestro. Los objetivos no se modifican automáticamente.')}</p>
        </div>
      )}

      {/* Right rail (lg+): sticky, shows the day's summary or the active entry's editor. */}
      {/* The rail spans col-1's 4 rows (grid-rows-[auto_auto_auto_1fr] on the container).
          Without those explicit rows, `1/-1` collapses to span-1 and inflates row 1 with the
          rail's height (gap in col-1). The 1fr row absorbs the rail's overflow at the bottom. */}
      <div className="flex flex-col gap-4 lg:col-start-2 lg:row-start-1 lg:[grid-row:1/-1] lg:sticky lg:top-6 lg:self-start lg:max-h-[calc(100dvh-3rem)] lg:overflow-y-auto">
        {/* Day summary: always present in the rail (lg). While editing it stays pinned
            above the editor (sticky within the scrollable rail) so the totals/targets
            are not lost while adjusting an amount. Its own bg to cover the
            editor scrolling underneath. */}
        <div className="hidden lg:block lg:sticky lg:top-0 lg:z-10 bg-bg rounded-2xl">
          <SummaryCard
            view={activeView}
            cfg={viewCfg}
            onToggleView={toggleTodayView}
            onConfig={() => setCardConfigOpen(true)}
            totals={displayTotals}
            target={target}
            hasFood={hasSummaryFood}
          />
        </div>


        {isLg && editing ? (
          <div key={editing.id} className="reveal-in rounded-2xl bg-surface border border-border p-4 flex flex-col gap-4">
            <div className="flex items-center justify-between">
              <h2 className="font-display text-lg">{editing.item}{editing.brand && <span className="text-text-3 text-sm font-normal ml-1.5">{editing.brand}</span>}</h2>
              <button onClick={() => setEditing(null)} className="p-2 -mr-2 press" aria-label={t('Cerrar')}>
                <X size={20} />
              </button>
            </div>
            <EditEntryForm
              userId={userId}
              entry={editing}
              labels={labels}
              favMicros={prefs.fav_micros || []}
              onPreview={setPreview}
              onDelete={async () => {
                if (await deleteEntry(editing)) setEditing(null);
              }}
              onSaved={() => setEditing(null)}
            />
          </div>
        ) : (
          <WaterCard
            waterMl={waterMl}
            goalMl={Number(target?.micros?.agua_ml) || 0}
            bounds={target?.bounds?.agua_ml}
            glassMl={prefs.water_glass_ml}
            onGlass={() => addWater(prefs.water_glass_ml)}
            onUndo={undoWater}
            onCustom={addWater}
            onSettings={() => setWaterSettingsOpen(true)}
          />
        )}
      </div>

      {loading && (
        <div className="flex flex-col gap-2 lg:col-start-1">
          {[0, 1].map((i) => (
            <div key={i} className="h-14 rounded-2xl bg-surface animate-pulse" />
          ))}
        </div>
      )}

      {!loading && entries.length === 0 && labels.length === 0 && (
        <p className="text-text-2 text-center py-6 lg:col-start-1">{t('Sin registros este día')}</p>
      )}

      {!loading && (
        <div className="flex flex-col gap-4 lg:col-start-1">
          <DndContext
            sensors={sensors}
            collisionDetection={collisionDetectionStrategy}
            onDragStart={handleDragStart}
            onDragOver={handleDragOver}
            onDragEnd={handleDragEnd}
            onDragCancel={handleDragCancel}
          >
            <SortableContext items={labels.map((l) => `section-${l.id}`)} strategy={verticalListSortingStrategy}>
              {groups.map((g) =>
                g.id != null ? (
                  <SortableSection
                    key={g.id}
                    group={g}
                    isOver={dragOverSection === g.id}
                    duplicateEntryIds={duplicateEntryIds}
                    dimmed={draggingSection != null && draggingSection !== g.id}
                    editingId={editing?.id}
                    collapsed={collapsed.has(String(g.id))}
                    onToggle={() => toggleCollapsed(String(g.id))}
                    onAdd={() => handleSectionAdd(g.id)}
                    onEditEntry={setEditing}
                    onDeleteEntry={deleteEntry}
                  />
                ) : (
                  <DropOnlySection
                    key="none"
                    group={g}
                    isOver={dragOverSection === 'none'}
                    duplicateEntryIds={duplicateEntryIds}
                    dimmed={draggingSection != null}
                    editingId={editing?.id}
                    collapsed={collapsed.has('none')}
                    onToggle={() => toggleCollapsed('none')}
                    onEditEntry={setEditing}
                    onDeleteEntry={deleteEntry}
                  />
                )
              )}
            </SortableContext>
            <DragOverlay>
              {activeEntry && (
                <div className="rounded-2xl bg-surface border border-border p-3 flex justify-between items-center gap-3 shadow-lg scale-[1.02]">
                  <CardBody entry={activeEntry} possibleDuplicate={duplicateEntryIds.has(activeEntry.id)} />
                </div>
              )}
            </DragOverlay>
          </DndContext>
        </div>
      )}

      {confirmingDeleteDay && (
        <ConfirmSheet
          title={t('Borrar día')}
          body={t('¿Borrar los %n registros de alimentos de este día? No se puede deshacer.').replace(
            '%n',
            foodEntries.length
          )}
          confirmLabel={t('Borrar día')}
          onConfirm={doDeleteDay}
          onClose={() => setConfirmingDeleteDay(false)}
        />
      )}

      {templatesOpen && (
        <MealTemplatesSheet
          templates={prefs.meal_templates || []}
          canSave={foodEntries.length > 0}
          onSave={saveTemplate}
          onAdd={addTemplate}
          onDelete={deleteTemplate}
          onClose={() => setTemplatesOpen(false)}
          undo={!!undoTpl}
          onUndo={undoDeleteTemplate}
        />
      )}

      {cardConfigOpen && (
        <SummaryConfigSheet
          view={activeView}
          prefs={prefs}
          onPatch={(view, patch) => saveCardCfg(view, patch)}
          onSync={(on) => setCardSync(on, activeView)}
          onClose={() => setCardConfigOpen(false)}
        />
      )}

      {waterSettingsOpen && (
        <WaterSettingsSheet
          glassMl={prefs.water_glass_ml}
          onClose={() => setWaterSettingsOpen(false)}
          onSave={async (ml) => {
            const previous = prefs.water_glass_ml;
            const saved = await savePrefs({ water_glass_ml: ml });
            if (saved) setWaterSettingsOpen(false);
            else setPrefs((current) => ({ ...current, water_glass_ml: previous }));
            return saved;
          }}
        />
      )}

      {adding && (
        <AddEntrySheet
          date={date}
          userId={userId}
          dayEntries={frequentDayEntries}
          dayEntriesReady={entriesDate === date}
          labels={labels}
          waterFoodId={prefs.water_food_id}
          initialLabelId={adding.labelId}
          initialItem={logItem}
          subheader={daySummaryStrip}
          onPreview={setPreview}
          onClose={() => { setAdding(null); setLogItem(null); }}
          onAdded={(labelId) => {
            setAdding(null);
            setLogItem(null);
            scrollToSection(labelId);
          }}
        />
      )}

      {editing && !isLg && (
        <EditEntrySheet
          userId={userId}
          entry={editing}
          labels={labels}
          favMicros={prefs.fav_micros || []}
          subheader={daySummaryStrip}
          onPreview={setPreview}
          onClose={() => setEditing(null)}
          onDelete={async () => {
            if (await deleteEntry(editing)) setEditing(null);
          }}
          onSaved={() => setEditing(null)}
        />
      )}

      {undoData && (
        <div
          role="status"
          aria-live="polite"
          className="fixed bottom-24 left-4 right-4 mx-auto max-w-sm rounded-xl bg-surface-3 border border-border px-4 py-3 flex items-center justify-between gap-3 lg:left-auto lg:right-6 lg:bottom-6"
        >
          <span className="text-sm">{toast === t(QUEUE_ERROR) ? toast : t('Registro borrado')}</span>
          <button
            onClick={handleUndo}
            className="min-h-[44px] px-3 text-accent font-medium press"
          >
            {t('Deshacer')}
          </button>
        </div>
      )}

      {undoTpl && !templatesOpen && <UndoToast message={t('Plantilla borrada')} onUndo={undoDeleteTemplate} />}

      {!undoData && !undoTpl && toast && (
        <div role="status" aria-live="polite" className="fixed bottom-24 left-4 right-4 mx-auto max-w-sm rounded-xl bg-surface-3 border border-border px-4 py-3 text-center text-sm lg:left-auto lg:right-6 lg:bottom-6">
          {toast}
        </div>
      )}
    </div>
  );
}

// While dragging a section it must only collide with other sections (otherwise,
// closestCorners would resolve `over` to an inner card and the reorder would fail).
// A card can overlap a different section from the pointer, especially when the
// page scrolls during the drag. Prefer actual destinations under the pointer.
function collisionDetectionStrategy(args) {
  if (args.active?.data?.current?.type === 'section') {
    return closestCenter({
      ...args,
      droppableContainers: args.droppableContainers.filter((c) => String(c.id).startsWith('section-')),
    });
  }
  if (!args.pointerCoordinates) return closestCorners(args);
  const hits = pointerWithin(args);
  const card = hits.find(({ id }) => String(id).startsWith('card-'));
  return card ? [card] : hits;
}

// One section per label (even if empty), in the order of `labels`
// (they already come by sort_order); "Sin etiqueta" at the end if it has items, or while
// a card is being dragged (so it can be dropped there to remove its label).
function groupByLabel(entries, labels, showEmptyNone) {
  const groups = labels.map((l) => ({ id: l.id, name: l.name, items: [] }));
  const byId = new Map(groups.map((g) => [g.id, g]));
  const none = { id: null, name: t('Sin etiqueta'), items: [] };
  for (const e of entries) {
    (byId.get(e.meal_label_id) ?? none).items.push(e);
  }
  return none.items.length > 0 || showEmptyNone ? [...groups, none] : groups;
}

const SECTION_TOTALS = [...TODAY_MACROS, 'sodio_mg', 'potasio_mg', 'magnesio_mg'];

function SectionMacro({ amount, coverage, label, color, decimals, unit }) {
  const partial = coverage === 'partial';
  const value = amount == null ? null : round(amount, decimals);
  const spoken = [label, value == null ? t('Sin dato') : String(value), partial && t('Datos parciales')].filter(Boolean).join(', ');
  return (
    <span className={coverage === 'complete' ? color : 'text-text-3'} title={spoken}>
      <span aria-hidden="true">
        {!unit && `${label} `}{value ?? '—'}{partial && ' ⚠'}
        {unit && <span className="text-xs font-normal text-text-2 ml-0.5">{unit}</span>}
      </span>
      <span className="sr-only">{spoken}</span>
    </span>
  );
}

// Summary bar = level 1 (section total): neutral background; with entries, the
// title and border switch to lime (a discreet recolor that distinguishes it from an
// empty section). Colored macros + micros (Na/K/Mg, lg only) and large kcal on the right.
// Clicking the left zone collapses/expands. `dragProps` = dnd-kit listeners
// (a 150 ms long-press on the bar drags the section; "+" does stopPropagation).
function SectionBar({ name, items, isOver, collapsed, onToggle, onAdd, dragProps, dragging }) {
  const tot = todayNutrients(SECTION_TOTALS, items);
  const has = items.length > 0;
  const label = (
    <>
      <span className={`flex items-center gap-1 text-[11px] uppercase tracking-wider font-semibold ${has ? 'text-accent' : 'text-text-2'}`}>
        {has && <ChevronDown size={13} className={`transition-transform motion-reduce:transition-none ${collapsed ? '-rotate-90' : ''}`} />}
        {name}
      </span>
      {has && (
        <span className="mt-0.5 text-[13px] font-mono tabular-nums font-medium flex flex-wrap items-center gap-x-2.5 gap-y-0.5">
          {TODAY_MACROS.slice(1).map((key) => (
            <SectionMacro key={key} amount={tot[key]} coverage={tot.__coverage[key]}
              label={shortLabel(key)} color={MACRO_META[key].color} decimals={1} />
          ))}
          {tot.sodio_mg > 0 && <span className="hidden lg:inline text-text-3">Na {round(tot.sodio_mg, 0)}</span>}
          {tot.potasio_mg > 0 && <span className="hidden lg:inline text-text-3">K {round(tot.potasio_mg, 0)}</span>}
          {tot.magnesio_mg > 0 && <span className="hidden lg:inline text-text-3">Mg {round(tot.magnesio_mg, 0)}</span>}
        </span>
      )}
    </>
  );
  return (
    <div
      {...dragProps}
      className={`flex items-center justify-between gap-2 rounded-xl border bg-surface-2 px-3 py-2.5 min-h-[44px] transition-colors ${dragging ? 'cursor-grabbing' : ''}`}
      style={{
        borderColor: dragging
          ? 'color-mix(in srgb, var(--accent) 70%, transparent)'
          : isOver
          ? 'color-mix(in srgb, var(--accent) 55%, transparent)'
          : has
          ? 'color-mix(in srgb, var(--accent) 40%, transparent)'
          : 'var(--border)',
      }}
    >
      {has ? (
        <button
          type="button"
          onClick={onToggle}
          aria-expanded={!collapsed}
          aria-label={`${collapsed ? t('Expandir') : t('Contraer')} ${name}`}
          className="min-w-0 flex-1 flex flex-col text-left"
        >
          {label}
        </button>
      ) : (
        <div className="min-w-0 flex-1 flex flex-col">{label}</div>
      )}
      <div className="flex items-center gap-1 flex-none -mr-1">
        {has && (
          <span className="font-mono tabular-nums text-xl font-semibold text-text leading-none">
            <SectionMacro amount={tot.kcal} coverage={tot.__coverage.kcal} label={t('Energía')} color="text-text" decimals={0} unit="kcal" />
          </span>
        )}
        {onAdd && (
          <button
            onClick={onAdd}
            onMouseDown={(ev) => ev.stopPropagation()}
            onTouchStart={(ev) => ev.stopPropagation()}
            className="p-2.5 text-accent press"
            aria-label={t('Añadir a %n').replace('%n', name)}
          >
            <Plus size={20} />
          </button>
        )}
      </div>
    </div>
  );
}

// Section for a real label: reorderable (long-press on its bar) and droppable
// (cards from other sections). While dragging it "lifts" like a slab: the outer node only
// translates (dnd-kit overrides its transition, so scale/rotate there would jump); the inner
// one animates scale, tilt, accent halo and shadow. The other sections are dimmed (`dimmed`).
function SortableSection({ group: g, isOver, dimmed, editingId, duplicateEntryIds, collapsed, onToggle, onAdd, onEditEntry, onDeleteEntry }) {
  const { listeners, setNodeRef, transform, transition, isDragging } = useSortable({
    id: `section-${g.id}`,
    data: { type: 'section', labelId: g.id },
  });
  const style = {
    transform: transform ? `translate3d(${transform.x}px, ${transform.y}px, 0)` : undefined,
    transition,
    ...(isDragging ? { position: 'relative', zIndex: 20 } : null),
  };

  return (
    <div ref={setNodeRef} style={style} id={`sec-${g.id}`}>
      <div
        className={`flex flex-col gap-2 rounded-2xl transition-[transform,opacity,box-shadow] duration-200 ease-out motion-reduce:transition-none ${
          isDragging ? 'scale-[1.015] -rotate-[0.4deg]' : dimmed ? 'opacity-40 scale-[0.99]' : ''
        }`}
        style={
          isDragging
            ? {
                boxShadow:
                  '0 22px 48px -18px rgba(0,0,0,.65), 0 0 0 1px color-mix(in srgb, var(--accent) 45%, transparent), 0 0 22px -6px color-mix(in srgb, var(--accent) 35%, transparent)',
              }
            : undefined
        }
      >
        <SectionBar
          name={g.name}
          items={g.items}
          isOver={isOver}
          collapsed={collapsed}
          onToggle={onToggle}
          onAdd={onAdd}
          dragProps={listeners}
          dragging={isDragging}
        />
        {!collapsed && (
          <SortableContext items={g.items.map((e) => `card-${e.id}`)} strategy={verticalListSortingStrategy}>
            {g.items.map((e) => (
              <SwipeCard key={e.id} entry={e} labelId={g.id} editing={e.id === editingId} possibleDuplicate={duplicateEntryIds.has(e.id)} onEdit={() => onEditEntry(e)} onDelete={() => onDeleteEntry(e)} />
            ))}
          </SortableContext>
        )}
      </div>
    </div>
  );
}

// "Sin etiqueta": the section is not reorderable, but its cards are; droppable for cross-section moves.
function DropOnlySection({ group: g, isOver, dimmed, editingId, duplicateEntryIds, collapsed, onToggle, onEditEntry, onDeleteEntry }) {
  const { setNodeRef } = useDroppable({ id: 'section-none', data: { type: 'section', labelId: null } });
  return (
    <div
      ref={setNodeRef}
      id="sec-none"
      className={`flex flex-col gap-2 rounded-2xl transition-[transform,opacity] duration-200 ease-out motion-reduce:transition-none ${dimmed ? 'opacity-40 scale-[0.99]' : ''}`}
    >
      <SectionBar name={g.name} items={g.items} isOver={isOver} collapsed={collapsed} onToggle={onToggle} />
      {!collapsed && (
        <SortableContext items={g.items.map((e) => `card-${e.id}`)} strategy={verticalListSortingStrategy}>
          {g.items.map((e) => (
            <SwipeCard key={e.id} entry={e} labelId={g.id} editing={e.id === editingId} possibleDuplicate={duplicateEntryIds.has(e.id)} onEdit={() => onEditEntry(e)} onDelete={() => onDeleteEntry(e)} />
          ))}
        </SortableContext>
      )}
    </div>
  );
}

// Intake card: tap → edit, immediate horizontal drag → swipe (delete),
// 150 ms long-press without moving → drag between sections (dnd-kit). The swipe lives in
// SwipeToDelete (shared with Objetivos); its movement threshold (8 px) matches
// dnd-kit's tolerance so both gestures "auto-cancel" each other consistently.
// On lg+ with a pointer (hover/focus-within), ✎/✕ icons appear on the right — a separate
// layer (not inside the swipe's <button>: nesting <button> breaks the HTML).
function SwipeCard({ entry: e, labelId, editing, possibleDuplicate, onEdit, onDelete }) {
  const { attributes, listeners, setNodeRef, transform, transition, isDragging } = useSortable({
    id: `card-${e.id}`,
    data: { type: 'card', entryId: e.id, labelId },
  });
  // Sortable's transform → the neighboring cards "make room". The active card is
  // rendered by the DragOverlay, so we do not move it here (!isDragging).
  const style = transform && !isDragging ? { transform: `translate3d(${transform.x}px, ${transform.y}px, 0)`, transition } : undefined;
  return (
    <div style={style} className="relative group rounded-2xl">
      {editing && <span aria-hidden className="absolute left-0 top-2 bottom-2 w-1 rounded-full bg-accent" />}
      <SwipeToDelete
        onDelete={onDelete}
        onTap={onEdit}
        dragDisabled={isDragging}
        dragListeners={listeners}
        nodeRef={setNodeRef}
        dragAttributes={attributes}
        className={`${editing ? 'bg-surface-2' : 'bg-surface'} border border-border p-3 flex justify-between items-center gap-3 ${isDragging ? 'opacity-30' : ''}`}
      >
        <CardBody entry={e} possibleDuplicate={possibleDuplicate} />
      </SwipeToDelete>
      <div className="hidden lg:group-hover:flex lg:group-focus-within:flex absolute right-3 top-1/2 -translate-y-1/2 gap-1 bg-surface rounded-lg">
        <button
          onPointerDown={(ev) => ev.stopPropagation()}
          onClick={(ev) => {
            ev.stopPropagation();
            onEdit();
          }}
          className="p-1.5 text-text-2 hover:text-accent"
          aria-label={t('Editar')}
        >
          <Pencil size={16} />
        </button>
        <button
          onPointerDown={(ev) => ev.stopPropagation()}
          onClick={(ev) => {
            ev.stopPropagation();
            onDelete();
          }}
          className="p-1.5 text-text-2 hover:text-danger"
          aria-label={t('Borrar')}
        >
          <Trash2 size={16} />
        </button>
      </div>
    </div>
  );
}

// Inner content of a card, shared between SwipeCard and the DragOverlay ghost.
function CardBody({ entry: e, possibleDuplicate }) {
  const minerals = [
    { key: 'sodio_mg', symbol: 'Na', name: 'Sodio', threshold: SODIUM_HIGH_MG, warning: 'Alto en sodio', tone: 'bg-[color-mix(in_srgb,var(--danger)_6%,var(--surface))] text-danger' },
    { key: 'potasio_mg', symbol: 'K', name: 'Potasio', threshold: POTASSIUM_HIGH_MG, warning: 'Alto en potasio', tone: 'bg-[color-mix(in_srgb,var(--warn)_6%,var(--surface))] text-warn' },
    { key: 'magnesio_mg', symbol: 'Mg', name: 'Magnesio', desktop: true },
  ];
  return (
    <>
      <div className="min-w-0">
        <p className="font-medium">{e.item}{e.brand && <span className="text-text-3 text-sm font-normal ml-1.5">{e.brand}</span>}</p>
        <div className="text-sm font-mono tabular-nums mt-0.5 text-text-2 flex flex-wrap items-center gap-y-0.5 [&>.sep]:text-text-3 [&>.sep]:mx-1.5">
          <span>{fmtG(e.grams)}</span>
          {Number(e.protein_g) > 0 && <><span className="sep">|</span><span>P {round(Number(e.protein_g), 1)}</span></>}
          {Number(e.carbs_g) > 0 && <><span className="sep">|</span><span>C {round(Number(e.carbs_g), 1)}</span></>}
          {Number(e.fat_g) > 0 && <><span className="sep">|</span><span>{t('G')} {round(Number(e.fat_g), 1)}</span></>}
        </div>
        <div className="mt-0.5 flex flex-wrap items-center gap-x-2 gap-y-0.5 font-mono tabular-nums text-xs text-text-2">
          {minerals.map(({ key, symbol, name, threshold, warning, tone, desktop }) => {
            const value = e.micros?.[key];
            if (desktop && value == null) return null;
            const amount = value == null ? null : `${round(Number(value), 0)} mg`;
            const partial = amount != null && microCoverage(e, key) === 'partial';
            const alert = threshold != null && value != null && Number(value) >= threshold ? t(warning) : null;
            const spoken = [t(name), amount ?? t('Sin dato'), partial && t('Datos parciales'), alert].filter(Boolean).join(', ');
            return (
              <span key={key} title={spoken} className={`${desktop ? 'hidden lg:inline ' : ''}${alert ? `rounded px-1 ${tone}` : ''}`}>
                <span aria-hidden="true">{symbol} {amount ?? '—'}{partial && ' ⚠'}</span>
                <span className="sr-only">{spoken}</span>
              </span>
            );
          })}
        </div>
        {possibleDuplicate && (
          <p className="mt-1 text-xs text-text-2">{t('Posible repetición. Pueden ser porciones distintas.')}</p>
        )}
      </div>
      <div className="flex items-center gap-1.5 shrink-0">
        {e._pending && <CloudOff size={14} className="text-text-3 shrink-0" aria-label={t('Pendiente de sincronizar')} />}
        <div className="flex flex-col items-end text-text-2 leading-tight">
          {e.kcal == null && <span className="sr-only">{t('Energía')}, {t('Sin dato')}</span>}
          <span className="font-mono tabular-nums font-medium" aria-hidden={e.kcal == null}>{e.kcal ?? '—'}</span>
          <span className="text-[10px]" aria-hidden={e.kcal == null}>kcal</span>
        </div>
      </div>
    </>
  );
}

function WaterCard({ waterMl, goalMl, bounds, glassMl, onGlass, onUndo, onCustom, onSettings }) {
  const units = useUnits();
  const isUS = units === 'us';
  const [customAmount, setCustomAmount] = useState('');
  const filled = glassMl > 0 ? Math.floor(waterMl / glassMl) : 0;
  // Fraction of the glass in progress (index `filled`): partially fills that glass
  // so that sub-glass water (a manual log < one glass) IS visible.
  const frac = glassMl > 0 ? (waterMl % glassMl) / glassMl : 0;
  // ponytail: 16-glass cap in case target/glass yields an absurd number
  const end = bounds?.max ?? (goalMl > 0 ? goalMl : bounds?.min);
  const count = Math.min(Math.max(end > 0 ? Math.ceil(end / glassMl) : 3, filled + 1), 16);
  const displayWater = (ml, current = false) => isUS
    ? fmtMl(ml)
    : `${String(current && ml >= 1000 ? Math.trunc(ml / 100) / 10 : ml / 1000)}L`;
  const exactWater = (ml) => `${Math.round(ml)} ml`;
  const accessibleBounds = [
    bounds?.min != null && `mínimo ${exactWater(bounds.min)}`,
    goalMl > 0 && `meta ${exactWater(goalMl)}`,
    bounds?.max != null && `máximo ${exactWater(bounds.max)}`,
  ].filter(Boolean);

  // On ADDING water (click or manual) the liquid of the highest glass with water rises
  // with a wave. Keyed on waterMl, NOT on `filled`: this way a partial manual add —one
  // that does not complete a glass— also animates. splash = index of the animated glass.
  const prevWaterRef = useRef(waterMl);
  const [splash, setSplash] = useState(-1);
  useEffect(() => {
    const prev = prevWaterRef.current;
    prevWaterRef.current = waterMl;
    if (waterMl <= prev) return undefined;
    setSplash(frac > 0 ? filled : filled - 1);
    const timer = setTimeout(() => setSplash(-1), 1400);
    return () => clearTimeout(timer);
  }, [waterMl, filled, frac]);

  return (
    <section className="rounded-2xl bg-surface border border-border p-4 flex flex-col gap-3">
      <div className="flex items-center justify-between gap-1">
        <h2 className="min-w-0 flex flex-1 flex-wrap items-center gap-x-1.5 gap-y-1 font-medium">
          {t('Agua')}{' '}
          <span className="text-sm text-text-3 font-mono tabular-nums" aria-label={`Actual: ${exactWater(waterMl)}${accessibleBounds.length ? `; ${accessibleBounds.join('; ')}` : ''}`}>
            {displayWater(waterMl, true)}{accessibleBounds.length > 0 && <> / {bounds?.min != null && <>≥ {displayWater(bounds.min)}</>}{goalMl > 0 && <>{bounds?.min != null && ' – '}<span className="inline-flex items-center gap-1" title={t('Meta de agua')}><Target size={13} aria-hidden="true" />{displayWater(goalMl)}</span></>}{bounds?.max != null && <>{(bounds?.min != null || goalMl > 0) && ' – '}<span className="inline-flex items-center gap-1" title={t('Máximo de agua')}><ArrowUpToLine size={13} aria-hidden="true" />{displayWater(bounds.max)}</span></>}</>}
          </span>
        </h2>
        <button
          onClick={onSettings}
          className="shrink-0 w-11 h-11 grid place-items-center -mr-2 text-text-3 press"
          aria-label={t('Ajustes de agua')}
        >
          <Settings size={18} />
        </button>
      </div>

      <div className="flex flex-wrap gap-2">
        {Array.from({ length: count }, (_, i) => {
          const isFilled = i < filled;
          const isPartial = i === filled && frac > 0; // glass in progress, partially full
          return (
            <button
              key={i}
              onClick={() => (isFilled ? onUndo() : onGlass())}
              className={`relative overflow-hidden w-11 h-11 rounded-xl border border-border flex items-center justify-center press ${
                isFilled ? 'bg-surface-2 text-d-carb' : 'text-text-3'
              }`}
              aria-label={isFilled ? t('Quitar último registro de agua') : t('Añadir vaso de %n').replace('%n', fmtMl(glassMl))}
            >
              {(isFilled || isPartial) && (
                <span
                  aria-hidden="true"
                  className={`water-liquid ${i === splash ? 'water-liquid-rise' : ''}`}
                  style={isPartial ? { height: `${frac * 68}%` } : undefined}
                />
              )}
              <GlassWater size={22} className="relative" />
              {i === filled && <Plus size={11} className="absolute top-1 right-1 text-text-2" />}
            </button>
          );
        })}
      </div>

      {waterMl > 0 && filled === 0 && (
        <button type="button" onClick={onUndo} className="min-h-[44px] text-sm text-danger self-start press">
          {t('Quitar último registro de agua')}
        </button>
      )}

      <form
        onSubmit={(e) => {
          e.preventDefault();
          const n = Number(customAmount);
          if (n > 0) {
            onCustom(isUS ? flOzToMl(n) : n);
            setCustomAmount('');
          }
        }}
        className="flex gap-2"
      >
        <input
          type="number"
          inputMode="decimal"
          min="1"
          step="any"
          value={customAmount}
          onChange={(e) => setCustomAmount(e.target.value)}
          placeholder={isUS ? t('Cantidad (fl oz)') : t('Cantidad (ml)')}
          className="flex-1 min-w-0 min-h-[44px] rounded-xl bg-surface-2 border border-border px-3 text-text font-mono tabular-nums focus:outline-none focus:ring-2 focus:ring-accent"
        />
        <button
          type="submit"
          className="min-h-[44px] px-4 rounded-xl border border-border text-text-2 press"
        >
          {t('Añadir')}
        </button>
      </form>
    </section>
  );
}

function WaterSettingsSheet({ glassMl, onSave, onClose }) {
  const inputId = useId();
  const units = useUnits();
  const isUS = units === 'us';
  const [originalMl] = useState(glassMl);
  const initialAmount = String(isUS ? round(mlToFlOz(originalMl), 1) : originalMl);
  const [editedAmount, setEditedAmount] = useState(null);
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState(false);
  const amount = editedAmount ?? initialAmount;
  return (
    <DraftSheet title={t('Ajustes de agua')} onClose={onClose} hasDraft={amount !== initialAmount}>
      <form
        onSubmit={async (e) => {
          e.preventDefault();
          const n = Number(amount);
          if (!(n > 0) || saving) return;
          setSaving(true);
          try { setSaveError(!await onSave(amount === initialAmount ? originalMl : isUS ? flOzToMl(n) : n)); }
          finally { setSaving(false); }
        }}
        className="flex flex-col gap-4"
      >
        <div className="flex flex-col gap-1">
          <label htmlFor={inputId} className="text-sm text-text-2">{isUS ? t('Tamaño de vaso (fl oz)') : t('Tamaño de vaso (ml)')}</label>
          <input
            id={inputId}
            type="number"
            inputMode="decimal"
            min="1"
            step="any"
            required
            disabled={saving}
            value={amount}
            onChange={(e) => { setEditedAmount(e.target.value); setSaveError(false); }}
            className="min-h-[44px] rounded-xl bg-surface-2 border border-border px-3 text-text font-mono tabular-nums focus:outline-none focus:ring-2 focus:ring-accent"
          />
        </div>
        {saveError && <p className="text-sm text-danger" role="alert">{t('Error al guardar.')}</p>}
        <button
          type="submit"
          disabled={saving}
          className="min-h-[44px] rounded-xl bg-accent-deep text-on-accent font-medium press"
        >
          {t('Guardar')}
        </button>
      </form>
    </DraftSheet>
  );
}

// Estado cell: amount first, status and optional deviation/limits below.
function Stat({ state, mode, showRanges, hasFood }) {
  const { meta, value, color } = state;
  return (
    <div className="min-w-0">
      <p className={`font-mono tabular-nums text-lg ${color}`}>{value == null ? t('Sin dato') : round(value, meta.decimals)}</p>
      <p className="text-xs text-text-3">{t(meta.label)}{meta.key !== 'kcal' && ` · ${meta.unit}`}</p>
      <NutrientDetail state={state} mode={mode} showRanges={showRanges} hasFood={hasFood} />
    </div>
  );
}

function RailStat({ state, mode, showRanges, hasFood, hasTarget }) {
  const { meta, value } = state;
  return (
    <div style={{ color: state.status === 'danger' ? 'var(--danger)' : goalTone(state, hasTarget, hasFood && state.coverage === 'complete') }}>
      <div className="flex items-baseline justify-between gap-2 text-sm">
        <span className="text-text-3">{t(meta.label)}</span>
        <span className="font-mono tabular-nums">{value == null ? t('Sin dato') : round(value, meta.decimals)} {meta.unit}</span>
      </div>
      <NutrientDetail state={state} mode={mode} showRanges={false} hasFood={hasFood} hideCoupled />
      <GoalProgress state={state} hasTarget={hasTarget} hasFood={hasFood} showRanges={showRanges} />
    </div>
  );
}

function subscribeConnection(listener) {
  window.addEventListener('online', listener);
  window.addEventListener('offline', listener);
  return () => {
    window.removeEventListener('online', listener);
    window.removeEventListener('offline', listener);
  };
}

const isOnline = () => navigator.onLine;

// The full catalog supplies per-100 g values and portions even on first use offline.
function useFoodMeta(foodId, recipeId, selected) {
  const { cacheGet, cacheSet } = getSessionCache();
  const catalog = useSyncExternalStore(subscribeCatalog, getCatalogSnapshot);
  const online = useSyncExternalStore(subscribeConnection, isOnline);
  const session = getCatalogSession();
  const key = foodId ? `foodmeta:${session?.owner}:${foodId}` : recipeId ? `recipemeta:${session?.owner}:${recipeId}` : null;
  const local = foodId ? catalog.foods.find((food) => food.id === foodId)
    : recipeId ? catalog.recipes.find((recipe) => recipe.id === recipeId) : null;
  const usable = (item) => item && Object.hasOwn(item, 'micros');
  const cached = key && cacheGet(key);
  const [remote, setRemote] = useState(null);
  const current = remote?.key === key ? remote : null;
  const fromCatalog = usable(local) ? local : usable(selected) ? selected : cached;
  const remoteValue = current?.value;
  const meta = useMemo(() => {
    if (!fromCatalog && !remoteValue) return null;
    const value = { ...fromCatalog, ...remoteValue };
    return foodId ? { ...value, micros_complete: knownMicros(value.micros) } : value;
  }, [foodId, fromCatalog, remoteValue]);

  useEffect(() => {
    if (!key || !session || !online) return;
    const controller = new AbortController();
    const { signal } = controller;
    async function load() {
      try {
        let data;
        if (foodId) {
          const response = await supabase.from('foods')
            .select('kcal,protein_g,carbs_g,fat_g,micros,portions,density_g_ml')
            .eq('id', foodId).abortSignal(signal).maybeSingle();
          if (response.error) throw response.error;
          data = response.data;
        } else {
          const [nutrition, recipe] = await Promise.all([
            supabase.from('recipe_per_100g').select(RECIPE_NUTRIENTS).eq('recipe_id', recipeId).abortSignal(signal).maybeSingle(),
            supabase.from('recipes').select('portions').eq('id', recipeId).abortSignal(signal).maybeSingle(),
          ]);
          if (nutrition.error || recipe.error) throw nutrition.error || recipe.error;
          if (recipe.data) data = { ...nutrition.data, portions: recipe.data.portions };
        }
        if (signal.aborted || session !== getCatalogSession()) return;
        if (data) cacheSet(key, data);
        setRemote({ key, value: data });
      } catch {
        if (!signal.aborted && session === getCatalogSession()) setRemote({ key, value: null });
      }
    }
    void load();
    return () => controller.abort();
  }, [foodId, recipeId, key, session, online, cacheSet]);

  return { meta, loading: online && !current, hasNutrition: usable(meta) };
}

// Core of "add entry": search box with recents, amount and label.
// Reused by AddEntrySheet (sheet, <lg) and the inline quick-add (rail, lg+).
// Keyboard navigation over results: ↓/↑ moves the selection, Enter confirms it.
const SEARCH_PAGE_SIZE = 16;
const frequentKey = (row) => row.food_id ? `food:${row.food_id}` : `recipe:${row.recipe_id}`;

function AddEntryForm({ date, userId, dayEntries, dayEntriesReady, labels, waterFoodId, initialLabelId, initialItem, onAdded, inputRef, autoFocus, onPreview, onDraftChange }) {
  const navigate = useNavigate();
  const labelSelectorId = useId();
  const searchId = useId();
  const catalog = useSyncExternalStore(subscribeCatalog, getCatalogSnapshot);
  const online = useSyncExternalStore(subscribeConnection, isOnline);
  const [query, setQuery] = useState(initialItem?.name ?? '');
  const [search, setSearch] = useState(null);
  const [activeKey, setActiveKey] = useState(null);
  const [selected, setSelected] = useState(initialItem ?? null);
  const [grams, setGrams] = useState('');
  const [presetGrams, setPresetGrams] = useState(null);
  const [labelId, setLabelId] = useState(initialLabelId || '');
  const hasDraft = !!(query.trim() || selected || grams !== '' || labelId !== (initialLabelId || ''));
  useEffect(() => { onDraftChange?.(hasDraft); }, [hasDraft, onDraftChange]);
  const historyScope = `${date}:${labelId}`;
  const history = { userId, date, labelId, waterFoodId, dayEntries, dayEntriesReady };
  const [suggestions, setSuggestions] = useState(() => ({ scope: historyScope, items: cachedFrequent(history) }));
  if (suggestions.scope !== historyScope) {
    setSuggestions({ scope: historyScope, items: cachedFrequent(history) });
  }
  const [extensionStatus, setExtensionStatus] = useState(null);
  const extension = useRef(null);
  const saving = useRef(false);
  const [saveError, setSaveError] = useState(false);
  const { meta: foodMeta, loading: loadingMeta, hasNutrition } = useFoodMeta(
    selected?.type === 'food' ? selected.id : null, selected?.type === 'recipe' ? selected.id : null, selected,
  );
  const visibleFrequent = search?.frequent || suggestions.items;

  if (search && search.catalog !== catalog) {
    // Fill an empty query from incoming pages. Once a match is visible, use
    // further catalog updates on the next edit to the query.
    const matches = search.catalog.complete || search.matches.length ? search.matches
      : searchCatalog(search.needle, catalog, search.frequency, waterFoodId);
    const visible = appendCatalogResults(search.visible, matches)
      .slice(0, Math.max(search.visible.length, search.localLimit));
    setSearch({ ...search, catalog, matches, visible });
  }
  const results = search?.visible || [];
  const rowId = (item) => `${searchId}-${catalogItemKey(item)}`;

  // "Calculator" preview: reports the chosen food's contribution at the amount
  // in progress, carrying unknown coverage when the metadata has not arrived.
  useEffect(() => {
    if (!onPreview) return;
    const g = Number(grams === '' ? presetGrams : grams);
    if (!selected || !(g > 0)) onPreview(null);
    else onPreview({ meta: foodMeta, grams: g, minus: null });
  // onPreview is rebuilt by the parent every render: as a dependency it would re-fire the preview on every render.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [selected, foodMeta, grams, presetGrams]);
  // Cleanup on unmount only; onPreview is rebuilt every render.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  useEffect(() => () => onPreview?.(null), []); // cleans up on unmount (close/log)

  // History is cached per account and selected date; current visible rows override
  // matching history ids so queued edits/deletes affect ranking immediately.
  useEffect(() => {
    let alive = true;
    getFrequent({ userId, date, labelId, waterFoodId, dayEntries, dayEntriesReady })
      .then((list) => {
        if (alive) setSuggestions((previous) => {
          if (previous.scope !== historyScope) return previous;
          const seen = new Set(previous.items.map(frequentKey));
          const more = list.filter((row) => !seen.has(frequentKey(row))).slice(0, 8 - previous.items.length);
          return more.length ? { ...previous, items: [...previous.items, ...more] } : previous;
        });
      })
      .catch(() => {});
    return () => { alive = false; };
  }, [userId, date, labelId, waterFoodId, dayEntries, dayEntriesReady, historyScope]);

  useEffect(() => () => extension.current?.abort(), []);

  function clearSearch() {
    extension.current?.abort();
    extension.current = null;
    setExtensionStatus(null);
    setActiveKey(null);
    setSearch(null);
  }

  function changeQuery(value) {
    setQuery(value);
    setSelected(null);
    const needle = normalizeCatalogQuery(value);
    if (needle && needle === search?.needle) return;
    clearSearch();
    if (needle) {
      const frequency = cachedFrequency(history);
      const matches = searchCatalog(needle, catalog, frequency, waterFoodId);
      setSearch({ needle, catalog, frequency, matches, frequent: suggestions.items,
        visible: matches.slice(0, SEARCH_PAGE_SIZE), localLimit: SEARCH_PAGE_SIZE });
    }
  }

  async function searchMore() {
    const session = getCatalogSession();
    if (!search || !session || !online || extension.current) return;
    const controller = new AbortController();
    const { signal } = controller;
    extension.current = controller;
    setExtensionStatus('loading');
    const current = () => !signal.aborted && session === getCatalogSession();
    try {
      const { getMoreCatalogResults } = await import('../lib/catalogExtension.js');
      if (!current()) return;
      const { matches: all, failed } = await getMoreCatalogResults(query, search.frequency, waterFoodId, signal);
      if (!current()) return;
      setSearch((previous) => {
        if (!current() || previous?.needle !== search.needle) return previous;
        const matches = appendCatalogResults(previous.matches, all);
        const more = matches.slice(previous.matches.length, previous.matches.length + SEARCH_PAGE_SIZE);
        return { ...previous, matches, visible: appendCatalogResults(previous.visible, more) };
      });
      setExtensionStatus(failed ? 'error' : 'done');
    } catch {
      if (current()) setExtensionStatus('error');
    } finally {
      if (extension.current === controller) extension.current = null;
    }
  }

  function showMoreMatches() {
    setSearch((previous) => {
      const localLimit = previous.visible.length + SEARCH_PAGE_SIZE;
      const visible = appendCatalogResults(previous.visible, previous.matches).slice(0, localLimit);
      return { ...previous, localLimit, visible };
    });
  }

  function pick(item, preset) {
    clearSearch();
    setSaveError(false);
    setSelected(item);
    setQuery(item.name);
    setGrams('');
    setPresetGrams(preset != null ? String(preset) : null);
  }

  function reset() {
    clearSearch();
    setSaveError(false);
    setSelected(null);
    setQuery('');
    setGrams('');
    setPresetGrams(null);
  }

  function handleQueryKeyDown(e) {
    if (e.nativeEvent.isComposing || results.length === 0) return;
    const active = results.findIndex((item) => catalogItemKey(item) === activeKey);
    if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
      e.preventDefault();
      const index = e.key === 'ArrowDown' ? Math.min(active + 1, results.length - 1) : Math.max(active - 1, 0);
      const item = results[index];
      setActiveKey(catalogItemKey(item));
      document.getElementById(rowId(item))?.scrollIntoView({ block: 'nearest' });
    } else if (e.key === 'Enter' && active >= 0) {
      e.preventDefault();
      pick(results[active]);
    }
  }

  async function handleSubmit(e) {
    e.preventDefault();
    const finalGrams = grams === '' ? presetGrams : grams;
    if (!selected || !finalGrams || saving.current) return;
    const payload = {
      id: crypto.randomUUID(),
      day: date,
      created_at: new Date().toISOString(),
      grams: Number(finalGrams),
      meal_label_id: labelId || null,
      food_id: selected.type === 'food' ? selected.id : null,
      recipe_id: selected.type === 'recipe' ? selected.id : null,
    };
    saving.current = true;
    const queued = await queueInsert(payload, entryNutrients(payload, foodMeta, { item: selected.name, brand: selected.brand }), userId);
    saving.current = false;
    if (!queued) {
      setSaveError(true);
      return;
    }
    onAdded(labelId || null);
    // Reloads in the background; updates the list if the form is still mounted (lg+ rail).
    refreshFrequent(userId, date).catch(() => {});
  }

  return (
    <div className="flex flex-col gap-4">
      <div className="flex flex-col gap-1">
        <label htmlFor={labelSelectorId} className="text-sm text-text-2">{t('Etiqueta')}</label>
        <select
          id={labelSelectorId}
          value={labelId}
          onChange={(e) => setLabelId(e.target.value)}
          className="input min-h-[44px]"
        >
          <option value="">{t('Sin etiqueta')}</option>
          {labels.map((l) => (
            <option key={l.id} value={l.id}>{l.name}</option>
          ))}
        </select>
      </div>

      {!selected && visibleFrequent.length > 0 && (
        <div className="flex flex-col gap-2">
          <p className="text-sm text-text-3">{t('Elementos frecuentes')}</p>
          <div className="flex flex-wrap gap-2">
            {visibleFrequent.map((r) => (
              <button
                key={frequentKey(r)}
                onClick={() => pick({ id: r.food_id || r.recipe_id, name: r.item, brand: r.brand, type: r.food_id ? 'food' : 'recipe' }, r.grams)}
                className="min-h-[44px] px-3 py-2 rounded-full bg-surface-2 border border-border text-sm press"
              >
                {r.item}{r.brand && <span className="text-text-3 text-xs font-normal ml-1">{r.brand}</span>}
              </button>
            ))}
          </div>
        </div>
      )}

      <div className="flex flex-col gap-1">
        <label htmlFor={searchId} className="text-sm text-text-2">{t('Alimento o receta')}</label>
        <input
          id={searchId}
          ref={inputRef}
          autoFocus={autoFocus}
          data-initial-focus
          value={query}
          onChange={(e) => changeQuery(e.target.value)}
          onKeyDown={handleQueryKeyDown}
          role="combobox"
          aria-autocomplete="list"
          aria-expanded={results.length > 0}
          aria-controls={results.length ? `${searchId}-results` : undefined}
          aria-activedescendant={activeKey ? `${searchId}-${activeKey}` : undefined}
          placeholder={t('Buscar…')}
          className="input"
        />
        {results.length > 0 && (
          <div id={`${searchId}-results`} role="listbox" aria-label={t('Alimento o receta')} className="max-h-60 overflow-auto rounded-xl bg-surface-2 border border-border">
            {results.map((r) => (
              <button
                key={catalogItemKey(r)}
                id={rowId(r)}
                type="button"
                role="option"
                aria-selected={catalogItemKey(r) === activeKey}
                onClick={() => pick(r)}
                className={`min-h-[44px] w-full text-left px-3 py-2 flex items-center justify-between gap-2 ${catalogItemKey(r) === activeKey ? 'bg-surface-3' : 'active:bg-surface-3'}`}
              >
                <span className="min-w-0 [overflow-wrap:anywhere]">{r.name}{r.brand && <span className="text-text-3 text-sm font-normal ml-1.5">{r.brand}</span>}</span>
                {r.type === 'recipe' && <span className="text-xs text-text-3">{t('receta')}</span>}
              </button>
            ))}
          </div>
        )}
        {search && (
          <>
            {search.matches.length > results.length && (
              <button type="button" onClick={showMoreMatches} className="min-h-[44px] self-start text-sm text-accent press">
                {t('Ver más coincidencias')}
              </button>
            )}
            {!catalog.complete && <p className="text-xs text-text-3" role="status">{t(catalog.status === 'loading'
              ? 'Cargando catálogo…' : 'El catálogo aún no está disponible en este dispositivo.')}</p>}
            {catalog.complete && catalog.status === 'storage-error' && <p className="text-xs text-warn" role="status">{t('No se pudo guardar el catálogo en este dispositivo.')}</p>}
            {catalog.complete && !results.length && extensionStatus !== 'loading' && <p className="text-xs text-text-3" role="status">{t('Sin coincidencias.')}</p>}
            {extensionStatus === 'error' && <p className="text-xs text-warn" role="status">{t('No se pudo buscar. Revisa tu conexión.')}</p>}
            {online && (
              <button type="button" onClick={searchMore} disabled={extensionStatus === 'loading'}
                className="min-h-[44px] self-start text-sm text-accent press">
                {t(extensionStatus === 'loading' ? 'Buscando…' : 'Buscar más opciones')}
              </button>
            )}
          </>
        )}
      </div>

      {!selected && (
        <button
          type="button"
          onClick={() => navigate('/foods', { state: { newFood: { name: query.trim() }, from: { date, labelId: labelId || initialLabelId || null } } })}
          className="min-h-[44px] self-start text-sm text-accent press"
        >
          ＋ {t('Nuevo alimento')}
        </button>
      )}

      {selected && (
        <form onSubmit={handleSubmit} className="flex flex-col gap-4">
          <AmountField grams={grams} onGrams={setGrams} meta={foodMeta} placeholder={presetGrams ?? undefined} required={presetGrams == null} />
          {selected.type === 'recipe' && !hasNutrition && (
            <p className="text-sm text-text-2" role="status">{t(loadingMeta || catalog.status === 'loading'
              ? 'Cargando nutrientes de la receta…' : 'Los nutrientes de esta receta aún no están disponibles.')}</p>
          )}
          {selected.type === 'food' && !hasNutrition && (
            <p className="text-sm text-text-2" role="status">{t(loadingMeta
              ? 'Cargando…' : 'Los datos del alimento aún no están disponibles.')}</p>
          )}
          {saveError && <p className="text-sm text-danger" role="alert">{t(QUEUE_ERROR)}</p>}

          <div className="flex gap-2">
            <button type="button" onClick={reset} className="min-h-[44px] flex-1 rounded-xl border border-border text-text-2 press">{t('Cancelar')}</button>
            <button type="submit" className="min-h-[44px] flex-1 rounded-xl bg-accent-deep text-on-accent font-medium press">{t('Registrar')}</button>
          </div>
        </form>
      )}
    </div>
  );
}

function AddEntrySheet({ date, userId, dayEntries, dayEntriesReady, labels, waterFoodId, initialLabelId, initialItem, subheader, onClose, onAdded, onPreview }) {
  const [hasDraft, setHasDraft] = useState(!!initialItem);
  return (
    <DraftSheet title={t('Añadir registro')} onClose={onClose} hasDraft={hasDraft} subheader={subheader} keepHeight>
      <AddEntryForm
        date={date}
        userId={userId}
        dayEntries={dayEntries}
        dayEntriesReady={dayEntriesReady}
        labels={labels}
        waterFoodId={waterFoodId}
        initialLabelId={initialLabelId}
        initialItem={initialItem}
        onPreview={onPreview}
        onAdded={onAdded}
        onDraftChange={setHasDraft}
      />
    </DraftSheet>
  );
}

// Core of "edit entry": amount, label and the "Aporta" panel. Reused
// by EditEntrySheet (sheet, <lg) and the inline edit panel (rail, lg+).
function EditEntryForm({ userId, entry, labels, favMicros, onDelete, onSaved, onPreview, onDraftChange }) {
  const labelInput = useId();
  const [grams, setGrams] = useState('');
  const [labelId, setLabelId] = useState(entry.meal_label_id || '');
  const hasDraft = (grams !== '' && Number(grams) !== Number(entry.grams)) || labelId !== (entry.meal_label_id || '');
  useEffect(() => { onDraftChange?.(hasDraft); }, [hasDraft, onDraftChange]);
  const { meta: foodMeta } = useFoodMeta(entry.food_id, entry.recipe_id);
  const [saveError, setSaveError] = useState(false);
  const saving = useRef(false);

  // A changed amount with unknown metadata must not reuse the old nutrients.
  useEffect(() => {
    if (!onPreview) return;
    const g = Number(grams === '' ? entry.grams : grams);
    if (g >= 0 && (foodMeta || g !== Number(entry.grams))) onPreview({ meta: foodMeta, grams: g, minus: entry });
    else onPreview(null);
  // onPreview is rebuilt by the parent every render: as a dependency it would re-fire the preview on every render.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [foodMeta, grams, entry]);
  // Cleanup on unmount only; onPreview is rebuilt every render.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  useEffect(() => () => onPreview?.(null), []); // cleans up on unmount (close/save)

  async function handleSubmit(e) {
    e.preventDefault();
    if (saving.current) return;
    const finalGrams = grams === '' ? entry.grams : Number(grams);
    const patch = {};
    if (!(Number(finalGrams) > 0 && Number.isFinite(Number(finalGrams)))) return;
    if (Number(finalGrams) !== Number(entry.grams)) patch.grams = finalGrams;
    if (labelId !== (entry.meal_label_id || '')) patch.meal_label_id = labelId || null;
    if (!Object.keys(patch).length) {
      onSaved();
      return;
    }
    const saved = { ...entry, ...patch };
    const row = Number(finalGrams) === Number(entry.grams) ? saved : entryNutrients(saved, foodMeta, entry);
    saving.current = true;
    const queued = await queueUpdate(entry.id, patch, row, entry, userId);
    saving.current = false;
    if (!queued) {
      setSaveError(true);
      return;
    }
    onSaved();
  }

  return (
    <>
      <form onSubmit={handleSubmit} className="flex flex-col gap-4">
        <AmountField grams={grams} onGrams={setGrams} meta={foodMeta} placeholder={String(entry.grams)} required={false} />

        <div className="flex flex-col gap-1">
          <label htmlFor={labelInput} className="text-sm text-text-2">{t('Etiqueta')}</label>
          <select
            id={labelInput}
            value={labelId}
            onChange={(e) => setLabelId(e.target.value)}
            className="input"
          >
            <option value="">{t('Sin etiqueta')}</option>
            {labels.map((l) => (
              <option key={l.id} value={l.id}>
                {l.name}
              </option>
            ))}
          </select>
        </div>

        {saveError && <p className="text-sm text-danger" role="alert">{t(QUEUE_ERROR)}</p>}
        <button type="submit" className="min-h-[44px] rounded-xl bg-accent-deep text-on-accent font-medium press">
          {t('Guardar')}
        </button>
        <button
          type="button"
          onClick={onDelete}
          className="min-h-[44px] rounded-xl border border-danger text-danger font-medium press"
        >
          {t('Borrar')}
        </button>
      </form>

      <AportaPanel grams={grams || entry.grams} meta={foodMeta} favMicros={favMicros} fallback={entry} />
    </>
  );
}

function EditEntrySheet({ userId, entry, labels, favMicros, subheader, onClose, onDelete, onSaved, onPreview }) {
  const [hasDraft, setHasDraft] = useState(false);
  return (
    <DraftSheet title={<>{entry.item}{entry.brand && <span className="text-text-3 text-sm font-normal ml-1.5">{entry.brand}</span>}</>} onClose={onClose} hasDraft={hasDraft} subheader={subheader}>
      <EditEntryForm userId={userId} entry={entry} labels={labels} favMicros={favMicros} onPreview={onPreview} onDelete={onDelete} onSaved={onSaved} onDraftChange={setHasDraft} />
    </DraftSheet>
  );
}

// Read-only panel: kcal/macros/micros contributed by the current amount (grams),
// scaling the food/recipe's per-100 g values. Never persisted.
function AportaPanel({ grams, meta, favMicros, fallback }) {
  // No per-100g meta yet (fetch in flight): `fallback` is the entry_nutrients
  // row, with EXACT values for the entry's original grams (computed by the
  // SQL view) — shown as-is with factor 1, without deriving.
  // If the user already edited the grams before meta arrives, those values are
  // stale: a discreet pulse until re-scaling is possible.
  const src = meta || fallback;
  if (!src) return null;
  const stale = !meta && Number(grams) !== Number(fallback?.grams);
  const factor = meta ? (Number(grams) || 0) / 100 : 1;
  const scale = (v, decimals) => stale || v == null ? null : round(Number(v) * factor, decimals);

  const visible = MICROS.filter((m, i) => (i < MICROS_DEFAULT || favMicros.includes(m.key)) && m.key !== 'agua_ml');
  const hidden = MICROS.filter((m, i) => i >= MICROS_DEFAULT && !favMicros.includes(m.key) && m.key !== 'agua_ml');

  const microRow = (m) => {
    const coverage = microCoverage(src, m.key);
    const v = src.micros?.[m.key] == null ? null : scale(src.micros[m.key], 2);
    return (
      <div key={m.key} className="flex justify-between py-1.5 border-t border-border text-sm">
        <span className="text-text-2">{t(m.label)}</span>
        <span className={`font-mono tabular-nums ${coverage !== 'complete' ? 'text-text-3' : ''}`}>
          {v == null ? t('Sin dato') : <>{v} {m.unit}{coverage === 'partial' ? ` · ${t('Datos parciales')}` : ''}</>}
        </span>
      </div>
    );
  };

  return (
    <section className={`rounded-xl bg-surface-2 border border-border p-3 flex flex-col${stale ? ' animate-pulse' : ''}`}>
      <p className="text-sm text-text-3 mb-2">{t('Aporta')}</p>
      <div className="grid grid-cols-4 gap-2 text-center pb-3 border-b border-border">
        <AportaStat label={t('Kcal')} value={scale(src.kcal, 1)} color="text-d-kcal" />
        <AportaStat label={t('Prot')} value={scale(src.protein_g, 1)} color="text-d-prot" unit="g" />
        <AportaStat label={t('Carbs')} value={scale(src.carbs_g, 1)} color="text-d-carb" unit="g" />
        <AportaStat label={t('Grasa')} value={scale(src.fat_g, 1)} color="text-d-fat" unit="g" />
      </div>
      {visible.map(microRow)}
      {hidden.length > 0 && (
        <details className="mt-1">
          <summary className="min-h-[44px] flex items-center cursor-pointer text-sm text-text-2">{t('Más micros (%n)').replace('%n', hidden.length)}</summary>
          {microGroups(hidden).flatMap(({ cat, items }) => [
            <p key={cat} className="pt-3 pb-1 text-xs uppercase tracking-wide text-text-3">
              {t(cat)}
            </p>,
            ...items.map(microRow),
          ])}
        </details>
      )}
    </section>
  );
}

function AportaStat({ label, value, color, unit }) {
  return (
    <div>
      <p className={`font-mono tabular-nums text-lg ${!value ? 'text-text-3' : color}`}>
        {value == null ? t('Sin dato') : `${value}${unit ? ` ${unit}` : ''}`}
      </p>
      <p className="text-xs text-text-3">{label}</p>
    </div>
  );
}

// Summary customization sheet. Edits the ACTIVE layout (the card's arrows
// switch layouts; here you only decide how to display the data).
// Everything is persisted immediately — the card behind the scrim is the preview.
function SummaryConfigSheet({ view, prefs, onPatch, onSync, onClose }) {
  const cfg = cardCfg(prefs, view);
  const sync = !!prefs.today_card?.sync;
  const addableMacros = Object.values(MACRO_META).filter((m) => !cfg.items.includes(m.key));
  // Water is never in the summary's nutrient list: it has its own card.
  const addableMicros = microGroups(MICROS.filter((m) => !cfg.items.includes(m.key) && m.key !== 'agua_ml'));

  function move(i, dir) {
    const items = [...cfg.items];
    [items[i], items[i + dir]] = [items[i + dir], items[i]];
    onPatch(view, { items });
  }

  // Fixed examples per mode: they show the shape of the datum, not a live computation.
  const MODES = [
    { id: 'delta', label: 'Faltante absoluto', example: '−318 kcal' },
    { id: 'pct', label: 'Faltante en %', example: '−18%' },
    { id: 'meta', label: 'Metas', example: '1482/1800' },
  ];

  return (
    <Sheet title={t('Personalizar resumen')} onClose={onClose}>
      <p className="text-xs text-text-3 -mt-2">{t('Diseño actual')}: {t(VIEW_NAMES[view])} · {t('cámbialo con las flechas de la card')}</p>

      <div className="flex flex-col gap-1" role="radiogroup" aria-label={t('Variable principal')}>
        <p className="text-xs uppercase tracking-wide text-text-3">{t('Variable principal')}</p>
        {MODES.map((m) => (
          <button
            key={m.id}
            type="button"
            role="radio"
            aria-checked={cfg.mode === m.id}
            onClick={() => onPatch(view, { mode: m.id })}
            className={`min-h-[44px] px-3 rounded-xl flex items-center justify-between text-sm press border ${cfg.mode === m.id ? 'border-accent bg-surface-2 text-text' : 'border-border text-text-2'}`}
          >
            <span>{t(m.label)}</span>
            <span className="font-mono tabular-nums text-xs text-text-3">{m.example}</span>
          </button>
        ))}
      </div>

      <div className="flex flex-col gap-1">
        <p className="text-xs uppercase tracking-wide text-text-3">{t('Nutrientes')}</p>
        {view === 'objetivos' && (
          <p className="text-xs text-text-3">{t('El orden asigna el lugar: 1º anillo, 2º–4º barras, resto tarjetas.')}</p>
        )}
        {cfg.items.map((key, i) => {
          const meta = nutrientMeta(key);
          if (!meta) return null;
          return (
            <div key={key} className="flex items-center">
              <span className="flex-1 text-sm truncate">
                {t(meta.label)} <span className="text-text-3 text-xs">{meta.unit}</span>
              </span>
              <button onClick={() => move(i, -1)} disabled={i === 0} className="w-11 h-11 flex items-center justify-center text-text-3 press disabled:opacity-30" aria-label={t('Subir')}>
                <ChevronUp size={16} />
              </button>
              <button onClick={() => move(i, 1)} disabled={i === cfg.items.length - 1} className="w-11 h-11 flex items-center justify-center text-text-3 press disabled:opacity-30" aria-label={t('Bajar')}>
                <ChevronDown size={16} />
              </button>
              <button
                onClick={() => onPatch(view, { items: cfg.items.filter((k) => k !== key) })}
                disabled={cfg.items.length <= 1}
                className="w-11 h-11 -mr-2.5 flex items-center justify-center text-text-3 press disabled:opacity-30"
                aria-label={t('Quitar')}
              >
                <X size={16} />
              </button>
            </div>
          );
        })}
        <select
          value=""
          onChange={(e) => e.target.value && onPatch(view, { items: [...cfg.items, e.target.value] })}
          className="input"
          aria-label={t('Añadir nutriente')}
        >
          <option value="">{t('Añadir nutriente…')}</option>
          {addableMacros.length > 0 && (
            <optgroup label={t('Básicos')}>
              {addableMacros.map((m) => (
                <option key={m.key} value={m.key}>{t(m.label)}</option>
              ))}
            </optgroup>
          )}
          {addableMicros.map(({ cat, items }) => (
            <optgroup key={cat} label={t(cat)}>
              {items.map((m) => (
                <option key={m.key} value={m.key}>{t(m.label)}</option>
              ))}
            </optgroup>
          ))}
        </select>
      </div>

      <div className="border-t border-border pt-1">
        <CfgToggle label={t('Mostrar rangos')} checked={!!cfg.showRanges} onChange={(showRanges) => onPatch(view, { showRanges })} />
        <CfgToggle label={t('Aplicar a los 3 diseños')} checked={sync} onChange={onSync} />
      </div>
    </Sheet>
  );
}

function CfgToggle({ label, checked, onChange }) {
  return (
    <button
      type="button"
      role="switch"
      aria-checked={checked}
      onClick={() => onChange(!checked)}
      className="w-full min-h-[44px] flex items-center justify-between text-sm press"
    >
      <span className="text-text-2">{label}</span>
      <span className={`w-9 h-5 rounded-full p-0.5 flex-none transition-colors motion-reduce:transition-none ${checked ? 'bg-accent-deep' : 'bg-surface-2'}`}>
        <span className={`block w-4 h-4 rounded-full transition-transform motion-reduce:transition-none ${checked ? 'bg-on-accent translate-x-4' : 'bg-text-3'}`} />
      </span>
    </button>
  );
}

function DraftSheet({ onClose, hasDraft, showClose, children, ...props }) {
  const { requestClose, confirmation } = useDraftDismissal(hasDraft, onClose);
  return (
    <>
      <Sheet {...props} onClose={requestClose}>
        {children}
        {showClose && <button type="button" onClick={requestClose} className="min-h-[44px] rounded-xl border border-border text-text-2 press">{t('Cerrar')}</button>}
      </Sheet>
      {confirmation}
    </>
  );
}

function Sheet({ title, onClose, children, subheader, keepHeight = false }) {
  // The backdrop closes on outside tap (the Objetivos Sheet's pattern); the ✕ would
  // be redundant here, so it is omitted — the inline editor's one (lg+ rail, no
  // backdrop) is kept because there is no tap-outside there.
  const cardRef = useModalFocus(onClose);
  const titleId = useId();
  return createPortal(
    <div onClick={(e) => { e.stopPropagation(); onClose(); }} className="fixed inset-0 bg-black/40 backdrop-blur-sm flex items-end sm:items-center justify-center z-50 backdrop-in">
      <div ref={cardRef} role="dialog" aria-modal="true" aria-labelledby={titleId} tabIndex={-1} onClick={(e) => e.stopPropagation()} className={`w-full sm:max-w-sm bg-surface-3 rounded-t-2xl sm:rounded-2xl p-4 flex flex-col gap-4 max-h-[85dvh] overflow-y-auto sheet-in ${keepHeight ? 'h-[85dvh]' : ''}`}>
        <h2 id={titleId} className="font-display text-lg">{title}</h2>
        {subheader && <div className="-mt-1 pb-3 border-b border-border">{subheader}</div>}
        {children}
      </div>
    </div>,
    document.body,
  );
}
