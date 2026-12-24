import { describe, it, expect } from 'vitest'
import { reasonTexts } from '../components/pqc/pqcModel.js'
import { pdfBarRects, sampleRows } from '../components/pqc/pqcPageModel.js'
import { canAddToInventory, stripCellKind, watchScanRequest } from '../components/pqc/bulk/pqcBulkModel.js'
import { serverCounts, tileCounts } from '../components/pqc/vendors/pqcVendorModel.js'
import { reconcileSimulation } from '../components/pqc/PqcSimulateCard.jsx'
import { fmtPct } from '../components/pqc/PqcPage.jsx'
import { dayLabel } from '../components/pqc/PqcExtras.jsx'

/**
 * Kuantum Geçişi paket H (2026-12-24) — sayfa düzeltmelerinin saf kuralları: bilinmeyen neden kodu ham anahtar
 * basmaz, kutucuk yüzdesi yerel biçimde, sunum PDF çubuğu asla çubuğu aşmaz, ekran okuyucu tablosu seyreltilir,
 * tedarikçi sunucusu toplu tarama isteği vekil seçimini taşır, şerit "ölçülüyor" hücresi nötr, ölçülemeyen sunucu
 * envantere eklenmez, tedarikçi kutucukları sunucu sayımından, simülasyon seçimi yenilenen veriyle uzlaşır.
 */
const t = (k, ...a) => (a.length ? `${k}(${a.join('|')})` : k)

describe('reasonTexts', () => {
  it('bilinen kodlar çevrilir, bilinmeyenler TEK genel cümle olur (ham anahtar yok)', () => {
    expect(reasonTexts(t, ['NO_TLS13', 'CHROME_P256_CA'])).toEqual(['pqc.reason.NO_TLS13', 'pqc.reason.CHROME_P256_CA'])
    expect(reasonTexts(t, ['NO_TLS13', 'NEW_FUTURE_CODE', 'OTHER_NEW'])).toEqual(['pqc.reason.NO_TLS13', 'pqc.reasonUnknown'])
    expect(reasonTexts(t, null)).toEqual([])
    expect(reasonTexts(t, 'NO_TLS13')).toEqual([])
  })
})

describe('fmtPct', () => {
  it('yerel yüzde biçimi: TR "%12,3", EN "12.3%"; bilinmeyen boş', () => {
    expect(fmtPct(12.3, 'tr')).toMatch(/^%12,3$/)
    expect(fmtPct(12.3, 'en')).toBe('12.3%')
    expect(fmtPct(100, 'en')).toBe('100%')
    expect(fmtPct(null, 'en')).toBe('')
    expect(fmtPct(Number.NaN, 'tr')).toBe('')
  })
})

describe('pdfBarRects', () => {
  it('toplam genişlik çubuğu aşmaz, her dilim pozitif ve en az tabanda (çok küçük dilimler dahil)', () => {
    const levels = [
      { level: 'CRITICAL', count: 1 }, { level: 'RISK', count: 1 }, { level: 'PARTIAL', count: 1 },
      { level: 'READY', count: 100000 }, { level: 'UNKNOWN', count: 1 }, { level: 'NOT_APPLICABLE', count: 0 },
    ]
    const rects = pdfBarRects(levels, 40, 100, 30)
    expect(rects.map((r) => r.level)).toEqual(['CRITICAL', 'RISK', 'PARTIAL', 'READY', 'UNKNOWN'])
    const end = rects.at(-1).x + rects.at(-1).w
    expect(end).toBeLessThanOrEqual(140 + 1e-9)
    for (const r of rects) expect(r.w).toBeGreaterThan(0)
    // ardışık: her dilim öncekinin bittiği yerden başlar
    for (let i = 1; i < rects.length; i++) expect(rects[i].x).toBeCloseTo(rects[i - 1].x + rects[i - 1].w, 9)
  })
  it('oranlar korunur; boş / sıfır toplam → boş dizi', () => {
    const r = pdfBarRects([{ level: 'CRITICAL', count: 1 }, { level: 'READY', count: 3 }], 0, 400, 2)
    expect(r[0].w).toBeCloseTo(100, 6)
    expect(r[1].w).toBeCloseTo(300, 6)
    expect(pdfBarRects([{ level: 'READY', count: 0 }], 0, 100)).toEqual([])
    expect(pdfBarRects(null, 0, 100)).toEqual([])
    expect(pdfBarRects([{ level: 'READY', count: 5 }], 0, 0)).toEqual([])
  })
})

describe('sampleRows', () => {
  it('ilk ve son nokta her zaman, en çok N satır; kısa seri olduğu gibi', () => {
    const pts = Array.from({ length: 365 }, (_, i) => ({ day: `d${i}` }))
    const s = sampleRows(pts, 12)
    expect(s).toHaveLength(12)
    expect(s[0].day).toBe('d0')
    expect(s.at(-1).day).toBe('d364')
    expect(new Set(s.map((p) => p.day)).size).toBe(12)
    expect(sampleRows(pts.slice(0, 5), 12)).toHaveLength(5)
    expect(sampleRows(null, 12)).toEqual([])
  })
})

describe('dayLabel', () => {
  it('saf gün tarayıcı saat diliminden bağımsız yerelleşir; okunamayan olduğu gibi', () => {
    expect(dayLabel('2026-12-11', 'en')).toBe('11 Dec')
    expect(dayLabel('2026-12-11', 'en', { year: true })).toBe('11 Dec 2026')
    expect(dayLabel('2026-01-01', 'tr', { year: true })).toMatch(/^1 Oca 2026$/)
    expect(dayLabel('garbage', 'en')).toBe('garbage')
    expect(dayLabel(null, 'en')).toBe('')
  })
})

describe('watchScanRequest', () => {
  const h = (host, port, proxy) => ({ host, port, use_proxy: proxy })
  it('hepsi vekilli → vekil işaretli; karışık → işaretsiz + mixed; vekilsiz → işaretsiz', () => {
    expect(watchScanRequest([h('a.example', 443, true), h('b.example', 8443, true)], 200))
      .toEqual({ text: 'a.example\nb.example:8443', useProxy: true, mixed: false, proxied: 2, total: 2 })
    expect(watchScanRequest([h('a.example', 443, true), h('b.example', 443, false)], 200))
      .toMatchObject({ useProxy: false, mixed: true, proxied: 1, total: 2 })
    expect(watchScanRequest([h('a.example', 443, false)], 1)).toMatchObject({ text: 'a.example', useProxy: false, mixed: false })
  })
  it('en çok max sunucu alınır ve vekil hesabı yalnız onlar üzerinden', () => {
    const r = watchScanRequest([h('a.example', 443, true), h('b.example', 443, false)], 1)
    expect(r).toMatchObject({ text: 'a.example', useProxy: true, mixed: false, total: 1 })
  })
})

describe('stripCellKind', () => {
  it('ölçülüyor (SCANNING) hücresi seviye renginde değil, kendi nötr türünde', () => {
    expect(stripCellKind({ status: 'OK', level: 'READY' })).toBe('level')
    expect(stripCellKind({ status: 'SCANNING', level: null })).toBe('running')
    expect(stripCellKind({ status: 'SCANNING', level: 'READY' })).toBe('running')
    expect(stripCellKind({ status: 'FAILED' })).toBe('failed')
    expect(stripCellKind(null)).toBe('none')
  })
})

describe('canAddToInventory', () => {
  it('yalnız ölçülebilen (status ok) sunucu eklenebilir', () => {
    expect(canAddToInventory({ host: 'a.example', status: 'ok' })).toBe(true)
    for (const status of ['error', 'timeout', 'not_scanned', undefined]) {
      expect(canAddToInventory({ host: 'a.example', status })).toBe(false)
    }
  })
})

describe('tedarikçi kutucukları', () => {
  it('sunucu sayımı (tüm kayıtlar) varsa o kullanılır, yoksa istemci sayımı', () => {
    const items = [{ inventory_id: 1, level: 'CRITICAL', active_issue: true, request: null }]
    const data = { counts: { total: 1500, by_status: { NOT_CONTACTED: 1200, CONTACTED: 100, RESPONDED: 50, PLANNED: 50, DONE: 50,
      NO_RESPONSE: 50 }, active: 1457, resolved: 40, unknown: 3, overdue: 7 }, items }
    const c = tileCounts(data, items, '2026-12-12')
    expect(c.total).toBe(1500)
    expect(c.by_status.NOT_CONTACTED).toBe(1200)
    expect(c.overdue).toBe(7)
    expect(c.unknown).toBe(3)
    expect(serverCounts({ items })).toBeNull()
    // eski sunucu: unknown yok → null (sıfır sayılmaz)
    expect(serverCounts({ counts: { ...data.counts, unknown: undefined } }).unknown).toBeNull()
    const local = tileCounts({ items }, items, '2026-12-12')
    expect(local.total).toBe(1)
  })
})

describe('reconcileSimulation', () => {
  const data = {
    cas: [{ name: 'CA-2' }, { name: 'CA-3' }],
    teams: [{ team_id: 7 }, { team_id: null }],
    rows: [{ domain: 'b.example' }, { domain: 'c.example' }],
  }
  it('yenilenen listede olmayan CA / takım / kayıt düşer; olanlar aynı kalır', () => {
    const prev = { ca: 'CA-1', team: '41', picked: new Set(['a.example', 'b.example']) }
    const r = reconcileSimulation(prev, data)
    expect(r.changed).toBe(true)
    expect(r.ca).toBe('CA-2')
    expect(r.team).toBe('7')
    expect([...r.picked]).toEqual(['b.example'])
  })
  it('hepsi listede → değişiklik yok, aynı küme nesnesi', () => {
    const picked = new Set(['c.example'])
    const r = reconcileSimulation({ ca: 'CA-3', team: 'none', picked }, data)
    expect(r.changed).toBe(false)
    expect(r.picked).toBe(picked)
  })
  it('liste boşalırsa seçim boşa döner', () => {
    const r = reconcileSimulation({ ca: 'CA-1', team: '7', picked: new Set(['x']) }, { cas: [], teams: [], rows: [] })
    expect(r).toMatchObject({ ca: '', team: '', changed: true })
    expect(r.picked.size).toBe(0)
  })
})
