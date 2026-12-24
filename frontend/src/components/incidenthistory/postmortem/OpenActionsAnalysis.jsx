import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { AlertOctagon, ArrowRight, ClipboardList, Clock, Hourglass, Lock, RotateCcw, ServerCog, TimerReset } from 'lucide-react'
import { api, formatDate } from '../../../api/client'
import { useDateLocale, useT } from '../../../i18n/index.jsx'
import { readUrlParam, useUrlQuerySync } from '../../../hooks/useUrlQuerySync.js'
import { useElementWidth } from '../../../hooks/useElementWidth.js'
import { usePermissions } from '../../../contexts/PermissionsProvider.jsx'
import { usePagination } from '../../../hooks/usePagination.js'
import SegmentedControl from '../../ui/SegmentedControl.jsx'
import StatusBlock from '../../ui/StatusBlock.jsx'
import AlertBanner from '../../ui/AlertBanner.jsx'
import PaginationBar from '../../ui/PaginationBar.jsx'
import { ProgressBar, Spinner } from '../../ui/Progress.jsx'
import ToneBadge from '../../admin/ToneBadge.jsx'
import { BADGE_WRAP } from '../../ui/badgeWrap.js'
import { Button } from '@/components/shadcn/button'
import { Card } from '@/components/shadcn/card'
import { Skeleton } from '@/components/shadcn/skeleton'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import {
  Area, Bar, BarChart, CartesianGrid, ChartContainer, ChartLegend, ChartLegendContent, ChartTooltip, ChartTooltipContent,
  ComposedChart, Line, XAxis, YAxis,
} from '@/components/shadcn/chart'
import { Table, TableBody, TableCaption, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { cn } from '@/lib/utils'
import { monthLabel } from '../incidentHistoryModel.js'
import { ACTION_STATUSES, ACTION_STATUS_TONE } from './postmortemModel.js'
import {
  ALL_TEAMS, NO_TEAM_KEY, OA_MONTHS, OA_SR_MAX_ROWS, OA_TABLE_MIN_PX, OA_THRESHOLDS, barPct, classifyOpenSeries,
  closeTimeRows, dayText, isLonePoint, itemDirectorateText, itemTeamText, maxOf, oaRequestParams, openChartRows,
  parseOaMonths, parseOaTeam, parseOaThreshold, roundDays, sampleRows, seriesKey, shortDay, teamColor, teamLabelOf,
} from './openActionsModel.js'

/**
 * Açık aksiyon maddeleri analizi (2026-12-24, "Olay geçmişi görünürlük") — `ih_view=actions` görünümünün başında.
 * Kaynak `GET /api/incidents/actions/open-series` (yalnız okuma). Üç grafik + eşiği aşan maddeler listesi:
 *   1) Günlük açık sayısı (tüm takımlar: toplam çizgisi + en çok 8 takımın yığılı alanı + "Diğer")
 *   2) Aylık kapanma süresi (ortalama / ortanca, gün)
 *   3) Eşiği aşan maddeler — müdürlüğe göre (sayı, ortalama yaş, en yaşlı)
 * Kurallar: bilinmeyen "—" (asla 0 ya da yeşil değil), boşluk grafikte boşluktur, tek başına kalan değer nokta, iki ve daha
 * çok seride açıklama, her grafiğin ekran okuyucu tablosu. Durumlar: yükleniyor · okunamadı (+ yeniden dene) · bu sürüm
 * gösteremiyor (404 / 405) · yetki yok (403). Süzgeçler adreste: `ih_oat` (kapsam), `ih_oam` (ay), `ih_oad` (eşik).
 */

const TOUCH = 'pointer-coarse:h-10'
const REQUEST_TIMEOUT_MS = 30000

/** Sıra numarası + iptal ile tek okuma kancası. `enabled` false iken istek atmaz. */
export function useOpenSeries({ months, team, threshold }, { enabled = true } = {}) {
  const params = useMemo(() => oaRequestParams({ months, team, threshold }), [months, team, threshold])
  const key = `${params.months}|${params.team}|${params.days_over}`
  const [res, setRes] = useState({ key: null, status: 'loading', view: null, error: null, refreshing: false })
  const seq = useRef(0)
  const ctlRef = useRef(null)

  const load = useCallback((fresh = false) => {
    if (!enabled) return
    const my = ++seq.current
    ctlRef.current?.abort()
    const ctl = typeof AbortController === 'function' ? new AbortController() : null
    ctlRef.current = ctl
    // Aynı süzgecin tazelemesi eldeki veriyi korur; süzgeç değişimi eski sayıları hemen düşürür
    setRes((prev) => (prev.key === key && prev.view
      ? { ...prev, refreshing: true }
      : { key, status: 'loading', view: null, error: null, refreshing: false }))
    const fn = api?.incidents?.actionsOpenSeries
    if (typeof fn !== 'function') {
      setRes({ key, status: 'unsupported', view: null, error: null, refreshing: false })
      return
    }
    Promise.resolve()
      .then(() => fn({ ...params, fresh }, { timeoutMs: REQUEST_TIMEOUT_MS, signal: ctl?.signal }))
      .then((r) => {
        if (my !== seq.current) return
        const c = classifyOpenSeries(r)
        if (!c) return
        setRes((prev) => {
          // Tazeleme düştüyse aynı süzgecin verisi kalır (üstte "okunamadı" şeridi)
          if (c.status === 'failed' && prev.key === key && prev.view) return { ...prev, refreshing: false, error: c.error, refreshFailed: true }
          return { key, status: c.status, view: c.view, error: c.error, refreshing: false, refreshFailed: false }
        })
      })
      .catch((e) => {
        if (my !== seq.current) return
        setRes((prev) => (prev.key === key && prev.view
          ? { ...prev, refreshing: false, refreshFailed: true, error: e?.message || null }
          : { key, status: 'failed', view: null, error: e?.message || null, refreshing: false }))
      })
  }, [enabled, key, params])

  useEffect(() => { load(false) }, [load])
  useEffect(() => () => { ctlRef.current?.abort() }, [])

  const current = res.key === key ? res : { key, status: enabled ? 'loading' : 'idle', view: null, error: null, refreshing: false }
  return { ...current, reload: load }
}

function useNumberFormat() {
  const locale = useDateLocale()
  return useMemo(() => {
    const whole = (v) => (typeof v === 'number' && Number.isFinite(v) ? v.toLocaleString(locale) : '—')
    const one = (v) => (typeof v === 'number' && Number.isFinite(v) ? roundDays(v).toLocaleString(locale, { maximumFractionDigits: 1 }) : '—')
    return { locale, whole, one }
  }, [locale])
}

function statusText(t, status) {
  return status && ACTION_STATUSES.includes(status) ? t('pm.astatus.' + status) : (status || t('oa.unknown'))
}

/** Ekran okuyucu tablosu (grafik görsel olarak aria-hidden). */
function SrTable({ caption, note, head, rows, slot }) {
  return (
    <div data-slot={slot} className="sr-only">
      <Table>
        <TableCaption>{caption}{note ? ` ${note}` : ''}</TableCaption>
        <TableHeader>
          <TableRow>{head.map((h) => <TableHead key={h} scope="col">{h}</TableHead>)}</TableRow>
        </TableHeader>
        <TableBody>
          {rows.map((r, i) => (
            <TableRow key={i}>{r.map((c, j) => <TableCell key={j}>{c}</TableCell>)}</TableRow>
          ))}
        </TableBody>
      </Table>
    </div>
  )
}

/** Tek başına kalan değeri (iki yanı boş) 8 px nokta olarak çizen `dot` işlevi; diğer noktalar çizilmez. */
const loneDot = (rows, key, color) => function LoneDot(props) {
  const { cx, cy, index } = props
  if (cx == null || cy == null || !isLonePoint(rows, index, key)) return <g key={`ld-${key}-${index}`} />
  return <circle key={`ld-${key}-${index}`} data-slot="oa-lone-dot" cx={cx} cy={cy} r={4} fill={color} stroke="var(--card)" strokeWidth={2} />
}

function ChartCard({ slot, icon: Icon, title, desc, children, className }) {
  return (
    <Card data-slot={slot} className={cn('min-w-0 gap-3 px-3 py-3 sm:px-4', className)}>
      <div className="flex min-w-0 items-start gap-2.5">
        {Icon && (
          <span aria-hidden="true" className="mt-0.5 flex size-8 shrink-0 items-center justify-center rounded-md bg-primary/10 text-primary">
            <Icon className="size-4" />
          </span>
        )}
        <div className="min-w-0">
          <h3 className="m-0 text-sm font-semibold [overflow-wrap:anywhere]">{title}</h3>
          {desc && <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{desc}</p>}
        </div>
      </div>
      {children}
    </Card>
  )
}

/** Grafik 1 — günlük açık madde sayısı. */
function OpenCountChart({ view, withTeams }) {
  const t = useT()
  const { locale, whole } = useNumberFormat()
  const rows = useMemo(() => openChartRows(view, { withTeams }), [view, withTeams])
  const teams = useMemo(() => (withTeams ? view.teams : []), [withTeams, view.teams])
  const config = useMemo(() => {
    const c = { total: { label: t('oa.total'), color: withTeams ? 'var(--foreground)' : 'var(--chart-1)' } }
    teams.forEach((tm, i) => { c[seriesKey(i)] = { label: teamLabelOf(tm, t), color: teamColor(tm, i) } })
    return c
  }, [teams, t, withTeams])
  const sr = sampleRows(rows, OA_SR_MAX_ROWS)
  const head = [t('oa.colDay'), t('oa.total'), ...teams.map((tm) => teamLabelOf(tm, t))]
  const hasAny = view.open.some((v) => v != null)
  return (
    <ChartCard slot="oa-chart-open" icon={ClipboardList} title={t('oa.c1.title')} desc={t('oa.c1.desc')}>
      {!hasAny ? (
        <p data-slot="oa-chart-open-empty" className="m-0 text-sm text-muted-foreground">{t('oa.unknown')}</p>
      ) : (
        <div aria-hidden="true" className="min-w-0">
          <ChartContainer config={config} className="aspect-auto h-64 w-full">
            <ComposedChart data={rows} margin={{ top: 8, right: 8, bottom: 0, left: -8 }}>
              <CartesianGrid vertical={false} />
              <XAxis dataKey="day" tickLine={false} axisLine={false} fontSize={11} minTickGap={24}
                tickFormatter={(d) => shortDay(d, locale)} />
              <YAxis allowDecimals={false} tickLine={false} axisLine={false} width={40} fontSize={11} domain={[0, 'auto']} />
              <ChartTooltip cursor={false}
                content={<ChartTooltipContent labelFormatter={(_, p) => dayText(p?.[0]?.payload?.day, locale)} />} />
              {teams.map((tm, i) => (
                <Area key={seriesKey(i)} dataKey={seriesKey(i)} stackId="teams" type="linear" connectNulls={false}
                  stroke={`var(--color-${seriesKey(i)})`} fill={`var(--color-${seriesKey(i)})`} fillOpacity={0.55}
                  strokeWidth={1} dot={false} activeDot={false} isAnimationActive={false} />
              ))}
              <Line dataKey="total" type="linear" stroke="var(--color-total)" strokeWidth={2}
                strokeDasharray={withTeams ? '6 3' : undefined} connectNulls={false}
                dot={loneDot(rows, 'total', 'var(--color-total)')} activeDot={{ r: 4 }} isAnimationActive={false} />
              {(withTeams && teams.length > 0) && (
                <ChartLegend content={<ChartLegendContent className="flex-wrap gap-x-4 gap-y-1 pt-2" />} />
              )}
            </ComposedChart>
          </ChartContainer>
        </div>
      )}
      <SrTable slot="oa-chart-open-table" caption={t('oa.srCaption', t('oa.c1.title'))}
        note={sr.length < rows.length ? t('oa.srSample', rows.length, sr.length) : ''} head={head}
        rows={sr.map((r) => [dayText(r.day, locale), whole(r.total), ...teams.map((_, i) => whole(r[seriesKey(i)]))])} />
    </ChartCard>
  )
}

/** Grafik 2 — aylık ortalama / ortanca kapanma süresi. */
function CloseTimeChart({ view }) {
  const t = useT()
  const { locale, one, whole } = useNumberFormat()
  const rows = useMemo(() => closeTimeRows(view), [view])
  const config = useMemo(() => ({
    mean: { label: t('oa.mean'), color: 'var(--chart-1)' },
    median: { label: t('oa.median'), color: 'var(--chart-5)' },
  }), [t])
  const ct = view.closeTime
  const anyResolved = rows.some((r) => (r.resolved ?? 0) > 0 && (r.mean != null || r.median != null))
  return (
    <ChartCard slot="oa-chart-close" icon={TimerReset} title={t('oa.c2.title')} desc={t('oa.c2.desc')}>
      {!ct ? (
        <p data-slot="oa-chart-close-unknown" className="m-0 text-sm text-muted-foreground">{t('oa.unknown')}</p>
      ) : !anyResolved ? (
        <p data-slot="oa-chart-close-none" className="m-0 text-sm text-muted-foreground">{t('oa.c2.none')}</p>
      ) : (
        <div aria-hidden="true" className="min-w-0">
          <ChartContainer config={config} className="aspect-auto h-56 w-full">
            <BarChart data={rows} margin={{ top: 8, right: 8, bottom: 0, left: -8 }} barCategoryGap="20%">
              <CartesianGrid vertical={false} />
              <XAxis dataKey="month" tickLine={false} axisLine={false} fontSize={11} interval="preserveStartEnd"
                tickFormatter={(m) => monthLabel(m, locale)} />
              <YAxis tickLine={false} axisLine={false} width={40} fontSize={11} domain={[0, 'auto']} />
              <ChartTooltip cursor={{ fill: 'var(--primary)', fillOpacity: 0.06 }}
                content={<ChartTooltipContent labelFormatter={(_, p) => monthLabel(p?.[0]?.payload?.month, locale, { long: true })}
                  formatter={(value, name, item) => (
                    <span className="flex w-full items-center justify-between gap-3">
                      <span className="text-muted-foreground">{config[item?.dataKey]?.label ?? name}</span>
                      <span className="font-mono font-medium tabular-nums">{t('oa.daysN', one(value))}</span>
                    </span>
                  )} />} />
              <Bar dataKey="mean" fill="var(--color-mean)" radius={3} maxBarSize={28} isAnimationActive={false} />
              <Bar dataKey="median" fill="var(--color-median)" radius={3} maxBarSize={28} isAnimationActive={false} />
              <ChartLegend content={<ChartLegendContent className="flex-wrap gap-x-4 gap-y-1 pt-2" />} />
            </BarChart>
          </ChartContainer>
        </div>
      )}
      {ct?.unknownDuration > 0 && (
        <p data-slot="oa-chart-close-unknown-duration" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
          {t('oa.c2.unknownDuration', whole(ct.unknownDuration))}
        </p>
      )}
      {ct && (
        <SrTable slot="oa-chart-close-table" caption={t('oa.srCaption', t('oa.c2.title'))}
          head={[t('oa.colMonth'), t('oa.mean'), t('oa.median'), t('oa.c3.count')]}
          rows={rows.map((r) => [monthLabel(r.month, locale, { long: true }),
            r.mean == null ? t('oa.unknown') : t('oa.daysN', one(r.mean)),
            r.median == null ? t('oa.unknown') : t('oa.daysN', one(r.median)),
            r.resolved == null ? t('oa.unknown') : t('oa.resolvedN', whole(r.resolved))])} />
      )}
    </ChartCard>
  )
}

/** Grafik 3 — eşiği aşan maddeler, müdürlüğe göre (HTML çubukları; adlar sarar). */
function DirectorateChart({ view, threshold }) {
  const t = useT()
  const { one, whole } = useNumberFormat()
  const over = view.over
  const rows = over?.byDirectorate || []
  const maxCount = maxOf(rows, (r) => r.count)
  const maxAge = maxOf(rows, (r) => r.maxAge)
  const dirName = (r) => (r.unknown ? t('oa.dirUnknown') : r.name)
  const legend = [
    ['count', t('oa.c3.count'), 'bg-primary'],
    ['mean', t('oa.c3.meanAge'), 'bg-warning'],
    ['max', t('oa.c3.maxAge'), 'bg-destructive'],
  ]
  return (
    <ChartCard slot="oa-chart-dir" icon={Hourglass} title={t('oa.c3.title')} desc={t('oa.c3.desc', threshold)}>
      {!over ? (
        <p data-slot="oa-chart-dir-unknown" className="m-0 text-sm text-muted-foreground">{t('oa.unknown')}</p>
      ) : over.directoratesUnreadable ? (
        <div data-slot="oa-dir-unreadable"><AlertBanner tone="info" role="status" className="mb-0">{t('oa.dirUnreadable')}</AlertBanner></div>
      ) : rows.length === 0 ? (
        <p data-slot="oa-chart-dir-none" className="m-0 text-sm text-muted-foreground">{t('oa.c3.none', threshold)}</p>
      ) : (
        <>
          <ul aria-hidden="true" data-slot="oa-dir-legend" className="m-0 flex list-none flex-wrap gap-x-4 gap-y-1 p-0 text-xs text-muted-foreground">
            {legend.map(([k, label, cls]) => (
              <li key={k} className="flex items-center gap-1.5">
                <span className={cn('size-2.5 shrink-0 rounded-[2px]', cls)} />{label}
              </li>
            ))}
          </ul>
          <ul aria-hidden="true" data-slot="oa-dir-rows" className="m-0 flex list-none flex-col gap-3 p-0">
            {rows.map((r) => (
              <li key={r.key} data-slot="oa-dir-row" data-unknown={r.unknown || undefined} className="flex min-w-0 flex-col gap-1.5">
                <div className="flex min-w-0 flex-wrap items-baseline justify-between gap-x-3 gap-y-0.5">
                  <span className={cn('min-w-0 text-sm font-medium [overflow-wrap:anywhere]', r.unknown && 'text-muted-foreground italic')}>
                    {dirName(r)}
                  </span>
                  <span className="text-xs tabular-nums text-muted-foreground">
                    {t('oa.c3.count')}: <b className="text-foreground">{whole(r.count)}</b>
                    {' · '}{t('oa.c3.meanAge')}: <b className="text-foreground">{r.meanAge == null ? '—' : t('oa.daysN', one(r.meanAge))}</b>
                    {' · '}{t('oa.c3.maxAge')}: <b className="text-foreground">{r.maxAge == null ? '—' : t('oa.daysN', one(r.maxAge))}</b>
                  </span>
                </div>
                <div className="grid grid-cols-1 gap-1">
                  <ProgressBar decorative size="sm" value={barPct(r.count, maxCount)} />
                  <ProgressBar decorative size="sm" tone="warn" value={barPct(r.meanAge, maxAge)} />
                  <ProgressBar decorative size="sm" tone="crit" value={barPct(r.maxAge, maxAge)} />
                </div>
                {r.teams.length > 0 && (
                  <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
                    {t('oa.c3.teams', r.teams.join(', '))}
                    {r.teamsTotal != null && r.teamsTotal > r.teams.length && <> · {t('oa.c3.teamsMore', r.teamsTotal - r.teams.length)}</>}
                  </p>
                )}
              </li>
            ))}
          </ul>
          <SrTable slot="oa-chart-dir-table" caption={t('oa.srCaption', t('oa.c3.title'))}
            head={[t('oa.col.directorate'), t('oa.c3.count'), t('oa.c3.meanAge'), t('oa.c3.maxAge')]}
            rows={rows.map((r) => [dirName(r), whole(r.count),
              r.meanAge == null ? t('oa.unknown') : t('oa.daysN', one(r.meanAge)),
              r.maxAge == null ? t('oa.unknown') : t('oa.daysN', one(r.maxAge))])} />
        </>
      )}
    </ChartCard>
  )
}

/** Olay bağlantısı — sayfada açılır (onOpenIncident), yoksa paylaşılabilir adres. */
function IncidentLink({ item, onOpenIncident }) {
  const t = useT()
  const title = item.incidentTitle || t('oa.noIncidentTitle')
  if (item.incidentId == null) return <span className="[overflow-wrap:anywhere]">{title}</span>
  const label = t('oa.openIncident', title)
  if (onOpenIncident) {
    return (
      <Button type="button" variant="link" data-slot="oa-incident-link" aria-label={label} title={label}
        onClick={() => onOpenIncident(item.incidentId)}
        className="h-auto min-h-0 justify-start p-0 text-left whitespace-normal [overflow-wrap:anywhere] pointer-coarse:min-h-10">
        {title}
      </Button>
    )
  }
  return (
    <a data-slot="oa-incident-link" aria-label={label} href={`?tab=incident-history&incident=${encodeURIComponent(item.incidentId)}`}
      className="text-primary underline-offset-4 hover:underline [overflow-wrap:anywhere] pointer-coarse:inline-flex pointer-coarse:min-h-10 pointer-coarse:items-center">
      {title}
    </a>
  )
}

function StatusBadge({ status }) {
  const t = useT()
  return <ToneBadge tone={ACTION_STATUS_TONE[status] || 'muted'} className={BADGE_WRAP}>{statusText(t, status)}</ToneBadge>
}

function OverdueBadge() {
  const t = useT()
  return <ToneBadge tone="danger" data-slot="oa-overdue" className={BADGE_WRAP}>{t('oa.overdue')}</ToneBadge>
}

/** Eşiği aşan maddeler: kap ≥ 860 px tablo, altında kart; sayfalı. */
function OverItemsList({ view, filterKey, onOpenIncident }) {
  const t = useT()
  const { locale, whole, one } = useNumberFormat()
  const [ref, width] = useElementWidth()
  const items = useMemo(() => view.over?.items || [], [view])
  const pager = usePagination(items, { listKey: 'oa-over-items', preset: 'panel', resetDeps: [filterKey] })
  const table = width === 0 || width >= OA_TABLE_MIN_PX
  const over = view.over
  if (!over) return null
  const incidentTime = (it) => (it.incidentOccurredAt ? formatDate(it.incidentOccurredAt) : '—')
  const due = (it) => (it.dueDate ? dayText(it.dueDate, locale) : '—')
  return (
    <section data-slot="oa-over" className="flex min-w-0 flex-col gap-2" aria-labelledby="oa-over-title">
      <div className="flex min-w-0 flex-wrap items-baseline justify-between gap-2">
        <h3 id="oa-over-title" className="m-0 text-sm font-semibold">{t('oa.tbl.title')}</h3>
        {over.truncated && over.itemsTotal != null && (
          <p data-slot="oa-over-truncated" className="m-0 text-xs text-muted-foreground">{t('oa.truncated', whole(items.length), whole(over.itemsTotal))}</p>
        )}
      </div>
      {items.length === 0 ? (
        <p data-slot="oa-over-empty" className="m-0 rounded-lg border border-dashed px-3 py-4 text-sm text-muted-foreground">
          {t('oa.c3.none', over.threshold ?? '—')}
        </p>
      ) : (
        <div ref={ref} data-slot="oa-over-list" data-layout={table ? 'table' : 'cards'} className="min-w-0">
          {table ? (
            <div className="min-w-0 rounded-lg border">
              <Table className="table-fixed">
                <TableHeader>
                  <TableRow>
                    {[['directorate', '13%'], ['team', '12%'], ['item', '19%'], ['incident', '17%'], ['status', '9%'], ['due', '11%'], ['owner', '11%'], ['age', '8%']].map(([k, w]) => (
                      <TableHead key={k} scope="col" style={{ width: w }} className="whitespace-normal align-bottom [overflow-wrap:anywhere]">{t('oa.col.' + k)}</TableHead>
                    ))}
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {pager.pageItems.map((it, i) => (
                    <TableRow key={it.actionId ?? `r${i}`} data-slot="oa-over-row">
                      <TableCell className={cn('whitespace-normal align-top [overflow-wrap:anywhere]', (it.directorateUnknown || it.directorateUnread) && 'text-muted-foreground italic')}>
                        {itemDirectorateText(it, t)}
                      </TableCell>
                      <TableCell className="whitespace-normal align-top [overflow-wrap:anywhere]">{itemTeamText(it, t)}</TableCell>
                      <TableCell className="whitespace-normal align-top [overflow-wrap:anywhere]">{it.title || '—'}</TableCell>
                      <TableCell className="whitespace-normal align-top">
                        <div className="flex min-w-0 flex-col gap-0.5">
                          <IncidentLink item={it} onOpenIncident={onOpenIncident} />
                          <span className="text-xs text-muted-foreground tabular-nums">{incidentTime(it)}</span>
                        </div>
                      </TableCell>
                      <TableCell className="whitespace-normal align-top"><StatusBadge status={it.status} /></TableCell>
                      <TableCell className="whitespace-normal align-top">
                        <div className="flex flex-col items-start gap-1">
                          <span className="tabular-nums">{due(it)}</span>
                          {it.overdue && <OverdueBadge />}
                        </div>
                      </TableCell>
                      <TableCell className="whitespace-normal align-top [overflow-wrap:anywhere]">{it.ownerName || '—'}</TableCell>
                      <TableCell className="whitespace-normal align-top tabular-nums font-semibold">{one(it.ageDays)}</TableCell>
                    </TableRow>
                  ))}
                </TableBody>
              </Table>
            </div>
          ) : (
            <ul className="m-0 grid list-none grid-cols-1 gap-2 p-0">
              {pager.pageItems.map((it, i) => (
                <li key={it.actionId ?? `c${i}`} data-slot="oa-over-card" className="flex min-w-0 flex-col gap-2 rounded-lg border bg-card p-3">
                  <div className="flex min-w-0 flex-wrap items-start justify-between gap-2">
                    <span className="min-w-0 flex-1 text-sm font-medium [overflow-wrap:anywhere]">{it.title || '—'}</span>
                    <span className="flex shrink-0 items-center gap-1 text-sm font-semibold tabular-nums">
                      <Clock aria-hidden="true" className="size-3.5 text-muted-foreground" />{t('oa.daysN', one(it.ageDays))}
                    </span>
                  </div>
                  <div className="flex flex-wrap gap-1.5">
                    <StatusBadge status={it.status} />
                    {it.overdue && <OverdueBadge />}
                  </div>
                  <dl className="m-0 grid grid-cols-1 gap-x-3 gap-y-1 text-xs min-[420px]:grid-cols-[auto_1fr]">
                    <dt className="text-muted-foreground">{t('oa.col.directorate')}</dt>
                    <dd className={cn('m-0 [overflow-wrap:anywhere]', (it.directorateUnknown || it.directorateUnread) && 'text-muted-foreground italic')}>{itemDirectorateText(it, t)}</dd>
                    <dt className="text-muted-foreground">{t('oa.col.team')}</dt>
                    <dd className="m-0 [overflow-wrap:anywhere]">{itemTeamText(it, t)}</dd>
                    <dt className="text-muted-foreground">{t('oa.col.incident')}</dt>
                    <dd className="m-0 flex min-w-0 flex-col">
                      <IncidentLink item={it} onOpenIncident={onOpenIncident} />
                      <span className="text-muted-foreground tabular-nums">{incidentTime(it)}</span>
                    </dd>
                    <dt className="text-muted-foreground">{t('oa.col.due')}</dt>
                    <dd className="m-0 tabular-nums">{due(it)}</dd>
                    <dt className="text-muted-foreground">{t('oa.col.owner')}</dt>
                    <dd className="m-0 [overflow-wrap:anywhere]">{it.ownerName || '—'}</dd>
                  </dl>
                </li>
              ))}
            </ul>
          )}
          <PaginationBar {...pager} />
        </div>
      )}
    </section>
  )
}

function Kpi({ slot, icon: Icon, label, value, tone }) {
  return (
    <div data-slot="oa-kpi" data-kind={slot} className="flex min-w-0 items-center gap-3 rounded-xl border bg-card px-3 py-2.5">
      <span aria-hidden="true" className={cn('grid size-9 shrink-0 place-items-center rounded-lg', tone)}><Icon className="size-4" /></span>
      <span className="flex min-w-0 flex-col">
        <span className="text-xl font-semibold leading-tight tabular-nums">{value}</span>
        <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{label}</span>
      </span>
    </div>
  )
}

function Notes({ view }) {
  const t = useT()
  const { whole } = useNumberFormat()
  const notes = []
  if (view.capped) notes.push(['capped', t('oa.capped')])
  if (view.estimatedEnd > 0) notes.push(['estimated', t('oa.estimated', whole(view.estimatedEnd))])
  if (view.undated > 0) notes.push(['undated', t('oa.undated', whole(view.undated))])
  if (view.teamNamesUnreadable) notes.push(['teamNames', t('oa.teamNamesUnreadable')])
  if (!notes.length) return null
  return (
    <ul data-slot="oa-notes" className="m-0 flex list-none flex-col gap-1 p-0 text-xs text-muted-foreground">
      {notes.map(([k, text]) => <li key={k} data-note={k} className="[overflow-wrap:anywhere]">{text}</li>)}
    </ul>
  )
}

function AnalysisSkeleton() {
  return (
    <div data-slot="oa-loading" className="flex flex-col gap-3" aria-hidden="true">
      <div className="grid grid-cols-2 gap-2 @2xl/oa:grid-cols-4">
        {[0, 1, 2, 3].map((i) => <Skeleton key={i} className="h-16 rounded-xl" />)}
      </div>
      <Skeleton className="h-72 rounded-xl" />
      <div className="grid grid-cols-1 gap-3 @4xl/oa:grid-cols-2">
        <Skeleton className="h-64 rounded-xl" />
        <Skeleton className="h-64 rounded-xl" />
      </div>
    </div>
  )
}

/**
 * Bölüm. `teams`: kapsam seçicisinin takımları ([{id, name}]). `onOpenIncident(id)`: olay ayrıntısını sayfada açar.
 */
export default function OpenActionsAnalysis({ teams = [], onOpenIncident }) {
  const t = useT()
  const { whole, one } = useNumberFormat()
  const [team, setTeam] = useState(() => parseOaTeam(readUrlParam('ih_oat')))
  const [months, setMonths] = useState(() => parseOaMonths(readUrlParam('ih_oam')))
  const [threshold, setThreshold] = useState(() => parseOaThreshold(readUrlParam('ih_oad')))
  useUrlQuerySync({
    ih_oat: team === ALL_TEAMS ? null : team,
    ih_oam: months === 6 ? null : String(months),
    ih_oad: threshold === 50 ? null : String(threshold),
  })
  const series = useOpenSeries({ months, team, threshold })
  const filterKey = `${months}|${team}|${threshold}`
  const view = series.view
  const withTeams = team === ALL_TEAMS && (view?.teams?.length ?? 0) > 0

  // Takımsız kayıtları yalnız kurum genelini gören okur (sunucu: seesAllMonitoring ∨ global görüntüleyici). Kapsam
  // bilinmiyorsa (eski sunucu) bugünkü gibi gösterilir; URL'den seçili geldiyse değer geçerli kalsın diye korunur.
  const { scope } = usePermissions()
  const showNoTeam = team === NO_TEAM_KEY || !scope || scope.monitoring_all !== false || scope.global_viewer === true

  const teamOptions = useMemo(() => {
    const list = (Array.isArray(teams) ? teams : []).filter((tm) => tm && tm.id != null)
      .map((tm) => ({ id: String(tm.id), name: tm.name || t('oa.teamUnnamed') }))
    if (team !== ALL_TEAMS && team !== NO_TEAM_KEY && !list.some((tm) => tm.id === team)) list.push({ id: team, name: t('oa.teamUnnamed') })
    return list
  }, [teams, team, t])

  const retry = (
    <Button type="button" variant="outline" className={TOUCH} onClick={() => series.reload(true)} data-slot="oa-retry">
      <RotateCcw aria-hidden="true" />{t('oa.retry')}
    </Button>
  )

  let body
  if (series.status === 'loading' || series.status === 'idle') {
    body = (<><span className="sr-only" role="status">{t('oa.loading')}</span><AnalysisSkeleton /></>)
  } else if (series.status === 'forbidden') {
    body = <StatusBlock tone="neutral" icon={Lock} title={t('oa.forbidden')} className="rounded-xl border border-dashed py-10" />
  } else if (series.status === 'unsupported') {
    body = <StatusBlock tone="neutral" icon={ServerCog} title={t('oa.unsupported')} className="rounded-xl border border-dashed py-10" />
  } else if (series.status === 'failed' || !view) {
    body = (
      <StatusBlock tone="danger" icon={AlertOctagon} role="alert" title={t('oa.unreadTitle')}
        description={series.error || t('oa.unreadBody')} actions={retry} className="rounded-xl border py-10" />
    )
  } else {
    const overall = view.closeTime?.overall
    body = (
      <div className={cn('flex min-w-0 flex-col gap-3 transition-opacity motion-reduce:transition-none', series.refreshing && 'opacity-60')}
        aria-busy={series.refreshing || undefined}>
        {series.refreshFailed && (
          <div data-slot="oa-refresh-failed">
            <AlertBanner tone="danger" role="alert" title={t('oa.unreadTitle')} className="mb-0" actions={retry}>
              {series.error || t('oa.unreadBody')}
            </AlertBanner>
          </div>
        )}
        <div data-slot="oa-kpis" className="grid grid-cols-2 gap-2 @2xl/oa:grid-cols-4">
          <Kpi slot="open" icon={ClipboardList} label={t('oa.kpiOpen')} value={whole(view.openNow)} tone="bg-primary/10 text-primary" />
          <Kpi slot="over" icon={Hourglass} label={t('oa.kpiOver', view.over?.threshold ?? threshold)} value={whole(view.over?.countTotal)} tone="bg-destructive/10 text-destructive" />
          <Kpi slot="mean" icon={TimerReset} label={t('oa.kpiMean')} value={overall?.mean == null ? '—' : t('oa.daysN', one(overall.mean))} tone="bg-muted text-muted-foreground" />
          <Kpi slot="median" icon={TimerReset} label={t('oa.kpiMedian')} value={overall?.median == null ? '—' : t('oa.daysN', one(overall.median))} tone="bg-muted text-muted-foreground" />
        </div>
        <Notes view={view} />
        <OpenCountChart view={view} withTeams={withTeams} />
        <div className="grid min-w-0 grid-cols-1 gap-3 @4xl/oa:grid-cols-2">
          <CloseTimeChart view={view} />
          <DirectorateChart view={view} threshold={view.over?.threshold ?? threshold} />
        </div>
        <OverItemsList view={view} filterKey={filterKey} onOpenIncident={onOpenIncident} />
      </div>
    )
  }

  return (
    <section data-slot="oa-analysis" data-state={series.status} aria-labelledby="oa-title"
      className="@container/oa flex min-w-0 flex-col gap-3 rounded-xl border bg-muted/30 p-3 sm:p-4">
      <div className="flex min-w-0 flex-wrap items-start justify-between gap-3">
        <div className="flex min-w-0 items-start gap-2.5">
          <span aria-hidden="true" className="flex size-9 shrink-0 items-center justify-center rounded-md bg-primary/10 text-primary">
            <ClipboardList className="size-4" />
          </span>
          <div className="min-w-0">
            <h2 id="oa-title" className="m-0 text-base font-semibold [overflow-wrap:anywhere]">{t('oa.title')}</h2>
            <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('oa.subtitle')}</p>
          </div>
        </div>
        <Button type="button" variant="outline" size="sm" className={TOUCH} onClick={() => series.reload(true)}
          disabled={series.status === 'loading' || series.refreshing} data-slot="oa-refresh">
          {series.refreshing ? <Spinner size={14} inline decorative /> : <RotateCcw aria-hidden="true" />}{t('oa.refresh')}
        </Button>
      </div>

      <div data-slot="oa-filters" className="flex min-w-0 flex-wrap items-end gap-x-4 gap-y-2">
        <label className="flex min-w-0 flex-col gap-1 text-xs font-medium text-muted-foreground max-sm:w-full">
          {t('oa.scope')}
          <NativeSelect value={team} onChange={(e) => setTeam(parseOaTeam(e.target.value))} data-slot="oa-scope"
            className={cn('min-w-[12rem] max-sm:w-full', TOUCH)}>
            <NativeSelectOption value={ALL_TEAMS}>{t('oa.scopeAll')}</NativeSelectOption>
            {teamOptions.map((tm) => <NativeSelectOption key={tm.id} value={tm.id}>{tm.name}</NativeSelectOption>)}
            {showNoTeam && <NativeSelectOption value={NO_TEAM_KEY}>{t('oa.scopeNone')}</NativeSelectOption>}
          </NativeSelect>
        </label>
        <div className="flex min-w-0 flex-col gap-1">
          <span className="text-xs font-medium text-muted-foreground" aria-hidden="true">{t('oa.months')}</span>
          <SegmentedControl value={String(months)} onChange={(v) => setMonths(parseOaMonths(v))} ariaLabel={t('oa.months')}
            options={OA_MONTHS.map((m) => ({ value: String(m), label: t('oa.monthsN', m) }))} />
        </div>
        <div className="flex min-w-0 flex-col gap-1">
          <span className="text-xs font-medium text-muted-foreground" aria-hidden="true">{t('oa.threshold')}</span>
          <SegmentedControl value={String(threshold)} onChange={(v) => setThreshold(parseOaThreshold(v))} ariaLabel={t('oa.threshold')}
            options={OA_THRESHOLDS.map((d) => ({ value: String(d), label: t('oa.thresholdN', d) }))} />
        </div>
      </div>

      {body}
    </section>
  )
}

/**
 * Ana sayfa giriş kutucuğu: "Açık aksiyon maddeleri: N · 50 günü aşan: M → Analize git". Eski sunucu / yetki yok → hiç
 * çizilmez; okunamadı → kısa not + yeniden dene. Bilinmeyen sayı "—".
 */
export function OpenActionsTile({ onGo, threshold = 50 }) {
  const t = useT()
  const { whole } = useNumberFormat()
  const series = useOpenSeries({ months: 3, team: ALL_TEAMS, threshold })
  if (series.status === 'unsupported' || series.status === 'forbidden' || series.status === 'idle') return null
  const view = series.view
  return (
    <div data-slot="oa-tile" data-state={series.status}
      className="flex min-w-0 flex-wrap items-center gap-x-3 gap-y-2 rounded-xl border bg-card px-3 py-2.5">
      <span aria-hidden="true" className="grid size-8 shrink-0 place-items-center rounded-md bg-primary/10 text-primary">
        <ClipboardList className="size-4" />
      </span>
      <div className="flex min-w-0 flex-1 flex-col">
        <span className="text-sm font-semibold [overflow-wrap:anywhere]">{t('oa.tile.title')}</span>
        {series.status === 'loading' && <span className="text-xs text-muted-foreground" role="status">{t('oa.tile.loading')}</span>}
        {series.status === 'failed' && <span className="text-xs text-destructive [overflow-wrap:anywhere]">{t('oa.tile.unread')}</span>}
        {series.status === 'ok' && view && (
          <span data-slot="oa-tile-line" className="text-xs text-muted-foreground tabular-nums [overflow-wrap:anywhere]">
            {t('oa.tile.line', whole(view.openNow), view.over?.threshold ?? threshold, whole(view.over?.countTotal))}
          </span>
        )}
      </div>
      {series.status === 'failed' ? (
        <Button type="button" variant="outline" size="sm" className={TOUCH} onClick={() => series.reload(true)} data-slot="oa-tile-retry">
          <RotateCcw aria-hidden="true" />{t('oa.tile.retry')}
        </Button>
      ) : (
        <Button type="button" variant="outline" size="sm" className={TOUCH} onClick={onGo} data-slot="oa-tile-go">
          {t('oa.tile.go')}<ArrowRight aria-hidden="true" />
        </Button>
      )}
    </div>
  )
}
