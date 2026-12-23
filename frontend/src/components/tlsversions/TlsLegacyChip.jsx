import { ShieldQuestion, TriangleAlert, X } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'

/**
 * "Eski TLS açık (N)" hızlı süzgeci (2026-12-24) — Sertifika Panosu ve Tüm Sertifikalar.
 *
 * <ul>
 *   <li>`count > 0` ya da süzgeç etkin → basılı / basılmamış düğme (`aria-pressed`); tekrar basınca süzgeç kalkar.</li>
 *   <li>`count === 0` ve hiçbir sürüm durumu bilinmeyen sertifika var (`unknown > 0`) → etkileşimsiz NÖTR not:
 *       "0" ya da "sorun yok" diye okunmaz — durum bilinmiyor.</li>
 *   <li>İkisi de yok → hiçbir şey çizilmez (sayı bilinmiyorsa `count` null gelir; bu da çizilmez).</li>
 * </ul>
 *
 * Test kancaları: `data-slot="tls-legacy-chip"` (+ `data-active`), `tls-legacy-unknown`.
 */
export default function TlsLegacyChip({ count, unknown = 0, active = false, onToggle, className }) {
  const t = useT()
  const n = Number.isFinite(count) ? count : null
  const u = Number.isFinite(unknown) ? unknown : 0
  if (active || (n != null && n > 0)) {
    return (
      <div className={cn('flex flex-wrap items-center gap-2', className)}>
        <Button type="button" variant="outline" size="sm" data-slot="tls-legacy-chip" data-active={active ? 'true' : undefined}
          aria-pressed={active} onClick={onToggle}
          aria-label={active ? t('tlsv.quick.ariaActive', n ?? 0) : t('tlsv.quick.aria', n ?? 0)}
          className={cn('h-auto min-h-8 rounded-full px-3 py-1 text-left whitespace-normal max-md:min-h-10 pointer-coarse:min-h-10',
            active
              ? 'border-amber-600 bg-amber-500/15 font-semibold text-amber-900 hover:bg-amber-500/25 dark:text-amber-200'
              : 'border-amber-500/45 text-amber-800 hover:bg-amber-500/10 dark:text-amber-300')}>
          <TriangleAlert aria-hidden="true" />
          <span className="min-w-0 [overflow-wrap:anywhere]">{t('tlsv.quick.legacy', n ?? 0)}</span>
          {active && <X aria-hidden="true" />}
        </Button>
      </div>
    )
  }
  if (u > 0) {
    return (
      <p data-slot="tls-legacy-unknown" className={cn('m-0 flex items-start gap-1.5 text-xs text-muted-foreground', className)}>
        <ShieldQuestion aria-hidden="true" className="mt-px size-3.5 shrink-0" />
        <span className="min-w-0 [overflow-wrap:anywhere]">{t('tlsv.quick.unknown', u)}</span>
      </p>
    )
  }
  return null
}
