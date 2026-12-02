/**
 * Nöbet Rutinleri — gün sayfasının tarih başlığı (2026-12-03, kullanıcı isteği: "ay, gün, tarih kısımları daha net ve
 * belirgin olsun").
 *
 * Solda takvim yaprağı (ayın kısa adı + büyük gün numarası; resmî tatilde amber, hafta sonunda soluk), yanında tam tarih
 * ("26 Kasım 2026"), haftanın günü ve çipler: göreli gün (Bugün / Dün / N gün önce), gün türü (Resmî tatil: ad · Hafta sonu
 * · tatil ama rutin sürüyor). Sağda önceki / sonraki gün ve aylık takvim (`RoutineMonthCalendar`). Adlar sarar, kesilmez.
 *
 * Test kancaları: kök `or-date-header` (`data-date`, `data-kind` WORKDAY | HOLIDAY | WEEKEND | HOLIDAY_WORKING,
 * `data-relative`), yaprak `or-date-tile`, başlık `or-date-title`, çipler `or-date-relative` / `or-date-kind`, düğmeler
 * `or-day-prev` / `or-day-next`.
 */
import { memo } from 'react'
import { CalendarX2, ChevronLeft, ChevronRight, Flag } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { localeFor } from '../../i18n/dateLocale.js'
import { TONE_BADGE } from './routineUi.jsx'
import { holidayButWorking, holidayNameOf, isoWeekday, longDate, monthShortUpper, nonWorkdayKind, relativeDay } from './routineDates.js'
import RoutineMonthCalendar from './RoutineMonthCalendar.jsx'

const CHIP = 'h-auto gap-1 rounded-md overflow-visible whitespace-normal text-xs [overflow-wrap:anywhere]'

/** Göreli gün çipinin metni. */
function relativeText(rel, t) {
  if (!rel) return null
  switch (rel.key) {
    case 'today': return t('or.date.today')
    case 'yesterday': return t('or.date.yesterday')
    case 'tomorrow': return t('or.date.tomorrow')
    case 'ago': return t('or.date.daysAgo', rel.n)
    default: return t('or.date.daysAhead', rel.n)
  }
}

function DayHeaderImpl({ teamId, sheet, onDateChange, calendarOpen, onCalendarOpenChange }) {
  const t = useT()
  const { lang } = useLanguage()
  const locale = localeFor(lang)
  const date = sheet?.date
  const today = sheet?.today
  if (!date) return null
  const wd = isoWeekday(date)
  const kind = nonWorkdayKind(sheet)
  const holiday = holidayNameOf(sheet)
  const working = holidayButWorking(sheet)
  const rel = relativeDay(date, today)
  const dataKind = kind || (working ? 'HOLIDAY_WORKING' : 'WORKDAY')
  const prevDay = () => onDateChange(-1)
  const nextDay = () => onDateChange(1)
  const atToday = !!today && date >= today
  return (
    <section data-slot="or-date-header" data-date={date} data-kind={dataKind} data-relative={rel?.key || undefined}
      aria-label={t('or.date.label')} className="flex flex-wrap items-center gap-x-4 gap-y-3">
      <div className="flex min-w-0 flex-1 basis-[15rem] items-center gap-3">
        <div data-slot="or-date-tile" aria-hidden="true"
          className={cn('flex w-14 shrink-0 flex-col overflow-hidden rounded-xl border bg-card text-center shadow-xs',
            kind === 'HOLIDAY' && 'border-amber-500/50', kind === 'WEEKEND' && 'opacity-80')}>
          <span className={cn('px-1 py-0.5 text-[11px] leading-tight font-semibold tracking-wide',
            kind === 'HOLIDAY' ? 'bg-amber-700 text-white'
              : kind === 'WEEKEND' ? 'bg-muted text-muted-foreground'
                : 'bg-primary text-primary-foreground')}>
            {monthShortUpper(date, locale)}
          </span>
          <span className="py-1 text-2xl leading-none font-bold tabular-nums">{Number(date.slice(8, 10))}</span>
        </div>
        <div className="flex min-w-0 flex-col gap-1">
          <h2 className="m-0 flex flex-col leading-tight" data-slot="or-date-title">
            <span className="text-lg font-semibold [overflow-wrap:anywhere] sm:text-xl">{longDate(date, locale)}</span>
            <span className="text-sm font-normal text-muted-foreground">{wd ? t(`or.weekday.${wd}`) : ''}</span>
          </h2>
          <div className="flex flex-wrap items-center gap-1.5">
            {rel && (
              <Badge variant="outline" data-slot="or-date-relative" data-relative={rel.key}
                className={cn(CHIP, rel.key === 'today' ? TONE_BADGE.open : TONE_BADGE.muted)}>
                {relativeText(rel, t)}
              </Badge>
            )}
            {kind === 'HOLIDAY' && (
              <Badge variant="outline" data-slot="or-date-kind" data-kind="HOLIDAY" className={cn(CHIP, TONE_BADGE.warning)}>
                <Flag aria-hidden="true" />{holiday ? t('or.date.holiday', holiday) : t('or.date.holidayUnnamed')}
              </Badge>
            )}
            {kind === 'WEEKEND' && (
              <Badge variant="outline" data-slot="or-date-kind" data-kind="WEEKEND" className={cn(CHIP, TONE_BADGE.muted)}>
                <CalendarX2 aria-hidden="true" />{wd >= 6 ? t('or.date.weekend') : t('or.date.offDay')}
              </Badge>
            )}
            {kind === 'WEEKEND' && holiday && (
              <Badge variant="outline" data-slot="or-date-kind-holiday" className={cn(CHIP, TONE_BADGE.warning)}>
                <Flag aria-hidden="true" />{t('or.date.holiday', holiday)}
              </Badge>
            )}
            {working && (
              <Badge variant="outline" data-slot="or-date-kind" data-kind="HOLIDAY_WORKING" className={cn(CHIP, TONE_BADGE.warning)}>
                <Flag aria-hidden="true" />{t('or.date.holidayWorking', holiday)}
              </Badge>
            )}
          </div>
        </div>
      </div>
      <div className="flex shrink-0 items-center gap-1 max-sm:ml-auto" data-slot="or-date-actions">
        <Button type="button" variant="outline" size="icon" className="size-8 pointer-coarse:size-10" data-slot="or-day-prev"
          aria-label={t('or.date.prevDay')} aria-keyshortcuts="[" onClick={prevDay}>
          <ChevronLeft aria-hidden="true" />
        </Button>
        <Button type="button" variant="outline" size="icon" className="size-8 pointer-coarse:size-10" data-slot="or-day-next"
          aria-label={t('or.date.nextDay')} aria-keyshortcuts="]" disabled={atToday} onClick={nextDay}>
          <ChevronRight aria-hidden="true" />
        </Button>
        <RoutineMonthCalendar teamId={teamId} date={date} today={today} open={calendarOpen} onOpenChange={onCalendarOpenChange}
          onSelect={(d) => onDateChange(0, d)} triggerClassName="h-8" />
      </div>
    </section>
  )
}

export default memo(DayHeaderImpl)
