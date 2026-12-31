import { useEffect, useId, useRef, useState } from 'react'
import { Activity, Link2, Search, Unlink } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { isUnsureResult } from '../../utils/unsureResult.js'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Label } from '@/components/shadcn/label'
import { Spinner } from '@/components/shadcn/spinner'
import { Switch } from '@/components/shadcn/switch'
import { cn } from '@/lib/utils'
import ModalShell from '../ui/ModalShell.jsx'
import { PHONE_FULLSCREEN } from '../ui/modalClasses.js'
import { serverText } from './ProblemImages.jsx'
import { thrownResult } from './routineModel.js'
import { LINK_SEARCH_DEBOUNCE_MS, LINK_SEARCH_MAX_CHARS, searchQuery } from './problemMgmtModel.js'
import { MONITOR_TYPES, autoCompleteAllowed, monitorRefKey, monitorTypeText, taskMonitorOf } from './monitorEvidenceModel.js'
import { autoBlockedByQuality, withTaskMonitor } from './templateEditorModel.js'

const ACTION = 'pointer-coarse:min-h-10'
const WRAP_BADGE = 'h-auto whitespace-normal rounded-md overflow-visible'

/** Aramadan gelen satır şablon bağına uygun mu: izleme türü bilinen ve kimliği olan izleme. */
function pickable(it) {
  return !!it && it.kind === 'MONITOR' && MONITOR_TYPES.includes(it.type) && it.id != null
}

function detailText(t, type, info) {
  const bits = [monitorTypeText(t, type)]
  if (info?.target && info.target !== info.name) bits.push(info.target)
  if (info?.active === false) bits.push(t('or.mon.paused'))
  return bits.join(' · ')
}

/**
 * Takımın izlemesi için arama penceresi (N-B): bağ seçicisi araması `scope=team` ile — yalnız rutinin takımına (SY ya da UG)
 * ait ve okuyanın görebildiği izlemeler. Yazmayı {@link LINK_SEARCH_DEBOUNCE_MS} ms bekler; eski istek iptal edilir, geç
 * yanıt yok sayılır; istek istemcide 20 sn sınırlıdır.
 */
export function MonitorPickDialog({ open, onClose, teamId, onPick }) {
  const t = useT()
  const baseId = useId()
  const [q, setQ] = useState('')
  const [state, setState] = useState({ status: 'idle', items: [] })   // idle | loading | ok | failed
  const seq = useRef(0)
  const alive = useRef(true)

  useEffect(() => {
    alive.current = true
    return () => { alive.current = false; seq.current += 1 }
  }, [])

  useEffect(() => {
    if (!open) return undefined
    const query = searchQuery('MONITOR', q)
    const my = ++seq.current
    if (!query) { setState({ status: 'idle', items: [] }); return undefined }
    setState((s) => ({ status: 'loading', items: s.items }))
    const ctrl = new AbortController()
    const timer = setTimeout(async () => {
      let res
      try {
        res = await api.oncallRoutines.linkSearch(teamId, { kind: 'monitor', q: query, scope: 'team' }, { signal: ctrl.signal })
      } catch (e) {
        res = thrownResult(e)
      }
      if (!alive.current || my !== seq.current || res === null) return
      if (res?.success) {
        const items = Array.isArray(res.data?.items) ? res.data.items.filter(pickable) : []
        setState({ status: 'ok', items, truncated: res.data?.truncated === true })
      } else {
        setState({ status: 'failed', items: [], res })
      }
    }, LINK_SEARCH_DEBOUNCE_MS)
    return () => { clearTimeout(timer); ctrl.abort() }
  }, [open, q, teamId])

  const inputId = `${baseId}-q`
  return (
    <ModalShell open={open} onClose={onClose} size="md" icon={Activity} scrollBody title={t('or.mon.tpl.pickTitle')}
      className={PHONE_FULLSCREEN}
      footer={(
        <div className="flex justify-end">
          <Button type="button" variant="ghost" className={ACTION} onClick={onClose}>{t('or.cancel')}</Button>
        </div>
      )}>
      <div data-slot="or-tpl-monitor-dialog" data-state={state.status} className="flex min-w-0 flex-col gap-3">
        <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('or.mon.tpl.pickIntro')}</p>
        <div className="flex min-w-0 flex-col gap-1.5">
          <Label htmlFor={inputId}>{t('or.pm.searchMonitor')}</Label>
          <div className="relative">
            <Search aria-hidden="true" className="pointer-events-none absolute top-1/2 left-2.5 size-4 -translate-y-1/2 text-muted-foreground" />
            <Input id={inputId} value={q} maxLength={LINK_SEARCH_MAX_CHARS} autoComplete="off" data-slot="or-tpl-monitor-search"
              className="pl-8 pointer-coarse:h-10" placeholder={t('or.pm.searchMonitorPh')}
              onChange={(e) => setQ(e.target.value)} />
          </div>
        </div>
        <div aria-live="polite" className="sr-only">
          {state.status === 'ok' ? t('or.pm.resultCount', state.items.length) : ''}
          {state.status === 'ok' && state.truncated ? ` ${t('or.pm.truncated')}` : ''}
        </div>
        {state.status === 'idle' && (
          <p className="m-0 text-sm text-muted-foreground" data-slot="or-tpl-monitor-hint">{t('or.pm.typeMonitor')}</p>
        )}
        {state.status === 'loading' && state.items.length === 0 && (
          <p className="m-0 flex items-center gap-2 text-sm text-muted-foreground"><Spinner />{t('or.pm.searching')}</p>
        )}
        {state.status === 'failed' && (
          <p className="m-0 text-sm text-destructive [overflow-wrap:anywhere]" data-slot="or-tpl-monitor-failed" role="alert">
            {isUnsureResult(state.res) ? t('or.pm.searchFailed') : serverText(state.res, t, 'or.pm.searchFailed')}
          </p>
        )}
        {state.status === 'ok' && state.items.length === 0 && !state.truncated && (
          <p className="m-0 text-sm text-muted-foreground" data-slot="or-tpl-monitor-empty">{t('or.mon.tpl.noResult')}</p>
        )}
        {state.status === 'ok' && state.truncated && (
          <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]" data-slot="or-tpl-monitor-truncated">
            {state.items.length === 0 ? t('or.pm.truncatedEmpty') : t('or.pm.truncated')}
          </p>
        )}
        {state.items.length > 0 && (
          <ul className="m-0 flex list-none flex-col gap-1.5 p-0" data-slot="or-tpl-monitor-results"
            aria-busy={state.status === 'loading' ? 'true' : undefined}>
            {state.items.map((it) => (
              <li key={`${it.type}:${it.id}`}>
                <Button type="button" variant="outline" data-slot="or-tpl-monitor-option" data-type={it.type} data-id={it.id}
                  className={cn('h-auto w-full items-start justify-start whitespace-normal py-2 text-left', ACTION)}
                  onClick={() => onPick(it)}>
                  <Link2 aria-hidden="true" className="mt-0.5" />
                  <span className="flex min-w-0 flex-col items-start">
                    <span className="font-medium [overflow-wrap:anywhere]">{it.name || `#${it.id}`}</span>
                    <span className="text-xs font-normal text-muted-foreground [overflow-wrap:anywhere]">{detailText(t, it.type, it)}</span>
                  </span>
                </Button>
              </li>
            ))}
          </ul>
        )}
      </div>
    </ModalShell>
  )
}

/**
 * Görevin izleme bağı (N-B, 2026-12-25): takımın TEK bir izlemesi (12 türden biri). Gün sayfasında "Şimdi kontrol et"
 * bu izlemeyi kontrol eder ve sonucu kanıt olarak göreve ekler. "Otomatik tamamla" isteğe bağlıdır (varsayılan kapalı):
 * takım ayarı da açıksa izleme görev saatinde sağlıklı sonuç verince görev "SiteMonitor (otomatik)" adına tiklenir —
 * sertifika kayıtlarında ve kanıt / zorunlu ölçüm / dört göz / sistem doğrulaması isteyen görevde kullanılamaz.
 *
 * <p>Ad / hedef şablon okumasının `monitor_refs` haritasından gelir (`refs`); bu oturumda seçilen izlemenin bilgisi yerel
 * tutulur. Bilinmeyen (okunamadı) / silinmiş / görme izni olmayan bağ adıyla değil durumuyla gösterilir — sessizce silinmez.
 */
export default function TaskMonitorPicker({ teamId, task, tp, errors, locked, refs = null, onChange }) {
  const t = useT()
  const uid = useId()
  const [open, setOpen] = useState(false)
  const [picked, setPicked] = useState(null)   // {key, name, target, active}
  const ref = taskMonitorOf(task)
  const key = monitorRefKey(ref)
  const known = refs && key ? refs[key] : null
  const info = picked && picked.key === key ? picked : known
  const linkErr = errors[`${tp}.monitor`] || errors[`${tp}.monitor.type`] || errors[`${tp}.monitor.id`]
  const autoErr = errors[`${tp}.monitor.auto_complete`]
  const blocked = autoBlockedByQuality(task)
  const allowed = !!ref && autoCompleteAllowed(ref.type)
  const autoOn = ref?.auto_complete === true
  // Açık seçim kapatılabilsin diye düğme açıkken engellenmez (hata alanın altında görünür)
  const autoDisabled = locked || !ref || ((!allowed || blocked) && !autoOn)
  const autoReason = !ref ? null : !allowed ? t('or.mon.tpl.autoSsl') : blocked ? t('or.mon.tpl.autoBlocked') : null
  const errId = `${uid}-err`
  const autoErrId = `${uid}-aerr`
  const hintId = `${uid}-hint`

  let nameText
  let state = 'none'
  if (ref) {
    if (info?.name) { nameText = info.name; state = 'ok' } else if (info?.hidden) { nameText = t('or.mon.hidden', monitorTypeText(t, ref.type)); state = 'hidden' } else if (info?.missing) { nameText = t('or.mon.missing', monitorTypeText(t, ref.type)); state = 'missing' } else if (info?.unavailable) { nameText = t('or.mon.unavailable', monitorTypeText(t, ref.type)); state = 'unavailable' } else { nameText = `${monitorTypeText(t, ref.type)} #${ref.id}`; state = 'unknown' }
  }

  function pick(it) {
    setOpen(false)
    setPicked({ key: monitorRefKey({ type: it.type, id: it.id }), name: it.name || null, target: it.target || null, active: it.active })
    const next = withTaskMonitor(task, { type: it.type, id: it.id })
    if (next !== task) onChange({ monitor: next.monitor }, ['monitor', 'monitor.type', 'monitor.id', 'monitor.auto_complete'])
  }

  function clear() {
    const next = withTaskMonitor(task, null)
    if (next !== task) onChange((cur) => withTaskMonitorPatch(cur, null), ['monitor', 'monitor.type', 'monitor.id', 'monitor.auto_complete'])
  }

  function setAuto(v) {
    onChange((cur) => withTaskMonitorPatch(cur, undefined, v === true), ['monitor.auto_complete'])
  }

  return (
    <div data-slot="or-tpl-monitor" data-field={`${tp}.monitor`} data-state={state} data-auto={autoOn ? 'true' : 'false'}
      className="flex min-w-0 flex-col gap-2 rounded-md border border-border p-3 @lg:col-span-2">
      <div className="flex min-w-0 flex-wrap items-center gap-2">
        <span id={`${uid}-label`} className="text-sm font-semibold">{t('or.mon.tpl.label')}</span>
        {autoOn && <Badge variant="secondary" className={WRAP_BADGE} data-slot="or-tpl-monitor-auto-badge">{t('or.mon.autoShort')}</Badge>}
      </div>
      <p id={hintId} className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('or.mon.tpl.hint')}</p>
      {ref ? (
        <div className="flex min-w-0 flex-wrap items-start gap-2" data-slot="or-tpl-monitor-current">
          <span className="flex min-w-0 flex-1 basis-56 flex-col">
            <span className={cn('text-sm font-medium [overflow-wrap:anywhere]', state !== 'ok' && state !== 'unknown' && 'text-muted-foreground')}
              data-slot="or-tpl-monitor-name">{nameText}</span>
            <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{detailText(t, ref.type, state === 'ok' ? info : null)}</span>
          </span>
          {!locked && (
            <span className="flex shrink-0 flex-wrap gap-1.5">
              <Button type="button" size="sm" variant="outline" className={ACTION} data-slot="or-tpl-monitor-change"
                aria-describedby={linkErr ? errId : undefined} onClick={() => setOpen(true)}>
                <Link2 aria-hidden="true" />{t('or.mon.tpl.change')}
              </Button>
              <Button type="button" size="sm" variant="ghost" className={cn('text-destructive hover:text-destructive', ACTION)}
                data-slot="or-tpl-monitor-clear" onClick={clear}>
                <Unlink aria-hidden="true" />{t('or.mon.tpl.clear')}
              </Button>
            </span>
          )}
        </div>
      ) : (
        <div className="flex min-w-0 flex-wrap items-center gap-2">
          <span className="text-sm text-muted-foreground" data-slot="or-tpl-monitor-none">{t('or.mon.tpl.none')}</span>
          {!locked && teamId != null && (
            <Button type="button" size="sm" variant="outline" className={ACTION} data-slot="or-tpl-monitor-pick"
              aria-describedby={linkErr ? errId : hintId} onClick={() => setOpen(true)}>
              <Link2 aria-hidden="true" />{t('or.mon.tpl.pick')}
            </Button>
          )}
        </div>
      )}
      {linkErr && <p id={errId} role="alert" className="m-0 text-xs text-destructive [overflow-wrap:anywhere]" data-slot="or-tpl-monitor-error">{linkErr}</p>}
      {ref && (
        <div data-field={`${tp}.monitor.auto_complete`} className="flex min-w-0 flex-col gap-1">
          <div className="flex items-center gap-2">
            <Switch id={`${uid}-auto`} checked={autoOn} disabled={autoDisabled} data-slot="or-tpl-monitor-auto"
              aria-describedby={[autoErr ? autoErrId : null, `${uid}-ahint`].filter(Boolean).join(' ')}
              aria-invalid={autoErr ? true : undefined} onCheckedChange={setAuto} />
            <Label htmlFor={`${uid}-auto`} className="text-sm font-normal">{t('or.mon.tpl.auto')}</Label>
          </div>
          <p id={`${uid}-ahint`} className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="or-tpl-monitor-auto-hint">
            {autoReason || t('or.mon.autoHint')}
          </p>
          {autoErr && <p id={autoErrId} role="alert" className="m-0 text-xs text-destructive [overflow-wrap:anywhere]">{autoErr}</p>}
        </div>
      )}
      {open && <MonitorPickDialog open={open} onClose={() => setOpen(false)} teamId={teamId} onPick={pick} />}
    </div>
  )
}

/** `updateTask` için işlevsel yama: bağı değiştirir; değişmediyse boş yama (görev nesnesi korunur). */
function withTaskMonitorPatch(cur, ref, auto) {
  const next = withTaskMonitor(cur, ref, auto)
  if (next === cur) return {}
  if (!('monitor' in next)) return { monitor: undefined }
  return { monitor: next.monitor }
}
