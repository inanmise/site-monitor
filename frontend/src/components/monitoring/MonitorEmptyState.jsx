import { BookOpen, FileSpreadsheet, Inbox, Plus } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import StatusBlock from '../ui/StatusBlock.jsx'
import { requestCsvImport, useMonitorCsvImport } from './csv/MonitorCsvMenu.jsx'
import { isCsvType } from './csv/monitorCsvModel.js'
import { Button } from '@/components/shadcn/button'

/** Yardım çekmecesini açar (HelpDrawer `sm:help` dinler; bölüm verilmezse sekmenin kılavuz bölümü). */
export function openHelpDrawer(section = null) {
  try {
    window.dispatchEvent(new CustomEvent('sm:help', { detail: section ? { section } : {} }))
  } catch { /* olay yok */ }
}

/**
 * İzleme sayfalarının EYLEMLİ boş durumu (D3 paketi, 2026-12-03, öneri 9): hiç izleme yokken yalnız metin değil, iş yapan
 * düğmeler — "İlk izlemeni ekle" (yeni izleme formu), "CSV'den aktar" (izleme CSV içe aktarım penceresi, 2026-11-19) ve
 * "Kılavuzu oku" (sayfanın kılavuz bölümü yardım çekmecesinde). Ekleme ve içe aktarma YALNIZ yazma yetkisi olana
 * (`canWrite` — sayfanın "Yeni Monitör" düğmesiyle aynı kural); kılavuz herkese. Sayfaya özgü ek eylem (`extraActions`,
 * ör. DB sorgu "Hızlı ekle", Sentetik "Şablondan başla") en başa gelir.
 *
 * <p>Var olan `ui/StatusBlock` (shadcn Empty) üzerine kurulu; düğmeler sarar, dokunmatikte ≥ 40 px. Test kancaları:
 * data-slot="mon-empty" (`data-type`), "mon-empty-add", "mon-empty-csv", "mon-empty-guide".
 */
export default function MonitorEmptyState({
  type, canWrite = false, onNew, onImported, title, description, icon = Inbox, extraActions = null, addLabel,
}) {
  const t = useT()
  const csv = useMonitorCsvImport(type, onImported)
  const canImport = canWrite && isCsvType(type)
  return (
    <div data-slot="mon-empty" data-type={type}>
      <StatusBlock tone="neutral" icon={icon} title={title} description={description}
        actions={<>
          {extraActions}
          {canWrite && onNew && (
            <Button type="button" onClick={onNew} data-slot="mon-empty-add" className="pointer-coarse:h-10">
              <Plus aria-hidden="true" />{addLabel || t('mon.empty.addFirst')}
            </Button>
          )}
          {canImport && (
            <Button type="button" variant="outline" onClick={() => { if (!requestCsvImport(type)) csv.openImport() }} data-slot="mon-empty-csv"
              className="pointer-coarse:h-10">
              <FileSpreadsheet aria-hidden="true" />{t('mon.empty.importCsv')}
            </Button>
          )}
          <Button type="button" variant="outline" onClick={() => openHelpDrawer()} data-slot="mon-empty-guide"
            className="pointer-coarse:h-10">
            <BookOpen aria-hidden="true" />{t('mon.empty.readGuide')}
          </Button>
        </>} />
      {csv.dialog}
    </div>
  )
}
