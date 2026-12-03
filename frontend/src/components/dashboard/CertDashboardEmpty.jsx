import { BookOpen, FileUp, Inbox, Plus, Radar } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import StatusBlock from '../ui/StatusBlock.jsx'
import { openHelpDrawer } from '../monitoring/MonitorEmptyState.jsx'
import { navigateTo } from '../../utils/navigate.js'
import { Button } from '@/components/shadcn/button'

/**
 * Sertifika Panosu'nun EYLEMLİ boş durumu (D3 paketi, 2026-12-03, öneri 9): takımın hiç sertifikası yokken (aktif ve pasif
 * liste OKUNDU ve ikisi de boş — yükleniyor / okunamadı durumları App'te ayrı) yalnız "Sertifika bulunamadı" yazmak yerine
 * iş yapan düğmeler: "Domain Ekle" ve "Dosyadan sertifika ekle" (yalnız envantere yazabilene — başlıktaki "Domain Ekle" ile
 * aynı kural `canAdd`), "İzleme Panosu'nu aç" (kullanıcı açabiliyorsa — sertifikasız ama izlemeli takımlar için) ve
 * "Kılavuzu oku" (herkese). Süzgeç yüzünden boş kalan liste bu bileşeni KULLANMAZ (orada ipucu "süzgeçleri gevşetin").
 *
 * <p>Test kancaları: data-slot="dash-empty", "dash-empty-add", "dash-empty-file", "dash-empty-monitoring",
 * "dash-empty-guide". Düğmeler sarar, dokunmatikte ≥ 40 px.
 */
export default function CertDashboardEmpty({ canAdd = false, onAddDomain, onAddFromFile, canOpenMonitoring = false }) {
  const t = useT()
  return (
    <div data-slot="dash-empty">
      <StatusBlock tone="neutral" icon={Inbox} title={t('app.noCerts')}
        description={canAdd ? t('empty.hintCerts') : t('empty.hintCertsReadOnly')}
        actions={<>
          {canAdd && onAddDomain && (
            <Button type="button" onClick={onAddDomain} data-slot="dash-empty-add" className="pointer-coarse:h-10">
              <Plus aria-hidden="true" />{t('inv.addBtn')}
            </Button>
          )}
          {canAdd && onAddFromFile && (
            <Button type="button" variant="outline" onClick={onAddFromFile} data-slot="dash-empty-file" className="pointer-coarse:h-10">
              <FileUp aria-hidden="true" />{t('mcert.add.file')}
            </Button>
          )}
          {canOpenMonitoring && (
            <Button type="button" variant="outline" onClick={() => navigateTo('monitoring')} data-slot="dash-empty-monitoring"
              className="pointer-coarse:h-10">
              <Radar aria-hidden="true" />{t('dash.empty.openMonitoring')}
            </Button>
          )}
          <Button type="button" variant="outline" onClick={() => openHelpDrawer()} data-slot="dash-empty-guide"
            className="pointer-coarse:h-10">
            <BookOpen aria-hidden="true" />{t('mon.empty.readGuide')}
          </Button>
        </>} />
    </div>
  )
}
