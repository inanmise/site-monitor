import { formatDate } from '../../api/client'
import { importWithDeadline } from '../../utils/importWithDeadline.js'
import { downloadBlob } from '../../utils/csvExport.js'
import { drawBrandHeader } from '../../utils/pdfBrand.js'
import { registerRobotoFont } from '../../utils/exportInventory.js'
import { pdfText, snapshotFileName, snapshotTone, stateCounts, statusText } from './mydashSnapshotModel.js'

/**
 * Panom anlık görüntüsü — PDF / PNG yazıcısı (P-D, 2026-12-25). Sayfa bu modülü TEMBEL yükler
 * (`importWithDeadline` ile, Panom menüsünden; jsPDF yalnız PDF istenince iner). Girdi
 * `mydashSnapshotModel.buildSnapshot` çıktısıdır: ekranın birebir resmi DEĞİL, kutuların VERİSİ (projede sayfa → resim
 * kütüphanesi yok, ağır bağımlılık eklenmez). İndirme yalnız `utils/csvExport.downloadBlob`; tarayıcı indirmeyi
 * başlatamazsa `false` döner — çağıran "indirilemedi" der, başarı bildirmez. Yüklenemeyen / bayat / henüz yüklenmemiş
 * kutu kendi durumuyla çizilir; yeşil yalnız `snapshotTone` "success" dediğinde.
 */

/** Ton → [yazı, dolgu] (açık zemin üstünde ≥ 4.5:1 okunur). */
export const TONE_COLORS = Object.freeze({
  success: { text: [21, 128, 61], fill: [220, 252, 231] },
  danger: { text: [185, 28, 28], fill: [254, 226, 226] },
  warning: { text: [146, 64, 14], fill: [254, 243, 199] },
  info: { text: [29, 78, 216], fill: [219, 234, 254] },
  muted: { text: [55, 65, 81], fill: [243, 244, 246] },
})

/** PNG en çok bu yükseklikte (CSS px) çizilir; sığmayan kutular sayılır ve "PDF'i indirin" denir. */
export const PNG_WIDTH = 1200
export const PNG_MAX_HEIGHT = 9000
export const PNG_SCALE = 2
/** Tuval piksel tavanı: iOS Safari ~16,7 MP üstünde boş PNG verir (toBlob null). */
export const PNG_MAX_PIXELS = 16_000_000
export const PNG_BLOB_TIMEOUT_MS = 20_000

/** Uzun panoda ölçek küçülür; tuval hiçbir zaman PNG_MAX_PIXELS'i aşmaz (en çok PNG_SCALE). */
export function pngScaleFor(height) {
  const h = Math.max(1, Number(height) || 1)
  return Math.min(PNG_SCALE, Math.sqrt(PNG_MAX_PIXELS / (PNG_WIDTH * h)))
}
const PNG_LINES_PER_ROW = 4

/** Özet satırı: "Kutu sayısı: 8 · yüklenemedi: 1 · son veri (yenilenemedi): 2". */
export function summaryText(snapshot, t) {
  const counts = stateCounts(snapshot)
  const parts = [t('mydash.snap.summary', snapshot.widgets.length + (snapshot.widgetsMore || 0))]
  if (counts.failed) parts.push(t('mydash.snap.sumUnloaded', counts.failed))
  if (counts.stale) parts.push(t('mydash.snap.sumStale', counts.stale))
  if (counts.loading) parts.push(t('mydash.snap.sumLoading', counts.loading))
  return parts.join(' · ')
}

/** Başlık altı bilgi satırları (PDF ve PNG ortak). */
export function headerLines(snapshot, t) {
  const out = [t('mydash.snap.generated', formatDate(snapshot.generatedAt))]
  if (snapshot.scopeLabel) out.push(t('mydash.snap.pageScope', snapshot.scopeLabel))
  if (snapshot.boardNote) out.push(snapshot.boardNote)
  out.push(summaryText(snapshot, t))
  out.push(t('mydash.snap.method'))
  return out
}

/** Bir kutunun çizilecek satırları: `{text, kind}` — kind `stat` | `detail` | `error` | `scope` | `line` | `more` | `foot`. */
export function widgetRows(w, t) {
  const rows = []
  if (w.stat?.value) rows.push({ kind: 'stat', text: w.stat.value })
  if (w.stat?.details?.length) rows.push({ kind: 'detail', text: w.stat.details.join(' · ') })
  if (w.error) rows.push({ kind: 'error', text: w.error })
  if (w.scope?.length) rows.push({ kind: 'scope', text: t('mydash.snap.scope', w.scope.join(', ')) })
  for (const line of w.lines || []) rows.push({ kind: 'line', text: line })
  if (w.linesMore > 0) rows.push({ kind: 'more', text: t('mydash.snap.moreLines', w.linesMore) })
  if (w.foot && w.state !== 'failed') rows.push({ kind: 'foot', text: w.foot })
  if (!rows.length) rows.push({ kind: 'more', text: t('mydash.snap.noContent') })
  return rows
}

/* ── PDF ─────────────────────────────────────────────── */

export async function exportSnapshotPdf(snapshot, t) {
  const { jsPDF } = await importWithDeadline(() => import('jspdf'))
  const { default: autoTable } = await importWithDeadline(() => import('jspdf-autotable'))
  const doc = new jsPDF({ orientation: 'portrait', unit: 'pt', format: 'a4' })
  await registerRobotoFont(doc)
  const MARGIN = 36
  const width = doc.internal.pageSize.getWidth() - MARGIN * 2
  let y = MARGIN
  doc.setFont('Roboto', 'bold')
  y = await drawBrandHeader(doc, pdfText(snapshot.name), MARGIN, y, { logoSize: 28, titleSize: 14 })
  doc.setFont('Roboto', 'normal').setFontSize(9).setTextColor(90)
  for (const line of headerLines(snapshot, t)) {
    const wrapped = doc.splitTextToSize(pdfText(line), width)
    doc.text(wrapped, MARGIN, y)
    y += 11 * wrapped.length
  }
  doc.setTextColor(30)
  y += 6
  const pageBottom = doc.internal.pageSize.getHeight() - MARGIN
  for (const w of snapshot.widgets) {
    const tone = TONE_COLORS[snapshotTone(w)] || TONE_COLORS.muted
    if (y > pageBottom - 60) { doc.addPage(); y = MARGIN }
    const body = widgetRows(w, t).map((r) => [{
      content: pdfText(r.text),
      colSpan: 2,
      styles: r.kind === 'stat' ? { fontStyle: 'bold', fontSize: 13 }
        : r.kind === 'error' ? { textColor: TONE_COLORS.warning.text }
          : r.kind === 'more' || r.kind === 'foot' || r.kind === 'scope' ? { textColor: 110, fontSize: 8 } : {},
    }])
    autoTable(doc, {
      startY: y,
      margin: { left: MARGIN, right: MARGIN },
      head: [[pdfText(w.title), { content: pdfText(statusText(w, t)), styles: { halign: 'right' } }]],
      body,
      styles: { font: 'Roboto', fontSize: 9, cellPadding: 3, overflow: 'linebreak', textColor: 30 },
      headStyles: { font: 'Roboto', fontStyle: 'bold', fillColor: tone.fill, textColor: tone.text },
      columnStyles: { 1: { cellWidth: 150 } },
      rowPageBreak: 'avoid',
    })
    y = (doc.lastAutoTable?.finalY ?? y) + 10
  }
  if (snapshot.widgetsMore > 0) {
    if (y > pageBottom - 20) { doc.addPage(); y = MARGIN }
    doc.setFontSize(9).setTextColor(90)
    doc.text(pdfText(t('mydash.snap.moreWidgets', snapshot.widgetsMore)), MARGIN, y + 4)
  }
  return downloadBlob(snapshotFileName(snapshot.name, 'pdf'), doc.output('blob'))
}

/* ── PNG (verilerden çizilir; ekran görüntüsü değil) ──── */

const FONT = 'system-ui, -apple-system, "Segoe UI", Roboto, Arial, sans-serif'
const rgb = (c) => (Array.isArray(c) ? `rgb(${c[0]}, ${c[1]}, ${c[2]})` : `rgb(${c}, ${c}, ${c})`)

/** Kelime kaydırma (ölçüyle); en çok `maxLines` satır, fazlası "…" ile biter. Sınırlı: metin ≤ 2000 karakter işlenir. */
export function wrapText(ctx, text, maxWidth, maxLines) {
  const words = String(text || '').slice(0, 2000).split(/\s+/).filter(Boolean)
  // Tek kelime satırdan uzunsa karakterden kes (sınırlı: satır ≤ 2000 karakter).
  const fit = (l) => {
    if (ctx.measureText(l).width <= maxWidth) return l
    let s = l
    while (s.length > 1 && ctx.measureText(`${s}…`).width > maxWidth) s = s.slice(0, -1)
    return `${s}…`
  }
  const lines = []
  let cur = ''
  for (let i = 0; i < words.length; i += 1) {
    const next = cur ? `${cur} ${words[i]}` : words[i]
    if (ctx.measureText(next).width <= maxWidth || !cur) { cur = next; continue }
    lines.push(cur)
    cur = words[i]
    if (lines.length === maxLines) { lines[maxLines - 1] = `${lines[maxLines - 1]} …`; return lines.map(fit) }
  }
  if (cur) lines.push(cur)
  return lines.map(fit)
}

const ROW_STYLE = {
  stat: { size: 26, weight: 700, color: 20 },
  detail: { size: 14, weight: 400, color: 70 },
  error: { size: 14, weight: 400, color: TONE_COLORS.warning.text },
  scope: { size: 12, weight: 400, color: 100 },
  line: { size: 14, weight: 400, color: 40 },
  more: { size: 12, weight: 400, color: 100 },
  foot: { size: 12, weight: 400, color: 100 },
}

/** Yerleşim: kutuların yükseklikleri ölçülür, sığmayanlar `cut` olarak sayılır. Saf (yalnız `measureText`). */
export function layoutPng(ctx, snapshot, t) {
  const pad = 32
  const inner = PNG_WIDTH - pad * 2
  const items = []
  let y = pad
  ctx.font = `700 30px ${FONT}`
  y += 40
  const head = []
  ctx.font = `400 15px ${FONT}`
  for (const line of headerLines(snapshot, t)) {
    for (const l of wrapText(ctx, line, inner, 3)) { head.push({ text: l, y }); y += 22 }
  }
  y += 12
  let cut = 0
  for (const w of snapshot.widgets) {
    const rows = []
    let h = 48
    for (const r of widgetRows(w, t)) {
      const st = ROW_STYLE[r.kind]
      ctx.font = `${st.weight} ${st.size}px ${FONT}`
      for (const l of wrapText(ctx, r.text, inner - 32, r.kind === 'line' ? PNG_LINES_PER_ROW : 2)) {
        rows.push({ text: l, kind: r.kind, dy: h + st.size })
        h += Math.round(st.size * 1.45)
      }
    }
    h += 16
    if (y + h > PNG_MAX_HEIGHT - pad) { cut += 1; continue }
    items.push({ w, rows, y, h })
    y += h + 16
  }
  cut += snapshot.widgetsMore || 0
  if (cut) y += 30
  return { head, items, cut, height: Math.min(PNG_MAX_HEIGHT, y + pad), inner, pad }
}

function canvasToBlob(canvas) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('PNG_TIMEOUT')), PNG_BLOB_TIMEOUT_MS)
    try {
      canvas.toBlob((blob) => {
        clearTimeout(timer)
        if (blob) resolve(blob); else reject(new Error('PNG_EMPTY'))
      }, 'image/png')
    } catch (e) { clearTimeout(timer); reject(e) }
  })
}

export async function exportSnapshotPng(snapshot, t) {
  const canvas = document.createElement('canvas')
  const ctx = canvas.getContext('2d')
  if (!ctx) throw new Error('CANVAS_UNAVAILABLE')
  const lay = layoutPng(ctx, snapshot, t)
  const scale = pngScaleFor(lay.height)
  canvas.width = Math.floor(PNG_WIDTH * scale)
  canvas.height = Math.floor(lay.height * scale)
  // Boyut değişince bağlam sıfırlanır: ölçek ve yazı tipi yeniden kurulur.
  ctx.scale(scale, scale)
  ctx.fillStyle = '#ffffff'
  ctx.fillRect(0, 0, PNG_WIDTH, lay.height)
  ctx.textBaseline = 'alphabetic'
  ctx.fillStyle = rgb(20)
  ctx.font = `700 30px ${FONT}`
  ctx.fillText(wrapText(ctx, snapshot.name, lay.inner, 1)[0] || '', lay.pad, lay.pad + 30)
  ctx.font = `400 15px ${FONT}`
  ctx.fillStyle = rgb(90)
  for (const h of lay.head) ctx.fillText(h.text, lay.pad, h.y + 15)
  for (const it of lay.items) {
    const tone = TONE_COLORS[snapshotTone(it.w)] || TONE_COLORS.muted
    ctx.fillStyle = rgb(250)
    ctx.strokeStyle = rgb(210)
    ctx.lineWidth = 1
    ctx.fillRect(lay.pad, it.y, lay.inner, it.h)
    ctx.strokeRect(lay.pad + 0.5, it.y + 0.5, lay.inner - 1, it.h - 1)
    ctx.fillStyle = rgb(tone.fill)
    ctx.fillRect(lay.pad + 1, it.y + 1, lay.inner - 2, 38)
    ctx.fillStyle = rgb(tone.text)
    ctx.font = `700 16px ${FONT}`
    const status = statusText(it.w, t)
    const statusW = status ? Math.min(ctx.measureText(status).width, 280) : 0
    const title = wrapText(ctx, it.w.title, lay.inner - 48 - statusW, 1)[0] || ''
    ctx.fillText(title, lay.pad + 16, it.y + 26)
    if (status) ctx.fillText(wrapText(ctx, status, 280, 1)[0], lay.pad + lay.inner - 16 - statusW, it.y + 26)
    for (const r of it.rows) {
      const st = ROW_STYLE[r.kind]
      ctx.font = `${st.weight} ${st.size}px ${FONT}`
      ctx.fillStyle = rgb(st.color)
      ctx.fillText(r.text, lay.pad + 16, it.y + r.dy)
    }
  }
  if (lay.cut) {
    ctx.font = `400 15px ${FONT}`
    ctx.fillStyle = rgb(TONE_COLORS.warning.text)
    ctx.fillText(t('mydash.snap.pngCut', lay.cut), lay.pad, lay.height - lay.pad)
  }
  const blob = await canvasToBlob(canvas)
  return downloadBlob(snapshotFileName(snapshot.name, 'png'), blob)
}
