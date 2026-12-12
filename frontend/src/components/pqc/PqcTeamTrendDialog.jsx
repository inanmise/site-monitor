import { useEffect, useMemo, useRef, useState } from 'react'
import { TrendingUp } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import { Skeleton } from '@/components/shadcn/skeleton'
import {
  CartesianGrid, ChartContainer, ChartTooltip, ChartTooltipContent, Line, LineChart, ReferenceLine, XAxis, YAxis,
} from '@/components/shadcn/chart'
import { num } from './pqcPageModel.js'
import { scorePoints } from './pqcPlanModel.js'

const RANGES = [30, 90, 365]

function fmtDay(day, lang) {
  if (!day) return '—'
  const [y, m, d] = String(day).split('-').map(Number)
  if (!y || !m || !d) return '—'
  return new Date(Date.UTC(y, m - 1, d)).toLocaleDateString(lang === 'en' ? 'en-GB' : 'tr-TR',
    { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' })
}

/**
 * Takım hazırlık puanı eğilimi (2026-12-12, kuantum geçişi paket F2): `GET /api/pqc/series?team=<id|none>` günlük
 * puanı (`pqc_daily`) ve kurumun hedef çizgisi (`site.monitor.pqc.team-target`, hedef tarih kural günü). Puansız gün
 * boşluk olur (asla 0); iki noktadan az veri "toplanıyor" der. Görünmeyen takım 403 → yetki yok; eski pod 404 / 405.
 *
 * <p>Test kancaları: `pqp-team-trend` (+ `data-state`), `pqp-team-trend-summary`, `pqp-team-trend-target`.
 */
export default function PqcTeamTrendDialog({ team, scope, target, lang, onClose }) {
  const t = useT()
  const [days, setDays] = useState(90)
  const [state, setState] = useState('loading')   // loading | ok | failed | unsupported | forbidden
  const [series, setSeries] = useState(null)
  const seq = useRef(0)
  const key = team?.team_id == null ? 'none' : String(team.team_id)

  useEffect(() => {
    const my = ++seq.current
    const ctl = new AbortController()
    setState('loading')
    setSeries(null)
    api.pqc.series({ scope, days, team: key }, { signal: ctl.signal }).then((res) => {
      if (my !== seq.current) return
      // eski pod `team` parametresini yok sayar → yanıtta `team` alanı yok: takım serisi DEĞİL, gösterilmez
      if (res?.success && res.data && Array.isArray(res.data.points)) {
        if (res.data.team == null) { setState('unsupported'); return }
        setSeries(res.data); setState('ok'); return
      }
      const status = Number(res?.errorInfo?.status ?? res?.status)
      setState(status === 403 ? 'forbidden' : status === 404 || status === 405 ? 'unsupported' : 'failed')
    }).catch(() => { if (my === seq.current && !ctl.signal.aborted) setState('failed') })
    return () => ctl.abort()
  }, [scope, days, key])

  const points = useMemo(() => scorePoints(series), [series])
  const tgt = num(series?.team_target) ?? target
  const known = points.filter((p) => p.score != null)
  const last = known[known.length - 1]
  const name = team?.team_id == null ? t('pqp.teamNone') : (team?.team_name || t('pqp.teamUnnamed'))
  const config = useMemo(() => ({ score: { label: t('pqp.score.label'), color: 'var(--primary)' } }), [t])

  return (
    <ModalShell open onClose={onClose} size="lg" scrollBody icon={TrendingUp}
      title={<span className="min-w-0 [overflow-wrap:anywhere]">{t('pqp.score.trendTitle', name)}</span>}>
      <div data-slot="pqp-team-trend" data-state={state} className="flex min-w-0 flex-col gap-3">
        <p data-slot="pqp-team-trend-target" className="m-0 text-sm [overflow-wrap:anywhere]">
          {t('pqp.score.targetLine', tgt, fmtDay(series?.team_target_date || '2027-03-15', lang))}
        </p>
        <SegmentedControl value={String(days)} onChange={(v) => setDays(Number(v))} ariaLabel={t('pqp.trendRange')}
          className="max-w-full flex-wrap" options={RANGES.map((d) => ({ value: String(d), label: t('pqp.trendDays', d) }))} />
        {state === 'loading' ? <Skeleton className="h-48 w-full" /> : state === 'unsupported' ? (
          <p className="m-0 text-sm text-muted-foreground">{t('pqp.score.trendUnsupported')}</p>
        ) : state === 'forbidden' ? (
          <p className="m-0 text-sm text-muted-foreground">{t('pqp.score.trendForbidden')}</p>
        ) : state === 'failed' ? (
          <p role="alert" className="m-0 text-sm text-destructive">{t('pqp.trendFailed')}</p>
        ) : known.length < 2 ? (
          <p data-slot="pqp-team-trend-collecting" className="m-0 text-sm text-muted-foreground">
            {series?.collecting_since ? t('pqp.trendCollecting', series.collecting_since) : t('pqp.trendCollectingSoon')}
          </p>
        ) : (
          <>
            <p data-slot="pqp-team-trend-summary" className="m-0 text-sm [overflow-wrap:anywhere]">
              {t('pqp.score.trendLast', last.score, fmtDay(last.day, lang))}
            </p>
            <div aria-hidden="true" className="min-w-0">
              <ChartContainer config={config} className="aspect-auto h-52 w-full">
                <LineChart data={points} margin={{ top: 8, right: 12, bottom: 0, left: -8 }}>
                  <CartesianGrid vertical={false} strokeDasharray="3 3" />
                  <XAxis dataKey="day" tickLine={false} axisLine={false} interval="preserveStartEnd" minTickGap={24} fontSize={11}
                    tickFormatter={(d) => String(d).slice(5)} />
                  <YAxis domain={[0, 100]} allowDecimals={false} tickLine={false} axisLine={false} width={36} fontSize={11} />
                  <ChartTooltip cursor={false} content={<ChartTooltipContent labelKey="day" />} />
                  <ReferenceLine y={tgt} stroke="var(--warning)" strokeDasharray="6 4" ifOverflow="extendDomain" />
                  <Line dataKey="score" type="monotone" stroke="var(--color-score)" strokeWidth={2} dot={false}
                    connectNulls={false} isAnimationActive={false} />
                </LineChart>
              </ChartContainer>
            </div>
            <p className="sr-only">{t('pqp.score.trendSr', known[0].day, last.day, known[0].score, last.score, tgt)}</p>
          </>
        )}
      </div>
    </ModalShell>
  )
}
