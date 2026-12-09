import { Info } from 'lucide-react'
import { useT } from '../../i18n'
import { cn } from '@/lib/utils'
import HintPopover from './HintPopover'
import { explainLines } from '../../utils/availabilityExplain'
import { formatRatePercent } from '../../i18n/dateLocale.js'

/**
 * "Bu oran nasıl hesaplandı?" açıklaması (R1, 2026-12-03) — erişilebilirlik sayısının yanında TEK bileşen. Satırlar
 * `utils/availabilityExplain` katalogundan; yüzeye özgü olan yalnız dönem satırı. `AvailabilityExplain` başka bir
 * açılır pencerenin İÇİNDE (izleme kartının SLA penceresi) blok olarak, `AvailabilityHint` ise sayının yanında dokun-gör
 * düğmesi olarak kullanılır (HintPopover — dokunmatikte de açılır, 40 px vuruş alanı).
 */
export function AvailabilityExplain({ className, ...opts }) {
  const t = useT()
  const lines = explainLines(opts)
  return (
    <div data-slot="availability-explain" className={cn('flex flex-col gap-1 text-xs leading-relaxed', className)}>
      <span className="font-semibold text-foreground">{t('avail.how.title')}</span>
      <ul className="m-0 flex list-none flex-col gap-0.5 p-0 text-muted-foreground">
        {lines.map((l) => (
          <li key={l.key} data-key={l.key} className="[overflow-wrap:anywhere]">
            {t(l.key, ...(l.key === 'avail.how.target' ? [formatRatePercent(l.params[0])] : l.params))}
          </li>
        ))}
      </ul>
    </div>
  )
}

export default function AvailabilityHint({ className, triggerClassName, ...opts }) {
  const t = useT()
  return (
    <HintPopover
      content={<AvailabilityExplain {...opts} />}
      aria-label={t('avail.how.trigger')}
      data-slot="availability-hint"
      triggerClassName={cn('align-middle text-muted-foreground', triggerClassName)}
      className={cn('max-w-[min(22rem,calc(100vw-1rem))] whitespace-normal', className)}>
      <Info aria-hidden="true" className="size-3.5" />
    </HintPopover>
  )
}
