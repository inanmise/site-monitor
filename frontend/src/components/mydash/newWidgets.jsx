import { CalendarClock, CalendarRange, FileText, HeartPulse, History, Megaphone } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { api, formatDate } from '../../api/client'
import ToneBadge from '../admin/ToneBadge.jsx'
import { stateLabelKey, stateOf as hbStateOf } from '../heartbeat/heartbeatModel.js'
import { eventLabel } from '../admin/monitorchanges/changeModel.js'
import { alertTypeLabel } from '../../utils/alertTypeMeta.js'
import { relTimeOrRaw } from '../../utils/relativeTime.js'
import WidgetCard from './WidgetCard.jsx'
import { useWidgetData } from './useWidgetData.js'
import { Empty, LINK_RESET, List, More, linkTo, listLimit } from './widgetParts.jsx'
import {
  RECENT_CHANGES_MAX, SLOW_POLL_MS, WEEKLY_TEAMS_MAX, durationParts, heartbeatLateSummary, heartbeatTone,
  maintenanceUpcomingSummary, noisySummary, noisyTarget, planDayText, previousIsoWeek, recentChangesSummary,
  renewalPlansSummary, renewalTarget, sortWeeklyTeams, startsSoon, weeklyStatusKey, weeklyStatusTone, weeklySummary,
  weeklyTone,
} from './newWidgetsModel.js'

/**
 * Kişisel Panom — yeni veri kutuları (P-B, 2026-12-24). Her kutu MEVCUT bir uçtan okur; model `newWidgetsModel.js`.
 * Ortak kural: 403 → "yetki yok", 404 / 405 → "bu sürümde yok" (eski pod), okunamayan / bilinmeyen → gri — asla yeşil.
 * Satırlar `linkTo` ile ilgili ekranı açar; düzenleme kipinde ve TV'de düz metin. Adlar sarar (kesilmez).
 */

// ── Getiriciler (modül düzeyinde sabit: useWidgetData / sharedFetch getirici kimliğine bakar) ─────────────────────────────

/** Nabız izlemeleri: liste + üst düzey `ingest_silent` (alım sessiz) tek veri nesnesine sarılır. */
export const fetchHeartbeatLate = async () => {
  const res = await api.monitoring.getHeartbeatMonitors()
  if (!res || res.success === false) return res
  return { success: true, data: { rows: Array.isArray(res.data) ? res.data : null, silent: res.ingest_silent === true } }
}

/**
 * Haftalık rapor: "bu hafta" şeridi + en çok {@link WEEKLY_TEAMS_MAX} takımın rapor listesi (bu hafta ve geçen haftanın
 * yılları — ISO hafta yıl sınırında iki yıl). Bir takımın listesi okunamazsa o takımın geçen haftası "okunamadı" olur;
 * şerit okunamazsa yanıt olduğu gibi döner (kutu hata durumunda).
 */
export const fetchWeeklyReport = async () => {
  const res = await api.weeklyReports.thisWeek()
  if (!res || res.success === false) return res
  const d = res.data || {}
  const teams = Array.isArray(d.teams) ? d.teams : null
  const year = Number(d.year); const week = Number(d.week)
  if (!teams || !Number.isInteger(year) || !Number.isInteger(week)) return { success: true, data: { ...d, teams, prev: null, history: {} } }
  const prev = previousIsoWeek(year, week)
  if (!prev) return { success: true, data: { ...d, teams, prev: null, history: {} } }
  const years = [...new Set([year, prev.year])]
  const history = {}
  await Promise.all(sortWeeklyTeams(teams).slice(0, WEEKLY_TEAMS_MAX).map(async (tm) => {
    const key = String(tm.team_id)
    try {
      const lists = await Promise.all(years.map((y) => api.weeklyReports.list({ teamId: tm.team_id, year: y })))
      history[key] = lists.every((r) => r && r.success !== false && Array.isArray(r.data))
        ? { ok: true, rows: lists.flatMap((r) => r.data) }
        : { ok: false, rows: [] }
    } catch {
      history[key] = { ok: false, rows: [] }
    }
  }))
  return { success: true, data: { ...d, teams, prev, history } }
}

export const fetchRenewalPlans = () => api.getForecast()
export const fetchRecentChanges = () => api.monitoring.getRecentChanges({ counts: false, size: RECENT_CHANGES_MAX })
export const fetchNoisyMonitors = () => api.admin.getAlertNoise(7)
export const fetchMaintenanceUpcoming = () => api.monitoring.maintenance.list()

// ── Ortak parçalar ───────────────────────────────────────────────────────────────────────────────────────

/** Yanıt durumu: 403 yetki yok, 404 / 405 eski sürüm. */
function accessOf(status) {
  return { hidden: status === 403, unsupported: status === 404 || status === 405 }
}

/** Satır kabuğu: tıklanabilirse tüm satır tek düğme (≥ 40 px), değilse düz satır. İç içerik yalnız satır içi (span). */
function RowShell({ onClick, slot, state, hint, children }) {
  return (
    <li className="min-w-0 py-1" data-slot={slot} data-state={state}>
      {onClick ? (
        <Button type="button" variant="ghost" onClick={onClick} title={hint} data-link="true"
          className={cn(LINK_RESET, '-mx-2 my-0.5 flex w-[calc(100%+1rem)] min-h-10 items-start gap-2 rounded-md px-2 py-1.5 hover:bg-muted/70')}>
          {children}
        </Button>
      ) : <div className="flex min-w-0 items-start gap-2 py-1">{children}</div>}
    </li>
  )
}

/** Satırın ad + ayrıntı bloğu (sarar). */
function RowText({ title, meta, metaSlot, titleSlot }) {
  return (
    <span className="block min-w-0 flex-1">
      <span className="block font-medium [overflow-wrap:anywhere]" data-slot={titleSlot}>{title}</span>
      {meta && <span className="block text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot={metaSlot}>{meta}</span>}
    </span>
  )
}

/** Sağdaki durum rozeti — sarar, kesilmez. */
function StateBadge({ tone, children, slot, state }) {
  return (
    <span className="flex max-w-[45%] shrink-0 justify-end">
      <ToneBadge tone={tone} data-slot={slot} data-state={state}
        className="h-auto overflow-visible rounded-md text-right whitespace-normal">{children}</ToneBadge>
    </span>
  )
}

const joinMeta = (...parts) => parts.filter((p) => p != null && String(p).trim() !== '').join(' · ')

/** Ortak gövde: yetki yok / eski sürüm / okunamadı / boş — yoksa null (kutu kendi listesini çizer). */
function StateBody({ hidden, unsupported, known, empty, emptyText, emptyIcon, emptyTone = 'muted', t, tv, unsupportedText }) {
  if (hidden) return <Empty tone="muted" text={t('mydash.noAccessBody')} tv={tv} />
  if (unsupported) return <Empty tone="muted" text={unsupportedText || t('mydash.nw.unsupported')} tv={tv} />
  if (!known) return <Empty tone="muted" text={t('mydash.nw.unknown')} tv={tv} />
  if (empty) return <Empty tone={emptyTone} icon={emptyIcon} text={emptyText} tv={tv} />
  return null
}

// ── Nabız gecikenler ───────────────────────────────────────────────────────────────────────────────────

const HB_TONE = { FAILED: 'danger', OVERRUN: 'warning', LATE: 'warning' }

export function HeartbeatLateWidget({ frame, refreshKey }) {
  const t = useT()
  const { data, loading, error, at, status, reload } = useWidgetData(fetchHeartbeatLate, { refreshKey })
  const { hidden, unsupported } = accessOf(status)
  const s = heartbeatLateSummary(hidden || unsupported ? null : data, Math.max(3, listLimit(frame.widget.size, frame.tv, 5)))
  const tone = hidden || unsupported ? 'muted' : heartbeatTone(s)
  const toneLabel = hidden ? t('mydash.noAccess')
    : unsupported ? t('mydash.nw.unsupportedShort')
    : !s.known ? null
    : s.failed > 0 ? t('mydash.hb.failCount', s.failed)
    : s.problems > 0 ? t('mydash.hb.lateCount', s.problems)
    : s.active === 0 ? t('mydash.hb.noneActive')
    : s.unknownStates > 0 || s.silent ? t('mydash.hb.notCertain')
    : t('mydash.hb.allOnTime')
  const open = linkTo(frame, 'heartbeat')
  const emptyText = s.active === 0 ? t('mydash.hb.emptyNone')
    : s.unknownStates > 0 || s.silent ? t('mydash.hb.emptyUncertain') : t('mydash.hb.empty')
  return (
    <WidgetCard frame={frame} Icon={HeartPulse} title={t('mydash.w.heartbeat_late')} tab="heartbeat"
      loading={loading} error={hidden || unsupported ? null : error} at={at} onRetry={reload} tone={tone} toneLabel={toneLabel}
      stat={hidden || unsupported || !s.known ? null : {
        value: s.problems, label: t('mydash.hb.statLabel'),
        sub: t('mydash.hb.statSub', s.failed, s.active), onClick: open, hint: t('mydash.linkHint'),
      }}>
      <StateBody hidden={hidden} unsupported={unsupported} known={s.known} empty={s.rows.length === 0} t={t} tv={frame.tv}
        emptyText={emptyText} emptyIcon={HeartPulse}
        emptyTone={s.active > 0 && s.unknownStates === 0 && !s.silent ? 'success' : 'muted'} />
      {!hidden && !unsupported && s.known && s.silent && (
        <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="mydash-hb-silent">{t('mydash.hb.silent')}</p>
      )}
      {!hidden && !unsupported && s.known && s.rows.length > 0 && (<>
        <List slot="mydash-hb-list">
          {s.rows.map((m) => {
            const st = hbStateOf(m)
            return (
              <RowShell key={m.id} slot="mydash-hb-row" state={st} hint={t('mydash.linkHint')}
                onClick={linkTo(frame, 'heartbeat', { monitor: String(m.id) })}>
                <RowText title={m.name} titleSlot="mydash-hb-name"
                  meta={joinMeta(m.team_name, m.deadline_at ? t('mydash.hb.deadline', formatDate(m.deadline_at)) : null)} />
                <StateBadge tone={HB_TONE[st] || 'muted'} slot="mydash-hb-state" state={st}>{t(stateLabelKey(m))}</StateBadge>
              </RowShell>
            )
          })}
        </List>
        <More n={s.more} t={t} />
      </>)}
    </WidgetCard>
  )
}

// ── Haftalık rapor ─────────────────────────────────────────────────────────────────────────────────────

function WeekLine({ label, status, who, sentAt, isPast, unknown, t, slot }) {
  const key = weeklyStatusKey(status, sentAt)
  return (
    <span className="mt-1 flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1 text-xs" data-slot={slot} data-state={unknown ? 'unknown' : status || 'unknown'}>
      <span className="text-muted-foreground">{label}</span>
      {unknown ? <span className="text-muted-foreground">{t('mydash.wk.lastUnknown')}</span> : (
        <ToneBadge tone={key ? weeklyStatusTone(status, isPast) : 'muted'}
          className="h-auto overflow-visible rounded-md whitespace-normal">{key ? t(key) : t('mydash.wk.statusUnknown')}</ToneBadge>
      )}
      {!unknown && who && <span className="min-w-0 text-muted-foreground [overflow-wrap:anywhere]">{who}</span>}
    </span>
  )
}

export function WeeklyReportWidget({ frame, refreshKey }) {
  const t = useT()
  const { data, loading, error, at, status, reload } = useWidgetData(fetchWeeklyReport, { refreshKey, pollMs: SLOW_POLL_MS })
  const { hidden, unsupported } = accessOf(status)
  const s = weeklySummary(hidden || unsupported ? null : data)
  const tone = hidden || unsupported ? 'muted' : weeklyTone(s)
  const toneLabel = hidden ? t('mydash.noAccess')
    : unsupported ? t('mydash.nw.unsupportedShort')
    : !s.known ? null
    : s.total === 0 ? t('mydash.wk.noTeamsShort')
    : s.attention > 0 ? t('mydash.wk.attentionCount', s.attention)
    : s.missing > 0 ? t('mydash.wk.missingCount', s.missing)
    : tone === 'success' ? t('mydash.wk.allApproved')
    : t('mydash.wk.inProgress')
  return (
    <WidgetCard frame={frame} Icon={FileText} title={t('mydash.w.weekly_report')} tab="weeklyreports"
      loading={loading} error={hidden || unsupported ? null : error} at={at} onRetry={reload} tone={tone} toneLabel={toneLabel}>
      <StateBody hidden={hidden} unsupported={unsupported} known={s.known} empty={s.total === 0} t={t} tv={frame.tv}
        emptyText={t('mydash.wk.noTeams')} emptyIcon={FileText} />
      {!hidden && !unsupported && s.known && s.total > 0 && (<>
        {s.dueAt && (
          <p className={cn('m-0 text-xs [overflow-wrap:anywhere]', s.isPast ? 'text-destructive' : 'text-muted-foreground')}
            data-slot="mydash-wk-due" data-past={s.isPast || undefined}>
            {t(s.isPast ? 'mydash.wk.duePassed' : 'mydash.wk.due', formatDate(s.dueAt))}
          </p>
        )}
        <List slot="mydash-wk-list">
          {s.rows.map((r) => {
            const params = r.now.reportId != null ? { w_id: String(r.now.reportId) } : { w_team: String(r.team_id) }
            return (
              <RowShell key={r.team_id} slot="mydash-wk-row" state={r.now.status} hint={t('mydash.linkHint')}
                onClick={linkTo(frame, 'weeklyreports', params)}>
                <span className="block min-w-0 flex-1">
                  <span className="block font-medium [overflow-wrap:anywhere]" data-slot="mydash-wk-team">{r.team_name || t('mydash.wk.teamUnnamed')}</span>
                  <WeekLine label={t('mydash.wk.thisWeek')} status={r.now.status} who={r.now.who} sentAt={r.now.sentAt}
                    isPast={s.isPast} t={t} slot="mydash-wk-now" />
                  <WeekLine label={t('mydash.wk.lastWeek')} status={r.last.status} who={r.last.who} sentAt={r.last.sentAt}
                    isPast unknown={r.last.unknown} t={t} slot="mydash-wk-last" />
                </span>
              </RowShell>
            )
          })}
        </List>
        <More n={s.more} t={t} />
      </>)}
    </WidgetCard>
  )
}

// ── Bu haftanın yenileme planları ──────────────────────────────────────────────────────────────────────

export function RenewalPlansWeekWidget({ frame, refreshKey }) {
  const t = useT()
  const { lang } = useLanguage()
  const { data, loading, error, at, status, reload } = useWidgetData(fetchRenewalPlans, { refreshKey, pollMs: SLOW_POLL_MS })
  const { hidden, unsupported } = accessOf(status)
  const s = renewalPlansSummary(hidden || unsupported ? null : data, Date.now(), Math.max(3, listLimit(frame.widget.size, frame.tv, 6)))
  const tone = hidden || unsupported || !s.known ? 'muted' : s.past > 0 ? 'warning' : s.total > 0 ? 'info' : 'muted'
  const toneLabel = hidden ? t('mydash.noAccess')
    : unsupported ? t('mydash.nw.unsupportedShort')
    : !s.known ? null
    : s.past > 0 ? t('mydash.rp.pastCount', s.past)
    : s.total > 0 ? t('mydash.rp.count', s.total)
    : t('mydash.rp.noneShort')
  return (
    <WidgetCard frame={frame} Icon={CalendarRange} title={t('mydash.w.renewal_plans_week')} tab="forecast"
      loading={loading} error={hidden || unsupported ? null : error} at={at} onRetry={reload} tone={tone} toneLabel={toneLabel}>
      <StateBody hidden={hidden} unsupported={unsupported} known={s.known} empty={s.total === 0} t={t} tv={frame.tv}
        emptyText={t('mydash.rp.empty')} emptyIcon={CalendarRange} />
      {!hidden && !unsupported && s.known && s.total > 0 && (<>
        <List slot="mydash-rp-list">
          {s.rows.map((r) => {
            const target = renewalTarget(r)
            const state = r.past ? 'past' : r.today ? 'today' : 'planned'
            return (
              <RowShell key={r.key} slot="mydash-rp-row" state={state} hint={t('mydash.linkHint')}
                onClick={target ? linkTo(frame, target.tab, target.params) : undefined}>
                <RowText title={r.name} titleSlot="mydash-rp-name"
                  meta={joinMeta(t(r.kind === 'cert' ? 'mydash.rp.kindCert' : 'mydash.rp.kindDomain'), r.sub, r.team,
                    r.by ? t('mydash.rp.by', r.by) : null)} />
                <StateBadge tone={r.past ? 'warning' : r.today ? 'info' : 'muted'} slot="mydash-rp-day" state={state}>
                  {r.past ? t('mydash.rp.dayPassed', planDayText(r.day, lang)) : r.today ? t('mydash.rp.today') : planDayText(r.day, lang)}
                </StateBadge>
              </RowShell>
            )
          })}
        </List>
        <More n={s.more} t={t} />
      </>)}
    </WidgetCard>
  )
}

// ── Son değişiklikler ──────────────────────────────────────────────────────────────────────────────────

export function RecentChangesWidget({ frame, refreshKey }) {
  const t = useT()
  const { data, loading, error, at, status, reload } = useWidgetData(fetchRecentChanges, { refreshKey })
  const { hidden, unsupported } = accessOf(status)
  const s = recentChangesSummary(hidden || unsupported ? null : data,
    frame.tv ? Math.max(3, listLimit(frame.widget.size, true, 6)) : RECENT_CHANGES_MAX)
  const toneLabel = hidden ? t('mydash.noAccess')
    : unsupported ? t('mydash.nw.unsupportedShort')
    : !s.known ? null
    : s.rows.length > 0 ? t('mydash.rc.count', s.rows.length) : t('mydash.rc.noneShort')
  return (
    <WidgetCard frame={frame} Icon={History} title={t('mydash.w.recent_changes')} tab="monitorchanges"
      loading={loading} error={hidden || unsupported ? null : error} at={at} onRetry={reload} tone="muted" toneLabel={toneLabel}>
      <StateBody hidden={hidden} unsupported={unsupported} known={s.known} empty={s.rows.length === 0} t={t} tv={frame.tv}
        emptyText={t('mydash.rc.empty')} emptyIcon={History} />
      {!hidden && !unsupported && s.known && s.rows.length > 0 && (
        <List slot="mydash-rc-list">
          {s.rows.map((r) => (
            <RowShell key={r.id} slot="mydash-rc-row" state={r.deleted ? 'deleted' : 'live'} hint={t('mydash.linkHint')}
              onClick={r.target ? linkTo(frame, r.target.tab, r.target.params) : undefined}>
              <RowText title={r.name} titleSlot="mydash-rc-name"
                meta={joinMeta(t('chg.kind.' + r.kind), r.event ? eventLabel(t, r.event) : null, r.actor, r.at ? relTimeOrRaw(r.at, t) : null)} />
              {r.deleted && <StateBadge tone="muted" slot="mydash-rc-deleted">{t('mydash.rc.deleted')}</StateBadge>}
            </RowShell>
          ))}
        </List>
      )}
    </WidgetCard>
  )
}

// ── En gürültülü izlemeler ─────────────────────────────────────────────────────────────────────────────

export function NoisyMonitorsWidget({ frame, refreshKey }) {
  const t = useT()
  const { data, loading, error, at, status, reload } = useWidgetData(fetchNoisyMonitors, { refreshKey, pollMs: SLOW_POLL_MS })
  const { hidden, unsupported } = accessOf(status)
  const s = noisySummary(hidden || unsupported ? null : data)
  const tone = hidden || unsupported || !s.known ? 'muted' : s.rows.length > 0 ? 'info' : 'muted'
  const toneLabel = hidden ? t('mydash.noAccess')
    : unsupported ? t('mydash.nw.unsupportedShort')
    : !s.known ? null
    : s.rows.length > 0 ? t('mydash.nz.count', s.rows.length) : t('mydash.nz.noneShort')
  return (
    <WidgetCard frame={frame} Icon={Megaphone} title={t('mydash.w.noisy_monitors')} tab="alerthistory"
      loading={loading} error={hidden || unsupported ? null : error} at={at} onRetry={reload} tone={tone} toneLabel={toneLabel}>
      <StateBody hidden={hidden} unsupported={unsupported} known={s.known} empty={s.rows.length === 0} t={t} tv={frame.tv}
        emptyText={t('mydash.nz.empty')} emptyIcon={Megaphone} />
      {!hidden && !unsupported && s.known && s.rows.length > 0 && (<>
        <p className="m-0 text-xs text-muted-foreground" data-slot="mydash-nz-window">{t('mydash.nz.window')}</p>
        <List slot="mydash-nz-list">
          {s.rows.map((r) => {
            const target = noisyTarget(r)
            return (
              <RowShell key={r.key} slot="mydash-nz-row" hint={t('mydash.linkHint')}
                onClick={target ? linkTo(frame, target.tab, target.params) : undefined}>
                <RowText title={r.domain} titleSlot="mydash-nz-name" meta={joinMeta(r.type ? alertTypeLabel(t, r.type) : null, r.team)} />
                <StateBadge tone="muted" slot="mydash-nz-count">
                  {r.count == null ? '—' : t('mydash.nz.alarms', r.count)}
                </StateBadge>
              </RowShell>
            )
          })}
        </List>
      </>)}
    </WidgetCard>
  )
}

// ── Yaklaşan bakım pencereleri ─────────────────────────────────────────────────────────────────────────

function durationText(minutes, t) {
  const p = durationParts(minutes)
  if (!p) return null
  const parts = []
  if (p.days) parts.push(t('mydash.mu.days', p.days))
  if (p.hours) parts.push(t('mydash.mu.hours', p.hours))
  if (p.mins || parts.length === 0) parts.push(t('mydash.mu.mins', p.mins))
  return parts.join(' ')
}

export function MaintenanceUpcomingWidget({ frame, refreshKey }) {
  const t = useT()
  const { data, loading, error, at, status, reload } = useWidgetData(fetchMaintenanceUpcoming, { refreshKey })
  const { hidden, unsupported } = accessOf(status)
  const now = Date.now()
  const s = maintenanceUpcomingSummary(hidden || unsupported ? null : data, now, Math.max(3, listLimit(frame.widget.size, frame.tv, 6)))
  const tone = hidden || unsupported || !s.known ? 'muted' : s.total > 0 ? 'info' : 'muted'
  const toneLabel = hidden ? t('mydash.noAccess')
    : unsupported ? t('mydash.nw.unsupportedShort')
    : !s.known ? null
    : s.total > 0 ? t('mydash.mu.count', s.total) : t('mydash.mu.noneShort')
  return (
    <WidgetCard frame={frame} Icon={CalendarClock} title={t('mydash.w.maintenance_upcoming')} tab="maintenance"
      loading={loading} error={hidden || unsupported ? null : error} at={at} onRetry={reload} tone={tone} toneLabel={toneLabel}>
      <StateBody hidden={hidden} unsupported={unsupported} known={s.known} empty={s.total === 0} t={t} tv={frame.tv}
        emptyText={t('mydash.mu.empty')} emptyIcon={CalendarClock} />
      {!hidden && !unsupported && s.known && s.total > 0 && (<>
        <List slot="mydash-mu-list">
          {s.rows.map((w) => {
            const soon = startsSoon(w.startMs, now)
            const scope = w.allMonitors ? t('mydash.mu.allMonitors') : w.targetCount != null ? t('mydash.mu.targets', w.targetCount) : null
            return (
              <RowShell key={w.id} slot="mydash-mu-row" state={soon ? 'soon' : 'later'} hint={t('mydash.linkHint')}
                onClick={linkTo(frame, 'maintenance', { window: String(w.id) })}>
                <RowText title={w.name} titleSlot="mydash-mu-name"
                  meta={joinMeta(formatDate(w.start), durationText(w.durationMinutes, t), scope)} />
                {soon && <StateBadge tone="warning" slot="mydash-mu-soon">{t('mydash.mu.soon')}</StateBadge>}
              </RowShell>
            )
          })}
        </List>
        <More n={s.more} t={t} />
      </>)}
    </WidgetCard>
  )
}

export const NEW_WIDGETS = {
  heartbeat_late:       { Icon: HeartPulse,    Component: HeartbeatLateWidget },
  weekly_report:        { Icon: FileText,      Component: WeeklyReportWidget },
  renewal_plans_week:   { Icon: CalendarRange, Component: RenewalPlansWeekWidget },
  recent_changes:       { Icon: History,       Component: RecentChangesWidget },
  noisy_monitors:       { Icon: Megaphone,     Component: NoisyMonitorsWidget },
  maintenance_upcoming: { Icon: CalendarClock, Component: MaintenanceUpcomingWidget },
}
