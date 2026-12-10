import { useCallback, useEffect, useRef, useState } from 'react'
import { ArrowRight, RefreshCw } from 'lucide-react'
import { api, formatDateSec } from '../../api/client'
import { useLanguage } from '../../i18n/index.jsx'
import { Button } from '@/components/shadcn/button'
import { Skeleton } from '@/components/shadcn/skeleton'
import { cn } from '@/lib/utils'
import {
  alarmTone, availabilityTone, impactView, msText, pctText, pointsText, responseTone, signedPct, windowParts,
} from './changeImpactModel.js'

/** Ton → metin rengi. Bilinmeyen ve aynı NÖTR (asla yeşil). */
const TONE_CLASS = {
  better: 'text-success',
  worse: 'text-warning',
  same: 'text-muted-foreground',
  unknown: 'text-muted-foreground',
}

/**
 * Değişiklik etkisi bölümü (R3 öneri 8, 2026-12-10) — değişiklik geçmişi panelinde UPDATE / RESTORE satırı açılınca bir
 * kez okunur (liste başına istek YOK). Önce / sonra eşit pencerede açılan alarm, erişilebilirlik ve ortalama yanıt; az
 * veri = "henüz erken"; okunamayan bölüm "okunamadı", asla 0 / yeşil.
 */
export default function ChangeImpact({ t, kind, monitorId, seq }) {
  const { lang } = useLanguage()
  const [state, setState] = useState({ kind: 'loading' })
  const seqRef = useRef(0)

  const load = useCallback(() => {
    const my = ++seqRef.current
    const ctl = new AbortController()
    setState({ kind: 'loading' })
    Promise.resolve().then(() => api.monitoring.getChangeImpact(kind, monitorId, seq, { signal: ctl.signal }))
      .then(res => { if (seqRef.current === my) setState(impactView(res)) })
      .catch(() => { if (seqRef.current === my) setState({ kind: 'failed' }) })
    return ctl
  }, [kind, monitorId, seq])

  useEffect(() => {
    const ctl = load()
    return () => { seqRef.current++; ctl.abort() }
  }, [load])

  return (
    <section data-slot="chg-impact" data-state={state.kind} className="@container flex min-w-0 flex-col gap-1.5">
      <h4 className="m-0 text-xs font-semibold text-muted-foreground">{t('chg.impact.title')}</h4>
      <ImpactBody t={t} lang={lang} state={state} onRetry={load} />
    </section>
  )
}

function ImpactBody({ t, lang, state, onRetry }) {
  if (state.kind === 'loading') {
    return (
      <div className="flex flex-col gap-2" aria-busy="true">
        <span className="sr-only" role="status">{t('modal.loading')}</span>
        <Skeleton className="h-4 w-2/3" /><Skeleton className="h-4 w-1/2" />
      </div>
    )
  }
  if (state.kind === 'failed') {
    return (
      <div className="flex min-w-0 flex-wrap items-center gap-2">
        <p className="m-0 text-xs text-muted-foreground">{t('chg.impact.failed')}</p>
        <Button type="button" variant="outline" size="sm" className="pointer-coarse:h-10" data-slot="chg-impact-retry" onClick={onRetry}>
          <RefreshCw aria-hidden="true" /> {t('chg.impact.retry')}
        </Button>
      </div>
    )
  }
  if (state.kind === 'old') return <p className="m-0 text-xs text-muted-foreground">{t('chg.impact.old')}</p>
  const d = state.data || {}
  if (state.kind === 'early') {
    return (
      <p data-slot="chg-impact-early" className="m-0 text-xs text-muted-foreground">
        {d.measurable_at
          ? t('chg.impact.earlyAt', formatDateSec(d.measurable_at), d.min_hours ?? 24)
          : t('chg.impact.early', d.min_hours ?? 24)}
      </p>
    )
  }
  if (state.kind === 'unsupported') {
    const why = d.reason === 'monitor_gone' ? 'chg.impact.gone' : 'chg.impact.unsupported'
    return <p data-slot="chg-impact-unsupported" className="m-0 text-xs text-muted-foreground">{t(why)}</p>
  }
  const wp = windowParts(d.window_hours)
  const av = d.availability
  const noRollup = av && av.unavailable === 'no_rollup'
  return (
    <div className="flex min-w-0 flex-col gap-2">
      {wp && (
        <p className="m-0 text-xs text-muted-foreground">
          {wp.unit === 'days' ? t('chg.impact.windowDays', wp.n) : t('chg.impact.windowHours', wp.n)}
        </p>
      )}
      <ul className="m-0 grid list-none grid-cols-1 gap-2 p-0 @xl:grid-cols-3">
        {d.alarms_hidden ? (
          <Tile t={t} slot="alarms" label={t('chg.impact.alarms')} body={t('chg.impact.alarmsHidden')} tone="unknown" />
        ) : (
          <Tile t={t} slot="alarms" label={t('chg.impact.alarms')}
            failed={d.alarms === null}
            before={d.alarms?.before} after={d.alarms?.after}
            delta={d.alarms ? signedPct(d.alarms.change_pct, lang) : null}
            tone={alarmTone(d.alarms)}
            note={d.alarms?.capped ? t('chg.impact.capped') : null} />
        )}
        {noRollup ? (
          <Tile t={t} slot="availability" label={t('chg.impact.availability')} body={t('chg.impact.noRollup')} tone="unknown" />
        ) : (
          <Tile t={t} slot="availability" label={t('chg.impact.availability')}
            failed={av === null}
            before={pctText(av?.before_pct, lang)} after={pctText(av?.after_pct, lang)}
            delta={pointsText(av?.delta_points, lang) && t('chg.impact.points', pointsText(av?.delta_points, lang))}
            tone={availabilityTone(av)}
            note={av?.maintenance_excluded ? t('chg.impact.maintExcluded') : null} />
        )}
        {noRollup ? null : (
          <Tile t={t} slot="response" label={t('chg.impact.response')}
            failed={d.response === null}
            before={msText(d.response?.before_ms, lang)} after={msText(d.response?.after_ms, lang)}
            delta={signedPct(d.response?.change_pct, lang)}
            tone={responseTone(d.response)} />
        )}
      </ul>
    </div>
  )
}

function Tile({ t, slot, label, before, after, delta, tone = 'unknown', failed = false, note = null, body = null }) {
  return (
    <li data-slot="chg-impact-tile" data-kind={slot} data-tone={failed ? 'unknown' : tone}
      className="flex min-w-0 flex-col gap-1 rounded-md border bg-card px-3 py-2">
      <span className="text-xs font-medium text-muted-foreground [overflow-wrap:anywhere]">{label}</span>
      {failed ? (
        <span className="text-xs text-muted-foreground">{t('chg.impact.partUnread')}</span>
      ) : body ? (
        <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{body}</span>
      ) : (
        <>
          <span className="flex min-w-0 flex-wrap items-center gap-1 text-sm tabular-nums">
            <span>{before ?? '—'}</span>
            <ArrowRight aria-label={t('chg.impact.to')} className="size-3.5 shrink-0 text-muted-foreground" />
            <span className="font-semibold">{after ?? '—'}</span>
          </span>
          {delta && (
            <span className={cn('inline-flex items-center gap-1 text-xs font-medium tabular-nums', TONE_CLASS[tone])}>
              {delta}
              <span className="sr-only">{t(`chg.impact.tone.${tone}`)}</span>
            </span>
          )}
          {note && <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{note}</span>}
        </>
      )}
    </li>
  )
}
