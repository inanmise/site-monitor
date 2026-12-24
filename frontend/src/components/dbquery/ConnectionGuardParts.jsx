import { CalendarClock, Gauge, KeyRound, LockKeyhole } from 'lucide-react'
import { formatDate } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { cn } from '@/lib/utils'
import ToneBadge from '../admin/ToneBadge.jsx'
import { breakerView, passwordExpiryView, runsTodayView } from './connectionModel.js'
import { countText } from './dbqueryPageModel.js'

/**
 * Bağlantı korumaları (V-A, 2026-12-24) — kimlik doğrulama devresi, hesap parolasının süresi, günlük çalıştırma sınırı.
 * Saf sunum: değerler sağlık özetinden (`profile.health.auth_breaker | password_expiry | runs`). Alan yoksa (eski sunucu)
 * hiçbir şey çizilmez; bilinmeyen değer nötrdür, asla yeşil değil.
 */

const BADGE = 'h-auto gap-1 rounded-md whitespace-normal'

/** Liste / başlık rozetleri: yalnız dikkat isteyen durumlar (devre açık, parola ≤ 14 gün ya da dolmuş, sınır doldu). */
export function ConnectionGuardBadges({ profile, className }) {
  const t = useT()
  const br = breakerView(profile)
  const pw = passwordExpiryView(profile)
  const runs = runsTodayView(profile)
  const showPw = (pw.state === 'expires' || pw.state === 'expired') && pw.tone !== 'muted'
  if (br.state !== 'open' && !showPw && runs.state !== 'reached') return null
  return (
    <span data-slot="dbq-conn-guard-badges" className={cn('flex flex-wrap items-center gap-1.5', className)}>
      {br.state === 'open' && (
        <ToneBadge tone="danger" data-slot="dbq-conn-breaker-badge" data-state="open" className={BADGE}>
          <LockKeyhole aria-hidden="true" />{countText(t, 'dbq.conn.breaker.badge', br.count)}
        </ToneBadge>
      )}
      {showPw && (
        <ToneBadge tone={pw.tone === 'danger' ? 'danger' : 'warning'} data-slot="dbq-conn-pwexp-badge" data-state={pw.state} className={BADGE}>
          <KeyRound aria-hidden="true" />{passwordBadgeText(t, pw)}
        </ToneBadge>
      )}
      {runs.state === 'reached' && (
        <ToneBadge tone="warning" data-slot="dbq-conn-runs-badge" data-state="reached" className={BADGE}>
          <Gauge aria-hidden="true" />{t('dbq.conn.runs.reachedBadge')}
        </ToneBadge>
      )}
    </span>
  )
}

function passwordBadgeText(t, pw) {
  if (pw.state === 'expired') return t('dbq.conn.pwexp.badgeExpired')
  if (pw.days === 0) return t('dbq.conn.pwexp.badgeToday')
  return countText(t, 'dbq.conn.pwexp.badge', pw.days)
}

/** Sağlık panelinin üç satırı (`dd` içeriği; etiketleri çağıran verir). */
export function BreakerFact({ profile }) {
  const t = useT()
  const br = breakerView(profile)
  if (br.state === 'absent') return null
  if (br.state === 'open') {
    return (
      <span data-slot="dbq-conn-breaker" data-state="open" className="flex min-w-0 flex-col gap-1">
        <span className="inline-flex items-start gap-1.5 font-semibold text-destructive">
          <LockKeyhole aria-hidden="true" className="mt-0.5 size-3.5 shrink-0" />
          <span className="[overflow-wrap:anywhere]">{countText(t, 'dbq.conn.breaker.open', br.count)}</span>
        </span>
        <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('dbq.conn.breaker.openHint')}</span>
        {br.openAt && <span className="text-xs text-muted-foreground">{t('dbq.conn.breaker.openAt', formatDate(br.openAt))}</span>}
        {br.probeAt && <span className="text-xs text-muted-foreground">{t('dbq.conn.breaker.probeAt', formatDate(br.probeAt))}</span>}
      </span>
    )
  }
  return (
    <span data-slot="dbq-conn-breaker" data-state={br.state} className={cn(br.state === 'counting' && 'text-amber-800 dark:text-amber-200')}>
      {br.state === 'counting' ? countText(t, 'dbq.conn.breaker.counting', br.count) : t('dbq.conn.breaker.closed')}
    </span>
  )
}

export function PasswordExpiryFact({ profile }) {
  const t = useT()
  const pw = passwordExpiryView(profile)
  if (pw.state === 'absent') return null
  let text
  if (pw.state === 'never') text = t('dbq.conn.pwexp.never')
  else if (pw.state === 'unknown') text = t('dbq.conn.pwexp.unknown')
  else if (pw.state === 'expired') text = t('dbq.conn.pwexp.expired', formatDate(pw.expiresAt))
  else if (pw.days === 0) text = t('dbq.conn.pwexp.today', formatDate(pw.expiresAt))
  else if (pw.days === 1) text = t('dbq.conn.pwexp.expires.one', formatDate(pw.expiresAt))
  else text = t('dbq.conn.pwexp.expires', pw.days, formatDate(pw.expiresAt))
  const tone = pw.tone === 'danger' ? 'text-destructive font-semibold' : pw.tone === 'warning' ? 'text-amber-800 dark:text-amber-200 font-semibold' : ''
  return (
    <span data-slot="dbq-conn-pwexp" data-state={pw.state} data-tone={pw.tone} className="flex min-w-0 flex-col gap-0.5">
      <span className={cn('inline-flex items-start gap-1.5', tone)}>
        <CalendarClock aria-hidden="true" className="mt-0.5 size-3.5 shrink-0" />
        <span className="[overflow-wrap:anywhere]">{text}</span>
      </span>
      {pw.checkedAt && <span className="text-xs text-muted-foreground">{t('dbq.conn.pwexp.checkedAt', formatDate(pw.checkedAt))}</span>}
    </span>
  )
}

export function RunsTodayFact({ profile }) {
  const t = useT()
  const r = runsTodayView(profile)
  if (r.state === 'absent') return null
  if (r.state === 'unlimited') {
    return <span data-slot="dbq-conn-runs" data-state="unlimited">{r.today == null ? t('dbq.conn.runs.unlimited') : t('dbq.conn.runs.unlimitedToday', r.today)}</span>
  }
  const today = r.today == null ? '—' : r.today
  return (
    <span data-slot="dbq-conn-runs" data-state={r.state}
      className={cn('tabular-nums', r.state === 'reached' && 'font-semibold text-amber-800 dark:text-amber-200')}>
      {r.state === 'reached' ? t('dbq.conn.runs.reached', today, r.limit) : t('dbq.conn.runs.counting', today, r.limit)}
    </span>
  )
}
