import { useEffect, useRef, useState, useSyncExternalStore } from 'react';
import { ChevronLeft, ChevronRight, Upload, Camera, X, Star, Moon, HelpCircle } from 'lucide-react';
import { LineChart, Line, XAxis, YAxis, CartesianGrid, Tooltip, ResponsiveContainer } from 'recharts';
import { supabase, isDemo } from '../lib/supabase.js';
import { hasPendingBodyCapture, isOfflineCacheMiss, subscribeOffline } from '../lib/offline.js';
import { toJpegBlob } from '../lib/ai.js';
import {
  bodyPhotoSession, bodyPhotoState, queueBodyPhotos, readBodyDay,
  retryBodyPhotos, subscribeBodyPhotos,
} from '../lib/bodyPhotos.js';
import { BodyDraftConflict, bodyFields, readBodyDraft, sameBodyFields, saveBodyDraft, writeBodyDraft } from '../lib/bodyDraft.js';
import { setSectionMenu, useSectionAdd } from '../lib/sectionMenu.js';
import { openDatePicker } from '../lib/datePicker.js';
import { useToast } from '../lib/useToast.js';
import ImportSheet from '../components/ImportSheet.jsx';
import Hint from '../components/Hint.jsx';
import ConfirmSheet from '../components/ConfirmSheet.jsx';
import UndoToast from '../components/UndoToast.jsx';
import { t, useLang, locale, useSleepThreshold, useProfile } from '../lib/i18n.js';
import {
  todayISO,
  addDaysISO,
  round,
  BODY_METRICS,
  BODY_METRICS_DEFAULT,
  BODY_METRIC_MAX,
  DERIVED_BODY,
  derivedBodyMetrics,
} from '../lib/domain.js';

const HISTORY_DAYS = 180;
const NO_PHOTOS = [];
const reducedMotion = typeof window !== 'undefined' && window.matchMedia('(prefers-reduced-motion: reduce)').matches;

// Per-device persistence (localStorage), same as the Dashboard: survives
// a reload without any remote write.
function usePersistentState(key, initial) {
  const [value, setValue] = useState(() => {
    try {
      const raw = localStorage.getItem(key);
      return raw != null ? JSON.parse(raw) : initial;
    } catch {
      return initial;
    }
  });
  useEffect(() => {
    localStorage.setItem(key, JSON.stringify(value));
  }, [key, value]);
  return [value, setValue];
}

const GROUPS = ['Composición', 'Circunferencias', 'Segmental'];

const fieldStrings = (fields) => Object.fromEntries(Object.entries(fields.metrics).map(([key, value]) => [key, String(value)]));

export default function Body({ userId }) {
  useLang();
  const sleepH = useSleepThreshold();
  const [date, setDate] = useState(todayISO());
  const [favs, setFavs] = useState([]); // prefs.data.fav_body: metrics promoted out of the "Más medidas" section
  const [loadedValues, setValues] = useState({}); // strings keyed by metric key, for the inputs
  const [loadedNote, setNote] = useState('');
  const dirty = useRef(false);
  const baselines = useRef(new Map());
  const drafts = useRef(new Map());
  const [draftStatus, setDraftStatus] = useState(null);
  const [draftWriter] = useState(() => crypto.randomUUID());
  const [invalidInputs, setInvalidInputs] = useState(() => new Set());
  const [loadedPhotos, setPhotos] = useState([]); // paths in the body-photos bucket for the day
  const photoRevision = useRef(0);
  const photoSync = useSyncExternalStore(subscribeBodyPhotos, bodyPhotoState);
  const pendingPhotos = photoSync.owner === userId ? photoSync.pending : NO_PHOTOS;
  // path -> signed URL (ephemeral), stamped with the photo set it was signed for: the
  // previous day's thumbnails never paint while the new ones sign. Derived, not reset.
  const [signedPhotos, setSignedPhotos] = useState({ key: '', map: {} });
  const [uploading, setUploading] = useState(false);
  const [photoDrag, setPhotoDrag] = useState(false);
  const [history, setHistory] = useState([]); // {day, metrics} rows for the last HISTORY_DAYS
  const [showMore, setShowMore] = useState(false);
  const [trendKey, setTrendKey] = usePersistentState('nutri.body.trendKey', 'peso_kg');
  const [savedFlash, setSavedFlash] = useState(null);
  const [importing, setImporting] = useState(false);
  const [reloadKey, setReloadKey] = useState(0);
  const [loaded, setLoaded] = useState(null);
  const loadKey = `${date}:${reloadKey}`;
  const ready = loaded?.key === loadKey && !loaded.error;
  const loadError = loaded?.key === loadKey && loaded.error;
  const values = ready ? loadedValues : {};
  const note = ready ? loadedNote : '';
  const photos = ready ? loadedPhotos : NO_PHOTOS;
  const writes = useRef(new Map());
  const [toast, showToast] = useToast();
  const [confirmPhoto, setConfirmPhoto] = useState(null);
  const [undoRow, setUndoRow] = useState(null); // row deleted after clearing its measurements and note
  const weightInput = useRef(null);
  useSectionAdd('/body', () => {
    weightInput.current?.scrollIntoView({ block: 'center' });
    weightInput.current?.focus({ preventScroll: true });
  }, ready && !!userId && !importing && !confirmPhoto);

  useEffect(() => {
    supabase.from('prefs').select('data').maybeSingle().then(({ data }) => {
      if (data?.data?.fav_body) setFavs(data.data.fav_body);
    });
  }, []);

  // Promotes/demotes a metric from "Más medidas" (fav_micros pattern). Merges over
  // the existing data so the rest of prefs is not overwritten.
  async function toggleFav(key) {
    const next = favs.includes(key) ? favs.filter((k) => k !== key) : [...favs, key];
    setFavs(next);
    const { error } = await supabase.rpc('merge_prefs', { patch: { fav_body: next } });
    if (error) showToast(t('Error al guardar.'));
  }

  // Publishes "Importar" in the layout's "Más opciones" menu (same pattern as Today).
  useEffect(() => {
    setSectionMenu([{ key: 'importar', label: t('Importar'), icon: Upload, onClick: () => setImporting(true) }]);
    return () => setSectionMenu([]);
  }, []);

  useEffect(() => { retryBodyPhotos(false); }, []);

  useEffect(() => subscribeBodyPhotos((change) => {
    if (change?.owner === userId && change.day === date) {
      photoRevision.current++;
      setPhotos(change.paths);
    }
  }), [date, userId]);

  // Wait for earlier saves on this day. Photo acknowledgements update their
  // own state so a retry never replaces a measurement still being typed.
  useEffect(() => {
    let alive = true;
    async function load() {
      await writes.current.get(date);
      if (!alive || !userId) return;
      const revision = photoRevision.current;
      const { data, error } = await readBodyDay(userId, date);
      if (!alive) return;
      const draft = drafts.current.get(date) ?? readBodyDraft(userId, date);
      const unseen = isOfflineCacheMiss(error);
      if (!error || unseen || draft) {
        const baseline = draft?.base ?? bodyFields(data);
        const fields = draft?.fields ?? baseline;
        baselines.current.set(date, baseline);
        if (draft) drafts.current.set(date, draft);
        setValues(fieldStrings(fields));
        setNote(fields.note || '');
        setDraftStatus(draft ? { day: date, kind: 'pending' } : null);
        if (photoRevision.current === revision) setPhotos(data?.photo_paths || []);
      }
      setLoaded({ key: loadKey, error: !!error && !unseen && !draft, unseen, partial: unseen || hasPendingBodyCapture(userId, date) });
    }
    void load();
    return () => { alive = false; };
  }, [date, loadKey, userId]);

  useEffect(() => {
    if (!loadError) return;
    const reload = () => setReloadKey((key) => key + 1);
    window.addEventListener('online', reload);
    return () => window.removeEventListener('online', reload);
  }, [loadError]);

  useEffect(() => subscribeOffline(change => {
    if (change?.type !== 'confirmed' || change.op.owner !== userId || change.op.mutation.p_resource !== 'offline_body_capture' ||
      change.op.mutation.p_body.p_day !== date || dirty.current || writes.current.has(date)) return;
    setReloadKey(key => key + 1);
  }), [date, userId]);

  // Signed URLs for the thumbnails (private bucket: not visible without a signed URL).
  // Regenerated whenever the photo set or the day changes.
  const photoKey = photos.join('|');
  const photoUrls = signedPhotos.key === photoKey ? signedPhotos.map : {};
  useEffect(() => {
    if (!photos.length) return;
    let alive = true;
    supabase.storage
      .from('body-photos')
      .createSignedUrls(photos, 3600)
      .then(({ data }) => {
        if (!alive || !data) return;
        const map = {};
        data.forEach((d) => {
          if (d.signedUrl) map[d.path] = d.signedUrl;
        });
        setSignedPhotos({ key: photoKey, map });
      });
    return () => {
      alive = false;
    };
  }, [photos, photoKey]);

  function loadHistory() {
    const start = addDaysISO(todayISO(), -(HISTORY_DAYS - 1));
    supabase
      .from('body_metrics')
      .select('id, owner, day, metrics, note, photo_paths')
      .gte('day', start)
      .order('day')
      .then(({ data }) => setHistory(data || []));
  }
  useEffect(loadHistory, []);

  function stageDraft(change) {
    if (!ready || !userId) return;
    setSavedFlash(null);
    const base = baselines.current.get(date);
    const prior = drafts.current.get(date);
    const fields = change(prior?.fields ?? base);
    const draft = sameBodyFields(base, fields) && !writes.current.has(date)
      ? null : { owner: userId, day: date, base, fields, writer: draftWriter,
        ...(loaded.unseen ? { captureId: crypto.randomUUID() } : {}) };
    if (draft) drafts.current.set(date, draft);
    else drafts.current.delete(date);
    const persisted = writeBodyDraft(userId, date, draft);
    setDraftStatus(draft ? { day: date, kind: persisted ? 'pending' : 'storage' } : null);
  }

  function stageMetric(key, value) {
    stageDraft((prior) => {
      const metrics = { ...prior.metrics };
      if (value === '') delete metrics[key];
      else metrics[key] = Number(value);
      return { ...prior, metrics };
    });
  }

  function persist(invalid = invalidInputs.size > 0) {
    if (!ready || !userId) return;
    if (invalid) {
      showToast(t('Revisa las medidas. Usa valores de cero o mayores.'));
      return;
    }
    dirty.current = false;
    if (!drafts.current.has(date)) return;
    setSavedFlash(null);
    const pending = (writes.current.get(date) || Promise.resolve()).then(async () => {
      const draft = drafts.current.get(date);
      if (!draft) return;
      const { fields, deleted } = await saveBodyDraft(draft);
      baselines.current.set(date, fields);
      const latest = drafts.current.get(date);
      const next = latest && !sameBodyFields(latest.fields, fields) ? { ...latest, base: fields, captureId: undefined } : null;
      if (draft.captureId) {
        const pendingCapture = hasPendingBodyCapture(userId, date);
        if (!pendingCapture && !next && writes.current.get(date) === pending) setReloadKey(key => key + 1);
        else setLoaded(value => value?.key === loadKey ? { ...value, unseen: false } : value);
      }
      if (next) drafts.current.set(date, next);
      else drafts.current.delete(date);
      const stored = readBodyDraft(userId, date);
      const persisted = stored && stored.writer !== draft.writer ? true : writeBodyDraft(userId, date, next);
      setDraftStatus((status) => status?.day === date ? (next ? { day: date, kind: persisted ? 'pending' : 'storage' } : null) : status);
      if (deleted) {
        setUndoRow((prev) => {
          if (prev?.timer) clearTimeout(prev.timer);
          const timer = setTimeout(() => setUndoRow(null), 5000);
          return { day: date, row: deleted, timer };
        });
      }
      if (!next && writes.current.get(date) === pending) {
        const flash = { date };
        setSavedFlash(flash);
        setTimeout(() => setSavedFlash((saved) => saved === flash ? null : saved), 1200);
      }
      loadHistory();
    }).catch((error) => {
      if (error instanceof BodyDraftConflict) {
        setDraftStatus((status) => status?.day === date ? { day: date, kind: 'conflict' } : status);
      } else showToast(t('Error al guardar.'));
    });
    writes.current.set(date, pending);
    pending.then(() => {
      if (writes.current.get(date) === pending) writes.current.delete(date);
    });
    return pending;
  }

  // Reinserts the row captured by persist() before it was deleted. If still on the
  // same day, it also refreshes the visible form (otherwise, only the DB/history).
  async function undoDeleteRow() {
    if (!undoRow) return;
    clearTimeout(undoRow.timer);
    const { day, row } = undoRow;
    setUndoRow(null);
    const fields = bodyFields(row);
    const { error } = await supabase.from('body_metrics').insert({ id: row.id, owner: userId, day, ...fields });
    if (error) {
      showToast(t('No se pudo deshacer.'));
      return;
    }
    if (day === date && !drafts.current.has(day)) {
      baselines.current.set(day, fields);
      setValues(fieldStrings(fields));
      setNote(fields.note || '');
    }
    loadHistory();
  }

  const setField = (key, raw, badInput) => {
    const invalid = badInput || !Number.isFinite(Number(raw)) || Number(raw) < 0;
    setInvalidInputs((previous) => {
      if (previous.has(key) === invalid) return previous;
      const next = new Set(previous);
      if (invalid) next.add(key);
      else next.delete(key);
      return next;
    });
    if (!invalid) stageMetric(key, raw);
    else setSavedFlash(null);
    dirty.current = true;
    setValues((v) => ({ ...v, [key]: raw }));
  };
  const commit = () => { if (dirty.current) persist(); };
  function discardDraft() {
    if (!writeBodyDraft(userId, date, null)) return showToast(t('No se pudo guardar el borrador en este dispositivo.'));
    drafts.current.delete(date);
    dirty.current = false;
    setInvalidInputs(new Set());
    setDraftStatus(null);
    setReloadKey((key) => key + 1);
  }
  function changeDate(next) {
    if (next === date) return;
    commit();
    dirty.current = false;
    setInvalidInputs(new Set());
    setLoaded(null);
    setSavedFlash(null);
    setDate(next);
  }
  // Leaving the app (iOS PWA, tab switch) does not blur the focused input: save typed
  // edits on hide. Only dirty edits — a form still loading must never delete the row.
  useEffect(() => {
    const onHide = () => { if (document.hidden && dirty.current) persist(); };
    document.addEventListener('visibilitychange', onHide);
    return () => document.removeEventListener('visibilitychange', onHide);
  });

  // Boolean checkpoint (Sleep): checking stores the current threshold as the value (the
  // flag stays self-explanatory if the threshold changes later); unchecking clears it.
  // Persists on tap — the <button> has no onBlur, so the new map is sent, not the closure's.
  const toggleCheck = (m) => {
    const on = !((values[m.key] ?? '') !== '' && Number(values[m.key]) > 0);
    const next = { ...values, [m.key]: on ? String(sleepH) : '' };
    stageMetric(m.key, next[m.key]);
    setValues(next);
    persist();
  };

  async function uploadPhotos(fileList) {
    const scope = bodyPhotoSession(userId);
    const files = Array.from(fileList || []);
    if (!ready || uploading || !scope || !files.length) return;
    setUploading(true);
    try {
      const operations = [];
      for (const file of files) {
        if (scope !== bodyPhotoSession(userId)) return;
        if (!file.type.startsWith('image/')) continue;
        try {
          const blob = await toJpegBlob(file);
          if (blob?.size && blob.size <= 5 * 1024 * 1024) {
            operations.push({ kind: 'add', path: `${userId}/${crypto.randomUUID()}.jpg`, blob });
          }
        } catch {
          // A corrupt or unsupported file does not discard the other photos.
        }
      }
      if (scope !== bodyPhotoSession(userId)) return;
      if (operations.length) await queueBodyPhotos(scope, date, operations);
      if (operations.length < files.length) showToast(t('No se pudieron preparar todas las fotos.'));
    } catch {
      if (scope === bodyPhotoSession(userId)) showToast(t('No se pudo guardar el cambio de foto en este dispositivo.'));
    } finally {
      setUploading(false);
    }
  }

  async function removePhoto({ day, path }) {
    const scope = bodyPhotoSession(userId);
    if (!ready || !scope) return;
    try {
      await queueBodyPhotos(scope, day, [{ kind: 'delete', path }]);
    } catch {
      if (scope === bodyPhotoSession(userId)) showToast(t('No se pudo guardar el cambio de foto en este dispositivo.'));
    }
  }

  const trendMeta = BODY_METRICS.find((m) => m.key === trendKey) || BODY_METRICS[0];
  const trendData = history
    .filter((r) => r.metrics && r.metrics[trendKey] != null && Number.isFinite(Number(r.metrics[trendKey])))
    .map((r) => ({ label: r.day.slice(5), val: Number(r.metrics[trendKey]) }));

  const isToday = date === todayISO();

  // Function that returns JSX (NOT a component): using it as <Field/> would remount it
  // on every keystroke (new function identity per render) and the input would lose focus.
  const fieldFor = (m, showStar = false) => {
    const id = `body-metric-${m.key}`;
    const raw = values[m.key] ?? '';
    const isFav = favs.includes(m.key);
    const star = showStar && (
      <button
        type="button"
        onClick={(e) => { e.preventDefault(); toggleFav(m.key); }}
        aria-pressed={isFav}
        className="grid min-h-[44px] min-w-[44px] shrink-0 place-items-center press"
        aria-label={isFav ? `${t('Quitar')} ${t(m.label)} ${t('de favoritos')}` : `${t('Marcar')} ${t(m.label)} ${t('como favorito')}`}
      >
        <Star size={14} className={isFav ? 'text-accent' : 'text-text-3'} fill={isFav ? 'currentColor' : 'none'} />
      </button>
    );

    if (m.type === 'check') {
      const on = raw !== '' && Number(raw) > 0;
      return (
        <div key={m.key} className="flex flex-col gap-1">
          <span className="text-xs text-text-3 flex items-center justify-between gap-1">
            {t(m.label)}
            {star}
          </span>
          <button
            type="button"
            onClick={() => toggleCheck(m)}
            aria-pressed={on}
            disabled={!ready || !userId}
            className={`flex items-center gap-2 rounded-xl border px-3 min-h-[44px] press text-left ${on ? 'border-accent-deep bg-accent-deep/15' : 'border-border bg-surface-2'}`}
          >
            <Moon size={16} className={on ? 'text-accent' : 'text-text-3'} />
            <span className="text-xs leading-tight">{t('Dormí menos de %n h').replace('%n', on ? raw : sleepH)}</span>
          </button>
        </div>
      );
    }

    const over = raw !== '' && Number(raw) > (BODY_METRIC_MAX[m.key] ?? Infinity);
    return (
      <div key={m.key} className="flex min-w-0 flex-col gap-1">
        <span className="text-xs text-text-3 flex items-center justify-between gap-1">
          <label htmlFor={id} className="min-w-0 [overflow-wrap:anywhere]">
            {t(m.label)}
            {over && <span className="text-danger" title={t('Valor fuera de rango — revísalo')}>⚠</span>}
          </label>
          {star}
        </span>
        <label className="flex items-center gap-1 rounded-xl border border-border bg-surface-2 px-3 min-h-[44px]">
          <input
            id={id}
            aria-describedby={`${id}-unit`}
            ref={m.key === 'peso_kg' ? weightInput : null}
            type="number"
            inputMode="decimal"
            step="0.1"
            min="0"
            value={raw}
            onChange={(e) => setField(m.key, e.target.value, e.target.validity.badInput)}
            onBlur={commit}
            disabled={!ready || !userId}
            placeholder="–"
            className="min-w-0 w-full bg-transparent tabular-nums outline-none"
            aria-label={t(m.label)}
            aria-invalid={invalidInputs.has(m.key) || undefined}
          />
          <span id={`${id}-unit`} className="text-xs text-text-3 shrink-0">{m.unit}</span>
        </label>
      </div>
    );
  };

  const defaults = BODY_METRICS.slice(0, BODY_METRICS_DEFAULT);
  const extra = BODY_METRICS.slice(BODY_METRICS_DEFAULT);
  const favMetrics = extra.filter((m) => favs.includes(m.key));
  // Body-fat % is only captured on bioimpedance days; so that the derived metrics
  // show up on any weighed day, the last known reading from the history is carried
  // forward when the day lacks one (not persisted; it only feeds the computation
  // together with the day's weight). Height is NOT a daily metric: it comes from the
  // Profile (prefs.data.profile.height_cm). The caption declares which inputs were inherited.
  const { height_cm } = useProfile();
  const lastOf = (key) => [...history].reverse().find((r) => r.metrics?.[key] != null)?.metrics[key] ?? null;
  const inherit = (key) => ((values[key] ?? '') !== '' ? values[key] : lastOf(key));
  const derived = derivedBodyMetrics({ ...values, grasa_pct: inherit('grasa_pct') }, height_cm);
  const heredadas = [
    (values.grasa_pct ?? '') === '' && lastOf('grasa_pct') != null ? `${t('grasa')} ${lastOf('grasa_pct')} %` : null,
  ].filter(Boolean);
  const missingHeight = !(Number(height_cm) > 0);
  const showDerived = (values.peso_kg ?? '') !== '';

  return (
    <div className="px-4 pt-4 pb-20 flex flex-col gap-4 lg:max-w-3xl lg:mx-auto">
      {/* Date navigation (same pattern as Today) */}
      <div className="flex items-center justify-between">
        <button onClick={() => changeDate(addDaysISO(date, -1))} className="w-11 h-11 grid place-items-center press" aria-label={t('Día anterior')}>
          <ChevronLeft size={22} />
        </button>
        <div className="relative flex-1 flex items-center justify-center min-h-[44px]">
          <input
            type="date"
            value={date}
            onChange={(e) => e.target.value && changeDate(e.target.value)}
            onClick={openDatePicker}
            className="absolute inset-0 w-full opacity-0 cursor-pointer"
            aria-label={t('Elegir fecha')}
          />
          <span className="pointer-events-none font-display text-lg">
            {isToday
              ? t('Hoy')
              : new Date(date + 'T00:00').toLocaleDateString(locale(), { weekday: 'short', day: 'numeric', month: 'short' })}
          </span>
        </div>
        <button onClick={() => changeDate(addDaysISO(date, 1))} className="w-11 h-11 grid place-items-center press" aria-label={t('Día siguiente')}>
          <ChevronRight size={22} />
        </button>
      </div>

      {/* Day capture */}
      <section className="rounded-2xl bg-surface border border-border p-4 flex flex-col gap-3">
        <div className="flex items-center justify-between">
          <p className="text-sm text-text-3">{t('Medidas del día')}</p>
          {ready && savedFlash?.date === date && <span className="text-xs text-accent">{t('Guardado.')}</span>}
        </div>
        {!ready && (loadError ? (
          <div className="flex items-center gap-2 text-sm text-warn" role="status">
            <span>{t('No se pudieron cargar las medidas.')}</span>
            <button onClick={() => setReloadKey((key) => key + 1)} className="min-h-[44px] px-2 underline press">{t('Reintentar')}</button>
          </div>
        ) : <p className="text-sm text-text-3" role="status">{t('Cargando…')}</p>)}
        {ready && loaded.partial && <p className="text-sm text-text-3" role="status">{t('Este día aún no está descargado. Puedes registrar medidas y una nota.')}</p>}
        {ready && draftStatus?.day === date && (
          <div className="flex flex-wrap items-center gap-x-2 text-sm text-warn" role="status">
            <span>{t(draftStatus.kind === 'conflict' ? 'Las medidas cambiaron en otra sesión. Tu borrador sigue disponible.'
              : draftStatus.kind === 'storage' ? 'No se pudo guardar el borrador en este dispositivo.'
                : 'Borrador de medidas pendiente de guardar.')}</span>
            {draftStatus.kind === 'conflict'
              ? <button type="button" onClick={discardDraft} className="min-h-[44px] px-2 underline press">{t('Descartar borrador y recargar')}</button>
              : <button type="button" onClick={() => persist()} className="min-h-[44px] px-2 underline press">{t('Reintentar')}</button>}
          </div>
        )}
        <div className="grid grid-cols-[repeat(auto-fit,minmax(min(100%,9rem),1fr))] sm:grid-cols-3 gap-3">
          {defaults.map((m) => fieldFor(m))}
          {favMetrics.map((m) => fieldFor(m, true))}
        </div>

        {/* Read-only derived metrics: computed from weight/fat/height, never stored. */}
        {showDerived && (
          <div className="flex flex-col gap-2">
            <p className="text-xs text-text-3 pt-1">{t('Derivadas')}</p>
            <div className="grid grid-cols-[repeat(auto-fit,minmax(min(100%,9rem),1fr))] sm:grid-cols-3 gap-3">
              {DERIVED_BODY.map((d) => (
                <div key={d.key} className="flex flex-col gap-1">
                  <span className="text-xs text-text-3 flex items-center gap-1">
                    {t(d.label)}
                    <Hint text={`${t(d.label)} = ${t(d.formula)}`}>
                      <HelpCircle size={12} className="text-text-3" aria-label={t('Ver fórmula')} />
                    </Hint>
                  </span>
                  <div className="flex items-center gap-1 rounded-xl border border-border border-dashed bg-surface-2 px-3 min-h-[44px]">
                    <span className="w-full tabular-nums text-text-2">{derived[d.key] != null ? derived[d.key] : '–'}</span>
                    <span className="text-xs text-text-3 shrink-0">{d.unit}</span>
                  </div>
                </div>
              ))}
            </div>
            {heredadas.length > 0 && (
              <p className="text-[11px] text-text-3" style={{ margin: 0 }}>
                {t('Se calculan con tu peso del día y tu última %s registrada.').replace('%s', heredadas.join(` ${t('y')} `))}
              </p>
            )}
            {missingHeight && (
              <p className="text-[11px] text-text-3" style={{ margin: 0 }}>
                {t('IMC y FFMI requieren tu altura — regístrala en tu Perfil (menú de usuario).')}
              </p>
            )}
          </div>
        )}

        {showMore && (
          <>
            <p className="text-xs text-text-3">{t('★ = favorito: aparece arriba junto a los principales.')}</p>
            {GROUPS.map((cat) => {
              const items = extra.filter((m) => m.cat === cat && !favs.includes(m.key));
              if (!items.length) return null;
              return (
                <div key={cat} className="flex flex-col gap-2">
                  <p className="text-xs text-text-3 pt-1">{t(cat)}</p>
                  <div className="grid grid-cols-[repeat(auto-fit,minmax(min(100%,9rem),1fr))] sm:grid-cols-3 gap-3">{items.map((m) => fieldFor(m, true))}</div>
                </div>
              );
            })}
          </>
        )}

        <button
          onClick={() => setShowMore((s) => !s)}
          className="self-start text-xs text-accent min-h-[44px] press"
        >
          {showMore ? t('Menos medidas ▴') : t('Más medidas ▾')}
        </button>

        <label className="flex flex-col gap-1">
          <span className="text-xs text-text-3">{t('Nota')}</span>
          <textarea
            value={note}
            disabled={!ready || !userId}
            onChange={(e) => {
              const next = e.target.value;
              stageDraft((prior) => ({ ...prior, note: next.trim() || null }));
              dirty.current = true;
              setNote(next);
            }}
            onBlur={commit}
            rows={2}
            placeholder={t('Contexto del día (opcional)')}
            className="rounded-xl border border-border bg-surface-2 px-3 py-2 outline-none resize-y"
          />
        </label>
      </section>

      {/* Progress photos */}
      <section
        onDragOver={(e) => { e.preventDefault(); setPhotoDrag(true); }}
        onDragLeave={(e) => { e.preventDefault(); setPhotoDrag(false); }}
        onDrop={(e) => { e.preventDefault(); setPhotoDrag(false); uploadPhotos(e.dataTransfer.files); }}
        className={`rounded-2xl bg-surface border p-4 flex flex-col gap-3 ${photoDrag ? 'border-accent-deep ring-1 ring-accent-deep' : 'border-border'}`}
      >
        <div className="flex items-center justify-between">
          <p className="text-sm text-text-3">{t('Fotos de progreso')}</p>
          {uploading && <span role="status" className="text-xs text-accent">{t('Preparando fotos…')}</span>}
        </div>
        {photoSync.owner === userId && (pendingPhotos.length > 0 || photoSync.storageError) && (
          <div className="flex items-center justify-between gap-2 text-xs text-text-2">
            <p role="status">{t(photoSync.storageError ? 'No se pudieron leer los cambios de fotos pendientes.'
              : photoSync.syncing ? 'Sincronizando fotos…' : 'Hay cambios de fotos pendientes en este dispositivo.')}</p>
            {!photoSync.syncing && (
              <button type="button" onClick={() => retryBodyPhotos()} className="min-h-[44px] text-accent press">
                {t('Reintentar')}
              </button>
            )}
          </div>
        )}
        {photos.length > 0 && (
          <div className="grid grid-cols-3 gap-2">
            {photos.map((p) => (
              <div key={p} className="relative aspect-square rounded-xl overflow-hidden bg-surface-2">
                {photoUrls[p] && (
                  <a href={photoUrls[p]} target="_blank" rel="noreferrer" className="block w-full h-full">
                    <img src={photoUrls[p]} alt={t('Foto de progreso')} className="w-full h-full object-cover" />
                  </a>
                )}
                <button
                  onClick={() => setConfirmPhoto({ day: date, path: p })}
                  aria-label={t('Eliminar foto')}
                  disabled={pendingPhotos.some(({ day, path }) => day === date && path === p)}
                  className="absolute top-1 right-1 h-11 w-11 flex items-center justify-center rounded-full bg-black/55 text-white press disabled:opacity-50"
                >
                  <X size={16} />
                </button>
              </div>
            ))}
          </div>
        )}
        {isDemo() ? (
          <p className="text-xs text-text-3">{t('En la demo no se pueden subir fotos de progreso.')}</p>
        ) : (
          <label className="self-start inline-flex items-center gap-2 text-sm text-accent min-h-[44px] press cursor-pointer">
            <Camera size={18} />
            {t('Añadir fotos')}
            <input
              type="file"
              accept="image/*"
              multiple
              disabled={!ready || uploading}
              className="hidden"
              onChange={(e) => {
                uploadPhotos(e.target.files);
                e.target.value = '';
              }}
            />
          </label>
        )}
      </section>

      {/* Trend */}
      <section className="rounded-2xl bg-surface border border-border p-4 flex flex-col gap-2">
        <div className="flex items-center justify-between gap-2">
          <p className="text-sm text-text-3">{t('Tendencia')}</p>
          <select
            value={trendKey}
            onChange={(e) => setTrendKey(e.target.value)}
            className="rounded-lg border border-border bg-surface-2 px-2 py-1 text-sm min-h-[36px]"
            aria-label={t('Medida a graficar')}
          >
            {GROUPS.map((cat) => (
              <optgroup key={cat} label={t(cat)}>
                {BODY_METRICS.filter((m) => m.cat === cat && m.type !== 'check').map((m) => (
                  <option key={m.key} value={m.key}>
                    {t(m.label)}
                  </option>
                ))}
              </optgroup>
            ))}
          </select>
        </div>
        {trendData.length >= 2 ? (
          <div className="h-[220px]">
            <ResponsiveContainer width="100%" height="100%">
              <LineChart data={trendData}>
                <CartesianGrid stroke="var(--border)" vertical={false} />
                <XAxis dataKey="label" tick={{ fill: 'var(--text-3)', fontSize: 10 }} />
                <YAxis tick={{ fill: 'var(--text-3)', fontSize: 10 }} width={40} domain={['auto', 'auto']} />
                <Tooltip
                  contentStyle={{ background: 'var(--surface-3)', border: '1px solid var(--border)', color: 'var(--text)' }}
                  formatter={(v) => [`${round(v, 1)} ${trendMeta.unit}`, t(trendMeta.label)]}
                />
                <Line
                  type="monotone"
                  dataKey="val"
                  name={t(trendMeta.label)}
                  stroke="var(--d-prot)"
                  strokeWidth={2}
                  dot={{ r: 2 }}
                  isAnimationActive={!reducedMotion}
                />
              </LineChart>
            </ResponsiveContainer>
          </div>
        ) : (
          <p className="text-sm text-text-2 py-8 text-center">
            {t('Registra esta medida en 2+ días para ver su tendencia.')}
          </p>
        )}
      </section>

      {importing && (
        <ImportSheet
          kind="body"
          onClose={() => setImporting(false)}
          onDone={(n) => {
            setImporting(false);
            showToast(t('%n días importados.').replace('%n', n));
            loadHistory();
            setReloadKey((k) => k + 1);
          }}
        />
      )}
      {confirmPhoto && (
        <ConfirmSheet
          title={t('¿Eliminar la foto?')}
          body={t('Se borra del almacenamiento y no se puede deshacer.')}
          confirmLabel={t('Eliminar foto')}
          onConfirm={() => {
            setConfirmPhoto(null);
            removePhoto(confirmPhoto);
          }}
          onClose={() => setConfirmPhoto(null)}
        />
      )}
      {undoRow && <UndoToast message={t('Medida borrada')} onUndo={undoDeleteRow} />}
      <div role="status" aria-live="polite" aria-atomic="true" className={`pointer-events-none fixed left-4 right-4 z-50 mx-auto max-w-sm lg:left-auto lg:right-6 ${undoRow ? 'bottom-40 lg:bottom-24' : 'bottom-24 lg:bottom-6'}`}>
        {toast && <p className="rounded-xl bg-surface-3 border border-border px-4 py-3 text-center text-sm">{toast}</p>}
      </div>
    </div>
  );
}
