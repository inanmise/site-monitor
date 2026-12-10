/**
 * Nöbet Rutinleri — tarih kartının üstündeki kısa ilerleme özeti (2026-12-10): "3 / 11 tamamlandı" + yüzde + ince çubuk.
 * Sayılar ve metin sağ raydaki `DayProgress` kartıyla AYNI kaynaktan (`dayProgressModel`). İş günü olmayan günde gösterilmez
 * (tarih başlığı nedeni zaten söyler); zorunlu sayısı bilinmiyorsa "—" yazılır ve çubuk çizilmez; bilinmeyen asla yeşil değil.
 */
import { memo } from 'react'
import { Progress } from '@/components/shadcn/progress'
import { cn } from '@/lib/utils'
import { useT } from '../../i18n/index.jsx'
import { dayProgressSummary, progressText } from './dayProgressModel.js'

const FILL = {
  done: 'bg-success',
  partial: 'bg-[color-mix(in_oklab,var(--success)_60%,var(--warning))]',
  open: 'bg-primary',
  unknown: 'bg-muted-foreground',
}

function DateProgressImpl({ sheet, progress }) {
  const t = useT()
  const sum = dayProgressSummary(sheet, progress)
  if (!sheet || sum.off) return null
  const bar = sum.pct != null && Number.isFinite(sum.required) && sum.required > 0
  return (
    <div data-slot="or-date-progress" data-state={sum.state} className="flex flex-col gap-1.5">
      <div className="flex flex-wrap items-baseline justify-between gap-x-3 gap-y-0.5">
        <p className="m-0 text-sm font-medium [overflow-wrap:anywhere]" data-slot="or-date-progress-text">{progressText(sum, t)}</p>
        {(bar || !Number.isFinite(sum.required)) && (
          <span className="text-xs text-muted-foreground tabular-nums" data-slot="or-date-progress-pct">
            {bar ? t('or.prog.pct', sum.pct) : '—'}
          </span>
        )}
      </div>
      {bar && (
        <Progress value={sum.pct} max={100} aria-label={t('or.prog.dateAria')} className="h-1.5 bg-muted"
          indicatorClassName={cn(FILL[sum.state] || FILL.open)} />
      )}
    </div>
  )
}

const DateProgress = memo(DateProgressImpl)
export default DateProgress
