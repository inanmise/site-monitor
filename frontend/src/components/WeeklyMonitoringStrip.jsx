import { ShieldCheck, Globe, Activity, Radio, Network, Server, Search, ScanSearch, Gauge, FlaskConical, DatabaseSearch, HeartPulse } from 'lucide-react'
import { cn } from '@/lib/utils'

/** Tür → {ikon, etiket anahtarı, türe-özgü ekstra metrik etiketi + birimi}. */
export const TYPE_META = {
  cert:    { icon: ShieldCheck, labelKey: 'wr.monTypeCert',    extraLabel: 'wr.monExtraExpiring', extraUnit: 'count' },
  domain:  { icon: Globe,       labelKey: 'wr.monTypeDomain',  extraLabel: 'wr.monExtraExpiring', extraUnit: 'count' },
  http:    { icon: Activity,    labelKey: 'wr.monTypeHttp',    extraLabel: 'wr.monExtraResp',     extraUnit: 'ms' },
  ping:    { icon: Radio,       labelKey: 'wr.monTypePing',    extraLabel: 'wr.monExtraResp',     extraUnit: 'ms' },
  port:    { icon: Network,     labelKey: 'wr.monTypePort',    extraLabel: 'wr.monExtraClosed',   extraUnit: 'count' },
  dns:     { icon: Server,      labelKey: 'wr.monTypeDns',     extraLabel: 'wr.monExtraChanges',  extraUnit: 'count' },
  keyword: { icon: Search,      labelKey: 'wr.monTypeKeyword', extraLabel: null,                  extraUnit: null },
  page:    { icon: ScanSearch,  labelKey: 'wr.monTypePage',    extraLabel: null,                  extraUnit: null },
  pagespeed:{icon: Gauge,       labelKey: 'wr.monTypePageSpeed',extraLabel: 'wr.monExtraResp',   extraUnit: 'ms' },
  scripted:{ icon: FlaskConical,labelKey: 'wr.monTypeScripted',extraLabel: 'wr.monExtraResp',     extraUnit: 'ms' },
  dbquery: { icon: DatabaseSearch,labelKey: 'wr.monTypeDbQuery',extraLabel: 'wr.monExtraResp',     extraUnit: 'ms' },
  heartbeat: { icon: HeartPulse,  labelKey: 'wr.monTypeHeartbeat',extraLabel: 'wr.monExtraResp',   extraUnit: 'ms' },
}
export const ORDER = ['cert', 'domain', 'http', 'ping', 'port', 'dns', 'keyword', 'page', 'pagespeed', 'scripted', 'dbquery', 'heartbeat']

/** Backend snake_case (SNAKE_CASE) → normalize; camelCase fallback güvenlik için. */
function norm(x) {
  return {
    type: x.type,
    active: x.active_monitors ?? x.activeMonitors ?? 0,
    checks: x.total_checks ?? x.totalChecks ?? 0,
    rate: x.success_rate ?? x.successRate,
    opened: x.alarms_opened ?? x.alarmsOpened ?? 0,
    resolved: x.alarms_resolved ?? x.alarmsResolved ?? 0,
    open: x.alarms_open ?? x.alarmsOpen ?? 0,
    rateDelta: x.success_rate_delta ?? x.successRateDelta,
    extra: x.extra,
    top3: (x.top3 || []).map((tt) => ({ name: tt.name, rate: tt.success_rate ?? tt.successRate, alarms: tt.alarms ?? 0 })),
  }
}

/** Erişim oranı bandı — ≥99.5 yeşil, ≥97 amber, altı kırmızı; null → nötr. */
export function rateBand(r) { return r == null ? 'na' : r >= 99.5 ? 'good' : r >= 97 ? 'amber' : 'bad' }

const RATE_TONE = {
  good: 'text-success',
  amber: 'text-amber-700 dark:text-amber-400',
  bad: 'text-destructive',
  na: 'text-muted-foreground',
}

function Metric({ label, value, danger }) {
  return (
    <div data-slot="wr-mon-metric" className="flex min-w-0 items-baseline justify-between gap-2 text-xs">
      <span className="min-w-0 text-muted-foreground [overflow-wrap:anywhere]">{label}</span>
      <span data-danger={danger ? 'true' : undefined}
        className={cn('font-semibold whitespace-nowrap tabular-nums', danger && 'text-destructive')}>{value}</span>
    </div>
  )
}

/**
 * İzleme Göstergeleri (04 · İzleme) — izleme türü bazında haftalık kart ızgarası. Kart-başına "İzleme yok".
 *
 * 2026-11-26 (P13): shadcn / Tailwind (eski `.wr-mon*` App.css kuralları silindi); veri aynı. Erişim bandı yalnız renkle
 * değil kısa METİNLE de söylenir (İyi / Dikkat / Düşük); en kötü 3 izleme adı KESİLMEZ (sarar). Kap genişliğine göre
 * 1 / 2 / 3 / 4 sütun. Test kancaları: `wr-mon`, `wr-mon-card` (+ `data-type`, `data-band`), `wr-mon-band`,
 * `wr-mon-empty`, `wr-mon-top-name`.
 */
export default function WeeklyMonitoringStrip({ stats, loading, t }) {
  if (loading && !stats) {
    return <div data-slot="wr-mon" data-state="loading" role="status" className="mb-5 py-3 text-center text-sm text-muted-foreground">…</div>
  }
  if (!stats?.types) return null
  const byType = {}
  stats.types.forEach((x) => { byType[x.type] = norm(x) })

  return (
    <div data-slot="wr-mon" className="@container mb-5 min-w-0">
      <div className="mb-2 text-[.7rem] font-bold tracking-wider text-muted-foreground uppercase">{t('wr.monTitle')}</div>
      <div className="grid grid-cols-1 gap-px overflow-hidden rounded-xl border bg-border @sm:grid-cols-2 @2xl:grid-cols-3 @5xl:grid-cols-4">
        {/* TYPE_META'da karsiligi OLMAYAN tur ATLANIR. `ORDER` ile `TYPE_META` bir kez ayrik
            dustu: `pagespeed` ORDER'a eklenmis, TYPE_META'ya eklenmemisti — sunucu o satiri
            dondurdugu anda `meta.icon` patlayip HAFTALIK RAPOR SAYFASINI tamamen cokertiyordu.
            Rapor ekrani, tanimadigi bir tur yuzunden beyaz ekrana dusmemeli. */}
        {ORDER.filter((k) => byType[k] && TYPE_META[k]).map((k) => {
          const s = byType[k]
          const meta = TYPE_META[k]
          const Icon = meta.icon
          const empty = s.active === 0 && s.checks === 0
          const band = rateBand(s.rate)
          return (
            <div key={k} data-slot="wr-mon-card" data-type={k} data-band={band} className="flex min-w-0 flex-col gap-2 bg-card px-4 py-3.5">
              <div className="flex min-w-0 items-center gap-1.5">
                <Icon aria-hidden="true" className="size-3.5 shrink-0 text-muted-foreground" />
                <span className="min-w-0 text-[.68rem] font-bold tracking-wider text-muted-foreground uppercase [overflow-wrap:anywhere]">{t(meta.labelKey)}</span>
              </div>
              {empty ? (
                <div data-slot="wr-mon-empty" className="text-sm text-muted-foreground">{t('wr.monNoMonitors')}</div>
              ) : (
                <>
                  <div className="flex min-w-0 flex-wrap items-baseline gap-x-1.5 gap-y-0.5">
                    <span className={cn('text-3xl leading-none font-light tabular-nums', RATE_TONE[band])}>
                      {s.rate != null ? s.rate.toFixed(1) : '—'}
                    </span>
                    {s.rate != null && <span className={cn('text-sm', RATE_TONE[band])}>%</span>}
                    {s.rate != null && (
                      <span data-slot="wr-mon-band" className={cn('text-xs font-semibold', RATE_TONE[band])}>{t(`wr.monBand.${band}`)}</span>
                    )}
                    {s.rateDelta != null && s.rateDelta !== 0 && (
                      <span data-slot="wr-mon-delta" data-dir={s.rateDelta > 0 ? 'up' : 'down'}
                        className={cn('text-xs font-bold whitespace-nowrap', s.rateDelta > 0 ? 'text-success' : 'text-destructive')}>
                        {s.rateDelta > 0 ? '▲' : '▼'} {Math.abs(s.rateDelta).toFixed(1)}
                      </span>
                    )}
                  </div>
                  <div className="flex flex-col gap-1">
                    <Metric label={t('wr.monLblActive')} value={s.active} />
                    <Metric label={t('wr.monLblChecks')} value={s.checks} />
                    <Metric label={t('wr.monLblOpened')} value={s.opened} />
                    <Metric label={t('wr.monLblResolved')} value={s.resolved} />
                    <Metric label={t('wr.monLblOpen')} value={s.open} danger={s.open > 0} />
                    {meta.extraLabel && s.extra != null && (
                      <Metric label={t(meta.extraLabel)} value={meta.extraUnit === 'ms' ? `${Math.round(s.extra)} ms` : Math.round(s.extra)} />
                    )}
                  </div>
                  {s.top3.length > 0 && (
                    <div data-slot="wr-mon-top" className="flex flex-col gap-1 border-t pt-2">
                      <div className="text-[.65rem] font-bold tracking-wider text-muted-foreground uppercase">{t('wr.monTop3')}</div>
                      {s.top3.map((tt, i) => (
                        <div key={`${tt.name}#${i}`} className="flex min-w-0 items-baseline justify-between gap-2 text-xs">
                          {/* Ad KESİLMEZ — eskiden tek satıra kırpılıp yalnız title'da tam görünüyordu */}
                          <span data-slot="wr-mon-top-name" className="min-w-0 [overflow-wrap:anywhere]">{tt.name}</span>
                          <span className="font-semibold whitespace-nowrap tabular-nums">
                            {tt.rate != null ? `${tt.rate.toFixed(1)}%` : (tt.alarms > 0 ? t('wr.monAlarmsShort', tt.alarms) : '—')}
                          </span>
                        </div>
                      ))}
                    </div>
                  )}
                </>
              )}
            </div>
          )
        })}
      </div>
    </div>
  )
}
