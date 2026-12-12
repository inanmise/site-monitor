import { downloadBlob } from '../../../utils/csvExport.js'
import { buildXlsx, XLSX_MIME } from '../../../utils/xlsxWriter.js'
import { exportFileName } from '../../stats/statsExportModel.js'

/**
 * Kuantum geçişi toplu tarama — Excel dışa aktarımı (paket B, 2026-12-11). Görünüm bu modülü TEMBEL yükler; satırlar
 * `pqcBulkModel.exportRows`'tan gelir. İndirme `downloadBlob` — başlatılamazsa `false` (başarı tostu yazılmaz).
 */
export function exportBulkXlsx(rows, t) {
  const bytes = buildXlsx([
    { name: t('pqb.x.sheet'), rows, freezeHeader: true, autoFilter: true,
      widths: [36, 7, 16, 50, 8, 14, 18, 16, 30, 22, 8, 14, 16, 40] },
  ])
  return downloadBlob(exportFileName('quantum-bulk-scan', 'xlsx'), new Blob([bytes], { type: XLSX_MIME }))
}
