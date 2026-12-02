import Sparkline from './ui/Sparkline.jsx'
import { ShieldCheck, CalendarClock, Bell, AlertTriangle, Activity } from 'lucide-react'
import { cn } from '@/lib/utils'

/** Sayı kartı için hafta-üstü delta (yön + yüzde + iyi/kötü polaritesi). goodWhenUp: artış iyi mi (uptime) kötü mü (alarm). */
function countDelta(cur, prev, goodWhenUp) {
  if (cur == null || prev == null) return null
  const diff = cur - prev
  if (diff === 0) return null
  const dir = diff > 0 ? 'up' : 'down'
  const pct = prev !== 0 ? Math.round((diff / prev) * 100) : null
  return { dir, text: pct != null ? `${Math.abs(pct)}%` : `${diff > 0 ? '+' : ''}${diff}`, good: (dir === 'up') === goodWhenUp }
}

/** Delta etiketi: yön oku + değer; iyi/kötü rengi ek olarak METİNLE de söylenir (renk tek başına bilgi taşımaz). */
function DeltaTag({ d, t }) {
  if (!d) return null
  return (
    <span data-slot="wr-kpi-delta" data-good={d.good ? 'true' : 'false'}
      className={cn('text-xs font-bold whitespace-nowrap', d.good ? 'text-success' : 'text-destructive')}>
      {d.dir === 'up' ? '▲' : '▼'} {d.text}
      <span className="sr-only"> — {t(d.good ? 'wr.kpiDeltaGood' : 'wr.kpiDeltaBad')}</span>
    </span>
  )
}

/**
 * Executive KPI şeridi — canlı cert/alarm/uptime (bu hafta + önceki haftaya delta + 8-hafta sparkline).
 * Veri {@code api.weeklyReports.kpis(id)}'den; delta yalnız windowed kartlarda (dolan/alarm/uptime).
 *
 * 2026-11-26 (P13): shadcn / Tailwind'e taşındı (eski `.wr-kpi*` App.css kuralları silindi); veri ve davranış aynı.
 * Kap genişliğine göre (container query) 1 / 2 / 3 / 5 sütun — dar özet kartında sayılar ezilmez. Test kancaları:
 * `wr-kpi-strip` (+ `data-state="loading"`), `wr-kpi` (+ `data-key`), `wr-kpi-delta` (+ `data-good`).
 */
/** Backend snake_case (spring.jackson SNAKE_CASE) → normalize; camelCase fallback güvenlik için. */
function norm(k) {
  if (!k) return {}
  return {
    totalCerts: k.total_certs ?? k.totalCerts,
    expiring: k.expiring_in_window ?? k.expiringInWindow,
    renewed: k.renewed_in_window ?? k.renewedInWindow,
    alarms: k.alarms_opened ?? k.alarmsOpened,
    criticalCerts: k.critical_certs ?? k.criticalCerts,
    criticalDomains: k.critical_domains ?? k.criticalDomains,
    uptime: k.uptime_pct ?? k.uptimePct,
  }
}

export default function WeeklyKpiStrip({ kpis, loading, t }) {
  if (loading && !kpis) {
    return (
      <div data-slot="wr-kpi-strip" data-state="loading" role="status"
        className="mb-5 rounded-xl border bg-card px-4 py-4 text-center text-sm text-muted-foreground">…</div>
    )
  }
  if (!kpis?.current) return null
  const c = norm(kpis.current)
  const p = norm(kpis.previous)
  const trend = (kpis.trend8w || []).map((w) => ({
    alarms: w.alarms_opened ?? w.alarmsOpened ?? 0,
    expiring: w.expiring ?? 0,
  }))
  const upDelta = (c.uptime != null && p.uptime != null && c.uptime !== p.uptime)
    ? { dir: c.uptime > p.uptime ? 'up' : 'down', text: `${Math.abs(c.uptime - p.uptime).toFixed(2)} ${t('wr.kpiPt')}`, good: c.uptime > p.uptime }
    : null

  const cards = [
    { key: 'total', icon: ShieldCheck, label: t('wr.kpiTotalCerts'), value: c.totalCerts ?? '—' },
    { key: 'expiring', icon: CalendarClock, label: t('wr.kpiExpiring'), value: c.expiring ?? '—',
      sub: t('wr.kpiRenewedSub', c.renewed ?? 0), delta: countDelta(c.expiring, p.expiring, false),
      spark: trend.map((w) => w.expiring), sparkColor: 'var(--severity-high, #e07b00)' },
    { key: 'alarms', icon: Bell, label: t('wr.kpiAlarms'), value: c.alarms ?? '—',
      delta: countDelta(c.alarms, p.alarms, false),
      spark: trend.map((w) => w.alarms), sparkColor: 'var(--danger, #dc3545)' },
    { key: 'critical', icon: AlertTriangle, label: t('wr.kpiCritical'), value: c.criticalCerts ?? '—',
      sub: t('wr.kpiCriticalDomainsSub', c.criticalDomains ?? 0) },
    { key: 'uptime', icon: Activity, label: t('wr.kpiUptime'),
      value: c.uptime != null ? `${c.uptime.toFixed(2)}%` : '—', delta: upDelta },
  ]

  return (
    <div className="@container mb-5">
      {/* 1 px ayraçlı ızgara: zemin = kenarlık rengi, kartlar kart rengi (gölge / degrade yok) */}
      <div data-slot="wr-kpi-strip"
        className="grid grid-cols-1 gap-px overflow-hidden rounded-xl border bg-border @xs:grid-cols-2 @xl:grid-cols-3 @4xl:grid-cols-5">
        {cards.map((card) => {
          const Icon = card.icon
          return (
            <div key={card.key} data-slot="wr-kpi" data-key={card.key} className="flex min-w-0 flex-col gap-1.5 bg-card px-4 py-3.5">
              <div className="flex min-w-0 items-start gap-1.5">
                <Icon aria-hidden="true" className="mt-px size-3.5 shrink-0 text-muted-foreground" />
                <span className="min-w-0 text-[.68rem] font-bold tracking-wider text-muted-foreground uppercase [overflow-wrap:anywhere]">{card.label}</span>
              </div>
              <div className="text-4xl leading-none font-light tabular-nums">{card.value}</div>
              <div className="flex min-h-5 min-w-0 flex-wrap items-center gap-2">
                <DeltaTag d={card.delta} t={t} />
                {card.sub && <span className="text-xs text-muted-foreground">{card.sub}</span>}
                {card.spark && card.spark.length > 1 && (
                  <span className="ml-auto inline-flex"><Sparkline data={card.spark} color={card.sparkColor} width={70} height={20} /></span>
                )}
              </div>
            </div>
          )
        })}
      </div>
    </div>
  )
}
