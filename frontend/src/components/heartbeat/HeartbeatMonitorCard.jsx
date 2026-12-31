import { AlertTriangle, CalendarClock, Hourglass, KeyRound, Loader, ShieldAlert, Timer, TimerReset } from 'lucide-react'
import { formatDateSec } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { relativeTime } from '../admin/audit/auditFormat.js'
import { monitorDeepLink } from '../../utils/monitorDeepLink.js'
import { tagsOf } from '../../utils/monitorFilters.js'
import CopyLinkButton from '../ui/CopyLinkButton.jsx'
import MaintenanceBadge from '../ui/MaintenanceBadge.jsx'
import MonitorCardMeta from '../MonitorCardMeta.jsx'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'
import {
  MonitorCard, MonitorCardHeader, MonitorCardTop, MonitorCardTitle, MonitorCardContent, MonitorCardFooter,
  MonitorCardRich, MonitorCardPending, MonitorAlarmIcon, CARD_LAYER, CARD_COPY,
} from '../monitoring/MonitorCard.jsx'
import { PingTags } from '../ping/PingCardParts.jsx'
import { durationText, istanbulTime, scheduleSummary, untilText } from '../dbquery/dbqueryPageModel.js'
import { durationText as secondsText } from '../dbquery/scheduleModel.js'
import HeartbeatSignalStrip from './HeartbeatSignalStrip.jsx'
import { rejectionsLastHour, signalLabelKey, stateOf } from './heartbeatModel.js'

/**
 * Nabız İzleme KARTI (12. tür, 2026-11-26) — paylaşılan MonitorCard ailesinden (stretched button, sol şerit YOK).
 *
 * <p>Kartın soruları: "iş en son ne zaman sinyal gönderdi, zamanında mıydı, sıradaki ne zaman bekleniyor, sorun varsa ne?".
 * Başlık izlemenin ADI ve SARAR (adlar kesilmez). Altında beklenen sinyal zamanı (aralık / cron özeti + tolerans).
 * Sorun notu durumdan gelir: GECİKTİ (en geç saat geçti + kaçırılan dönem), BAŞARISIZ (çıkış kodu + iletinin ilk iki satırı),
 * SÜRE AŞIMI (başlama + en uzun çalışma süresi), ANAHTAR YOK (+ yazabilen için "Anahtar oluştur"), ÇALIŞIYOR (nötr).
 * Hiç sinyal gelmemiş kart "İlk sinyal bekleniyor" der — boş kalmaz. Pasif tür: "Şimdi kontrol et" YOK.
 *
 * <p>Sayfaya ait kablolama YUVA olarak gelir (`select` toplu seçim kutusu, `actions` MonitorCardActions, `badge` durum
 * rozeti). Test kancaları: `hbm-schedule`, `hbm-problem` (+ `data-state`), `hbm-create-key`, `hbm-metrics` / `hbm-metric`
 * (+ `data-metric` last|next|run), `hbm-pending`, `hbm-compact`, şerit `hbm-strip`.
 */
export default function HeartbeatMonitorCard({
  monitor: m, status = 'unknown', badge, onOpen, select, actions,
  spark, sla, slaDays = 30, density = 'rich', running = false, canEdit = false, onCreateKey,
}) {
  const t = useT()
  const compact = density === 'compact'
  const paused = m.active === false
  const never = !m.last_ping_at
  const hasMeta = !!(m.team_name || m.group_name || tagsOf(m).length)
  const alarmLabel = `${t('hbm.card.activeAlarm')}${m.alarm_level ? ' — ' + m.alarm_level : ''}`
  return (
    <MonitorCard status={status} density={density} running={running} alarm={!!m.active_alarm} inactive={paused}
      noc={{ type: 'HEARTBEAT', monitor: m, rowLabel: m.name, canEdit }}
      className={cn(status === 'down' && !m.active_alarm && !paused && 'border-destructive/45', compact && 'pt-3 sm:pt-3.5')}>
      <MonitorCardHeader>
        <MonitorCardTop className={compact ? 'mb-2' : undefined} end={
          <CopyLinkButton iconOnly url={monitorDeepLink('heartbeat', m.id)} targetName={m.name} variant="ghost" size="icon-xs" className={CARD_COPY} />
        }>
          {select || null}
          {badge}
          <MonitorAlarmIcon monitor={m} label={alarmLabel} />
          <span className={CARD_LAYER}><MaintenanceBadge target={m.name} /></span>
        </MonitorCardTop>
        {/* Ad SARAR (adlar kesilmez — kalıcı kural; paylaşılan MonitorCardTitle'ın varsayılanı). */}
        <MonitorCardTitle onOpen={onOpen} label={t('mon.openDetailFor', m.name)} title={m.name} className="mb-1.5">{m.name}</MonitorCardTitle>
        <ScheduleLine monitor={m} />
      </MonitorCardHeader>

      <MonitorCardContent className="pt-2.5">
        {compact ? (
          <>
            <ProblemNote monitor={m} compact canCreateKey={canEdit && !!onCreateKey} onCreateKey={onCreateKey} />
            <RejectedNote monitor={m} compact />
            {never && !paused && stateOf(m) !== 'NO_KEY'
              ? <MonitorCardPending slot="hbm-pending" compact idle={t('hbm.card.waitingFirst')} className="mt-0 mb-2.5" />
              : <CompactSummary monitor={m} />}
            {m.team_name && (
              <div className={cn(CARD_LAYER, 'mb-2')}>
                <MonitorCardMeta monitor={{ team_id: m.team_id, team_name: m.team_name }} />
              </div>
            )}
          </>
        ) : (
          <MonitorCardRich>
            {hasMeta && (
              <div className={cn(CARD_LAYER, 'mb-2.5 flex min-w-0 flex-wrap items-center gap-x-3 gap-y-1.5')}>
                <MonitorCardMeta monitor={m} />
                <PingTags monitor={m} />
              </div>
            )}
            <ProblemNote monitor={m} canCreateKey={canEdit && !!onCreateKey} onCreateKey={onCreateKey} />
            <RejectedNote monitor={m} />
            {never && !paused && stateOf(m) !== 'NO_KEY' && <MonitorCardPending slot="hbm-pending" idle={t('hbm.card.waitingFirst')} />}
            <Metrics monitor={m} />
            <div className={CARD_LAYER}>
              <HeartbeatSignalStrip spark={spark} sla={sla} slaDays={slaDays} rowLabel={m.name} />
            </div>
          </MonitorCardRich>
        )}
      </MonitorCardContent>

      <MonitorCardFooter actions={actions || null} className="mt-auto">
        {m.last_ping_at ? (
          <time dateTime={m.last_ping_at} title={formatDateSec(m.last_ping_at)} className={CARD_LAYER}>
            {relativeTime(m.last_ping_at, t) || formatDateSec(m.last_ping_at)}
          </time>
        ) : <span data-slot="hbm-never">{t('hbm.card.never')}</span>}
      </MonitorCardFooter>
    </MonitorCard>
  )
}

/** Beklenen sinyal zamanı: aralık / cron özeti (+ pencere / tatil işaretleri) · tolerans. Sarar. */
export function ScheduleLine({ monitor: m }) {
  const t = useT()
  const grace = Number(m.grace_seconds)
  return (
    <p data-slot="hbm-schedule" className="flex min-w-0 items-start gap-1.5 text-xs text-muted-foreground">
      <CalendarClock aria-hidden="true" className="mt-px size-3.5 shrink-0" />
      <span className="min-w-0 [overflow-wrap:anywhere]">
        {scheduleSummary(m, t)}
        {Number.isFinite(grace) && grace > 0 && <> · {t('hbm.card.grace', secondsText(grace, t))}</>}
      </span>
    </p>
  )
}

/**
 * Sorun / durum notu — yalnız durum gerektirince çizilir. ÇALIŞIYOR nötr bilgi; ANAHTAR YOK uyarı tonu ve (yazabilen için)
 * "Anahtar oluştur" düğmesi (örtünün üstünde — tıklaması detayı açmaz).
 */
export function ProblemNote({ monitor: m, compact = false, canCreateKey = false, onCreateKey }) {
  const t = useT()
  if (m.active === false) return null
  const s = stateOf(m)
  let Icon = AlertTriangle
  let tone = 'bad'
  let text = null
  let extra = null
  if (s === 'LATE') {
    const since = relativeTime(m.deadline_at || m.late_since, t)
    text = since ? t('hbm.card.lateSince', since) : t('hbm.card.late')
    const missed = Number(m.missed_periods)
    if (Number.isFinite(missed) && missed > 1) extra = t('hbm.card.missed', missed)
    Icon = Hourglass
  } else if (s === 'FAILED') {
    const code = m.last_exit_code
    text = code != null && code !== '' ? t('hbm.card.jobFailCode', code) : t('hbm.card.jobFail')
    extra = m.last_message ? String(m.last_message) : null
  } else if (s === 'OVERRUN') {
    const started = relativeTime(m.last_start_at, t)
    const max = Number(m.max_runtime_seconds)
    text = started && Number.isFinite(max) && max > 0
      ? t('hbm.card.overrun', started, secondsText(max, t)) : t('hbm.card.overrunPlain')
    Icon = TimerReset
  } else if (s === 'NO_KEY') {
    text = t('hbm.card.noKey')
    Icon = KeyRound
    tone = 'warn'
  } else if (s === 'RUNNING') {
    const started = relativeTime(m.last_start_at, t)
    text = started ? t('hbm.card.running', started) : t('hbm.card.runningPlain')
    Icon = Loader
    tone = 'info'
  } else {
    return null
  }
  return (
    <div data-slot="hbm-problem" data-state={s} className={cn('flex min-w-0 flex-col gap-1.5 text-xs leading-snug',
      compact ? 'mb-2' : 'mb-2.5',
      tone === 'bad' && 'text-destructive', tone === 'warn' && 'text-amber-700 dark:text-amber-400', tone === 'info' && 'text-muted-foreground')}>
      <p className="m-0 flex min-w-0 items-start gap-1.5">
        <Icon aria-hidden="true" className="mt-px size-3.5 shrink-0" />
        <span className="min-w-0 [overflow-wrap:anywhere]">
          <span className="font-medium">{text}</span>
          {extra && !compact && <span className="mt-0.5 line-clamp-2 block text-muted-foreground [overflow-wrap:anywhere]">{extra}</span>}
        </span>
      </p>
      {s === 'NO_KEY' && canCreateKey && (
        <div className={CARD_LAYER}>
          <Button type="button" size="sm" variant="outline" data-slot="hbm-create-key" className="pointer-coarse:h-10"
            aria-label={t('a11y.rowAction', m.name, t('hbm.card.createKey'))} onClick={() => onCreateKey(m)}>
            <KeyRound aria-hidden="true" />{t('hbm.card.createKey')}
          </Button>
        </div>
      )}
    </div>
  )
}

/**
 * "Sinyal geliyor ama reddediliyor" uyarısı (H1 A3, 2026-12-25): son 1 saatte bu izlemeye gelen ve reddedilen istek sayısı
 * (`rejections_1h`, ALT SINIR — aynı neden + kaynak dakikada bir kez sayılır) sıfırdan büyükse çizilir. Alan yoksa (eski sunucu, okunamadı) BİLİNMİYOR — hiçbir şey çizilmez, 0
 * sayılmaz. Gerekçeler Bağlantı sekmesindeki "Son reddedilen istekler" kartında. `onOpen` verilirse (detay) bir düğme
 * o sekmeyi açar. Test kancası: `hbm-rejected` (+ `data-count`), düğme `hbm-rejected-open`.
 */
export function RejectedNote({ monitor: m, compact = false, onOpen }) {
  const t = useT()
  const n = rejectionsLastHour(m)
  if (n == null || n <= 0) return null
  return (
    <div data-slot="hbm-rejected" data-count={n} className={cn('flex min-w-0 flex-wrap items-start gap-x-2 gap-y-1.5 text-xs leading-snug text-amber-700 dark:text-amber-400',
      compact ? 'mb-2' : 'mb-2.5')}>
      <p className="m-0 flex min-w-0 flex-1 basis-56 items-start gap-1.5">
        <ShieldAlert aria-hidden="true" className="mt-px size-3.5 shrink-0" />
        <span className="min-w-0 [overflow-wrap:anywhere]">
          <span className="font-medium">{n === 1 ? t('hbm.card.rejectedOne') : t('hbm.card.rejected', n)}</span>
          {!compact && <span className="mt-0.5 block text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.card.rejectedHint')}</span>}
        </span>
      </p>
      {onOpen && (
        <Button type="button" size="sm" variant="outline" data-slot="hbm-rejected-open" className="pointer-coarse:h-10"
          onClick={onOpen}>{t('hbm.card.rejectedOpen')}</Button>
      )}
    </div>
  )
}

/** Zengin kartın ölçü kutuları — son sinyal, sıradaki beklenen an (+ en geç saat), son çalışma süresi. */
function Metrics({ monitor: m }) {
  const t = useT()
  const paused = m.active === false
  const lastRel = m.last_ping_at ? relativeTime(m.last_ping_at, t) : null
  const until = paused ? null : untilText(m.next_expected_at, t)
  const deadline = paused ? null : istanbulTime(m.deadline_at)
  const items = [
    {
      key: 'last', label: t('hbm.card.lastSignal'), value: lastRel || (m.last_ping_at ? formatDateSec(m.last_ping_at) : '—'),
      sub: m.last_signal ? t(signalLabelKey(m.last_signal)) : null, Icon: null,
    },
    {
      key: 'next', label: t('hbm.card.nextExpected'),
      value: paused ? t('hbm.card.pausedShort') : (until || '—'),
      sub: deadline ? t('hbm.card.deadlineAt', deadline) : null,
      Icon: CalendarClock,
    },
    { key: 'run', label: t('hbm.card.lastRun'), value: durationText(m.last_run_ms, t), Icon: Timer },
  ]
  return (
    <div className="@container mb-2.5">
      <div data-slot="hbm-metrics" role="group" aria-label={t('hbm.card.metrics')} className="grid grid-cols-2 gap-2 @xl:grid-cols-3">
        {items.map((it) => (
          <div key={it.key} data-slot="hbm-metric" data-metric={it.key}
            className="flex min-w-0 flex-col rounded-lg border bg-muted/40 px-2.5 py-2 dark:bg-muted/25">
            <span className="text-[10px] font-semibold tracking-[.06em] text-muted-foreground uppercase [overflow-wrap:anywhere]">{it.label}</span>
            <span data-slot={`hbm-${it.key}-value`}
              className="mt-1 min-w-0 text-[15px] leading-tight font-semibold text-foreground tabular-nums [overflow-wrap:anywhere]">{it.value}</span>
            {it.sub && <span className="mt-0.5 text-[10.5px] leading-tight text-muted-foreground tabular-nums [overflow-wrap:anywhere]">{it.sub}</span>}
          </div>
        ))}
      </div>
    </div>
  )
}

/** Kompakt gövde: tek satır özet — son sinyal · sıradaki beklenen an. */
function CompactSummary({ monitor: m }) {
  const t = useT()
  const lastRel = m.last_ping_at ? relativeTime(m.last_ping_at, t) : null
  const until = m.active === false ? null : untilText(m.next_expected_at, t)
  return (
    <p data-slot="hbm-compact" className="mb-2 flex min-w-0 flex-wrap items-baseline gap-x-2 gap-y-0.5 text-xs text-muted-foreground tabular-nums">
      <span>{t('hbm.card.lastShort', lastRel || '—')}</span>
      {until && <><span aria-hidden="true">·</span><span>{t('hbm.card.nextShort', until)}</span></>}
    </p>
  )
}
