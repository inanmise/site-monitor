import { lazy, useState } from 'react'
import { BookOpen } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import LazySection from '../ui/LazySection.jsx'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'

// Kılavuz tembel parça: sayfa açılışında indirilmez, yalnız düğmeye basılınca (kapı lazyChunks.test.js)
const HeartbeatUsageGuide = lazy(() => import('./HeartbeatUsageGuide.jsx'))

/**
 * "Nasıl kullanılır?" düğmesi + tembel kullanım kılavuzu penceresi (2026-12-25). Her yerleşim kendi durumunu tutar (sayfa
 * başlığı, boş durum, Bağlantı sekmesi, anahtar penceresi, form): pencere iç içe açılabilir (ModalShell katman derinliği).
 * `monitor` verilirse kılavuz o izlemenin gerçek ping adresini kullanır.
 *
 * <p>Parça yüklenirken yalnız ekran okuyucuya "yükleniyor" denir (LazySection'ın iskeleti başlık satırına sığmaz);
 * yüklenemezse hata sınırı (bayat paket → bir kez yenileme) devreye girer.
 */
export default function HeartbeatGuideButton({
  monitor = null, label, variant = 'outline', size = 'sm', slot = 'hbm-guide-open', className, openSection = null,
}) {
  const t = useT()
  const [open, setOpen] = useState(false)
  return (
    <>
      <Button type="button" variant={variant} size={size} data-slot={slot} aria-haspopup="dialog"
        className={cn(variant === 'link' ? 'h-auto min-h-0 p-0 whitespace-normal pointer-coarse:min-h-10' : 'pointer-coarse:h-10', className)}
        onClick={() => setOpen(true)}>
        <BookOpen aria-hidden="true" />{label || t('hbm.guide.open')}
      </Button>
      {open && (
        <LazySection sectionKey="hbm-guide"
          fallback={<span data-slot="hbm-guide-loading" role="status" className="sr-only">{t('hbm.guide.loading')}</span>}>
          <HeartbeatUsageGuide monitor={monitor} openSection={openSection} onClose={() => setOpen(false)} />
        </LazySection>
      )}
    </>
  )
}
