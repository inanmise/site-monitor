import { formatDate } from '../../api/client'
import { importWithDeadline } from '../../utils/importWithDeadline.js'
import { downloadBlob } from '../../utils/csvExport.js'
import { drawBrandHeader } from '../../utils/pdfBrand.js'
import { registerRobotoFont } from '../../utils/exportInventory.js'
import { buildXlsx, XLSX_MIME } from '../../utils/xlsxWriter.js'
import { exportFileName } from '../stats/statsExportModel.js'
import { pdfBarRects } from './pqcPageModel.js'

/**
 * Kuantum Geçişi — Excel ve PDF dışa aktarımı (paket D2, 2026-12-11). Sayfa bu modülü TEMBEL yükler (jsPDF yalnız PDF
 * istenince iner). Satırlar `pqcPageModel.exportSheets`'ten gelir; indirme `downloadBlob` — başlatılamazsa `false`.
 */
export function exportPqcXlsx(sheets, t) {
  const bytes = buildXlsx([
    { name: t('pqp.x.sheetSummary'), rows: sheets.summary, freezeHeader: true, widths: [40, 20] },
    { name: t('pqp.x.sheetTeams'), rows: sheets.teams, freezeHeader: true, autoFilter: true, widths: [36, 10, 10, 10, 10, 10, 14, 10] },
    { name: t('pqp.x.sheetActions'), rows: sheets.actions, freezeHeader: true, autoFilter: true, widths: [40, 8, 14, 50, 30, 8, 30, 12, 20, 10] },
    { name: t('pqp.x.sheetCalendar'), rows: sheets.calendar, freezeHeader: true, widths: [12, 16] },
    // Paket K-C: yenileme tuzağı + sertifika ömrü (blok yoksa — eski sunucu — sayfa yok)
    ...(sheets.renewal ? [{ name: t('pqp.kc.x.sheetRenewal'), rows: sheets.renewal, freezeHeader: true, autoFilter: true,
      widths: [40, 8, 30, 8, 30, 14, 14, 14, 60, 10] }] : []),
    ...(sheets.lifetime ? [{ name: t('pqp.kc.x.sheetLifetime'), rows: sheets.lifetime, freezeHeader: true,
      widths: [36, 10, 12, 12, 12, 12, 14, 14, 12, 12, 12] }] : []),
  ])
  return downloadBlob(exportFileName('quantum-transition', 'xlsx'), new Blob([bytes], { type: XLSX_MIME }))
}

/** PDF (A4 yatay): marka başlığı, özet, takımlar, eylem listesi. */
export async function exportPqcPdf(sheets, t) {
  const { jsPDF } = await importWithDeadline(() => import('jspdf'))
  const { default: autoTable } = await importWithDeadline(() => import('jspdf-autotable'))
  const doc = new jsPDF({ orientation: 'landscape', unit: 'pt', format: 'a4' })
  await registerRobotoFont(doc)
  const MARGIN = 32
  let y = MARGIN
  doc.setFont('Roboto', 'bold')
  y = await drawBrandHeader(doc, t('pqp.x.pdfTitle'), MARGIN, y, { logoSize: 28, titleSize: 13 })
  doc.setFont('Roboto', 'normal').setFontSize(9).setTextColor(110)
  doc.text(t('pqp.x.pdfGenerated', formatDate(new Date().toISOString())), MARGIN, y)
  doc.setTextColor(40)
  y += 8
  const cell = (x) => (x === null || x === undefined || x === '' ? '—' : String(x))
  const table = (rows, opts) => {
    const [head, ...body] = rows
    autoTable(doc, {
      head: [head.map(cell)], body: body.map((r) => r.map(cell)),
      styles: { font: 'Roboto', fontSize: 7.5, cellPadding: 2.5, overflow: 'linebreak' },
      headStyles: { font: 'Roboto', fontStyle: 'bold', fillColor: [229, 231, 235], textColor: 30 },
      margin: { left: MARGIN, right: MARGIN }, ...opts,
    })
    return (doc.lastAutoTable?.finalY ?? y) + 14
  }
  y = table(sheets.summary, { startY: y, tableWidth: 320 })
  y = table(sheets.teams, { startY: y })
  y = table(sheets.actions, { startY: y, columnStyles: { 0: { cellWidth: 120 }, 3: { cellWidth: 160 } } })
  if (sheets.actionsTruncated) {
    // Tablo sayfanın dibine yakın bittiyse not yeni sayfaya geçer (sayfa dışına çizilip kaybolmaz).
    if (y > doc.internal.pageSize.getHeight() - MARGIN) { doc.addPage(); y = MARGIN + 8 }
    doc.setFontSize(8).setTextColor(110)
    doc.text(t('pqp.x.actionsTruncated'), MARGIN, y)
    y += 14
  }
  // Paket K-C: yenileme tuzağı + sertifika ömrü tabloları (blok yoksa çizilmez)
  for (const [rows, title] of [[sheets.renewal, 'pqp.kc.x.sheetRenewal'], [sheets.lifetime, 'pqp.kc.x.sheetLifetime']]) {
    if (!rows || rows.length < 2) continue
    if (y > doc.internal.pageSize.getHeight() - MARGIN - 40) { doc.addPage(); y = MARGIN + 8 }
    doc.setFont('Roboto', 'bold').setFontSize(10).setTextColor(30)
    doc.text(t(title), MARGIN, y)
    doc.setFont('Roboto', 'normal')
    y = table(rows, { startY: y + 6 })
  }
  return downloadBlob(exportFileName('quantum-transition', 'pdf'), doc.output('blob'))
}

/** Seviye çubuğu renkleri (PDF; ekrandaki PQC_BAR ile aynı anlam — bilinmeyen gri). */
const LEVEL_RGB = {
  CRITICAL: [220, 38, 38], RISK: [249, 115, 22], PARTIAL: [234, 179, 8],
  READY: [22, 163, 74], UNKNOWN: [156, 163, 175], NOT_APPLICABLE: [209, 213, 219],
}

function presentationDate(iso, lang) {
  if (typeof iso !== 'string') return '—'
  const [y, m, d] = iso.split('-').map(Number)
  if (!y || !m || !d) return '—'
  return new Date(Date.UTC(y, m - 1, d)).toLocaleDateString(lang === 'en' ? 'en-GB' : 'tr-TR',
    { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' })
}

/**
 * Tek sayfalık yönetici sunumu (paket F3, 2026-12-12): A4 yatay, TEK sayfa — marka başlığı, kalan gün, hüküm, seviye
 * çubuğu, en çok etkilenen 5 CA, en çok kritik sertifikası olan 5 takım, 3 önerilen eylem, katalog / üretim satırı.
 * `model` = `pqcPageModel.presentationModel(data)`. Yalnız gömülü Roboto'nun glifleri (ok / ≥ yok). İndirme
 * `downloadBlob` — başlamazsa `false`.
 */
export async function exportPqcPresentation(model, t, lang = 'tr') {
  const { jsPDF } = await importWithDeadline(() => import('jspdf'))
  const { default: autoTable } = await importWithDeadline(() => import('jspdf-autotable'))
  const doc = new jsPDF({ orientation: 'landscape', unit: 'pt', format: 'a4' })
  await registerRobotoFont(doc)
  const W = doc.internal.pageSize.getWidth()
  const H = doc.internal.pageSize.getHeight()
  const M = 36
  const fmtN = (v) => (typeof v === 'number' && Number.isFinite(v) ? v.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR') : '—')
  let y = M
  doc.setFont('Roboto', 'bold')
  y = await drawBrandHeader(doc, t('pqp.pres.title'), M, y, { logoSize: 30, titleSize: 16 })
  doc.setFont('Roboto', 'normal').setFontSize(9).setTextColor(110)
  doc.text(t(model.scope === 'all' ? 'pqp.pres.scopeAll' : 'pqp.pres.scopeMine') + ' · '
    + t('pqp.x.pdfGenerated', formatDate(new Date().toISOString())), M, y)
  y += 16

  // Geri sayım kutusu (sol) + hüküm (sağ)
  const boxW = 230
  const days = model.days
  doc.setDrawColor(200).setFillColor(248, 250, 252).roundedRect(M, y, boxW, 70, 6, 6, 'FD')
  const urgent = days != null && days <= 30
  doc.setFont('Roboto', 'bold').setFontSize(22).setTextColor(...(urgent ? [185, 28, 28] : [30, 30, 30]))
  const daysText = days == null ? '—' : days > 0 ? t('pqp.daysLeft', fmtN(days)) : days === 0 ? t('pqp.today') : t('pqp.passed', fmtN(-days))
  doc.text(daysText, M + 12, y + 32)
  doc.setFont('Roboto', 'normal').setFontSize(9).setTextColor(90)
  doc.text(doc.splitTextToSize(t('pqp.deadline', presentationDate(model.deadline, lang)), boxW - 24).slice(0, 2), M + 12, y + 50)
  doc.setFontSize(11).setTextColor(30)
  const verdictCount = model.verdict === 'risk' ? model.risk : model.critical
  const vText = t(`pqp.verdict.${model.verdict}`, fmtN(verdictCount))
  doc.text(doc.splitTextToSize(vText, W - 2 * M - boxW - 20).slice(0, 4), M + boxW + 20, y + 16)
  y += 86

  // Seviye çubuğu + açıklama
  const total = model.levels.reduce((s, r) => s + (r.count || 0), 0)
  const barW = W - 2 * M
  doc.setFont('Roboto', 'bold').setFontSize(10).setTextColor(30)
  doc.text(t('pqp.pres.levels', fmtN(model.total)), M, y)
  y += 8
  let x = M
  if (total > 0) {
    for (const seg of pdfBarRects(model.levels, M, barW)) {
      doc.setFillColor(...LEVEL_RGB[seg.level]).rect(seg.x, y, seg.w, 12, 'F')
    }
  } else {
    doc.setFillColor(229, 231, 235).rect(M, y, barW, 12, 'F')
  }
  y += 24
  doc.setFont('Roboto', 'normal').setFontSize(8.5)
  x = M
  for (const r of model.levels) {
    const label = `${t(`pqc.short.${r.level}`)} · ${fmtN(r.count)}`
    doc.setFillColor(...LEVEL_RGB[r.level]).rect(x, y - 7, 8, 8, 'F')
    doc.setTextColor(60).text(label, x + 12, y)
    x += Math.max(90, doc.getTextWidth ? doc.getTextWidth(label) + 28 : 120)
  }
  y += 18

  // İki tablo yan yana: CA'lar ve takımlar
  const colW = (W - 2 * M - 20) / 2
  const tableOpts = (left) => ({
    startY: y, margin: { left, right: M }, tableWidth: colW, pageBreak: 'avoid',
    styles: { font: 'Roboto', fontSize: 8.5, cellPadding: 3, overflow: 'linebreak' },
    headStyles: { font: 'Roboto', fontStyle: 'bold', fillColor: [229, 231, 235], textColor: 30 },
    columnStyles: { 1: { halign: 'right', cellWidth: 70 } },
  })
  const caBody = model.cas.length ? model.cas.map((c) => [c.name, fmtN(c.count)]) : [[t('pqp.pres.noCa'), '']]
  autoTable(doc, { ...tableOpts(M), head: [[t('pqp.pres.caHead'), t('pqp.pres.countHead')]], body: caBody })
  const caEnd = doc.lastAutoTable?.finalY ?? y
  const teamBody = model.teams.length
    ? model.teams.map((r) => [r.teamId == null ? t('pqp.teamNone') : (r.name || t('pqp.teamUnnamed')), fmtN(r.critical)])
    : [[t('pqp.pres.noTeam'), '']]
  autoTable(doc, { ...tableOpts(M + colW + 20), head: [[t('pqp.pres.teamHead'), t('pqp.pres.criticalHead')]], body: teamBody })
  const teamEnd = doc.lastAutoTable?.finalY ?? y
  y = Math.max(caEnd, teamEnd) + 18

  // Önerilen eylemler (en çok 3)
  doc.setFont('Roboto', 'bold').setFontSize(10).setTextColor(30)
  doc.text(t('pqp.pres.actionsHead'), M, y)
  y += 14
  doc.setFont('Roboto', 'normal').setFontSize(9.5).setTextColor(40)
  const counts = { renewCritical: model.critical, enableKex: model.risk, measureUnknown: model.unknown, reviewPartial: model.partial }
  model.actions.forEach((a, i) => {
    const lines = doc.splitTextToSize(`${i + 1}. ${t(`pqp.pres.act.${a}`, fmtN(counts[a]))}`, W - 2 * M).slice(0, 2)
    doc.text(lines, M, y)
    y += 12 * lines.length + 4
  })

  // Paket K-C: yenileme tuzağı + yıllık yenileme işi (tek satır; alan yoksa — eski sunucu — basılmaz). "≥" yerine "en az".
  const kc = model.renewal
  if (kc) {
    const parts = []
    if (kc.traps != null) parts.push(t('pqp.pres.kcTraps', fmtN(kc.traps)))
    if (kc.current != null) {
      parts.push(t(kc.lowerBound ? 'pqp.pres.kcWorkMin' : 'pqp.pres.kcWork', fmtN(kc.current), fmtN(kc.r100), fmtN(kc.r47)))
    }
    const lines = parts.length ? doc.splitTextToSize(parts.join(' '), W - 2 * M).slice(0, 2) : []
    // sayfa tek kalır: alt satıra (künye) yer kalmıyorsa bu satır basılmaz (çakışma yerine eksik bilgi — ekranda var)
    if (lines.length && y + 12 * lines.length + 6 <= H - M - 24) {
      doc.setFont('Roboto', 'normal').setFontSize(9.5).setTextColor(40)
      doc.text(lines, M, y + 2)
      y += 12 * lines.length + 6
    }
  }

  // Alt satır: katalog künyesi + yöntem notu (sayfanın dibinde, sayfa taşmaz)
  const footY = Math.max(y + 8, H - M - 12)
  doc.setFontSize(8).setTextColor(110)
  const cat = model.catalog
  const catText = cat && cat.version != null && cat.retrieved
    ? t('pqp.pres.catalog', cat.version, presentationDate(cat.retrieved, lang)) : t('pqp.pres.catalogUnknown')
  doc.text(doc.splitTextToSize(`${catText} ${t('pqp.pres.method')}`, W - 2 * M).slice(0, 2), M, Math.min(footY, H - M))
  return downloadBlob(exportFileName('quantum-executive', 'pdf'), doc.output('blob'))
}
