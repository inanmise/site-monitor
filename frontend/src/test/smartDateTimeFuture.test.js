import { describe, it, expect } from 'vitest'
import { futurePresetsFor, liveReady, parseTyped } from '../utils/smartDateTime.js'

/**
 * Akıllı tarih alanının İLERİ kipi (`presetMode="future"`, Hatırlatmalar 2026-12-11). Olay kaydı kipi (varsayılan) DEĞİŞMEZ:
 * "yarın" orada okunamaz kalır, yılsız gün en yakın (geçmiş) yıla düşer. İleri kipte "yarın" tanınır, yılsız gün geçtiyse
 * gelecek yıla kurulur; hazır seçenekler ileri tarihleri önerir, geçmişte kalanı seçilemez.
 */
const NOW = new Date(2026, 11, 11, 10, 30)   // 11 Aralık 2026 Perşembe 10:30 (yerel)

describe('parseTyped — ileri kip', () => {
  it('"yarın" yalnız ileri kipte okunur', () => {
    expect(parseTyped('yarın 09:15', { now: NOW }).error).toBe(true)
    const r = parseTyped('yarın 09:15', { now: NOW, future: true })
    expect(r.complete).toBe(true)
    expect([r.date.getDate(), r.date.getHours(), r.date.getMinutes()]).toEqual([12, 9, 15])
    expect(parseTyped('tomorrow', { now: NOW, future: true }).date.getDate()).toBe(12)
  })
  it('yılsız gün: olay kipinde en yakın (geçmiş) yıl, ileri kipte geçtiyse gelecek yıl', () => {
    expect(parseTyped('01.03', { now: NOW }).date.getFullYear()).toBe(2026)
    expect(parseTyped('01.03', { now: NOW, future: true }).date.getFullYear()).toBe(2027)
    expect(parseTyped('20.12', { now: NOW, future: true }).date.getFullYear()).toBe(2026)
    expect(parseTyped('11.12', { now: NOW, future: true }).date.getFullYear()).toBe(2026)   // bugün de olur
  })
  it('liveReady: "yarın 14:30" ileri kipte anında kaydedilebilir', () => {
    expect(liveReady('yarın 14:30', { future: true })).toBe(true)
    expect(liveReady('yarın 14:30')).toBe(false)
  })
})

describe('futurePresetsFor', () => {
  it('bu akşam, yarın sabah / akşam, gelecek hafta (pazartesi), gelecek ay; geçmişte kalan seçilemez', () => {
    const p = futurePresetsFor({ now: NOW })
    expect(p.map((x) => x.key)).toEqual(['tonight', 'tomorrowMorning', 'tomorrowEvening', 'nextWeek', 'nextMonth'])
    const byKey = Object.fromEntries(p.map((x) => [x.key, x]))
    expect(byKey.tonight.at.getHours()).toBe(18)
    expect(byKey.tonight.disabled).toBe(false)
    expect(byKey.nextWeek.at.getDay()).toBe(1)
    expect(byKey.nextWeek.at.getDate()).toBe(14)
    expect([byKey.nextMonth.at.getMonth(), byKey.nextMonth.at.getDate()]).toEqual([0, 11])
    const late = futurePresetsFor({ now: new Date(2026, 11, 11, 19, 0) })
    expect(late.find((x) => x.key === 'tonight')).toMatchObject({ disabled: true, past: true })
  })
  it('31 Ocak + 1 ay → şubatın son günü; pazartesi günü "gelecek hafta" bir sonraki pazartesi', () => {
    const p = futurePresetsFor({ now: new Date(2027, 0, 31, 8, 0) })
    expect([p[4].at.getMonth(), p[4].at.getDate()]).toEqual([1, 28])
    const mon = futurePresetsFor({ now: new Date(2026, 11, 14, 8, 0) })
    expect(mon[3].at.getDate()).toBe(21)
  })
})
