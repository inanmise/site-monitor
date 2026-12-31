import { useLanguage, useT } from '../../i18n/index.jsx'
import { Table, TableBody, TableCaption, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { cn } from '@/lib/utils'
import { fmtMonth, fmtNumber, fmtPct, hasSeriesData, heatCells, isNum, seriesMax, weekdayName, UNKNOWN } from './yearReviewModel.js'

/*
 * Yıl Özeti grafikleri — bağımlılıksız SVG / CSS ızgarası (sayfa tembel yüklenir, grafik kütüphanesi getirmez).
 * Kurallar: veri olmayan ay BOŞLUKTUR (0 çizilmez), komşusu olmayan tek değer nokta olarak görünür, her grafiğin
 * ekran okuyucu için gizli bir tablosu vardır, renkler durum rengi değildir (yeşil/kırmızı yalnız durum içindir).
 */

const BAR_COLOR = 'var(--chart-1)'

/** Ekran okuyucu tablosu — ay ve değer. */
function SrMonthTable({ caption, points, valueLabel, format, lang }) {
  const t = useT()
  return (
    <Table className="sr-only" data-slot="yr-sr-table">
      <TableCaption>{caption}</TableCaption>
      <TableHeader>
        <TableRow>
          <TableHead scope="col">{t('yr.chart.month')}</TableHead>
          <TableHead scope="col">{valueLabel}</TableHead>
        </TableRow>
      </TableHeader>
      <TableBody>
        {points.map((p) => (
          <TableRow key={p.month}>
            <TableCell>{fmtMonth(p.month, lang, 'long')}</TableCell>
            <TableCell>{p.value == null ? UNKNOWN : format(p.value)}</TableCell>
          </TableRow>
        ))}
      </TableBody>
    </Table>
  )
}

function MonthAxis({ points, lang }) {
  return (
    <div aria-hidden="true" className="mt-1 grid grid-cols-12 gap-px text-center text-[10px] leading-tight text-muted-foreground">
      {points.map((p) => <span key={p.month} className="min-w-0 [overflow-wrap:anywhere]">{fmtMonth(p.month, lang, 'short')}</span>)}
    </div>
  )
}

/**
 * Aylık sütun grafiği. `points` = `monthSeries(...)`. Boş ay çubuksuz kalır; hiç veri yoksa grafik çizilmez, not düşülür.
 */
export function MonthBars({ points, caption, valueLabel, format, className, slot = 'yr-month-bars' }) {
  const { lang } = useLanguage()
  const t = useT()
  const fmt = format || ((v) => fmtNumber(v, lang))
  if (!hasSeriesData(points)) {
    return <p data-slot={`${slot}-empty`} className="text-sm text-muted-foreground">{t('yr.chart.noData')}</p>
  }
  const max = seriesMax(points) || 1
  return (
    <figure data-slot={slot} className={cn('min-w-0', className)}>
      <svg aria-hidden="true" viewBox="0 0 120 40" preserveAspectRatio="none" className="block h-28 w-full">
        <line x1="0" y1="39.75" x2="120" y2="39.75" stroke="var(--border)" strokeWidth="0.5" vectorEffect="non-scaling-stroke" />
        {points.map((p) => {
          if (p.value == null) return null
          const h = Math.max(0.6, (p.value / max) * 38)
          return (
            <rect key={p.month} data-month={p.month} x={p.index * 10 + 1.5} y={40 - h} width="7" height={h} rx="0.8"
              fill={BAR_COLOR} />
          )
        })}
      </svg>
      <MonthAxis points={points} lang={lang} />
      <SrMonthTable caption={caption} points={points} valueLabel={valueLabel} format={fmt} lang={lang} />
    </figure>
  )
}

/**
 * Aylık çizgi grafiği — çizgi boş ayda kesilir; komşusu boş tek değer nokta olarak çizilir (HTML nokta: SVG
 * `preserveAspectRatio="none"` daireyi elipse çevirirdi).
 */
export function MonthLine({ points, caption, valueLabel, format, className, slot = 'yr-month-line' }) {
  const { lang } = useLanguage()
  const t = useT()
  const fmt = format || ((v) => fmtNumber(v, lang))
  if (!hasSeriesData(points)) {
    return <p data-slot={`${slot}-empty`} className="text-sm text-muted-foreground">{t('yr.chart.noData')}</p>
  }
  const max = seriesMax(points) || 1
  const xOf = (i) => i * 10 + 5
  const yOf = (v) => 38 - (v / max) * 36
  const segments = []
  let cur = []
  for (const p of points) {
    if (p.value == null) { if (cur.length) segments.push(cur); cur = []; continue }
    cur.push(p)
  }
  if (cur.length) segments.push(cur)
  return (
    <figure data-slot={slot} className={cn('min-w-0', className)}>
      <div className="relative h-28 w-full">
        <svg aria-hidden="true" viewBox="0 0 120 40" preserveAspectRatio="none" className="absolute inset-0 block size-full">
          <line x1="0" y1="39.75" x2="120" y2="39.75" stroke="var(--border)" strokeWidth="0.5" vectorEffect="non-scaling-stroke" />
          {segments.filter((s) => s.length > 1).map((s) => (
            <polyline key={s[0].month} fill="none" stroke={BAR_COLOR} strokeWidth="2" strokeLinejoin="round" strokeLinecap="round"
              vectorEffect="non-scaling-stroke" points={s.map((p) => `${xOf(p.index)},${yOf(p.value)}`).join(' ')} />
          ))}
        </svg>
        {points.filter((p) => p.lone).map((p) => (
          <span key={p.month} aria-hidden="true" data-slot="yr-lone-dot"
            className="absolute size-2 -translate-x-1/2 -translate-y-1/2 rounded-full"
            style={{ left: `${(xOf(p.index) / 120) * 100}%`, top: `${(yOf(p.value) / 40) * 100}%`, background: BAR_COLOR }} />
        ))}
      </div>
      <MonthAxis points={points} lang={lang} />
      <SrMonthTable caption={caption} points={points} valueLabel={valueLabel} format={fmt} lang={lang} />
    </figure>
  )
}

/**
 * Pay çubukları — `rows`: `{key, label, value, pct}` (pct null = bilinmiyor). Etiket ve sayı satır içinde sarar.
 */
export function ShareBars({ rows, caption, slot = 'yr-share-bars', valueText, max: maxProp }) {
  const { lang } = useLanguage()
  const t = useT()
  if (!rows?.length) return <p data-slot={`${slot}-empty`} className="text-sm text-muted-foreground">{t('yr.chart.noData')}</p>
  const max = maxProp > 0 ? maxProp : Math.max(...rows.map((r) => Number(r.value) || 0), 1)
  const fmt = valueText || ((r) => (r.pct == null ? fmtNumber(r.value, lang) : `${fmtNumber(r.value, lang)} · ${fmtPct(r.pct, lang, 1)}`))
  return (
    <figure data-slot={slot} className="min-w-0">
      <figcaption className="sr-only">{caption}</figcaption>
      <ul className="flex flex-col gap-2">
        {rows.map((r) => (
          // Değeri bilinmeyen satır (sayı değil) çubuk çizmez — 0 gibi görünmesin.
          <li key={r.key} data-slot={`${slot}-row`} data-key={r.key} data-unknown={isNum(r.value) ? undefined : 'true'} className="min-w-0">
            <div className="flex flex-wrap items-baseline justify-between gap-x-3 text-sm">
              <span className="min-w-0 [overflow-wrap:anywhere]">{r.label}</span>
              <span className="tabular-nums text-muted-foreground">{fmt(r)}</span>
            </div>
            {isNum(r.value) && (
              <svg aria-hidden="true" viewBox="0 0 100 4" preserveAspectRatio="none" className="mt-1 block h-1.5 w-full">
                <rect x="0" y="0" width="100" height="4" rx="2" fill="var(--muted)" />
                <rect x="0" y="0" width={Math.min(100, Math.max(0.8, (Number(r.value) / max) * 100))} height="4" rx="2" fill={BAR_COLOR} />
              </svg>
            )}
          </li>
        ))}
      </ul>
    </figure>
  )
}

const HEAT_MIX = [0, 22, 45, 70, 100]

/** Haftanın günü × saat ısı haritası (7 × 24). Biçimi bozuk matris → not. */
export function Heatmap({ matrix, caption }) {
  const { lang } = useLanguage()
  const t = useT()
  const heat = heatCells(matrix)
  if (!heat || heat.max <= 0) return <p data-slot="yr-heatmap-empty" className="text-sm text-muted-foreground">{t('yr.chart.noData')}</p>
  return (
    <figure data-slot="yr-heatmap" className="min-w-0">
      <div aria-hidden="true" className="grid grid-cols-[auto_minmax(0,1fr)] items-center gap-x-2 gap-y-1">
        {heat.rows.map((r) => (
          <div key={r.weekday} className="contents">
            <span className="text-[11px] text-muted-foreground">{weekdayName(r.weekday, lang, 'short')}</span>
            <div className="grid gap-px" style={{ gridTemplateColumns: 'repeat(24, minmax(0, 1fr))' }}>
              {r.cells.map((c) => (
                <span key={c.hour} data-level={c.level} className="block h-3.5 rounded-[2px] sm:h-4"
                  style={{ background: c.level === 0 ? 'var(--muted)' : `color-mix(in oklab, ${BAR_COLOR} ${HEAT_MIX[c.level]}%, var(--muted))` }} />
              ))}
            </div>
          </div>
        ))}
        <span />
        <div className="flex justify-between text-[10px] text-muted-foreground">
          <span>00</span><span>06</span><span>12</span><span>18</span><span>23</span>
        </div>
      </div>
      <Table className="sr-only" data-slot="yr-sr-table">
        <TableCaption>{caption}</TableCaption>
        <TableHeader>
          <TableRow>
            <TableHead scope="col">{t('yr.chart.weekday')}</TableHead>
            <TableHead scope="col">{t('yr.chart.sessions')}</TableHead>
          </TableRow>
        </TableHeader>
        <TableBody>
          {heat.rows.map((r) => (
            <TableRow key={r.weekday}>
              <TableCell>{weekdayName(r.weekday, lang)}</TableCell>
              <TableCell>{fmtNumber(r.cells.reduce((s, c) => s + c.value, 0), lang)}</TableCell>
            </TableRow>
          ))}
        </TableBody>
      </Table>
    </figure>
  )
}
