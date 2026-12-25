/**
 * GÖRSEL DÜZENLEME — saf model (2026-12-25, paket C, kullanıcı onayı: "Yüklenen görselde bulanıklaştırma, kutu, ok ve
 * yazı ekleme. Hassas bilgiyi kapatmak için. İşlem tarayıcıda yapılır, görsel sunucuya düzenlenmiş hâliyle gider.").
 *
 * <p>İşaretler HER ZAMAN kaynak piksellerinde tutulur (görselin gerçek çözünürlüğü); ekrandaki çizim yalnız ölçekle
 * çarpılır. Liste sırası çizim sırasıdır (sonraki üsttedir). Pikselleştirme KAYIPLIDIR ama "geri çıkarılamaz" değildir:
 * bölge, bölgenin sol üst köşesine hizalı bloklara bölünür ve her blok tek renge (ortalamaya) boyanır — dışa aktarılan
 * dosyada bloğun içindeki özgün piksellerden hiçbiri kalmaz; yine de kısa, bilinen yazı tipindeki metin (parola, anahtar,
 * kimlik numarası) blok ortalamalarından tahminle geri bulunabilir (Depix türü saldırı). Bu yüzden blok iri tutulur ve
 * arayüz böyle bilgiler için düz "Kapat" aracını önerir. DOM / tuval yok — tamamı birim testli (`annotateModel.test.js`).
 */

import { HANDLES, drawRect, moveRect, resizeRect } from '../capture/captureModel.js'
import { SERVER_IMAGE } from '../imagePrep.js'

/** Araçlar (sıra = araç çubuğu sırası). */
export const TOOLS = Object.freeze(['pixelate', 'cover', 'box', 'arrow', 'text', 'select'])
/** Çizim araçları (sürükleyerek yeni işaret). `text` tıklamayla yazı koyar; `select` seçer / taşır. */
export const DRAW_TOOLS = Object.freeze(['pixelate', 'cover', 'box', 'arrow'])
/** Renk seçenekleri (kutu, ok, yazı). Kaplama hep siyahtır (okunur kalan iz bırakmaz). */
export const COLORS = Object.freeze([
  Object.freeze({ key: 'red', hex: '#dc2626' }),
  Object.freeze({ key: 'yellow', hex: '#facc15' }),
  Object.freeze({ key: 'blue', hex: '#2563eb' }),
  Object.freeze({ key: 'green', hex: '#16a34a' }),
  Object.freeze({ key: 'black', hex: '#000000' }),
  Object.freeze({ key: 'white', hex: '#ffffff' }),
])
export const COVER_COLOR = '#000000'
/** Yazı boyları (temel boyun katı). */
export const TEXT_SIZES = Object.freeze([
  Object.freeze({ key: 's', factor: 0.75 }),
  Object.freeze({ key: 'm', factor: 1 }),
  Object.freeze({ key: 'l', factor: 1.5 }),
])
/** JPEG kaynak düzenlenince yine JPEG'e bu kaliteyle yazılır (yükleme hattının kalitesiyle aynı). */
export const EDIT_JPEG_QUALITY = 0.95
/**
 * JPEG çıktı sunucu sınırını (`SERVER_IMAGE.maxBytes`, 5 MB) aşarsa sırayla denenen kaliteler. Çözünürlük değişmez; en
 * düşük kalitede de aşarsa dosya böyle verilir ve yuvanın hazırlama yolu (`prepareImage`) boyutu küçültür.
 */
export const EDIT_JPEG_QUALITIES = Object.freeze([EDIT_JPEG_QUALITY, 0.9, 0.85, 0.8])
/** Düzenlenmiş dosyanın sunucu sınırı (yuvanın hazırlama yolu bunun üstünü küçültür). */
export const EDIT_MAX_BYTES = SERVER_IMAGE.maxBytes

/**
 * JPEG çıktının bir sonraki denenecek kalitesi: dosya sınırı aşıyorsa ve sırada daha düşük kalite varsa o, aksi hâlde
 * `null` (PNG'de hep `null` — PNG kayıpsızdır, kalite yok).
 */
export function nextJpegQuality(type, size, quality) {
  if (type !== 'image/jpeg' || !(finite(size) > EDIT_MAX_BYTES)) return null
  const i = EDIT_JPEG_QUALITIES.indexOf(quality)
  return i >= 0 && i < EDIT_JPEG_QUALITIES.length - 1 ? EDIT_JPEG_QUALITIES[i + 1] : null
}

/** Dışa aktarılan dosya sunucu sınırını aşıyor mu (yüklenirken boyutu küçültülecek)? */
export function exceedsUploadLimit(file) {
  return finite(file?.size) > EDIT_MAX_BYTES
}
/** Geri al adımı tavanı. */
export const HISTORY_MAX = 100
/** Bir görselde en çok işaret (çizim maliyeti sınırlı kalsın). */
export const MAX_ANNOTATIONS = 200
/** Yazı etiketinin en çok karakteri. */
export const MAX_TEXT_CHARS = 200
/** Yazı yazı tipi (önizleme ve dışa aktarma aynı). */
export const TEXT_FONT_FAMILY = 'system-ui, -apple-system, "Segoe UI", Roboto, sans-serif'

const clamp = (v, lo, hi) => Math.min(hi, Math.max(lo, v))
const finite = (v, d = 0) => (Number.isFinite(v) ? v : d)
const RECT_KINDS = new Set(['pixelate', 'cover', 'box'])

/** İşaret dikdörtgen türünde mi (pikselleştirme, kaplama, kutu)? */
export function isRectKind(kind) {
  return RECT_KINDS.has(kind)
}

/**
 * Görselin boyuna göre varsayılanlar: çizgi kalınlığı, yazı temel boyu, pikselleştirme bloğu, en küçük işaret kenarı.
 * Büyük ekran görüntüsünde 2 px'lik çizgi ya da 8 px'lik blok görünmez kalırdı. Blok bilerek İRİ (en az 24 px, uzun
 * kenarın kırkta biri): küçük blokta harf şekilleri ortalamalardan tahmin edilebilir (Depix türü geri bulma).
 */
export function defaultsFor(W, H) {
  const w = Math.max(1, finite(W, 1))
  const h = Math.max(1, finite(H, 1))
  const short = Math.min(w, h)
  const long = Math.max(w, h)
  return {
    stroke: Math.max(2, Math.round(short / 200)),
    textSize: clamp(Math.round(short / 25), 14, 160),
    block: Math.max(24, Math.round(long / 40)),
    minRect: clamp(Math.round(short / 50), 4, 16),
  }
}

/** Yazı boyu: temel boy × seçilen boy katsayısı (en az 8 px). */
export function textSizeFor(base, sizeKey) {
  const f = TEXT_SIZES.find((s) => s.key === sizeKey)?.factor ?? 1
  return Math.max(8, Math.round(finite(base, 16) * f))
}

/** Renk anahtarı → onaltılı renk (bilinmeyen → kırmızı). */
export function colorHex(key) {
  return COLORS.find((c) => c.key === key)?.hex || COLORS[0].hex
}

/** Yazı ölçüleri: iç boşluk ve satır yüksekliği (önizleme ve dışa aktarma aynı formülle). */
export function textMetrics(size) {
  const s = Math.max(1, finite(size, 16))
  return { pad: Math.round(s * 0.3), lineH: Math.round(s * 1.3) }
}

/** Yazı tipi tanımı (tuval `font`). */
export function textFont(size) {
  return `600 ${Math.max(1, Math.round(finite(size, 16)))}px ${TEXT_FONT_FAMILY}`
}

/**
 * Yazı kutusunun ölçüsü (kaynak pikselleri). `measure(text, size)` = metnin piksel genişliği (tuvalden; yoksa tahmin).
 */
export function textBox(text, size, measure) {
  const { pad, lineH } = textMetrics(size)
  let width = 0
  try { width = finite(measure?.(String(text ?? ''), size), 0) } catch { width = 0 }
  if (!(width > 0)) width = String(text ?? '').length * size * 0.6
  return { w: Math.ceil(width) + 2 * pad, h: lineH + 2 * pad }
}

/** Metni etikete uygun kılar: satır sonları boşluğa döner, en çok `MAX_TEXT_CHARS` karakter (yarım vekil çifti yok). */
export function cleanText(raw) {
  const s = String(raw ?? '').replace(/[\r\n\t]+/g, ' ')
  const chars = Array.from(s)
  return chars.length > MAX_TEXT_CHARS ? chars.slice(0, MAX_TEXT_CHARS).join('') : s
}

/** Yazı boş mu (yalnız boşluk)? Boş yazı çizilmez, dışa aktarılmaz, değişiklik sayılmaz. */
export function isBlankText(a) {
  return a?.kind === 'text' && String(a.text ?? '').trim() === ''
}

/** Çizilen (dosyaya giren) işaretler: boş yazılar hariç. */
export function renderable(list) {
  return (Array.isArray(list) ? list : []).filter((a) => a && !isBlankText(a))
}

/** Düzenlemede kaydedilecek bir değişiklik var mı? */
export function hasChanges(list) {
  return renderable(list).length > 0
}

/** Dikdörtgen / yazı / ok için sınır kutusu (kaynak pikselleri). */
export function boundsOf(a) {
  if (!a) return null
  if (a.kind === 'arrow') {
    const x = Math.min(a.x1, a.x2)
    const y = Math.min(a.y1, a.y2)
    return { x, y, w: Math.abs(a.x2 - a.x1), h: Math.abs(a.y2 - a.y1) }
  }
  return { x: a.x, y: a.y, w: a.w, h: a.h }
}

/** Noktanın doğru parçasına uzaklığı. */
export function segmentDistance(px, py, x1, y1, x2, y2) {
  const dx = x2 - x1
  const dy = y2 - y1
  const len2 = dx * dx + dy * dy
  if (!(len2 > 0)) return Math.hypot(px - x1, py - y1)
  const t = clamp(((px - x1) * dx + (py - y1) * dy) / len2, 0, 1)
  return Math.hypot(px - (x1 + t * dx), py - (y1 + t * dy))
}

/** Nokta işaretin üstünde mi? `tol`: kaynak pikseli cinsinden tolerans (dokunmatikte büyük). */
export function hitsAnnotation(a, pt, tol = 0) {
  if (!a || !pt) return false
  const t = Math.max(0, finite(tol))
  if (a.kind === 'arrow') {
    return segmentDistance(pt.x, pt.y, a.x1, a.y1, a.x2, a.y2) <= Math.max(t, finite(a.stroke, 1) / 2 + 1)
  }
  if (isBlankText(a)) return false
  return pt.x >= a.x - t && pt.x <= a.x + a.w + t && pt.y >= a.y - t && pt.y <= a.y + a.h + t
}

/** En üstteki (listede sondaki) isabet eden işaretin kimliği; yoksa `null`. */
export function hitTest(list, pt, tol = 0) {
  const arr = Array.isArray(list) ? list : []
  for (let i = arr.length - 1; i >= 0; i -= 1) {
    if (hitsAnnotation(arr[i], pt, tol)) return arr[i].id
  }
  return null
}

/** Tutamaklar: dikdörtgende sekiz pusula yönü, okta iki uç, yazıda yok (boyu araç çubuğundan değişir). */
export function handlesFor(a) {
  if (!a) return []
  if (a.kind === 'arrow') return [{ key: 'start', x: a.x1, y: a.y1 }, { key: 'end', x: a.x2, y: a.y2 }]
  if (!isRectKind(a.kind)) return []
  const pos = {
    nw: [0, 0], n: [0.5, 0], ne: [1, 0], e: [1, 0.5], se: [1, 1], s: [0.5, 1], sw: [0, 1], w: [0, 0.5],
  }
  return HANDLES.map((key) => ({ key, x: a.x + a.w * pos[key][0], y: a.y + a.h * pos[key][1] }))
}

/** Noktaya `tol` içinde en yakın tutamak; yoksa `null`. */
export function handleAt(a, pt, tol = 0) {
  if (!a || !pt) return null
  let best = null
  let bestD = Infinity
  for (const h of handlesFor(a)) {
    const d = Math.hypot(pt.x - h.x, pt.y - h.y)
    if (d <= tol && d < bestD) { best = h.key; bestD = d }
  }
  return best
}

/** Yeni dikdörtgen işaret (pikselleştirme / kaplama / kutu): çapadan imlece, görselin içinde. */
export function createRect(kind, id, anchor, point, W, H, opts = {}) {
  const d = defaultsFor(W, H)
  const r = drawRect(anchor, point, W, H, opts.minRect ?? d.minRect)
  const a = { id, kind, x: r.x, y: r.y, w: r.w, h: r.h }
  if (kind === 'box') return { ...a, color: opts.color || COLORS[0].hex, stroke: opts.stroke ?? d.stroke }
  if (kind === 'pixelate') return { ...a, block: opts.block ?? d.block }
  return { ...a, color: COVER_COLOR }
}

/** Yeni ok: iki uç görselin içinde. */
export function createArrow(id, p1, p2, W, H, opts = {}) {
  const d = defaultsFor(W, H)
  return {
    id, kind: 'arrow',
    x1: clamp(finite(p1?.x), 0, W), y1: clamp(finite(p1?.y), 0, H),
    x2: clamp(finite(p2?.x), 0, W), y2: clamp(finite(p2?.y), 0, H),
    color: opts.color || COLORS[0].hex, stroke: opts.stroke ?? d.stroke,
  }
}

/**
 * Klavyeyle eklenen işaretin kenarı: görselin kısa kenarının dörtte biri (en az `minRect`, en çok kısa kenar).
 */
export function centeredSize(W, H, minRect) {
  const w = Math.max(1, finite(W, 1))
  const h = Math.max(1, finite(H, 1))
  const short = Math.min(w, h)
  const min = Math.max(1, finite(minRect, defaultsFor(w, h).minRect))
  return clamp(Math.round(short / 4), Math.min(min, short), short)
}

/**
 * Klavye (Enter / "Ortaya ekle") ile görselin ORTASINA yeni işaret (WCAG 2.1.1: fare olmadan da eklenebilsin).
 * Dikdörtgen türleri: kısa kenarın dörtte biri kadar kare; ok: o karenin sol altından sağ üstüne. Görselin içinde kalır.
 * Yazı için `createText` kullanılır (ölçüsü yazıya göre) — burada `null` döner.
 */
export function createCentered(kind, id, W, H, opts = {}) {
  const w = Math.max(1, finite(W, 1))
  const h = Math.max(1, finite(H, 1))
  const s = centeredSize(w, h, opts.minRect)
  const x1 = clamp(Math.round((w - s) / 2), 0, Math.max(0, w - s))
  const y1 = clamp(Math.round((h - s) / 2), 0, Math.max(0, h - s))
  const x2 = x1 + s
  const y2 = y1 + s
  if (kind === 'arrow') return createArrow(id, { x: x1, y: y2 }, { x: x2, y: y1 }, w, h, opts)
  if (isRectKind(kind)) return createRect(kind, id, { x: x1, y: y1 }, { x: x2, y: y2 }, w, h, opts)
  return null
}

/**
 * Klavyeyle boyutlandırma (Shift+Alt+ok): dikdörtgende sağ alt köşe ("se"), okta bitiş ucu oynar; sol / üst kenar sabit.
 * Yazı boyu araç çubuğundan değişir — burada aynen döner.
 */
export function keyResize(a, dx, dy, W, H, minRect) {
  if (!a) return a
  if (a.kind === 'arrow') return resizeAnnotation(a, 'end', dx, dy, W, H, minRect)
  if (isRectKind(a.kind)) return resizeAnnotation(a, 'se', dx, dy, W, H, minRect)
  return a
}

/** Yazı kutusunu görselin içine yerleştirir (kutu görselden büyükse sol / üst kenara dayanır). */
export function placeText(a, W, H) {
  return {
    ...a,
    x: clamp(finite(a.x), 0, Math.max(0, W - a.w)),
    y: clamp(finite(a.y), 0, Math.max(0, H - a.h)),
  }
}

/** Yeni yazı etiketi: tıklanan nokta sol üst köşe; ölçüsü `measure` ile. */
export function createText(id, point, text, W, H, opts = {}) {
  const size = opts.size ?? defaultsFor(W, H).textSize
  const t = cleanText(text)
  const box = textBox(t, size, opts.measure)
  return placeText({
    id, kind: 'text', x: finite(point?.x), y: finite(point?.y), w: box.w, h: box.h,
    text: t, size, color: opts.color || COLORS[0].hex, bg: opts.bg !== false,
  }, W, H)
}

/** Yazının metni / boyu değişince ölçüsü yeniden hesaplanır ve görselin içine yerleştirilir. */
export function updateText(a, patch, W, H, measure) {
  if (!a || a.kind !== 'text') return a
  const next = { ...a, ...patch }
  if (patch && 'text' in patch) next.text = cleanText(patch.text)
  const box = textBox(next.text, next.size, measure)
  return placeText({ ...next, w: box.w, h: box.h }, W, H)
}

/** Taşıma: ölçü korunur, görselin kenarında durur. */
export function moveAnnotation(a, dx, dy, W, H, minRect) {
  if (!a) return a
  const mx = finite(dx)
  const my = finite(dy)
  if (a.kind === 'arrow') {
    const lo = Math.min(a.x1, a.x2)
    const hi = Math.max(a.x1, a.x2)
    const top = Math.min(a.y1, a.y2)
    const bot = Math.max(a.y1, a.y2)
    const ex = clamp(mx, -lo, W - hi)
    const ey = clamp(my, -top, H - bot)
    return { ...a, x1: a.x1 + ex, y1: a.y1 + ey, x2: a.x2 + ex, y2: a.y2 + ey }
  }
  if (a.kind === 'text') return placeText({ ...a, x: a.x + mx, y: a.y + my }, W, H)
  const r = moveRect(a, mx, my, W, H, minRect ?? defaultsFor(W, H).minRect)
  return { ...a, ...r }
}

/** Tutamakla boyutlandırma (dikdörtgen: karşı kenar sabit; ok: tutulan uç). */
export function resizeAnnotation(a, handle, dx, dy, W, H, minRect) {
  if (!a) return a
  if (a.kind === 'arrow') {
    if (handle === 'start') return { ...a, x1: clamp(a.x1 + finite(dx), 0, W), y1: clamp(a.y1 + finite(dy), 0, H) }
    if (handle === 'end') return { ...a, x2: clamp(a.x2 + finite(dx), 0, W), y2: clamp(a.y2 + finite(dy), 0, H) }
    return a
  }
  if (!isRectKind(a.kind)) return a
  const r = resizeRect(a, handle, dx, dy, W, H, minRect ?? defaultsFor(W, H).minRect)
  return { ...a, ...r }
}

/** Listede bir işaretin yerine yenisi (kimlikle); bulunamazsa liste aynen döner. */
export function replaceAnnotation(list, next) {
  let found = false
  const out = list.map((a) => {
    if (a.id !== next?.id) return a
    found = true
    return next
  })
  return found ? out : list
}

/** İşaret silme (kimlikle). */
export function removeAnnotation(list, id) {
  const out = list.filter((a) => a.id !== id)
  return out.length === list.length ? list : out
}

/**
 * Ok başı: uç noktada üçgen ve gövdenin bittiği yer (gövde ucu üçgenin içinde biter — kalın çizginin başı ucu delmez).
 * Uzunluk çizgi kalınlığıyla büyür; ok gövdesinden uzun olamaz.
 */
export function arrowGeometry(a, k = 1) {
  const s = Math.max(1, finite(a?.stroke, 2) * k)
  const x1 = a.x1 * k
  const y1 = a.y1 * k
  const x2 = a.x2 * k
  const y2 = a.y2 * k
  const len = Math.hypot(x2 - x1, y2 - y1)
  const head = Math.min(Math.max(s * 4, 12 * Math.min(1, k * 4)), len)
  const ang = Math.atan2(y2 - y1, x2 - x1)
  const spread = 0.45                       // ≈ 26°
  const left = { x: x2 - head * Math.cos(ang - spread), y: y2 - head * Math.sin(ang - spread) }
  const right = { x: x2 - head * Math.cos(ang + spread), y: y2 - head * Math.sin(ang + spread) }
  const back = head * Math.cos(spread) * 0.85
  const shaftEnd = len > 0 ? { x: x2 - back * Math.cos(ang), y: y2 - back * Math.sin(ang) } : { x: x2, y: y2 }
  return { stroke: s, start: { x: x1, y: y1 }, shaftEnd, tip: { x: x2, y: y2 }, left, right, head }
}

/**
 * Tam sayı bölge: kenarlar ayrı yuvarlanır, görselin içinde, en az 1 px. Çizimde ve pikselleştirmede aynı bölge kullanılır.
 */
export function intRect(r, W, H) {
  const x1 = clamp(Math.round(finite(r?.x)), 0, Math.max(0, Math.floor(W)))
  const y1 = clamp(Math.round(finite(r?.y)), 0, Math.max(0, Math.floor(H)))
  const x2 = clamp(Math.round(finite(r?.x) + finite(r?.w)), 0, Math.max(0, Math.floor(W)))
  const y2 = clamp(Math.round(finite(r?.y) + finite(r?.h)), 0, Math.max(0, Math.floor(H)))
  return { x: x1, y: y1, w: Math.max(0, x2 - x1), h: Math.max(0, y2 - y1) }
}

/**
 * Pikselleştirme (yerinde): `data` = bölgenin RGBA pikselleri (`width` × `height`, ör. `getImageData` ile alınmış bölge).
 * Bölge sol üst köşesine hizalı `block` × `block` karelere bölünür; her karenin bütün pikselleri karenin ortalamasına
 * boyanır (renk alfa ağırlıklı — saydam pikselin rengi ortalamayı kirletmez). Kayıplı: kare içinde tek değer kalır (özgün pikseller
 * dosyada yoktur; kısa metin yine de ortalamalardan tahmin edilebilir — hassas bilgi için düz kaplama).
 */
export function pixelateImageData(data, width, height, block) {
  const w = Math.max(0, Math.floor(finite(width)))
  const h = Math.max(0, Math.floor(finite(height)))
  const b = Math.max(1, Math.floor(finite(block, 1)))
  if (!data || w === 0 || h === 0 || data.length < w * h * 4) return data
  for (let by = 0; by < h; by += b) {
    const yEnd = Math.min(h, by + b)
    for (let bx = 0; bx < w; bx += b) {
      const xEnd = Math.min(w, bx + b)
      let sr = 0
      let sg = 0
      let sb = 0
      let sa = 0
      let n = 0
      for (let y = by; y < yEnd; y += 1) {
        let i = (y * w + bx) * 4
        for (let x = bx; x < xEnd; x += 1) {
          const a = data[i + 3]
          sr += data[i] * a
          sg += data[i + 1] * a
          sb += data[i + 2] * a
          sa += a
          n += 1
          i += 4
        }
      }
      const r = sa > 0 ? Math.round(sr / sa) : 0
      const g = sa > 0 ? Math.round(sg / sa) : 0
      const bl = sa > 0 ? Math.round(sb / sa) : 0
      const al = n > 0 ? Math.round(sa / n) : 0
      for (let y = by; y < yEnd; y += 1) {
        let i = (y * w + bx) * 4
        for (let x = bx; x < xEnd; x += 1) {
          data[i] = r
          data[i + 1] = g
          data[i + 2] = bl
          data[i + 3] = al
          i += 4
        }
      }
    }
  }
  return data
}

/** Dışa aktarma türü: JPEG kaynak → JPEG (yüksek kalite), öteki her şey → PNG (kayıpsız). */
export function exportTypeFor(type) {
  const t = String(type || '').toLowerCase()
  return t === 'image/jpeg' || t === 'image/jpg' || t === 'image/pjpeg' ? 'image/jpeg' : 'image/png'
}

/**
 * Düzenlenmiş dosyanın adı: özgün adın gövdesi (ASCII harf / rakam / `-` / `_`; Türkçe harf sadeleşir), `-duzenlendi`
 * eki ve türün uzantısı. Ad boşsa "gorsel".
 */
export function editedFileName(fileName, type) {
  const ext = exportTypeFor(type) === 'image/jpeg' ? 'jpg' : 'png'
  const raw = String(fileName || '').replace(/\.[A-Za-z0-9]{1,5}$/, '')
  const folded = raw
    .replace(/[ıİ]/g, (c) => (c === 'ı' ? 'i' : 'I'))
    .normalize('NFKD').replace(/[̀-ͯ]/g, '')
  let base = folded.replace(/[^A-Za-z0-9_-]+/g, '-').replace(/-{2,}/g, '-').replace(/^[-_]+|[-_]+$/g, '').slice(0, 80)
  if (!base) base = 'gorsel'
  if (!/-duzenlendi$/i.test(base)) base = `${base}-duzenlendi`
  return `${base}.${ext}`
}

/* ------------------------------------------------------------------------------------------------------------------ */
/* Geri al / yinele                                                                                                    */
/* ------------------------------------------------------------------------------------------------------------------ */

/** Geçmiş: `present` = şu anki liste; `key` = son adımın birleştirme anahtarı (yazı yazarken her tuş ayrı adım olmasın). */
export function createHistory(initial = []) {
  return { past: [], present: Array.isArray(initial) ? initial : [], future: [], key: null }
}

/**
 * Yeni adım. Aynı liste → geçmiş aynen döner. `coalesce` verilmiş ve son adımın anahtarıyla aynıysa yeni adım açılmaz,
 * son adımın sonucu güncellenir. Geçmiş `HISTORY_MAX` adımda kesilir (en eski düşer). Yeni adım ileriyi siler.
 */
export function pushHistory(h, next, { coalesce = null } = {}) {
  if (!h || next === h.present) return h
  if (coalesce != null && h.key === coalesce && h.past.length > 0) {
    return { past: h.past, present: next, future: [], key: coalesce }
  }
  const past = [...h.past, h.present]
  if (past.length > HISTORY_MAX) past.splice(0, past.length - HISTORY_MAX)
  return { past, present: next, future: [], key: coalesce }
}

export function canUndo(h) {
  return !!h && h.past.length > 0
}

export function canRedo(h) {
  return !!h && h.future.length > 0
}

export function undoHistory(h) {
  if (!canUndo(h)) return h
  const past = h.past.slice(0, -1)
  return { past, present: h.past[h.past.length - 1], future: [h.present, ...h.future], key: null }
}

export function redoHistory(h) {
  if (!canRedo(h)) return h
  const [next, ...future] = h.future
  return { past: [...h.past, h.present], present: next, future, key: null }
}

/**
 * Boş kalan yazıyı geçmişten düşürür (seçim kalkınca): yazı bu son adımda konduysa (anahtar `text:<kimlik>`) adım hiç
 * yokmuş gibi geri alınır (geri al'da "hiçbir şey olmayan" adım kalmasın); değilse silme ayrı adım olur. Yazı yoksa ya da
 * boş değilse geçmiş aynen döner.
 */
export function dropBlankText(h, id) {
  const a = h?.present?.find((x) => x.id === id)
  if (!a || !isBlankText(a)) return h
  if (h.key === `text:${id}` && h.past.length > 0) {
    return { past: h.past.slice(0, -1), present: h.past[h.past.length - 1], future: [], key: null }
  }
  return pushHistory(h, removeAnnotation(h.present, id))
}

/** Klavye adımı (kaynak pikseli): ekranda 1 px (Shift 10 px) kadar — büyük görselde 1 kaynak pikseli görünmez kalırdı. */
export function keyStep(scale, shift = false) {
  const s = scale > 0 ? scale : 1
  return Math.max(1, Math.round((shift ? 10 : 1) / s))
}
