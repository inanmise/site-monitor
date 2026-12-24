import { describe, it, expect, vi, beforeEach } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'

/**
 * Kuantum paket K-C (2026-12-24): dışa aktarımlar. Excel'e iki sayfa (yenileme tuzağı, sertifika ömrü) yalnız blok varken
 * eklenir; PDF raporu iki tabloyu basar; yönetici sunumu TEK sayfa kalır, satır gömülü Roboto ile basılabilir ("≥" yok),
 * bilinmeyen sayı "—", ham anahtar yok.
 */
const calls = { text: [], tables: [], pages: 1, sheets: null }
vi.mock('jspdf', () => {
  class FakeDoc {
    constructor() { this.internal = { pageSize: { getWidth: () => 842, getHeight: () => 595 } }; this.lastAutoTable = null }
    setFont() { return this }
    setFontSize() { return this }
    setTextColor() { return this }
    setDrawColor() { return this }
    setFillColor() { return this }
    roundedRect() { return this }
    rect() { return this }
    getTextWidth(s) { return String(s).length * 5 }
    addPage() { calls.pages++; return this }
    splitTextToSize(txt) { return [String(txt)] }
    text(t) { (Array.isArray(t) ? t : [t]).forEach((v) => calls.text.push(String(v))); return this }
    output() { return new Blob(['%PDF']) }
  }
  return { jsPDF: FakeDoc }
})
vi.mock('jspdf-autotable', () => ({
  default: (doc, opts) => { calls.tables.push(opts); doc.lastAutoTable = { finalY: (opts.startY || 0) + 20 * (opts.body.length + 1) } },
}))
vi.mock('../api/client', () => ({ formatDate: (s) => String(s ?? '') }))
vi.mock('../utils/pdfBrand.js', () => ({ drawBrandHeader: vi.fn(async (_d, title) => { calls.text.push(String(title)); return 70 }) }))
vi.mock('../utils/exportInventory.js', () => ({ registerRobotoFont: vi.fn(async () => {}) }))
vi.mock('../utils/xlsxWriter.js', () => ({
  XLSX_MIME: 'application/x',
  buildXlsx: vi.fn((sheets) => { calls.sheets = sheets; return new Uint8Array([1]) }),
}))
const dl = vi.hoisted(() => ({ ok: true, files: [] }))
vi.mock('../utils/csvExport.js', () => ({ downloadBlob: vi.fn((name) => { dl.files.push(name); return dl.ok }) }))

const { exportPqcPresentation, exportPqcXlsx, exportPqcPdf } = await import('../components/pqc/pqcExport.js')
const { presentationModel, exportSheets } = await import('../components/pqc/pqcPageModel.js')
const { presentationRenewal, renewalSheets } = await import('../components/pqc/pqcRenewalModel.js')
const { pqcOverview } = await import('../../e2e/support/pqcMocks.js')
const { TR } = await import('../i18n/tr.js')
const { EN } = await import('../i18n/en.js')
const { ttfCodePoints, missingGlyphs } = await import('./helpers/ttfCmap.js')

const tOf = (D) => (k, ...a) => {
  const v = D[k]
  if (typeof v !== 'string') return k
  return v.replace(/\{(\d+)\}/g, (_, i) => (a[Number(i)] === undefined ? `{${i}}` : String(a[Number(i)])))
}
const FONT = path.resolve(process.cwd(), 'public/fonts')
const REGULAR = ttfCodePoints(fs.readFileSync(path.join(FONT, 'Roboto-Regular.ttf')))

const trap = {
  status: 'ok', history_days: 180, candidates: 3, count: 2, unknown: 0, not_renewed: 1, not_latest: 0,
  by_issuer: [{ issuer: 'WE1', candidates: 3, traps: 2, guidance: { code: 'GTS_WE_P256', cutoff: '2027-01-12', cutoff_days_left: 19, next: 'WE6–WE10' } }],
  by_issuer_total: 1,
  top: [{ domain: 'odeme.example.com', port: 443, team_id: 1, team_name: 'Ödeme', tier: 1, issuer_cn: 'WE1',
    renewed_at: '2026-11-01T08:00:00Z', previous_not_after: '2026-12-01T00:00:00Z', not_after: '2027-02-01T00:00:00Z',
    guidance: { code: 'GTS_WE_P256', cutoff: '2027-01-12' }, ssl_pinned: false }],
  top_total: 1, top_truncated: false,
}
const lifetime = {
  status: 'ok', history_days: 180, considered: 4, unknown: 1,
  regimes: [{ key: 'r200', fits: 2, over: 1 }, { key: 'r100', fits: 1, over: 2 }, { key: 'r47', fits: 0, over: 3 }],
  manual_likely: { count: 1, long_validity: 1, irregular: 0, no_history: 0 },
  workload: { current: 4, r200: 6, r100: 12, r47: 24, lower_bound: true },
  by_team: [{ team_id: 1, team_name: 'Ödeme', total: 4, unknown: 1, fits: { r200: 2, r100: 1, r47: 0 }, manual_likely: 1,
    workload: { current: 4, r200: 6, r100: 12, r47: 24 } }],
  top: [],
}

describe('K-C dışa aktarım', () => {
  beforeEach(() => { calls.text = []; calls.tables = []; calls.pages = 1; calls.sheets = null; dl.ok = true; dl.files = [] })

  it('Excel: blok varken iki ek sayfa, yokken eski sayfa listesi aynen', () => {
    const t = tOf(TR)
    const data = pqcOverview({ renewal_trap: trap, lifetime })
    exportPqcXlsx({ ...exportSheets(data, t), ...renewalSheets(data, t) }, t)
    const names = calls.sheets.map((s) => s.name)
    expect(names).toContain(t('pqp.kc.x.sheetRenewal'))
    expect(names).toContain(t('pqp.kc.x.sheetLifetime'))
    const flat = calls.sheets.flatMap((s) => s.rows.flat()).filter((c) => typeof c === 'string')
    expect(flat.filter((c) => /pqp\.|undefined|NaN/.test(c))).toEqual([])
    exportPqcXlsx({ ...exportSheets(pqcOverview(), t), ...renewalSheets(pqcOverview(), t) }, t)
    expect(calls.sheets).toHaveLength(4)
  })

  for (const [lang, D] of [['tr', TR], ['en', EN]]) {
    it(`${lang} PDF raporu: iki K-C tablosu basılır, bilinmeyen "—", tüm metin gömülü Roboto'da (WE6–WE10 en tiresi dahil)`, async () => {
      const t = tOf(D)
      const data = pqcOverview({ renewal_trap: trap, lifetime })
      expect(await exportPqcPdf({ ...exportSheets(data, t), ...renewalSheets(data, t) }, t)).toBe(true)
      const printed = calls.text.join('\n')
      expect(printed).toContain(t('pqp.kc.x.sheetRenewal'))
      expect(printed).toContain(t('pqp.kc.x.sheetLifetime'))
      const bodies = calls.tables.flatMap((o) => o.body.flat()).map(String)
      expect(bodies.filter((c) => /pqp\.|undefined|NaN/.test(c))).toEqual([])
      const heads = calls.tables.flatMap((o) => (o.head || []).flat()).map(String)
      const all = [printed, ...heads, ...bodies].join('\n')
      // rehber cümlesi (WE1–WE5 → WE6–WE10, ilk güvenli gün) tabloda gerçekten var: glif taraması boş geçmesin
      expect(all).toContain('WE6–WE10')
      expect(all).toContain('WE1–WE5')
      expect(missingGlyphs(all, REGULAR)).toEqual([])
    })
  }

  for (const [lang, D] of [['tr', TR], ['en', EN]]) {
    it(`${lang} sunum: tek sayfa, K-C satırı "en az" ile, gömülü glifler`, async () => {
      const t = tOf(D)
      const data = pqcOverview({ renewal_trap: trap, lifetime })
      const ok = await exportPqcPresentation({ ...presentationModel(data), renewal: presentationRenewal(data) }, t, lang)
      expect(ok).toBe(true)
      expect(calls.pages).toBe(1)
      const joined = calls.text.join('\n')
      expect(joined).toContain(t('pqp.pres.kcTraps', '2'))
      expect(joined).toContain(t('pqp.pres.kcWorkMin', '4', '12', '24'))
      expect(joined).not.toMatch(/≥|pqp\.|undefined|NaN/)
      expect(missingGlyphs(joined, REGULAR)).toEqual([])
    })
  }

  it('sunum: blok yoksa satır yok; geçmiş okunamadıysa tuzak sayısı basılmaz', async () => {
    const t = tOf(TR)
    await exportPqcPresentation({ ...presentationModel(pqcOverview()), renewal: presentationRenewal(pqcOverview()) }, t, 'tr')
    expect(calls.text.join('\n')).not.toContain(t('pqp.pres.kcTraps', '0').slice(0, 20))
    calls.text = []
    const data = pqcOverview({ renewal_trap: { ...trap, status: 'unavailable' } })
    await exportPqcPresentation({ ...presentationModel(data), renewal: presentationRenewal(data) }, t, 'tr')
    expect(calls.text.join('\n')).not.toContain(t('pqp.pres.kcTraps', '0').slice(0, 20))
  })
})
