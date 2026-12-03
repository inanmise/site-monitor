/**
 * Nöbet Rutinleri — aylık takvim (2026-12-03, kullanıcı isteği: "rutinden doğrudan aylık takvime geçip oradan ilgili
 * güne hızlıca geçebileyim").
 *
 * Gün sayfasının tarih başlığındaki "Takvim" düğmesi (ya da `m` kısayolu) bir açılır pencere açar: ayın günleri, her gün
 * kendi durum noktasıyla (tamamlandı / kısmen / eksik / kaçırıldı / açık), resmî tatiller bayrak ve adıyla, hafta sonu
 * soluk, bugün ve seçili gün belirgin. Güne tıklamak (ya da Enter) o günün rutin sayfasını açar ve pencereyi kapatır.
 *
 * Veri: `GET /teams/{id}/calendar?from&to` — her zaman TAM ay (sunucu bugünden 31 gün ilerisine izin verir; takvim
 * bugünün ayından ileri gitmez, ayın sonu bu sınırın içindedir). Böylece ayın yaklaşan tatilleri ve hafta sonları da
 * görünür; gelecek günler yine seçilemez. Geriye en çok `MAX_MONTHS_BACK` ay gidilir (saklama süresi, varsayılan 730
 * gün) — rutinin başlangıç tarihi sınır DEĞİL: duraklatılıp yeniden açılan rutinde `routine_since` bugüne kayar ama
 * eski aylardaki kayıtlı günler açılabilir olmalı. Ay başına bellek önbelleği (60 sn) — aynı açılışta aylar arasında
 * gidip gelmek yeniden okumaz; her açılışta ve takım değişince sıfırlanır. Her okuma iptal edilebilir ve sıra
 * numaralıdır (geç yanıt düşer). Okunamayan ay "okunamadı + yeniden dene" der; tarihler yine seçilebilir (renksiz).
 *
 * Klavye (WAI "date grid"): ızgarada tek odaklanabilir gün; ← → gün, ↑ ↓ hafta, Home / End haftanın başı / sonu,
 * PageUp / PageDown ay; Enter / Boşluk günü açar. Gelecek gün açılmaz.
 *
 * Test kancaları: tetik `or-cal-open`, pencere `or-cal` (`data-month`, `data-state` loading | ok | failed), gün
 * `or-cal-day` (`data-date`, `data-status`, `data-kind` HOLIDAY | WEEKEND, `data-selected`, `data-today`, `data-future`),
 * ay okları `or-cal-prev` / `or-cal-next`, `or-cal-today`, tatil listesi `or-cal-holidays` / `or-cal-holiday`.
 */
import { memo, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { CalendarDays, ChevronLeft, ChevronRight, Flag, RotateCcw } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { Popover, PopoverContent, PopoverTrigger } from '@/components/shadcn/popover'
import { cn } from '@/lib/utils'
import { api } from '../../api/client'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { localeFor } from '../../i18n/dateLocale.js'
import { isIsoDate, shortDate, thrownResult } from './routineModel.js'
import { COUNTED_STATUSES, dayLabel, normalizeStatus, statusSwatch } from './RoutineHeatmap.jsx'
import {
  calendarKeyTarget, clampDate, holidayNameOf, isMonth, longDate, monthGrid, monthOf, monthRange, monthTitle, nonWorkdayKind,
  sameDayInMonth, shiftMonth,
} from './routineDates.js'

/** Bir ayın verisi bu süre taze sayılır (sonra pencere açılınca yeniden okunur). */
export const CAL_CACHE_MS = 60_000
/** Bugünün ayından en çok bu kadar ay geriye gidilir (rutin kayıtlarının varsayılan saklama süresi 730 gün). */
export const MAX_MONTHS_BACK = 24

const LEGEND = ['COMPLETED', 'COMPLETED_PARTIAL', 'INCOMPLETE', 'MISSED', 'OPEN']

function CalendarGridImpl({ month, rows, today, selected, focusDate, onFocusDate, onPick, locale, t, minMonth }) {
  const weeks = useMemo(() => monthGrid(month), [month])
  const byDate = useMemo(() => {
    const m = new Map()
    for (const r of rows || []) if (r && isIsoDate(r.date)) m.set(r.date, r)
    return m
  }, [rows])
  const gridRef = useRef(null)
  // Klavyeyle gezinti odağı yeni hücreye taşır. Ay değişince eski hücre DOM'dan kalkar ve odak gövdeye düşer; bu yüzden
  // "odak ızgarada mı" yetmez — tuşla istenen gezinti işaretlenir. Ay oklarıyla gezinti odağı düğmede bırakır.
  const wantFocus = useRef(false)
  useEffect(() => {
    const el = gridRef.current?.querySelector(`[data-slot="or-cal-day"][data-date="${focusDate}"]`)
    if (el && (wantFocus.current || gridRef.current.contains(document.activeElement))) el.focus()
    wantFocus.current = false
  }, [focusDate, month])

  const onKeyDown = (e) => {
    if (e.altKey || e.ctrlKey || e.metaKey) return
    const raw = calendarKeyTarget(e.key, focusDate)
    if (!raw) return
    e.preventDefault()
    const next = clampDate(raw, today)
    // Gidilemeyen hedef (bugünden ileri, geri sınırın öncesi): odak yerinde kalır
    if (next === focusDate) return
    if (minMonth && monthOf(next) < minMonth) return
    wantFocus.current = true
    onFocusDate(next)
  }
  const weekdays = [1, 2, 3, 4, 5, 6, 7]
  return (
    <div role="grid" aria-label={monthTitle(month, locale)} ref={gridRef} onKeyDown={onKeyDown}
      className="flex flex-col gap-1" data-slot="or-cal-grid">
      <div role="row" className="grid grid-cols-7 gap-1">
        {weekdays.map((wd) => (
          <span key={wd} role="columnheader" aria-label={t(`or.weekday.${wd}`)}
            className={cn('py-1 text-center text-[11px] font-medium uppercase', wd >= 6 ? 'text-muted-foreground/70' : 'text-muted-foreground')}>
            {t(`or.weekdayShort.${wd}`)}
          </span>
        ))}
      </div>
      {weeks.map((cells, wi) => (
        <div role="row" key={wi} className="grid grid-cols-7 gap-1">
          {cells.map((d, ci) => {
            // Ay dışı boş hücre ağaçta kalır: ilk haftanın günleri doğru sütun başlığıyla okunur
            if (!d) return <span key={`x${ci}`} role="gridcell" />
            const row = byDate.get(d)
            const future = today && d > today
            const kind = row ? nonWorkdayKind(row) : null
            const holiday = row ? holidayNameOf(row) : null
            const status = row ? normalizeStatus(row.status) : null
            const dot = row && !future && row.workday !== false && COUNTED_STATUSES.includes(status) ? statusSwatch(status) : null
            const isSel = d === selected
            const isToday = d === today
            const label = row
              ? `${dayLabel(row, d, { t, locale, withYear: true })}${kind === 'HOLIDAY' && holiday ? ` · ${t('or.cal.holidayAria')}` : ''}`
              : `${longDate(d, locale)}${holiday ? ` · ${holiday}` : ''}`
            return (
              <span role="gridcell" key={d} aria-selected={isSel}>
                <Button type="button" variant="ghost" data-slot="or-cal-day" data-date={d}
                  data-status={row ? (future ? 'FUTURE' : (row.workday === false ? 'NOT_WORKDAY' : status)) : 'UNKNOWN'}
                  data-kind={kind || undefined} data-selected={isSel || undefined} data-today={isToday || undefined}
                  data-future={future || undefined} aria-current={isToday ? 'date' : undefined}
                  aria-label={future ? `${label} · ${t('or.cal.future')}` : label}
                  aria-disabled={future || undefined} title={holiday || undefined}
                  tabIndex={d === focusDate ? 0 : -1}
                  onFocus={() => { if (!future && d !== focusDate) onFocusDate(d) }}
                  onClick={() => { if (!future) onPick(d) }}
                  className={cn(
                    'relative flex h-10 w-full min-w-0 flex-col items-center justify-center gap-0.5 rounded-md p-0 text-sm tabular-nums',
                    kind && 'bg-muted/60',
                    holiday && kind && 'bg-amber-500/10 dark:bg-amber-500/15',
                    future && 'opacity-45',
                    future && 'cursor-not-allowed',
                    isSel && 'ring-2 ring-primary ring-offset-1 ring-offset-popover',
                  )}>
                  <span className={cn('leading-none',
                    isToday ? 'font-bold text-primary' : holiday ? 'font-medium text-amber-800 dark:text-amber-300' : kind ? 'text-muted-foreground' : 'font-medium')}>
                    {Number(d.slice(8, 10))}
                  </span>
                  <span aria-hidden="true" className={cn('size-1.5 rounded-full', dot ? dot.className : 'bg-transparent')} style={dot?.style} />
                  {holiday && (
                    <Flag aria-hidden="true" data-slot="or-cal-day-flag"
                      className="absolute top-0.5 right-0.5 size-2.5 text-amber-700 dark:text-amber-300" />
                  )}
                </Button>
              </span>
            )
          })}
        </div>
      ))}
    </div>
  )
}
const CalendarGrid = memo(CalendarGridImpl)

/**
 * Tetik + açılır pencere. `open` / `onOpenChange` dışarıdan (kısayol `m` açabilsin), `onSelect(date)` gün sayfasına gider.
 */
export default function RoutineMonthCalendar({ teamId, date, today, open, onOpenChange, onSelect, triggerClassName }) {
  const t = useT()
  const { lang } = useLanguage()
  const locale = localeFor(lang)
  const [month, setMonth] = useState(() => monthOf(date) || monthOf(today))
  const [focusDate, setFocusDate] = useState(date || today)
  const [state, setState] = useState({ status: 'idle', rows: null, res: null })
  // Açılış oturumu: her açılış yeni bir oturum — önbellek oturuma bağlı (pencere kapalıyken bir gün tamamlanmış /
  // işaretlenmiş olabilir; önbellek yalnız aynı açılışta aylar arasında gidip gelmek içindir)
  const [session, setSession] = useState(0)
  const [openSeen, setOpenSeen] = useState(false)
  const cache = useRef({ key: null, map: new Map() })
  const seq = useRef(0)
  const abort = useRef(null)
  const contentRef = useRef(null)

  // Açılırken (çizim sırasında, efektlerden ÖNCE) seçili günün ayına dön, odak seçili günde — okuma efekti eski ayı
  // görüp boşa istek atmasın
  if (open !== openSeen) {
    setOpenSeen(open)
    if (open) {
      setMonth(monthOf(date) || monthOf(today))
      setFocusDate(date || today)
      setSession((s) => s + 1)
    }
  }

  const load = useCallback(async (m, { force = false } = {}) => {
    const r = monthRange(m)
    if (!r || teamId == null) return
    const cacheKey = `${teamId}|${session}`
    if (cache.current.key !== cacheKey) cache.current = { key: cacheKey, map: new Map() }
    const key = m
    const hit = cache.current.map.get(key)
    if (!force && hit && Date.now() - hit.at < CAL_CACHE_MS) {
      seq.current += 1
      abort.current?.abort()
      setState({ status: 'ok', rows: hit.rows, res: null })
      return
    }
    const my = ++seq.current
    abort.current?.abort()
    const ac = new AbortController()
    abort.current = ac
    setState({ status: 'loading', rows: null, res: null })
    // Tam ay: takvim bugünün ayından ileri gitmez, ayın sonu sunucunun 31 günlük ileri sınırı içindedir
    let res
    try { res = await api.oncallRoutines.calendar(teamId, { from: r.from, to: r.to, signal: ac.signal }) } catch (e) { res = thrownResult(e) }
    if (my !== seq.current || ac.signal.aborted) return
    if (res === null) return
    if (res?.success === true && Array.isArray(res.data?.days)) {
      cache.current.map.set(key, { at: Date.now(), rows: res.data.days })
      setState({ status: 'ok', rows: res.data.days, res: null })
    } else {
      setState({ status: 'failed', rows: null, res })
    }
  }, [teamId, session])

  useEffect(() => {
    if (!open || !isMonth(month)) return undefined
    load(month)
    return () => abort.current?.abort()
  }, [open, month, load])

  const todayMonth = monthOf(today)
  const minMonth = todayMonth ? shiftMonth(todayMonth, -MAX_MONTHS_BACK) : null
  const canNext = !!todayMonth && month < todayMonth
  const canPrev = !minMonth || month > minMonth
  const goMonth = (n) => {
    setMonth(shiftMonth(month, n))
    // Odak yeni ayın aynı gününe (ay kısaysa son gününe; gelecekse bugüne)
    setFocusDate(clampDate(sameDayInMonth(isIsoDate(focusDate) ? focusDate : `${month}-01`, n), today))
  }
  const onFocusDate = useCallback((d) => {
    const m = monthOf(d)
    // Klavye de ay okları gibi geri sınırın öncesine gitmez
    if (m && minMonth && m < minMonth) return
    setFocusDate(d)
    if (m && m !== month) setMonth(m)
  }, [month, minMonth])
  const pick = useCallback((d) => {
    onOpenChange(false)
    onSelect(d)
  }, [onOpenChange, onSelect])

  const holidays = useMemo(() => (state.rows || []).filter((r) => holidayNameOf(r)), [state.rows])

  return (
    <Popover open={open} onOpenChange={onOpenChange}>
      <PopoverTrigger asChild>
        <Button type="button" variant="outline" size="sm" data-slot="or-cal-open" aria-keyshortcuts="m"
          className={cn('gap-1.5 pointer-coarse:h-10', triggerClassName)}>
          <CalendarDays aria-hidden="true" />{t('or.cal.open')}
        </Button>
      </PopoverTrigger>
      <PopoverContent ref={contentRef} align="end" collisionPadding={12}
        className="z-(--z-menu) flex max-h-(--radix-popover-content-available-height) w-[min(22rem,calc(100vw-1.5rem))] flex-col gap-3 overflow-y-auto overscroll-contain p-3"
        data-slot="or-cal" data-month={month} data-state={state.status}
        aria-label={t('or.cal.title')}
        onOpenAutoFocus={(e) => {
          e.preventDefault()
          contentRef.current?.querySelector?.('[data-slot="or-cal-day"][tabindex="0"]')?.focus()
        }}>
        <div className="flex items-center justify-between gap-2">
          <Button type="button" variant="ghost" size="icon" className="size-8 pointer-coarse:size-10" data-slot="or-cal-prev"
            aria-label={t('or.cal.prevMonth')} disabled={!canPrev} onClick={() => goMonth(-1)}>
            <ChevronLeft aria-hidden="true" />
          </Button>
          <p className="m-0 text-sm font-semibold first-letter:uppercase" aria-live="polite" data-slot="or-cal-title">{monthTitle(month, locale)}</p>
          <Button type="button" variant="ghost" size="icon" className="size-8 pointer-coarse:size-10" data-slot="or-cal-next"
            aria-label={t('or.cal.nextMonth')} disabled={!canNext} onClick={() => goMonth(1)}>
            <ChevronRight aria-hidden="true" />
          </Button>
        </div>

        <CalendarGrid month={month} rows={state.rows} today={today} selected={date} focusDate={focusDate}
          onFocusDate={onFocusDate} onPick={pick} locale={locale} t={t} minMonth={minMonth} />

        {state.status === 'failed' && (
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-destructive/30 bg-destructive/5 px-2.5 py-2 text-xs"
            role="alert" data-slot="or-cal-failed">
            <span className="min-w-0 [overflow-wrap:anywhere]">{t('or.cal.loadFailed')}</span>
            <Button type="button" size="sm" variant="outline" className="h-8 pointer-coarse:h-10" data-slot="or-cal-retry"
              onClick={() => load(month, { force: true })}>
              <RotateCcw aria-hidden="true" />{t('or.retry')}
            </Button>
          </div>
        )}

        {holidays.length > 0 && (
          <ul className="m-0 flex list-none flex-col gap-1 border-t p-0 pt-2" data-slot="or-cal-holidays"
            aria-label={t('or.cal.holidaysLabel')}>
            {holidays.map((h) => (
              <li key={h.date} data-slot="or-cal-holiday" data-date={h.date} className="flex items-start gap-2 text-xs">
                <Flag aria-hidden="true" className="mt-0.5 size-3 shrink-0 text-amber-700 dark:text-amber-300" />
                <span className="min-w-0 [overflow-wrap:anywhere]">
                  <span className="font-medium tabular-nums">{shortDate(h.date)}</span> · {holidayNameOf(h)}
                  {h.workday === true && <span className="text-muted-foreground"> · {t('or.cal.holidayWorking')}</span>}
                </span>
              </li>
            ))}
          </ul>
        )}

        <div className="flex flex-wrap items-center justify-between gap-2 border-t pt-2">
          <ul className="m-0 flex list-none flex-wrap gap-x-3 gap-y-1 p-0 text-[11px] text-muted-foreground" data-slot="or-cal-legend"
            aria-label={t('or.cal.legend')}>
            {LEGEND.map((s) => {
              const sw = statusSwatch(s)
              return (
                <li key={s} className="inline-flex items-center gap-1">
                  <span aria-hidden="true" className={cn('size-2 rounded-full', sw.className)} style={sw.style} />{t(`or.status.${s}`)}
                </li>
              )
            })}
            <li className="inline-flex items-center gap-1">
              <Flag aria-hidden="true" className="size-2.5 text-amber-700 dark:text-amber-300" />{t('or.cal.holidayLegend')}
            </li>
          </ul>
          <Button type="button" variant="outline" size="sm" className="h-8 pointer-coarse:h-10" data-slot="or-cal-today"
            disabled={date === today} onClick={() => pick(today)}>
            {t('or.week.today')}
          </Button>
        </div>
      </PopoverContent>
    </Popover>
  )
}
