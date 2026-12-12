import { lazy } from 'react'
import { Wrench } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import LazySection from '../ui/LazySection.jsx'
import PqcPlanBlock from './PqcPlanBlock.jsx'

// İçerik (yapılandırma örnekleri + CA kataloğu) yalnız pencere açılınca yüklenir — sertifika penceresinin ve Kuantum
// sayfasının paketine girmez (lazyChunks kapısı).
const PqcFixGuide = lazy(() => import('./PqcFixGuide.jsx'))

/**
 * "Nasıl düzeltilir" penceresi (2026-12-12, kuantum geçişi paket F1). Kabuk (ModalShell — sertifika penceresinin içinde
 * de iç içe doğru katmanda açılır) burada; içerik tembel `PqcFixGuide` parçası. `input` = pqcFixModel girdisi
 * (`fixInputFromPreview` / `fixInputFromRow`); null ise pencere çizilmez.
 *
 * <p>Yenileme planı (2026-12-12, paket F2): `plan` verilirse (`{ plan, canPlan, onPlan }`, pqcPlanModel) rehberin
 * üstünde kaydın MEVCUT yenileme planı; "Planla" çağıranın plan penceresini açar (çağıran bu pencereyi kapatır).
 *
 * <p>Test kancası: `data-slot="pqc-fix-dialog"`.
 */
export default function PqcFixDialog({ open, onClose, input, initialTab = 'steps', plan = null }) {
  const t = useT()
  if (!open || !input) return null
  const title = input.domain ? t('pqc.fix.dialogTitle', input.domain) : t('pqc.fix.dialogTitleGeneric')
  return (
    <ModalShell open={open} onClose={onClose} size="lg" scrollBody icon={Wrench}
      title={<span data-slot="pqc-fix-dialog" className="min-w-0 [overflow-wrap:anywhere]">{title}</span>}>
      {plan?.plan && (
        <div className="mb-4 min-w-0">
          <PqcPlanBlock plan={plan.plan} level={input.level} canPlan={!!plan.canPlan} onPlan={plan.onPlan} domain={input.domain} />
        </div>
      )}
      <LazySection sectionKey={`pqc-fix:${initialTab}`} label={t('pqc.fix.loading')} rows={2}>
        <PqcFixGuide input={input} initialTab={initialTab} />
      </LazySection>
    </ModalShell>
  )
}
