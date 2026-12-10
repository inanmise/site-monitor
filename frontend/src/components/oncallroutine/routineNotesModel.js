/**
 * Nöbet Rutinleri — "Sorunlar ve notlar" paneli (2026-12-10): saf kurallar. Sunucu yanıtı (`GET /teams/{id}/notes`)
 * gün gruplarına, sorun kümelerine ve aramaya çevrilir. Bilinmeyen alan uydurulmaz; boş metin satır üretmez.
 */
import { foldSearchText } from '../../utils/monitorFilters.js'
import { addDays, allItems } from './routineModel.js'

/** Panelin en geniş aralığı (sunucu `OnCallRoutineService.NOTES_MAX_DAYS` ile aynı). */
export const NOTES_RANGE_DAYS = 7

/** Aralık: `day` = yalnız seçili gün, `week` = seçili günle biten son 7 gün. */
export function notesRange(date, mode) {
  if (!date) return null
  return { from: mode === 'week' ? addDays(date, -(NOTES_RANGE_DAYS - 1)) : date, to: date }
}

/**
 * Düğmedeki sayı (gün sayfasından, istek atmadan): günün notu + not ya da atlama gerekçesi olan görevler + açık sorunlar.
 * Bilinmiyorsa (sayfa yok) null.
 */
export function notesBadgeCount(sheet) {
  if (!sheet) return null
  let n = sheet.day?.note && String(sheet.day.note).trim() ? 1 : 0
  for (const it of allItems(sheet)) {
    if (it.removed) continue
    const note = it.note && String(it.note).trim()
    const skip = it.state === 'SKIPPED' && it.skip_reason && String(it.skip_reason).trim()
    if (note || skip) n += 1
  }
  const open = Number(sheet.open_problems_total ?? (Array.isArray(sheet.open_problems) ? sheet.open_problems.length : NaN))
  return Number.isFinite(open) ? n + open : n
}

const has = (v) => typeof v === 'string' && v.trim().length > 0

/** Bir sorunun aranabilir metni. */
function problemText(p) {
  return [p.task_title, p.section_title, p.note, p.resolution_note, p.created_by_name, p.assignee_name, p.resolved_by_name].filter(has).join(' ')
}

/** Bir görev satırının aranabilir metni. */
function itemText(it) {
  return [it.title, it.section_title, it.note, it.skip_reason, it.note_by_name, it.state_by_name].filter(has).join(' ')
}

/**
 * Yanıt → çizilecek yapı. `query` boşsa her şey; doluysa Türkçe katlamayla (İ/I/ı/i, aksanlar) eşleşenler.
 * Dönen: `{ openBefore, days: [{ date, workday, non_workday_reason, holiday_name, deleted_span, dayNote, items, opened,
 * resolved, empty }], handovers, total }`. `days` sunucunun sırasıyla (yeniden eskiye).
 */
export function buildNotesView(data, query = '') {
  if (!data || !Array.isArray(data.days)) return null
  const q = foldSearchText(String(query || '').trim())
  const match = (text) => !q || foldSearchText(text).includes(q)
  const problems = Array.isArray(data.problems) ? data.problems : []
  const from = data.from
  const days = data.days.map((d) => {
    const dayNote = d.day_note && has(d.day_note.text) && match(`${d.day_note.text} ${d.day_note.by_name || ''}`) ? d.day_note : null
    const items = (Array.isArray(d.items) ? d.items : []).filter((it) => (has(it.note) || has(it.skip_reason)) && match(itemText(it)))
    const opened = problems.filter((p) => p.day === d.date && match(problemText(p)))
    const resolved = problems.filter((p) => p.day !== d.date && p.resolved_day === d.date && match(problemText(p)))
    const count = (dayNote ? 1 : 0) + items.length + opened.length + resolved.length
    return {
      date: d.date, workday: d.workday !== false, non_workday_reason: d.non_workday_reason || null,
      holiday_name: d.holiday_name || null, deleted_span: d.deleted_span === true,
      dayNote, items, opened, resolved, count, empty: count === 0,
    }
  })
  // Aralıktan önce açılmış, hâlâ açık sorunlar (aralıkta çözülenler gün grubunda)
  const openBefore = problems.filter((p) => p.status === 'OPEN' && typeof p.day === 'string' && from && p.day < from && match(problemText(p)))
  const handovers = (Array.isArray(data.handovers) ? data.handovers : [])
    .filter((h) => has(h.note) && match(`${h.note} ${h.note_by_name || ''}`))
  const total = days.reduce((a, d) => a + d.count, 0) + openBefore.length + handovers.length
  return { openBefore, days, handovers, total }
}

/** Yanıt eski sunucudan mı (uç yok): 405 ya da kodsuz / genel 404 (takım bulunamadı değil). */
export function notesUnsupported(res) {
  if (!res || res.success) return false
  if (res.status === 405) return true
  return res.status === 404 && res.code !== 'TEAM_NOT_FOUND'
}
