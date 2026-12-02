import { useCallback, useEffect, useRef, useState } from 'react'
import { HeartPulse } from 'lucide-react'
import { api, formatDateSec } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { Button } from '@/components/shadcn/button'
import { Skeleton } from '@/components/shadcn/skeleton'
import AlertBanner from '../ui/AlertBanner.jsx'
import { MonitorStatusBadge } from '../monitoring/MonitorCard.jsx'
import { durationText } from '../dbquery/dbqueryPageModel.js'
import { isGone, isOldServer, signalLabelKey } from './heartbeatModel.js'

/** HEARTBEAT_* alarm türü mü. */
export const isHeartbeatAlertType = (type) => typeof type === 'string' && type.startsWith('HEARTBEAT_')

const SECTION = 'mt-5 mb-2 text-xs font-bold tracking-wide text-muted-foreground uppercase'
/** Alarmın açılışından önce bakılan pay (ms) — alarmdan önceki son sinyaller de görünsün. */
const LEAD_MS = 24 * 3600 * 1000
const MAX_ROWS = 10

const utc19 = (d) => new Date(d).toISOString().slice(0, 19)
function parseUtc(iso) {
  if (!iso) return null
  const s = String(iso)
  const d = new Date(/[zZ]|[+-]\d\d:?\d\d$/.test(s) ? s : `${s}Z`)
  return Number.isNaN(d.getTime()) ? null : d
}

/** Sinyalin tonu: zamanında başarı iyi, geç başarı uyarı, başarısız / kaçırma / süre aşımı sorun, başlama nötr. */
function signalTone(ev) {
  if (ev?.signal === 'START') return 'unknown'
  if (ev?.signal === 'SUCCESS') return ev.late ? 'warn' : 'up'
  return 'down'
}

/**
 * Nabız alarmının ayrıntısında işin SON SİNYALLERİ (2026-11-26): açılıştan 24 saat önceden çözüme (açıksa şimdiye) kadar,
 * en yeni {@link MAX_ROWS}. `GET /monitoring/heartbeat/{id}/history?from&to&size`. HEARTBEAT dışı alarmda ya da izleme
 * kimliği yoksa (açma izni yok, izleme silinmiş) HİÇBİR ŞEY çizmez ve istek atmaz. Okunamadı → hata + tekrar dene
 * (asla "sinyal yok" denmez); izni olmayan (403) / eski sunucu → sessizce çizilmez.
 *
 * Test kancaları: `hbm-alert-events` (+ `data-state`), satır `hbm-alert-event` (+ `data-signal`).
 */
export default function HeartbeatAlertEvents({ alertType, monitorId, openedAt, resolvedAt }) {
  const t = useT()
  const applies = isHeartbeatAlertType(alertType) && monitorId != null
  const [st, setSt] = useState({ state: 'loading', items: [], error: null })
  const seq = useRef(0)

  const load = useCallback(async () => {
    const n = ++seq.current
    setSt({ state: 'loading', items: [], error: null })
    const opened = parseUtc(openedAt)
    const resolved = parseUtc(resolvedAt)
    const from = utc19((opened ? opened.getTime() : Date.now()) - LEAD_MS)
    const to = utc19(resolved ? resolved.getTime() + 60_000 : Date.now() + 60_000)
    try {
      const res = await api.monitoring.getHeartbeatHistory(monitorId, { from, to, page: 0, size: MAX_ROWS })
      if (n !== seq.current) return
      if (res?.success) {
        const items = Array.isArray(res.data?.items) ? res.data.items.slice(0, MAX_ROWS) : []
        setSt({ state: 'ok', items, error: null })
      } else if (isOldServer(res) || isGone(res) || Number(res?.status) === 403) {
        setSt({ state: 'hidden', items: [], error: null })
      } else {
        setSt({ state: 'error', items: [], error: res?.error || null })
      }
    } catch (e) {
      if (n === seq.current) setSt({ state: 'error', items: [], error: e?.message || null })
    }
  }, [monitorId, openedAt, resolvedAt])

  useEffect(() => { if (applies) load() }, [applies, load])

  if (!applies || st.state === 'hidden') return null
  return (
    <section data-slot="hbm-alert-events" data-state={st.state}>
      <h3 className={SECTION}><HeartPulse aria-hidden="true" className="mr-1 inline size-3.5 align-[-2px]" />{t('hbm.alertEvents.title')}</h3>
      {st.state === 'loading' && <Skeleton className="h-16 w-full" />}
      {st.state === 'error' && (
        <AlertBanner tone="danger" role="alert" title={t('hbm.alertEvents.loadFailed')} className="mb-0"
          actions={<Button type="button" size="sm" variant="secondary" className="pointer-coarse:h-10" onClick={load}>{t('hist.retry')}</Button>}>
          {st.error ? <span className="[overflow-wrap:anywhere]">{st.error}</span> : null}
        </AlertBanner>
      )}
      {st.state === 'ok' && (st.items.length === 0
        ? <p className="m-0 text-xs text-muted-foreground">{t('hbm.alertEvents.empty')}</p>
        : (
          <ul className="m-0 flex list-none flex-col gap-1.5 p-0">
            {st.items.map((ev, i) => (
              <li key={ev.id ?? `${ev.received_at}-${i}`} data-slot="hbm-alert-event" data-signal={ev.signal}
                className="flex min-w-0 flex-wrap items-center gap-x-3 gap-y-1 rounded-md border px-3 py-2 text-xs">
                <MonitorStatusBadge status={signalTone(ev)}>{t(signalLabelKey(ev.signal))}</MonitorStatusBadge>
                <span className="tabular-nums">{formatDateSec(ev.received_at || ev.expected_at)}</span>
                {ev.late && ev.signal === 'SUCCESS' && <span className="text-amber-700 dark:text-amber-400">{t('hbm.signalLate')}</span>}
                {ev.exit_code != null && ev.exit_code !== '' && <span className="text-muted-foreground">{t('hbm.exitCode', ev.exit_code)}</span>}
                {ev.duration_ms != null && Number.isFinite(Number(ev.duration_ms)) && (
                  <span className="text-muted-foreground tabular-nums">{durationText(Number(ev.duration_ms), t)}</span>
                )}
                {ev.message && <span className="min-w-0 basis-full text-muted-foreground [overflow-wrap:anywhere]">{ev.message}</span>}
              </li>
            ))}
          </ul>
        ))}
    </section>
  )
}
