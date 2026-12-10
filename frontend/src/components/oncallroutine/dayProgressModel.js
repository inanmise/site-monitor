/**
 * Nöbet Rutinleri — günün ilerleme özeti: TEK kaynak (2026-12-10). Sağ raydaki ilerleme kartı (`DayProgress`) ve tarih
 * kartının üstündeki kısa özet (`DateProgress`) aynı sayıları ve aynı metni buradan alır.
 *
 * Kurallar: çözülen = yapılan + atlanan; bilinmeyen zorunlu sayısı "—"dır, asla 0/0 değil; iş günü olmayan gün nedenini
 * söyler (tatil / hafta sonu); bilinmeyen asla yeşil değil (durum `progressState`).
 */
import { progressPct, progressState } from './routineModel.js'
import { nonWorkdayKind } from './routineDates.js'

/**
 * Özet: `{ state, pct, resolved, required (bilinmiyorsa NaN), off ('HOLIDAY' | 'WEEKEND' | 'OFF' | null), completed }`.
 * `off`: sayfa iş günü değil — `OFF` gerekçesi bilinmeyen iş günü dışı.
 */
export function dayProgressSummary(sheet, progress) {
  const state = progressState(sheet, progress)
  const pct = progressPct(progress)
  const resolved = Number(progress?.done || 0) + Number(progress?.skipped || 0)
  // Number(null) = 0 tuzağı: bilinmeyen zorunlu sayısı NaN kalır ("—")
  const required = progress?.required == null ? NaN : Number(progress.required)
  const off = sheet?.workday === false ? (nonWorkdayKind(sheet) || 'OFF') : null
  return { state, pct, resolved, required, off, completed: state === 'done' || state === 'partial' }
}

/** İş günü olmayan günün kısa metni. */
export function offText(off, t) {
  if (off === 'HOLIDAY') return t('or.prog.holiday')
  if (off === 'WEEKEND') return t('or.prog.weekend')
  return t('or.prog.notWorkday')
}

/** İlerleme cümlesi ("3 / 11 tamamlandı", "zorunlu görev yok", nedenli iş günü dışı ya da "bilinmiyor"). */
export function progressText(sum, t) {
  if (Number.isFinite(sum.required) && sum.required > 0) return t('or.prog.text', sum.resolved, sum.required)
  if (sum.off) return offText(sum.off, t)
  return Number.isFinite(sum.required) ? t('or.prog.noRequired') : t('or.prog.unknown')
}

/** Kısa sayı ("3/11"); bilinmiyorsa ya da iş günü değilse "—". */
export function progressFraction(sum) {
  return !sum.off && Number.isFinite(sum.required) ? `${sum.resolved}/${sum.required}` : '—'
}
