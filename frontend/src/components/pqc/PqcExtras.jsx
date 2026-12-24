import { useEffect, useMemo, useRef, useState } from 'react'
import { CalendarRange, Download, FileJson, FileSpreadsheet, FileText, Presentation, TrendingDown } from 'lucide-react'
import { api } from '../../api/client'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { importWithDeadline } from '../../utils/importWithDeadline.js'
import { clientFailure } from '../../utils/errorMessages.js'
import { useToast } from '../ui/Toast.jsx'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/shadcn/card'
import { DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuSeparator, DropdownMenuTrigger } from '@/components/shadcn/dropdown-menu'
import { Skeleton } from '@/components/shadcn/skeleton'
import {
  Area, AreaChart, CartesianGrid, ChartContainer, ChartLegend, ChartLegendContent, ChartTooltip, ChartTooltipContent, XAxis, YAxis,
} from '@/components/shadcn/chart'
import { Table, TableBody, TableCaption, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { cn } from '@/lib/utils'
import {
  TREND_LEVELS, catalogInfo, cbomOutcome, expiryCalendar, exportSheets, num, presentationModel, sampleRows, trendDelta,
  trendPoints,
} from './pqcPageModel.js'
import { presentationRenewal, renewalSheets } from './pqcRenewalModel.js'

/**
 * Kuantum Geçişi sayfası ek kartları (paket D2, 2026-12-11): kritik sertifikaların yenileme takvimi, günlük eğilim
 * (burn-down) ve Excel / PDF dışa aktarımı. Bilinmeyen hiçbir yerde yeşil değil; okunamayan seri "okunamadı" der.
 */

const fmt = (v, lang) => { const n = num(v); return n == null ? '—' : n.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR') }

/**
 * Saf gün (yyyy-MM-dd, İstanbul günü) → yerel kısa / uzun etiket; tarayıcının saat dilimi etkilemez (UTC'de kurulur).
 * Okunamayan değer olduğu gibi döner (paket H: eksenlerde ham "MM-DD" yerine yerelleştirilmiş gün).
 */
export function dayLabel(day, lang, { year = false } = {}) {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(String(day ?? ''))
  if (!m) return String(day ?? '')
  const d = new Date(Date.UTC(Number(m[1]), Number(m[2]) - 1, Number(m[3])))
  return d.toLocaleDateString(lang === 'en' ? 'en-GB' : 'tr-TR',
    year ? { day: 'numeric', month: 'short', year: 'numeric', timeZone: 'UTC' } : { day: 'numeric', month: 'short', timeZone: 'UTC' })
}

function monthLabel(ym, lang) {
  const [y, m] = ym.split('-').map(Number)
  return new Date(Date.UTC(y, m - 1, 1)).toLocaleDateString(lang === 'en' ? 'en-GB' : 'tr-TR',
    { month: 'short', year: 'numeric', timeZone: 'UTC' })
}

/** Kritik sertifikaların bitiş takvimi: kural tarihinden önce / sonra ve ay ay çubuk. Alan yoksa (eski sunucu) çizilmez. */
export function ExpiryCard({ data, lang }) {
  const t = useT()
  const cal = expiryCalendar(data)
  if (!cal) return null
  const critical = num(data?.levels?.CRITICAL) || 0
  return (
    <Card data-slot="pqp-expiry" className="min-w-0">
      <CardHeader>
        <CardTitle className="flex items-center gap-2 text-base"><CalendarRange className="size-4" aria-hidden="true" />{t('pqp.expiryTitle')}</CardTitle>
        <CardDescription>{t('pqp.expiryDesc')}</CardDescription>
      </CardHeader>
      <CardContent className="flex min-w-0 flex-col gap-4">
        {critical === 0 ? (
          <p data-slot="pqp-expiry-none" className="m-0 text-sm text-muted-foreground">{t('pqp.expiryNone')}</p>
        ) : (
          <>
            <div className="grid grid-cols-1 gap-2 @md/pqp:grid-cols-3">
              <div data-slot="pqp-expiry-before" className="rounded-lg border p-3">
                <div className="text-2xl font-semibold tabular-nums">{fmt(cal.before, lang)}</div>
                <div className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('pqp.expiryBefore')}</div>
              </div>
              <div data-slot="pqp-expiry-after" className="rounded-lg border border-destructive/40 bg-destructive/5 p-3">
                <div className="text-2xl font-semibold tabular-nums text-destructive">{fmt(cal.after, lang)}</div>
                <div className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('pqp.expiryAfter')}</div>
              </div>
              <div data-slot="pqp-expiry-unknown" className="rounded-lg border p-3">
                <div className="text-2xl font-semibold tabular-nums">{fmt(cal.unknown, lang)}</div>
                <div className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('pqp.expiryUnknown')}</div>
              </div>
            </div>
            {cal.months.length > 0 && (
              <ul className="m-0 flex list-none flex-col gap-1.5 p-0" aria-label={t('pqp.expiryMonths')}>
                {cal.months.map((m) => (
                  <li key={m.month} data-slot="pqp-expiry-month" data-month={m.month} data-before={m.before ? 'true' : 'false'}
                    className="grid min-w-0 grid-cols-[6.5rem_minmax(0,1fr)_3rem] items-center gap-2 text-sm">
                    <span className={cn('tabular-nums', m.deadlineMonth && 'font-semibold')}>{monthLabel(m.month, lang)}</span>
                    <span className="flex h-2.5 min-w-0 overflow-hidden rounded-full bg-muted" aria-hidden="true">
                      <span className="flex h-full overflow-hidden rounded-full"
                        style={{ width: `${cal.max ? Math.max(4, (m.count / cal.max) * 100) : 0}%` }}>
                        {m.beforeCount > 0 && <span data-slot="pqp-expiry-seg-before" className="block h-full bg-warning"
                          style={{ width: `${(m.beforeCount / m.count) * 100}%` }} />}
                        {m.afterCount > 0 && <span data-slot="pqp-expiry-seg-after" className="block h-full bg-destructive"
                          style={{ width: `${(m.afterCount / m.count) * 100}%` }} />}
                      </span>
                    </span>
                    <span className="text-right tabular-nums">{fmt(m.count, lang)}</span>
                  </li>
                ))}
              </ul>
            )}
            {cal.expired > 0 && (
              <p data-slot="pqp-expiry-expired" className="m-0 text-xs text-destructive [overflow-wrap:anywhere]">{t('pqp.expiryExpired', fmt(cal.expired, lang))}</p>
            )}
            {cal.truncated && <p className="m-0 text-xs text-muted-foreground">{t('pqp.expiryTruncated')}</p>}
            <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('pqp.expiryHint')}</p>
          </>
        )}
      </CardContent>
    </Card>
  )
}

const TREND_COLORS = {
  CRITICAL: 'var(--destructive)',
  RISK: 'var(--color-orange-500)',
  PARTIAL: 'var(--warning)',
  READY: 'var(--success)',
  UNKNOWN: 'var(--muted-foreground)',
}
const RANGES = [30, 90, 365]

/** Sayfanın paylaşılan seri okumasının gün sayısı: bu aralıkta kart kendi isteğini atmaz (paket H). */
export const TREND_SHARED_DAYS = 90

/**
 * Günlük eğilim: seviye sayıları üst üste alan grafiği + kritik / risk değişimi. Seri sunucuda saatlik tıkla birikir.
 * `shared` (paket H) = sayfanın 90 günlük seri okuması ({state, data}); 90 gün seçiliyken onu kullanır, diğer aralıklar
 * kendi okumasını yapar. Verilmezse (tek başına kullanım) her aralığı kendisi okur.
 */
export function TrendCard({ scope, lang, shared = null }) {
  const t = useT()
  const [days, setDays] = useState(90)
  const [ownState, setState] = useState('loading')   // loading | ok | failed | unsupported
  const [ownSeries, setSeries] = useState(null)
  const seq = useRef(0)
  const useShared = shared != null && days === TREND_SHARED_DAYS
  const state = useShared ? (shared.state === 'ok' && !Array.isArray(shared.data?.points) ? 'failed' : shared.state || 'loading') : ownState
  const series = useShared ? (shared.state === 'ok' ? shared.data : null) : ownSeries

  useEffect(() => {
    if (useShared) { seq.current++; return undefined }
    const my = ++seq.current
    const ctl = new AbortController()
    setState('loading')
    setSeries(null)
    api.pqc.series({ scope, days }, { signal: ctl.signal }).then((res) => {
      if (my !== seq.current) return
      if (res?.success && res.data && Array.isArray(res.data.points)) { setSeries(res.data); setState('ok'); return }
      const status = Number(res?.errorInfo?.status ?? res?.status)
      setState(status === 404 || status === 405 ? 'unsupported' : 'failed')
    }).catch(() => { if (my === seq.current && !ctl.signal.aborted) setState('failed') })
    return () => ctl.abort()
  }, [scope, days, useShared])

  const points = useMemo(() => trendPoints(series), [series])
  const delta = trendDelta(points)
  const config = useMemo(() => Object.fromEntries(TREND_LEVELS.map((l) => [l, { label: t(`pqc.short.${l}`), color: TREND_COLORS[l] }])), [t])
  const last = points[points.length - 1]

  const srRows = useMemo(() => sampleRows(points, 12), [points])

  return (
    <Card data-slot="pqp-trend" data-state={state} className="@container/pqtr min-w-0">
      <CardHeader className="flex flex-col gap-3 @md/pqtr:flex-row @md/pqtr:items-start @md/pqtr:justify-between">
        <div className="min-w-0">
          <CardTitle className="flex items-center gap-2 text-base"><TrendingDown className="size-4" aria-hidden="true" />{t('pqp.trendTitle')}</CardTitle>
          <CardDescription>{t('pqp.trendDesc')}</CardDescription>
        </div>
        <SegmentedControl value={String(days)} onChange={(v) => setDays(Number(v))} ariaLabel={t('pqp.trendRange')}
          options={RANGES.map((d) => ({ value: String(d), label: t('pqp.trendDays', d) }))} />
      </CardHeader>
      <CardContent className="flex min-w-0 flex-col gap-3">
        {state === 'loading' ? <Skeleton className="h-44 w-full" /> : state === 'unsupported' ? (
          <p data-slot="pqp-trend-unsupported" className="m-0 text-sm text-muted-foreground">{t('pqp.trendUnsupported')}</p>
        ) : state === 'failed' ? (
          <p data-slot="pqp-trend-failed" role="alert" className="m-0 text-sm text-destructive">{t('pqp.trendFailed')}</p>
        ) : points.length < 2 ? (
          <p data-slot="pqp-trend-collecting" className="m-0 text-sm text-muted-foreground">
            {series?.collecting_since ? t('pqp.trendCollecting', dayLabel(series.collecting_since, lang, { year: true })) : t('pqp.trendCollectingSoon')}
          </p>
        ) : (
          <>
            <p data-slot="pqp-trend-summary" className="m-0 text-sm [overflow-wrap:anywhere]">
              {t('pqp.trendLast', fmt(last.CRITICAL, lang), fmt(last.RISK, lang))}{' '}
              {delta != null && (
                <span data-slot="pqp-trend-delta" data-dir={delta < 0 ? 'down' : delta > 0 ? 'up' : 'flat'}
                  className={cn(delta > 0 && 'text-destructive')}>
                  {delta < 0 ? t('pqp.trendDown', fmt(-delta, lang)) : delta > 0 ? t('pqp.trendUp', fmt(delta, lang)) : t('pqp.trendFlat')}
                </span>
              )}
            </p>
            <div aria-hidden="true" className="min-w-0" data-slot="pqp-trend-chart">
              <ChartContainer config={config} className="aspect-auto h-56 w-full">
                <AreaChart data={points} margin={{ top: 8, right: 8, bottom: 0, left: -8 }}>
                  <CartesianGrid vertical={false} strokeOpacity={0.6} />
                  <XAxis dataKey="day" tickLine={false} axisLine={false} interval="preserveStartEnd" minTickGap={28} fontSize={11}
                    tickFormatter={(d) => dayLabel(d, lang)} />
                  <YAxis allowDecimals={false} tickLine={false} axisLine={false} width={40} fontSize={11} />
                  <ChartTooltip cursor={false}
                    content={<ChartTooltipContent labelFormatter={(_, p) => dayLabel(p?.[0]?.payload?.day, lang, { year: true })} />} />
                  {TREND_LEVELS.map((l) => (
                    <Area key={l} dataKey={l} type="monotone" stackId="lv" stroke={`var(--color-${l})`} strokeWidth={2}
                      fill={`var(--color-${l})`} fillOpacity={0.35} isAnimationActive={false} />
                  ))}
                  <ChartLegend content={<ChartLegendContent className="flex-wrap gap-x-4 gap-y-1" />} />
                </AreaChart>
              </ChartContainer>
            </div>
            <p className="sr-only">{t('pqp.trendSr', dayLabel(points[0].day, lang, { year: true }), dayLabel(last.day, lang, { year: true }),
              fmt(points[0].ACTION, lang), fmt(last.ACTION, lang))}</p>
            <div data-slot="pqp-trend-table" className="sr-only">
              <Table>
                <TableCaption>{t('pqp.trendTableCaption')}</TableCaption>
                <TableHeader>
                  <TableRow>
                    <TableHead scope="col">{t('pqp.trendDay')}</TableHead>
                    {TREND_LEVELS.map((l) => <TableHead key={l} scope="col">{t(`pqc.short.${l}`)}</TableHead>)}
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {srRows.map((p) => (
                    <TableRow key={p.day}>
                      <TableCell>{dayLabel(p.day, lang, { year: true })}</TableCell>
                      {TREND_LEVELS.map((l) => <TableCell key={l}>{fmt(p[l], lang)}</TableCell>)}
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

/** Excel / PDF dışa aktarım menüsü — modül yalnız tıklamada iner; tarayıcı indirmeyi başlatamazsa hata söylenir. */
export function ExportMenu({ data, scope = 'mine' }) {
  const t = useT()
  const { lang } = useLanguage()
  const toast = useToast()
  const [busy, setBusy] = useState(null)
  const run = async (kind) => {
    if (busy) return
    setBusy(kind)
    try {
      if (kind === 'cbom') {
        // CBOM sunucuda üretilir (paket F3): sayılar sayfayla aynı liste + kapsam; eski pod 404 / 405 → "bu sürümde yok"
        let res
        try { res = await api.pqc.cbom({ scope }) } catch { res = { success: false, status: 0 } }
        const o = cbomOutcome(res)
        if (o === 'ok') toast.success(res.certificates != null ? t('pqp.x.cbomDone', res.certificates) : t('pqp.x.cbomDonePlain'))
        else if (o === 'truncated') toast.info(t('pqp.x.cbomTruncated', res.certificates ?? '—'))
        else if (o === 'unsupported') toast.info(t('pqp.x.cbomUnsupported'))
        else if (o === 'download') toast.error(t('pqp.x.failed'))
        else toast.error(res?.error || t('pqp.x.cbomFailed'), { details: res?.errorInfo })
        return
      }
      const mod = await importWithDeadline(() => import('./pqcExport.js'))
      let ok
      if (kind === 'presentation') {
        ok = await mod.exportPqcPresentation({ ...presentationModel(data), renewal: presentationRenewal(data) }, t, lang)
      } else {
        // Paket K-C: yenileme tuzağı + ömür sayfaları ek (blok yoksa null — sayfa yok)
        const sheets = { ...exportSheets(data, t), ...renewalSheets(data, t) }
        ok = kind === 'xlsx' ? mod.exportPqcXlsx(sheets, t) : await mod.exportPqcPdf(sheets, t)
      }
      if (ok === false) toast.error(t('pqp.x.failed'))
    } catch (e) {
      const f = clientFailure(e, { fallback: t('pqp.x.failed'), chunk: t('pqp.x.failed') })
      toast.error(f.message, { details: f.details })
    } finally { setBusy(null) }
  }
  // Menü açılınca modül önceden iner: tıklama ile indirme arasında yavaş bir modül yüklemesi kalmasın (bayat paket / soğuk
  // sunucu). Hata yutulur — gerçek hata tıklamada `run` içinde söylenir.
  const prefetch = (open) => { if (open) importWithDeadline(() => import('./pqcExport.js')).catch(() => {}) }
  return (
    <DropdownMenu onOpenChange={prefetch}>
      <DropdownMenuTrigger asChild>
        <Button variant="outline" data-slot="pqp-export" disabled={!data || !!busy} aria-busy={busy ? true : undefined}>
          <Download aria-hidden="true" />{t('pqp.x.menu')}
        </Button>
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end">
        <DropdownMenuItem data-format="xlsx" onSelect={() => run('xlsx')}><FileSpreadsheet aria-hidden="true" />{t('pqp.x.xlsx')}</DropdownMenuItem>
        <DropdownMenuItem data-format="pdf" onSelect={() => run('pdf')}><FileText aria-hidden="true" />{t('pqp.x.pdf')}</DropdownMenuItem>
        <DropdownMenuItem data-format="presentation" onSelect={() => run('presentation')}><Presentation aria-hidden="true" />{t('pqp.x.presentation')}</DropdownMenuItem>
        <DropdownMenuSeparator />
        <DropdownMenuItem data-format="cbom" onSelect={() => run('cbom')}><FileJson aria-hidden="true" />{t('pqp.x.cbom')}</DropdownMenuItem>
      </DropdownMenuContent>
    </DropdownMenu>
  )
}

/**
 * Gömülü Chrome Root Store kataloğunun künyesi (paket F3): sürüm + tarih sönük bilgi satırı; 90 günden eskiyse uyarı bandı
 * (yenileme betiği adıyla). Alan yoksa (eski sunucu) çizilmez; tazelik bilinmiyorsa uyarı da "taze" de demez.
 */
export function CatalogNote({ catalog, lang }) {
  const t = useT()
  const c = catalogInfo(catalog)
  if (!c) return null
  const date = c.retrieved ? new Date(`${c.retrieved}T00:00:00Z`).toLocaleDateString(lang === 'en' ? 'en-GB' : 'tr-TR',
    { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' }) : '—'
  const version = c.version == null ? '—' : String(c.version)
  if (c.stale === true) {
    return (
      <div role="status" data-slot="pqp-catalog" data-stale="true"
        className="rounded-lg border border-warning/40 bg-warning/10 px-3 py-2 text-sm text-warning [overflow-wrap:anywhere]">
        {t('pqp.catalog.stale', version, date, c.ageDays ?? '—')}{' '}
        <code className="rounded bg-muted px-1 font-mono text-xs text-foreground">scripts/refresh-chrome-root-store.sh</code>
      </div>
    )
  }
  return (
    <p data-slot="pqp-catalog" data-stale={c.stale === false ? 'false' : 'unknown'}
      className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
      {t('pqp.catalog.info', version, date)}
    </p>
  )
}
