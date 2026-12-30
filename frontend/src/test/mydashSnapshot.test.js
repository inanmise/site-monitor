import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'

/**
 * Panom anlık görüntüsü (P-D, 2026-12-25): ekrandaki kutu çerçevelerinden VERİ okuyan saf model + PDF / PNG yazıcısı.
 * Kurallar: bilinmeyen / yüklenemeyen / bayat kutu asla yeşil değil; okuma sınırlı; PDF'e basılan her karakter gömülü
 * Roboto'da var; indirme yalnız `downloadBlob` ve başlamazsa `false`.
 */
const calls = vi.hoisted(() => ({ text: [], tables: [], pages: 1 }))
vi.mock('jspdf', () => {
  class FakeDoc {
    constructor() { this.internal = { pageSize: { getWidth: () => 595, getHeight: () => 842 } }; this.lastAutoTable = null }
    setFont() { return this }
    setFontSize() { return this }
    setTextColor() { return this }
    splitTextToSize(txt) { return [String(txt)] }
    text(t) { (Array.isArray(t) ? t : [t]).forEach((v) => calls.text.push(String(v))); return this }
    addPage() { calls.pages += 1; return this }
    output() { return new Blob(['%PDF']) }
  }
  return { jsPDF: FakeDoc }
})
vi.mock('jspdf-autotable', () => ({
  default: (doc, opts) => { calls.tables.push(opts); doc.lastAutoTable = { finalY: (opts.startY || 0) + 20 * (opts.body.length + 1) } },
}))
vi.mock('../api/client', () => ({ formatDate: (s) => `F:${s}` }))
vi.mock('../utils/pdfBrand.js', () => ({ drawBrandHeader: vi.fn(async (_d, title) => { calls.text.push(String(title)); return 70 }) }))
vi.mock('../utils/exportInventory.js', () => ({ registerRobotoFont: vi.fn(async () => {}) }))
const dl = vi.hoisted(() => ({ ok: true, files: [], blobs: [] }))
vi.mock('../utils/csvExport.js', () => ({ downloadBlob: vi.fn((name, blob) => { dl.files.push(name); dl.blobs.push(blob); return dl.ok }) }))

const M = await import('../components/mydash/mydashSnapshotModel.js')
const X = await import('../components/mydash/mydashSnapshotExport.js')
const { TR } = await import('../i18n/tr.js')
const { EN } = await import('../i18n/en.js')
const { ttfCodePoints, missingGlyphs } = await import('./helpers/ttfCmap.js')
const { restoreRealTimers } = await import('./helpers/fakeTimers.js')

const tOf = (D) => (k, ...a) => {
  const v = D[k]
  if (typeof v !== 'string') return k
  return v.replace(/\{(\d+)\}/g, (_, i) => (a[Number(i)] === undefined ? `{${i}}` : String(a[Number(i)])))
}
const FONT = path.resolve(process.cwd(), 'public/fonts')
const REGULAR = ttfCodePoints(fs.readFileSync(path.join(FONT, 'Roboto-Regular.ttf')))
const BOLD = ttfCodePoints(fs.readFileSync(path.join(FONT, 'Roboto-Bold.ttf')))

/** WidgetCard'ın kancalarıyla kutu (gerçek çerçevenin `data-slot` düzeni). */
function card({ type = 'alerts_open', title = 'Açık alarmlar', tone = 'success', failed = false, stale = false, toneLabel = 'Sorun yok',
  stat = null, body = '', placeholder = false, scope = [], foot = '', loading = false } = {}) {
  const el = document.createElement('div')
  el.setAttribute('data-slot', 'mydash-widget')
  el.setAttribute('data-type', type)
  el.setAttribute('data-tone', tone)
  if (failed) el.setAttribute('data-failed', 'true')
  if (stale) el.setAttribute('data-stale', 'true')
  const chips = scope.length ? `<ul>${scope.map((s) => `<li data-slot="mydash-scope-chip">${s}</li>`).join('')}</ul>` : ''
  const toneEl = !failed && !stale && toneLabel ? `<span data-slot="mydash-widget-tone">${toneLabel}</span>` : ''
  const statEl = stat ? `<div data-slot="mydash-stat"><span data-slot="mydash-stat-value">${stat.value}</span>${(stat.details || []).map((d) => `<span>${d}</span>`).join('')}</div>` : ''
  const failedEl = failed ? '<div data-slot="mydash-widget-failed"><p>Kutu verisi okunamadı.</p></div>' : ''
  const bodyEl = loading || failed || stat ? '' : `<div data-slot="mydash-widget-body"${placeholder ? ' data-placeholder="true"' : ''}>${body}</div>`
  const footEl = foot ? `<div data-slot="mydash-widget-foot"><span>${foot}</span></div>` : ''
  el.innerHTML = `<div><h3 data-slot="mydash-widget-title">${title}<span class="sr-only"> (tür)</span></h3>${toneEl}${chips}</div>${failedEl}${statEl}${bodyEl}${footEl}`
  return el
}
const root = (...cards) => { const r = document.createElement('div'); cards.forEach((c) => r.appendChild(c)); return r }

describe('readWidget — durum ve ton', () => {
  it('veri tamam + success → yeşil; büyük sayı + ayrıntılar okunur', () => {
    const w = M.readWidget(card({ stat: { value: '0', details: ['Açık alarm', 'Son 24 saat'] } }))
    expect(w.state).toBe('ok')
    expect(w.stat).toEqual({ value: '0', details: ['Açık alarm', 'Son 24 saat'] })
    expect(M.snapshotTone(w)).toBe('success')
    expect(w.title).toBe('Açık alarmlar (tür)')
    expect(w.toneLabel).toBe('Sorun yok')
  })
  it('yüklenemeyen kutu: durum failed, uyarı tonu, satır yok, hata metni', () => {
    const w = M.readWidget(card({ failed: true, tone: 'success' }))
    expect(w.state).toBe('failed')
    expect(M.snapshotTone(w)).toBe('warning')
    expect(w.lines).toEqual([])
    expect(w.error).toBe('Kutu verisi okunamadı.')
  })
  it('bayat kutu yeşil çizilmez (sunucu tonu success olsa da)', () => {
    const w = M.readWidget(card({ stale: true, tone: 'success', body: '<p>Eski veri</p>' }))
    expect(w.state).toBe('stale')
    expect(M.snapshotTone(w)).toBe('warning')
    expect(w.toneLabel).toBe('')
  })
  it('gövdesi ve sayısı olmayan kutu henüz yüklenmedi → gri', () => {
    const w = M.readWidget(card({ loading: true }))
    expect(w.state).toBe('loading')
    expect(M.snapshotTone(w)).toBe('muted')
  })
  it('TV yer tutucusu "gösterge yok" → gri, sayı okunmaz', () => {
    const w = M.readWidget(card({ placeholder: true, body: '<p>—</p>' }))
    expect(w.state).toBe('nodata')
    expect(M.snapshotTone(w)).toBe('muted')
  })
  it('tanınmayan ton gri', () => {
    expect(M.snapshotTone(M.readWidget(card({ tone: 'neon', body: '<p>x</p>' })))).toBe('muted')
    expect(M.snapshotTone(null)).toBe('muted')
  })
  it('kapsam çipleri ve alt bilgi', () => {
    const w = M.readWidget(card({ scope: ['Dijital Kanallar', 'Ödeme'], body: '<p>x</p>', foot: 'Güncellendi 10:00' }))
    expect(w.scope).toEqual(['Dijital Kanallar', 'Ödeme'])
    expect(w.foot).toBe('Güncellendi 10:00')
  })
})

describe('bodyLines — satırlar', () => {
  it('liste satırı = bir satır; esnek çocuklar " · " ile; ekran okuyucu metni atlanır', () => {
    const body = '<ul><li class="flex"><span><span class="sr-only">Kritik</span><svg><title>ikon</title></svg>K</span><div><span class="block">api.example.com</span><span class="block">HTTP</span></div><span>3 dk</span></li></ul>'
    const w = M.readWidget(card({ body }))
    expect(w.lines).toEqual(['K · api.example.com · HTTP · 3 dk'])
  })
  it('grafiğin ekran okuyucu tablosu satır satır okunur, dekoratif sr-only metin okunmaz', () => {
    const body = '<p class="sr-only">süs</p><div aria-hidden="true">çizim</div><table class="sr-only"><tbody><tr><td>Pzt</td><td>4</td></tr><tr><td>Sal</td><td>2</td></tr></tbody></table>'
    expect(M.readWidget(card({ body })).lines).toEqual(['Pzt · 4', 'Sal · 2'])
  })
  it('satır sınırı 40, fazlası sayılır; satır 300 karakterde kesilir', () => {
    const li = Array.from({ length: 45 }, (_, i) => `<li>Satır ${i}</li>`).join('')
    const w = M.readWidget(card({ body: `<ul>${li}<li>${'a'.repeat(400)}</li></ul>` }))
    expect(w.lines).toHaveLength(40)
    expect(w.linesMore).toBe(6)
    const long = M.bodyLines(Object.assign(document.createElement('div'), { innerHTML: `<p>${'b'.repeat(400)}</p>` })).lines[0]
    expect(long.length).toBe(300)
    expect(long.endsWith('…')).toBe(true)
  })
  it('düğüm bütçesi biter → okuma durur (sonsuz döngü yok)', () => {
    const big = Object.assign(document.createElement('div'), { innerHTML: `<ul>${'<li>x</li>'.repeat(3000)}</ul>` })
    const { lines } = M.bodyLines(big, { maxLines: 10000, budget: { left: 50 } })
    expect(lines.length).toBeLessThan(60)
  })
})

describe('readDashboard / buildSnapshot', () => {
  it('en çok 24 kutu, fazlası sayılır', () => {
    const r = root(...Array.from({ length: 27 }, (_, i) => card({ title: `K${i}`, body: '<p>x</p>' })))
    const { widgets, widgetsMore } = M.readDashboard(r)
    expect(widgets).toHaveLength(24)
    expect(widgetsMore).toBe(3)
  })
  it('anlık görüntü başlığı + durum sayıları', () => {
    const s = M.buildSnapshot({ name: '  Gece   panosu ', scopeLabel: 'Tüm kurum', generatedAt: '2026-12-25T07:00:00Z',
      root: root(card({ body: '<p>x</p>' }), card({ failed: true }), card({ stale: true, body: '<p>y</p>' })) })
    expect(s.name).toBe('Gece panosu')
    expect(M.stateCounts(s)).toEqual({ ok: 1, stale: 1, failed: 1, loading: 0, nodata: 0 })
    expect(M.buildSnapshot({ name: '', root: null }).widgets).toEqual([])
  })
  it('dosya adı', () => {
    expect(M.snapshotFileName('Gece Panosu', 'pdf', new Date(2026, 11, 25, 9, 5))).toBe('panom-gece-panosu-20261225-0905.pdf')
  })
})

describe('pdfText — gömülü Roboto', () => {
  it('bilinen simgeler eşleniğine, emoji ve bilinmeyen yazı "?"/düşer', () => {
    expect(M.pdfText('a → b ✓ c ▲ ℹ')).toBe('a -> b + c ↑ i')
    expect(M.pdfText('ok 😀 ✱')).toBe('ok  ')
    expect(M.pdfText('日本')).toBe('??')
    expect(M.pdfText('İstanbul ğüşöç')).toBe('İstanbul ğüşöç')
  })
  it('her anlık görüntü metni (iki dil) ve karışık girdi glif setinde', () => {
    const texts = [...Object.entries(TR), ...Object.entries(EN)].filter(([k]) => k.startsWith('mydash.snap.')).map(([, v]) => v)
    texts.push('→←⇒✓✔✗✕▲▼●○■□◆ℹ­ – — “x” • … ≥ ≤ € ₺ №', 'tab\there\nline', '\u{1F600}☃→')
    const joined = texts.map(M.pdfText).join('\n')
    expect(missingGlyphs(joined, REGULAR)).toEqual([])
    expect(missingGlyphs(joined, BOLD)).toEqual([])
  })
})

const snap = () => M.buildSnapshot({
  name: 'Gece panosu → TV', scopeLabel: 'Tüm kurum', boardNote: '', generatedAt: '2026-12-25T07:00:00Z',
  root: root(
    card({ title: 'Açık alarmlar', stat: { value: '0', details: ['Açık alarm'] } }),
    card({ title: 'Veri kalitesi', failed: true }),
    card({ title: 'Durum', stale: true, tone: 'success', body: '<ul><li>a.example.com ✓</li></ul>' }),
    card({ title: 'Boş', body: '', tone: 'muted', toneLabel: '' }),
  ),
})

describe('PDF yazıcısı', () => {
  beforeEach(() => { calls.text = []; calls.tables = []; calls.pages = 1; dl.ok = true; dl.files = []; dl.blobs = [] })

  for (const [lang, D] of [['tr', TR], ['en', EN]]) {
    it(`${lang}: kutu başına tablo, yeşil yalnız veri tamam + success, glifler gömülü, ham anahtar yok`, async () => {
      const t = tOf(D)
      expect(await X.exportSnapshotPdf(snap(), t)).toBe(true)
      expect(calls.tables).toHaveLength(4)
      const green = X.TONE_COLORS.success.fill
      const fills = calls.tables.map((o) => o.headStyles.fillColor)
      expect(fills[0]).toEqual(green)
      expect(fills[1]).toEqual(X.TONE_COLORS.warning.fill)
      expect(fills[2]).toEqual(X.TONE_COLORS.warning.fill)
      expect(fills.slice(1).some((f) => f === green)).toBe(false)
      const printed = [...calls.text, ...calls.tables.flatMap((o) => [...o.head.flat(), ...o.body.flat()])
        .map((c) => (typeof c === 'object' ? c.content : c)).map(String)]
      const joined = printed.join('\n')
      expect(printed.filter((c) => /mydash\.|undefined|NaN|\{\d\}/.test(c))).toEqual([])
      expect(missingGlyphs(joined, REGULAR)).toEqual([])
      expect(missingGlyphs(joined, BOLD)).toEqual([])
      for (const k of ['mydash.snap.method', 'mydash.snap.state.unloaded', 'mydash.snap.state.stale', 'mydash.snap.noContent']) {
        expect(joined).toContain(M.pdfText(t(k)))
      }
      expect(joined).toContain('Gece panosu -> TV')
      expect(joined).toContain(M.pdfText(t('mydash.snap.generated', 'F:2026-12-25T07:00:00Z')))
      expect(dl.files[0]).toMatch(/^panom-gece-panosu-tv-\d{8}-\d{4}\.pdf$/)
    })
  }
  it('indirme başlamazsa false', async () => {
    dl.ok = false
    expect(await X.exportSnapshotPdf(snap(), tOf(EN))).toBe(false)
  })
  it('alınmayan kutular sayılır', async () => {
    const s = { ...snap(), widgetsMore: 5 }
    await X.exportSnapshotPdf(s, tOf(EN))
    expect(calls.text.join('\n')).toContain(M.pdfText(tOf(EN)('mydash.snap.moreWidgets', 5)))
  })
})

/** Ölçü: karakter başına 8 px (yazı boyutundan bağımsız; yerleşim testi için yeterli). */
function fakeCtx() {
  const ops = []
  return {
    ops,
    font: '',
    measureText: (s) => ({ width: String(s).length * 8 }),
    scale() {}, fillRect() {}, strokeRect() {},
    fillText: (s) => ops.push(String(s)),
  }
}

describe('PNG yazıcısı (verilerden çizim)', () => {
  beforeEach(() => { dl.ok = true; dl.files = []; dl.blobs = [] })
  afterEach(() => { vi.restoreAllMocks(); restoreRealTimers() })

  it('wrapText satır sınırı ve "…"; satırdan uzun tek kelime kesilir', () => {
    const ctx = fakeCtx()
    const lines = X.wrapText(ctx, 'bir iki üç dört beş altı yedi sekiz dokuz on', 80, 2)
    expect(lines).toHaveLength(2)
    expect(lines[1].endsWith('…')).toBe(true)
    expect(X.wrapText(ctx, 'x'.repeat(50), 80, 1)[0].endsWith('…')).toBe(true)
    expect(X.wrapText(ctx, '', 80, 2)).toEqual([])
    const capped = X.wrapText(ctx, `${'y'.repeat(40)} a b c d e f g h`, 80, 1)
    expect(capped).toHaveLength(1)
    expect(capped[0].length).toBeLessThanOrEqual(10)
  })
  it('yükseklik sınırı: sığmayan kutular sayılır', () => {
    const many = { ...snap(), widgets: Array.from({ length: 24 }, (_, i) => ({ type: 'x', title: `K${i}`, tone: 'muted', toneLabel: '', state: 'ok',
      error: '', stat: null, scope: [], lines: Array.from({ length: 40 }, (_, j) => `satır ${j}`), linesMore: 0, foot: '' })) }
    const lay = X.layoutPng(fakeCtx(), many, tOf(EN))
    expect(lay.height).toBeLessThanOrEqual(X.PNG_MAX_HEIGHT)
    expect(lay.cut).toBeGreaterThan(0)
    expect(lay.items.length + lay.cut).toBe(24)
  })
  it('PNG indirilir; başlık, durumlar ve satırlar çizilir', async () => {
    const ctx = fakeCtx()
    const canvas = { width: 0, height: 0, getContext: () => ctx, toBlob: (cb) => cb(new Blob(['png'], { type: 'image/png' })) }
    const orig = document.createElement.bind(document)
    vi.spyOn(document, 'createElement').mockImplementation((tag) => (tag === 'canvas' ? canvas : orig(tag)))
    const t = tOf(EN)
    expect(await X.exportSnapshotPng(snap(), t)).toBe(true)
    expect(dl.files[0]).toMatch(/\.png$/)
    expect(canvas.width).toBe(X.PNG_WIDTH * X.PNG_SCALE)
    const drawn = ctx.ops.join('\n')
    expect(drawn).toContain('Gece panosu → TV')
    expect(drawn).toContain(t('mydash.snap.state.unloaded'))
    expect(drawn).toContain('a.example.com ✓')
  })
  it('tuval piksel sınırı: kısa panoda tam ölçek, uzun panoda alan ≤ PNG_MAX_PIXELS', () => {
    expect(X.pngScaleFor(400)).toBe(X.PNG_SCALE)
    const s = X.pngScaleFor(X.PNG_MAX_HEIGHT)
    expect(s).toBeLessThan(X.PNG_SCALE)
    expect(Math.floor(X.PNG_WIDTH * s) * Math.floor(X.PNG_MAX_HEIGHT * s)).toBeLessThanOrEqual(X.PNG_MAX_PIXELS)
    expect(X.pngScaleFor(0)).toBe(X.PNG_SCALE)
  })
  it('uzun panoda tuval alanı sınırı aşmaz', async () => {
    const ctx = fakeCtx()
    const canvas = { width: 0, height: 0, getContext: () => ctx, toBlob: (cb) => cb(new Blob(['png'], { type: 'image/png' })) }
    const orig = document.createElement.bind(document)
    vi.spyOn(document, 'createElement').mockImplementation((tag) => (tag === 'canvas' ? canvas : orig(tag)))
    const many = { ...snap(), widgets: Array.from({ length: 24 }, (_, i) => ({ type: 'x', title: `K${i}`, tone: 'muted', toneLabel: '', state: 'ok',
      error: '', stat: null, scope: [], lines: Array.from({ length: 40 }, (_, j) => `satır ${j}`), linesMore: 0, foot: '' })) }
    expect(await X.exportSnapshotPng(many, tOf(EN))).toBe(true)
    expect(canvas.width * canvas.height).toBeLessThanOrEqual(X.PNG_MAX_PIXELS)
    expect(canvas.height).toBeGreaterThan(0)
  })
  it('tarayıcı boş blob verirse PNG_EMPTY ile reddedilir, indirme yok', async () => {
    const canvas = { width: 0, height: 0, getContext: () => fakeCtx(), toBlob: (cb) => cb(null) }
    const orig = document.createElement.bind(document)
    vi.spyOn(document, 'createElement').mockImplementation((tag) => (tag === 'canvas' ? canvas : orig(tag)))
    await expect(X.exportSnapshotPng(snap(), tOf(EN))).rejects.toThrow('PNG_EMPTY')
    expect(dl.files).toEqual([])
  })
  it('toBlob hiç yanıt vermezse süre dolunca reddedilir; bağlam yoksa hata', async () => {
    vi.useFakeTimers()
    const canvas = { getContext: () => fakeCtx(), toBlob: () => {} }
    const orig = document.createElement.bind(document)
    vi.spyOn(document, 'createElement').mockImplementation((tag) => (tag === 'canvas' ? canvas : orig(tag)))
    const p = X.exportSnapshotPng(snap(), tOf(EN))
    const assertion = expect(p).rejects.toThrow('PNG_TIMEOUT')
    await vi.advanceTimersByTimeAsync(X.PNG_BLOB_TIMEOUT_MS + 10)
    await assertion
    canvas.getContext = () => null
    await expect(X.exportSnapshotPng(snap(), tOf(EN))).rejects.toThrow('CANVAS_UNAVAILABLE')
    expect(dl.files).toEqual([])
  })
})
