import { Atom } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { cn } from '@/lib/utils'
import { BADGE_TEXT, BADGE_WRAP } from '../ui/badgeWrap.js'

/**
 * "PQ imza" rozeti (paket K-A, 2026-12-25): sertifika ML-DSA / SLH-DSA ile imzalanmış. Yalnız bilgi — güven kuralı
 * değişmez. `sig` = `pqDeepModel.pqSignatureOf(...)` ({label, family, verifiable}); null → hiçbir şey çizilmez.
 * Bu JVM imzayı doğrulayamıyorsa ikinci bir nötr rozet "imza doğrulanamadı" der (asla yeşil değil).
 */
export default function PqSignatureBadge({ sig, t, className }) {
  if (!sig) return null
  return (
    <>
      <Badge variant="secondary" data-slot="pq-signature" data-family={sig.family || undefined}
        title={sig.label} className={cn(BADGE_WRAP, 'gap-1 font-normal', className)}>
        <Atom aria-hidden="true" className="size-3" />
        <span className={BADGE_TEXT}>{t('pqsig.badge', sig.label)}</span>
      </Badge>
      {sig.verifiable === false && (
        <Badge variant="outline" data-slot="pq-signature-unverified" className={cn(BADGE_WRAP, 'font-normal')}>
          <span className={BADGE_TEXT}>{t('pqsig.unverified')}</span>
        </Badge>
      )}
    </>
  )
}
