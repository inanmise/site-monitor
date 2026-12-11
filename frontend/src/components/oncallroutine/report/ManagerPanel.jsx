import { memo, useCallback, useDeferredValue, useEffect, useMemo, useRef, useState } from 'react'
import { LayoutDashboard, RefreshCw, Search, TriangleAlert, ArrowUpRight, ArrowDownRight, Minus } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Skeleton } from '@/components/shadcn/skeleton'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { cn } from '@/lib/utils'
import { api } from '../../../api/client'
import { useLanguage, useT } from '../../../i18n/index.jsx'
import { useElementWidth } from '../../../hooks/useElementWidth.js'
import { useLatestCallback } from '../../../hooks/useLatestCallback.js'
import ModalShell from '../../ui/ModalShell.jsx'
import { PHONE_FULLSCREEN } from '../../ui/modalClasses.js'
import StatusBlock from '../../ui/StatusBlock.jsx'
import AlertBanner from '../../ui/AlertBanner.jsx'
import { TONE_BADGE, serverText } from '../routineUi.jsx'
import {
  deltaPoints, filterTeams, isUnsupported, onTimeTone, pctText, sortTeams, todayTone, trendBars,
} from './reportModel.js'

/** Tablo, liste kabı bu genişliğe ulaşınca (px); altında kartlar. */
export const MANAGER_TABLE_MIN_PX = 900
const SORTS = ['worst', 'on_time', 'problems', 'name']
const TREND_BG = { ok: 'bg-success', warn: 'bg-amber-500', bad: 'bg-destructive' }
const TONE_TO_BADGE = { ok: 'success', warn: 'warning', bad: 'danger', neutral: 'muted', unknown: 'muted' }

/**
 * Takımlar arası YÖNETİCİ PANOSU (Paket D, 2026-12-11). Global yönetici + AUDIT tüm takımları, kapsamlı yönetici kendi
 * görünüm takımlarını görür (sunucu süzer; erişim paylaşımı / 7/24 açmaz). Bugünkü durum, sorumlu, son 30 günün zamanında
 * tamamlanma oranı (önceki 30 güne göre fark), açık sorunlar ve 12 haftalık eğilim. Okunamayan parça "—" ve uyarı bandı:
 * bilinmeyen asla yeşil değildir. Satırdaki takım adı o takımın "Bugün" görünümünü açar.
 *
 * Arama yazılırken liste ertelenmiş değerle süzülür (useDeferredValue) ve satırlar `memo`: uzun takım listesinde her tuş
 * vuruşu tabloyu yeniden çizmez.
 *
 * @param {{open: boolean, onClose: () => void, onOpenTeam?: (teamId: number) => (boolean|void)}} props `onOpenTeam` false
 *   dönerse (takım bu sayfada açılamadı) pano açık kalır.
 */
export default function ManagerPanel({ open, onClose, onOpenTeam }) {
  const t = useT()
  const { lang } = useLanguage()
  const [state, setState] = useState('loading')
  const [data, setData] = useState(null)
  const [err, setErr] = useState(null)
  const [q, setQ] = useState('')
  const [sort, setSort] = useState('worst')
  const seq = useRef(0)
  const ctl = useRef(null)

  const load = useCallback(async (fresh = false) => {
    const my = ++seq.current
    ctl.current?.abort()
    const ac = new AbortController()
    ctl.current = ac
    setState((s) => (fresh && s === 'ok' ? 'refreshing' : 'loading'))
    let res
    try {
      res = await api.oncallRoutines.manager({ fresh, signal: ac.signal })
    } catch (e) {
      res = { success: false, error: e?.message || null }
    }
    if (my !== seq.current || ac.signal.aborted) return
    if (res?.success && res.data && typeof res.data === 'object') {
      setData(res.data)
      setErr(null)
      setState('ok')
      return
    }
    setErr(res)
    setState(isUnsupported(res) ? 'unsupported' : res?.status === 403 ? 'forbidden' : (data ? 'stale' : 'failed'))
  }, [data])

  useEffect(() => {
    if (!open) return undefined
    load(false)
    return () => { seq.current += 1; ctl.current?.abort() }
    // eslint-disable-next-line react-hooks/exhaustive-deps -- yalnız açılışta
  }, [open])

  const deferredQ = useDeferredValue(q)
  const rows = useMemo(() => sortTeams(filterTeams(data?.teams, deferredQ), sort), [data, deferredQ, sort])
  const [listRef, width] = useElementWidth()
  const table = width === 0 || width >= MANAGER_TABLE_MIN_PX

  /** Kararlı: memo satırlar her çizimde yeniden çizilmesin. */
  const openTeam = useLatestCallback((id) => {
    if (onOpenTeam?.(id) === false) return
    onClose?.()
  })

  const summary = data?.summary || {}
  const todayBad = (summary.today?.OVERDUE ?? 0) + (summary.today?.MISSED ?? 0)

  return (
    <ModalShell open={open} onClose={onClose} title={t('or.mgr.title')} icon={LayoutDashboard} size="full" scrollBody
      className={PHONE_FULLSCREEN}>
      <div data-slot="or-mgr" data-state={state} className="flex flex-col gap-4">
        <p className="text-sm text-muted-foreground">{t('or.mgr.intro', data?.window_days ?? 30)}</p>

        {(state === 'loading') && (
          <div className="grid grid-cols-2 gap-3 @container md:grid-cols-4" aria-busy="true">
            {[0, 1, 2, 3].map((i) => <Skeleton key={i} className="h-20 w-full" />)}
            <Skeleton className="col-span-2 h-48 w-full md:col-span-4" />
          </div>
        )}
        {state === 'failed' && (
          <StatusBlock tone="danger" icon={TriangleAlert} title={t('or.mgr.loadFailed')}
            description={serverText(err, t, 'or.mgr.loadFailedBody')}
            actions={<Button type="button" onClick={() => load(true)} className="pointer-coarse:h-10">{t('or.retry')}</Button>} />
        )}
        {state === 'unsupported' && (
          <StatusBlock tone="neutral" title={t('or.mgr.unsupported')} />
        )}
        {state === 'forbidden' && (
          <StatusBlock tone="neutral" title={t('or.mgr.forbidden')} description={serverText(err, t, 'or.mgr.forbiddenBody')} />
        )}

        {data && (state === 'ok' || state === 'refreshing' || state === 'stale') && (
          <>
            {state === 'stale' && (
              <AlertBanner tone="warning" role="alert"
                actions={<Button type="button" size="sm" variant="outline" onClick={() => load(true)}
                  className="pointer-coarse:h-10">{t('or.retry')}</Button>}>
                {t('or.mgr.staleBody')}
              </AlertBanner>
            )}
            <Unavailable data={data} t={t} />
            <div className="grid grid-cols-2 gap-3 md:grid-cols-4" data-slot="or-mgr-tiles">
              <Tile slot="or-mgr-tile-teams" label={t('or.mgr.tile.teams')} value={String(summary.teams ?? rows.length)} />
              <Tile slot="or-mgr-tile-ontime" label={t('or.mgr.tile.onTime', data.window_days ?? 30)}
                value={data.compliance_unavailable ? '—' : pctText(summary.on_time_pct, lang)}
                tone={data.compliance_unavailable ? 'unknown' : onTimeTone(summary.on_time_pct)}
                sub={<Delta cur={summary.on_time_pct} prev={summary.on_time_pct_prev} t={t} />} />
              <Tile slot="or-mgr-tile-today" label={t('or.mgr.tile.todayBad')}
                value={data.today_unavailable ? '—' : String(todayBad)}
                tone={data.today_unavailable ? 'unknown' : todayBad > 0 ? 'bad' : 'neutral'} />
              <Tile slot="or-mgr-tile-problems" label={t('or.mgr.tile.problems')}
                value={data.problems_unavailable ? '—' : String(summary.problems_open ?? '—')}
                tone={data.problems_unavailable ? 'unknown' : (summary.problems_high ?? 0) > 0 ? 'bad'
                  : (summary.problems_open ?? 0) > 0 ? 'warn' : 'neutral'}
                sub={data.problems_unavailable ? null : t('or.mgr.tile.problemsHigh', summary.problems_high ?? 0)} />
            </div>

            <div className="flex flex-col gap-2 sm:flex-row sm:flex-wrap sm:items-center" data-slot="or-mgr-toolbar">
              <div className="relative min-w-0 sm:w-72">
                <Search aria-hidden="true" className="pointer-events-none absolute top-1/2 left-2.5 size-4 -translate-y-1/2 text-muted-foreground" />
                <Input type="search" value={q} onChange={(e) => setQ(e.target.value)} placeholder={t('or.mgr.search')}
                  aria-label={t('or.mgr.search')} data-slot="or-mgr-search" className="ps-8 pointer-coarse:h-10" />
              </div>
              <NativeSelect value={sort} onChange={(e) => setSort(e.target.value)} aria-label={t('or.mgr.sort')}
                data-slot="or-mgr-sort" className="pointer-coarse:min-h-10 sm:w-56">
                {SORTS.map((s) => <NativeSelectOption key={s} value={s}>{t(`or.mgr.sort.${s}`)}</NativeSelectOption>)}
              </NativeSelect>
              <Button type="button" variant="outline" onClick={() => load(true)} disabled={state === 'refreshing'}
                data-slot="or-mgr-refresh" className="sm:ms-auto pointer-coarse:h-10">
                <RefreshCw aria-hidden="true" className={state === 'refreshing' ? 'animate-spin motion-reduce:animate-none' : undefined} />
                {t('or.mgr.refresh')}
              </Button>
            </div>
            {data.truncated && <p className="text-sm text-muted-foreground" data-slot="or-mgr-truncated">{t('or.mgr.truncated')}</p>}

            <div ref={listRef} data-slot="or-mgr-list" data-layout={table ? 'table' : 'cards'} className="min-w-0">
              {rows.length === 0 ? (
                <StatusBlock tone="neutral" title={deferredQ ? t('or.mgr.noMatch') : t('or.mgr.empty')} />
              ) : table ? (
                <ManagerTable rows={rows} data={data} lang={lang} t={t} onOpen={openTeam} />
              ) : (
                <ul className="grid grid-cols-1 gap-3 @container sm:grid-cols-2">
                  {rows.map((r) => <ManagerCard key={r.team_id} r={r} data={data} lang={lang} t={t} onOpen={openTeam} />)}
                </ul>
              )}
            </div>
            <p className="text-xs text-muted-foreground">{t('or.mgr.method')}</p>
          </>
        )}
      </div>
    </ModalShell>
  )
}

function Unavailable({ data, t }) {
  const parts = ['today', 'compliance', 'problems', 'trend'].filter((k) => data?.[`${k}_unavailable`])
  if (!parts.length) return null
  return (
    <div data-slot="or-mgr-unavailable">
      <AlertBanner tone="warning">
        {t('or.mgr.unavailable', parts.map((k) => t(`or.mgr.part.${k}`)).join(', '))}
      </AlertBanner>
    </div>
  )
}

function Tile({ label, value, tone = 'neutral', sub = null, slot }) {
  return (
    <div data-slot={slot} data-tone={tone} className="flex min-w-0 flex-col gap-1 rounded-lg border bg-card p-3">
      <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{label}</span>
      <span className={cn('text-2xl font-semibold tabular-nums', tone === 'bad' && 'text-destructive',
        tone === 'warn' && 'text-amber-700 dark:text-amber-300', tone === 'ok' && 'text-success')}>{value}</span>
      {sub && <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{sub}</span>}
    </div>
  )
}

function Delta({ cur, prev, t }) {
  const d = deltaPoints(cur, prev)
  if (d == null) return <span data-slot="or-mgr-delta" data-dir="unknown">{t('or.mgr.deltaUnknown')}</span>
  const Icon = d > 0 ? ArrowUpRight : d < 0 ? ArrowDownRight : Minus
  return (
    <span data-slot="or-mgr-delta" data-dir={d > 0 ? 'up' : d < 0 ? 'down' : 'flat'} className="inline-flex items-center gap-1">
      <Icon aria-hidden="true" className="size-3.5" />
      {t('or.mgr.delta', `${d > 0 ? '+' : ''}${d}`)}
    </span>
  )
}

function TodayCell({ r, t, unavailable }) {
  if (unavailable) return <span className="text-muted-foreground">—</span>
  const st = r?.today?.state || 'UNKNOWN'
  const tone = TONE_TO_BADGE[todayTone(st)]
  const holiday = st === 'NOT_WORKDAY' && r.today?.holiday_name
  return (
    <div className="flex min-w-0 flex-col gap-1">
      <Badge variant="outline" data-slot="or-mgr-today" data-state={st}
        className={cn('h-auto w-fit gap-1 rounded-md whitespace-normal overflow-visible', TONE_BADGE[tone])}>
        {t(`or.mgr.today.${st}`)}
      </Badge>
      {typeof r.today?.required === 'number' && r.today.required > 0 && (
        <span className="text-xs text-muted-foreground">
          {t('or.mgr.todayProgress', r.today.resolved ?? 0, r.today.required)}
          {(r.today.overdue ?? 0) > 0 ? ` · ${t('or.mgr.todayOverdue', r.today.overdue)}` : ''}
        </span>
      )}
      {holiday && <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{r.today.holiday_name}</span>}
    </div>
  )
}

function OnTimeCell({ r, lang, t, unavailable }) {
  if (unavailable || !r.compliance) return <span className="text-muted-foreground" data-slot="or-mgr-ontime" data-tone="unknown">—</span>
  const pct = r.compliance.on_time_pct
  const tone = onTimeTone(pct)
  return (
    <div className="flex flex-col gap-0.5" data-slot="or-mgr-ontime" data-tone={tone}>
      <span className={cn('font-medium tabular-nums', tone === 'bad' && 'text-destructive',
        tone === 'warn' && 'text-amber-700 dark:text-amber-300', tone === 'ok' && 'text-success')}>
        {r.compliance.settled > 0 ? pctText(pct, lang) : t('or.mgr.noSettled')}
      </span>
      {r.compliance.settled > 0 && (
        <span className="text-xs text-muted-foreground">
          <Delta cur={pct} prev={r.on_time_pct_prev} t={t} /> · {t('or.mgr.settled', r.compliance.settled)}
        </span>
      )}
    </div>
  )
}

function ProblemsCell({ r, t, unavailable }) {
  if (unavailable || !r.problems_open) return <span className="text-muted-foreground">—</span>
  const p = r.problems_open
  return (
    <div className="flex flex-wrap items-center gap-1" data-slot="or-mgr-problems" data-total={p.total}>
      <span className="tabular-nums">{p.total}</span>
      {(p.HIGH ?? 0) > 0 && (
        <Badge variant="outline" className={cn('h-auto rounded-md whitespace-normal', TONE_BADGE.danger)}>
          {t('or.mgr.high', p.HIGH)}
        </Badge>
      )}
    </div>
  )
}

function Trend({ r, data, t }) {
  if (data.trend_unavailable || !r.trend) return <span className="text-muted-foreground" data-slot="or-mgr-trend" data-state="unknown">—</span>
  const bars = trendBars(data.weeks, r.trend)
  const known = bars.filter((b) => b.pct != null)
  return (
    <div className="flex flex-col gap-0.5" data-slot="or-mgr-trend">
      <div className="flex h-8 items-end gap-0.5" aria-hidden="true">
        {bars.map((b) => (
          <span key={b.week} className={cn('w-1.5 rounded-sm', b.pct == null ? 'h-1 bg-muted' : TREND_BG[onTimeTone(b.pct)])}
            style={b.height == null ? undefined : { height: `${Math.round(b.height * 100)}%` }} />
        ))}
      </div>
      <span className="sr-only">
        {known.length ? t('or.mgr.trendSr', known.length, bars.length) : t('or.mgr.trendNone')}
      </span>
    </div>
  )
}

/** Kaçırılan + eksik gün; sayı gelmezse "—" (NaN asla çizilmez). */
function missedText(r, data) {
  if (data.compliance_unavailable || !r.compliance) return '—'
  const m = r.compliance.missed
  const i = r.compliance.incomplete
  if (typeof m !== 'number' && typeof i !== 'number') return '—'
  return String((typeof m === 'number' ? m : 0) + (typeof i === 'number' ? i : 0))
}

function TeamLink({ r, onOpen }) {
  return (
    <Button type="button" variant="link" onClick={() => onOpen(r.team_id)} data-slot="or-mgr-team"
      className="h-auto min-h-0 justify-start p-0 text-left font-medium whitespace-normal [overflow-wrap:anywhere] pointer-coarse:min-h-10">
      {r.team_name}
    </Button>
  )
}

const ManagerTable = memo(function ManagerTable({ rows, data, lang, t, onOpen }) {
  return (
    <Table className="table-fixed" data-slot="or-mgr-table">
      <TableHeader>
        <TableRow>
          <TableHead className="w-[22%] whitespace-normal">{t('or.mgr.col.team')}</TableHead>
          <TableHead className="w-[17%] whitespace-normal">{t('or.mgr.col.today')}</TableHead>
          <TableHead className="w-[15%] whitespace-normal">{t('or.mgr.col.responsible')}</TableHead>
          <TableHead className="w-[15%] whitespace-normal">{t('or.mgr.col.onTime', data.window_days ?? 30)}</TableHead>
          <TableHead className="w-[9%] whitespace-normal">{t('or.mgr.col.missed')}</TableHead>
          <TableHead className="w-[10%] whitespace-normal">{t('or.mgr.col.problems')}</TableHead>
          <TableHead className="w-[12%] whitespace-normal">{t('or.mgr.col.trend')}</TableHead>
        </TableRow>
      </TableHeader>
      <TableBody>
        {rows.map((r) => (
          <TableRow key={r.team_id} data-slot="or-mgr-row" data-team={r.team_id}>
            <TableCell className="whitespace-normal align-top"><TeamLink r={r} onOpen={onOpen} /></TableCell>
            <TableCell className="whitespace-normal align-top"><TodayCell r={r} t={t} unavailable={data.today_unavailable} /></TableCell>
            <TableCell className="whitespace-normal align-top [overflow-wrap:anywhere]">
              {r.responsible_name || <span className="text-muted-foreground">{t('or.mgr.noResponsible')}</span>}
            </TableCell>
            <TableCell className="whitespace-normal align-top"><OnTimeCell r={r} lang={lang} t={t} unavailable={data.compliance_unavailable} /></TableCell>
            <TableCell className="whitespace-normal align-top tabular-nums">
              {missedText(r, data)}
            </TableCell>
            <TableCell className="whitespace-normal align-top"><ProblemsCell r={r} t={t} unavailable={data.problems_unavailable} /></TableCell>
            <TableCell className="whitespace-normal align-top"><Trend r={r} data={data} t={t} /></TableCell>
          </TableRow>
        ))}
      </TableBody>
    </Table>
  )
})

const ManagerCard = memo(function ManagerCard({ r, data, lang, t, onOpen }) {
  return (
    <li data-slot="or-mgr-card" data-team={r.team_id} className="flex min-w-0 flex-col gap-3 rounded-lg border bg-card p-3">
      <TeamLink r={r} onOpen={onOpen} />
      <TodayCell r={r} t={t} unavailable={data.today_unavailable} />
      <dl className="grid grid-cols-2 gap-x-3 gap-y-2 text-sm">
        <dt className="text-muted-foreground">{t('or.mgr.col.responsible')}</dt>
        <dd className="min-w-0 [overflow-wrap:anywhere]">{r.responsible_name || t('or.mgr.noResponsible')}</dd>
        <dt className="text-muted-foreground">{t('or.mgr.col.onTime', data.window_days ?? 30)}</dt>
        <dd><OnTimeCell r={r} lang={lang} t={t} unavailable={data.compliance_unavailable} /></dd>
        <dt className="text-muted-foreground">{t('or.mgr.col.missed')}</dt>
        <dd className="tabular-nums">{missedText(r, data)}</dd>
        <dt className="text-muted-foreground">{t('or.mgr.col.problems')}</dt>
        <dd><ProblemsCell r={r} t={t} unavailable={data.problems_unavailable} /></dd>
        <dt className="text-muted-foreground">{t('or.mgr.col.trend')}</dt>
        <dd><Trend r={r} data={data} t={t} /></dd>
      </dl>
    </li>
  )
})
