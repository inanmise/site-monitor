import { describe, it, expect, vi, beforeEach } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'

/**
 * Kuantum geçişi F3 (2026-12-12): yönetici sunumu PDF'i + saf model + kök katalog künyesi + Sistem Sağlığı sebebi.
 * PDF TEK sayfa (addPage çağrılmaz), basılan HER karakter gömülü Roboto'da var (ok / ≥ yok — eksik glif boş kutu basar),
 * ham anahtar / "undefined" / "NaN" yok; bilinmeyen sayı "—", asla 0 uydurulmaz.
 */
const calls = { text: [], tables: [], pages: 1 }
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
const dl = vi.hoisted(() => ({ ok: true, files: [] }))
vi.mock('../utils/csvExport.js', () => ({ downloadBlob: vi.fn((name) => { dl.files.push(name); return dl.ok }) }))

const { exportPqcPresentation } = await import('../components/pqc/pqcExport.js')
const { presentationModel, catalogInfo, cbomOutcome, caShortName, PRESENTATION_ACTIONS } = await import('../components/pqc/pqcPageModel.js')
const { deriveOverall } = await import('../components/admin/health/healthModel.js')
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
const BOLD = ttfCodePoints(fs.readFileSync(path.join(FONT, 'Roboto-Bold.ttf')))

describe('F3 yönetici sunumu', () => {
  beforeEach(() => { calls.text = []; calls.tables = []; calls.pages = 1; dl.ok = true; dl.files = [] })

  for (const [lang, D] of [['tr', TR], ['en', EN]]) {
    it(`${lang}: tek sayfa, gömülü glifler, ham anahtar yok, 3 eylem, ilk 5 CA / takım`, async () => {
      const t = tOf(D)
      const data = pqcOverview({ catalog: { version: 45, retrieved: '2026-12-11', age_days: 1, stale: false } })
      const ok = await exportPqcPresentation(presentationModel(data), t, lang)
      expect(ok).toBe(true)
      expect(calls.pages).toBe(1)
      const printed = [...calls.text, ...calls.tables.flatMap((o) => [...o.head.flat(), ...o.body.flat()]).map(String)]
      expect(printed.filter((c) => /pqp\.|pqc\.|undefined|NaN/.test(c))).toEqual([])
      const joined = printed.join('\n')
      expect(missingGlyphs(joined, REGULAR)).toEqual([])
      expect(missingGlyphs(joined, BOLD)).toEqual([])
      expect(joined).toContain(t('pqp.pres.act.renewCritical', '3'))
      expect(calls.tables).toHaveLength(2)
      expect(dl.files[0]).toMatch(/\.pdf$/)
    })
  }

  it('her eylem anahtarı + sabit metinler iki dilde gömülü Roboto ile basılabilir', () => {
    for (const D of [TR, EN]) {
      const keys = Object.keys(D).filter((k) => k.startsWith('pqp.pres.') || k.startsWith('pqp.verdict.'))
      expect(keys.length).toBeGreaterThan(20)
      for (const a of PRESENTATION_ACTIONS) expect(D[`pqp.pres.act.${a}`], a).toBeTruthy()
      const all = keys.map((k) => D[k]).join('\n')
      expect(missingGlyphs(all, REGULAR)).toEqual([])
      expect(missingGlyphs(all, BOLD)).toEqual([])
    }
  })

  it('indirme başlamazsa false döner', async () => {
    dl.ok = false
    expect(await exportPqcPresentation(presentationModel(pqcOverview()), tOf(EN), 'en')).toBe(false)
  })
})

describe('F3 saf model', () => {
  it('presentationModel: bilinmeyen null, kritik takımlar çoktan aza (yalnız > 0), CA kısaltma, eylemler uygulanabilir olandan', () => {
    const m = presentationModel(pqcOverview())
    expect(m.days).toBe(94)
    expect(m.teams.map((r) => r.critical)).toEqual([2, 1])
    expect(m.cas.map((c) => c.name)).toEqual(['Kurumsal Örnek Güvenli Sunucu Sertifika Otoritesi ECC 2023 – Uzun Ad',
      'Sectigo ECC Domain Validation Secure Server CA'])
    const ready = presentationModel(pqcOverview({ levels: { CRITICAL: 0, RISK: 0, PARTIAL: 0, READY: 4, UNKNOWN: 0, NOT_APPLICABLE: 0 }, total: 4 }))
    expect(ready.actions).toEqual(['trackSuppliers', 'keepWatching'])
    const bare = presentationModel({})
    expect(bare.days).toBeNull()
    expect(bare.total).toBeNull()
    expect(bare.cas).toEqual([])
    expect(bare.catalog).toBeNull()
  })

  it('caShortName: CN çıkarılır; CN yoksa ilk 80 karakter', () => {
    expect(caShortName('CN=Ex CA, O=Org')).toBe('Ex CA')
    expect(caShortName('O=Only Org')).toBe('O=Only Org')
    expect(caShortName('x'.repeat(200))).toHaveLength(80)
    expect(caShortName(null)).toBe('')
  })

  it('catalogInfo: stale yalnız açık true / false; alan yoksa null', () => {
    expect(catalogInfo(null)).toBeNull()
    expect(catalogInfo({})).toBeNull()
    expect(catalogInfo({ version: 45, retrieved: '2026-12-11' }).stale).toBeNull()
    expect(catalogInfo({ version: 45, retrieved: '2026-12-11', stale: true, age_days: 100 })).toMatchObject({ stale: true, ageDays: 100 })
  })

  it('cbomOutcome: ok / truncated / unsupported (404, 405) / limited / download / failed', () => {
    expect(cbomOutcome({ success: true })).toBe('ok')
    expect(cbomOutcome({ success: true, truncated: true })).toBe('truncated')
    expect(cbomOutcome({ success: false, status: 404 })).toBe('unsupported')
    expect(cbomOutcome({ success: false, status: 405 })).toBe('unsupported')
    expect(cbomOutcome({ success: false, status: 429 })).toBe('limited')
    expect(cbomOutcome({ success: false, code: 'DOWNLOAD_FAILED', status: 0 })).toBe('download')
    expect(cbomOutcome({ success: false, status: 0 })).toBe('failed')
  })
})

describe('F3 Sistem Sağlığı', () => {
  it('katalog bayatsa uyarı sebebi; taze / bilinmiyor / alan yok → sebep yok', () => {
    const codes = (cat) => deriveOverall({ health: { pqc_catalog: cat } }).reasons.map((r) => r.code)
    expect(codes({ version: 45, retrieved: '2026-01-01', age_days: 100, stale: true })).toContain('pqcCatalogStale')
    const r = deriveOverall({ health: { pqc_catalog: { version: 45, age_days: 100, stale: true } } })
      .reasons.find((x) => x.code === 'pqcCatalogStale')
    expect(r).toMatchObject({ level: 'warn', section: 'sys', args: [100, 45] })
    expect(codes({ version: 45, stale: false })).not.toContain('pqcCatalogStale')
    expect(codes({ version: 45 })).not.toContain('pqcCatalogStale')
    expect(codes(undefined)).not.toContain('pqcCatalogStale')
  })
})
