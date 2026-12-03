/**
 * Nöbet Rutinleri — tarih başlığı ve aylık takvim için SAF yardımcılar (2026-12-03).
 *
 * Tarihler saat dilimsiz `yyyy-MM-dd` (İstanbul günü); biçimlendirme UTC'de yapılır ki tarayıcının saat dilimi günü
 * kaydırmasın. Her döngü sınırlı (ay ızgarası ≤ 6 hafta × 7 gün).
 */
import { addDays, daysBetween, isIsoDate, isoWeekday, mondayOf } from './routineModel.js'

/** Sunucunun iş günü olmayan gün gerekçeleri (`non_workday_reason`; adlar kalıcı). */
export const NON_WORKDAY_REASONS = Object.freeze(['HOLIDAY', 'WEEKEND'])

/** Resmî tatil adı (boş / yoksa null). */
export function holidayNameOf(row) {
  const n = row?.holiday_name
  return typeof n === 'string' && n.trim() ? n.trim() : null
}

/**
 * İş günü olmayan günün türü: `HOLIDAY` | `WEEKEND`; iş günüyse ya da bilinmiyorsa null. Sunucunun gerekçesi varsa o
 * (hafta sonuna denk gelen tatil sunucuda `WEEKEND`dir); gerekçe yoksa (eski sunucu) tatil adı varsa `HOLIDAY`.
 */
export function nonWorkdayKind(row) {
  if (!row || row.workday !== false) return null
  if (NON_WORKDAY_REASONS.includes(row.non_workday_reason)) return row.non_workday_reason
  return holidayNameOf(row) ? 'HOLIDAY' : 'WEEKEND'
}

/** Tatil günü ama takım tatilleri atlamadığı için rutin sürüyor. */
export function holidayButWorking(row) {
  return !!row && row.workday === true && !!holidayNameOf(row)
}

/**
 * Göreli gün: `{ key: 'today' | 'yesterday' | 'ago' | 'tomorrow' | 'ahead', n }` (n = gün sayısı, pozitif); tarih
 * okunamazsa null.
 */
export function relativeDay(date, today) {
  const n = daysBetween(today, date)
  if (n == null) return null
  if (n === 0) return { key: 'today', n: 0 }
  if (n === -1) return { key: 'yesterday', n: 1 }
  if (n === 1) return { key: 'tomorrow', n: 1 }
  return n < 0 ? { key: 'ago', n: -n } : { key: 'ahead', n }
}

const MONTH_RE = /^(\d{4})-(0[1-9]|1[0-2])$/

/** `yyyy-MM` mi. */
export function isMonth(m) {
  return typeof m === 'string' && MONTH_RE.test(m)
}

/** Tarihin ayı (`yyyy-MM`); okunamazsa null. */
export function monthOf(date) {
  return isIsoDate(date) ? date.slice(0, 7) : null
}

/** Ay + n ay (`yyyy-MM`). */
export function shiftMonth(month, n) {
  if (!isMonth(month)) return month
  const [y, m] = month.split('-').map(Number)
  const idx = y * 12 + (m - 1) + Math.trunc(Number(n) || 0)
  const ny = Math.floor(idx / 12)
  const nm = idx - ny * 12 + 1
  return `${String(ny).padStart(4, '0')}-${String(nm).padStart(2, '0')}`
}

/** Ayın gün sayısı. */
export function monthLength(month) {
  if (!isMonth(month)) return 0
  const [y, m] = month.split('-').map(Number)
  return new Date(Date.UTC(y, m, 0)).getUTCDate()
}

/** Ayın ilk ve son günü. */
export function monthRange(month) {
  if (!isMonth(month)) return null
  return { from: `${month}-01`, to: `${month}-${String(monthLength(month)).padStart(2, '0')}` }
}

/**
 * Ay ızgarası (Pazartesi başlar): haftalar, her biri 7 hücre — ayın günü ya da ay dışı için null. 4–6 hafta.
 */
export function monthGrid(month) {
  const r = monthRange(month)
  if (!r) return []
  const weeks = []
  let monday = mondayOf(r.from)
  for (let w = 0; w < 6 && monday <= r.to; w += 1) {
    const cells = []
    for (let i = 0; i < 7; i += 1) {
      const d = addDays(monday, i)
      cells.push(d >= r.from && d <= r.to ? d : null)
    }
    weeks.push(cells)
    monday = addDays(monday, 7)
  }
  return weeks
}

/** Tarihi üst sınıra kırp (üst sınır yoksa aynı tarih). */
export function clampDate(date, max) {
  return isIsoDate(date) && isIsoDate(max) && date > max ? max : date
}

/** Aynı gün numarası n ay sonra (ay kısaysa ayın son günü). */
export function sameDayInMonth(date, n) {
  if (!isIsoDate(date)) return date
  const month = shiftMonth(date.slice(0, 7), n)
  const day = Math.min(Number(date.slice(8, 10)), monthLength(month))
  return `${month}-${String(day).padStart(2, '0')}`
}

/**
 * Takvim ızgarasında tuşun götürdüğü gün (WAI "date grid" deseni): ← → bir gün, ↑ ↓ bir hafta, Home / End haftanın
 * başı / sonu, PageUp / PageDown bir ay. Başka tuş null.
 */
export function calendarKeyTarget(key, date) {
  if (!isIsoDate(date)) return null
  switch (key) {
    case 'ArrowLeft': return addDays(date, -1)
    case 'ArrowRight': return addDays(date, 1)
    case 'ArrowUp': return addDays(date, -7)
    case 'ArrowDown': return addDays(date, 7)
    case 'Home': return mondayOf(date)
    case 'End': return addDays(mondayOf(date), 6)
    case 'PageUp': return sameDayInMonth(date, -1)
    case 'PageDown': return sameDayInMonth(date, 1)
    default: return null
  }
}

function utc(date) {
  return new Date(`${date}T00:00:00Z`)
}

/** "26 Kasım 2026" / "26 November 2026". */
export function longDate(date, locale) {
  if (!isIsoDate(date)) return date || ''
  return new Intl.DateTimeFormat(locale, { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' }).format(utc(date))
}

/** "Kasım 2026". */
export function monthTitle(month, locale) {
  if (!isMonth(month)) return month || ''
  return new Intl.DateTimeFormat(locale, { month: 'long', year: 'numeric', timeZone: 'UTC' }).format(utc(`${month}-01`))
}

/** Ayın kısa adı büyük harfle: "KAS" / "NOV" (Türkçe büyük harf kuralıyla). */
export function monthShortUpper(date, locale) {
  if (!isIsoDate(date)) return ''
  const s = new Intl.DateTimeFormat(locale, { month: 'short', timeZone: 'UTC' }).format(utc(date)).replace(/\.$/, '')
  return s.toLocaleUpperCase(locale)
}

/** ISO hafta günü (1 = Pazartesi … 7 = Pazar) — `routineModel` ile aynı; burada da dışa açık. */
export { isoWeekday }

/**
 * Hafta aralığı okunur biçimde: aynı ay "23–29 Kasım 2026", ay değişiyorsa "26 Ekim – 1 Kasım 2026", yıl değişiyorsa iki
 * tam tarih.
 */
export function weekRangeText(from, to, locale) {
  if (!isIsoDate(from) || !isIsoDate(to)) return ''
  if (from.slice(0, 4) !== to.slice(0, 4)) return `${longDate(from, locale)} – ${longDate(to, locale)}`
  if (from.slice(5, 7) !== to.slice(5, 7)) {
    const dm = new Intl.DateTimeFormat(locale, { day: 'numeric', month: 'long', timeZone: 'UTC' }).format(utc(from))
    return `${dm} – ${longDate(to, locale)}`
  }
  return `${Number(from.slice(8, 10))}–${longDate(to, locale)}`
}
