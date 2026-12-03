// Durum Sayfası — 90 günlük erişilebilirlik şeridi + hizmet ayrıntısı (R1, 2026-12-03, öneri §2).
// Şerit TEK bir denetimdir (role="slider"): 90 kutucuk telefonda ~4 px — tek tek dokunulamaz; dokunulan / sürüklenen
// noktadaki gün seçilir ve altındaki satır o günü yazar (yüzde, planlı bakım, kesinti alarmı). Klavye: oklar, Page, Home,
// End. Renk tek başına bilgi taşımaz: seçili günün metni ve lejant aynı bilgiyi verir. Ton sunucuda KESİN orandan gelir
// ("veri yok" gri — asla yeşil). Ayrıntı penceresi (shadcn Dialog): 7 / 30 / 90 günlük oran, bakım saati, takımın olayları
// (sunucu okuma kuralıyla süzülmüş liste), izleme listesi yalnız hizmetin takımına (`monitors_visible`).
import { useMemo, useRef, useState } from 'react'
import { CalendarRange, Siren, Activity } from 'lucide-react'
import { useT, useDateLocale } from '../../i18n/index.jsx'
import AvailabilityHint from '../ui/AvailabilityHint.jsx'
import {
  historyDays, dayLabel, historyKeyStep, HISTORY_TONE_CLASS, pctText, sortMonitors, MONITOR_STATE, MONITOR_LABEL_KEY,
  severityMeta,
} from './statusPageModel.js'
import { TYPE_META } from '../monitoring/overviewMeta.js'
import { Button } from '@/components/shadcn/button'
import { Badge } from '@/components/shadcn/badge'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/shadcn/dialog'
import { cn } from '@/lib/utils'

/** Seçili günün tek satırlık metni (ekran + slider `aria-valuetext`). */
export function dayText(t, d, { locale, todayDate, alarmsKnown }) {
  if (!d) return ''
  const parts = []
  const label = dayLabel(d.date, locale) + (d.date === todayDate ? ` (${t('sp.hist.today')})` : '')
  parts.push(d.pct == null ? t('sp.hist.dayNoData', label) : t('sp.hist.dayPct', label, pctText(d.pct) ?? '—'))
  if (d.maintHours > 0) parts.push(t('sp.hist.dayMaint', d.maintHours))
  if (!alarmsKnown || d.alarms == null) parts.push(t('sp.hist.dayAlarmsUnknown'))
  else if (d.alarms === 0) parts.push(t('sp.hist.dayAlarmsNone'))
  else parts.push(d.alarms === 1 ? t('sp.hist.dayAlarms.one') : t('sp.hist.dayAlarms', d.alarms))
  return parts.join(' · ')
}

/** Bugünün Türkiye tarihi (YYYY-MM-DD) — şerit Türkiye günleriyle gelir. */
function istanbulToday(nowMs) {
  try {
    return new Intl.DateTimeFormat('en-CA', { timeZone: 'Europe/Istanbul', year: 'numeric', month: '2-digit', day: '2-digit' })
      .format(new Date(nowMs))
  } catch {
    return new Date(nowMs + 3 * 3600_000).toISOString().slice(0, 10)
  }
}

export function ServiceHistoryStrip({ s, label, uptime, nowMs, onDetails }) {
  const t = useT()
  const locale = useDateLocale()
  const days = useMemo(() => historyDays(s?.history), [s?.history])
  const [sel, setSel] = useState(null)
  const dragging = useRef(false)
  const stripRef = useRef(null)
  if (days.length === 0) return null
  const alarmsKnown = s.history?.alarms != null
  const todayDate = istanbulToday(nowMs ?? Date.now())
  const shown = sel == null ? null : days[Math.min(sel, days.length - 1)]
  const h = s.history
  const summary = t('sp.hist.summary', pctText(h.uptime_90d) ?? '—', pctText(h.uptime_30d) ?? '—')
  const readout = shown ? dayText(t, shown, { locale, todayDate, alarmsKnown }) : summary

  const pick = (clientX) => {
    const el = stripRef.current
    if (!el) return
    const r = el.getBoundingClientRect()
    if (!(r.width > 0)) return
    const i = Math.floor(((clientX - r.left) / r.width) * days.length)
    setSel(Math.max(0, Math.min(days.length - 1, i)))
  }

  return (
    <div data-slot="sp-hist" className="mt-2 flex min-w-0 flex-col gap-1">
      <div
        ref={stripRef}
        role="slider"
        tabIndex={0}
        aria-label={t('sp.hist.aria', label, days.length)}
        aria-valuemin={0}
        aria-valuemax={days.length - 1}
        aria-valuenow={sel ?? days.length - 1}
        aria-valuetext={shown ? readout : dayText(t, days[days.length - 1], { locale, todayDate, alarmsKnown })}
        data-slot="sp-hist-strip"
        data-days={days.length}
        onPointerDown={(e) => { dragging.current = true; e.currentTarget.setPointerCapture?.(e.pointerId); pick(e.clientX) }}
        onPointerMove={(e) => { if (dragging.current) pick(e.clientX) }}
        onPointerUp={() => { dragging.current = false }}
        onPointerCancel={() => { dragging.current = false }}
        onKeyDown={(e) => {
          const next = historyKeyStep(e.key, sel, days.length)
          if (next == null) return
          e.preventDefault()
          setSel(next)
        }}
        className="flex h-8 w-full min-w-0 cursor-pointer touch-pan-y items-stretch gap-px rounded-md outline-none select-none focus-visible:ring-[3px] focus-visible:ring-ring/50 pointer-coarse:h-10">
        {days.map((d) => (
          <span key={d.i} data-slot="sp-hist-day" data-tone={d.tone} data-maint={d.maintHours > 0 ? 'true' : undefined}
            data-selected={sel === d.i ? 'true' : undefined}
            className={cn('relative min-w-0 flex-1 rounded-[2px]', HISTORY_TONE_CLASS[d.tone] ?? HISTORY_TONE_CLASS.none,
              sel === d.i && 'outline-2 outline-offset-1 outline-foreground')}>
            {d.maintHours > 0 && <span aria-hidden="true" className="absolute inset-x-0 top-0 h-1.5 rounded-t-[2px] bg-sky-600 dark:bg-sky-400" />}
          </span>
        ))}
      </div>
      <div className="flex min-w-0 flex-wrap items-center justify-between gap-x-3 gap-y-1">
        <span className="flex min-w-0 items-center gap-1">
          {/* Metin slider'ın aria-valuetext'inde de var — ekran okuyucuda iki kez okunmasın */}
          <span data-slot="sp-hist-readout" aria-hidden="true" className="min-w-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{readout}</span>
          <AvailabilityHint surface="status90" days={days.length} target={uptime?.sla_target}
            maintenanceExcluded={uptime?.maintenance_excluded} />
        </span>
        <Button type="button" variant="ghost" size="sm" onClick={onDetails} data-slot="sp-hist-details"
          aria-label={t('sp.hist.detailsAria', label)} className="h-7 px-2 text-xs pointer-coarse:h-10">
          <CalendarRange aria-hidden="true" />{t('sp.hist.details')}
        </Button>
      </div>
    </div>
  )
}

/** Takımın olayları (sunucu okuma kuralıyla süzülmüş açık + son 7 gün çözülen) — hizmet adıyla eşleşenler önce, en çok 5. */
export function serviceIncidents(s, incidents) {
  const list = [
    ...(Array.isArray(incidents?.active) ? incidents.active.map((i) => ({ ...i, open: true })) : []),
    ...(Array.isArray(incidents?.resolved) ? incidents.resolved.map((i) => ({ ...i, open: false })) : []),
  ].filter((i) => i && s && i.team_id != null && String(i.team_id) === String(s.team_id))
  const name = typeof s?.name === 'string' ? s.name.toLocaleLowerCase('tr') : null
  const matches = (i) => name != null && Array.isArray(i.services) && i.services.some((x) => String(x).toLocaleLowerCase('tr') === name)
  return [...list.filter(matches), ...list.filter((i) => !matches(i))].slice(0, 5)
}

export function ServiceDetailDialog({ open, onOpenChange, s, label, uptime, incidents }) {
  const t = useT()
  const locale = useDateLocale()
  const h = s?.history
  const incs = useMemo(() => (s ? serviceIncidents(s, incidents) : []), [s, incidents])
  const monitors = s?.monitors_visible && Array.isArray(s?.monitors) ? sortMonitors(s.monitors) : null
  const days = Array.isArray(h?.days) ? h.days.length : 90
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent data-slot="sp-detail" className="max-h-[92dvh] overflow-y-auto sm:max-w-lg">
        <DialogHeader>
          <DialogTitle className="[overflow-wrap:anywhere]">{label}</DialogTitle>
          <DialogDescription>{t('sp.detail.desc', days)}</DialogDescription>
        </DialogHeader>
        <dl data-slot="sp-detail-stats" className="m-0 grid grid-cols-2 gap-2 sm:grid-cols-4">
          {[
            ['7', t('sp.detail.uptime7'), pctText(s?.uptime_7d)],
            ['30', t('sp.detail.uptime30'), pctText(h?.uptime_30d)],
            ['90', t('sp.detail.uptime90'), pctText(h?.uptime_90d)],
            ['m', t('sp.detail.maint90'), h ? t('sp.detail.maintHours', Number(h.maint_hours_90d || 0)) : null],
          ].map(([k, lbl, val]) => (
            <div key={k} data-slot="sp-detail-stat" data-key={k} className="flex min-w-0 flex-col gap-0.5 rounded-lg border bg-muted/30 px-2.5 py-2">
              <dt className="text-[11px] text-muted-foreground [overflow-wrap:anywhere]">{lbl}</dt>
              <dd className="m-0 text-sm font-semibold tabular-nums">{val ?? '—'}</dd>
            </div>
          ))}
        </dl>
        <p className="m-0 flex flex-wrap items-center gap-1 text-xs text-muted-foreground">
          <AvailabilityHint surface="status90" days={days} target={uptime?.sla_target} maintenanceExcluded={uptime?.maintenance_excluded} />
          <span>{t('avail.how.title')}</span>
        </p>
        <section aria-label={t('sp.detail.incidents')} className="flex min-w-0 flex-col gap-1.5">
          <h4 className="m-0 flex items-center gap-1.5 text-sm font-semibold"><Siren aria-hidden="true" className="size-4 text-muted-foreground" />{t('sp.detail.incidents')}</h4>
          {incs.length === 0 ? (
            <p data-slot="sp-detail-noinc" className="m-0 text-xs text-muted-foreground">{t('sp.detail.noIncidents')}</p>
          ) : (
            <ul data-slot="sp-detail-incidents" className="m-0 flex list-none flex-col gap-1 p-0">
              {incs.map((i) => {
                const sev = severityMeta(i.severity)
                return (
                  <li key={`${i.open ? 'a' : 'r'}-${i.id}`} className="flex min-w-0 flex-wrap items-center gap-2 rounded-md border px-2 py-1.5 text-sm">
                    <Badge variant="outline" className="h-5 rounded-full px-1.5 text-[11px]">{sev.labelKey ? t(sev.labelKey) : String(i.severity || '—')}</Badge>
                    <span className="min-w-0 flex-1 [overflow-wrap:anywhere]">{i.title}</span>
                    <span className="text-xs text-muted-foreground tabular-nums">{dayLabel(String(i.started_at || '').slice(0, 10), locale)}</span>
                  </li>
                )
              })}
            </ul>
          )}
        </section>
        <section aria-label={t('sp.detail.monitors')} className="flex min-w-0 flex-col gap-1.5">
          <h4 className="m-0 flex items-center gap-1.5 text-sm font-semibold"><Activity aria-hidden="true" className="size-4 text-muted-foreground" />{t('sp.detail.monitors')}</h4>
          {monitors == null ? (
            <p data-slot="sp-detail-monitors-hidden" className="m-0 text-xs text-muted-foreground">{t('sp.detail.monitorsHidden')}</p>
          ) : (
            <ul data-slot="sp-detail-monitors" className="m-0 flex list-none flex-col gap-1 p-0">
              {monitors.map((m, i) => {
                const TypeIcon = TYPE_META[m.type]?.Icon ?? Activity
                return (
                  <li key={`${m.type}-${m.name}-${i}`} data-status={m.status} className="flex min-w-0 flex-wrap items-center justify-between gap-2 text-sm">
                    <span className="flex min-w-0 items-center gap-2">
                      <TypeIcon aria-hidden="true" className="size-3.5 shrink-0 text-muted-foreground" />
                      <span className="min-w-0 [overflow-wrap:anywhere]">{m.name}</span>
                    </span>
                    <span className="text-xs text-muted-foreground" data-state={MONITOR_STATE[m.status] ?? 'no_data'}>
                      {t(MONITOR_LABEL_KEY[m.status] ?? 'sp.mon.unknown')}
                    </span>
                  </li>
                )
              })}
            </ul>
          )}
        </section>
        <DialogFooter>
          <Button type="button" variant="outline" onClick={() => onOpenChange(false)} className="pointer-coarse:min-h-10">{t('sp.detail.close')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
