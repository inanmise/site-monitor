import { describe, it, expect } from 'vitest'
import { readJavaTest, readJavaMain, javaStringTable } from './helpers/javaTable.js'
import {
  DATA_SENSITIVITIES, HNDL_REASONS, PRIORITY_WEIGHTS, priorityOf, rowPriority, sortByPriority, rankTeams, filterTeams,
  baselineOf, formatBaselineDay,
} from '../components/pqc/pqcPriorityModel.js'

// Kuantum paket G3: öncelik puanı — Java `PqcPriorityTest.TABLE` ile AYNI doğruluk tablosu (iki taraf ayrışamaz).
const TABLE = javaStringTable(readJavaTest('service/crypto/PqcPriorityTest.java'), 'TABLE')

describe('pqcPriorityModel — Java ikizi', () => {
  it('doğruluk tablosu', () => {
    expect(TABLE.length).toBeGreaterThan(10)
    for (const r of TABLE) {
      const reasons = r[1] === '-' ? [] : r[1].split('|')
      const res = priorityOf(r[0], reasons, r[2] === '-' ? null : r[2], r[3] === '-' ? null : Number(r[3]))
      expect(res.priority, r.join(',')).toBe(r[4] === '-' ? null : Number(r[4]))
      expect(res.band, r.join(',')).toBe(r[5] === '-' ? null : r[5])
      expect(res.hndl, r.join(',')).toBe(r[6] === '-' ? null : r[6] === 'true')
    }
  })

  it('sabitler Java ile aynı', () => {
    const prio = readJavaMain('service/crypto/PqcPriority.java')
    const num = (name) => Number(new RegExp(`${name} = ([0-9]+)`).exec(prio)[1])
    expect(PRIORITY_WEIGHTS.level).toEqual({ CRITICAL: num('L_CRITICAL'), RISK: num('L_RISK'), PARTIAL: num('L_PARTIAL') })
    expect(PRIORITY_WEIGHTS.sensitivity).toEqual({ PUBLIC: num('S_PUBLIC'), INTERNAL: num('S_INTERNAL'),
      CONFIDENTIAL: num('S_CONFIDENTIAL'), SECRET: num('S_SECRET'), UNKNOWN: num('S_UNKNOWN') })
    expect(PRIORITY_WEIGHTS.hndl).toBe(num('HNDL_BONUS'))
    const sens = readJavaMain('model/DataSensitivity.java')
    const values = /VALUES = List\.of\(([^)]+)\)/.exec(sens)[1].split(',').map((s) => s.trim())
    expect(DATA_SENSITIVITIES).toEqual(values)
    expect(HNDL_REASONS).toEqual(['NO_PQ_KEX', 'NO_TLS13'])
  })

  it('sunucu alanı varsa o kullanılır; eski sunucuda istemci hesaplar', () => {
    expect(rowPriority({ priority: 12, priority_band: 'P4', hndl: false, reasons: [] }).priority).toBe(12)
    expect(rowPriority({ level: 'RISK', reasons: ['NO_PQ_KEX'], data_sensitivity: 'SECRET', tier: 1 }).priority).toBe(95)
    const sorted = sortByPriority([
      { domain: 'a', level: 'CRITICAL', reasons: ['CHROME_P256_CA'], data_sensitivity: 'PUBLIC', tier: 1 },
      { domain: 'b', level: 'RISK', reasons: ['NO_PQ_KEX'], data_sensitivity: 'SECRET', tier: 1 },
    ])
    expect(sorted.map((r) => r.domain)).toEqual(['b', 'a'])
  })
})

describe('takım sıralaması', () => {
  const byTeam = [
    { team_id: 1, team_name: 'Alfa', score: 50, hndl_at_risk: 2 },
    { team_id: 2, team_name: 'Beta', score: 95, hndl_at_risk: 0 },
    { team_id: 3, team_name: 'Gama', score: null },
    { team_id: null, team_name: null, score: 80 },
  ]
  it('puana göre sıra, bilinmeyen sonda ve sırasız; değişim; hedefin altı', () => {
    const base = { status: 'ok', scores: { 1: 30, 2: 95, none: null } }
    const items = rankTeams(byTeam, base, 90)
    expect(items.map((i) => i.row.team_id)).toEqual([2, null, 1, 3])
    expect(items.map((i) => i.rank)).toEqual([1, 2, 3, null])
    expect(items[2]).toMatchObject({ delta: 20, deltaState: 'ok', below: true })
    expect(items[0]).toMatchObject({ delta: 0, below: false })
    expect(items[1]).toMatchObject({ delta: null, deltaState: 'none' })
    expect(items[3]).toMatchObject({ below: null, deltaState: 'none' })
    expect(filterTeams(items, 'improved').map((i) => i.row.team_id)).toEqual([1])
    expect(filterTeams(items, 'below').map((i) => i.row.team_id)).toEqual([null, 1])
  })
  it('okunamayan geçmiş "bilinmiyor", asla 0', () => {
    const items = rankTeams(byTeam, { status: 'unavailable' }, 90)
    expect(items.every((i) => i.delta === null)).toBe(true)
    expect(items[0].deltaState).toBe('unknown')
    expect(baselineOf(undefined, 1).state).toBe('unknown')
    expect(baselineOf({ status: 'none' }, 1).state).toBe('none')
    expect(filterTeams(items, 'improved')).toEqual([])
  })
})

describe('formatBaselineDay', () => {
  it('takvim günü okunur yazılır; bozuk değer null', () => {
    expect(formatBaselineDay('2026-11-12', 'tr')).toBe('12 Kasım 2026')
    expect(formatBaselineDay('2026-11-12', 'en')).toBe('12 November 2026')
    expect(formatBaselineDay('2026-01-01', 'tr')).toBe('1 Ocak 2026')
    for (const bad of [null, undefined, '', '2026-02-31', '2026-13-01', '12.11.2026', '2026-11-12T00:00:00Z', 20261112]) {
      expect(formatBaselineDay(bad, 'tr')).toBeNull()
    }
  })
})
