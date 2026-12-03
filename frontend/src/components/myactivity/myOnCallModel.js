import { icsEscape, icsFold } from '../../utils/exportDomainsIcs.js'
import { downloadBlob } from '../../utils/csvExport.js'

/**
 * "Nöbetlerim" kartının saf kuralları (İ3 §12, 2026-12-03).
 *
 * <ul>
 *   <li>Saatler HER ZAMAN Türkiye saati (rotasyon Europe/Istanbul'a göre devreder; tarayıcının saat dilimi değil).</li>
 *   <li>`.ics` yalnız kişinin KENDİ dilimleri: zamanlı VEVENT (UTC `…Z`), UID dilim başına KARARLI
 *       (`oncall-<takım>-<başlangıç>@site-monitor` — yeniden içe aktarma çoğaltmaz), kişi verisi YOK (başka nöbetçi, telefon,
 *       e-posta yazılmaz). Katlama 75 oktet (`icsFold`). İndirme yalnız `downloadBlob` ile.</li>
 *   <li>Hatırlatma formu yalnız DEĞİŞEN alanları gönderir; açıkken en az bir kanal gerekir (sunucuyla aynı kural).</li>
 * </ul>
 */

/** = sunucu `OnCallStartReminderService.MINUTES` (test Java kaynağını okur). Sunucu listesi gelirse o kullanılır. */
export const REMINDER_MINUTES = [15, 30, 60, 120, 240, 480]
/** Kart ilk bakışta en çok bu kadar dilim gösterir; fazlası "tümünü göster". */
export const SLOT_PREVIEW = 5
export const TZ = 'Europe/Istanbul'

const fmtCache = new Map()
function fmt(locale) {
  const key = locale || 'tr-TR'
  let f = fmtCache.get(key)
  if (!f) {
    f = new Intl.DateTimeFormat(key, { timeZone: TZ, weekday: 'short', day: 'numeric', month: 'short', hour: '2-digit',
      minute: '2-digit', hour12: false })
    fmtCache.set(key, f)
  }
  return f
}

/** "Pzt 7 Ara 09:00" — Türkiye saati; okunamayan değer null. */
export function formatSlotTime(iso, locale) {
  if (!iso) return null
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return null
  try { return fmt(locale).format(d) } catch { return null }
}

/** Sunucu gövdesi → kart verisi; tanınmayan alan güvenli varsayılana düşer (asla "açık" sanılmaz). */
export function readMine(data) {
  const d = data && typeof data === 'object' ? data : {}
  const slots = Array.isArray(d.slots) ? d.slots.filter((s) => s && s.starts_at && s.ends_at) : []
  const minutes = Array.isArray(d.reminder_minutes) && d.reminder_minutes.length
    ? d.reminder_minutes.filter((m) => Number.isInteger(m) && m > 0) : REMINDER_MINUTES
  return { slots, truncated: d.truncated === true, days: Number.isInteger(d.days) ? d.days : 60, minutes,
    reminder: reminderForm(d.reminder) }
}

export function reminderForm(r) {
  const x = r && typeof r === 'object' ? r : {}
  return {
    enabled: x.enabled === true,
    minutes: Number.isInteger(x.minutes_before) ? x.minutes_before : 60,
    push: x.push !== false,
    mail: x.mail === true,
  }
}

/** Yalnız değişen alanlar (sunucu adlarıyla); değişiklik yoksa boş nesne. */
export function changedReminder(form, saved) {
  const out = {}
  if (!form || !saved) return out
  if (form.enabled !== saved.enabled) out.enabled = form.enabled
  if (form.minutes !== saved.minutes) out.minutes_before = form.minutes
  if (form.push !== saved.push) out.push = form.push
  if (form.mail !== saved.mail) out.mail = form.mail
  return out
}

/** İstemci doğrulaması — sunucunun `channels` kuralı (açıkken push ya da e-posta). */
export function reminderProblem(form) {
  if (form?.enabled && !form.push && !form.mail) return 'channels'
  return null
}

/** Eski sunucu (uç yok): 405 ya da kodsuz / NOT_FOUND 404. */
export function isUnsupported(res) {
  if (!res || res.success) return false
  if (res.status === 405) return true
  return res.status === 404 && (!res.code || res.code === 'NOT_FOUND')
}

/** ISO → iCalendar UTC damgası (`20261207T060000Z`); okunamazsa null. */
export function utcStamp(iso) {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return null
  return d.toISOString().replace(/[-:]/g, '').replace(/\.\d{3}/, '')
}

/**
 * @param {Array} slots kişinin kendi dilimleri (sunucu satırları)
 * @param {Function} t çeviri (`myoncall.ics.*`)
 * @returns {{ ics: string, count: number }}
 */
export function buildOnCallIcs(slots, t, now = new Date()) {
  const stamp = now.toISOString().replace(/[-:]/g, '').replace(/\.\d{3}/, '')
  const lines = ['BEGIN:VCALENDAR', 'VERSION:2.0', 'PRODID:-//Site Monitor//My On-call//TR', 'CALSCALE:GREGORIAN',
    'METHOD:PUBLISH', `X-WR-CALNAME:${icsEscape(t('myoncall.ics.calName'))}`]
  let count = 0
  for (const s of Array.isArray(slots) ? slots : []) {
    const a = utcStamp(s?.starts_at)
    const b = utcStamp(s?.ends_at)
    if (!a || !b || b <= a) continue
    const team = String(s.team_name ?? '').trim() || t('myoncall.teamUnknown')
    const teamKey = s.team_id == null ? 'x' : String(s.team_id).replace(/[^0-9A-Za-z-]/g, '')
    lines.push('BEGIN:VEVENT', `UID:oncall-${teamKey}-${a}@site-monitor`, `DTSTAMP:${stamp}`, `DTSTART:${a}`, `DTEND:${b}`,
      `SUMMARY:${icsEscape(t('myoncall.ics.summary', team))}`,
      `DESCRIPTION:${icsEscape(s.override ? t('myoncall.ics.override', team) : t('myoncall.ics.description', team))}`,
      'TRANSP:OPAQUE', 'END:VEVENT')
    count++
  }
  lines.push('END:VCALENDAR')
  return { ics: lines.map((l) => icsFold(l)).join('\r\n') + '\r\n', count }
}

/** İndirir. `ok` false: tarayıcı indirmeyi başlatamadı ya da dilim yok (çağıran hata söyler, asla başarı demez). */
export function exportOnCallIcs(slots, t) {
  const { ics, count } = buildOnCallIcs(slots, t)
  if (count === 0) return { ok: false, count }
  // Dosya adındaki gün İstanbul günü (sabit UTC+3) — UTC günü 21:00–24:00 arasında bir gün geride kalırdı
  const day = new Date(Date.now() + 3 * 3600_000).toISOString().slice(0, 10).replace(/-/g, '')
  const ok = downloadBlob(`site-monitor-nobetlerim-${day}.ics`, new Blob([ics], { type: 'text/calendar;charset=utf-8' }))
  return { ok, count }
}
