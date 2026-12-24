import { describe, it, expect, beforeEach } from 'vitest'
import {
  IST_OFFSET_MS, MONTHLY_TREND_MONTHS, MONTH_PICKER_MONTHS, TREND_MODES, istanbulDayOf, istanbulMonthOf, isMonthKey, shiftMonth,
  monthKeys, monthBounds, monthlyWindow, monthlySeries, selectedMonthOf, toggleMonthFilter, monthLabel,
  ANALYSIS_OPEN_KEY, TREND_MODE_KEY, readAnalysisOpen, writeAnalysisOpen, readTrendMode, writeTrendMode,
  FILTER_DEFAULTS, toggleDayFilter, istanbulDayToUtcIso, serverParams, localDayToUtcIso,
} from '../components/incidenthistory/incidentHistoryModel.js'

/**
 * Aylık trend + ay süzgeci (2026-12-24, "Olay geçmişi görünürlük"). İstanbul sabit UTC+3 — tarayıcının saat dilimi sonucu
 * değiştirmemeli (testler UTC'de koşar; sınır anları UTC 21:00 civarında seçildi).
 */
const at = (iso) => Date.parse(iso)

describe('İstanbul günü / ayı', () => {
  it('UTC 21:00 sınırı: İstanbul ertesi güne geçer', () => {
    expect(IST_OFFSET_MS).toBe(3 * 3600000)
    expect(istanbulDayOf(at('2026-11-30T20:59:59Z'))).toBe('2026-11-30')
    expect(istanbulDayOf(at('2026-11-30T21:00:00Z'))).toBe('2026-12-01')
    expect(istanbulMonthOf(at('2026-11-30T21:00:00Z'))).toBe('2026-12')
    expect(istanbulMonthOf(at('2026-12-31T21:30:00Z'))).toBe('2027-01')
  })
  it('geçersiz an → null', () => {
    expect(istanbulDayOf(NaN)).toBeNull()
    expect(istanbulMonthOf('x')).toBeNull()
  })
})

describe('ay anahtarları', () => {
  it('isMonthKey yalnız yyyy-MM ve 01–12', () => {
    expect(isMonthKey('2026-01')).toBe(true)
    expect(isMonthKey('2026-12')).toBe(true)
    expect(isMonthKey('2026-13')).toBe(false)
    expect(isMonthKey('2026-00')).toBe(false)
    expect(isMonthKey('2026-1')).toBe(false)
    expect(isMonthKey('')).toBe(false)
    expect(isMonthKey(null)).toBe(false)
  })
  it('shiftMonth yıl sınırını tamsayıyla geçer', () => {
    expect(shiftMonth('2026-01', -1)).toBe('2025-12')
    expect(shiftMonth('2026-12', 1)).toBe('2027-01')
    expect(shiftMonth('2026-03', -14)).toBe('2025-01')
    expect(shiftMonth('2026-03', 0)).toBe('2026-03')
    expect(shiftMonth('bozuk', 1)).toBeNull()
    expect(shiftMonth('2026-03', 1.5)).toBeNull()
  })
  it('monthKeys eskiden yeniye, son öğe bu (İstanbul) ay', () => {
    const now = at('2026-12-31T21:30:00Z')   // İstanbul'da 2027-01-01
    expect(monthKeys(3, now)).toEqual(['2026-11', '2026-12', '2027-01'])
    expect(monthKeys(MONTHLY_TREND_MONTHS, now)).toHaveLength(12)
    expect(monthKeys(MONTH_PICKER_MONTHS, now)[0]).toBe('2025-02')
    expect(monthKeys(0, now)).toEqual([])
  })
})

describe('ay sınırları ve pencere', () => {
  it('ayın ilk ve son günü (artık yıl dahil)', () => {
    expect(monthBounds('2026-02')).toEqual({ since: '2026-02-01', until: '2026-02-28' })
    expect(monthBounds('2028-02')).toEqual({ since: '2028-02-01', until: '2028-02-29' })
    expect(monthBounds('2026-04')).toEqual({ since: '2026-04-01', until: '2026-04-30' })
    expect(monthBounds('2026-12')).toEqual({ since: '2026-12-01', until: '2026-12-31' })
    expect(monthBounds('2026-13')).toBeNull()
  })
  it('aylık pencere: en eski ayın 1\'i → bugün (İstanbul)', () => {
    expect(monthlyWindow(12, at('2026-11-30T21:00:00Z'))).toEqual({ since: '2026-01-01', until: '2026-12-01' })
    expect(monthlyWindow(3, at('2026-05-15T08:00:00Z'))).toEqual({ since: '2026-03-01', until: '2026-05-15' })
    expect(monthlyWindow(0, at('2026-05-15T08:00:00Z'))).toBeNull()
  })
})

describe('monthlySeries — günlük satırları İstanbul ayına katlar', () => {
  const now = at('2026-12-10T12:00:00Z')
  it('ay başına toplam ve önem kırılımı; olaysız ay 0; pencere dışı yok sayılır', () => {
    const daily = [
      { day: '2026-12-01', count: 2, critical: 1, high: 1, medium: 0, low: 0 },
      { day: '2026-12-09', count: 3, critical: 0, high: 1, medium: 1, low: 1 },
      { day: '2026-11-30', count: 1, critical: 1 },
      { day: '2025-01-15', count: 9, critical: 9 },   // 12 aylık pencerenin dışında
      { day: 'bozuk', count: 5 },
    ]
    const s = monthlySeries(daily, 12, now)
    expect(s).toHaveLength(12)
    expect(s[0].month).toBe('2026-01')
    expect(s.at(-1)).toEqual({ month: '2026-12', count: 5, critical: 1, high: 2, medium: 1, low: 1 })
    expect(s.at(-2)).toEqual({ month: '2026-11', count: 1, critical: 1, high: 0, medium: 0, low: 0 })
    expect(s[0]).toEqual({ month: '2026-01', count: 0, critical: 0, high: 0, medium: 0, low: 0 })
    expect(s.reduce((a, r) => a + r.count, 0)).toBe(6)
  })
  it('boş / bozuk girdi → tüm aylar 0 (dizi değil girdi atılmaz)', () => {
    expect(monthlySeries(null, 3, now).map((r) => r.count)).toEqual([0, 0, 0])
    expect(monthlySeries('x', 2, now)).toHaveLength(2)
  })
})

describe('ay süzgeci', () => {
  const base = { ...FILTER_DEFAULTS, severity: 'HIGH' }
  it('ay seçmek tam ayı süzer, öteki süzgeçleri korur, hazır aralığı düşürür', () => {
    const f = toggleMonthFilter({ ...base, _preset: 'last7d', since: '2026-12-03', until: '2026-12-10' }, '2026-02')
    expect(f).toMatchObject({ since: '2026-02-01', until: '2026-02-28', severity: 'HIGH' })
    expect(f._preset).toBeUndefined()
    expect(selectedMonthOf(f)).toBe('2026-02')
  })
  it('aynı aya yeniden tıklamak temizler; boş seçim seçili ayı temizler', () => {
    const on = toggleMonthFilter(base, '2026-11')
    const off = toggleMonthFilter(on, '2026-11')
    expect(off).toMatchObject({ since: '', until: '', severity: 'HIGH' })
    expect(selectedMonthOf(off)).toBeNull()
    expect(toggleMonthFilter(on, '')).toMatchObject({ since: '', until: '' })
  })
  it('başka aya geçmek yeni ayı süzer', () => {
    const on = toggleMonthFilter(base, '2026-11')
    expect(toggleMonthFilter(on, '2026-10')).toMatchObject({ since: '2026-10-01', until: '2026-10-31' })
  })
  it('tam ay olmayan aralık seçili ay değildir; boş seçim onu bozmaz', () => {
    const partial = { ...base, since: '2026-11-01', until: '2026-11-15' }
    expect(selectedMonthOf(partial)).toBeNull()
    expect(toggleMonthFilter(partial, '')).toBe(partial)
    const day = toggleDayFilter(base, '2026-11-05')
    expect(selectedMonthOf(day)).toBeNull()
  })
  it('geçersiz ay → değişiklik yok', () => {
    expect(toggleMonthFilter(base, '2026-13')).toBe(base)
  })
})

describe('İstanbul gün sınırı → UTC (inceleme 2026-12-24)', () => {
  it('günün başı önceki gün 21:00Z, sonu aynı gün 20:59:59Z; ay ve yıl sınırı', () => {
    expect(istanbulDayToUtcIso('2026-11-01', false)).toBe('2026-10-31T21:00:00')
    expect(istanbulDayToUtcIso('2026-11-30', true)).toBe('2026-11-30T20:59:59')
    expect(istanbulDayToUtcIso('2027-01-01', false)).toBe('2026-12-31T21:00:00')
    expect(istanbulDayToUtcIso('2028-02-29', true)).toBe('2028-02-29T20:59:59')
  })

  it('boş / bozuk gün → undefined', () => {
    expect(istanbulDayToUtcIso('', false)).toBeUndefined()
    expect(istanbulDayToUtcIso(null, true)).toBeUndefined()
    expect(istanbulDayToUtcIso('2026-11', false)).toBeUndefined()
    expect(istanbulDayToUtcIso('x', true)).toBeUndefined()
  })

  it('seçili ay İstanbul sınırlarıyla istenir (çubukla aynı küme); gün aralığı bugünkü kuralla kalır', () => {
    const month = toggleMonthFilter({ ...FILTER_DEFAULTS }, '2026-11')
    const p = serverParams(month)
    expect(p.since).toBe('2026-10-31T21:00:00')
    expect(p.until).toBe('2026-11-30T20:59:59')
    // Tam ay olmayan aralık: tarayıcı yerel günü (testler UTC'de — yerel = UTC)
    const range = serverParams({ ...FILTER_DEFAULTS, since: '2026-11-02', until: '2026-11-05' })
    expect(range.since).toBe(localDayToUtcIso('2026-11-02', false))
    expect(range.until).toBe(localDayToUtcIso('2026-11-05', true))
    expect(range.since).toBe('2026-11-02T00:00:00')
  })
})

describe('ay etiketi', () => {
  it('kısa ve uzun biçim, yerel ayarla; saat diliminden bağımsız', () => {
    expect(monthLabel('2026-11', 'en-GB', { long: true })).toBe('November 2026')
    expect(monthLabel('2026-11', 'tr-TR', { long: true })).toBe('Kasım 2026')
    expect(monthLabel('2026-01', 'en-GB')).toMatch(/Jan/)
    expect(monthLabel('bozuk', 'tr-TR')).toBe('bozuk')
  })
})

describe('görünürlük tercihleri (tarayıcıda)', () => {
  beforeEach(() => { localStorage.removeItem(ANALYSIS_OPEN_KEY); localStorage.removeItem(TREND_MODE_KEY) })
  it('döküm varsayılan AÇIK, kapatma hatırlanır', () => {
    expect(readAnalysisOpen()).toBe(true)
    writeAnalysisOpen(false)
    expect(localStorage.getItem(ANALYSIS_OPEN_KEY)).toBe('0')
    expect(readAnalysisOpen()).toBe(false)
    writeAnalysisOpen(true)
    expect(readAnalysisOpen()).toBe(true)
  })
  it('trend kipi varsayılan günlük, tanınmayan değer günlük', () => {
    expect(TREND_MODES).toEqual(['daily', 'monthly'])
    expect(readTrendMode()).toBe('daily')
    writeTrendMode('monthly')
    expect(readTrendMode()).toBe('monthly')
    localStorage.setItem(TREND_MODE_KEY, 'weekly')
    expect(readTrendMode()).toBe('daily')
    writeTrendMode('x')
    expect(localStorage.getItem(TREND_MODE_KEY)).toBe('daily')
  })
  it('depolama kapalıysa (getItem atar) varsayılanlar', () => {
    const orig = Storage.prototype.getItem
    Storage.prototype.getItem = () => { throw new Error('blocked') }
    try {
      expect(readAnalysisOpen()).toBe(true)
      expect(readTrendMode()).toBe('daily')
    } finally {
      Storage.prototype.getItem = orig
    }
  })
})
