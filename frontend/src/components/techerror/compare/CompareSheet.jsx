import { memo, useMemo } from 'react'
import { ArrowDown, ArrowUp, Minus } from 'lucide-react'
import { useT } from '../../../i18n/index.jsx'
import { Sheet, SheetContent, SheetDescription, SheetHeader, SheetTitle } from '@/components/shadcn/sheet'
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { Badge } from '@/components/shadcn/badge'
import { useElementWidth } from '../../../hooks/useElementWidth.js'
import { formatValue } from '../techErrorModel.js'
import { cn } from '@/lib/utils'
import { BADGE_WRAP } from '../../ui/badgeWrap.js'
import { COMPARE_TABLE_MIN_PX, buildCompareRows, previousState } from './compareModel.js'

const TONE_TEXT = {
  better: 'text-success',
  worse: 'text-destructive',
  neutral: 'text-muted-foreground',
}

/**
 * "Geçen ay | Bu ay" yan yana tablo (2026-12-25, B paketi; tembel parça). Gösterge bölümleri gruplar; her satırda geçen ayın
 * ve bu ayın değeri, fark ve tonu. Önceki rapor yoksa açık bir boş durum — hiçbir zaman "0". Kap ≥ 640 px tablo, altında kart.
 */
function CompareSheet({ open, onClose, template, data, values, resolve, uiLang, period, prevPeriod, returnFocusRef }) {
  const t = useT()
  const [bodyRef, width] = useElementWidth()
  const state = previousState(data)
  const model = useMemo(() => (state === 'ok'
    ? buildCompareRows(template, values, data.previous, uiLang, resolve)
    : null), [state, template, values, data, uiLang, resolve])
  const yesNo = (b) => (b ? t('te.yes') : t('te.no'))
  const asTable = width === 0 || width >= COMPARE_TABLE_MIN_PX
  const prevLabel = prevPeriod || t('te.prev.lastMonth')
  const curLabel = period || t('te.prev.thisMonth')

  const valueText = (row, side) => {
    const exempt = side === 'prev' ? row.prevExempt : row.curExempt
    if (exempt) return t('te.cmp.exempt')
    const v = side === 'prev' ? row.prev : row.cur
    if (v == null) return t('te.cmp.empty')
    return formatValue({ type: row.type }, v, uiLang, yesNo, side === 'prev' ? row.prevUnit : row.curUnit)
  }
  const diffNode = (row) => {
    if (row.type === 'yesno') {
      return row.changed
        ? <span className="text-foreground" data-slot="te-compare-diff">{t('te.cmp.changed')}</span>
        : <span className="text-muted-foreground" data-slot="te-compare-diff">—</span>
    }
    if (!row.delta) return <span className="text-muted-foreground" data-slot="te-compare-diff">—</span>
    const Icon = row.delta.dir === 'up' ? ArrowUp : row.delta.dir === 'down' ? ArrowDown : Minus
    return (
      <span className={cn('inline-flex items-center gap-1 [overflow-wrap:anywhere]', TONE_TEXT[row.tone])} data-slot="te-compare-diff">
        <Icon aria-hidden="true" className="size-3.5 shrink-0" />
        <span>{row.delta.text}</span>
        {row.tone !== 'neutral' && <span className="sr-only">{t(row.tone === 'better' ? 'te.cmp.toneBetter' : 'te.cmp.toneWorse')}</span>}
      </span>
    )
  }
  const labelNode = (row) => (
    <span className="flex flex-wrap items-center gap-1.5">
      <span className="min-w-0 [overflow-wrap:anywhere]">{row.label}</span>
      {row.computed && <Badge variant="outline" className={cn(BADGE_WRAP, 'text-xs font-normal')}>{t('te.cmp.computed')}</Badge>}
    </span>
  )

  return (
    <Sheet open={open} onOpenChange={(o) => { if (!o) onClose() }}>
      <SheetContent side="right" className="w-full gap-0 sm:max-w-3xl" data-slot="te-compare"
        onCloseAutoFocus={(e) => { if (returnFocusRef?.current) { e.preventDefault(); returnFocusRef.current.focus() } }}>
        <SheetHeader className="border-b pe-12">
          <SheetTitle>{t('te.cmp.title')}</SheetTitle>
          <SheetDescription>{t('te.cmp.desc', prevLabel, curLabel)}</SheetDescription>
        </SheetHeader>
        <div ref={bodyRef} className="flex min-h-0 flex-1 flex-col gap-5 overflow-y-auto p-4" data-slot="te-compare-body"
          data-layout={asTable ? 'table' : 'cards'}>
          {state === 'none' && (
            <p className="m-0 rounded-lg border border-dashed p-4 text-sm text-muted-foreground" data-slot="te-compare-empty">
              {t('te.cmp.noPrevious')}
            </p>
          )}
          {state === 'unknown' && (
            <p className="m-0 rounded-lg border border-dashed p-4 text-sm text-muted-foreground" data-slot="te-compare-unknown">
              {t('te.cmp.unknownPrevious')}
            </p>
          )}
          {model && model.groups.length === 0 && (
            <p className="m-0 rounded-lg border border-dashed p-4 text-sm text-muted-foreground" data-slot="te-compare-nofields">
              {t('te.cmp.noFields')}
            </p>
          )}
          {model && model.groups.length > 0 && (
            <>
              <p className="m-0 text-sm text-muted-foreground" data-slot="te-compare-summary">
                {t('te.cmp.summary', model.counts.rows, model.counts.changed, model.counts.better, model.counts.worse)}
              </p>
              {model.counts.missingPrev > 0 && (
                <p className="m-0 text-xs text-muted-foreground" data-slot="te-compare-missing">
                  {t('te.cmp.missingPrev', model.counts.missingPrev)}
                </p>
              )}
              <p className="m-0 text-xs text-muted-foreground" data-slot="te-compare-legend">{t('te.cmp.legend')}</p>
              {model.groups.map((g) => (
                <section key={g.id} className="flex flex-col gap-2" data-slot="te-compare-group" data-section={g.id}
                  aria-labelledby={`te-cmp-g-${g.id}`}>
                  <h3 id={`te-cmp-g-${g.id}`} className="m-0 text-sm font-semibold [overflow-wrap:anywhere]">
                    {g.title || t('te.cmp.untitledGroup')}
                  </h3>
                  {asTable ? (
                    <Table className="table-fixed">
                      <TableHeader>
                        <TableRow>
                          <TableHead className="w-[40%] whitespace-normal">{t('te.cmp.colField')}</TableHead>
                          <TableHead className="w-[20%] whitespace-normal">{prevLabel}</TableHead>
                          <TableHead className="w-[20%] whitespace-normal">{curLabel}</TableHead>
                          <TableHead className="w-[20%] whitespace-normal">{t('te.cmp.colDiff')}</TableHead>
                        </TableRow>
                      </TableHeader>
                      <TableBody>
                        {g.rows.map((row) => (
                          <TableRow key={row.id} data-slot="te-compare-row" data-field={row.id} data-tone={row.tone}>
                            <TableCell className="whitespace-normal align-top">{labelNode(row)}</TableCell>
                            <TableCell className="whitespace-normal align-top tabular-nums [overflow-wrap:anywhere]" data-slot="te-compare-prev">
                              {valueText(row, 'prev')}
                            </TableCell>
                            <TableCell className="whitespace-normal align-top font-medium tabular-nums [overflow-wrap:anywhere]" data-slot="te-compare-cur">
                              {valueText(row, 'cur')}
                            </TableCell>
                            <TableCell className="whitespace-normal align-top tabular-nums">{diffNode(row)}</TableCell>
                          </TableRow>
                        ))}
                      </TableBody>
                    </Table>
                  ) : (
                    <ul className="m-0 flex list-none flex-col gap-2 p-0">
                      {g.rows.map((row) => (
                        <li key={row.id} className="flex flex-col gap-2 rounded-lg border p-3" data-slot="te-compare-row"
                          data-field={row.id} data-tone={row.tone}>
                          <div className="text-sm font-medium">{labelNode(row)}</div>
                          <dl className="m-0 grid grid-cols-2 gap-x-3 gap-y-1 text-sm">
                            <dt className="text-muted-foreground">{prevLabel}</dt>
                            <dd className="m-0 tabular-nums [overflow-wrap:anywhere]" data-slot="te-compare-prev">{valueText(row, 'prev')}</dd>
                            <dt className="text-muted-foreground">{curLabel}</dt>
                            <dd className="m-0 font-medium tabular-nums [overflow-wrap:anywhere]" data-slot="te-compare-cur">{valueText(row, 'cur')}</dd>
                            <dt className="text-muted-foreground">{t('te.cmp.colDiff')}</dt>
                            <dd className="m-0 tabular-nums">{diffNode(row)}</dd>
                          </dl>
                        </li>
                      ))}
                    </ul>
                  )}
                </section>
              ))}
            </>
          )}
        </div>
      </SheetContent>
    </Sheet>
  )
}

export default memo(CompareSheet)
