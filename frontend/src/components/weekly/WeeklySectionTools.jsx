import { ChevronDown, CopyPlus } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { Button } from '@/components/shadcn/button'
import {
  DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuLabel, DropdownMenuTrigger,
} from '@/components/shadcn/dropdown-menu'
import { WeeklyFactsButton } from './WeeklyFactsDialog.jsx'
import { hasCarryNumbers } from './weeklyCarry.js'

/**
 * Bölüm araç satırı (2026-11-26, paket 2 + 3) — yalnız düzenlenebilirken:
 *  - P7 "Geçen haftanın sayıları" menüsü: yalnız boş / 0 alanlara getir ya da tümünün üzerine yaz (sayfa onay ister).
 *    Geçen haftanın o bölümünde sayı yoksa görünmez.
 *  - P15 "Sistemden ekle": bu haftanın olay kayıtları / kesintileri / bakım pencereleri / sertifika yenilemeleri → seçilen
 *    satırlar bölüm notuna imleç konumunda Markdown tablo olarak eklenir.
 * Hiçbiri gösterilmeyecekse çizilmez. Test kancaları: `wr-section-tools` (+ `data-section`), `wr-carry-open`,
 * `wr-carry-empty`, `wr-carry-overwrite`, `wr-facts-open`.
 */
export default function WeeklySectionTools({
  section, editable, busy, prevContent, prevWeekLabel, onCarry, facts, reportId, weekLabel, onInsertFacts, defaultKind,
}) {
  const t = useT()
  if (!editable) return null
  const carry = !!onCarry && hasCarryNumbers(prevContent, section)
  if (!carry && !facts) return null
  return (
    <div data-slot="wr-section-tools" data-section={section} className="flex min-w-0 flex-wrap items-center justify-end gap-2">
      {carry && (
        <DropdownMenu modal={false}>
          <DropdownMenuTrigger asChild>
            <Button type="button" variant="outline" size="sm" data-slot="wr-carry-open" disabled={busy} className="pointer-coarse:h-10">
              <CopyPlus aria-hidden="true" /> {t('wr.carry.open')} <ChevronDown aria-hidden="true" />
            </Button>
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end" className="z-(--z-menu) w-64 max-w-[calc(100vw-2rem)]">
            <DropdownMenuLabel className="text-xs font-normal whitespace-normal text-muted-foreground">
              {t('wr.carry.from', prevWeekLabel || '')}
            </DropdownMenuLabel>
            <DropdownMenuItem data-slot="wr-carry-empty" className="whitespace-normal" onSelect={() => onCarry('empty')}>
              {t('wr.carry.empty')}
            </DropdownMenuItem>
            <DropdownMenuItem data-slot="wr-carry-overwrite" className="whitespace-normal" onSelect={() => onCarry('overwrite')}>
              {t('wr.carry.overwrite')}
            </DropdownMenuItem>
          </DropdownMenuContent>
        </DropdownMenu>
      )}
      {facts && (
        <WeeklyFactsButton reportId={reportId} weekLabel={weekLabel} disabled={busy} defaultKind={defaultKind} onInsert={onInsertFacts} />
      )}
    </div>
  )
}
