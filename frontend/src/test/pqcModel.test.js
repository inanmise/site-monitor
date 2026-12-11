import { describe, it, expect } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'
import {
  CARD_LEVELS, PQC_LEVELS, PQC_REASONS, PQC_TONE, isPqcLevel, pqcFilterOptions, pqcOfRow, pqcRank, showOnCard,
} from '../components/pqc/pqcModel.js'
import { EMPTY_FILTERS, URL_KEYS, csvColumnsFor, defaultCols, filtersFromUrl, toQuery } from '../components/certtable/certTableModel.js'

/**
 * Kuantum geçişi hazırlığı sunum modeli (2026-12-11, paket C): seviye SUNUCUDA (`PqcReadiness`) hesaplanır; burada
 * yalnız sıra, ton, kart kuralı ve süzgeç. Seviye / neden listeleri Java kaynağıyla birebir aynı olmalı.
 */
const JAVA = path.resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/service/crypto/PqcReadiness.java')
const javaList = (src, name) => {
  const m = src.match(new RegExp(`List<String> ${name} = List\\.of\\(([^)]*)\\)`))
  expect(m, name).toBeTruthy()
  return m[1].split(',').map((s) => s.trim()).filter(Boolean)
}
const javaConst = (src, id) => src.match(new RegExp(`String ${id} = "([A-Z0-9_]+)"`))[1]

describe('pqcModel ↔ PqcReadiness.java', () => {
  it('seviye ve neden listeleri Java ile aynı sırada', () => {
    const src = fs.readFileSync(JAVA, 'utf8')
    expect(javaList(src, 'LEVELS').map((id) => javaConst(src, id))).toEqual(PQC_LEVELS)
    expect(javaList(src, 'REASONS').map((id) => javaConst(src, id))).toEqual(PQC_REASONS)
  })

  it('her seviye / neden için TR + EN metni var', () => {
    for (const dict of [TR, EN]) {
      for (const l of PQC_LEVELS) {
        for (const k of [`pqc.short.${l}`, `pqc.level.${l}`, `pqc.desc.${l}`]) expect(dict[k], k).toBeTruthy()
      }
      for (const r of PQC_REASONS) expect(dict[`pqc.reason.${r}`], r).toBeTruthy()
    }
  })
})

describe('pqcModel', () => {
  it('satır özeti: tanınmayan seviye → null; bilinmeyen neden düşer', () => {
    expect(pqcOfRow({})).toBeNull()
    expect(pqcOfRow({ pqc_level: 'BOGUS' })).toBeNull()
    expect(pqcOfRow({ pqc_level: 'RISK', pqc_reasons: ['NO_TLS13', 'X'] })).toEqual({ level: 'RISK', reasons: ['NO_TLS13'] })
    expect(pqcOfRow({ pqc_level: 'READY' })).toEqual({ level: 'READY', reasons: [] })
    expect(isPqcLevel('CRITICAL')).toBe(true)
  })

  it('kart kuralı: bilinmeyen ve uygulanmaz kartta gösterilmez', () => {
    expect(CARD_LEVELS).toEqual(['CRITICAL', 'RISK', 'PARTIAL', 'READY'])
    expect(showOnCard({ pqc_level: 'CRITICAL' })).toBe(true)
    expect(showOnCard({ pqc_level: 'UNKNOWN' })).toBe(false)
    expect(showOnCard({ pqc_level: 'NOT_APPLICABLE' })).toBe(false)
    expect(showOnCard({})).toBe(false)
  })

  it('yalnız READY yeşil; bilinmeyen gri', () => {
    for (const l of PQC_LEVELS) {
      const green = /success/.test(PQC_TONE[l])
      expect(green, l).toBe(l === 'READY')
    }
    expect(PQC_TONE.UNKNOWN).toMatch(/muted/)
  })

  it('sıra kötüden iyiye, seviyesiz sonda (sunucu pqcOrder)', () => {
    expect(pqcRank('CRITICAL')).toBe(0)
    expect(pqcRank('NOT_APPLICABLE')).toBe(5)
    expect(pqcRank(null)).toBe(99)
  })

  it('süzgeç seçenekleri facet sayılı', () => {
    const t = (k) => TR[k] || k
    const opts = pqcFilterOptions(t, { pqc: { CRITICAL: 3, RISK: 0 } })
    expect(opts.map((o) => o.value)).toEqual(PQC_LEVELS)
    expect(opts[0].label).toBe('Kritik (3)')
    expect(opts[1].label).toBe('Risk (0)')
    expect(opts[2].label).toBe('Kısmi')
  })
})

describe('certTableModel — kuantum süzgeci ve sütunu', () => {
  it('süzgeç sunucuya filter_pqc, adrese c_pq; bozuk değer yok sayılır', () => {
    expect(EMPTY_FILTERS.pqc).toBe('')
    expect(URL_KEYS.pqc).toBe('c_pq')
    expect(toQuery({ ...EMPTY_FILTERS, pqc: 'CRITICAL' }, { page: 1, perPage: 50 }).filter_pqc).toBe('CRITICAL')
    expect(toQuery(EMPTY_FILTERS, { page: 1, perPage: 50 }).filter_pqc).toBeUndefined()
    const read = (v) => (k) => (k === 'c_pq' ? v : null)
    expect(filtersFromUrl(read('RISK')).pqc).toBe('RISK')
    expect(filtersFromUrl(read('nope')).pqc).toBe('')
  })

  it('sütun varsayılan KAPALI; CSV anahtarı pqc_level', () => {
    expect(defaultCols()).not.toContain('pqc')
    expect(csvColumnsFor(['domain', 'pqc'])).toEqual(['domain', 'pqc_level'])
  })
})
