import { useEffect, useId, useRef, useState } from 'react'
import { AlertTriangle, BellRing, Link2, Link2Off, Repeat, Search, Timer, Unlink } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { navigateTo } from '../../utils/navigate.js'
import { serverFieldErrors } from '../../utils/formErrors.js'
import { isUnsureResult } from '../../utils/unsureResult.js'
import { alertTypeLabel } from '../../utils/alertTypeMeta.js'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Label } from '@/components/shadcn/label'
import { Spinner } from '@/components/shadcn/spinner'
import { ToggleGroup, ToggleGroupItem } from '@/components/shadcn/toggle-group'
import { cn } from '@/lib/utils'
import ModalShell from '../ui/ModalShell.jsx'
import { PHONE_FULLSCREEN } from '../ui/modalClasses.js'
import { useToast } from '../ui/Toast.jsx'
import { serverText } from './ProblemImages.jsx'
import { codeOf, thrownResult } from './routineModel.js'
import {
  LINK_SEARCH_DEBOUNCE_MS, LINK_SEARCH_MAX_CHARS, linkBody, linkState, linkTarget, monitorTypeLabel, recurringText, searchQuery,
  slaText, slaView,
} from './problemMgmtModel.js'

const ACTION = 'pointer-coarse:min-h-10'
/** Ton → shadcn rozet türü (önem rozetiyle aynı aile: dikkat / tehlike; süre içinde nötr çerçeve). */
const TONE_VARIANT = Object.freeze({ neutral: 'outline', warning: 'warning', destructive: 'destructive' })

/**
 * Çözüm süresi rozeti (paket B) — takım ayarı açık ve sorun açıkken sunucu `sla` gönderir. Süre içinde nötr ("3 sa kaldı"),
 * dolunca dikkat ("Çözüm süresi doldu · 2 sa geçti"), iki katında tehlike. Alan yoksa hiçbir şey çizilmez (kartın bugünkü
 * yaş metni kalır). Metin + simge (renk tek başına bilgi taşımaz).
 */
export function SlaBadge({ sla, now, className }) {
  const t = useT()
  const v = slaView(sla, now ?? Date.now())
  if (!v) return null
  return (
    <Badge variant={TONE_VARIANT[v.tone]} data-slot="or-problem-sla" data-state={v.state} data-tone={v.tone}
      title={t('or.pm.slaTitle', v.hours)}
      className={cn('h-auto gap-1 rounded-md py-0.5 whitespace-normal overflow-visible font-medium [overflow-wrap:anywhere]',
        v.tone === 'neutral' && 'text-muted-foreground', className)}>
      {v.state === 'ok' ? <Timer aria-hidden="true" /> : <AlertTriangle aria-hidden="true" />}{slaText(t, v)}
    </Badge>
  )
}

/**
 * Tekrarlayan sorun notu (paket B) — aynı görevde eşik kadar sorun açıldıysa sunucu `recurring` gönderir. Öneri: olay kaydı /
 * postmortem aç; `action` (olay kaydı düğmesi) verilirse notun içinde durur.
 */
export function RecurringNote({ recurring, hasIncident = false, action = null }) {
  const t = useT()
  const text = recurringText(t, recurring)
  if (!text) return null
  return (
    <div className="flex min-w-0 flex-col gap-2 rounded-md border border-warning/40 bg-warning/10 px-2.5 py-2" data-slot="or-problem-recurring">
      <p className="m-0 flex min-w-0 items-start gap-1.5 text-sm [overflow-wrap:anywhere]">
        <Repeat aria-hidden="true" className="mt-0.5 size-4 shrink-0 text-warning" />
        <span><span className="font-medium">{t('or.pm.recurringBadge')}</span> — {text}</span>
      </p>
      <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
        {hasIncident ? t('or.pm.recurringHasIncident') : t('or.pm.recurringHint')}
      </p>
      {action && <div className="flex min-w-0 flex-wrap gap-2">{action}</div>}
    </div>
  )
}

/** Bağlı kaydın tek satırlık açıklaması (tür · hedef / alarm türü). */
function linkDetail(t, link) {
  if (link.kind === 'ALERT') {
    const bits = [t('or.pm.alertNo', link.id)]
    // Alarm türünün okunur adı (ham kod gösterilmez; çevirisi olmayan yeni tür enum adıyla düşer)
    if (link.alert_type) bits.push(alertTypeLabel(t, link.alert_type))
    if (link.resolved === true) bits.push(t('or.pm.alertResolved'))
    return bits.join(' · ')
  }
  const bits = [monitorTypeLabel(t, link.type)]
  if (link.target && link.target !== link.name) bits.push(link.target)
  if (link.active === false) bits.push(t('or.pm.monitorPaused'))
  return bits.join(' · ')
}

/**
 * Bağ çipi (paket B): görünür kayıt → tek tıkla açılır (izleme detayı / Sertifika Panosu kartı / Alarm Geçmişi); görülemeyen →
 * yalnız "görme yetkin yok" (ad / kimlik YOK); silinmiş / okunamadı → düz metin.
 */
export function LinkChip({ link }) {
  const t = useT()
  const state = linkState(link)
  if (!state) return null
  if (state !== 'visible') {
    const key = state === 'hidden' ? 'or.pm.linkHidden' : state === 'missing' ? 'or.pm.linkMissing' : 'or.pm.linkUnavailable'
    return (
      <Badge variant="outline" data-slot="or-problem-link" data-state={state}
        className="h-auto max-w-full shrink gap-1 rounded-md py-1 whitespace-normal overflow-visible text-muted-foreground [overflow-wrap:anywhere]">
        <Link2Off aria-hidden="true" />{t(key)}
      </Badge>
    )
  }
  const target = linkTarget(link)
  const label = link.kind === 'ALERT' ? t('or.pm.linkAlert', link.name || t('or.pm.alertNo', link.id)) : t('or.pm.linkMonitor', link.name || '—')
  const body = (
    <span className="flex min-w-0 flex-col items-start text-left">
      <span className="font-medium [overflow-wrap:anywhere]">{label}</span>
      <span className="text-xs font-normal text-muted-foreground [overflow-wrap:anywhere]">{linkDetail(t, link)}</span>
    </span>
  )
  if (!target) {
    return (
      <div data-slot="or-problem-link" data-state="visible" className="flex min-w-0 max-w-full items-start gap-1.5 rounded-md border px-2.5 py-1.5 text-sm">
        <Link2 aria-hidden="true" className="mt-0.5 size-4 shrink-0" />{body}
      </div>
    )
  }
  return (
    <Button type="button" variant="outline" size="sm" data-slot="or-problem-link" data-state="visible" data-kind={link.kind}
      className={cn('h-auto min-h-8 max-w-full shrink items-start justify-start whitespace-normal py-1.5 text-left', ACTION)}
      onClick={() => navigateTo(target.tab, target.params)}>
      <Link2 aria-hidden="true" className="mt-0.5" />{body}
    </Button>
  )
}

/** Yanıttan sorun (`{problem}`); yoksa null. */
function problemOf(res) {
  const d = res?.data?.problem ?? res?.data
  return d && typeof d === 'object' && d.id != null ? d : null
}

/**
 * Bağ seçici (paket B): izleme ya da alarm arar (yalnız görebildiklerin), seçileni bağlar; varsa bağı kaldırır. Arama yazmayı
 * {@link LINK_SEARCH_DEBOUNCE_MS} ms bekler, eski istek iptal edilir, geç yanıt yok sayılır; istek 20 sn sınırlıdır.
 */
export function ProblemLinkDialog({ open, onClose, teamId, problem, onChange }) {
  const t = useT()
  const toast = useToast()
  const baseId = useId()
  const [kind, setKind] = useState(problem?.link?.kind === 'ALERT' ? 'ALERT' : 'MONITOR')
  const [q, setQ] = useState('')
  const [state, setState] = useState({ status: 'idle', items: [] })   // idle | loading | ok | failed
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(null)
  const seq = useRef(0)
  const alive = useRef(true)

  useEffect(() => {
    alive.current = true
    return () => { alive.current = false; seq.current += 1 }
  }, [])

  useEffect(() => {
    if (!open) return undefined
    const query = searchQuery(kind, q)
    const my = ++seq.current
    if (!query) { setState({ status: 'idle', items: [] }); return undefined }
    setState((s) => ({ status: 'loading', items: s.items }))
    const ctrl = new AbortController()
    const timer = setTimeout(async () => {
      let res
      try {
        res = await api.oncallRoutines.linkSearch(teamId, { kind: kind.toLowerCase(), q: query }, { signal: ctrl.signal })
      } catch (e) {
        res = thrownResult(e)
      }
      if (!alive.current || my !== seq.current || res === null) return
      if (res?.success) {
        const items = Array.isArray(res.data?.items) ? res.data.items.filter((x) => x && x.id != null) : []
        // truncated: sunucu sınırı doldu, eşleşen başka kayıt olabilir — "eşleşen yok" denmez (inceleme B4)
        setState({ status: 'ok', items, truncated: res.data?.truncated === true })
      } else {
        setState({ status: 'failed', items: [], res })
      }
    }, LINK_SEARCH_DEBOUNCE_MS)
    return () => { clearTimeout(timer); ctrl.abort() }
  }, [open, kind, q, teamId])

  async function save(item) {
    if (busy) return
    setBusy(true)
    setError(null)
    let res
    try {
      res = await api.oncallRoutines.linkProblem(problem.id, linkBody(problem.version, item))
    } catch (e) {
      res = thrownResult(e)
    } finally {
      if (alive.current) setBusy(false)
    }
    if (!alive.current) return
    if (res === null) return
    if (res?.success) {
      const next = problemOf(res)
      if (next) onChange(next)
      toast.success(item ? t('or.pm.linkSaved') : t('or.pm.linkCleared'))
      onClose()
      return
    }
    const code = codeOf(res)
    if (code === 'CONCURRENT_MODIFICATION' && res.current?.id != null) {
      onChange(res.current)
      setError(t('or.pm.linkChanged'))
      return
    }
    const fields = serverFieldErrors(res)
    if (fields) { setError(fields.link || Object.values(fields)[0]); return }
    setError(isUnsureResult(res) ? t('or.pm.linkUnsure') : serverText(res, t, 'or.pm.linkRefused'))
  }

  const hasLink = !!problem?.link
  const inputId = `${baseId}-q`
  const kindLabelId = `${baseId}-kind`
  return (
    <ModalShell open={open} onClose={busy ? () => {} : onClose} busy={busy} size="md" icon={Link2} scrollBody
      title={t('or.pm.linkTitle')} className={PHONE_FULLSCREEN}
      footer={(
        <div className="flex flex-wrap items-center justify-between gap-2">
          {hasLink ? (
            <Button type="button" variant="ghost" className={cn('text-destructive hover:text-destructive', ACTION)} disabled={busy}
              data-slot="or-problem-link-clear" onClick={() => save(null)}>
              <Unlink aria-hidden="true" />{t('or.pm.linkClear')}
            </Button>
          ) : <span />}
          <Button type="button" variant="ghost" className={ACTION} disabled={busy} onClick={onClose}>{t('or.cancel')}</Button>
        </div>
      )}>
      <div data-slot="or-problem-link-dialog" data-state={state.status} className="flex min-w-0 flex-col gap-3">
        <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('or.pm.linkIntro')}</p>
        <div className="flex min-w-0 flex-wrap items-center gap-x-3 gap-y-1.5">
          <span id={kindLabelId} className="text-xs font-medium text-muted-foreground">{t('or.pm.linkKind')}</span>
          <ToggleGroup type="single" variant="outline" size="sm" value={kind} aria-labelledby={kindLabelId} disabled={busy}
            onValueChange={(v) => { if (v) { setKind(v); setError(null) } }} data-slot="or-problem-link-kind">
            <ToggleGroupItem value="MONITOR" className="px-3 pointer-coarse:h-10">{t('or.pm.kindMonitor')}</ToggleGroupItem>
            <ToggleGroupItem value="ALERT" className="px-3 pointer-coarse:h-10">{t('or.pm.kindAlert')}</ToggleGroupItem>
          </ToggleGroup>
        </div>
        <div className="flex min-w-0 flex-col gap-1.5">
          <Label htmlFor={inputId}>{kind === 'ALERT' ? t('or.pm.searchAlert') : t('or.pm.searchMonitor')}</Label>
          <div className="relative">
            <Search aria-hidden="true" className="pointer-events-none absolute top-1/2 left-2.5 size-4 -translate-y-1/2 text-muted-foreground" />
            <Input id={inputId} value={q} maxLength={LINK_SEARCH_MAX_CHARS} autoComplete="off" data-slot="or-problem-link-search"
              className="pl-8 pointer-coarse:h-10" disabled={busy}
              placeholder={kind === 'ALERT' ? t('or.pm.searchAlertPh') : t('or.pm.searchMonitorPh')}
              onChange={(e) => { setQ(e.target.value); setError(null) }} />
          </div>
        </div>
        {error && <p className="m-0 text-sm text-destructive [overflow-wrap:anywhere]" role="alert" data-slot="or-problem-link-error">{error}</p>}
        <div aria-live="polite" className="sr-only">
          {state.status === 'ok' ? t('or.pm.resultCount', state.items.length) : ''}
          {state.status === 'ok' && state.truncated ? ` ${t('or.pm.truncated')}` : ''}
        </div>
        {state.status === 'idle' && (
          <p className="m-0 text-sm text-muted-foreground" data-slot="or-problem-link-hint">
            {kind === 'ALERT' ? t('or.pm.typeAlert') : t('or.pm.typeMonitor')}
          </p>
        )}
        {state.status === 'loading' && state.items.length === 0 && (
          <p className="m-0 flex items-center gap-2 text-sm text-muted-foreground"><Spinner />{t('or.pm.searching')}</p>
        )}
        {state.status === 'failed' && (
          <p className="m-0 text-sm text-destructive [overflow-wrap:anywhere]" data-slot="or-problem-link-failed" role="alert">
            {isUnsureResult(state.res) ? t('or.pm.searchFailed') : serverText(state.res, t, 'or.pm.searchFailed')}
          </p>
        )}
        {state.status === 'ok' && state.items.length === 0 && !state.truncated && (
          <p className="m-0 text-sm text-muted-foreground" data-slot="or-problem-link-empty">{t('or.pm.noResult')}</p>
        )}
        {state.status === 'ok' && state.truncated && (
          <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]" data-slot="or-problem-link-truncated">
            {state.items.length === 0 ? t('or.pm.truncatedEmpty') : t('or.pm.truncated')}
          </p>
        )}
        {state.items.length > 0 && (
          <ul className="m-0 flex list-none flex-col gap-1.5 p-0" data-slot="or-problem-link-results" aria-busy={state.status === 'loading' ? 'true' : undefined}>
            {state.items.map((it) => (
              <li key={`${it.kind}:${it.type || ''}:${it.id}`}>
                <Button type="button" variant="outline" disabled={busy} data-slot="or-problem-link-option" data-id={it.id}
                  className={cn('h-auto w-full items-start justify-start whitespace-normal py-2 text-left', ACTION)}
                  onClick={() => save(it)}>
                  {it.kind === 'ALERT' ? <BellRing aria-hidden="true" className="mt-0.5" /> : <Link2 aria-hidden="true" className="mt-0.5" />}
                  <span className="flex min-w-0 flex-col items-start">
                    <span className="font-medium [overflow-wrap:anywhere]">{it.name || t('or.pm.alertNo', it.id)}</span>
                    <span className="text-xs font-normal text-muted-foreground [overflow-wrap:anywhere]">{linkDetail(t, it)}</span>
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

/** Kart eylemi: "İzleme / alarma bağla" (bağ varsa "Bağı değiştir") + seçici. */
export function ProblemLinkButton({ teamId, problem, disabled, onChange }) {
  const t = useT()
  const [open, setOpen] = useState(false)
  return (
    <>
      <Button type="button" size="sm" variant="ghost" className={ACTION} disabled={disabled} data-slot="or-problem-link-open"
        onClick={() => setOpen(true)}>
        <Link2 aria-hidden="true" />{problem?.link ? t('or.pm.linkChange') : t('or.pm.linkOpen')}
      </Button>
      {open && (
        <ProblemLinkDialog open={open} onClose={() => setOpen(false)} teamId={teamId} problem={problem} onChange={onChange} />
      )}
    </>
  )
}
