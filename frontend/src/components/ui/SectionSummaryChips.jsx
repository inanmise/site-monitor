import { memo } from 'react'
import { Badge } from '@/components/shadcn/badge'
import { cn } from '@/lib/utils'
import { useT } from '../../i18n/index.jsx'
import { BADGE_WRAP, BADGE_TEXT } from './badgeWrap.js'
import { capChips } from './sectionSummary.js'

// Ton → shadcn Badge renkleri (MonitorStatsBar / TodayPanel tonlarıyla aynı aile). Kartta sol renk şeridi YOK.
const TONE_CLASS = {
  neutral: 'border-border bg-muted text-muted-foreground',
  success: 'bg-success/15 text-success dark:bg-success/20',
  info: 'bg-primary/10 text-primary dark:bg-primary/20',
  warning: 'bg-amber-500/15 text-amber-700 dark:bg-amber-500/20 dark:text-amber-300',
  high: 'bg-orange-500/15 text-orange-700 dark:bg-orange-500/20 dark:text-orange-300',
  danger: 'bg-destructive/10 text-destructive dark:bg-destructive/20',
}

/**
 * Kapalı başlığın özet çipleri (2026-12-25). Her çip "etiket · sayı" — sarar, asla kesilmez (BADGE_WRAP). Kap
 * `aria-hidden` DEĞİL: başlık düğmesi `aria-describedby` ile bu kaba bağlanır (ekran okuyucu açıklama olarak okur).
 * Çip yoksa hiçbir şey çizilmez (bilinmeyen = çip yok, asla "0").
 *
 * Test kancaları: kap `data-slot="stats-toggle-summary"`, çip `data-slot="stats-chip"` + `data-key` + `data-tone`,
 * fazlalık çipi `data-slot="stats-chip-more"`.
 *
 * @param {Array<{key,label,value,tone}>} chips
 * @param {number} [max=6] en çok kaç çip; kalan "+N" çipinde
 * @param {string} [id] kap kimliği (aria-describedby hedefi)
 * @param {string} [className]
 */
function SectionSummaryChips({ chips, max = 6, id, className }) {
  const t = useT()
  const { shown, rest } = capChips(chips, max)
  if (shown.length === 0) return null
  return (
    <span id={id} data-slot="stats-toggle-summary" className={cn('flex min-w-0 flex-wrap items-center gap-1.5', className)}>
      {shown.map((c) => (
        <Badge key={c.key} variant="outline" data-slot="stats-chip" data-key={c.key} data-tone={c.tone}
          className={cn(BADGE_WRAP, 'min-h-6 gap-1.5 rounded-md px-2 text-xs font-medium', TONE_CLASS[c.tone] || TONE_CLASS.neutral)}>
          <span className={BADGE_TEXT}>{c.label}</span>
          <span className="font-semibold tabular-nums">{c.value}</span>
        </Badge>
      ))}
      {rest > 0 && (
        <Badge variant="outline" data-slot="stats-chip-more"
          className={cn(BADGE_WRAP, 'min-h-6 rounded-md px-2 text-xs font-medium', TONE_CLASS.neutral)}>
          <span className={BADGE_TEXT}>{t('stats.chipsMore', rest)}</span>
        </Badge>
      )}
    </span>
  )
}

export default memo(SectionSummaryChips)
