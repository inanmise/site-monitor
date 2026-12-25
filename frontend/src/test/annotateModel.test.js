import { describe, it, expect } from 'vitest'
import {
  COLORS, COVER_COLOR, DRAW_TOOLS, EDIT_JPEG_QUALITIES, EDIT_JPEG_QUALITY, EDIT_MAX_BYTES, HISTORY_MAX, centeredSize, createCentered,
  exceedsUploadLimit, keyResize, nextJpegQuality, MAX_TEXT_CHARS, TOOLS, arrowGeometry, boundsOf, canRedo, canUndo,
  cleanText, colorHex, createArrow, createHistory, createRect, createText, defaultsFor, dropBlankText, editedFileName,
  exportTypeFor, handleAt, handlesFor, hasChanges, hitTest, hitsAnnotation, intRect, isBlankText, keyStep, moveAnnotation,
  pixelateImageData, pushHistory, redoHistory, removeAnnotation, renderable, replaceAnnotation, resizeAnnotation,
  segmentDistance, textBox, textSizeFor, undoHistory, updateText,
} from '../components/techerror/annotate/annotateModel.js'
import { renderAnnotations, textBackground } from '../components/techerror/annotate/annotateRender.js'

// Görsel düzenleme (2026-12-25, paket C) — saf model: işaretler kaynak pikselinde, pikselleştirme kayıplı (iri blok).
const W = 1600
const H = 900
const measure = (text, size) => String(text).length * size * 0.5

describe('annotateModel — sabitler ve varsayılanlar', () => {
  it('araçlar, renkler, JPEG kalitesi ve geçmiş tavanı', () => {
    expect(TOOLS).toEqual(['pixelate', 'cover', 'box', 'arrow', 'text', 'select'])
    expect(DRAW_TOOLS).toEqual(['pixelate', 'cover', 'box', 'arrow'])
    expect(COLORS.map((c) => c.key)).toEqual(['red', 'yellow', 'blue', 'green', 'black', 'white'])
    expect(COVER_COLOR).toBe('#000000')
    expect(EDIT_JPEG_QUALITY).toBe(0.95)
    expect(HISTORY_MAX).toBe(100)
    expect(colorHex('blue')).toBe('#2563eb')
    expect(colorHex('yok')).toBe('#dc2626')
  })

  it('defaultsFor: büyük görselde kalın çizgi / iri blok, küçük görselde taban değerler', () => {
    expect(defaultsFor(W, H)).toEqual({ stroke: 5, textSize: 36, block: 40, minRect: 16 })
    expect(defaultsFor(200, 100)).toEqual({ stroke: 2, textSize: 14, block: 24, minRect: 4 })
    // 4K ekran görüntüsü: blok 96 (uzun kenarın kırkta biri), yazı 86
    expect(defaultsFor(3840, 2160)).toEqual({ stroke: 11, textSize: 86, block: 96, minRect: 16 })
    // Bozuk ölçü → 1 × 1
    expect(defaultsFor(NaN, undefined)).toEqual({ stroke: 2, textSize: 14, block: 24, minRect: 4 })
  })

  it('textSizeFor: temel boyun katı, en az 8', () => {
    expect(textSizeFor(36, 's')).toBe(27)
    expect(textSizeFor(36, 'm')).toBe(36)
    expect(textSizeFor(36, 'l')).toBe(54)
    expect(textSizeFor(36, 'bilinmeyen')).toBe(36)
    expect(textSizeFor(4, 's')).toBe(8)
  })
})

describe('annotateModel — işaret üretimi', () => {
  it('createRect: çapadan imlece, görselin içinde; türüne göre alanlar', () => {
    const box = createRect('box', 'a1', { x: 500, y: 400 }, { x: 100, y: 100 }, W, H)
    expect(box).toEqual({ id: 'a1', kind: 'box', x: 100, y: 100, w: 400, h: 300, color: '#dc2626', stroke: 5 })
    const pix = createRect('pixelate', 'a2', { x: 10, y: 10 }, { x: 2000, y: 2000 }, W, H)
    expect(pix).toEqual({ id: 'a2', kind: 'pixelate', x: 10, y: 10, w: 1590, h: 890, block: 40 })
    const cov = createRect('cover', 'a3', { x: 0, y: 0 }, { x: 5, y: 5 }, W, H)
    // Çok küçük sürükleme: en az minRect (16) kenar
    expect(cov).toEqual({ id: 'a3', kind: 'cover', x: 0, y: 0, w: 16, h: 16, color: '#000000' })
    expect(createRect('box', 'a4', { x: 0, y: 0 }, { x: 50, y: 50 }, W, H, { color: '#2563eb', stroke: 9 }).stroke).toBe(9)
  })

  it('createArrow: uçlar görselin içine sıkışır', () => {
    expect(createArrow('a1', { x: -5, y: 10 }, { x: 2000, y: 950 }, W, H)).toEqual({
      id: 'a1', kind: 'arrow', x1: 0, y1: 10, x2: 1600, y2: 900, color: '#dc2626', stroke: 5,
    })
  })

  it('createText: kutu ölçüsü ölçümle, görselin içine yerleşir; metin temizlenir', () => {
    const a = createText('t1', { x: 1590, y: 890 }, 'Gizli\nbilgi', W, H, { size: 20, measure })
    expect(a.text).toBe('Gizli bilgi')
    // genişlik 11 × 10 = 110, iç boşluk 6 → 122; satır 26 + 12 = 38
    expect(a.w).toBe(122)
    expect(a.h).toBe(38)
    expect(a.x).toBe(W - 122)
    expect(a.y).toBe(H - 38)
    expect(a.bg).toBe(true)
    expect(createText('t2', { x: 0, y: 0 }, '', W, H, { bg: false }).bg).toBe(false)
  })

  it('textBox: ölçüm yoksa / hata verirse uzunluktan tahmin', () => {
    expect(textBox('abcd', 10, () => { throw new Error('x') })).toEqual({ w: 24 + 6, h: 13 + 6 })
    expect(textBox('abcd', 10, null)).toEqual({ w: 30, h: 19 })
  })

  it('cleanText: satır sonu / sekme → boşluk, en çok 200 karakter, vekil çifti bölünmez', () => {
    expect(cleanText('a\r\nb\tc')).toBe('a b c')
    expect(Array.from(cleanText('x'.repeat(250))).length).toBe(MAX_TEXT_CHARS)
    const emoji = '😀'.repeat(250)
    const cut = cleanText(emoji)
    expect(Array.from(cut).length).toBe(MAX_TEXT_CHARS)
    expect(cut.endsWith('😀')).toBe(true)
  })

  it('updateText: metin / boy değişince kutu yeniden ölçülür ve sığdırılır', () => {
    const a = createText('t1', { x: 0, y: 0 }, 'ab', W, H, { size: 20, measure })
    const b = updateText(a, { text: 'abcdef' }, W, H, measure)
    expect(b.w).toBeGreaterThan(a.w)
    const c = updateText(b, { size: 40 }, W, H, measure)
    expect(c.h).toBeGreaterThan(b.h)
    // Yazı olmayan işarete dokunmaz
    const box = createRect('box', 'b', { x: 0, y: 0 }, { x: 40, y: 40 }, W, H)
    expect(updateText(box, { text: 'x' }, W, H, measure)).toBe(box)
  })
})

describe('annotateModel — isabet ve tutamaklar', () => {
  const box = { id: 'b', kind: 'box', x: 100, y: 100, w: 200, h: 100, color: '#dc2626', stroke: 4 }
  const arrow = { id: 'r', kind: 'arrow', x1: 0, y1: 0, x2: 100, y2: 0, color: '#dc2626', stroke: 4 }
  const blank = { id: 't', kind: 'text', x: 0, y: 0, w: 50, h: 20, text: '   ', size: 14 }

  it('hitsAnnotation: dikdörtgen içi + tolerans, ok gövdeye uzaklık, boş yazı isabet etmez', () => {
    expect(hitsAnnotation(box, { x: 150, y: 150 })).toBe(true)
    expect(hitsAnnotation(box, { x: 95, y: 150 })).toBe(false)
    expect(hitsAnnotation(box, { x: 95, y: 150 }, 6)).toBe(true)
    expect(hitsAnnotation(arrow, { x: 50, y: 2 })).toBe(true)
    expect(hitsAnnotation(arrow, { x: 50, y: 20 })).toBe(false)
    expect(hitsAnnotation(arrow, { x: 50, y: 20 }, 25)).toBe(true)
    expect(hitsAnnotation(blank, { x: 10, y: 10 })).toBe(false)
  })

  it('hitTest: en üstteki (listede sondaki) işaret', () => {
    const top = { ...box, id: 'top' }
    expect(hitTest([box, top], { x: 150, y: 150 })).toBe('top')
    expect(hitTest([box, top], { x: 5, y: 5 })).toBeNull()
    expect(hitTest(null, { x: 5, y: 5 })).toBeNull()
  })

  it('segmentDistance: uca ve gövdeye uzaklık; sıfır uzunluk', () => {
    expect(segmentDistance(50, 10, 0, 0, 100, 0)).toBe(10)
    expect(segmentDistance(-30, 40, 0, 0, 100, 0)).toBe(50)
    expect(segmentDistance(3, 4, 0, 0, 0, 0)).toBe(5)
  })

  it('handlesFor / handleAt: dikdörtgende sekiz, okta iki uç, yazıda yok', () => {
    expect(handlesFor(box).map((h) => h.key)).toEqual(['nw', 'n', 'ne', 'e', 'se', 's', 'sw', 'w'])
    expect(handlesFor(box).find((h) => h.key === 'se')).toEqual({ key: 'se', x: 300, y: 200 })
    expect(handlesFor(arrow)).toEqual([{ key: 'start', x: 0, y: 0 }, { key: 'end', x: 100, y: 0 }])
    expect(handlesFor(blank)).toEqual([])
    expect(handleAt(box, { x: 302, y: 198 }, 8)).toBe('se')
    expect(handleAt(box, { x: 150, y: 150 }, 8)).toBeNull()
    expect(handleAt(arrow, { x: 97, y: 1 }, 8)).toBe('end')
  })

  it('boundsOf: ok iki uçtan, dikdörtgen kendi kutusu', () => {
    expect(boundsOf({ kind: 'arrow', x1: 100, y1: 50, x2: 20, y2: 80 })).toEqual({ x: 20, y: 50, w: 80, h: 30 })
    expect(boundsOf(box)).toEqual({ x: 100, y: 100, w: 200, h: 100 })
    expect(boundsOf(null)).toBeNull()
  })
})

describe('annotateModel — taşıma ve boyutlandırma', () => {
  const box = { id: 'b', kind: 'box', x: 100, y: 100, w: 200, h: 100, color: '#dc2626', stroke: 4 }

  it('moveAnnotation: ölçü korunur, kenarda durur', () => {
    expect(moveAnnotation(box, 50, 20, W, H, 16)).toMatchObject({ x: 150, y: 120, w: 200, h: 100 })
    expect(moveAnnotation(box, 5000, 5000, W, H, 16)).toMatchObject({ x: 1400, y: 800, w: 200, h: 100 })
    const arrow = { id: 'r', kind: 'arrow', x1: 10, y1: 10, x2: 110, y2: 60, stroke: 3 }
    expect(moveAnnotation(arrow, -50, -50, W, H)).toMatchObject({ x1: 0, y1: 0, x2: 100, y2: 50 })
    const text = { id: 't', kind: 'text', x: 10, y: 10, w: 100, h: 30, text: 'a', size: 14 }
    expect(moveAnnotation(text, 9999, 0, W, H)).toMatchObject({ x: W - 100, y: 10 })
  })

  it('resizeAnnotation: karşı kenar sabit, en küçük kenar korunur; ok tutulan uçtan', () => {
    expect(resizeAnnotation(box, 'se', 50, 30, W, H, 16)).toMatchObject({ x: 100, y: 100, w: 250, h: 130 })
    expect(resizeAnnotation(box, 'nw', 500, 500, W, H, 16)).toMatchObject({ x: 284, y: 184, w: 16, h: 16 })
    expect(resizeAnnotation(box, 'w', -500, 0, W, H, 16)).toMatchObject({ x: 0, w: 300 })
    const arrow = { id: 'r', kind: 'arrow', x1: 10, y1: 10, x2: 110, y2: 60, stroke: 3 }
    expect(resizeAnnotation(arrow, 'end', 20, 5, W, H)).toMatchObject({ x1: 10, y1: 10, x2: 130, y2: 65 })
    expect(resizeAnnotation(arrow, 'start', -100, 0, W, H)).toMatchObject({ x1: 0 })
    expect(resizeAnnotation(arrow, 'se', 10, 10, W, H)).toBe(arrow)
    const text = { id: 't', kind: 'text', x: 0, y: 0, w: 10, h: 10, text: 'a' }
    expect(resizeAnnotation(text, 'se', 10, 10, W, H)).toBe(text)
  })

  it('replaceAnnotation / removeAnnotation: bulunamazsa aynı liste', () => {
    const l = [box]
    expect(replaceAnnotation(l, { ...box, x: 5 })[0].x).toBe(5)
    expect(replaceAnnotation(l, { id: 'yok' })).toBe(l)
    expect(removeAnnotation(l, 'b')).toEqual([])
    expect(removeAnnotation(l, 'yok')).toBe(l)
  })

  it('keyStep: ekranda 1 / 10 px kadar kaynak pikseli', () => {
    expect(keyStep(1)).toBe(1)
    expect(keyStep(0.25)).toBe(4)
    expect(keyStep(0.25, true)).toBe(40)
    expect(keyStep(2)).toBe(1)
    expect(keyStep(0)).toBe(1)
  })
})

describe('annotateModel — değişiklik ve geçmiş', () => {
  const a1 = { id: 'a1', kind: 'box', x: 0, y: 0, w: 20, h: 20, color: '#dc2626', stroke: 2 }
  const blank = { id: 't1', kind: 'text', x: 0, y: 0, w: 20, h: 20, text: '  ', size: 14 }

  it('boş yazı çizilmez, değişiklik sayılmaz', () => {
    expect(isBlankText(blank)).toBe(true)
    expect(isBlankText(a1)).toBe(false)
    expect(renderable([a1, blank])).toEqual([a1])
    expect(hasChanges([blank])).toBe(false)
    expect(hasChanges([blank, a1])).toBe(true)
    expect(hasChanges(null)).toBe(false)
  })

  it('pushHistory / undo / redo: ileri silinir, aynı liste adım açmaz', () => {
    let h = createHistory()
    expect(canUndo(h)).toBe(false)
    h = pushHistory(h, [a1])
    expect(canUndo(h)).toBe(true)
    expect(pushHistory(h, h.present)).toBe(h)
    h = undoHistory(h)
    expect(h.present).toEqual([])
    expect(canRedo(h)).toBe(true)
    h = redoHistory(h)
    expect(h.present).toEqual([a1])
    h = undoHistory(h)
    h = pushHistory(h, [blank])
    expect(canRedo(h)).toBe(false)
    expect(undoHistory(createHistory())).toEqual(createHistory())
    const r = createHistory()
    expect(redoHistory(r)).toBe(r)
  })

  it('coalesce: aynı anahtarla yazarken tek adım', () => {
    let h = pushHistory(createHistory(), [{ ...blank, text: '' }], { coalesce: 'text:t1' })
    h = pushHistory(h, [{ ...blank, text: 'G' }], { coalesce: 'text:t1' })
    h = pushHistory(h, [{ ...blank, text: 'Gi' }], { coalesce: 'text:t1' })
    expect(h.past).toHaveLength(1)
    expect(h.present[0].text).toBe('Gi')
    h = pushHistory(h, [a1], { coalesce: 'style:a1' })
    expect(h.past).toHaveLength(2)
  })

  it('geçmiş HISTORY_MAX adımda kesilir', () => {
    let h = createHistory()
    for (let i = 0; i < HISTORY_MAX + 20; i += 1) h = pushHistory(h, [{ ...a1, x: i }])
    expect(h.past).toHaveLength(HISTORY_MAX)
    expect(h.present[0].x).toBe(HISTORY_MAX + 19)
  })

  it('dropBlankText: bu adımda konan boş yazı iz bırakmaz; eski boş yazı ayrı adımla silinir', () => {
    let h = pushHistory(createHistory(), [a1])
    h = pushHistory(h, [a1, blank], { coalesce: 'text:t1' })
    const dropped = dropBlankText(h, 't1')
    expect(dropped.present).toEqual([a1])
    expect(dropped.past).toHaveLength(1)
    // Başka bir adım araya girdiyse silme ayrı adım
    const h2 = pushHistory(h, [blank, a1])
    const d2 = dropBlankText(h2, 't1')
    expect(d2.present).toEqual([a1])
    expect(d2.past).toHaveLength(h2.past.length + 1)
    // Dolu yazı / bilinmeyen kimlik: aynı geçmiş
    const full = pushHistory(createHistory(), [{ ...blank, text: 'x' }])
    expect(dropBlankText(full, 't1')).toBe(full)
    expect(dropBlankText(full, 'yok')).toBe(full)
  })
})

describe('annotateModel — pikselleştirme kayıplı', () => {
  function rgba(w, h, fn) {
    const d = new Uint8ClampedArray(w * h * 4)
    for (let y = 0; y < h; y += 1) {
      for (let x = 0; x < w; x += 1) {
        const [r, g, b, a] = fn(x, y)
        const i = (y * w + x) * 4
        d[i] = r; d[i + 1] = g; d[i + 2] = b; d[i + 3] = a
      }
    }
    return d
  }

  it('her blok tek renge boyanır (ortalama); bloktaki özgün değerler kalmaz', () => {
    const w = 20
    const h = 10
    // Satranç tahtası: her piksel siyah ya da beyaz — metin benzeri yüksek kontrast
    const d = rgba(w, h, (x, y) => ((x + y) % 2 ? [255, 255, 255, 255] : [0, 0, 0, 255]))
    pixelateImageData(d, w, h, 8)
    const blocks = [[0, 8, 0, 8], [8, 16, 0, 8], [16, 20, 0, 8], [0, 8, 8, 10], [8, 16, 8, 10], [16, 20, 8, 10]]
    for (const [x0, x1, y0, y1] of blocks) {
      const first = Array.from(d.slice((y0 * w + x0) * 4, (y0 * w + x0) * 4 + 4))
      for (let y = y0; y < y1; y += 1) {
        for (let x = x0; x < x1; x += 1) {
          const i = (y * w + x) * 4
          expect(Array.from(d.slice(i, i + 4))).toEqual(first)
        }
      }
      // Satranç tahtası ortalaması gri — ne saf siyah ne saf beyaz kalır
      expect(first[0]).toBeGreaterThan(60)
      expect(first[0]).toBeLessThan(200)
      expect(first[3]).toBe(255)
    }
  })

  it('renk alfa ağırlıklı: saydam piksel ortalamayı kirletmez', () => {
    const d = rgba(2, 1, (x) => (x === 0 ? [200, 10, 10, 255] : [0, 255, 0, 0]))
    pixelateImageData(d, 2, 1, 2)
    expect(Array.from(d)).toEqual([200, 10, 10, 128, 200, 10, 10, 128])
  })

  it('bozuk girdi dokunulmadan döner', () => {
    const d = new Uint8ClampedArray(8)
    expect(pixelateImageData(d, 0, 0, 8)).toBe(d)
    expect(pixelateImageData(d, 10, 10, 8)).toBe(d)
    expect(pixelateImageData(null, 1, 1, 1)).toBeNull()
  })

  it('intRect: kenarlar ayrı yuvarlanır, görselin içinde', () => {
    expect(intRect({ x: 10.4, y: 10.6, w: 20.2, h: 5.1 }, W, H)).toEqual({ x: 10, y: 11, w: 21, h: 5 })
    expect(intRect({ x: -10, y: -10, w: 30, h: 30 }, 15, 15)).toEqual({ x: 0, y: 0, w: 15, h: 15 })
    expect(intRect({ x: 2000, y: 0, w: 10, h: 10 }, W, H)).toEqual({ x: 1600, y: 0, w: 0, h: 10 })
  })
})

describe('annotateModel — dışa aktarma kararı', () => {
  it('exportTypeFor: JPEG → JPEG, öteki her şey → PNG', () => {
    expect(exportTypeFor('image/jpeg')).toBe('image/jpeg')
    expect(exportTypeFor('IMAGE/JPG')).toBe('image/jpeg')
    expect(exportTypeFor('image/png')).toBe('image/png')
    expect(exportTypeFor('image/webp')).toBe('image/png')
    expect(exportTypeFor(undefined)).toBe('image/png')
  })

  it('editedFileName: ASCII gövde + -duzenlendi + türün uzantısı; tekrar eklenmez', () => {
    expect(editedFileName('Aylık grafik.png', 'image/png')).toBe('Aylik-grafik-duzenlendi.png')
    expect(editedFileName('İşlem Özeti.JPEG', 'image/jpeg')).toBe('Islem-Ozeti-duzenlendi.jpg')
    expect(editedFileName('rapor-duzenlendi.png', 'image/png')).toBe('rapor-duzenlendi.png')
    expect(editedFileName('', 'image/png')).toBe('gorsel-duzenlendi.png')
    expect(editedFileName('çşğ.png', 'image/webp')).toBe('csg-duzenlendi.png')
    expect(editedFileName('x'.repeat(200), 'image/png')).toBe(`${'x'.repeat(80)}-duzenlendi.png`)
  })

  it('JPEG kalitesi 5 MB üstünde 0,95 → 0,9 → 0,85 → 0,8 adımlarıyla düşer; PNG ve sınır altı dokunulmaz', () => {
    expect(EDIT_MAX_BYTES).toBe(5 * 1024 * 1024)
    expect(EDIT_JPEG_QUALITIES).toEqual([0.95, 0.9, 0.85, 0.8])
    const big = EDIT_MAX_BYTES + 1
    expect(nextJpegQuality('image/jpeg', big, 0.95)).toBe(0.9)
    expect(nextJpegQuality('image/jpeg', big, 0.9)).toBe(0.85)
    expect(nextJpegQuality('image/jpeg', big, 0.85)).toBe(0.8)
    // En düşük basamakta durur (sınırsız döngü yok)
    expect(nextJpegQuality('image/jpeg', big, 0.8)).toBeNull()
    expect(nextJpegQuality('image/jpeg', EDIT_MAX_BYTES, 0.95)).toBeNull()
    expect(nextJpegQuality('image/png', big, 0.95)).toBeNull()
    expect(nextJpegQuality('image/jpeg', NaN, 0.95)).toBeNull()
    expect(nextJpegQuality('image/jpeg', big, 0.5)).toBeNull()
  })

  it('exceedsUploadLimit: yalnız 5 MB üstü dosya', () => {
    expect(exceedsUploadLimit({ size: EDIT_MAX_BYTES + 1 })).toBe(true)
    expect(exceedsUploadLimit({ size: EDIT_MAX_BYTES })).toBe(false)
    expect(exceedsUploadLimit(null)).toBe(false)
    expect(exceedsUploadLimit({})).toBe(false)
  })
})

describe('annotateModel — klavyeyle ekleme ve boyutlandırma', () => {
  it('centeredSize: kısa kenarın dörtte biri, en az minRect, en çok kısa kenar', () => {
    expect(centeredSize(W, H, 16)).toBe(225)
    expect(centeredSize(40, 20, 16)).toBe(16)
    expect(centeredSize(10, 8, 16)).toBe(8)
    expect(centeredSize(NaN, NaN, undefined)).toBe(1)
  })

  it('createCentered: dikdörtgen türleri ortada kare, ok karenin köşegeni; yazı / seç için null', () => {
    const opts = { minRect: 16, color: '#2563eb', stroke: 5, block: 40 }
    expect(createCentered('cover', 'c1', W, H, opts)).toEqual({ id: 'c1', kind: 'cover', x: 688, y: 338, w: 225, h: 225, color: '#000000' })
    expect(createCentered('pixelate', 'c2', W, H, opts)).toEqual({ id: 'c2', kind: 'pixelate', x: 688, y: 338, w: 225, h: 225, block: 40 })
    expect(createCentered('box', 'c3', W, H, opts)).toMatchObject({ kind: 'box', x: 688, y: 338, w: 225, h: 225, color: '#2563eb', stroke: 5 })
    expect(createCentered('arrow', 'c4', W, H, opts)).toMatchObject({ kind: 'arrow', x1: 688, y1: 563, x2: 913, y2: 338 })
    expect(createCentered('text', 'c5', W, H, opts)).toBeNull()
    expect(createCentered('select', 'c6', W, H, opts)).toBeNull()
    // Küçük görsel: görselin içinde kalır
    const tiny = createCentered('cover', 'c7', 10, 8, { minRect: 16 })
    expect(tiny.x).toBeGreaterThanOrEqual(0)
    expect(tiny.x + tiny.w).toBeLessThanOrEqual(10)
    expect(tiny.y + tiny.h).toBeLessThanOrEqual(8)
  })

  it('keyResize: dikdörtgende sağ alt köşe, okta bitiş ucu; sol üst sabit, görselin içinde, yazı aynen', () => {
    const r = { id: 'r', kind: 'box', x: 100, y: 100, w: 200, h: 100, color: '#dc2626', stroke: 5 }
    expect(keyResize(r, 10, 0, W, H, 16)).toMatchObject({ x: 100, y: 100, w: 210, h: 100 })
    expect(keyResize(r, 0, -500, W, H, 16)).toMatchObject({ x: 100, y: 100, w: 200, h: 16 })
    expect(keyResize(r, 5000, 0, W, H, 16)).toMatchObject({ x: 100, w: 1500 })
    const ar = { id: 'o', kind: 'arrow', x1: 10, y1: 10, x2: 50, y2: 50 }
    expect(keyResize(ar, 10, -10, W, H, 16)).toMatchObject({ x1: 10, y1: 10, x2: 60, y2: 40 })
    const tx = { id: 't', kind: 'text', x: 0, y: 0, w: 10, h: 10, text: 'a', size: 20 }
    expect(keyResize(tx, 10, 10, W, H, 16)).toBe(tx)
  })
})

describe('annotateRender — sahte bağlam', () => {
  function fakeCtx(w, h) {
    const calls = []
    const data = new Uint8ClampedArray(w * h * 4)
    for (let i = 0; i < data.length; i += 4) { data[i] = (i / 4) % 256; data[i + 3] = 255 }
    const ctx = {
      canvas: { width: w, height: h },
      calls,
      data,
      save: () => calls.push('save'),
      restore: () => calls.push('restore'),
      fillRect: (...a) => calls.push(['fillRect', ctx.fillStyle, ...a]),
      strokeRect: (...a) => calls.push(['strokeRect', ctx.strokeStyle, ctx.lineWidth, ...a]),
      beginPath: () => calls.push('beginPath'),
      moveTo: () => {},
      lineTo: () => {},
      closePath: () => {},
      stroke: () => calls.push('stroke'),
      fill: () => calls.push('fill'),
      fillText: (...a) => calls.push(['fillText', ctx.fillStyle, ctx.font, ...a]),
      getImageData: (x, y, rw, rh) => {
        const out = new Uint8ClampedArray(rw * rh * 4)
        for (let yy = 0; yy < rh; yy += 1) {
          for (let xx = 0; xx < rw; xx += 1) {
            const s = ((y + yy) * w + (x + xx)) * 4
            const t = (yy * rw + xx) * 4
            out.set(data.slice(s, s + 4), t)
          }
        }
        calls.push(['getImageData', x, y, rw, rh])
        return { data: out, width: rw, height: rh }
      },
      putImageData: (img, x, y) => {
        for (let yy = 0; yy < img.height; yy += 1) {
          for (let xx = 0; xx < img.width; xx += 1) {
            const s = (yy * img.width + xx) * 4
            const t = ((y + yy) * w + (x + xx)) * 4
            data.set(img.data.slice(s, s + 4), t)
          }
        }
        calls.push(['putImageData', x, y])
      },
    }
    return ctx
  }

  it('sıra = liste sırası; kaplama siyah dolgu, kutu kendi renginde, yazı arka planlı', () => {
    const ctx = fakeCtx(100, 100)
    const list = [
      { id: '1', kind: 'cover', x: 0, y: 0, w: 10, h: 10, color: '#000000' },
      { id: '2', kind: 'box', x: 20, y: 20, w: 30, h: 30, color: '#2563eb', stroke: 4 },
      { id: '3', kind: 'text', x: 5, y: 60, w: 40, h: 20, text: 'Gizli', size: 10, color: '#dc2626', bg: true },
      { id: '4', kind: 'text', x: 5, y: 60, w: 40, h: 20, text: '  ', size: 10, color: '#dc2626', bg: true },
    ]
    const r = renderAnnotations(ctx, list, { k: 1, cw: 100, ch: 100 })
    expect(r).toEqual({ drawn: 3, failed: false })
    const draws = ctx.calls.filter((c) => Array.isArray(c))
    expect(draws[0]).toEqual(['fillRect', '#000000', 0, 0, 10, 10])
    expect(draws[1]).toEqual(['strokeRect', '#2563eb', 4, 22, 22, 26, 26])
    expect(draws[2][0]).toBe('fillRect')
    expect(draws[2][1]).toBe(textBackground('#dc2626'))
    expect(draws[3][0]).toBe('fillText')
    expect(draws[3][3]).toBe('Gizli')
    expect(ctx.calls.filter((c) => c === 'save')).toHaveLength(3)
    expect(ctx.calls.filter((c) => c === 'restore')).toHaveLength(3)
  })

  it('pikselleştirme bağlamın piksellerini bloklara çevirir (ölçekli bölge)', () => {
    const ctx = fakeCtx(40, 20)
    const r = renderAnnotations(ctx, [{ id: 'p', kind: 'pixelate', x: 0, y: 0, w: 10, h: 5, block: 4 }], { k: 2, cw: 40, ch: 20 })
    expect(r.failed).toBe(false)
    expect(ctx.calls.find((c) => Array.isArray(c) && c[0] === 'getImageData')).toEqual(['getImageData', 0, 0, 20, 10])
    // İlk 8 × 8 blok tek değer
    const v = ctx.data[0]
    for (let y = 0; y < 8; y += 1) for (let x = 0; x < 8; x += 1) expect(ctx.data[(y * 40 + x) * 4]).toBe(v)
  })

  it('pikseller okunamazsa failed: true (dışa aktarma dosya üretmez)', () => {
    const ctx = fakeCtx(10, 10)
    ctx.getImageData = () => { throw new Error('tainted') }
    expect(renderAnnotations(ctx, [{ id: 'p', kind: 'pixelate', x: 0, y: 0, w: 5, h: 5, block: 2 }], { k: 1 }).failed).toBe(true)
  })

  it('ok: gövde + üçgen baş; geometri ucu delmez', () => {
    const ctx = fakeCtx(200, 200)
    renderAnnotations(ctx, [{ id: 'a', kind: 'arrow', x1: 10, y1: 10, x2: 110, y2: 10, color: '#dc2626', stroke: 4 }], { k: 1 })
    expect(ctx.calls.filter((c) => c === 'stroke')).toHaveLength(1)
    expect(ctx.calls.filter((c) => c === 'fill')).toHaveLength(1)
    const g = arrowGeometry({ x1: 10, y1: 10, x2: 110, y2: 10, stroke: 4 }, 1)
    expect(g.tip).toEqual({ x: 110, y: 10 })
    expect(g.shaftEnd.x).toBeLessThan(110)
    expect(g.head).toBe(16)
  })

  it('textBackground: açık metne koyu, koyu metne açık zemin', () => {
    expect(textBackground('#ffffff')).toMatch(/^rgba\(17/)
    expect(textBackground('#FACC15')).toMatch(/^rgba\(17/)
    expect(textBackground('#dc2626')).toMatch(/^rgba\(255/)
  })
})
