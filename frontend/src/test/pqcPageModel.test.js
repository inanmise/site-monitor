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
