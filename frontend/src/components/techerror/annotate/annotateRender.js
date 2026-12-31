/**
 * GÖRSEL DÜZENLEME — çizici (2026-12-25, paket C). İşaretleri verilen 2B bağlama çizer; bağlam dışarıdan gelir (tarayıcıda
 * tuval, testte sahte bağlam). `k` = kaynak pikseli başına bağlam pikseli: dışa aktarmada 1 (özgün çözünürlük),
 * önizlemede ekran ölçeği × cihaz piksel oranı. Sıra = liste sırası; pikselleştirme kendisinden ÖNCE çizilen her şeyi
 * (görsel + önceki işaretler) bloklara çevirir.
 */

import {
  COVER_COLOR, arrowGeometry, intRect, pixelateImageData, renderable, textFont, textMetrics,
} from './annotateModel.js'

const finite = (v, d = 0) => (Number.isFinite(v) ? v : d)

/** Yazı etiketinin arka planı: metin rengine göre okunur zıt ton (beyaz / sarı metin → koyu, öteki → beyaz). */
export function textBackground(color) {
  const c = String(color || '').toLowerCase()
  return c === '#ffffff' || c === '#facc15' ? 'rgba(17,24,39,0.85)' : 'rgba(255,255,255,0.9)'
}

/**
 * Bir pikselleştirme bölgesini bağlamda uygular: bölge tam sayı piksele çevrilir (bağlamın ölçeğinde), pikselleri
 * okunur, bloklara çevrilir ve yerine yazılır. Okuma başarısızsa (tuval kirli / bellek yok) `false`.
 */
function applyPixelate(ctx, a, k, cw, ch) {
  const r = intRect({ x: a.x * k, y: a.y * k, w: a.w * k, h: a.h * k }, cw, ch)
  if (r.w <= 0 || r.h <= 0) return true
  const block = Math.max(1, Math.round(finite(a.block, 16) * k))
  let img
  try {
    img = ctx.getImageData(r.x, r.y, r.w, r.h)
  } catch {
    return false
  }
  pixelateImageData(img.data, r.w, r.h, block)
  ctx.putImageData(img, r.x, r.y)
  return true
}

/**
 * İşaretleri çizer. `cw` / `ch` = bağlamın piksel ölçüsü (pikselleştirme bölgesini sınırlar). Döner: çizilen işaret
 * sayısı; bir pikselleştirme bölgesi okunamadıysa `{ drawn, failed: true }` — dışa aktarma bu durumda dosya ÜRETMEZ
 * (hassas bölge açık kalırdı).
 */
export function renderAnnotations(ctx, list, { k = 1, cw, ch } = {}) {
  const items = renderable(list)
  const W = finite(cw, ctx?.canvas?.width ?? 0)
  const H = finite(ch, ctx?.canvas?.height ?? 0)
  let drawn = 0
  let failed = false
  for (const a of items) {
    ctx.save?.()
    try {
      if (a.kind === 'pixelate') {
        if (!applyPixelate(ctx, a, k, W, H)) failed = true
      } else if (a.kind === 'cover') {
        const r = intRect({ x: a.x * k, y: a.y * k, w: a.w * k, h: a.h * k }, W, H)
        ctx.fillStyle = COVER_COLOR
        ctx.fillRect(r.x, r.y, r.w, r.h)
      } else if (a.kind === 'box') {
        const s = Math.max(1, finite(a.stroke, 2) * k)
        ctx.strokeStyle = a.color
        ctx.lineWidth = s
        ctx.lineJoin = 'miter'
        ctx.strokeRect(a.x * k + s / 2, a.y * k + s / 2, Math.max(0, a.w * k - s), Math.max(0, a.h * k - s))
      } else if (a.kind === 'arrow') {
        const g = arrowGeometry(a, k)
        ctx.strokeStyle = a.color
        ctx.fillStyle = a.color
        ctx.lineWidth = g.stroke
        ctx.lineCap = 'round'
        ctx.beginPath()
        ctx.moveTo(g.start.x, g.start.y)
        ctx.lineTo(g.shaftEnd.x, g.shaftEnd.y)
        ctx.stroke()
        ctx.beginPath()
        ctx.moveTo(g.tip.x, g.tip.y)
        ctx.lineTo(g.left.x, g.left.y)
        ctx.lineTo(g.right.x, g.right.y)
        ctx.closePath()
        ctx.fill()
      } else if (a.kind === 'text') {
        const size = Math.max(1, finite(a.size, 16) * k)
        const { pad, lineH } = textMetrics(finite(a.size, 16))
        if (a.bg) {
          ctx.fillStyle = textBackground(a.color)
          ctx.fillRect(a.x * k, a.y * k, a.w * k, a.h * k)
        }
        ctx.fillStyle = a.color
        ctx.font = textFont(size)
        ctx.textBaseline = 'middle'
        ctx.fillText(a.text, (a.x + pad) * k, (a.y + pad + lineH / 2) * k)
      }
      drawn += 1
    } finally {
      ctx.restore?.()
    }
  }
  return { drawn, failed }
}
