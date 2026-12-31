import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Gauge, Target, Crosshair, Users } from 'lucide-react'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import { navigateTo } from '../../../utils/navigate.js'
import SegmentedControl from '../../ui/SegmentedControl.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/shadcn/card'
import { Skeleton } from '@/components/shadcn/skeleton'
import {
  Bar, BarChart, CartesianGrid, ChartContainer, ChartLegend, ChartLegendContent, ChartTooltip, ChartTooltipContent,
  ComposedChart, Line, LineChart, ReferenceLine, Scatter, ScatterChart, XAxis, YAxis, ZAxis,
} from '@/components/shadcn/chart'
import { Table, TableBody, TableCaption, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { cn } from '@/lib/utils'
import { dayLabel } from '../PqcExtras.jsx'
import { PQC_BAR, num, sampleRows } from '../pqcPageModel.js'
import {
  PACE_MIN_DAYS, TILE_LEVELS, bubblePoints, dayOfIndex, heatIntensity, heatmapRows, isLonePoint, paceModel, reasonImpactRows,
  sparkPaths, teamScoreLines,
} from './pqcChartsModel.js'

/**
 * Kuantum Geçişi grafikleri (paket H, 2026-12-24): hız ve yetişme, seviye kıvılcımları, neden etkisi, öncelik
 * haritası, takım × seviye ısı haritası, takım puanı eğilimi. Kurallar: boşluk asla 0 değil, bilinmeyen asla yeşil değil,
 * iki ve daha çok seri için açıklama, her grafiğin ekran okuyucu tablosu, eksen tarihleri yerel.
 */

const fmt = (v, lang) => { const n = num(v); return n == null ? '—' : n.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR') }
const fmt1 = (v, lang) => {
  const n = num(v)
  return n == null ? '—' : n.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR', { maximumFractionDigits: 1 })
}
/** Referans çizgisi: 1,5 px kesikli, ikincil metin rengi, adı + değeri. */
const REF_LINE = { stroke: 'var(--muted-foreground)', strokeWidth: 1.5, strokeDasharray: '6 4', ifOverflow: 'extendDomain' }
const refLabel = (value, position = 'insideTopLeft') => ({ value, position, fill: 'var(--muted-foreground)', fontSize: 11 })
/** Tek başına kalan değeri (iki yanı boş) 8 px nokta olarak çizen `dot` işlevi; diğer noktalar çizilmez. */
const loneDot = (rows, key, color) => function LoneDot(props) {
  const { cx, cy, index } = props
  if (cx == null || cy == null || !isLonePoint(rows, index, key)) return <g key={`ld-${key}-${index}`} />
  return <circle key={`ld-${key}-${index}`} data-slot="pqp-lone-dot" cx={cx} cy={cy} r={4} fill={color} stroke="var(--card)" strokeWidth={2} />
}

/**
 * Sayfa düzeyindeki tek seri okuması (`/api/pqc/series`): hız kartı, kutucuk kıvılcımları ve eğilim kartının 90 günlük
 * görünümü aynı yanıtı paylaşır. Sıra numarası + iptal; kapsam değişince eski yanıt düşer. `enabled` false iken okumaz.
 */
export function useSeriesRead(scope, days, enabled = true) {
  const [res, setRes] = useState({ state: 'loading', data: null })
  const [nonce, setNonce] = useState(0)
  const seq = useRef(0)
  useEffect(() => {
    if (!enabled) return undefined
    const my = ++seq.current
    const ctl = new AbortController()
    setRes({ state: 'loading', data: null })
    const fn = api?.pqc?.series
    if (typeof fn !== 'function') { setRes({ state: 'unsupported', data: null }); return () => ctl.abort() }
    Promise.resolve().then(() => fn({ scope, days }, { signal: ctl.signal })).then((r) => {
      if (my !== seq.current) return
      if (r?.success && r.data && Array.isArray(r.data.points)) { setRes({ state: 'ok', data: r.data }); return }
      const status = Number(r?.errorInfo?.status ?? r?.status)
      setRes({ state: status === 404 || status === 405 ? 'unsupported' : 'failed', data: null })
    }).catch(() => { if (my === seq.current && !ctl.signal.aborted) setRes({ state: 'failed', data: null }) })
    return () => { ctl.abort() }
  }, [scope, days, enabled, nonce])
  const reload = useCallback(() => setNonce((n) => n + 1), [])
  return useMemo(() => ({ ...res, reload }), [res, reload])
}

/** Kutucuk kıvılcımı: 30 gün, boşlukta kırılır; renk kutucuğun metin rengi (currentColor). Boyut satır içi (Button svg kuralı). */
export function TileSpark({ values }) {
  const paths = useMemo(() => sparkPaths(values, { width: 64, height: 20 }), [values])
  if (paths.length === 0) return null
  return (
    <svg data-slot="pqp-tile-spark" viewBox="0 0 64 20" aria-hidden="true" focusable="false"
      style={{ width: 64, height: 20 }} className="shrink-0 overflow-visible">
      {paths.map((d, i) => (
        <path key={i} d={d} fill="none" stroke="currentColor" strokeWidth={1.5} strokeLinecap="round" strokeLinejoin="round" opacity={0.85} />
      ))}
    </svg>
  )
}

const VERDICT_TONE = {
  done: 'border-success/40 bg-success/15 text-success',
  on_track: 'border-success/40 bg-success/15 text-success',
  behind: 'border-destructive/40 bg-destructive/10 text-destructive',
  unknown: 'border-border bg-muted text-muted-foreground',
  zero_unknown: 'border-border bg-muted text-muted-foreground',   // ölçülemeyen varken "kritik yok" asla yeşil değil
}

/** Haftalık değişim ekseni her zaman 0'ı içerir: çubuklar taban çizgisinden (0) başlar, kesik eksen yanıltmaz. */
const VELOCITY_DOMAIN = [(min) => Math.min(0, min), (max) => Math.max(0, max)]

/** Bilinen her haftada değişim 0 mı (boş çubuk grafiği yerine cümle). Hiç bilinen hafta yoksa false. */
function velocityFlat(velocity) {
  const known = velocity.filter((w) => w.delta != null)
  return known.length > 0 && known.every((w) => w.delta === 0)
}

/** Karar cümlesinin bağımsız değişkenleri (her cümle yalnız kendi değerlerini {0}'dan başlayarak alır). */
function verdictArgs(m, lang) {
  const req = fmt1(m.requiredWeekly, lang)
  if (m.verdict === 'on_track') return [fmt(m.current, lang), req, m.zeroDay ? dayLabel(m.zeroDay, lang, { year: true }) : '']
  if (m.verdict === 'behind') return [fmt(m.projectedAtDeadline, lang), req]
  if (m.verdict === 'unknown') return [req]
  if (m.verdict === 'zero_unknown' && m.unknownCount != null) return [fmt(m.unknownCount, lang)]
  return []
}

/** Karar cümlesinin anahtarı: "kritik yok, ölçülemeyen var" sayıya göre tekil / çoğul, sayı okunamadıysa ayrı cümle. */
function verdictKey(m, internal = false) {
  // Paket K-D: iç hedef tarih tanımlıyken yetişme cümleleri "kural günü" yerine "iç hedef" der
  if (internal && (m.verdict === 'on_track' || m.verdict === 'behind' || m.verdict === 'unknown')) return `pqp.pace.verdictT.${m.verdict}`
  if (m.verdict === 'zero_unknown') {
    if (m.unknownCount == null) return 'pqp.pace.verdict.zero_unknown_na'
    return m.unknownCount === 1 ? 'pqp.pace.verdict.zero_unknown.one' : 'pqp.pace.verdict.zero_unknown'
  }
  return `pqp.pace.verdict.${m.verdict}`
}

/**
 * Hız ve yetişme: kritik sertifikaların gerçek eğrisi, gereken çizgi ve bu hızla izdüşüm + haftalık değişim çubukları.
 * {@code live} = özetin canlı `{critical, unknown}` sayıları: "şimdi", gereken çizgi ve izdüşüm bugünden ve canlı
 * sayıdan başlar; geçmiş eğri ve hız günlük görüntülerden gelir.
 */
export function PaceCard({ shared, lang, live = null }) {
  const t = useT()
  const state = shared?.state || 'loading'
  const liveCritical = num(live?.critical)
  const liveUnknown = num(live?.unknown)
  const model = useMemo(() => (state === 'ok'
    ? paceModel(shared.data, { live: liveCritical == null ? null : { critical: liveCritical, unknown: liveUnknown } })
    : null), [state, shared?.data, liveCritical, liveUnknown])
  const cardState = state !== 'ok' ? state : model.state
  // Paket K-D: sunucu iç hedef tarihi gönderdiyse (ayar) çizgiler o güne göre; kart iki tarihi de söyler
  const internal = typeof shared?.data?.internal_target_date === 'string' ? shared.data.internal_target_date : null
  const config = useMemo(() => ({
    actual: { label: t('pqp.pace.legendActual'), color: 'var(--chart-1)' },
    required: { label: t('pqp.pace.legendRequired'), color: 'var(--muted-foreground)' },
    projection: { label: t('pqp.pace.legendProjection'), color: 'var(--chart-5)' },
    delta: { label: t('pqp.pace.velocityTitle'), color: 'var(--chart-1)' },
  }), [t])
  const ok = cardState === 'ok'
  const dl = (x, year = false) => dayLabel(dayOfIndex(x), lang, { year })
  const srRows = useMemo(() => (ok ? sampleRows(model.rows.filter((r) => r.actual != null), 12) : []), [ok, model])
  const weekly = (v) => (v == null ? '—' : t('pqp.pace.perWeek', fmt1(v, lang)))
  return (
    <Card data-slot="pqp-pace" data-state={cardState} data-verdict={ok ? model.verdict : undefined} className="@container/pqpc min-w-0">
      <CardHeader className="flex flex-col gap-3 @md/pqpc:flex-row @md/pqpc:items-start @md/pqpc:justify-between">
        <div className="min-w-0">
          <CardTitle className="flex items-center gap-2 text-base"><Gauge className="size-4" aria-hidden="true" />{t('pqp.pace.title')}</CardTitle>
          <CardDescription>{t('pqp.pace.desc')}</CardDescription>
        </div>
        {ok && (
          <Badge variant="outline" data-slot="pqp-pace-badge" data-verdict={model.verdict}
            className={cn('h-auto shrink-0 rounded-md whitespace-normal', VERDICT_TONE[model.verdict])}>
            {t(`pqp.pace.badge.${model.verdict}`)}
          </Badge>
        )}
      </CardHeader>
      <CardContent className="flex min-w-0 flex-col gap-4">
        {state === 'loading' ? <Skeleton className="h-56 w-full" /> : state === 'unsupported' ? (
          <p data-slot="pqp-pace-unsupported" className="m-0 text-sm text-muted-foreground">{t('pqp.pace.unsupported')}</p>
        ) : state === 'failed' ? (
          <div className="flex min-w-0 flex-wrap items-center gap-3">
            <p data-slot="pqp-pace-failed" role="alert" className="m-0 min-w-0 flex-1 basis-56 text-sm text-destructive">{t('pqp.pace.failed')}</p>
            {shared?.reload && (
              <Button type="button" variant="outline" size="sm" data-slot="pqp-pace-retry" className="pointer-coarse:h-10" onClick={shared.reload}>
                {t('pqp.retry')}
              </Button>
            )}
          </div>
        ) : cardState === 'collecting' ? (
          <p data-slot="pqp-pace-collecting" className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">
            {model.since ? t('pqp.pace.collecting', dayLabel(model.since, lang, { year: true }), fmt(model.have, lang), fmt(PACE_MIN_DAYS, lang))
              : t('pqp.pace.collectingSoon')}
          </p>
        ) : cardState === 'passed' ? (
          <p data-slot="pqp-pace-passed" className="m-0 text-sm [overflow-wrap:anywhere]">
            {internal ? t('pqp.pace.passedTarget', fmt(model.current, lang), dayLabel(internal, lang, { year: true }))
              : t('pqp.pace.passed', fmt(model.current, lang))}
          </p>
        ) : (
          <>
            <dl data-slot="pqp-pace-stats" className="m-0 grid grid-cols-2 gap-3 @xl/pqpc:grid-cols-4">
              {[
                ['now', fmt(model.current, lang)],
                ['required', weekly(model.requiredWeekly)],
                ['actual', model.actualWeekly == null ? '—' : model.actualWeekly < 0
                  ? t('pqp.pace.increase', fmt1(-model.actualWeekly, lang)) : weekly(model.actualWeekly)],
                ['projected', model.projectedAtDeadline == null ? '—' : fmt(model.projectedAtDeadline, lang)],
              ].map(([k, v]) => (
                <div key={k} data-slot="pqp-pace-stat" data-key={k} className="flex min-w-0 flex-col gap-1 rounded-lg border p-3">
                  <dt className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t(internal && k === 'projected' ? 'pqp.pace.projectedTarget' : `pqp.pace.${k}`)}</dt>
                  <dd className="m-0 text-lg font-semibold tabular-nums [overflow-wrap:anywhere]">{v}</dd>
                </div>
              ))}
            </dl>
            <p data-slot="pqp-pace-verdict" className="m-0 text-sm [overflow-wrap:anywhere]">
              {t(verdictKey(model, !!internal), ...verdictArgs(model, lang))}
            </p>
            {internal && (
              <p data-slot="pqp-pace-target" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
                {t('pqp.pace.targetNote', dayLabel(internal, lang, { year: true }))}
              </p>
            )}
            {model.stale && (
              <p data-slot="pqp-pace-stale" data-live={model.live ? 'true' : 'false'}
                className="m-0 rounded-lg border border-warning/40 bg-warning/10 px-3 py-2 text-sm text-warning [overflow-wrap:anywhere]">
                {t(model.live ? 'pqp.pace.stale' : 'pqp.pace.staleSnapshot', dayLabel(model.lastDay, lang, { year: true }))}
              </p>
            )}
            <div aria-hidden="true" className="min-w-0" data-slot="pqp-pace-chart">
              <ChartContainer config={config} className="aspect-auto h-56 w-full">
                <ComposedChart data={model.rows} margin={{ top: 16, right: 12, bottom: 0, left: -8 }}>
                  <CartesianGrid vertical={false} />
                  <XAxis dataKey="x" type="number" domain={[model.firstX, model.deadlineX]} tickLine={false} axisLine={false}
                    tickCount={5} allowDecimals={false} fontSize={11} tickFormatter={(x) => dl(x)} />
                  <YAxis allowDecimals={false} tickLine={false} axisLine={false} width={40} fontSize={11} domain={[0, 'auto']} />
                  <ChartTooltip cursor={false}
                    content={<ChartTooltipContent labelFormatter={(_, p) => dl(p?.[0]?.payload?.x, true)} />} />
                  <ReferenceLine x={model.todayX} {...REF_LINE} label={refLabel(t('pqp.pace.today'), 'insideTopRight')} />
                  <ReferenceLine x={model.deadlineX} {...REF_LINE}
                    label={refLabel(t(internal ? 'pqp.pace.targetLabel' : 'pqp.pace.deadlineLabel', dl(model.deadlineX, true)), 'insideTopRight')} />
                  <Line dataKey="actual" type="linear" stroke="var(--color-actual)" strokeWidth={2}
                    dot={loneDot(model.rows, 'actual', 'var(--color-actual)')}
                    activeDot={{ r: 4 }} connectNulls={false} isAnimationActive={false} />
                  <Line dataKey="required" type="linear" stroke="var(--color-required)" strokeWidth={1.5} strokeDasharray="6 4"
                    dot={{ r: 4 }} connectNulls isAnimationActive={false} />
                  <Line dataKey="projection" type="linear" stroke="var(--color-projection)" strokeWidth={2} strokeDasharray="2 3"
                    dot={{ r: 4 }} connectNulls isAnimationActive={false} />
                  <ChartLegend content={<ChartLegendContent className="flex-wrap gap-x-4 gap-y-1" />} />
                </ComposedChart>
              </ChartContainer>
            </div>
            {model.velocity.length > 0 && (
              <div data-slot="pqp-pace-velocity" className="flex min-w-0 flex-col gap-2">
                <h3 className="m-0 text-sm font-medium">{t('pqp.pace.velocityTitle')}</h3>
                <p className="m-0 text-xs text-muted-foreground">{t('pqp.pace.velocityDesc')}</p>
                {velocityFlat(model.velocity) ? (
                  <p data-slot="pqp-pace-velocity-flat" className="m-0 text-sm text-muted-foreground">
                    {t('pqp.pace.velocityFlat', fmt(model.velocity.filter((w) => w.delta != null).length, lang))}
                  </p>
                ) : (
                <div aria-hidden="true" className="min-w-0">
                  <ChartContainer config={config} className="aspect-auto h-28 w-full">
                    <BarChart data={model.velocity} margin={{ top: 4, right: 12, bottom: 0, left: -8 }}>
                      <CartesianGrid vertical={false} />
                      <XAxis dataKey="weekEnd" tickLine={false} axisLine={false} fontSize={11} interval="preserveStartEnd"
                        tickFormatter={(d) => dayLabel(d, lang)} />
                      <YAxis allowDecimals={false} tickLine={false} axisLine={false} width={40} fontSize={11}
                        domain={VELOCITY_DOMAIN} />
                      <ReferenceLine y={0} stroke="var(--border)" />
                      <ChartTooltip cursor={false}
                        content={<ChartTooltipContent labelFormatter={(_, p) => t('pqp.pace.velocityWeek', dayLabel(p?.[0]?.payload?.weekEnd, lang, { year: true }))} />} />
                      <Bar dataKey="delta" fill="var(--color-delta)" radius={4} maxBarSize={28} isAnimationActive={false} />
                    </BarChart>
                  </ChartContainer>
                </div>
                )}
              </div>
            )}
            <div data-slot="pqp-pace-table" className="sr-only">
              <Table>
                <TableCaption>{t('pqp.pace.tableCaption')}</TableCaption>
                <TableHeader>
                  <TableRow>
                    <TableHead scope="col">{t('pqp.trendDay')}</TableHead>
                    <TableHead scope="col">{t('pqp.pace.legendActual')}</TableHead>
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {srRows.map((r) => (
                    <TableRow key={r.x}><TableCell>{dl(r.x, true)}</TableCell><TableCell>{fmt(r.actual, lang)}</TableCell></TableRow>
                  ))}
                  {model.velocity.map((w) => (
                    <TableRow key={`w${w.weekEnd}`}>
                      <TableCell>{t('pqp.pace.velocityWeek', dayLabel(w.weekEnd, lang, { year: true }))}</TableCell>
                      <TableCell>{w.delta == null ? t('pqp.pace.velocityNone') : fmt(w.delta, lang)}</TableCell>
                    </TableRow>
                  ))}
                </TableBody>
              </Table>
            </div>
          </>
        )}
      </CardContent>
    </Card>
  )
}

/** Neden etkisi: yalnız o neden giderilseydi kaç kritik / riskli sertifika iyileşirdi (yatay, sıralı çubuklar). */
export function ReasonImpactCard({ data, lang }) {
  const t = useT()
  const ri = useMemo(() => reasonImpactRows(data), [data])
  if (!ri) return null
  const max = ri.items.reduce((m, r) => Math.max(m, r.affected), 0)
  return (
    <Card data-slot="pqp-impact" className="min-w-0">
      <CardHeader>
        <CardTitle className="flex items-center gap-2 text-base"><Target className="size-4" aria-hidden="true" />{t('pqp.impact.title')}</CardTitle>
        <CardDescription>{t('pqp.impact.desc')}</CardDescription>
      </CardHeader>
      <CardContent className="flex min-w-0 flex-col gap-3">
        {ri.considered === 0 || max === 0 ? (
          <p data-slot="pqp-impact-none" className="m-0 text-sm text-muted-foreground">{t('pqp.impact.none')}</p>
        ) : (
          <>
            <ul aria-hidden="true" className="m-0 flex list-none flex-wrap gap-x-4 gap-y-1 p-0 text-xs text-muted-foreground">
              <li className="flex items-center gap-1.5"><span className="inline-block size-2.5 rounded-sm bg-[var(--chart-1)]" />{t('pqp.impact.legendImproved')}</li>
              <li className="flex items-center gap-1.5">
                <span className="inline-block size-2.5 rounded-sm bg-[color-mix(in_oklab,var(--chart-1)_28%,var(--card))]" />{t('pqp.impact.legendAffected')}
              </li>
            </ul>
            <ul className="m-0 flex list-none flex-col gap-3 p-0">
              {ri.items.map((r) => (
                <li key={r.reason} data-slot="pqp-impact-row" data-reason={r.reason} data-improved={r.improved}
                  className="flex min-w-0 flex-col gap-1">
                  <div className="flex min-w-0 flex-wrap items-start justify-between gap-x-3 gap-y-0.5 text-sm">
                    <span className="min-w-0 [overflow-wrap:anywhere]">{t(`pqc.reason.${r.reason}`)}</span>
                    <span className="shrink-0 tabular-nums text-muted-foreground">
                      {t('pqp.impact.row', fmt(r.improved, lang), fmt(r.resolved, lang), fmt(r.affected, lang))}
                    </span>
                  </div>
                  <div className="relative h-2 w-full overflow-hidden rounded-full bg-muted" aria-hidden="true">
                    {r.affected > 0 && (
                      <span className="absolute inset-y-0 left-0 rounded-full bg-[color-mix(in_oklab,var(--chart-1)_28%,var(--card))]"
                        style={{ width: `${Math.max(1, (100 * r.affected) / max)}%` }} />
                    )}
                    {r.improved > 0 && (
                      <span className="absolute inset-y-0 left-0 rounded-full bg-[var(--chart-1)]"
                        style={{ width: `${Math.max(1, (100 * r.improved) / max)}%` }} />
                    )}
                  </div>
                </li>
              ))}
            </ul>
          </>
        )}
        {ri.unsimulated > 0 && (
          <p data-slot="pqp-impact-unsimulated" className="m-0 text-xs text-muted-foreground">
            {ri.unsimulated === 1 ? t('pqp.impact.unsimulated.one') : t('pqp.impact.unsimulated', fmt(ri.unsimulated, lang))}
          </p>
        )}
        <p className="m-0 text-xs text-muted-foreground">{t('pqp.impact.note')}</p>
      </CardContent>
    </Card>
  )
}

/** Öncelik haritasının ekran okuyucu tablosundaki satır sayısı (öncelik sırasıyla ilk N). */
const BUBBLE_TABLE_ROWS = 20

/** Öncelik haritası: x = bitişe kalan gün, y = öncelik, büyüklük = katman, renk = HNDL. Noktaya tıklamak sertifikayı açar. */
export function PriorityBubbleCard({ data, lang }) {
  const t = useT()
  const bp = useMemo(() => bubblePoints(data), [data])
  const config = useMemo(() => ({
    hndl: { label: t('pqp.bubbles.hndl'), color: 'var(--chart-5)' },
    other: { label: t('pqp.bubbles.other'), color: 'var(--chart-1)' },
  }), [t])
  if (!bp) return null
  const hndl = bp.points.filter((p) => p.hndl)
  const other = bp.points.filter((p) => !p.hndl)
  const daysLeft = num(data?.days_left)
  const open = (p) => { if (p?.domain) navigateTo('dashboard', { domain: p.domain, open: 'cert' }) }
  const onPoint = (e) => open(e?.payload ?? e)
  // Ekran okuyucu tablosu: öncelik sırasıyla ilk 20 (örnekleme değil — en önemliler); fazlası başlıkta "ilk 20 / N"
  const sr = [...bp.points].sort((a, b) => b.y - a.y).slice(0, BUBBLE_TABLE_ROWS)
  const deadlineLabel = dayLabel(data?.deadline, lang, { year: true })
  return (
    <Card data-slot="pqp-bubbles" data-count={bp.points.length} className="min-w-0">
      <CardHeader>
        <CardTitle className="flex items-center gap-2 text-base"><Crosshair className="size-4" aria-hidden="true" />{t('pqp.bubbles.title')}</CardTitle>
        <CardDescription>{t('pqp.bubbles.desc')}</CardDescription>
      </CardHeader>
      <CardContent className="flex min-w-0 flex-col gap-3">
        {bp.points.length === 0 ? (
          <p data-slot="pqp-bubbles-none" className="m-0 text-sm text-muted-foreground">{t('pqp.bubbles.none')}</p>
        ) : (
          <>
            <div data-slot="pqp-bubbles-chart" className="min-w-0">
              <ChartContainer config={config} className="aspect-auto h-64 w-full">
                <ScatterChart margin={{ top: 24, right: 12, bottom: 8, left: -8 }}>
                  <CartesianGrid />
                  <XAxis dataKey="x" type="number" name={t('pqp.bubbles.axisDays')} tickLine={false} axisLine={false} fontSize={11}
                    allowDecimals={false} label={{ value: t('pqp.bubbles.axisDays'), position: 'insideBottom', offset: -4, fontSize: 11, fill: 'var(--muted-foreground)' }} />
                  <YAxis dataKey="y" type="number" name={t('pqp.bubbles.axisPriority')} domain={[0, 100]} tickLine={false} axisLine={false}
                    width={40} fontSize={11} allowDecimals={false} />
                  <ZAxis dataKey="z" type="number" range={[60, 400]} />
                  {daysLeft != null && (
                    <ReferenceLine x={daysLeft} {...REF_LINE} label={refLabel(t('pqp.bubbles.deadline', deadlineLabel), 'top')} />
                  )}
                  <ChartTooltip cursor={false} content={({ active, payload }) => {
                    const p = active ? payload?.[0]?.payload : null
                    if (!p) return null
                    return (
                      <div className="grid max-w-72 gap-1 rounded-lg border bg-background px-2.5 py-1.5 text-xs shadow-xl">
                        <span className="font-medium [overflow-wrap:anywhere]">{p.domain}{p.port && p.port !== 443 ? `:${p.port}` : ''}</span>
                        <span className="text-muted-foreground">{t('pqp.bubbles.tip', fmt(p.x, lang), fmt(p.y, lang))}</span>
                        {p.team && <span className="text-muted-foreground [overflow-wrap:anywhere]">{p.team}</span>}
                      </div>
                    )
                  }} />
                  <Scatter name="other" data={other} fill="var(--color-other)" fillOpacity={0.75} stroke="var(--card)" strokeWidth={2}
                    onClick={onPoint} className="cursor-pointer" isAnimationActive={false} />
                  <Scatter name="hndl" data={hndl} fill="var(--color-hndl)" fillOpacity={0.8} stroke="var(--card)" strokeWidth={2}
                    onClick={onPoint} className="cursor-pointer" isAnimationActive={false} />
                  <ChartLegend content={<ChartLegendContent nameKey="value" className="flex-wrap gap-x-4 gap-y-1" />} />
                </ScatterChart>
              </ChartContainer>
            </div>
            <p className="m-0 text-xs text-muted-foreground">{t('pqp.bubbles.hint')}</p>
            <div data-slot="pqp-bubbles-table" className="sr-only">
              <Table>
                <TableCaption>
                  {bp.points.length > sr.length
                    ? t('pqp.bubbles.tableCaptionFirst', fmt(sr.length, lang), fmt(bp.points.length, lang))
                    : t('pqp.bubbles.tableCaption')}
                </TableCaption>
                <TableHeader>
                  <TableRow>
                    <TableHead scope="col">{t('pqp.bubbles.colDomain')}</TableHead>
                    <TableHead scope="col">{t('pqp.bubbles.axisDays')}</TableHead>
                    <TableHead scope="col">{t('pqp.bubbles.axisPriority')}</TableHead>
                    <TableHead scope="col">{t('pqp.bubbles.hndl')}</TableHead>
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {sr.map((p) => (
                    <TableRow key={`${p.domain}:${p.port}`}>
                      <TableCell>{p.domain}</TableCell><TableCell>{fmt(p.x, lang)}</TableCell><TableCell>{fmt(p.y, lang)}</TableCell>
                      <TableCell>{p.hndl ? t('pqp.bubbles.yes') : t('pqp.bubbles.no')}</TableCell>
                    </TableRow>
                  ))}
                </TableBody>
              </Table>
            </div>
          </>
        )}
        {bp.unplotted > 0 && (
          <p data-slot="pqp-bubbles-unplotted" className="m-0 text-xs text-muted-foreground">
            {bp.unplotted === 1 ? t('pqp.bubbles.unplotted.one') : t('pqp.bubbles.unplotted', fmt(bp.unplotted, lang))}
          </p>
        )}
      </CardContent>
    </Card>
  )
}

/** Isı hücresi zemin rengi: seviye tonunun kart rengine karışımı (≤ %50 — metin hep ön plan rengi, okunur). */
const HEAT_COLOR = {
  CRITICAL: 'var(--destructive)', RISK: 'var(--color-orange-500)', PARTIAL: 'var(--warning)', READY: 'var(--success)',
  UNKNOWN: 'var(--muted-foreground)', NOT_APPLICABLE: 'var(--muted-foreground)',
}
const heatBg = (level, intensity) => (intensity > 0
  ? `color-mix(in oklab, ${HEAT_COLOR[level]} ${Math.round(intensity * 50)}%, var(--card))` : undefined)

/**
 * Takım × seviye ısı haritası (TeamsCard'ın üçüncü görünümü): her takımın yığılmış dağılım çubuğu ve seviye hücreleri;
 * hücre yoğunluğu o seviyenin en büyük değerine göre. Sayılı hücre Tüm Sertifikalar'ı takım + seviyeyle açar.
 */
export function TeamHeatmap({ data, lang, name, onCell }) {
  const t = useT()
  const hm = useMemo(() => heatmapRows(data), [data])
  return (
    <div data-slot="pqp-heat" className="flex min-w-0 flex-col gap-3">
      <p className="m-0 text-xs text-muted-foreground">{t('pqp.heat.note')}</p>
      <div role="table" aria-label={t('pqp.heat.caption')} className="flex min-w-0 flex-col gap-2">
        <div role="row" className="hidden min-w-0 grid-cols-[minmax(0,1fr)_repeat(6,minmax(3rem,4.5rem))] gap-1 text-xs text-muted-foreground @2xl/pqp:grid">
          <span role="columnheader">{t('pqp.colTeam')}</span>
          {TILE_LEVELS.map((l) => <span key={l} role="columnheader" className="text-center [overflow-wrap:anywhere]">{t(`pqc.short.${l}`)}</span>)}
        </div>
        {hm.rows.map((r) => (
          <div key={r.teamId ?? 'none'} role="row" data-slot="pqp-heat-row" data-team={r.teamId ?? ''}
            className="grid min-w-0 grid-cols-3 gap-1 rounded-lg border p-2 @md/pqp:grid-cols-6 @2xl/pqp:grid-cols-[minmax(0,1fr)_repeat(6,minmax(3rem,4.5rem))] @2xl/pqp:border-0 @2xl/pqp:p-0">
            <div role="rowheader" className="col-span-3 flex min-w-0 flex-col gap-1 @md/pqp:col-span-6 @2xl/pqp:col-span-1">
              <span className="text-sm font-medium [overflow-wrap:anywhere]">{name(r)}</span>
              <span data-slot="pqp-heat-bar" aria-hidden="true" className="flex h-2 w-full overflow-hidden rounded-full bg-muted">
                {r.total > 0 && TILE_LEVELS.map((l) => (r.counts[l] > 0 ? (
                  <span key={l} data-level={l} className={cn('h-full', PQC_BAR[l])} style={{ width: `${(100 * r.counts[l]) / r.total}%` }} />
                ) : null))}
              </span>
            </div>
            {TILE_LEVELS.map((l) => {
              const c = r.counts[l]
              const label = t('pqp.heat.cellAria', name(r), t(`pqc.short.${l}`), fmt(c, lang))
              const style = { backgroundColor: heatBg(l, heatIntensity(c, hm.colMax[l])) }
              return (
                <div key={l} role="cell" className="min-w-0">
                  {c > 0 ? (
                    <Button type="button" variant="ghost" data-slot="pqp-heat-cell" data-level={l} data-count={c} aria-label={label}
                      onClick={() => onCell(r, l)} style={style}
                      className="flex h-auto min-h-10 w-full flex-col gap-0 whitespace-normal rounded-md px-1 py-1 text-foreground tabular-nums hover:opacity-90">
                      <span className="text-sm font-semibold">{fmt(c, lang)}</span>
                      <span className="text-[10px] leading-tight text-muted-foreground [overflow-wrap:anywhere] @2xl/pqp:hidden">{t(`pqc.short.${l}`)}</span>
                    </Button>
                  ) : (
                    <span data-slot="pqp-heat-cell" data-level={l} data-count={0} aria-label={label}
                      className="flex min-h-10 w-full flex-col items-center justify-center rounded-md text-muted-foreground tabular-nums">
                      <span className="text-sm">0</span>
                      <span className="text-[10px] leading-tight [overflow-wrap:anywhere] @2xl/pqp:hidden">{t(`pqc.short.${l}`)}</span>
                    </span>
                  )}
                </div>
              )
            })}
          </div>
        ))}
      </div>
      {hm.more > 0 && <p data-slot="pqp-heat-more" className="m-0 text-xs text-muted-foreground">{t('pqp.heat.more', fmt(hm.more, lang))}</p>}
    </div>
  )
}

const SCORE_DAYS = [30, 90]

/** Açıklamadaki çizgi örneği: takımın rengi VE deseni (renkleri yakın iki takım desenle ayrılır). */
const legendLine = (color, dash) => function TeamLegendLine() {
  return (
    <svg data-slot="pqp-team-legend-line" data-dash={dash || 'solid'} width="20" height="8" viewBox="0 0 20 8"
      aria-hidden="true" className="h-2! w-5! shrink-0">
      <line x1="1" y1="4" x2="19" y2="4" style={{ stroke: color }} strokeWidth="2" strokeLinecap="round"
        strokeDasharray={dash || undefined} />
    </svg>
  )
}

/** Takım hazırlık puanı eğilimi: özetin ilk 8 takımı, tek sunucu okuması; hedef çizgisi; puansız gün boşluk. */
export function TeamScoreTrendCard({ scope, lang }) {
  const t = useT()
  const [days, setDays] = useState(30)
  const [state, setState] = useState('loading')   // loading | ok | failed | unsupported
  const [resp, setResp] = useState(null)
  const [nonce, setNonce] = useState(0)
  const seq = useRef(0)
  const retry = useCallback(() => setNonce((v) => v + 1), [])
  useEffect(() => {
    const my = ++seq.current
    const ctl = new AbortController()
    setState('loading')
    setResp(null)
    const fn = api?.pqc?.teamScores
    if (typeof fn !== 'function') { setState('unsupported'); return () => ctl.abort() }
    Promise.resolve().then(() => fn({ scope, days }, { signal: ctl.signal })).then((res) => {
      if (my !== seq.current) return
      if (res?.success && res.data && Array.isArray(res.data.teams)) { setResp(res.data); setState('ok'); return }
      const status = Number(res?.errorInfo?.status ?? res?.status)
      setState(status === 404 || status === 405 ? 'unsupported' : 'failed')
    }).catch(() => { if (my === seq.current && !ctl.signal.aborted) setState('failed') })
    return () => ctl.abort()
  }, [scope, days, nonce])

  const lines = useMemo(() => teamScoreLines(resp), [resp])
  const target = num(resp?.team_target)
  const teamName = (l) => (l.teamId == null ? t('pqp.teamNone') : (l.name || t('pqp.teamUnnamed')))
  const config = useMemo(() => Object.fromEntries((lines?.lines || []).map((l) => [l.key,
    { label: teamName(l), color: l.color, icon: legendLine(l.color, l.dash) }])),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [lines, t])
  const sr = useMemo(() => (lines ? sampleRows(lines.rows, 12) : []), [lines])
  const cardState = state === 'ok' && lines && (!lines.anyScore || lines.rows.length < 2) ? 'collecting' : state
  return (
    <Card data-slot="pqp-team-scores" data-state={cardState} className="@container/pqts min-w-0">
      <CardHeader className="flex flex-col gap-3 @md/pqts:flex-row @md/pqts:items-start @md/pqts:justify-between">
        <div className="min-w-0">
          <CardTitle className="flex items-center gap-2 text-base"><Users className="size-4" aria-hidden="true" />{t('pqp.teamScores.title')}</CardTitle>
          <CardDescription>{t('pqp.teamScores.desc')}</CardDescription>
        </div>
        <SegmentedControl value={String(days)} onChange={(v) => setDays(SCORE_DAYS.includes(Number(v)) ? Number(v) : 30)}
          ariaLabel={t('pqp.teamScores.range')} options={SCORE_DAYS.map((d) => ({ value: String(d), label: t('pqp.trendDays', d) }))} />
      </CardHeader>
      <CardContent className="flex min-w-0 flex-col gap-3">
        {state === 'loading' ? <Skeleton className="h-52 w-full" /> : state === 'unsupported' ? (
          <p data-slot="pqp-team-scores-unsupported" className="m-0 text-sm text-muted-foreground">{t('pqp.teamScores.unsupported')}</p>
        ) : state === 'failed' ? (
          <div className="flex min-w-0 flex-wrap items-center gap-3">
            <p data-slot="pqp-team-scores-failed" role="alert" className="m-0 min-w-0 flex-1 basis-56 text-sm text-destructive">
              {t('pqp.teamScores.failed')}
            </p>
            <Button type="button" variant="outline" size="sm" data-slot="pqp-team-scores-retry" className="pointer-coarse:h-10" onClick={retry}>
              {t('pqp.retry')}
            </Button>
          </div>
        ) : lines.lines.length === 0 ? (
          <p data-slot="pqp-team-scores-none" className="m-0 text-sm text-muted-foreground">{t('pqp.teamScores.none')}</p>
        ) : cardState === 'collecting' ? (
          <p data-slot="pqp-team-scores-collecting" className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">
            {resp?.collecting_since ? t('pqp.trendCollecting', dayLabel(resp.collecting_since, lang, { year: true })) : t('pqp.trendCollectingSoon')}
          </p>
        ) : (
          <>
            <div aria-hidden="true" className="min-w-0" data-slot="pqp-team-scores-chart">
              <ChartContainer config={config} className="aspect-auto h-60 w-full">
                <LineChart data={lines.rows} margin={{ top: 16, right: 12, bottom: 0, left: -8 }}>
                  <CartesianGrid vertical={false} />
                  <XAxis dataKey="day" tickLine={false} axisLine={false} interval="preserveStartEnd" minTickGap={28} fontSize={11}
                    tickFormatter={(d) => dayLabel(d, lang)} />
                  <YAxis domain={[0, 100]} allowDecimals={false} tickLine={false} axisLine={false} width={40} fontSize={11} />
                  <ChartTooltip cursor={false}
                    content={<ChartTooltipContent labelFormatter={(_, p) => dayLabel(p?.[0]?.payload?.day, lang, { year: true })} />} />
                  {target != null && (
                    <ReferenceLine y={target} {...REF_LINE} label={refLabel(t('pqp.teamScores.target', fmt(target, lang)), 'insideBottomLeft')} />
                  )}
                  {lines.lines.map((l) => (
                    <Line key={l.key} dataKey={l.key} type="linear" stroke={`var(--color-${l.key})`} strokeWidth={2}
                      strokeDasharray={l.dash || undefined} dot={loneDot(lines.rows, l.key, `var(--color-${l.key})`)}
                      activeDot={{ r: 4 }} connectNulls={false}
                      isAnimationActive={false} />
                  ))}
                  <ChartLegend content={<ChartLegendContent className="flex-wrap gap-x-4 gap-y-1" />} />
                </LineChart>
              </ChartContainer>
            </div>
            {lines.more > 0 && (
              <p data-slot="pqp-team-scores-more" className="m-0 text-xs text-muted-foreground">{t('pqp.teamScores.more', fmt(lines.more, lang), fmt(lines.lines.length, lang))}</p>
            )}
            <div data-slot="pqp-team-scores-table" className="sr-only">
              <Table>
                <TableCaption>{t('pqp.teamScores.tableCaption')}</TableCaption>
                <TableHeader>
                  <TableRow>
                    <TableHead scope="col">{t('pqp.trendDay')}</TableHead>
                    {lines.lines.map((l) => <TableHead key={l.key} scope="col">{teamName(l)}</TableHead>)}
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {sr.map((r) => (
                    <TableRow key={r.day}>
                      <TableCell>{dayLabel(r.day, lang, { year: true })}</TableCell>
                      {lines.lines.map((l) => <TableCell key={l.key}>{fmt(r[l.key], lang)}</TableCell>)}
                    </TableRow>
                  ))}
                </TableBody>
              </Table>
            </div>
          </>
        )}
      </CardContent>
    </Card>
  )
}
