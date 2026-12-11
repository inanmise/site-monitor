import { useCallback, useEffect, useRef, useState } from 'react'
import { Lightbulb, SearchCheck } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card } from '@/components/shadcn/card'
import { Skeleton } from '@/components/shadcn/skeleton'
import { cn } from '@/lib/utils'
import { api } from '../../../api/client'
import { useLanguage, useT } from '../../../i18n/index.jsx'
import AlertBanner from '../../ui/AlertBanner.jsx'
import { TONE_BADGE } from '../routineUi.jsx'
import { thrownResult } from '../routineModel.js'
import { isUnsupported, knownReasons, pctText } from './reportModel.js'

/**
 * GÖREV ETKİNLİĞİ (Paket D, 2026-12-11) — İstatistik görünümünün altında: son 90 günde hiç sorun bulmamış ya da çoğunlukla
 * atlanan görevler "gözden geçirin" önerisiyle, en çok sorun yakalayan görevler ayrı listede. Öneri bir uyarıdır, hiçbir
 * görevi kendisi değiştirmez. Okunamayan / eski sunucu "okunamadı" / "bu sürümde yok" der, asla "öneri yok" demez.
 */
export default function TaskEffectiveness({ teamId }) {
  const t = useT()
  const { lang } = useLanguage()
  const [state, setState] = useState('loading')
  const [data, setData] = useState(null)
  const seq = useRef(0)
  const ctl = useRef(null)

  const load = useCallback(async () => {
    const my = ++seq.current
    ctl.current?.abort()
    const ac = new AbortController()
    ctl.current = ac
    setState('loading')
    let res
    try { res = await api.oncallRoutines.taskEffectiveness(teamId, { signal: ac.signal }) } catch (e) { res = thrownResult(e) }
    if (my !== seq.current || ac.signal.aborted) return
    if (res?.success && res.data) { setData(res.data); setState('ok'); return }
    setState(isUnsupported(res) ? 'unsupported' : 'failed')
  }, [teamId])

  useEffect(() => {
    load()
    return () => { seq.current += 1; ctl.current?.abort() }
  }, [load])

  const rules = data?.rules || {}
  return (
    <Card className="flex flex-col gap-3 p-4" data-slot="or-eff" data-state={state}>
      <div className="flex items-start gap-3">
        <SearchCheck aria-hidden="true" className="mt-0.5 size-5 shrink-0 text-muted-foreground" />
        <div className="flex min-w-0 flex-col gap-1">
          <h3 className="font-semibold">{t('or.eff.title')}</h3>
          <p className="text-sm text-muted-foreground">{t('or.eff.desc', data?.days ?? 90)}</p>
        </div>
      </div>
      {state === 'loading' && <Skeleton className="h-24 w-full" />}
      {state === 'failed' && (
        <AlertBanner tone="danger" actions={<Button type="button" size="sm" variant="outline" onClick={load}
          className="pointer-coarse:h-10">{t('or.retry')}</Button>}>{t('or.eff.failed')}</AlertBanner>
      )}
      {state === 'unsupported' && <p className="text-sm text-muted-foreground">{t('or.rep.unsupported')}</p>}
      {state === 'ok' && data && (
        <div className="grid grid-cols-1 gap-4 @container lg:grid-cols-2">
          <section className="flex min-w-0 flex-col gap-2" data-slot="or-eff-review" aria-labelledby={`or-eff-review-${teamId}`}>
            <h4 id={`or-eff-review-${teamId}`} className="flex items-center gap-2 text-sm font-medium">
              <Lightbulb aria-hidden="true" className="size-4" />{t('or.eff.review')}
            </h4>
            {data.template_unreadable && <p className="text-xs text-muted-foreground">{t('or.eff.templateUnknown')}</p>}
            {Array.isArray(data.review) && data.review.length > 0 ? (
              <ul className="flex flex-col gap-2">
                {data.review.map((r) => (
                  <li key={r.task_id} data-slot="or-eff-review-item" data-task={r.task_id}
                    className="flex min-w-0 flex-col gap-1 rounded-md border p-2 text-sm">
                    <span className="font-medium [overflow-wrap:anywhere]">{r.title || t('or.eff.untitled')}</span>
                    {r.section_title && <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{r.section_title}</span>}
                    <div className="flex flex-wrap gap-1">
                      {knownReasons(r.reasons).map((code) => (
                        <Badge key={code} variant="outline" data-reason={code}
                          className={cn('h-auto rounded-md whitespace-normal', TONE_BADGE.warning)}>
                          {t(`or.eff.reason.${code}`)}
                        </Badge>
                      ))}
                    </div>
                    <span className="text-xs text-muted-foreground">
                      {t('or.eff.counts', r.occurrences, r.done, r.skipped, r.problems)}
                      {typeof r.skip_pct === 'number' ? ` · ${t('or.eff.skipPct', pctText(r.skip_pct, lang))}` : ''}
                    </span>
                  </li>
                ))}
              </ul>
            ) : (
              <p className="text-sm text-muted-foreground" data-slot="or-eff-review-none">
                {data.tasks_seen > 0 ? t('or.eff.reviewNone') : t('or.eff.noData')}
              </p>
            )}
            <p className="text-xs text-muted-foreground">
              {t('or.eff.rules', rules.no_problem_min_occurrences ?? 20, rules.mostly_skipped_pct ?? 80,
                rules.mostly_skipped_min_occurrences ?? 5)}
            </p>
          </section>
          <section className="flex min-w-0 flex-col gap-2" data-slot="or-eff-catchers" aria-labelledby={`or-eff-catch-${teamId}`}>
            <h4 id={`or-eff-catch-${teamId}`} className="text-sm font-medium">{t('or.eff.catchers')}</h4>
            {Array.isArray(data.top_catchers) && data.top_catchers.length > 0 ? (
              <ol className="flex flex-col gap-2">
                {data.top_catchers.map((r) => (
                  <li key={r.task_id} data-slot="or-eff-catcher" className="flex min-w-0 items-start justify-between gap-3 rounded-md border p-2 text-sm">
                    <span className="min-w-0 [overflow-wrap:anywhere]">
                      {r.title || t('or.eff.untitled')}
                      {r.in_template === false && <span className="ms-1 text-xs text-muted-foreground">({t('or.eff.removed')})</span>}
                    </span>
                    <span className="shrink-0 tabular-nums">{t('or.eff.problems', r.problems)}</span>
                  </li>
                ))}
              </ol>
            ) : (
              <p className="text-sm text-muted-foreground">{t('or.eff.catchersNone')}</p>
            )}
          </section>
        </div>
      )}
    </Card>
  )
}
