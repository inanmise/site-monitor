import { useMemo } from 'react'
import { RotateCcw, X } from 'lucide-react'
import { useT, useDateLocale } from '../../i18n/index.jsx'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import StatusBlock from '../ui/StatusBlock.jsx'
import { Spinner } from '../ui/Progress.jsx'
import { Card } from '@/components/shadcn/card'
import { Button } from '@/components/shadcn/button'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { Table, TableBody, TableCaption, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import {
  ChartContainer, ChartTooltip, ChartLegend, ChartLegendContent, BarChart, Bar, XAxis, YAxis, CartesianGrid, Cell,
} from '@/components/shadcn/chart'
import { cn } from '@/lib/utils'
import { SEV_COLOR, TREND_RANGES, formatDay, monthLabel } from './incidentHistoryModel.js'

// Yığılmış çubuklar alttan üste LOW → CRITICAL (kritik en üstte, en belirgin). Renk shadcn Chart deseniyle: config →
// ChartStyle `--color-<anahtar>` üretir, çubuk `var(--color-<anahtar>)` ile boyanır.
const LEGEND_ORDER = ['critical', 'high', 'medium', 'low']
const SEV_BARS = [
  { key: 'low', sev: 'LOW' },
  { key: 'medium', sev: 'MEDIUM' },
  { key: 'high', sev: 'HIGH' },
  { key: 'critical', sev: 'CRITICAL' },
]
// Dokunmatikte trend denetimleri ≥ 40 px (ToggleGroup öğeleri)
const SEG_TOUCH = 'pointer-coarse:[&_[data-slot=toggle-group-item]]:h-10 pointer-coarse:[&_[data-slot=toggle-group-item]]:min-w-10 max-sm:[&_[data-slot=toggle-group-item]]:h-10 max-sm:[&_[data-slot=toggle-group-item]]:min-w-10'

/** Temalı ipucu (shadcn yüzey jetonları): gün / ay + sıfır olmayan önem kırılımı + toplam. */
function TrendTooltip({ active, payload, t, labelOf }) {
  if (!active || !payload?.length) return null
  const p = payload[0]?.payload || {}
  const rows = [['CRITICAL', p.critical], ['HIGH', p.high], ['MEDIUM', p.medium], ['LOW', p.low]].filter(([, v]) => v > 0)
  return (
    <div className="rounded-lg border bg-popover px-2.5 py-1.5 text-xs text-popover-foreground shadow-lg">
      <div className={cn('font-bold', rows.length && 'mb-0.5')}>{labelOf(p)}</div>
      {rows.map(([k, v]) => (
        <div key={k} className="flex items-center gap-1.5 leading-normal">
          <span aria-hidden="true" className="size-2 shrink-0 rounded-[2px]" style={{ background: SEV_COLOR[k] }} />
          <span>{t('inc.sev' + k)}: <b>{v}</b></span>
        </div>
      ))}
      <div className="mt-0.5 text-muted-foreground">{t('inc.trendTotal')}: <b>{p.count || 0}</b></div>
    </div>
  )
}

/** Ekran okuyucu tablosu — grafiğin sayıları (ay başına toplam + önem kırılımı). */
function MonthlySrTable({ rows, t, locale, title }) {
  return (
    <div className="sr-only" data-slot="ih-monthly-table">
      <Table>
        <TableCaption>{t('inc.trendSrCaption', title)}</TableCaption>
        <TableHeader>
          <TableRow>
            <TableHead scope="col">{t('inc.monthCol')}</TableHead>
            <TableHead scope="col">{t('inc.monthTotal')}</TableHead>
            {LEGEND_ORDER.map((k) => <TableHead key={k} scope="col">{t('inc.sev' + k.toUpperCase())}</TableHead>)}
          </TableRow>
        </TableHeader>
        <TableBody>
          {rows.map((r) => (
            <TableRow key={r.month}>
              <TableCell>{monthLabel(r.month, locale, { long: true })}</TableCell>
              <TableCell>{r.count}</TableCell>
              {LEGEND_ORDER.map((k) => <TableCell key={k}>{r[k]}</TableCell>)}
            </TableRow>
          ))}
        </TableBody>
      </Table>
    </div>
  )
}

/** Aylık görünüm gövdesi: yükleniyor / okunamadı / grafik. Okunamayan veri ASLA boş grafik ya da 0 gösterilmez. */
function MonthlyBody({ monthly, config, selectedMonth, onMonthClick, t, locale, title }) {
  const status = monthly?.status ?? 'idle'
  const data = Array.isArray(monthly?.data) ? monthly.data : []
  if (status === 'failed') {
    return (
      <div data-slot="ih-monthly-failed">
        <StatusBlock tone="danger" role="alert" title={t('inc.monthlyUnread')} className="rounded-lg border py-6"
          actions={monthly?.onRetry ? (
            <Button type="button" variant="outline" className="pointer-coarse:h-10 max-sm:h-10" onClick={monthly.onRetry}>
              <RotateCcw aria-hidden="true" />{t('inc.monthlyRetry')}
            </Button>
          ) : null} />
      </div>
    )
  }
  if (status !== 'ok') {
    return (
      <div data-slot="ih-monthly-loading" role="status" className="flex h-[220px] items-center justify-center gap-2 text-sm text-muted-foreground">
        <Spinner size={16} decorative />{t('inc.monthlyLoading')}
      </div>
    )
  }
  const short = (m) => monthLabel(m, locale)
  return (
    <>
      <ChartContainer config={config} className="aspect-auto h-[220px] w-full" data-slot="ih-monthly-chart">
        <BarChart data={data} margin={{ top: 8, right: 4, bottom: 0, left: -8 }} barCategoryGap="18%" accessibilityLayer>
          <CartesianGrid strokeDasharray="3 3" vertical={false} />
          <XAxis dataKey="month" tickFormatter={short} tick={{ fontSize: 10 }} tickLine={false} axisLine={false} minTickGap={8} interval="preserveStartEnd" />
          <YAxis allowDecimals={false} tick={{ fontSize: 10 }} width={32} tickLine={false} axisLine={false} />
          <ChartTooltip content={<TrendTooltip t={t} labelOf={(p) => monthLabel(p.month, locale, { long: true })} />} cursor={{ fill: 'var(--primary)', fillOpacity: 0.08 }} />
          <ChartLegend itemSorter={(item) => LEGEND_ORDER.indexOf(item?.dataKey)} content={<ChartLegendContent className="flex-wrap gap-x-3 gap-y-1 pt-2" />} />
          {SEV_BARS.map((b, i) => (
            <Bar key={b.key} dataKey={b.key} stackId="s" name={t('inc.sev' + b.sev)} fill={`var(--color-${b.key})`}
              isAnimationActive={false} cursor="pointer" radius={i === SEV_BARS.length - 1 ? [3, 3, 0, 0] : 0}
              onClick={(bar) => onMonthClick?.(bar?.month ?? bar?.payload?.month)}>
              {data.map((d) => <Cell key={d.month} fillOpacity={selectedMonth && selectedMonth !== d.month ? 0.28 : 1} />)}
            </Bar>
          ))}
        </BarChart>
      </ChartContainer>
      <MonthlySrTable rows={data} t={t} locale={locale} title={title} />
      {monthly?.capped && <p data-slot="ih-monthly-capped" className="m-0 text-[11px] text-muted-foreground">{t('inc.monthlyCapped')}</p>}
    </>
  )
}

/**
 * Trend kartı — Günlük (son N gün: 7/30/60/90) ya da Aylık (son 12 İstanbul ayı) kip. Pencere tablonun tarih süzgecinden
 * BAĞIMSIZ (bugünle biten); bir çubuğa tıklamak listeyi o güne / aya süzer (seçili dışındakiler soluklaşır), tekrar
 * tıklamak temizler. Aylık kipte ay seçici (son 24 ay) aynı süzgeci kurar.
 *
 * <p>`onMode` verilmezse kart eski (yalnız günlük) davranıştadır — geriye uyumlu.
 * 390 px'te okunur: seyrek eksen etiketi, dar sol boşluk, sarılan başlık satırı; grafik yüksekliği sabit.
 */
export default function HistoryTrendChart({
  data, days, onDays, selectedDay, onDayClick,
  mode = 'daily', onMode, monthly, selectedMonth, onMonthClick, onMonthPick, monthOptions = [],
}) {
  const t = useT()
  const locale = useDateLocale()
  const config = useMemo(() => Object.fromEntries(SEV_BARS.map((b) => [b.key, { label: t('inc.sev' + b.sev), color: SEV_COLOR[b.sev] }])), [t])
  const monthlyMode = !!onMode && mode === 'monthly'
  const total = data.reduce((s, d) => s + d.count, 0)
  const critical = data.reduce((s, d) => s + d.critical, 0)
  const busiest = data.reduce((m, d) => (d.count > (m?.count ?? 0) ? d : m), null)

  const mData = Array.isArray(monthly?.data) ? monthly.data : []
  const mOk = monthly?.status === 'ok'
  const mTotal = mData.reduce((s, d) => s + d.count, 0)
  const mCritical = mData.reduce((s, d) => s + d.critical, 0)
  const mBusiest = mData.reduce((m, d) => (d.count > (m?.count ?? 0) ? d : m), null)

  const title = onMode ? (monthlyMode ? t('inc.trendMonthlyTitle') : t('inc.trendDailyTitle')) : t('inc.trend')
  // Seçili ay seçicide yoksa (24 aydan eski derin bağlantı) seçenek olarak eklenir — seçici "tüm aylar" demez
  const options = selectedMonth && !monthOptions.includes(selectedMonth) ? [selectedMonth, ...monthOptions] : monthOptions

  return (
    <Card data-slot="incident-trend" data-mode={monthlyMode ? 'monthly' : 'daily'} className="min-w-0 gap-3 px-3 py-3 sm:px-4">
      <div className="flex flex-wrap items-start justify-between gap-2">
        <div className="min-w-0">
          <h3 className="m-0 text-sm font-semibold">{title}</h3>
          {monthlyMode ? (
            <p className="m-0 text-xs text-muted-foreground tabular-nums" aria-live="polite" data-slot="ih-monthly-summary">
              {mOk ? (
                <>
                  {t('inc.monthlySummary', mData.length, mTotal, mCritical)}
                  {mBusiest && mBusiest.count > 0 && <> · {t('inc.monthlyBusiest', monthLabel(mBusiest.month, locale, { long: true }), mBusiest.count)}</>}
                </>
              ) : '—'}
            </p>
          ) : (
            <p className="m-0 text-xs text-muted-foreground tabular-nums" aria-live="polite">
              {t('inc.trendSummary', days, total, critical)}
              {busiest && busiest.count > 0 && <> · {t('inc.trendBusiest', formatDay(busiest.day), busiest.count)}</>}
            </p>
          )}
        </div>
        <div className="flex min-w-0 flex-wrap items-center gap-2">
          {onMode && (
            <div data-slot="ih-trend-mode" className="min-w-0">
              <SegmentedControl value={monthlyMode ? 'monthly' : 'daily'} onChange={(v) => onMode(v)} ariaLabel={t('inc.trendMode')}
                className={SEG_TOUCH}
                options={[{ value: 'daily', label: t('inc.trendModeDaily') }, { value: 'monthly', label: t('inc.trendModeMonthly') }]} />
            </div>
          )}
          {monthlyMode ? (
            <label className="flex min-w-0 items-center gap-1.5 text-xs text-muted-foreground">
              <span className="shrink-0">{t('inc.monthPick')}</span>
              <NativeSelect size="sm" value={selectedMonth || ''} onChange={(e) => onMonthPick?.(e.target.value)}
                data-slot="ih-month-pick" aria-label={t('inc.monthPick')} className="pointer-coarse:h-10 max-sm:h-10">
                <NativeSelectOption value="">{t('inc.monthPickAll')}</NativeSelectOption>
                {options.map((m) => (
                  <NativeSelectOption key={m} value={m}>{monthLabel(m, locale, { long: true })}</NativeSelectOption>
                ))}
              </NativeSelect>
            </label>
          ) : (
            <SegmentedControl value={String(days)} onChange={(v) => onDays(Number(v))} ariaLabel={t('inc.trendRange')}
              className={SEG_TOUCH}
              options={TREND_RANGES.map((dd) => ({ value: String(dd), label: `${dd}${t('inc.trendDayUnit')}`, title: t('inc.trendLastN', dd) }))} />
          )}
        </div>
      </div>

      {monthlyMode && selectedMonth && (
        <div data-slot="ih-month-selected" className="flex flex-wrap items-center gap-2 text-xs">
          <span className="rounded-md border border-primary/40 bg-primary/[0.06] px-2 py-1 font-medium [overflow-wrap:anywhere]">
            {t('inc.monthSelected', monthLabel(selectedMonth, locale, { long: true }))}
          </span>
          <Button type="button" variant="ghost" size="sm" className="pointer-coarse:h-10" onClick={() => onMonthPick?.('')}>
            <X aria-hidden="true" />{t('inc.monthClear')}
          </Button>
        </div>
      )}

      {monthlyMode ? (
        <MonthlyBody monthly={monthly} config={config} selectedMonth={selectedMonth} onMonthClick={onMonthClick}
          t={t} locale={locale} title={title} />
      ) : (
        <ChartContainer config={config} className="aspect-auto h-[220px] w-full">
          <BarChart data={data} margin={{ top: 8, right: 4, bottom: 0, left: -8 }} barCategoryGap={days > 60 ? '8%' : '16%'} accessibilityLayer>
            <CartesianGrid strokeDasharray="3 3" vertical={false} />
            <XAxis dataKey="day" tickFormatter={(d) => d.slice(8, 10) + '.' + d.slice(5, 7)}
              tick={{ fontSize: 10 }} tickLine={false} axisLine={false} minTickGap={18} />
            <YAxis allowDecimals={false} tick={{ fontSize: 10 }} width={32} tickLine={false} axisLine={false} />
            <ChartTooltip content={<TrendTooltip t={t} labelOf={(p) => formatDay(p.day)} />} cursor={{ fill: 'var(--primary)', fillOpacity: 0.08 }} />
            {/* Gösterge önem sırasıyla (kritik → düşük); recharts varsayılanı ada göre sıralardı */}
            <ChartLegend itemSorter={(item) => LEGEND_ORDER.indexOf(item?.dataKey)} content={<ChartLegendContent className="flex-wrap gap-x-3 gap-y-1 pt-2" />} />
            {SEV_BARS.map((b, i) => (
              <Bar key={b.key} dataKey={b.key} stackId="s" name={t('inc.sev' + b.sev)} fill={`var(--color-${b.key})`}
                isAnimationActive={false} cursor="pointer" radius={i === SEV_BARS.length - 1 ? [3, 3, 0, 0] : 0}
                onClick={(bar) => onDayClick(bar?.day ?? bar?.payload?.day)}>
                {data.map((d) => <Cell key={d.day} fillOpacity={selectedDay && selectedDay !== d.day ? 0.28 : 1} />)}
              </Bar>
            ))}
          </BarChart>
        </ChartContainer>
      )}
      <p className="m-0 text-[11px] text-muted-foreground">{monthlyMode ? t('inc.monthlyClickHint') : t('inc.trendClickHint')}</p>
    </Card>
  )
}
