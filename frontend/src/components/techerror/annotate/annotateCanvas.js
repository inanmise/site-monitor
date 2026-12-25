/**
 * GÖRSEL DÜZENLEME — tarayıcı katmanı (2026-12-25, paket C): görseli çözer, önizlemeyi çizer, düzenlenmiş görseli özgün
 * çözünürlükte dosyaya döker. İşaretler piksellere gömülür; sunucuya yalnız düzenlenmiş dosya gider (EXIF vb. üst veri
 * tuvalden geçerken düşer). Saf kurallar `annotateModel.js`, çizim `annotateRender.js`.
 */

import { EDIT_JPEG_QUALITY, editedFileName, exportTypeFor, nextJpegQuality, textFont } from './annotateModel.js'
import { renderAnnotations } from './annotateRender.js'

/** Çözme / dışa aktarma hatası: `key` = i18n anahtarının son parçası (`te.ann.err.<key>`). */
export class AnnotateError extends Error {
  constructor(key, message) {
    super(message || key)
    this.name = 'AnnotateError'
    this.key = key
  }
}

const DECODE_TIMEOUT_MS = 30_000

function withTimeout(promise, ms, onTimeout) {
  let timer
  return Promise.race([
    promise,
    new Promise((_, reject) => {
      timer = setTimeout(() => { onTimeout?.(); reject(new AnnotateError('decode')) }, ms)
    }),
  ]).finally(() => clearTimeout(timer))
}

function decodeWithImage(file) {
  return new Promise((resolve, reject) => {
    let url
    try { url = URL.createObjectURL(file) } catch { reject(new AnnotateError('decode')); return }
    const img = new Image()
    img.decoding = 'async'
    img.onload = () => {
      const width = img.naturalWidth
      const height = img.naturalHeight
      resolve({
        source: img, width, height,
        close: () => { try { URL.revokeObjectURL(url) } catch { /* yok */ } img.src = '' },
      })
    }
    img.onerror = () => {
      try { URL.revokeObjectURL(url) } catch { /* yok */ }
      reject(new AnnotateError('decode'))
    }
    img.src = url
  })
}

/**
 * Görseli çözer (EXIF yönü uygulanır — ekranda görünen yön). Döner: `{ source, width, height, close() }`.
 * `createImageBitmap` yoksa ya da seçeneği tanımıyorsa `<img>` ile çözer. 30 sn'de bitmezse hata.
 */
export async function decodeImage(file) {
  if (!file) throw new AnnotateError('decode')
  const run = async () => {
    if (typeof createImageBitmap === 'function') {
      let bmp
      try {
        bmp = await createImageBitmap(file, { imageOrientation: 'from-image' })
      } catch (e) {
        if (e instanceof TypeError) {
          try { bmp = await createImageBitmap(file) } catch { bmp = null }
        } else {
          bmp = null
        }
      }
      if (bmp) {
        return { source: bmp, width: bmp.width, height: bmp.height, close: () => { try { bmp.close() } catch { /* yok */ } } }
      }
    }
    return decodeWithImage(file)
  }
  // Zaman aşımından SONRA biten çözme: bitmap bırakılır (bellekte sahipsiz kalmasın)
  let timedOut = false
  const pending = run()
  pending.then((o) => { if (timedOut) { try { o?.close?.() } catch { /* yok */ } } }, () => {})
  const out = await withTimeout(pending, DECODE_TIMEOUT_MS, () => { timedOut = true })
  if (!(out?.width > 0) || !(out?.height > 0)) {
    try { out?.close?.() } catch { /* yok */ }
    throw new AnnotateError('decode')
  }
  return out
}

let measureCtx = null
let measureTried = false

/** Metin genişliği (piksel): tuvalle ölçülür; tuval yoksa `null` (model tahmin eder). */
export function measureText(text, size) {
  if (!measureTried) {
    measureTried = true
    try {
      if (typeof document !== 'undefined' && typeof HTMLCanvasElement !== 'undefined'
        && !/jsdom/i.test(globalThis.navigator?.userAgent || '')) {
        measureCtx = document.createElement('canvas').getContext('2d')
      }
    } catch {
      measureCtx = null
    }
  }
  if (!measureCtx) return null
  try {
    measureCtx.font = textFont(size)
    return measureCtx.measureText(String(text ?? '')).width
  } catch {
    return null
  }
}

/**
 * Önizleme için ölçeklenmiş taban görsel (bir kez): her çizimde 12 MP'lik görseli yeniden küçültmek yerine bu kopya
 * kullanılır. Döner: tuval ya da (çizilemezse) `null`.
 */
export function makePreviewBase(decoded, cw, ch) {
  try {
    const c = document.createElement('canvas')
    c.width = Math.max(1, Math.round(cw))
    c.height = Math.max(1, Math.round(ch))
    const ctx = c.getContext('2d')
    if (!ctx) return null
    ctx.imageSmoothingEnabled = true
    ctx.imageSmoothingQuality = 'high'
    ctx.drawImage(decoded.source, 0, 0, c.width, c.height)
    return c
  } catch {
    return null
  }
}

/** Önizlemeyi çizer: taban + işaretler (`k` = önizleme pikseli / kaynak pikseli). */
export function drawPreview(canvas, base, list, k) {
  const ctx = canvas?.getContext?.('2d')
  if (!ctx || !base) return false
  ctx.clearRect(0, 0, canvas.width, canvas.height)
  ctx.drawImage(base, 0, 0, canvas.width, canvas.height)
  renderAnnotations(ctx, list, { k, cw: canvas.width, ch: canvas.height })
  return true
}

function toBlob(canvas, type, quality) {
  return new Promise((resolve, reject) => {
    try {
      canvas.toBlob((b) => (b ? resolve(b) : reject(new AnnotateError('export'))), type, quality)
    } catch {
      reject(new AnnotateError('export'))
    }
  })
}

/**
 * Düzenlenmiş görseli özgün çözünürlükte dosyaya döker. PNG kaynak → PNG, JPEG kaynak → JPEG (kalite 0,95; dosya
 * sunucu sınırını aşarsa 0,9 → 0,85 → 0,8 denenir — `EDIT_JPEG_QUALITIES`, en çok 4 kodlama). Çözünürlük burada hiç
 * değişmez: en düşük kalitede de aşan JPEG ya da aşan PNG böyle verilir, yuvanın hazırlama yolu boyutunu küçültür
 * (pencere bunu kaydederken söyler — `exceedsUploadLimit`).
 * Bir pikselleştirme bölgesi uygulanamazsa dosya ÜRETİLMEZ (hassas bölge açık kalırdı).
 */
export async function exportImage(decoded, list, { type, fileName } = {}) {
  const W = decoded?.width
  const H = decoded?.height
  if (!(W > 0) || !(H > 0)) throw new AnnotateError('export')
  const outType = exportTypeFor(type)
  const c = document.createElement('canvas')
  c.width = W
  c.height = H
  try {
    const ctx = c.getContext('2d')
    if (!ctx) throw new AnnotateError('memory')
    if (outType === 'image/jpeg') {
      ctx.fillStyle = '#ffffff'
      ctx.fillRect(0, 0, W, H)
    }
    ctx.imageSmoothingEnabled = false
    ctx.drawImage(decoded.source, 0, 0, W, H)
    const r = renderAnnotations(ctx, list, { k: 1, cw: W, ch: H })
    if (r.failed) throw new AnnotateError('pixelate')
    let quality = outType === 'image/jpeg' ? EDIT_JPEG_QUALITY : undefined
    let blob = await toBlob(c, outType, quality)
    // Sınırlı döngü: kalite listesi sonlu, her adım bir sonraki (daha düşük) kaliteye geçer
    for (let next = nextJpegQuality(outType, blob.size, quality); next != null; next = nextJpegQuality(outType, blob.size, quality)) {
      quality = next
      blob = await toBlob(c, outType, quality)
    }
    return new File([blob], editedFileName(fileName, outType), { type: outType, lastModified: Date.now() })
  } finally {
    c.width = 0
    c.height = 0
  }
}
