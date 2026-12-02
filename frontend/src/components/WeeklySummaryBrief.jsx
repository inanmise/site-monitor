import CircularGauge from './ui/CircularGauge.jsx'
import { ShieldAlert, CalendarClock, Siren } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { cn } from '@/lib/utils'

const BAND_COLOR = {
  green: 'var(--ok, #16a34a)',
  amber: 'var(--severity-warn, #d97706)',
  red: 'var(--danger, #dc3545)',
}

/** Kademe rozeti tonu (renk + METİN — eskiden yalnız sol kenar rengiydi, P13). */
const TIER_TONE = {
  1: 'border-destructive/50 text-destructive',
  2: 'border-orange-500/50 text-orange-700 dark:text-orange-400',
  3: 'border-amber-500/50 text-amber-700 dark:text-amber-400',
  4: 'text-muted-foreground',
}

/** Backend snake_case (spring.jackson SNAKE_CASE) → normalize; camelCase fallback güvenlik için. */
function normItem(a) {
  return {
    name: a.name,
    type: a.type,
    tier: a.tier,
    daysLeft: a.days_left ?? a.daysLeft,
    hasOpenAlarm: a.has_open_alarm ?? a.hasOpenAlarm,
  }
}

function ActionList({ items, t }) {
  if (!items || items.length === 0) {
    return <p data-slot="wr-sum-empty" className="px-2.5 py-2 text-sm text-muted-foreground">{t('wr.sumNoRecords')}</p>
  }
  return (
    <ul className="m-0 flex list-none flex-col divide-y p-0">
      {items.map((raw, i) => {
        const a = normItem(raw)
        const tier = Number.isInteger(a.tier) && a.tier >= 1 && a.tier <= 4 ? a.tier : null
        return (
          <li key={`${a.name}#${i}`} data-slot="wr-sum-row" data-tier={tier ?? undefined}
            className="flex min-w-0 flex-wrap items-center gap-x-2.5 gap-y-1 px-2.5 py-2">
            {/* Ad KESİLMEZ (uzun alan adları sarar) — eskiden tek satıra kırpılıyordu */}
            <span data-slot="wr-sum-name" className="min-w-0 flex-[1_1_12rem] text-sm [overflow-wrap:anywhere]">{a.name}</span>
            <span className="flex flex-wrap items-center gap-1.5">
              {tier != null && (
                <Badge variant="outline" data-slot="wr-sum-tier" className={cn('h-5 rounded-md px-1.5 text-[.65rem] font-bold', TIER_TONE[tier])}>
                  {t('wr.sumTier', tier)}
                </Badge>
              )}
              <span className="text-[.65rem] font-bold tracking-wide text-muted-foreground uppercase">
                {t(a.type === 'domain' ? 'wr.sumTypeDomain' : 'wr.sumTypeCert')}
              </span>
              <span className="text-sm font-semibold whitespace-nowrap tabular-nums">{a.daysLeft != null ? t('wr.sumDaysLeft', a.daysLeft) : '—'}</span>
              {a.hasOpenAlarm && (
                <Badge variant="outline" data-slot="wr-sum-alarm" className="h-5 gap-1 rounded-md border-destructive/50 px-1.5 text-[.65rem] text-destructive">
                  <Siren aria-hidden="true" /> {t('wr.sumHasAlarm')}
                </Badge>
              )}
            </span>
          </li>
        )
      })}
    </ul>
  )
}

/**
 * Executive özet — 01 · Özet bloğu. Sol: yönetici paragrafı; sağ: sağlık skoru (dairesel gösterge + delta);
 * altında Aksiyon Gerektirenler kolonu + (kayıt varsa) Önümüzdeki 30 Gün kolonu — lookahead boşsa o kolon
 * hiç render edilmez (kullanıcı isteği). `kpis.summary` yoksa (eski/veri-yok) hiç render etmez.
 *
 * 2026-11-26 (P13): shadcn / Tailwind (eski `.wr-sum*` App.css kuralları silindi). Kademe yalnız kenar rengiyle değil
 * "Kademe N" rozetiyle, açık alarm metinli rozetle; adlar kesilmez. Test kancaları: `wr-sum`, `wr-sum-score`
 * (+ `data-band`), `wr-sum-delta` (+ `data-dir`), `wr-sum-col`, `wr-sum-row` (+ `data-tier`), `wr-sum-alarm`.
 */
export default function WeeklySummaryBrief({ kpis, t, lang }) {
  const s = kpis?.summary
  if (!s) return null
  const score = s.score || {}
  const scoreVal = score.value ?? 0
  const band = score.band || 'red'
  const color = BAND_COLOR[band] || BAND_COLOR.red
  const delta = score.delta
  const managerText = s.manager_text ?? s.managerText ?? {}
  const paragraph = managerText[lang === 'en' ? 'en' : 'tr'] || managerText.tr || ''
  const lookahead = s.lookahead ?? s.lookahead14

  return (
    <div data-slot="wr-sum" className="mb-5 flex min-w-0 flex-col gap-4">
      <div className="flex min-w-0 flex-wrap items-center gap-6 border-b pb-4">
        <p className="min-w-0 flex-[1_1_20rem] text-base leading-relaxed">{paragraph}</p>
        <div data-slot="wr-sum-score" data-band={band} className="flex min-w-28 flex-col items-center gap-1">
          <div className="relative flex size-24 items-center justify-center">
            <CircularGauge value={scoreVal} color={color} />
            <div data-slot="wr-sum-score-num" className="text-[40px] leading-none font-light tabular-nums" style={{ color }}>{scoreVal}</div>
          </div>
          {delta != null && delta !== 0 && (
            <div data-slot="wr-sum-delta" data-dir={delta > 0 ? 'up' : 'down'}
              className={cn('text-sm font-bold', delta > 0 ? 'text-success' : 'text-destructive')}>
              {delta > 0 ? '▲' : '▼'} {Math.abs(delta)}
            </div>
          )}
          <div className="text-[.66rem] font-bold tracking-wider text-muted-foreground uppercase">{t('wr.sumScore')}</div>
        </div>
      </div>
      <div className="grid min-w-0 grid-cols-1 gap-5 @container md:grid-cols-[repeat(auto-fit,minmax(16rem,1fr))]">
        <section data-slot="wr-sum-col" className="min-w-0 overflow-hidden rounded-lg border">
          <h4 className="flex items-center gap-1.5 border-b bg-muted/40 px-2.5 py-2 text-[.68rem] font-bold tracking-wider text-muted-foreground uppercase">
            <ShieldAlert aria-hidden="true" className="size-3.5 shrink-0" /> {t('wr.sumActions')}
          </h4>
          <ActionList items={s.actions} t={t} />
        </section>
        {lookahead && lookahead.length > 0 && (
          <section data-slot="wr-sum-col" className="min-w-0 overflow-hidden rounded-lg border">
            <h4 className="flex items-center gap-1.5 border-b bg-muted/40 px-2.5 py-2 text-[.68rem] font-bold tracking-wider text-muted-foreground uppercase">
              <CalendarClock aria-hidden="true" className="size-3.5 shrink-0" /> {t('wr.sumLookahead')}
            </h4>
            <ActionList items={lookahead} t={t} />
          </section>
        )}
      </div>
    </div>
  )
}
