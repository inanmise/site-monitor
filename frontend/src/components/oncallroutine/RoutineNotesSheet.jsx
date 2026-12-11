/**
 * Nöbet Rutinleri — "Sorunlar ve notlar" paneli (2026-12-10). Seçili günün (ya da son 7 günün) sorunları, gün notu, görev
 * notları + atlama gerekçeleri ve devir notları tek yerde, salt okunur. Sağdan açılan shadcn Sheet (telefonda tam ekran);
 * odak tuzağı, Esc kapatır, odak açan düğmeye döner (Radix). Okunamayan bölüm "okunamadı + yeniden dene" der, asla
 * "kayıt yok" değil; geç yanıt düşer (sıra + AbortController); istek `request()`ın süre sınırıyla.
 */
import { memo, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { MessagesSquare, RefreshCw, Search, ArrowRight, Images } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Skeleton } from '@/components/shadcn/skeleton'
import { Sheet, SheetContent, SheetDescription, SheetHeader, SheetTitle } from '@/components/shadcn/sheet'
import { api } from '../../api/client'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { localeFor } from '../../i18n/dateLocale.js'
import AlertBanner from '../ui/AlertBanner.jsx'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import { ImageLightbox } from '../techerror/ImageLightbox.jsx'
import { hmOf, shortDate, thrownResult } from './routineModel.js'
import { longDate } from './routineDates.js'
import { serverText } from './routineUi.jsx'
import { SeverityBadge } from './ProblemCard.jsx'
import { SlaBadge } from './ProblemManagement.jsx'
import { problemImageSrc } from './ProblemImages.jsx'
import { buildNotesView, notesRange, notesUnsupported } from './routineNotesModel.js'

const EMPTY = Object.freeze({ phase: 'idle', data: null, res: null })
/** Kapanış odağı olayı gelmezse karta gitmenin yedek gecikmesi (ms; Sheet kapanış animasyonu 300 ms). */
const GO_FALLBACK_MS = 600

function NotesButtonImpl({ count, onClick, buttonRef }) {
  const t = useT()
  return (
    <Button ref={buttonRef} type="button" variant="outline" size="sm" className="gap-1.5 pointer-coarse:h-10" data-slot="or-notes-open"
      aria-haspopup="dialog" onClick={onClick}>
      <MessagesSquare aria-hidden="true" />{t('or.notes.open')}
      {Number.isFinite(count) && count > 0 && (
        <Badge variant="secondary" className="rounded-md tabular-nums" data-slot="or-notes-count">{count}</Badge>
      )}
    </Button>
  )
}
export const NotesButton = memo(NotesButtonImpl)

function Who({ name, at }) {
  const t = useT()
  const hm = hmOf(at)
  if (!name && !hm) return null
  return (
    <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
      {name || t('or.ev.system')}{hm ? ` · ${hm}` : ''}
    </span>
  )
}

function ProblemEntry({ p, kind, onGo, onZoom }) {
  const t = useT()
  const ids = Array.isArray(p.image_ids) ? p.image_ids : []
  return (
    <li className="flex min-w-0 flex-col gap-1.5 rounded-lg border bg-card p-3" data-slot="or-notes-problem" data-id={p.id}
      data-kind={kind} data-status={p.status}>
      <div className="flex min-w-0 flex-wrap items-center gap-1.5">
        <SeverityBadge severity={p.severity} />
        <Badge variant={p.status === 'OPEN' ? 'outline' : 'secondary'} className="rounded-md" data-slot="or-notes-problem-status">
          {p.status === 'OPEN' ? t('or.notes.statusOpen') : t('or.notes.statusResolved')}
        </Badge>
        {p.status === 'OPEN' && p.sla && <SlaBadge sla={p.sla} />}
        {kind === 'resolved' && p.day && (
          <span className="text-xs text-muted-foreground">{t('or.notes.openedOn', shortDate(p.day, true))}</span>
        )}
        {kind === 'openBefore' && p.day && (
          <span className="text-xs text-muted-foreground">{t('or.notes.openedOn', shortDate(p.day, true))}</span>
        )}
      </div>
      <p className="m-0 text-sm font-medium [overflow-wrap:anywhere]">{p.task_title || t('or.prob.generalLabel')}</p>
      {p.note && <p className="m-0 text-sm whitespace-pre-wrap [overflow-wrap:anywhere]" data-slot="or-notes-problem-note">{p.note}</p>}
      {p.resolution_note && (
        <p className="m-0 rounded-md bg-muted/50 px-2.5 py-1.5 text-sm whitespace-pre-wrap [overflow-wrap:anywhere]">
          <span className="text-xs text-muted-foreground">{t('or.notes.resolution')}: </span>{p.resolution_note}
        </p>
      )}
      <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
        {t('or.notes.openedBy', p.created_by_name || '—')}
        {p.assignee_name && <> · {t('or.notes.assignee', p.assignee_name)}</>}
        {p.status !== 'OPEN' && p.resolved_by_name && <> · {t('or.notes.resolvedBy', p.resolved_by_name)}</>}
      </p>
      {ids.length > 0 && (
        <ul className="m-0 flex list-none flex-wrap gap-2 p-0" aria-label={t('or.notes.images', p.image_count ?? ids.length)}>
          {ids.map((imgId, i) => (
            <li key={imgId}>
              <Button type="button" variant="outline" className="block size-16 overflow-hidden rounded-md bg-muted p-0 pointer-coarse:size-20"
                data-slot="or-notes-thumb" aria-label={t('or.notes.imageLabel', i + 1)} onClick={(e) => onZoom(p, imgId, i, e.currentTarget)}>
                <img src={problemImageSrc(p.id, imgId)} alt="" loading="lazy" decoding="async" className="size-full object-cover" />
              </Button>
            </li>
          ))}
          {Number(p.image_count) > ids.length && (
            <li className="flex items-center text-xs text-muted-foreground"><Images aria-hidden="true" className="mr-1 size-4" />+{Number(p.image_count) - ids.length}</li>
          )}
        </ul>
      )}
      {onGo && (
        <div>
          <Button type="button" variant="ghost" size="sm" className="h-8 gap-1.5 px-2 pointer-coarse:h-10" data-slot="or-notes-go"
            onClick={() => onGo(p)}>
            {t('or.notes.goToProblem')}<ArrowRight aria-hidden="true" />
          </Button>
        </div>
      )}
    </li>
  )
}

function ItemEntry({ it }) {
  const t = useT()
  return (
    <li className="flex min-w-0 flex-col gap-1 rounded-lg border bg-card p-3" data-slot="or-notes-item" data-task={it.task_id}>
      <p className="m-0 text-sm font-medium [overflow-wrap:anywhere]">{it.title}</p>
      {it.section_title && <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{it.section_title}</p>}
      {it.skip_reason && (
        <p className="m-0 text-sm [overflow-wrap:anywhere]" data-slot="or-notes-skip">
          <span className="text-xs font-medium text-amber-700 dark:text-amber-300">{t('or.notes.skipReason')}: </span>{it.skip_reason}
          {' '}<Who name={it.state_by_name} at={it.state_at} />
        </p>
      )}
      {it.note && (
        <p className="m-0 text-sm whitespace-pre-wrap [overflow-wrap:anywhere]" data-slot="or-notes-task-note">
          {it.note} <Who name={it.note_by_name} at={it.note_at} />
        </p>
      )}
    </li>
  )
}

/**
 * Props: `{ open, onOpenChange, teamId, date, onGoToProblem(id), returnFocusRef }`. `date` = seçili gün (ISO).
 */
export default function RoutineNotesSheet({ open, onOpenChange, teamId, date, onGoToProblem, returnFocusRef }) {
  const t = useT()
  const { lang } = useLanguage()
  const locale = localeFor(lang)
  const [mode, setMode] = useState('day')
  const [query, setQuery] = useState('')
  const [state, setState] = useState(EMPTY)
  const [zoom, setZoom] = useState(null)
  const zoomReturn = useRef(null)
  const seq = useRef(0)
  const abortRef = useRef(null)
  const range = useMemo(() => notesRange(date, mode), [date, mode])
  const rangeKey = range ? `${teamId}|${range.from}|${range.to}` : null

  const load = useCallback(async () => {
    if (!range || teamId == null) return
    const my = ++seq.current
    abortRef.current?.abort()
    const ctrl = typeof AbortController === 'function' ? new AbortController() : null
    abortRef.current = ctrl
    setState((s) => ({ phase: 'loading', data: s.key === rangeKey ? s.data : null, res: null, key: rangeKey }))
    let res
    try { res = await api.oncallRoutines.notes(teamId, { from: range.from, to: range.to, signal: ctrl?.signal }) } catch (e) { res = thrownResult(e) }
    if (my !== seq.current || res === null) return
    if (res?.success && Array.isArray(res.data?.days)) setState({ phase: 'ok', data: res.data, res: null, key: rangeKey })
    else setState((s) => ({ phase: notesUnsupported(res) ? 'old' : 'failed', data: s.key === rangeKey ? s.data : null, res, key: rangeKey }))
  }, [range, rangeKey, teamId])

  // Açıkken aralık / takım / gün değişince okunur; kapanınca uçuştaki istek iptal (geç yanıt düşer)
  useEffect(() => {
    if (open) load()
    else { seq.current += 1; abortRef.current?.abort() }
  }, [open, load])
  useEffect(() => () => { seq.current += 1; abortRef.current?.abort() }, [])

  const view = useMemo(() => (state.data ? buildNotesView(state.data, query) : null), [state.data, query])
  const searching = query.trim().length > 0

  const onZoom = useCallback((p, imgId, index, el) => {
    zoomReturn.current = el
    setZoom({ problemId: p.id, imageId: imgId, index, title: p.task_title || t('or.prob.generalLabel') })
  }, [t])

  // "Sorun kartına git": panel kapanır; odak açan düğmeye DÖNMEZ, karta gider (kapanış odağı bittikten sonra)
  const pendingGo = useRef(null)
  const goTimer = useRef(null)
  const goNow = useCallback(() => {
    const id = pendingGo.current
    pendingGo.current = null
    clearTimeout(goTimer.current)
    if (id != null) onGoToProblem?.(id)
  }, [onGoToProblem])
  const go = useCallback((p) => {
    pendingGo.current = p.id
    onOpenChange(false)
    // Yedek: kapanış odağı olayı gelmezse (animasyonsuz ortam) kısa süre sonra yine gidilir
    clearTimeout(goTimer.current)
    goTimer.current = setTimeout(goNow, GO_FALLBACK_MS)
  }, [goNow, onOpenChange])
  useEffect(() => () => clearTimeout(goTimer.current), [])
  const onCloseAutoFocus = useCallback((e) => {
    if (pendingGo.current == null) {
      // Odak açan düğmeye döner — sayfa panel açıkken yeniden çizilip düğme yenilendiyse de (Radix eski, bağı kopmuş
      // öğeye döner ve odak gövdeye düşerdi)
      const el = returnFocusRef?.current
      if (el && el.isConnected) { e.preventDefault(); el.focus() }
      return
    }
    e.preventDefault()
    goNow()
  }, [goNow, returnFocusRef])

  const dayTitle = (d) => longDate(d, locale)

  return (
    <Sheet open={open} onOpenChange={onOpenChange}>
      <SheetContent side="right" className="w-full gap-0 sm:max-w-lg" data-slot="or-notes-sheet" onCloseAutoFocus={onCloseAutoFocus}>
        <SheetHeader className="gap-2 border-b">
          <SheetTitle>{t('or.notes.title')}</SheetTitle>
          <SheetDescription>
            {range && (mode === 'week'
              ? t('or.notes.descWeek', shortDate(range.from, true), shortDate(range.to, true))
              : t('or.notes.descDay', dayTitle(range.to)))}
          </SheetDescription>
          <div className="flex min-w-0 flex-wrap items-center gap-2">
            <SegmentedControl value={mode} onChange={setMode} ariaLabel={t('or.notes.rangeLabel')} itemClassName="pointer-coarse:h-10"
              options={[{ value: 'day', label: t('or.notes.rangeDay') }, { value: 'week', label: t('or.notes.rangeWeek', 7) }]} />
          </div>
          <div className="relative min-w-0">
            <Search aria-hidden="true" className="pointer-events-none absolute top-1/2 left-2.5 size-4 -translate-y-1/2 text-muted-foreground" />
            <Input type="search" value={query} onChange={(e) => setQuery(e.target.value)} placeholder={t('or.notes.search')}
              aria-label={t('or.notes.search')} className="pl-8 pointer-coarse:h-10" data-slot="or-notes-search" maxLength={200} />
          </div>
        </SheetHeader>
        <div className="flex-1 overflow-y-auto px-4 py-3" data-slot="or-notes-body" data-phase={state.phase}>
          {state.phase === 'loading' && !state.data && (
            <div className="flex flex-col gap-2" aria-busy="true" data-slot="or-notes-loading">
              <Skeleton className="h-20 w-full" /><Skeleton className="h-20 w-full" />
            </div>
          )}
          {state.phase === 'old' && <p className="m-0 text-sm text-muted-foreground" data-slot="or-notes-old">{t('or.notes.unsupported')}</p>}
          {state.phase === 'failed' && (
            <div data-slot="or-notes-failed" className="mb-3">
              <AlertBanner tone="danger" role="alert" className="mb-0" details={state.res} title={t('or.notes.loadFailedTitle')}
                actions={(
                  <Button type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" data-slot="or-notes-retry" onClick={load}>
                    <RefreshCw aria-hidden="true" />{t('or.retry')}
                  </Button>
                )}>
                {serverText(state.res, t, 'or.notes.loadFailed')}
              </AlertBanner>
            </div>
          )}
          {view && (
            <div className="flex min-w-0 flex-col gap-5" data-slot="or-notes-list">
              {(state.data?.items_truncated || state.data?.problems_truncated) && (
                <p className="m-0 text-xs text-muted-foreground" data-slot="or-notes-truncated">{t('or.notes.truncated')}</p>
              )}
              {view.total === 0 && (
                <p className="m-0 py-6 text-center text-sm text-muted-foreground" data-slot="or-notes-empty">
                  {searching ? t('or.notes.noMatch') : mode === 'week' ? t('or.notes.emptyWeek') : t('or.notes.emptyDay')}
                </p>
              )}
              {view.handovers.length > 0 && (
                <section className="flex min-w-0 flex-col gap-2" data-slot="or-notes-handovers">
                  <h3 className="m-0 text-sm font-semibold">{t('or.notes.handovers')}</h3>
                  <ul className="m-0 flex list-none flex-col gap-2 p-0">
                    {view.handovers.map((h) => (
                      <li key={h.period_key} className="flex min-w-0 flex-col gap-1 rounded-lg border bg-card p-3" data-slot="or-notes-handover">
                        <span className="text-xs text-muted-foreground">{t('or.notes.handoverPeriod', h.period_key)}</span>
                        <p className="m-0 text-sm whitespace-pre-wrap [overflow-wrap:anywhere]">{h.note} <Who name={h.note_by_name} at={h.note_at} /></p>
                      </li>
                    ))}
                  </ul>
                </section>
              )}
              {view.openBefore.length > 0 && (
                <section className="flex min-w-0 flex-col gap-2" data-slot="or-notes-open-before">
                  <h3 className="m-0 text-sm font-semibold">{t('or.notes.stillOpen', view.openBefore.length)}</h3>
                  <ul className="m-0 flex list-none flex-col gap-2 p-0">
                    {view.openBefore.map((p) => <ProblemEntry key={p.id} p={p} kind="openBefore" onGo={go} onZoom={onZoom} />)}
                  </ul>
                </section>
              )}
              {view.days.map((d) => (searching && d.empty ? null : (
                <section key={d.date} className="flex min-w-0 flex-col gap-2" data-slot="or-notes-day" data-date={d.date}
                  data-workday={d.workday ? 'true' : 'false'}>
                  <h3 className="m-0 text-sm font-semibold [overflow-wrap:anywhere]">{dayTitle(d.date)}</h3>
                  {d.deleted_span && <p className="m-0 text-xs text-muted-foreground">{t('or.notes.deletedSpan')}</p>}
                  {!d.workday && d.empty && (
                    <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="or-notes-offday">
                      {d.holiday_name ? t('or.notes.holiday', d.holiday_name) : t('or.notes.notWorkday')}
                    </p>
                  )}
                  {d.workday && d.empty && <p className="m-0 text-xs text-muted-foreground" data-slot="or-notes-day-empty">{t('or.notes.dayEmpty')}</p>}
                  {d.dayNote && (
                    <div className="rounded-lg border bg-muted/30 p-3" data-slot="or-notes-day-note">
                      <p className="m-0 text-xs font-medium text-muted-foreground">{t('or.notes.dayNote')}</p>
                      <p className="m-0 text-sm whitespace-pre-wrap [overflow-wrap:anywhere]">{d.dayNote.text} <Who name={d.dayNote.by_name} at={d.dayNote.at} /></p>
                    </div>
                  )}
                  {(d.opened.length > 0 || d.resolved.length > 0) && (
                    <ul className="m-0 flex list-none flex-col gap-2 p-0" aria-label={t('or.notes.problems')}>
                      {d.opened.map((p) => <ProblemEntry key={`o${p.id}`} p={p} kind="opened" onGo={go} onZoom={onZoom} />)}
                      {d.resolved.map((p) => <ProblemEntry key={`r${p.id}`} p={p} kind="resolved" onGo={go} onZoom={onZoom} />)}
                    </ul>
                  )}
                  {d.items.length > 0 && (
                    <ul className="m-0 flex list-none flex-col gap-2 p-0" aria-label={t('or.notes.taskNotes')}>
                      {d.items.map((it) => <ItemEntry key={`${it.period_kind}:${it.task_id}`} it={it} />)}
                    </ul>
                  )}
                </section>
              )))}
            </div>
          )}
        </div>
        {zoom && (
          <ImageLightbox open={!!zoom} onOpenChange={(o) => { if (!o) setZoom(null) }} returnFocusRef={zoomReturn}
            src={problemImageSrc(zoom.problemId, zoom.imageId)} label={`${zoom.title} — ${t('or.notes.imageLabel', zoom.index + 1)}`} />
        )}
      </SheetContent>
    </Sheet>
  )
}
