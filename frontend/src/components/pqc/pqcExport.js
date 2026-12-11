import { formatDate } from '../../api/client'
import { importWithDeadline } from '../../utils/importWithDeadline.js'
import { downloadBlob } from '../../utils/csvExport.js'
import { drawBrandHeader } from '../../utils/pdfBrand.js'
import { registerRobotoFont } from '../../utils/exportInventory.js'
import { buildXlsx, XLSX_MIME } from '../../utils/xlsxWriter.js'
import { exportFileName } from '../stats/statsExportModel.js'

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
  }
  return downloadBlob(exportFileName('quantum-transition', 'pdf'), doc.output('blob'))
}
