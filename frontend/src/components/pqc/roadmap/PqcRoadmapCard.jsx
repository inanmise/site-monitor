import { memo } from 'react'
import { ExternalLink, Milestone } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/shadcn/card'
import { cn } from '@/lib/utils'
import { roadmapRows, milestoneTone } from './pqcRoadmapModel.js'
import { fmtDay, fmtNum, fmtYear } from './roadmapFormat.js'

const DOT = {
  danger: 'bg-destructive',
  warning: 'bg-warning',
  partial: 'bg-muted-foreground',
  clear: 'bg-success',
  unknown: 'bg-muted-foreground/50',
}

/** Satırın sayı cümlesi: bilinmeyen "—" (asla 0); ömür taşları "yenilemede sığmayacak" der. */
function countText(r, lang, t) {
  if (r.count == null) return t('pqp.road.countUnknown')
  if (r.lifetime) return r.count === 0 ? t('pqp.road.countLifetimeNone') : t('pqp.road.countLifetime', fmtNum(r.count, lang))
  return r.count === 0 ? t('pqp.road.countNone') : t('pqp.road.count', fmtNum(r.count, lang))
}

function whenText(r, lang, t) {
  if (r.inForce) return t('pqp.road.inForce')
  if (r.daysLeft == null) return ''
  return t('pqp.road.daysLeft', fmtNum(r.daysLeft, lang))
}

/**
 * Kuantum geçişi yol haritası (paket K-D madde 1): kilometre taşları + her birinin görüntüleyenin envanterindeki etkisi.
 * Tarihler ve kaynaklar sunucudaki TEK tablodan (PqcTimeline) gelir; sayılar genel bakışla aynı satırlardan sayılır.
 */
function PqcRoadmapCard({ data, lang, t }) {
  const rows = roadmapRows(data?.timeline)
  if (!rows || rows.length === 0) return null
  return (
    <Card data-slot="pqp-roadmap" className="min-w-0">
      <CardHeader>
        <CardTitle className="flex items-center gap-2 text-base">
          <Milestone className="size-4" aria-hidden="true" />{t('pqp.road.title')}
        </CardTitle>
        <CardDescription className="[overflow-wrap:anywhere]">{t('pqp.road.desc')}</CardDescription>
      </CardHeader>
      <CardContent>
        <ol className="flex flex-col gap-2">
          {rows.map((r) => {
            const tone = milestoneTone(r)
            const when = whenText(r, lang, t)
            return (
              <li key={r.key} data-slot="pqp-road-item" data-key={r.key} data-tone={tone} data-in-force={r.inForce ? 'true' : 'false'}
                className="flex min-w-0 gap-3 rounded-lg border p-3">
                <span aria-hidden="true" className={cn('mt-1.5 size-2.5 shrink-0 rounded-full', DOT[tone])} />
                <div className="flex min-w-0 flex-1 flex-col gap-1">
                  <div className="flex min-w-0 flex-wrap items-baseline gap-x-3 gap-y-1">
                    <span data-slot="pqp-road-date" className="font-medium tabular-nums">
                      {r.yearEnd ? t('pqp.road.yearEnd', fmtYear(r.date)) : fmtDay(r.date, lang)}
                    </span>
                    {when && (
                      <Badge variant={r.inForce ? 'secondary' : 'outline'} data-slot="pqp-road-when"
                        className="h-auto rounded-md font-normal whitespace-normal">
                        {when}
                      </Badge>
                    )}
                  </div>
                  <span data-slot="pqp-road-name" className="font-medium [overflow-wrap:anywhere]">{t(`pqp.road.m.${r.key}.title`)}</span>
                  <span className="text-sm text-muted-foreground [overflow-wrap:anywhere]">{t(`pqp.road.m.${r.key}.desc`)}</span>
                  <span data-slot="pqp-road-count" data-known={r.count == null ? 'false' : 'true'}
                    className={cn('text-sm [overflow-wrap:anywhere]', r.count == null && 'text-muted-foreground')}>
                    {countText(r, lang, t)}
                    {r.unknown != null && r.unknown > 0 && (
                      <span data-slot="pqp-road-unknown" className="text-muted-foreground"> · {t('pqp.road.unknown', fmtNum(r.unknown, lang))}</span>
                    )}
                    {r.accepted != null && r.accepted > 0 && (
                      <span data-slot="pqp-road-accepted" className="text-muted-foreground"> · {t('pqp.road.accepted', fmtNum(r.accepted, lang))}</span>
                    )}
                  </span>
                  {r.sourceUrl && (
                    <a href={r.sourceUrl} target="_blank" rel="noopener noreferrer" data-slot="pqp-road-source"
                      aria-label={t('pqp.road.sourceFor', t(`pqp.road.m.${r.key}.title`))}
                      className="inline-flex min-h-8 w-fit items-center gap-1 text-xs text-primary underline-offset-4 hover:underline pointer-coarse:min-h-10">
                      <ExternalLink className="size-3" aria-hidden="true" />{t('pqp.road.source')}
                    </a>
                  )}
                </div>
              </li>
            )
          })}
        </ol>
        <p data-slot="pqp-road-note" className="mt-3 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('pqp.road.note')}</p>
      </CardContent>
    </Card>
  )
}

export default memo(PqcRoadmapCard)
