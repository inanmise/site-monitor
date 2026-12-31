/**
 * Yıl Özeti dışa aktarımı (2026-12-31): PDF (jsPDF, A4) ve PNG afiş (canvas). Yalnız
 * `importWithDeadline(() => import('./yearReviewExport.js'))` ile yüklenir; ana pakete girmez.
 *
 * Kurallar: indirmeler `downloadBlob` ile (başlamazsa false döner, çağıran hata gösterir);
 * okunamayan bölüm "okunamadı" yazılır, asla 0 uydurulmaz; PDF'e yalnız gömülü Roboto'da olan
 * karakterler gider (dar boşluklar normal boşluğa çevrilir); her bekleme sınırlıdır.
 */
import { downloadBlob } from '../../utils/csvExport.js'
import { importWithDeadline } from '../../utils/importWithDeadline.js'
import { registerRobotoFont } from '../../utils/exportInventory.js'
import { brandLogoDataUrl, drawBrandHeader } from '../../utils/pdfBrand.js'
import {
  UNKNOWN, exportGroups, fileBase, fmtNumber, fmtStamp, keyFigures, periodText, sectionOf, sectionState, sourceText, tabName,
} from './yearReviewModel.js'

const MARGIN = 40
/** PNG afiş boyutu (4:5 — e-posta ve sohbet önizlemelerine uyar). */
export const POSTER_W = 1080
export const POSTER_H = 1350
/** Afiş için bekleme sınırları ("zaman aşımsız bekleme yok"). */
export const LOGO_LOAD_MS = 5000
export const FONT_LOAD_MS = 5000
export const BLOB_MS = 15000

/** PDF'te Roboto'da olmayan boşluk türleri (Intl'in dar boşlukları) normal boşluğa çevrilir. */
export function pdfSafe(value) {
  return String(value ?? '')
    .replace(/[    ]/g, ' ')
    .replace(/[←-⇿]/g, '-')
    .replace(/≥/g, '>=')
    .replace(/≤/g, '<=')
}

function textsOf(data) {
  return data?.texts && typeof data.texts === 'object' ? data.texts : null
}

function highlightsOf(texts) {
  return Array.isArray(texts?.highlights)
    ? texts.highlights.filter((h) => h && String(h.title || '').trim())
    : []
}

/** PDF / afiş kaynak satırı — kişi adı ASLA yazılmaz (yalnız tarih). */
function sourceLine(data, t, lang) {
  return sourceText(data, t, lang)
}

function stateText(state, t) {
  if (state === 'unreadable') return t('yr.state.unreadable')
  if (state === 'empty') return t('yr.state.empty')
  return ''
}

/** PDF tablo satırları: değer + (varsa) alt bilgi aynı hücrede iki satır. */
export function pdfRows(section, t) {
  if (section.state !== 'ok') return [[stateText(section.state, t) || t('yr.state.unreadable'), '']]
  return section.rows.map(([label, value, sub]) => [label, sub ? `${value}\n${sub}` : value])
}

/** Ekran tablolarının PDF karşılığı: en çok kullanılan ekranlar + en etkin (maskeli) kullanıcılar. */
export function pdfLists(data, t, lang) {
  const out = []
  const screens = sectionOf(data, 'screens')
  if (sectionState(screens) === 'ok' && Array.isArray(screens.top) && screens.top.length) {
    out.push({
      title: t('yr.screens.topCaption'),
      head: [t('yr.screens.colScreen'), t('yr.screens.colVisits'), t('yr.screens.colHours'), t('yr.screens.colPeople')],
      body: screens.top.slice(0, 10).map((r) => [
        tabName(t, r?.tab), fmtNumber(r?.visits, lang), fmtNumber(r?.hours, lang, 1), fmtNumber(r?.people, lang),
      ]),
    })
  }
  const usage = sectionOf(data, 'usage')
  if (sectionState(usage) === 'ok' && Array.isArray(usage.top_users) && usage.top_users.length) {
    out.push({
      title: t('yr.usage.topCaption'),
      note: t('yr.usage.topMasked'),
      head: [t('yr.usage.topUser'), t('yr.usage.topTeam'), t('yr.usage.topSessions')],
      body: usage.top_users.slice(0, 10).map((u) => [
        u?.user || UNKNOWN, u?.team || t('yr.usage.noTeam'), fmtNumber(u?.sessions, lang),
      ]),
    })
  }
  return out
}

/** Yıl Özeti PDF'i (A4 dikey). Dönüş: indirme başladıysa true. */
export async function exportYearReviewPdf(data, t, lang) {
  const { jsPDF } = await importWithDeadline(() => import('jspdf'))
  const { default: autoTable } = await importWithDeadline(() => import('jspdf-autotable'))
  const doc = new jsPDF({ orientation: 'portrait', unit: 'pt', format: 'a4' })
  await registerRobotoFont(doc)
  const pageW = doc.internal.pageSize.getWidth()
  const pageH = doc.internal.pageSize.getHeight()
  const width = pageW - MARGIN * 2
  const S = (v) => pdfSafe(v)
  let y = MARGIN

  const ensure = (need) => {
    if (y + need > pageH - MARGIN) { doc.addPage(); y = MARGIN }
  }
  const heading = (text, size = 13) => {
    ensure(size + 18)
    doc.setFont('Roboto', 'bold')
    doc.setFontSize(size)
    doc.setTextColor(20)
    doc.text(S(text), MARGIN, y + size)
    y += size + 8
    doc.setFont('Roboto', 'normal')
  }
  const paragraph = (text, size = 10) => {
    const value = S(text).trim()
    if (!value) return
    doc.setFont('Roboto', 'normal')
    doc.setFontSize(size)
    doc.setTextColor(40)
    for (const line of doc.splitTextToSize(value, width)) {
      ensure(size + 4)
      doc.text(line, MARGIN, y + size)
      y += size + 4
    }
    y += 4
  }
  const table = (head, body, opts = {}) => {
    ensure(40)
    autoTable(doc, {
      startY: y,
      margin: { left: MARGIN, right: MARGIN },
      head: head ? [head.map(S)] : undefined,
      body: body.map((r) => r.map(S)),
      styles: { font: 'Roboto', fontSize: 9, cellPadding: 4, overflow: 'linebreak' },
      headStyles: { font: 'Roboto', fontStyle: 'bold', fillColor: [229, 231, 235], textColor: 30 },
      ...opts,
    })
    y = (doc.lastAutoTable?.finalY ?? y) + 14
  }

  const year = data?.year
  y = await drawBrandHeader(doc, S(t('yr.pdf.title', year)), MARGIN, y, { logoSize: 28, titleSize: 13 })
  doc.setFont('Roboto', 'normal')
  doc.setFontSize(9)
  doc.setTextColor(90)
  doc.text(S(periodText(data, t, lang)), MARGIN, y + 9)
  y += 14
  const src = sourceLine(data, t, lang)
  if (src) { doc.text(S(src), MARGIN, y + 9); y += 14 }
  y += 6

  const texts = textsOf(data)
  if (texts?.intro) paragraph(texts.intro, 10)
  else if (data?.texts_error) paragraph(t('yr.texts.unavailable'), 9)

  heading(t('yr.hero.keyTitle'), 12)
  table([t('yr.pdf.colFigure'), t('yr.pdf.colValue')],
    keyFigures(data).map((k) => [t(`yr.key.${k.id}`), k.value == null ? UNKNOWN : fmtNumber(k.value, lang)]),
    { columnStyles: { 1: { halign: 'right' } } })

  for (const group of exportGroups(data, t, lang)) {
    heading(group.title, 13)
    for (const section of group.sections) {
      table([section.title, ''], pdfRows(section, t), { columnStyles: { 0: { cellWidth: width * 0.55 }, 1: { halign: 'right' } } })
    }
    if (group.key === 'usage') {
      for (const list of pdfLists(data, t, lang)) {
        heading(list.title, 11)
        if (list.note) paragraph(list.note, 8)
        table(list.head, list.body)
      }
    }
    if (group.key === 'processes') {
      heading(t('yr.thanks.title'), 12)
      if (texts?.thanks) paragraph(texts.thanks, 10)
      else paragraph(t('yr.texts.unavailable'), 9)
      heading(t('yr.invite.title', Number(year) + 1), 12)
      if (texts?.invite) paragraph(texts.invite, 10)
      else paragraph(t('yr.texts.unavailable'), 9)
    }
    if (group.key === 'product') {
      heading(t('yr.product.highlights'), 12)
      const product = sectionOf(data, 'product')
      const hs = highlightsOf(texts)
      if (sectionState(product) !== 'ok' || !texts) paragraph(t('yr.texts.unavailable'), 9)
      else if (!hs.length) paragraph(t('yr.product.noHighlights'), 9)
      else table(null, hs.map((h) => [String(h.title), String(h.body || '')]), { columnStyles: { 0: { cellWidth: width * 0.3, fontStyle: 'bold' } } })
    }
  }

  const pages = doc.getNumberOfPages ? doc.getNumberOfPages() : 1
  for (let i = 1; i <= pages; i++) {
    if (doc.setPage) doc.setPage(i)
    doc.setFont('Roboto', 'normal')
    doc.setFontSize(8)
    doc.setTextColor(120)
    doc.text(S(t('yr.pdf.footer', year, i, pages)), MARGIN, pageH - 20)
  }
  return downloadBlob(`${fileBase(year, lang)}.pdf`, doc.output('blob'))
}

/* ── PNG afiş ─────────────────────────────────────────────────────────────────── */

function withDeadline(promise, ms, onTimeout) {
  let timer
  return Promise.race([
    promise,
    new Promise((resolve) => { timer = setTimeout(() => resolve(onTimeout), ms) }),
  ]).finally(() => clearTimeout(timer))
}

function loadImage(src, ms = LOGO_LOAD_MS) {
  return withDeadline(new Promise((resolve) => {
    const img = new Image()
    img.onload = () => resolve(img)
    img.onerror = () => resolve(null)
    img.src = src
  }), ms, null)
}

/** Afiş fontu: gömülü Roboto (yüklenemezse sistem yazı tipi). */
async function posterFont() {
  const family = "Roboto, 'Segoe UI', system-ui, sans-serif"
  try {
    if (typeof FontFace === 'undefined' || !document.fonts) return family
    const faces = [
      new FontFace('SMYearRoboto', 'url(/fonts/Roboto-Regular.ttf)', { weight: '400' }),
      new FontFace('SMYearRoboto', 'url(/fonts/Roboto-Bold.ttf)', { weight: '700' }),
    ]
    const loaded = await withDeadline(Promise.all(faces.map((f) => f.load())), FONT_LOAD_MS, null)
    if (!loaded) return family
    loaded.forEach((f) => document.fonts.add(f))
    return `SMYearRoboto, ${family}`
  } catch {
    return family
  }
}

/** Satır kaydırma (en çok `maxLines`; taşan son satır "…" ile biter). */
export function wrapLines(ctx, text, maxWidth, maxLines = 3) {
  const words = String(text ?? '').replace(/\s+/g, ' ').trim().split(' ').filter(Boolean)
  const lines = []
  let line = ''
  for (const w of words) {
    const next = line ? `${line} ${w}` : w
    if (ctx.measureText(next).width <= maxWidth || !line) {
      line = next
    } else {
      lines.push(line)
      line = w
      if (lines.length === maxLines) break
    }
  }
  if (lines.length < maxLines && line) lines.push(line)
  const consumed = lines.join(' ').split(' ').length
  if (consumed < words.length && lines.length) {
    let last = lines[lines.length - 1]
    while (last && ctx.measureText(`${last}…`).width > maxWidth) last = last.slice(0, -1)
    lines[lines.length - 1] = `${last}…`
  }
  return lines
}

/** Bir satırı genişliğe sığana dek sondan kısaltır ("…"); döngü metin uzunluğuyla sınırlı. */
function clipToWidth(ctx, text, maxWidth) {
  let line = String(text ?? '')
  if (ctx.measureText(line).width <= maxWidth) return line
  while (line && ctx.measureText(`${line}…`).width > maxWidth) line = line.slice(0, -1)
  return `${line}…`
}

/**
 * Metni en çok `maxLines` satıra sarar; satırlardan biri hâlâ geniş ise (tek uzun sözcük) yazı boyutunu `minSize`a dek
 * 2 px adımlarla küçültür; en küçük boyutta da sığmayan satır "…" ile kısaltılır. Dönüş: `{ size, lines }` — her satır
 * `maxWidth` içinde, `ctx.font` seçilen boyuttadır.
 */
export function fitLines(ctx, text, maxWidth, { weight = 400, size, minSize, family, maxLines = 2 }) {
  for (let px = size; px >= minSize; px -= 2) {
    ctx.font = `${weight} ${px}px ${family}`
    const lines = wrapLines(ctx, text, maxWidth, maxLines)
    if (lines.every((l) => ctx.measureText(l).width <= maxWidth)) return { size: px, lines }
  }
  ctx.font = `${weight} ${minSize}px ${family}`
  return { size: minSize, lines: wrapLines(ctx, text, maxWidth, maxLines).map((l) => clipToWidth(ctx, l, maxWidth)) }
}

/** Afiş çizimi (saf: verilen 2D bağlama çizer; testte sahte bağlamla denetlenir). */
export function drawPoster(ctx, data, t, lang, { font = 'sans-serif', logo = null } = {}) {
  const W = POSTER_W
  const H = POSTER_H
  const grad = ctx.createLinearGradient(0, 0, W, H)
  grad.addColorStop(0, '#0f2a1f')
  grad.addColorStop(1, '#2a1033')
  ctx.fillStyle = grad
  ctx.fillRect(0, 0, W, H)

  const pad = 80
  let x = pad
  if (logo) {
    ctx.drawImage(logo, pad, pad, 72, 72)
    x = pad + 92
  }
  ctx.fillStyle = '#ffffff'
  ctx.textBaseline = 'middle'
  ctx.font = `700 40px ${font}`
  ctx.fillText('Site Monitor', x, pad + 36)

  ctx.textBaseline = 'alphabetic'
  ctx.fillStyle = '#9fdc8a'
  ctx.font = `700 180px ${font}`
  ctx.fillText(String(data?.year ?? ''), pad, 380)
  ctx.fillStyle = '#ffffff'
  ctx.font = `700 56px ${font}`
  for (const [i, line] of wrapLines(ctx, t('yr.png.title'), W - pad * 2, 2).entries()) ctx.fillText(line, pad, 460 + i * 64)
  ctx.fillStyle = 'rgba(255,255,255,0.75)'
  // Dönem metni uzun olabilir (kısmi dönem notu, uzun dil): en çok 2 satır, gerekirse küçülür; kutulardan (660) önce biter.
  const period = fitLines(ctx, periodText(data, t, lang), W - pad * 2, { size: 30, minSize: 20, family: font })
  period.lines.forEach((line, i) => ctx.fillText(line, pad, 600 + i * Math.round(period.size * 1.2)))

  const figs = keyFigures(data)
  const colW = (W - pad * 2 - 40) / 2
  figs.forEach((k, i) => {
    const col = i % 2
    const row = Math.floor(i / 2)
    const fx = pad + col * (colW + 40)
    const fy = 660 + row * 170
    ctx.fillStyle = 'rgba(255,255,255,0.08)'
    ctx.fillRect(fx, fy, colW, 140)
    ctx.fillStyle = k.value == null ? 'rgba(255,255,255,0.55)' : '#ffffff'
    ctx.font = `700 64px ${font}`
    ctx.fillText(k.value == null ? UNKNOWN : fmtNumber(k.value, lang), fx + 28, fy + 78)
    ctx.fillStyle = 'rgba(255,255,255,0.8)'
    ctx.font = `400 28px ${font}`
    ctx.fillText(wrapLines(ctx, t(`yr.key.${k.id}`), colW - 56, 1)[0] || '', fx + 28, fy + 118)
  })

  // Kaynak satırı önce ölçülür: iki satıra inerse teşekkür bloğu o kadar yukarı kayar (üst üste binmez).
  const source = fitLines(ctx, sourceLine(data, t, lang), W - pad * 2, { size: 24, minSize: 18, family: font })
  const sourceStep = Math.round(source.size * 1.25)
  const sourceShift = (source.lines.length - 1) * sourceStep
  ctx.fillStyle = '#ffffff'
  ctx.font = `700 34px ${font}`
  for (const [i, line] of wrapLines(ctx, t('yr.png.thanks', Number(data?.year) + 1), W - pad * 2, 2).entries()) {
    ctx.fillText(line, pad, H - 150 - sourceShift + i * 44)
  }
  ctx.fillStyle = 'rgba(255,255,255,0.6)'
  ctx.font = `400 ${source.size}px ${font}`
  source.lines.forEach((line, i) => ctx.fillText(line, pad, H - 50 - sourceShift + i * sourceStep))
}

/** Yıl Özeti PNG afişi. Dönüş: indirme başladıysa true; canvas yoksa / blob üretilemezse false. */
export async function exportYearReviewPng(data, t, lang) {
  const canvas = document.createElement('canvas')
  canvas.width = POSTER_W
  canvas.height = POSTER_H
  const ctx = canvas.getContext && canvas.getContext('2d')
  if (!ctx) return false
  const [font, logo] = await Promise.all([
    posterFont(),
    brandLogoDataUrl().then((src) => loadImage(src)).catch(() => null),
  ])
  drawPoster(ctx, data, t, lang, { font, logo })
  const blob = await withDeadline(new Promise((resolve) => {
    try { canvas.toBlob((b) => resolve(b), 'image/png') } catch { resolve(null) }
  }), BLOB_MS, null)
  if (!blob) return false
  return downloadBlob(`${fileBase(data?.year, lang)}.png`, blob)
}
