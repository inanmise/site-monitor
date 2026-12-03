import { PanelRightOpen } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { useT } from '../../i18n/index.jsx'
import { useIsMobile } from '../../hooks/use-mobile.js'
import { useToast } from '../ui/Toast.jsx'
import { PanelBlocked } from '../techerror/capture/CaptureParts.jsx'
import { openRoutinePanel } from './routinePanelWindow.js'

/**
 * "Görsel paneli" (Nöbet rutini, 2026-12-03): seçili günün açık sorunlarının görsel alanlarını ayrı bir pencerede açar —
 * ana pencerede başka bir sayfaya ya da siteye geçip ekran görüntüsünü panelden alabilmek için (kanal raporunun Görsel
 * panelinin aynısı). Yalnız sorun yazabilen kullanıcıya ve masaüstü genişliğinde (≥ 768 px); telefonda yok. Açılır pencere
 * engellenirse bildirim yeni sekmede açma bağlantısını verir.
 */
export default function RoutineImagesPanelButton({ teamId, day = null, show = true }) {
  const t = useT()
  const toast = useToast()
  const isMobile = useIsMobile()
  if (!show || isMobile || teamId == null) return null
  return (
    <Button type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" data-slot="or-images-panel-open"
      onClick={() => {
        const r = openRoutinePanel(teamId, day)
        if (r.blocked) toast.info(<PanelBlocked url={r.url} />, 12000)
      }}>
      <PanelRightOpen aria-hidden="true" />{t('or.cap.panelButton')}
    </Button>
  )
}
