import { describe, it, expect } from 'vitest'
import {
  allLink, barSegments, countdownTone, levelCounts, num, pctOf, reasonCounts, verdict, worstLevel, PQC_BAR,
} from '../components/pqc/pqcPageModel.js'
import { PQC_LEVELS, PQC_REASONS } from '../components/pqc/pqcModel.js'

/** Kuantum Geçişi sayfası saf modeli (paket D): bağlantılar tabloyla aynı süzgeci kurar, bilinmeyen asla yeşil değil. */
describe('pqcPageModel', () => {
  it('num: yalnız sonlu sayı', () => {
    expect(num(3)).toBe(3)
    expect(num(0)).toBe(0)
    expect(num(null)).toBeNull()
    expect(num('3')).toBeNull()
    expect(num(NaN)).toBeNull()
  })

  it('seviye / neden sayıları sunucunun sırasıyla; eksik anahtar null ("—")', () => {
    const rows = levelCounts({ levels: { CRITICAL: 2, READY: 5 } })
    expect(rows.map((r) => r.level)).toEqual(PQC_LEVELS)
    expect(rows[0].count).toBe(2)
    expect(rows[1].count).toBeNull()
    expect(reasonCounts({ reasons: { NO_TLS13: 1 } }).map((r) => r.code)).toEqual(PQC_REASONS)
    expect(Object.keys(PQC_BAR)).toEqual(PQC_LEVELS)
  })

  it('çubuk dilimleri: sıfırlar yok, küçük dilim kaybolmaz, toplam 0 → boş', () => {
    const s = barSegments({ levels: { CRITICAL: 1, RISK: 0, READY: 999 } })
    expect(s.map((x) => x.level)).toEqual(['CRITICAL', 'READY'])
    expect(s[0].pct).toBeGreaterThanOrEqual(0.8)
    expect(barSegments({ levels: { CRITICAL: 0 } })).toEqual([])
    expect(barSegments(null)).toEqual([])
  })

  it('oran aşağı yuvarlanır; %100 yalnız hepsiyse; bilinmeyen null', () => {
    expect(pctOf(1, 3)).toBe(33.3)
    expect(pctOf(2, 3)).toBe(66.6)
    expect(pctOf(999, 1000)).toBe(99.9)
    expect(pctOf(5, 5)).toBe(100)
    expect(pctOf(0, 0)).toBeNull()
    expect(pctOf(null, 4)).toBeNull()
  })

  it('geri sayım tonu', () => {
    expect(countdownTone(200)).toBe('neutral')
    expect(countdownTone(120)).toBe('warning')
    expect(countdownTone(30)).toBe('danger')
    expect(countdownTone(-3)).toBe('danger')
    expect(countdownTone(null)).toBe('neutral')
  })

  it('Tüm Sertifikalar bağlantısı: c_pq + c_team (takımsız __none__) + c_scope; her zaman c_sort=pqc', () => {
    expect(allLink({ level: 'CRITICAL', scope: 'mine' })).toEqual({ c_pq: 'CRITICAL', c_scope: 'mine', c_sort: 'pqc|asc' })
    expect(allLink({ level: 'RISK', teamId: 41, scope: 'all' })).toEqual({ c_pq: 'RISK', c_team: '41', c_scope: 'all', c_sort: 'pqc|asc' })
    expect(allLink({ teamless: true })).toEqual({ c_team: '__none__', c_scope: 'mine', c_sort: 'pqc|asc' })
    expect(allLink({ level: 'BOGUS' })).toEqual({ c_scope: 'mine', c_sort: 'pqc|asc' })
  })

  it('takımın en kötü seviyesi ve sayfa hükmü — bilinmeyen hazırdan önce gelir', () => {
    expect(worstLevel({ CRITICAL: 0, RISK: 2, READY: 3 })).toBe('RISK')
    expect(worstLevel({})).toBeNull()
    expect(verdict({ total: 3, levels: { CRITICAL: 1 } })).toBe('critical')
    expect(verdict({ total: 3, levels: { RISK: 1, UNKNOWN: 1 } })).toBe('risk')
    expect(verdict({ total: 3, levels: { UNKNOWN: 1, READY: 2 } })).toBe('unknown')
    expect(verdict({ total: 3, levels: { PARTIAL: 1, READY: 2 } })).toBe('partial')
    expect(verdict({ total: 3, levels: { READY: 3 } })).toBe('ready')
    expect(verdict({ total: 0, levels: {} })).toBe('empty')
    expect(verdict({ total: 2, levels: { NOT_APPLICABLE: 2 } })).toBe('uploaded')
    expect(verdict({ total: 3, levels: { NOT_APPLICABLE: 2, UNKNOWN: 1 } })).toBe('unknown')
    expect(verdict(null)).toBe('unknown')
  })
})

/** Paket D2 (2026-12-11): yenileme takvimi, günlük eğilim ve dışa aktarım satırları. */
describe('pqcPageModel — D2', async () => {
  const { expiryCalendar, trendPoints, trendDelta, exportSheets, TREND_LEVELS } = await import('../components/pqc/pqcPageModel.js')
  const { pqcOverview, pqcSeries } = await import('../../e2e/support/pqcMocks.js')
  const t = (k, ...a) => (a.length ? `${k}(${a.join(',')})` : k)

  it('expiryCalendar: alan yoksa null (eski sunucu); bozuk aylar atlanır; kural ayından önce / ay işaretli', () => {
    expect(expiryCalendar({})).toBeNull()
    expect(expiryCalendar({ critical_expiry: 'x' })).toBeNull()
    const cal = expiryCalendar({ deadline: '2027-03-15', critical_expiry: {
      before_deadline: 2, after_deadline: 1, unknown: null, months_truncated: true,
      months: [{ month: '2027-02', count: 2 }, { month: '2027-03', count: 1 }, { month: '2027-04', count: 3 },
        { month: 'bozuk', count: 1 }, { month: '2027-05', count: 'x' }, null] } })
    expect(cal.months.map((m) => m.month)).toEqual(['2027-02', '2027-03', '2027-04'])
    expect(cal.months.map((m) => m.before)).toEqual([true, false, false])
    expect(cal.months.map((m) => m.deadlineMonth)).toEqual([false, true, false])
    expect(cal.max).toBe(3)
    expect(cal.unknown).toBeNull()
    expect(cal.truncated).toBe(true)
  })

  it('expiryCalendar: kural ayı sunucunun önce / sonra sayısıyla ikiye bölünür; eski sunucuda ay karşılaştırması', () => {
    const cal = expiryCalendar({ deadline: '2027-03-15', critical_expiry: { months: [
      { month: '2027-02', count: 2, before: 2 }, { month: '2027-03', count: 5, before: 3 }, { month: '2027-04', count: 1, before: 0 },
      { month: '2027-05', count: 2, before: 9 }] } })
    expect(cal.months.map((m) => [m.beforeCount, m.afterCount])).toEqual([[2, 0], [3, 2], [0, 1], [2, 0]])
    expect(cal.months.map((m) => m.before)).toEqual([true, false, false, true])
    const old = expiryCalendar({ deadline: '2027-03-15', critical_expiry: { months: [
      { month: '2027-02', count: 2 }, { month: '2027-03', count: 4 }] } })
    expect(old.months.map((m) => [m.beforeCount, m.afterCount])).toEqual([[2, 0], [0, 4]])
  })

  it('istanbulDay: dilimsiz damga UTC, İstanbul gününe çevrilir; yalnız tarih aynı; boş / bozuk güvenli', async () => {
    const { istanbulDay } = await import('../components/pqc/pqcPageModel.js')
    expect(istanbulDay('2027-03-14T21:30:00')).toBe('2027-03-15')
    expect(istanbulDay('2027-03-14T21:30:00Z')).toBe('2027-03-15')
    expect(istanbulDay('2027-03-14T20:59:59+00:00')).toBe('2027-03-14')
    expect(istanbulDay('2027-03-14')).toBe('2027-03-14')
    expect(istanbulDay(null)).toBe('')
    expect(istanbulDay('bozuk-deger')).toBe('bozuk-dege')
  })

  it('paket H: istanbulDay doğruluk tablosu — bölge yalnız sonda okunur (±HH:MM, ±HHMM, Z)', async () => {
    const { istanbulDay } = await import('../components/pqc/pqcPageModel.js')
    const TABLE = [
      ['2027-03-14T21:30:00+00:00', '2027-03-15'],   // eski ifade "+00:00"ı tanımazdı → 14 (yanlış)
      ['2027-03-14T23:30:00+0000', '2027-03-15'],
      ['2027-03-15T01:00:00+03:00', '2027-03-15'],
      ['2027-03-14T22:00:00-02:00', '2027-03-15'],
      ['2027-03-14T20:59:59.999Z', '2027-03-14'],
      ['2027-03-14T21:00:00z', '2027-03-15'],
      ['2027-03-14T12:00:00', '2027-03-14'],
      ['2027-12-31T21:00:00', '2028-01-01'],
      ['2027-03-14', '2027-03-14'],
      ['', ''],
    ]
    for (const [raw, want] of TABLE) expect(istanbulDay(raw), raw).toBe(want)
  })

  it('trendPoints / trendDelta: eksik sayı 0, ACTION = kritik + riskli; < 2 nokta değişim yok', () => {
    expect(trendPoints(null)).toEqual([])
    const pts = trendPoints({ points: [{ day: '2026-12-01', CRITICAL: 5, RISK: 10 }, { day: 7 }, { day: '2026-12-02', CRITICAL: 3, RISK: 8, READY: 'x' }] })
    expect(pts).toHaveLength(2)
    expect(pts[1]).toMatchObject({ CRITICAL: 3, RISK: 8, READY: 0, ACTION: 11 })
    expect(Object.keys(pts[0]).filter((k) => TREND_LEVELS.includes(k))).toEqual(TREND_LEVELS)
    expect(trendDelta(pts)).toBe(-4)
    expect(trendDelta(pts.slice(0, 1))).toBeNull()
    const s = trendPoints(pqcSeries(30))
    expect(s).toHaveLength(30)
    expect(trendDelta(s)).toBeLessThan(0)
  })

  it('exportSheets: özet, takım, eylem ve takvim satırları; bilinmeyen boş hücre, ham kod yok', () => {
    const sh = exportSheets(pqcOverview({ tls13: { yes: 32, no: 5 } }), t)
    expect(sh.summary[0]).toEqual(['pqp.x.field', 'pqp.x.value'])
    expect(sh.summary).toContainEqual(['pqp.x.deadline', '2027-03-15'])
    expect(sh.summary).toContainEqual(['pqc.level.CRITICAL', 3])
    expect(sh.summary).toContainEqual(['pqp.x.tls13Unknown', ''])
    expect(sh.teams[0].at(-1)).toBe('pqp.colTotal')
    expect(sh.teams.at(-1)[0]).toBe('pqp.teamNone')
    expect(sh.actions).toHaveLength(3)
    expect(sh.actions[1]).toEqual([expect.stringContaining('kurumsal-musteri'), 443, 'pqc.level.CRITICAL',
      'pqc.reason.CHROME_P256_CA; pqc.reason.LEAF_P256', expect.stringContaining('Dijital Kanallar'), 1,
      'Kurumsal Örnek ECC CA', '2027-04-10', 'X25519MLKEM768', 'pqp.x.yes'])
    expect(sh.actions[2][9]).toBe('pqp.x.no')
    expect(sh.calendar).toEqual([['pqp.x.month', 'pqp.x.criticalCount'], ['2027-01', 1], ['2027-02', 1], ['2027-04', 1]])
    expect(sh.actionsTruncated).toBe(true)
    const bare = exportSheets({ top: [{ domain: 'a', level: 'WHAT', reasons: ['BOGUS'] }] }, t)
    // Paket H: bilinmeyen neden kodu sessizce düşmez, tek genel cümle olur (ham kod yok)
    expect(bare.actions[1]).toEqual(['a', '', '', 'pqc.reasonUnknown', 'pqp.teamNone', '', '', '', '', ''])
    expect(bare.calendar).toHaveLength(1)
  })
})
