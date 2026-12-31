import { describe, it, expect, vi, beforeEach } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'
import { ttfCodePoints, missingGlyphs } from './helpers/ttfCmap.js'

/**
 * Yıl Özeti PDF + PNG afişi (yearReviewExport.js, 2026-12-31). Pinlenenler:
 *  - PDF: dosya adı `fileBase` + .pdf; basılan her metin (tablo gövdeleri dahil) ham anahtar / undefined / NaN içermez ve
 *    gömülü Roboto (normal + kalın) glifleriyle yazılabilir (TR + EN); okunamayan bölüm "okunamadı" basılır, 0 uydurulmaz;
 *    indirme başlamazsa false.
 *  - PNG: afiş çizimi bilinmeyen ana rakamı "—" yazar; canvas yoksa / blob yoksa false; dosya adı .png.
 * Fixture'lar sahte (`e2e/support/yearReviewMocks.js`).
 */
const calls = vi.hoisted(() => ({ text: [], tables: [], pages: 1 }))
const dl = vi.hoisted(() => ({ ok: true, files: [] }))

vi.mock('jspdf', () => {
  class FakeDoc {
    constructor() {
      this.internal = { pageSize: { getWidth: () => 595, getHeight: () => 842 } }
      this.lastAutoTable = null
    }
    setFont() { return this }
    setFontSize() { return this }
    setTextColor() { return this }
    setDrawColor() { return this }
    setFillColor() { return this }
    setLineWidth() { return this }
    line() { return this }
    roundedRect() { return this }
    rect() { return this }
    getTextWidth(s) { return String(s).length * 5 }
    addPage() { calls.pages++; return this }
    getNumberOfPages() { return calls.pages }
    setPage() { return this }
    splitTextToSize(txt) { return String(txt).split('\n') }
    text(t) { (Array.isArray(t) ? t : [t]).forEach((v) => calls.text.push(String(v))); return this }
    output() { return new Blob(['%PDF']) }
  }
  return { jsPDF: FakeDoc }
})
vi.mock('jspdf-autotable', () => ({
  default: (doc, opts) => {
    calls.tables.push(opts)
    doc.lastAutoTable = { finalY: (opts.startY || 0) + 20 * ((opts.body || []).length + 1) }
  },
}))
vi.mock('../utils/pdfBrand.js', () => ({
  drawBrandHeader: vi.fn(async (_d, title) => { calls.text.push(String(title)); return 70 }),
  brandLogoDataUrl: vi.fn(async () => { throw new Error('no logo in jsdom') }),
}))
vi.mock('../utils/exportInventory.js', () => ({ registerRobotoFont: vi.fn(async () => {}) }))
vi.mock('../utils/csvExport.js', () => ({
  downloadBlob: vi.fn((name) => { dl.files.push(name); return dl.ok }),
}))

const { exportYearReviewPdf, exportYearReviewPng, drawPoster, pdfSafe, wrapLines, fitLines } = await import('../components/yearreview/yearReviewExport.js')
const { TR } = await import('../i18n/tr.js')
const { EN } = await import('../i18n/en.js')
const { yrData } = await import('../../e2e/support/yearReviewMocks.js')

const tOf = (D) => (k, ...a) => {
  const v = D[k]
  if (typeof v !== 'string') return k
  return v.replace(/\{(\d+)\}/g, (_, i) => (a[Number(i)] === undefined ? `{${i}}` : String(a[Number(i)])))
}
const FONTS = path.resolve(process.cwd(), 'public/fonts')
const REGULAR = ttfCodePoints(fs.readFileSync(path.join(FONTS, 'Roboto-Regular.ttf')))
const BOLD = ttfCodePoints(fs.readFileSync(path.join(FONTS, 'Roboto-Bold.ttf')))

function printed() {
  const cells = []
  for (const tb of calls.tables) {
    for (const row of [...(tb.head || []), ...(tb.body || [])]) {
      for (const c of row) cells.push(typeof c === 'object' && c ? String(c.content ?? '') : String(c ?? ''))
    }
  }
  return [...calls.text, ...cells]
}

beforeEach(() => {
  calls.text.length = 0
  calls.tables.length = 0
  calls.pages = 1
  dl.ok = true
  dl.files.length = 0
})

describe('yearReviewExport — PDF', () => {
  for (const [lang, D] of [['tr', TR], ['en', EN]]) {
    it(`${lang}: indirir, ham anahtar / undefined / NaN yok, Roboto glifleri yeterli`, async () => {
      const ok = await exportYearReviewPdf(yrData(), tOf(D), lang)
      expect(ok).toBe(true)
      expect(dl.files).toEqual([lang === 'tr' ? 'site-monitor-yil-ozeti-2026.pdf' : 'site-monitor-year-in-review-2026.pdf'])
      const all = printed()
      const joined = all.join('\n')
      expect(joined).not.toMatch(/\byr\.[a-zA-Z]/)
      expect(joined).not.toMatch(/undefined|NaN|\[object Object\]/)
      expect(missingGlyphs(joined, REGULAR)).toEqual([])
      expect(missingGlyphs(joined, BOLD)).toEqual([])
      expect(joined).toContain(tOf(D)('yr.pdf.title', 2026))
      expect(calls.tables.length).toBeGreaterThan(4)
      // Maskeli kullanıcı adları basılır, gerçek ad değil.
      expect(joined).toContain('ab•••c')
    })
  }

  it('okunamayan bölüm "okunamadı" basılır, sayısı uydurulmaz', async () => {
    const data = yrData({ sections: { alarms: { state: 'unreadable', error: 'X' } } })
    await exportYearReviewPdf(data, tOf(EN), 'en')
    const joined = printed().join('\n')
    expect(joined).toContain(EN['yr.state.unreadable'])
  })

  it('metinler okunamadı: davet ve teşekkür "okunamadı" yazılır', async () => {
    await exportYearReviewPdf({ ...yrData(), texts: null, texts_error: 'X' }, tOf(EN), 'en')
    expect(printed().join('\n')).toContain(EN['yr.texts.unavailable'])
  })

  it('indirme başlamazsa false', async () => {
    dl.ok = false
    expect(await exportYearReviewPdf(yrData(), tOf(EN), 'en')).toBe(false)
  })

  it('pdfSafe dar boşluk ve oku Roboto karakterine çevirir', () => {
    expect(pdfSafe('1 234 x')).toBe('1 234 x')
    expect(pdfSafe('a → b')).toBe('a - b')
    expect(pdfSafe('≥ 5')).toBe('>= 5')
    expect(pdfSafe(null)).toBe('')
  })
})

function fakeCtx() {
  const texts = []
  return {
    texts,
    fillStyle: '', font: '', textBaseline: '',
    createLinearGradient: () => ({ addColorStop() {} }),
    fillRect() {},
    drawImage() {},
    fillText(s) { texts.push(String(s)) },
    measureText(s) { return { width: String(s).length * 20 } },
  }
}

describe('yearReviewExport — PNG afiş', () => {
  it('drawPoster: yıl, başlık, ana rakamlar; bilinmeyen rakam "—"', () => {
    const ctx = fakeCtx()
    const data = yrData({ sections: { alarms: { state: 'unreadable' } } })
    drawPoster(ctx, data, tOf(TR), 'tr')
    const joined = ctx.texts.join('\n')
    expect(joined).toContain('2026')
    expect(joined).toContain('Site Monitor')
    expect(ctx.texts).toContain('—')
    expect(joined).not.toMatch(/\byr\.[a-zA-Z]|undefined|NaN/)
  })

  it('wrapLines uzun metni satır sınırında "…" ile bitirir', () => {
    const ctx = fakeCtx()
    const lines = wrapLines(ctx, 'kelime '.repeat(80), 400, 2)
    expect(lines.length).toBe(2)
    expect(lines[1].endsWith('…')).toBe(true)
  })

  it('canvas ve blob varsa .png indirir', async () => {
    const ctx = fakeCtx()
    const gc = vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue(ctx)
    const tb = vi.spyOn(HTMLCanvasElement.prototype, 'toBlob').mockImplementation((cb) => cb(new Blob(['png'])))
    try {
      expect(await exportYearReviewPng(yrData(), tOf(EN), 'en')).toBe(true)
      expect(dl.files).toEqual(['site-monitor-year-in-review-2026.png'])
    } finally { gc.mockRestore(); tb.mockRestore() }
  })

  it('canvas yoksa false, indirme yok', async () => {
    const gc = vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue(null)
    try {
      expect(await exportYearReviewPng(yrData(), tOf(EN), 'en')).toBe(false)
      expect(dl.files).toEqual([])
    } finally { gc.mockRestore() }
  })

  it('blob üretilemezse false', async () => {
    const gc = vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue(fakeCtx())
    const tb = vi.spyOn(HTMLCanvasElement.prototype, 'toBlob').mockImplementation((cb) => cb(null))
    try {
      expect(await exportYearReviewPng(yrData(), tOf(EN), 'en')).toBe(false)
    } finally { gc.mockRestore(); tb.mockRestore() }
  })
})

/** Yazı boyutunu `ctx.font`tan okuyan sahte bağlam: her harf ≈ 0,6 × px; her fillText satırının genişliği kaydedilir. */
function sizedCtx() {
  const drawn = []
  const ctx = {
    drawn,
    fillStyle: '', font: '', textBaseline: '',
    createLinearGradient: () => ({ addColorStop() {} }),
    fillRect() {},
    drawImage() {},
    px() { const m = /(\d+)px/.exec(this.font); return m ? Number(m[1]) : 16 },
    measureText(s) { return { width: String(s).length * this.px() * 0.6 } },
    fillText(s, x, y) { drawn.push({ text: String(s), x, y, width: this.measureText(s).width, px: this.px() }) },
  }
  return ctx
}

describe('yearReviewExport — afişte uzun dönem / kaynak metni (F2)', () => {
  const LONG = 'Kısmi dönem: izleme verisi yalnız 3 Mart 2026 tarihinden itibaren toplanmış durumda ve sürüyor'
  const W = 1080
  const PAD = 80

  it('70+ karakterlik dönem ve kaynak metni en çok 2 satır, her satır W − 2·pad içinde, kutular / teşekkürle çakışmaz', () => {
    expect(LONG.length).toBeGreaterThanOrEqual(70)
    const ctx = sizedCtx()
    const t = (k, ...a) => (k === 'yr.period.closed' || k === 'yr.period.live' || k.startsWith('yr.hero.') ? LONG : tOf(TR)(k, ...a))
    const data = yrData({ source: 'snapshot', frozen_at: '2027-01-01T03:10:00Z', recomputed: false, frozen_by_name: 'Ornek Yonetici' })
    drawPoster(ctx, data, t, 'tr')
    for (const d of ctx.drawn) expect(d.width).toBeLessThanOrEqual(W - PAD * 2)
    const periodLines = ctx.drawn.filter((d) => d.y >= 600 && d.y < 660)
    expect(periodLines.length).toBeGreaterThanOrEqual(1)
    expect(periodLines.length).toBeLessThanOrEqual(2)
    const sourceLines = ctx.drawn.filter((d) => d.y > 1200 && d.px <= 24)
    expect(sourceLines.length).toBeGreaterThanOrEqual(1)
    expect(sourceLines.length).toBeLessThanOrEqual(2)
    // Kaynak satırları teşekkürün altında, afişin içinde.
    for (const s of sourceLines) expect(s.y).toBeLessThanOrEqual(1350)
    const thanks = ctx.drawn.filter((d) => d.px === 34)
    if (thanks.length) expect(Math.max(...thanks.map((d) => d.y))).toBeLessThan(Math.min(...sourceLines.map((d) => d.y)))
    // Afişte kişi adı yok (B3).
    expect(ctx.drawn.map((d) => d.text).join('\n')).not.toContain('Ornek Yonetici')
  })

  it('fitLines: tek uzun sözcük en küçük boyutta da sığmazsa "…" ile kısalır; satır sınırı aşılmaz', () => {
    const ctx = sizedCtx()
    const r = fitLines(ctx, 'x'.repeat(400), 300, { size: 30, minSize: 20, family: 'sans-serif' })
    expect(r.size).toBe(20)
    expect(r.lines.length).toBeLessThanOrEqual(2)
    for (const l of r.lines) expect(ctx.measureText(l).width).toBeLessThanOrEqual(300)
    expect(r.lines[r.lines.length - 1].endsWith('…')).toBe(true)
  })

  it('fitLines: sığan metin ilk boyutta tek satır', () => {
    const ctx = sizedCtx()
    const r = fitLines(ctx, 'Kısa dönem', 900, { size: 30, minSize: 20, family: 'sans-serif' })
    expect(r).toEqual({ size: 30, lines: ['Kısa dönem'] })
  })

  it('PDF kaynak satırında kişi adı yok (B3)', async () => {
    const data = yrData({ source: 'snapshot', frozen_at: '2027-01-01T03:10:00Z', recomputed: true, frozen_by_name: 'Ornek Yonetici' })
    await exportYearReviewPdf(data, tOf(TR), 'tr')
    const joined = printed().join('\n')
    expect(joined).not.toContain('Ornek Yonetici')
    expect(joined).toContain('Yeniden hesaplandı:')
  })
})
