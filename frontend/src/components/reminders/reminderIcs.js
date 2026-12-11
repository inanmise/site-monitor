import { icsEscape, icsFold } from '../../utils/exportDomainsIcs.js'
import { downloadBlob } from '../../utils/csvExport.js'
import { dueDateOf, dueMsOf, isActive } from './reminderModel.js'

/**
 * Hatırlatmaların takvim dosyası (.ics, RFC 5545) — tek hatırlatma ya da süzülmüş liste. Yalnız TARİHLİ ve ETKİN olanlar;
 * UID kararlı (`reminder-<id>@site-monitor`), takvim aynı dosya yeniden alındığında çoğaltmaz. Saatli hatırlatma UTC
 * anı (`…Z`) + 30 dk, saatsiz tüm gün. Tekrar `RRULE` (FREQ=MONTHLY|YEARLY;INTERVAL=n). Notlar ve bağlantı açıklamada.
 * Kaçış / katlama `utils/exportDomainsIcs.js` ile aynı (kod noktası bölünmez, CRLF).
 */

const PRIORITY = { HIGH: 1, MEDIUM: 5, LOW: 9 }

function utcStamp(ms) {
  return new Date(ms).toISOString().replace(/[-:]/g, '').replace(/\.\d{3}/, '')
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
  for (const it of Array.isArray(items) ? items : []) {
    const day = dueDateOf(it)
    if (!day || it?.id == null || !isActive(it)) { skipped++; continue }
    lines.push('BEGIN:VEVENT', `UID:reminder-${icsEscape(String(it.id))}@site-monitor`, `DTSTAMP:${stamp}`)
    const ms = dueMsOf(it)
    if (it.due_time && Number.isFinite(ms)) {
      lines.push(`DTSTART:${utcStamp(ms)}`, `DTEND:${utcStamp(ms + 30 * 60 * 1000)}`)
    } else {
      lines.push(`DTSTART;VALUE=DATE:${day.replace(/-/g, '')}`, `DTEND;VALUE=DATE:${nextDay(day)}`)
    }
    const every = Math.max(1, Number(it.repeat_every) || 1)
    if (it.repeat_unit === 'MONTH') lines.push(`RRULE:FREQ=MONTHLY;INTERVAL=${every}`)
    else if (it.repeat_unit === 'YEAR') lines.push(`RRULE:FREQ=YEARLY;INTERVAL=${every}`)
    const summary = it.flagged ? t('rm.ics.urgentSummary', it.title || '') : (it.title || '')
    lines.push(`SUMMARY:${icsEscape(summary)}`)
    const desc = [it.notes, it.url].map((x) => String(x ?? '').trim()).filter(Boolean).join('\n\n')
    if (desc) lines.push(`DESCRIPTION:${icsEscape(desc)}`)
    if (it.url) lines.push(`URL:${icsEscape(String(it.url).trim())}`)
    if (PRIORITY[it.priority]) lines.push(`PRIORITY:${PRIORITY[it.priority]}`)
    lines.push('TRANSP:TRANSPARENT', 'END:VEVENT')
    count++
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
