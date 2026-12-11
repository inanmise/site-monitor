import { Atom } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { Card } from '@/components/shadcn/card'
import { cn } from '@/lib/utils'
import { PQC_TONE, pqcOfRow } from './pqcModel.js'

/**
 * Sertifika penceresinin SSL sekmesinde kuantum geçişi özeti (2026-12-11, paket D2): seviye, anlamı ve nedenler.
 * Seviye SUNUCUDAN gelir (`pqc_level` / `pqc_reasons` — canlı önizleme ve liste satırı aynı kural); yoksa (eski sunucu)
 * hiçbir şey çizilmez. Yalnız READY yeşil; bilinmeyen / uygulanmaz nötr.
 *
 * <p>Test kancaları: `data-slot="pqc-ssl-card"` (+ `data-level`), `pqc-ssl-reason` (+ `data-code`).
 */
export default function PqcSslCard({ data }) {
  const t = useT()
  const p = pqcOfRow(data)
  if (!p) return null
  const { level, reasons } = p
  return (
    <Card data-slot="pqc-ssl-card" data-level={level} className="flex min-w-0 flex-row items-start gap-3 p-4">
      <span aria-hidden="true"
        className={cn('flex size-10 shrink-0 items-center justify-center rounded-lg border', PQC_TONE[level])}>
        <Atom className="size-5" />
      </span>
      <div className="flex min-w-0 flex-col gap-1">
        <p className="m-0 text-sm font-semibold">
          {t('pqc.title')}: <span data-slot="pqc-ssl-level">{t(`pqc.level.${level}`)}</span>
        </p>
        <p className="m-0 text-xs leading-relaxed text-muted-foreground [overflow-wrap:anywhere]">{t(`pqc.desc.${level}`)}</p>
        {reasons.length > 0 && (
          <ul className="m-0 mt-1 flex list-none flex-col gap-1 p-0">
            {reasons.map((code) => (
              <li key={code} data-slot="pqc-ssl-reason" data-code={code}
                className="flex min-w-0 items-start gap-1.5 text-xs leading-relaxed">
                <span aria-hidden="true" className="mt-1.5 size-1.5 shrink-0 rounded-full bg-current opacity-70" />
                <span className="min-w-0 [overflow-wrap:anywhere]">{t(`pqc.reason.${code}`)}</span>
              </li>
            ))}
          </ul>
        )}
      </div>
    </Card>
  )
}
