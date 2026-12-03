import { useT } from '../../i18n/index.jsx'
import { dateLocale, formatPercent } from '../../i18n/dateLocale.js'
import { cn } from '@/lib/utils'
import { signalStrip } from './heartbeatModel.js'

/** Hücre tonu — sinyalsiz saat GRİ (günlük bir iş için olağan; "kötü" değil), sorun kırmızı, zamanında yeşil. */
const CELL = {
  good: 'bg-success/80 dark:bg-success/70',
  bad: 'bg-destructive/80 dark:bg-destructive/70',
  none: 'bg-muted-foreground/20',
}

/** Saat kovası etiketi: İstanbul saatiyle "14:00". Bozuk değer boş. */
function hourLabel(t) {
  const d = new Date(String(t).length === 19 ? `${t}Z` : t)
  if (Number.isNaN(d.getTime())) return ''
  try {
    return d.toLocaleTimeString(dateLocale(), { timeZone: 'Europe/Istanbul', hour: '2-digit', minute: '2-digit' })
  } catch {
    return ''
  }
}

/**
 * Son 24 saatin SİNYAL şeridi + "zamanında" oranı (Nabız İzleme kartı, 2026-11-26).
 *
 * <p>Kaynak paylaşılan mini trend (`useSparklines('heartbeat')` → saat kovaları `{t, n, fail}`) ve 30 günlük oran
 * (`useSla('heartbeat')` → `{n, fail, up_pct}`). Erişilebilirlik / yanıt süresi metni KULLANILMAZ (MonitorSpark'ın dili):
 * nabız izlemesi bir kesinti ölçmez, işin ZAMANINDA sinyal gönderip göndermediğini sayar. Sinyal gelmeyen saat gri — günde
 * bir çalışan işte 23 gri hücre olağandır, kırmızı değildir. Oran bilinmiyorsa "—" (asla yeşil %100 uydurulmaz).
 *
 * <p>Ekran okuyucu: hücreler `aria-hidden`; aynı bilgi gizli listede ("14:00 — 1 sinyal, sorun yok").
 * Test kancaları: `hbm-strip`, hücre `hbm-strip-cell` (+ `data-tone`), oran `hbm-ontime` (+ `data-known`).
 */
export default function HeartbeatSignalStrip({ spark, sla, slaDays = 30, rowLabel }) {
  const t = useT()
  const cells = signalStrip(spark)
  const n = Number(sla?.n)
  const known = Number.isFinite(n) && n > 0 && Number.isFinite(Number(sla?.up_pct))
  const pct = known ? formatPercent(Number(sla.up_pct)) : '—'
  return (
    <div data-slot="hbm-strip" className="mt-1 flex min-w-0 flex-col gap-1.5">
      <div className="flex min-w-0 flex-wrap items-baseline justify-between gap-x-3 gap-y-0.5 text-[11px] text-muted-foreground">
        <span className="font-semibold tracking-[.04em] uppercase">{t('hbm.card.last24h')}</span>
        <span data-slot="hbm-ontime" data-known={known ? 'true' : 'false'} className="tabular-nums [overflow-wrap:anywhere]">
          {t('hbm.card.onTime', slaDays)}: <span className={cn('font-semibold', known ? 'text-foreground' : 'text-muted-foreground')}>{pct}</span>
          {known && <span className="sr-only"> ({t('hbm.card.onTimeCount', n - (Number(sla.fail) || 0), n)})</span>}
        </span>
      </div>
      {cells.length > 0 ? (
        <>
          <div aria-hidden="true" className="grid h-3 gap-[2px]" style={{ gridTemplateColumns: `repeat(${cells.length}, minmax(0, 1fr))` }}>
            {cells.map((c, i) => (
              <span key={`${c.t}-${i}`} data-slot="hbm-strip-cell" data-tone={c.tone} className={cn('h-full rounded-[2px]', CELL[c.tone])} />
            ))}
          </div>
          <ul className="sr-only" aria-label={rowLabel ? t('hbm.card.stripFor', rowLabel) : t('hbm.card.last24h')}>
            {cells.filter((c) => c.n > 0).map((c, i) => (
              <li key={`${c.t}-${i}`}>
                {t(c.tone === 'bad' ? 'hbm.card.stripBad' : 'hbm.card.stripGood', hourLabel(c.t), c.n, c.fail)}
              </li>
            ))}
            {cells.every((c) => c.n === 0) && <li>{t('hbm.card.stripNone')}</li>}
          </ul>
        </>
      ) : (
        <p className="m-0 text-xs text-muted-foreground">{t('hbm.card.stripUnknown')}</p>
      )}
    </div>
  )
}
