import { useMemo, useState } from 'react'
import { ShieldAlert } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { cn } from '@/lib/utils'
import HintPopover from '../ui/HintPopover.jsx'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import { useElementWidth } from '../../hooks/useElementWidth.js'
import { bandTone, filterTeams, formatBaselineDay, rankTeams, rowPriority, sensitivityTone, TEAM_RANK_FILTERS } from './pqcPriorityModel.js'

// Kuantum geçişi paket G3 (2026-12-12): eylem satırının öncelik / hassasiyet / HNDL rozetleri, HNDL özeti ve takım sıralaması.

const TONE = {
  danger: 'border-destructive/40 bg-destructive/10 text-destructive',
  warning: 'border-warning/40 bg-warning/10 text-warning',
  info: 'border-primary/30 bg-primary/10 text-primary',
  muted: 'border-border bg-muted text-muted-foreground',
  unknown: 'border-dashed border-border bg-card text-muted-foreground',
}
const BADGE = 'h-auto rounded-md overflow-visible whitespace-normal text-left [overflow-wrap:anywhere]'

/** Eylem satırı rozetleri: öncelik (bant + açıklama), veri hassasiyeti, HNDL riski ya da "hassasiyet belirtilmemiş". */
export function PriorityBadges({ row, t, lang }) {
  // Eski sunucu (alanlar yok) → hiç çizilmez: hassasiyet bilinmiyor, "belirtilmemiş" demek yanlış olur
  if (!row || !Object.prototype.hasOwnProperty.call(row, 'data_sensitivity')) return null
  const pr = rowPriority(row)
  const sens = row?.data_sensitivity ?? null
  const sensLabel = sens ? t(`pqc.sens.${sens}`) : t('pqc.sens.none')
  return (
    <div data-slot="pqp-action-prio" className="flex min-w-0 flex-wrap items-center gap-1.5">
      {pr.priority != null && (
        <HintPopover data-slot="pqp-action-priority-trigger" aria-label={t('pqp.prio.aria', row.domain, pr.priority, pr.band)}
          content={<span className="block">
            <strong className="block">{t('pqp.prio.title')}</strong>
            {t('pqp.prio.body')}
            <span className="mt-1 block">{t('pqp.prio.sens', sensLabel)}</span>
          </span>}>
          <Badge variant="outline" data-slot="pqp-action-priority" data-band={pr.band} data-priority={pr.priority}
            className={cn(BADGE, 'tabular-nums', TONE[bandTone(pr.band)])}>
            {t('pqp.prio.badge', new Intl.NumberFormat(lang).format(pr.priority), pr.band)}
          </Badge>
        </HintPopover>
      )}
      <Badge variant="outline" data-slot="pqp-action-sens" data-sens={sens ?? ''}
        className={cn(BADGE, TONE[sensitivityTone(sens)])}>{sensLabel}</Badge>
      {pr.hndl === true && (
        <HintPopover data-slot="pqp-action-hndl-trigger" aria-label={t('pqp.hndl.aria', row.domain)}
          content={<span className="block"><strong className="block">{t('pqp.hndl.title')}</strong>{t('pqp.hndl.body')}</span>}>
          <Badge variant="outline" data-slot="pqp-action-hndl" className={cn(BADGE, TONE.danger)}>
            <ShieldAlert aria-hidden="true" />{t('pqp.hndl.badge')}
          </Badge>
        </HintPopover>
      )}
      {pr.hndl === null && (
        <HintPopover data-slot="pqp-action-hndl-unknown-trigger" aria-label={t('pqp.hndl.unknownTitle')}
          content={<span className="block"><strong className="block">{t('pqp.hndl.unknownTitle')}</strong>{t('pqp.hndl.unknownBody')}</span>}>
          <Badge variant="outline" data-slot="pqp-action-hndl-unknown" className={cn(BADGE, TONE.unknown)}>
            {t('pqp.hndl.unknown')}
          </Badge>
        </HintPopover>
      )}
    </div>
  )
}

/** HNDL özeti: risk altındaki sayı + hassasiyeti bilinmeyen (ayrı sayılır; asla "risk yok" değildir). Eski sunucu → hiç. */
export function HndlSummary({ data, t, lang }) {
  const h = data?.hndl && typeof data.hndl === 'object' ? data.hndl : null
  if (!h) return null
  const fmt = (v) => new Intl.NumberFormat(lang).format(Number(v) || 0)
  const atRisk = Number(h.at_risk) || 0
  const unknown = Number(h.unknown_sensitivity) || 0
  return (
    <p data-slot="pqp-hndl-summary" data-at-risk={atRisk} data-unknown={unknown}
      className={cn('m-0 text-xs [overflow-wrap:anywhere]', atRisk > 0 ? 'text-destructive' : 'text-muted-foreground')}>
      {atRisk > 0 ? t('pqp.hndl.summary', fmt(atRisk)) : unknown === 0 ? t('pqp.hndl.none') : null}
      {unknown > 0 && <>{atRisk > 0 ? ' ' : ''}{t('pqp.hndl.summaryUnknown', fmt(unknown))}</>}
    </p>
  )
}

const DELTA_TONE = (it) => (it.deltaState !== 'ok' ? 'text-muted-foreground'
  : it.delta > 0 ? 'text-success' : it.delta < 0 ? 'text-warning' : 'text-muted-foreground')

function deltaText(it, t, lang) {
  if (it.deltaState === 'unknown') return t('pqp.rank.unknown')
  if (it.deltaState !== 'ok') return t('pqp.rank.noBase')
  const n = new Intl.NumberFormat(lang).format(Math.abs(it.delta))
  return it.delta > 0 ? `+${n}` : it.delta < 0 ? `−${n}` : n
}

/**
 * Takım sıralaması: puana göre sıra (bilinmeyen sonda, sırasız), 30 gün önceki puan + değişim, HNDL riski; süzgeç
 * "en çok iyileşen" / "hedefin altında". Tablo ≥ 760 px konteynerde, altında kart. Adlar kesilmez.
 */
export function TeamRanking({ data, t, lang, target, name, tableMinPx = 760, renderScore }) {
  const [ref, width] = useElementWidth()
  const [filter, setFilter] = useState('all')
  const rows = useMemo(() => (Array.isArray(data?.by_team) ? data.by_team : []), [data])
  const baseline = data?.team_baseline && typeof data.team_baseline === 'object' ? data.team_baseline : undefined
  const items = useMemo(() => rankTeams(rows, baseline, target), [rows, baseline, target])
  const shown = filterTeams(items, filter)
  const table = !width || width >= tableMinPx
  const fmt = (v) => (v == null ? '—' : new Intl.NumberFormat(lang).format(v))
  const baseNote = !baseline || baseline.status === 'unavailable' ? t('pqp.rank.baseUnknown')
    : baseline.status === 'none' ? t('pqp.rank.baseNone') : t('pqp.rank.baseDay', formatBaselineDay(baseline.day, lang) || '—')
  const hasHndl = rows.some((r) => Object.prototype.hasOwnProperty.call(r, 'hndl_at_risk'))
  return (
    <div ref={ref} data-slot="pqp-rank" data-layout={table ? 'table' : 'cards'} data-filter={filter}
      data-baseline={baseline?.status || 'unknown'} className="flex min-w-0 flex-col gap-3">
      <div className="flex min-w-0 flex-wrap items-center gap-2">
        <SegmentedControl value={filter} onChange={setFilter} ariaLabel={t('pqp.rank.filter')} className="max-w-full flex-wrap"
          options={TEAM_RANK_FILTERS.map((f) => ({ value: f, label: t(`pqp.rank.filter.${f}`) }))} />
      </div>
      <p data-slot="pqp-rank-base" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{baseNote}</p>
      {shown.length === 0 ? (
        <p data-slot="pqp-rank-empty" className="m-0 text-sm text-muted-foreground">
          {filter === 'improved' ? t('pqp.rank.emptyImproved') : filter === 'below' ? t('pqp.rank.emptyBelow') : t('pqp.teamsNone')}
        </p>
      ) : table ? (
        <Table className="table-fixed">
          <TableHeader>
            <TableRow>
              <TableHead className="w-[9%] whitespace-normal">{t('pqp.rank.colRank')}</TableHead>
              <TableHead className={cn(hasHndl ? 'w-[33%]' : 'w-[43%]', 'whitespace-normal')}>{t('pqp.colTeam')}</TableHead>
              <TableHead className="w-[16%] whitespace-normal text-right">{t('pqp.rank.colScore')}</TableHead>
              <TableHead className="w-[14%] whitespace-normal text-right">{t('pqp.rank.colAgo')}</TableHead>
              <TableHead className="w-[18%] whitespace-normal text-right">{t('pqp.rank.colDelta')}</TableHead>
              {hasHndl && <TableHead className="w-[10%] whitespace-normal text-right">{t('pqp.rank.colHndl')}</TableHead>}
            </TableRow>
          </TableHeader>
          <TableBody>
            {shown.map((it) => (
              <TableRow key={it.row.team_id ?? 'none'} data-slot="pqp-rank-row" data-team={it.row.team_id ?? ''}
                data-rank={it.rank ?? ''} data-delta={it.delta ?? ''} data-delta-state={it.deltaState} data-below={String(it.below)}>
                <TableCell className="tabular-nums font-medium">{it.rank ?? t('pqp.rank.noRank')}</TableCell>
                <TableCell className="whitespace-normal [overflow-wrap:anywhere]">
                  <span className="flex min-w-0 flex-wrap items-center gap-1.5">
                    <span className="min-w-0">{name(it.row)}</span>
                    {it.below === true && (
                      <Badge variant="outline" data-slot="pqp-rank-below" className={cn(BADGE, TONE.warning)}>{t('pqp.rank.belowBadge')}</Badge>
                    )}
                  </span>
                </TableCell>
                <TableCell className="text-right">{renderScore(it.row)}</TableCell>
                <TableCell className="text-right tabular-nums text-muted-foreground">
                  {it.deltaState === 'unknown' ? t('pqp.rank.unknown') : fmt(it.baseScore)}
                </TableCell>
                <TableCell data-slot="pqp-rank-delta" className={cn('text-right tabular-nums', DELTA_TONE(it))}>
                  {deltaText(it, t, lang)}
                </TableCell>
                {hasHndl && (
                  <TableCell className={cn('text-right tabular-nums', (it.hndl ?? 0) > 0 ? 'font-medium text-destructive' : 'text-muted-foreground')}>
                    {fmt(it.hndl)}
                  </TableCell>
                )}
              </TableRow>
            ))}
          </TableBody>
        </Table>
      ) : (
        <ul className="grid gap-2 @xl/pqp:grid-cols-2">
          {shown.map((it) => (
            <li key={it.row.team_id ?? 'none'} data-slot="pqp-rank-row" data-team={it.row.team_id ?? ''}
              data-rank={it.rank ?? ''} data-delta={it.delta ?? ''} data-delta-state={it.deltaState} data-below={String(it.below)}
              className="flex min-w-0 flex-col gap-2 rounded-lg border p-3">
              <div className="flex min-w-0 items-start gap-2">
                <span className="shrink-0 pt-0.5 text-sm font-medium tabular-nums">{it.rank != null ? `#${it.rank}` : t('pqp.rank.noRank')}</span>
                <span className="min-w-0 flex-1 text-sm font-medium [overflow-wrap:anywhere]">{name(it.row)}</span>
                {renderScore(it.row)}
              </div>
              <div className="flex min-w-0 flex-wrap items-center gap-x-3 gap-y-1 text-xs text-muted-foreground">
                <span>{t('pqp.rank.agoLabel', it.deltaState === 'unknown' ? t('pqp.rank.unknown') : fmt(it.baseScore))}</span>
                <span data-slot="pqp-rank-delta" className={DELTA_TONE(it)}>{t('pqp.rank.colDelta')}: {deltaText(it, t, lang)}</span>
                {hasHndl && <span className={(it.hndl ?? 0) > 0 ? 'text-destructive' : undefined}>{t('pqp.rank.colHndl')}: {fmt(it.hndl)}</span>}
                {it.below === true && (
                  <Badge variant="outline" data-slot="pqp-rank-below" className={cn(BADGE, TONE.warning)}>{t('pqp.rank.belowBadge')}</Badge>
                )}
              </div>
            </li>
          ))}
        </ul>
      )}
    </div>
  )
}

/** Eylem listesi sıra seçici (Seviye | Öncelik). */
export function ActionSortSwitch({ value, onChange, t }) {
  return (
    <div data-slot="pqp-actions-sort" className="flex min-w-0 flex-wrap items-center gap-2">
      <SegmentedControl value={value} onChange={onChange} ariaLabel={t('pqp.sort.label')} className="max-w-full flex-wrap"
        options={[{ value: 'level', label: t('pqp.sort.level') }, { value: 'priority', label: t('pqp.sort.priority') }]} />
      {value === 'priority' && (
        <span data-slot="pqp-actions-sort-note" className="min-w-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('pqp.sort.priorityNote')}</span>
      )}
    </div>
  )
}

