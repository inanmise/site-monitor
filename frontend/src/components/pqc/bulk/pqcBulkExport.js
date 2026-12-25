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
      widths: [36, 7, 16, 50, 8, 14, 18, 16, 30, 22, 8, 14, 16, 40, 50] },
  ])
  return downloadBlob(exportFileName('quantum-bulk-scan', 'xlsx'), new Blob([bytes], { type: XLSX_MIME }))
}

/**
 * Paket K-B (2026-12-24) — SSH ve e-posta (MX) sonuçlarının Excel'i; satırlar `pqcProtocolModel.protocolExportRows`'tan
 * gelir (ayrı sayfa, PQC sertifika seviyesi sütunu yok). İndirme başlatılamazsa `false`.
 */
export function exportProtocolXlsx(rows, t) {
  const bytes = buildXlsx([
    { name: t('pqp.proto.x.sheet'), rows, freezeHeader: true, autoFilter: true,
      widths: [10, 36, 7, 26, 48, 30, 40, 40, 60, 14] },
  ])
  return downloadBlob(exportFileName('quantum-ssh-mail', 'xlsx'), new Blob([bytes], { type: XLSX_MIME }))
}
