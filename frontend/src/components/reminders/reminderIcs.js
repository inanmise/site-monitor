import { icsEscape, icsFold } from '../../utils/exportDomainsIcs.js'
import { downloadBlob } from '../../utils/csvExport.js'
import { dueDateOf, dueMsOf, istanbulParts, isActive } from './reminderModel.js'

/**
 * Hatırlatmaların takvim dosyası (.ics, RFC 5545) — tek hatırlatma ya da süzülmüş liste. Yalnız TARİHLİ ve ETKİN olanlar;
 * UID kararlı (`reminder-<id>@site-monitor`), takvim aynı dosya yeniden alındığında çoğaltmaz. Saatli hatırlatma UTC
 * anı (`…Z`) + 30 dk, saatsiz tüm gün. Tekrar `RRULE` (FREQ=MONTHLY|YEARLY;INTERVAL=n). Notlar ve bağlantı açıklamada.
 * Ay sonu: sunucu 29–31'e kurulu tekrarı kısa ayda AYIN SON GÜNÜNE çeker (çapa günü korunur); RFC 5545'te düz FREQ=MONTHLY
 * o günü olmayan ayı ATLAR — bu yüzden `BYMONTHDAY=28,…,d;BYSETPOS=-1` (yıllık 29 Şubat: `BYMONTH=2;BYMONTHDAY=28,29;
 * BYSETPOS=-1`). Tekrarlayan saatli olay İstanbul saatiyle (`TZID` + VTIMEZONE) yazılır: gün kuralı İstanbul gününde işler.
 * Kaçış / katlama `utils/exportDomainsIcs.js` ile aynı (kod noktası bölünmez, CRLF).
 */

const PRIORITY = { HIGH: 1, MEDIUM: 5, LOW: 9 }

function utcStamp(ms) {
  return new Date(ms).toISOString().replace(/[-:]/g, '').replace(/\.\d{3}/, '')
}

const TZID = 'Europe/Istanbul'
const VTIMEZONE = ['BEGIN:VTIMEZONE', `TZID:${TZID}`, 'BEGIN:STANDARD', 'DTSTART:19700101T000000', 'TZOFFSETFROM:+0300',
  'TZOFFSETTO:+0300', 'TZNAME:+03', 'END:STANDARD', 'END:VTIMEZONE']

function localStamp(ms) {
  const p = istanbulParts(ms)
  return `${p.date.replace(/-/g, '')}T${p.time.replace(':', '')}00`
}

/**
 * Tekrar kuralı. `ymd`: tekrarın çapa günü (sunucu `anchor_date` gönderirse ondan, yoksa bitiş gününden) — 29–31
 * ise ayın son gününe kayan küme kuralı; yıllık 29 Şubat'ta da.
 */
export function repeatRule(unit, every, ymd) {
  const n = Math.max(1, Number(every) || 1)
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(String(ymd || ''))
  const month = m ? Number(m[2]) : 0
  const day = m ? Number(m[3]) : 0
  if (unit === 'MONTH') {
    if (day >= 29) {
      const days = []
      for (let d = 28; d <= day; d++) days.push(d)
      return `RRULE:FREQ=MONTHLY;INTERVAL=${n};BYMONTHDAY=${days.join(',')};BYSETPOS=-1`
    }
    return `RRULE:FREQ=MONTHLY;INTERVAL=${n}`
  }
  if (unit === 'YEAR') {
    if (month === 2 && day === 29) return `RRULE:FREQ=YEARLY;INTERVAL=${n};BYMONTH=2;BYMONTHDAY=28,29;BYSETPOS=-1`
    return `RRULE:FREQ=YEARLY;INTERVAL=${n}`
  }
  return null
}

function nextDay(ymd) {
  const d = new Date(`${ymd}T00:00:00Z`)
  d.setUTCDate(d.getUTCDate() + 1)
  return d.toISOString().slice(0, 10).replace(/-/g, '')
}

/**
 * @returns {{ ics: string, count: number, skipped: number }} `skipped`: tarihsiz ya da tamamlanmış satırlar.
 */
export function buildRemindersIcs(items, t, now = new Date()) {
  const stamp = utcStamp(now.getTime())
  const lines = ['BEGIN:VCALENDAR', 'VERSION:2.0', 'PRODID:-//Site Monitor//Reminders//TR', 'CALSCALE:GREGORIAN',
    'METHOD:PUBLISH', `X-WR-CALNAME:${icsEscape(t('rm.ics.calName'))}`]
  let count = 0
  let skipped = 0
  let tzAt = -1
  for (const it of Array.isArray(items) ? items : []) {
    const day = dueDateOf(it)
    if (!day || it?.id == null || !isActive(it)) { skipped++; continue }
    lines.push('BEGIN:VEVENT', `UID:reminder-${icsEscape(String(it.id))}@site-monitor`, `DTSTAMP:${stamp}`)
    const ms = dueMsOf(it)
    const anchor = /^\d{4}-\d{2}-\d{2}$/.test(String(it.anchor_date || '')) ? it.anchor_date : day
    const rule = repeatRule(it.repeat_unit, it.repeat_every, anchor)
    if (it.due_time && Number.isFinite(ms) && rule) {
      if (tzAt < 0) tzAt = lines.length
      lines.push(`DTSTART;TZID=${TZID}:${localStamp(ms)}`, `DTEND;TZID=${TZID}:${localStamp(ms + 30 * 60 * 1000)}`)
    } else if (it.due_time && Number.isFinite(ms)) {
      lines.push(`DTSTART:${utcStamp(ms)}`, `DTEND:${utcStamp(ms + 30 * 60 * 1000)}`)
    } else {
      lines.push(`DTSTART;VALUE=DATE:${day.replace(/-/g, '')}`, `DTEND;VALUE=DATE:${nextDay(day)}`)
    }
    if (rule) lines.push(rule)
    const summary = it.flagged ? t('rm.ics.urgentSummary', it.title || '') : (it.title || '')
    lines.push(`SUMMARY:${icsEscape(summary)}`)
    const desc = [it.notes, it.url].map((x) => String(x ?? '').trim()).filter(Boolean).join('\n\n')
    if (desc) lines.push(`DESCRIPTION:${icsEscape(desc)}`)
    if (it.url) lines.push(`URL:${icsEscape(String(it.url).trim())}`)
    if (PRIORITY[it.priority]) lines.push(`PRIORITY:${PRIORITY[it.priority]}`)
    lines.push('TRANSP:TRANSPARENT', 'END:VEVENT')
    count++
  }
  // VTIMEZONE ilk VEVENT'ten önce (yalnız TZID kullanılınca — diğer dosyalar değişmez)
  if (tzAt >= 0) {
    const firstEvent = lines.indexOf('BEGIN:VEVENT')
    lines.splice(firstEvent, 0, ...VTIMEZONE)
  }
  lines.push('END:VCALENDAR')
  return { ics: lines.map((l) => icsFold(l)).join('\r\n') + '\r\n', count, skipped }
}

/** İndirir. `{ ok, count, skipped }` — `ok` false: tarihli satır yok ya da tarayıcı indirmeyi başlatamadı. */
export function exportRemindersIcs(items, t, fileBase = 'site-monitor-hatirlatmalar') {
  const { ics, count, skipped } = buildRemindersIcs(items, t)
  if (count === 0) return { ok: false, count, skipped }
  const stamp = new Date().toISOString().slice(0, 10).replace(/-/g, '')
  const ok = downloadBlob(`${fileBase}-${stamp}.ics`, new Blob([ics], { type: 'text/calendar;charset=utf-8' }))
  return { ok, count, skipped }
}
