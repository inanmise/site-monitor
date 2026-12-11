import { dueParts, stateOf } from './reminderModel.js'

/**
 * Hatırlatma ekran metinleri (saf; `t` ve dil çağırandan). Kart, pencere, Panom kutusu ve .ics aynı metni kullanır.
 */

const LOCALE = (lang) => (lang === 'en' ? 'en-GB' : 'tr-TR')

/** yyyy-MM-dd → "20 Ara 2026" (dil); yıl bu yılsa yazılmaz (`withYear: 'auto'`). */
export function dayText(day, lang = 'tr', { withYear = 'auto', weekday = false, nowYear = null } = {}) {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(String(day || ''))) return ''
  const d = new Date(`${day}T00:00:00Z`)
  const showYear = withYear === true || (withYear === 'auto' && nowYear != null && d.getUTCFullYear() !== nowYear)
  return new Intl.DateTimeFormat(LOCALE(lang), {
    timeZone: 'UTC', day: 'numeric', month: 'short', ...(showYear || nowYear == null ? { year: 'numeric' } : {}),
    ...(weekday ? { weekday: 'short' } : {}),
  }).format(d)
}

/**
 * Bitiş metni: "Bugün 14:30", "Yarın", "Dün 17:00", "Cum 20 Ara", "20 Ara 2027 · 09:00". Tarihsiz → `t('rm.due.none')`.
 * Saat yalnız kaydın kendi saati varsa yazılır.
 */
export function dueText(it, nowMs, t, lang = 'tr') {
  const p = dueParts(it, nowMs)
  if (!p) return t('rm.due.none')
  const time = it?.due_time ? ` ${it.due_time}` : ''
  if (p.diff === 0) return `${t('rm.due.today')}${time}`
  if (p.diff === 1) return `${t('rm.due.tomorrow')}${time}`
  if (p.diff === -1) return `${t('rm.due.yesterday')}${time}`
  const nowYear = new Date(nowMs + 3 * 3600_000).getUTCFullYear()
  return `${dayText(p.day, lang, { nowYear, weekday: Math.abs(p.diff) < 7 })}${time}`
}

/** Durum rozeti metni: "3 gün gecikti", "Bugün", "5 gün kaldı", "Tamamlandı", "Tarihsiz". */
export function stateText(it, nowMs, t) {
  const st = stateOf(it, nowMs)
  if (st === 'done') return t('rm.state.done')
  if (st === 'undated') return t('rm.state.undated')
  const p = dueParts(it, nowMs)
  if (st === 'overdue') return p && p.overdueDays > 0 ? t(p.overdueDays === 1 ? 'rm.state.overdueOne' : 'rm.state.overdueDays', p.overdueDays) : t('rm.state.overdueToday')
  if (st === 'due_today') return t('rm.state.today')
  if (p && p.diff === 1) return t('rm.state.tomorrow')
  return p ? t('rm.state.inDays', p.diff) : t('rm.state.upcoming')
}

/** Tekrar metni: "Her ay", "Her 3 ayda bir", "Her yıl", "Her 2 yılda bir"; tekrar yoksa null. */
export function repeatText(it, t) {
  const n = Number(it?.repeat_every) || 1
  if (it?.repeat_unit === 'MONTH') return n === 1 ? t('rm.repeat.everyMonth') : t('rm.repeat.everyMonths', n)
  if (it?.repeat_unit === 'YEAR') return n === 1 ? t('rm.repeat.everyYear') : t('rm.repeat.everyYears', n)
  return null
}

/** Öncü günler metni: "90, 30, 7 gün önce" — boşsa null. */
export function leadText(it, t) {
  const list = Array.isArray(it?.lead_days) ? it.lead_days.filter((n) => Number.isInteger(n) && n > 0) : []
  if (!list.length) return null
  return t('rm.lead.text', [...list].sort((a, b) => b - a).join(', '))
}

/** Sorumlu kişi durumu notu (pasif / takımdan ayrıldı / silinmiş) — sorun yoksa null. */
export function responsibleNote(it, t) {
  const s = it?.responsible_state
  if (s === 'inactive') return t('rm.resp.inactive')
  if (s === 'left') return t('rm.resp.left')
  if (s === 'deleted') return t('rm.resp.deleted')
  return null
}

/** Öncelik → işaret sayısı (görsel) — NONE → 0. */
export const PRIORITY_MARKS = Object.freeze({ NONE: 0, LOW: 1, MEDIUM: 2, HIGH: 3 })
