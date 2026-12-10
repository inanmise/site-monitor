import { describe, it, expect } from 'vitest'
import { dayProgressSummary, progressFraction, progressText } from '../components/oncallroutine/dayProgressModel.js'

/** Nöbet Rutinleri — ilerleme özeti tek kaynak (2026-12-10): sağ ray kartı ve tarih kartı aynı sayıları gösterir. */
const t = (k, ...a) => `${k}${a.length ? ':' + a.join(',') : ''}`
const work = (status = 'OPEN') => ({ workday: true, day: { status } })

describe('dayProgressSummary', () => {
  it('çözülen = yapılan + atlanan; yüzde aşağı yuvarlanır', () => {
    const s = dayProgressSummary(work(), { required: 7, done: 2, skipped: 1 })
    expect(s).toMatchObject({ state: 'open', resolved: 3, required: 7, pct: 42, off: null, completed: false })
    expect(progressText(s, t)).toBe('or.prog.text:3,7')
    expect(progressFraction(s)).toBe('3/7')
  })

  it('bilinmeyen zorunlu sayısı "—" — asla 0/0, durum asla yeşil değil', () => {
    const s = dayProgressSummary(work(), { required: null, done: 0, skipped: 0 })
    expect(Number.isNaN(s.required)).toBe(true)
    expect(s.state).toBe('unknown')
    expect(s.pct).toBeNull()
    expect(progressFraction(s)).toBe('—')
    expect(progressText(s, t)).toBe('or.prog.unknown')
  })

  it('zorunlu görev yok: metin "zorunlu görev yok", yüzde yok', () => {
    const s = dayProgressSummary(work(), { required: 0, done: 0, skipped: 0 })
    expect(s.pct).toBeNull()
    expect(progressText(s, t)).toBe('or.prog.noRequired')
  })

  it('iş günü değil: neden (tatil / hafta sonu / bilinmeyen)', () => {
    expect(dayProgressSummary({ workday: false, holiday_name: 'X', non_workday_reason: 'HOLIDAY' }, null).off).toBe('HOLIDAY')
    const we = dayProgressSummary({ workday: false, non_workday_reason: 'WEEKEND' }, { required: 0 })
    expect(we.off).toBe('WEEKEND')
    expect(progressText(we, t)).toBe('or.prog.weekend')
    expect(progressFraction(we)).toBe('—')
  })

  it('tamamlanmış gün: done / partial', () => {
    expect(dayProgressSummary(work('COMPLETED'), { required: 2, done: 2, skipped: 0 })).toMatchObject({ state: 'done', completed: true, pct: 100 })
    expect(dayProgressSummary(work('COMPLETED_PARTIAL'), { required: 2, done: 1, skipped: 1 }).state).toBe('partial')
  })
})
