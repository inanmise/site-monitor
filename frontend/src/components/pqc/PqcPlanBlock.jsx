import { CalendarCheck2, CalendarPlus, TriangleAlert } from 'lucide-react'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'
import { planAfterDeadline } from './pqcPlanModel.js'

function fmtDay(day, lang) {
  if (!day) return '—'
  const [y, m, d] = day.split('-').map(Number)
  return new Date(Date.UTC(y, m - 1, d)).toLocaleDateString(lang === 'en' ? 'en-GB' : 'tr-TR',
    { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' })
}

/**
 * Kuantum geçişi paket F2 (2026-12-12): sertifikanın MEVCUT yenileme planı (Yenileme Önerileri / Takvim ile aynı plan —
 * yeni bir yazma yolu yok). `plan` = `{ state: 'unknown'|'none'|'set', at, note }` (pqcPlanModel `planOf` /
 * `planFromExtra`). Kritik kaydın planı kural günü ya da sonrasındaysa uyarı (asla yeşil değil); okunamayan plan
 * "plan yok" denmez. "Planla" yalnız `canPlan && onPlan` ile (Yenileme Önerileri'nin kuralı: `inventory.crud` + yönetim
 * kapsamı).
 *
 * <p>Test kancaları: `pqc-plan` (+ `data-state`, `data-variant`), `pqc-plan-late`, `pqc-plan-note`, `pqc-plan-open`.
 */
export default function PqcPlanBlock({ plan, level, canPlan = false, onPlan, variant = 'block', domain }) {
  const t = useT()
  const { lang } = useLanguage()
  if (!plan) return null
  const late = plan.state === 'set' && planAfterDeadline(level, plan.at)
  const button = canPlan && typeof onPlan === 'function' ? (
    <Button type="button" variant="outline" size="sm" data-slot="pqc-plan-open"
      aria-label={domain ? t(plan.state === 'set' ? 'pqc.plan.changeFor' : 'pqc.plan.setFor', domain) : undefined}
      className="h-auto min-h-8 whitespace-normal pointer-coarse:min-h-10" onClick={onPlan}>
      {plan.state === 'set' ? <CalendarCheck2 aria-hidden="true" /> : <CalendarPlus aria-hidden="true" />}
      {t(plan.state === 'set' ? 'pqc.plan.change' : 'pqc.plan.set')}
    </Button>
  ) : null
  const text = plan.state === 'set' ? t('pqc.plan.at', fmtDay(plan.at, lang))
    : plan.state === 'none' ? t('pqc.plan.none') : t('pqc.plan.unknown')
  const row = variant === 'row'
  return (
    <div data-slot="pqc-plan" data-state={plan.state} data-variant={variant} data-late={late ? 'true' : 'false'}
      className={cn('flex min-w-0 flex-col gap-1.5', !row && 'rounded-md border px-3 py-2')}>
      <div className="flex min-w-0 flex-wrap items-center gap-x-3 gap-y-1.5">
        <span className={cn('min-w-0 text-xs [overflow-wrap:anywhere]', plan.state !== 'set' && 'text-muted-foreground')}>
          {!row && <span className="font-semibold">{t('pqc.plan.title')}: </span>}{text}
        </span>
        {button}
      </div>
      {plan.state === 'set' && plan.note && (
        <span data-slot="pqc-plan-note" className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{plan.note}</span>
      )}
      {late && (
        <span data-slot="pqc-plan-late" role="note"
          className="flex min-w-0 items-start gap-1.5 rounded-md border border-warning/40 bg-warning/10 px-2 py-1 text-xs text-warning">
          <TriangleAlert aria-hidden="true" className="mt-0.5 size-3.5 shrink-0" />
          <span className="[overflow-wrap:anywhere]">{t('pqc.plan.late')}</span>
        </span>
      )}
    </div>
  )
}
