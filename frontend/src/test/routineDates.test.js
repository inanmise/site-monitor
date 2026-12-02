import { describe, it, expect } from 'vitest'
import {
  NON_WORKDAY_REASONS, calendarKeyTarget, clampDate, holidayButWorking, holidayNameOf, isMonth, longDate, monthGrid, monthLength,
  monthOf, monthRange, monthShortUpper, monthTitle, nonWorkdayKind, relativeDay, sameDayInMonth, shiftMonth, weekRangeText,
} from '../components/oncallroutine/routineDates.js'

/**
 * Nöbet Rutinleri tarih yardımcıları (2026-12-03): iş günü olmayan günün türü (sunucu gerekçesi önce, eski sunucuda tatil
 * adı), göreli gün, ay ızgarası (Pazartesi başlar, ay dışı boş), takvim klavye hedefleri, okunur tarih / hafta aralığı.
 */
describe('nonWorkdayKind / holidayButWorking', () => {
  const TABLE = [
    [{ workday: false, non_workday_reason: 'HOLIDAY', holiday_name: 'Cumhuriyet Bayramı' }, 'HOLIDAY', false],
    [{ workday: false, non_workday_reason: 'WEEKEND', holiday_name: 'Pazar Bayramı' }, 'WEEKEND', false],
    [{ workday: false, non_workday_reason: 'WEEKEND', holiday_name: null }, 'WEEKEND', false],
    // eski sunucu: gerekçe yok → tatil adı varsa HOLIDAY, yoksa WEEKEND
    [{ workday: false, holiday_name: 'Zafer Bayramı' }, 'HOLIDAY', false],
    [{ workday: false, holiday_name: '  ' }, 'WEEKEND', false],
    [{ workday: false, non_workday_reason: 'UNKNOWN', holiday_name: null }, 'WEEKEND', false],
    // iş günü: tür yok; tatil adı varsa "tatil ama rutin sürüyor"
    [{ workday: true, holiday_name: 'Cumhuriyet Bayramı' }, null, true],
    [{ workday: true, holiday_name: null }, null, false],
    // bilinmeyen (workday alanı yok) → tür yok
    [{ holiday_name: 'X' }, null, false],
    [null, null, false],
  ]
  it('tablo', () => {
    for (const [row, kind, working] of TABLE) {
      expect(nonWorkdayKind(row), JSON.stringify(row)).toBe(kind)
      expect(holidayButWorking(row), JSON.stringify(row)).toBe(working)
    }
    expect(NON_WORKDAY_REASONS).toEqual(['HOLIDAY', 'WEEKEND'])
    expect(holidayNameOf({ holiday_name: '  Ramazan Bayramı ' })).toBe('Ramazan Bayramı')
    expect(holidayNameOf({ holiday_name: 5 })).toBeNull()
  })
})

describe('relativeDay', () => {
  it('bugün / dün / yarın / N gün önce / sonra; okunamazsa null', () => {
    expect(relativeDay('2026-11-26', '2026-11-26')).toEqual({ key: 'today', n: 0 })
    expect(relativeDay('2026-11-25', '2026-11-26')).toEqual({ key: 'yesterday', n: 1 })
    expect(relativeDay('2026-11-27', '2026-11-26')).toEqual({ key: 'tomorrow', n: 1 })
    expect(relativeDay('2026-10-29', '2026-11-26')).toEqual({ key: 'ago', n: 28 })
    expect(relativeDay('2026-12-06', '2026-11-26')).toEqual({ key: 'ahead', n: 10 })
    expect(relativeDay('bozuk', '2026-11-26')).toBeNull()
  })
})

describe('ay yardımcıları', () => {
  it('isMonth / monthOf / shiftMonth / monthLength / monthRange', () => {
    expect(isMonth('2026-11')).toBe(true)
    expect(isMonth('2026-13')).toBe(false)
    expect(monthOf('2026-11-26')).toBe('2026-11')
    expect(monthOf('x')).toBeNull()
    expect(shiftMonth('2026-11', 1)).toBe('2026-12')
    expect(shiftMonth('2026-12', 1)).toBe('2027-01')
    expect(shiftMonth('2026-01', -1)).toBe('2025-12')
    expect(shiftMonth('2026-03', -14)).toBe('2025-01')
    expect(monthLength('2028-02')).toBe(29)
    expect(monthLength('2026-02')).toBe(28)
    expect(monthRange('2026-11')).toEqual({ from: '2026-11-01', to: '2026-11-30' })
    expect(monthRange('bozuk')).toBeNull()
  })

  it('monthGrid: Pazartesi başlar, ay dışı boş, 4–6 hafta', () => {
    const nov = monthGrid('2026-11')            // 1 Kasım 2026 Pazar
    expect(nov[0]).toEqual([null, null, null, null, null, null, '2026-11-01'])
    expect(nov.flat().filter(Boolean)).toHaveLength(30)
    expect(nov).toHaveLength(6)
    expect(nov[5]).toEqual(['2026-11-30', null, null, null, null, null, null])
    const feb = monthGrid('2027-02')            // 1 Şubat 2027 Pazartesi, 28 gün → tam 4 hafta
    expect(feb).toHaveLength(4)
    expect(feb[0][0]).toBe('2027-02-01')
    expect(monthGrid('x')).toEqual([])
  })

  it('sameDayInMonth / clampDate', () => {
    expect(sameDayInMonth('2026-01-31', 1)).toBe('2026-02-28')
    expect(sameDayInMonth('2026-03-15', -1)).toBe('2026-02-15')
    expect(clampDate('2026-12-05', '2026-11-26')).toBe('2026-11-26')
    expect(clampDate('2026-11-20', '2026-11-26')).toBe('2026-11-20')
    expect(clampDate('2026-11-20', null)).toBe('2026-11-20')
  })

  it('calendarKeyTarget: ok tuşları, Home / End, PageUp / PageDown; başka tuş null', () => {
    const d = '2026-11-26' // Perşembe
    expect(calendarKeyTarget('ArrowLeft', d)).toBe('2026-11-25')
    expect(calendarKeyTarget('ArrowRight', d)).toBe('2026-11-27')
    expect(calendarKeyTarget('ArrowUp', d)).toBe('2026-11-19')
    expect(calendarKeyTarget('ArrowDown', d)).toBe('2026-12-03')
    expect(calendarKeyTarget('Home', d)).toBe('2026-11-23')
    expect(calendarKeyTarget('End', d)).toBe('2026-11-29')
    expect(calendarKeyTarget('PageUp', d)).toBe('2026-10-26')
    expect(calendarKeyTarget('PageDown', '2026-01-31')).toBe('2026-02-28')
    expect(calendarKeyTarget('Enter', d)).toBeNull()
    expect(calendarKeyTarget('ArrowLeft', 'bozuk')).toBeNull()
  })
})

describe('biçimler (tarayıcı saat diliminden bağımsız)', () => {
  it('longDate / monthTitle / monthShortUpper — TR ve EN', () => {
    expect(longDate('2026-11-26', 'tr-TR')).toBe('26 Kasım 2026')
    expect(longDate('2026-11-26', 'en-GB')).toBe('26 November 2026')
    expect(monthTitle('2026-10', 'tr-TR').toLocaleLowerCase('tr-TR')).toBe('ekim 2026')
    expect(monthTitle('2026-10', 'en-GB')).toBe('October 2026')
    expect(monthShortUpper('2026-11-26', 'tr-TR')).toBe('KAS')
    // Türkçe büyük harf kuralı: i → İ
    expect(monthShortUpper('2026-10-29', 'tr-TR')).toBe('EKİ')
    expect(monthShortUpper('2026-08-30', 'tr-TR')).toBe('AĞU')
    expect(monthShortUpper('2026-11-26', 'en-GB')).toBe('NOV')
    expect(longDate('bozuk', 'tr-TR')).toBe('bozuk')
  })

  it('weekRangeText: aynı ay, ay değişimi, yıl değişimi', () => {
    expect(weekRangeText('2026-11-23', '2026-11-29', 'tr-TR')).toBe('23–29 Kasım 2026')
    expect(weekRangeText('2026-10-26', '2026-11-01', 'tr-TR')).toBe('26 Ekim – 1 Kasım 2026')
    expect(weekRangeText('2026-12-28', '2027-01-03', 'tr-TR')).toBe('28 Aralık 2026 – 3 Ocak 2027')
    expect(weekRangeText('2026-11-23', '2026-11-29', 'en-GB')).toBe('23–29 November 2026')
    expect(weekRangeText(null, '2026-11-29', 'tr-TR')).toBe('')
  })
})
