import { useCallback, useEffect, useRef, useState } from 'react'
import { RefreshCw } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { usePagination } from '../../hooks/usePagination.js'
import AlertBanner from '../ui/AlertBanner.jsx'
import PaginationBar from '../ui/PaginationBar.jsx'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import StatusBlock from '../ui/StatusBlock.jsx'
import { LoadingBlock } from '../ui/Progress.jsx'
import { MonitorStatusBadge } from '../monitoring/MonitorCard.jsx'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'
import { durationText, istanbulTime } from '../dbquery/dbqueryPageModel.js'
import { isGone, isOldServer, outcomeLabelKey, outcomeTone } from './heartbeatModel.js'

const RANGES = [1, 7, 30]
/** Şeritte çizilen en yeni yuva sayısı (30 günlük saatlik iş = 720 yuva; şerit okunur kalsın). */
const STRIP_MAX = 96
const CELL = {
  up: 'bg-success/80 dark:bg-success/70',
  warn: 'bg-amber-500/80',
  down: 'bg-destructive/80 dark:bg-destructive/70',
  unknown: 'bg-muted-foreground/25',
}

/**
 * "Zaman çizelgesi" sekmesi (Nabız İzleme, 2026-11-26): her BEKLENEN an ve sonucu — zamanında / geç / kaçırıldı /
 * başarısız / sürüyor / bekleniyor. `GET /monitoring/heartbeat/{id}/timeline?days=1|7|30`.
 *
 * <p>Üstte en yeni {@link STRIP_MAX} yuvanın renk şeridi (eskiden yeniye), altında yuvalar listesi (en yeni önce, sayfalı).
 * Sunucu çok uzun aralığı kısarsa `truncated` → not. Okunamadı → hata + tekrar dene (asla "kayıt yok" denmez); eski sunucu
 * (405 / 404 NOT_FOUND) "bu sürümde yok"; kodsuz 404 izleme silinmiş. Geç yanıt sıra numarasıyla düşer.
 *
 * Test kancaları: `hbm-timeline` (+ `data-state`), şerit `hbm-tl-strip` / `hbm-tl-cell` (+ `data-outcome`), satır
 * `hbm-tl-row` (+ `data-outcome`), not `hbm-tl-truncated`.
 */
export default function HeartbeatTimeline({ monitorId, reloadSignal = 0 }) {
  const t = useT()
  const [days, setDays] = useState(7)
  // `days`: verinin ait olduğu aralık — aralık değişince eski aralığın satırları yeni seçimin altında gösterilmez (yenile tutar)
  const [st, setSt] = useState({ state: 'loading', data: null, error: null, days: null })
  const seq = useRef(0)

  const load = useCallback(async () => {
    if (monitorId == null) return
    const n = ++seq.current
    setSt((cur) => (cur.days === days ? { ...cur, state: 'loading', error: null } : { state: 'loading', data: null, error: null, days: null }))
    try {
      const res = await api.monitoring.getHeartbeatTimeline(monitorId, days)
      if (n !== seq.current) return
      if (res?.success) setSt({ state: 'ok', data: res.data || {}, error: null, days })
      else if (isOldServer(res)) setSt({ state: 'unsupported', data: null, error: null, days: null })
      else if (isGone(res)) setSt({ state: 'gone', data: null, error: null, days: null })
      else setSt({ state: 'error', data: null, error: res?.error || null, days: null })
    } catch (e) {
      if (n === seq.current) setSt({ state: 'error', data: null, error: e?.message || null, days: null })
    }
  }, [monitorId, days])

  useEffect(() => { load() }, [load, reloadSignal])

  const items = Array.isArray(st.data?.items) ? st.data.items : []
  const newestFirst = [...items].reverse()
  const pager = usePagination(newestFirst, { listKey: 'hbm-timeline', preset: 'panel', resetDeps: [monitorId, days] })
  const strip = items.slice(-STRIP_MAX)

  return (
    <div data-slot="hbm-timeline" data-state={st.state} className="flex min-w-0 flex-col gap-3">
      <div className="flex min-w-0 flex-wrap items-center justify-between gap-2">
        <SegmentedControl value={days} onChange={setDays} ariaLabel={t('hbm.tl.range')}
          options={RANGES.map((d) => ({ value: d, label: t(d === 1 ? 'hbm.tl.day1' : 'hbm.tl.days', d) }))} />
        <Button type="button" size="sm" variant="ghost" className="pointer-coarse:h-10" onClick={load}
          disabled={st.state === 'loading'} aria-label={t('hbm.tl.refresh')}>
          <RefreshCw aria-hidden="true" className={st.state === 'loading' ? 'animate-spin' : undefined} />{t('hbm.tl.refresh')}
        </Button>
      </div>

      {st.state === 'loading' && !st.data && <LoadingBlock label={t('modal.loading')} />}
      {st.state === 'unsupported' && <StatusBlock tone="neutral" title={t('hbm.notInVersion')} />}
      {st.state === 'gone' && <StatusBlock tone="neutral" title={t('hbm.gone')} />}
      {st.state === 'error' && (
        <AlertBanner tone="danger" role="alert" title={t('hbm.tl.loadFailed')}
          actions={<Button type="button" size="sm" variant="secondary" className="pointer-coarse:h-10" onClick={load}>{t('hist.retry')}</Button>}>
          {st.error ? <span className="[overflow-wrap:anywhere]">{st.error}</span> : null}
        </AlertBanner>
      )}

      {st.data && st.state !== 'error' && (
        items.length === 0 ? (
          <StatusBlock tone="neutral" title={t('hbm.tl.empty')} description={t('hbm.tl.emptyHint')} />
        ) : (
          <>
            {st.data.truncated && (
              <p data-slot="hbm-tl-truncated" className="m-0 text-xs text-muted-foreground">{t('hbm.tl.truncated')}</p>
            )}
            <div data-slot="hbm-tl-strip" aria-hidden="true" className="flex h-4 min-w-0 gap-[2px]">
              {strip.map((it, i) => (
                <span key={`${it.expected_at}-${i}`} data-slot="hbm-tl-cell" data-outcome={it.outcome}
                  title={`${istanbulTime(it.expected_at) || ''} — ${t(outcomeLabelKey(it.outcome))}`}
                  className={cn('h-full min-w-[3px] flex-1 rounded-[2px]', CELL[outcomeTone(it.outcome)])} />
              ))}
            </div>
            <ul className="m-0 flex list-none flex-col gap-1.5 p-0">
              {pager.pageItems.map((it, i) => <TimelineRow key={`${it.expected_at}-${i}`} item={it} />)}
            </ul>
            <PaginationBar {...pager} />
          </>
        )
      )}
    </div>
  )
}

function TimelineRow({ item: it }) {
  const t = useT()
  const tone = outcomeTone(it.outcome)
  const expected = istanbulTime(it.expected_at) || '—'
  const deadline = istanbulTime(it.deadline_at)
  const signal = istanbulTime(it.signal_at, { seconds: true })
  return (
    <li data-slot="hbm-tl-row" data-outcome={it.outcome}
      className="flex min-w-0 flex-wrap items-center gap-x-3 gap-y-1 rounded-md border px-3 py-2 text-xs">
      <MonitorStatusBadge status={tone}>{t(outcomeLabelKey(it.outcome))}</MonitorStatusBadge>
      <span className="min-w-0 tabular-nums [overflow-wrap:anywhere]">
        <span className="font-semibold text-foreground">{t('hbm.tl.expected', expected)}</span>
        {deadline && <span className="text-muted-foreground"> · {t('hbm.tl.deadline', deadline)}</span>}
      </span>
      {signal && <span className="min-w-0 text-muted-foreground tabular-nums [overflow-wrap:anywhere]">{t('hbm.tl.signalAt', signal)}</span>}
      {Number.isFinite(Number(it.duration_ms)) && it.duration_ms != null && (
        <span className="text-muted-foreground tabular-nums">{t('hbm.tl.duration', durationText(Number(it.duration_ms), t))}</span>
      )}
      {it.run_id && <span className="min-w-0 font-mono text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.tl.runId', it.run_id)}</span>}
    </li>
  )
}
