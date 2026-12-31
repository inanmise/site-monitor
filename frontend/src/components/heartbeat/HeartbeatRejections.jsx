import { useCallback, useEffect, useRef, useState } from 'react'
import { RefreshCw, ShieldAlert, ShieldCheck } from 'lucide-react'
import { api, formatDateSec } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { relativeTime } from '../admin/audit/auditFormat.js'
import AlertBanner from '../ui/AlertBanner.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Skeleton } from '@/components/shadcn/skeleton'
import { isGone, isOldServer, rejectionFixKey, rejectionReasonKey, signalLabelKey } from './heartbeatModel.js'

const H = 'm-0 text-sm font-semibold'

/**
 * Bağlantı sekmesinin "Son reddedilen istekler" kartı (H1 A3, 2026-12-25) — "iş sinyal gönderiyor ama izleme görmüyor"
 * sorusunun cevabı: bu izlemenin kimliğine gelip reddedilen en yeni istekler (anahtar yok / yanlış / adreste, kaynak
 * izinli değil, izleme sınırı). Her satır gerekçeyi DİLDE + ne yapılmalı + zaman + sinyal; IP / tarayıcı yalnız görebilene
 * (genel yönetici + AUDIT — sunucu maskeler, satır `identity_masked`).
 *
 * <p>Okuma: bileşen açılınca bir kez (+ "Yenile"); AbortController + sıra numarası — geç gelen yanıt, izleme değişince ya da
 * bileşen kapanınca uygulanmaz. Okunamayan liste ASLA "ret yok" demez; eski pod (404 NOT_FOUND / 405) "bu sürümde yok" der.
 *
 * Test kancaları: `hbm-conn-rejections` (+ `data-state` loading | ok | failed | unsupported | gone), `hbm-rej-row`
 * (+ `data-reason`), `hbm-rej-empty`, `hbm-rej-retry`, `hbm-rej-refresh`, `hbm-rej-masked`.
 */
export default function HeartbeatRejections({ monitorId }) {
  const t = useT()
  const [state, setState] = useState({ phase: 'loading', items: [], keep: 20, masked: false })
  const seqRef = useRef(0)
  const ctrlRef = useRef(null)

  const load = useCallback(async () => {
    if (monitorId == null) return
    const seq = ++seqRef.current
    ctrlRef.current?.abort()
    const ctrl = new AbortController()
    ctrlRef.current = ctrl
    setState((s) => ({ ...s, phase: 'loading' }))
    let res
    try {
      res = await api.monitoring.getHeartbeatRejections(monitorId, { signal: ctrl.signal })
    } catch {
      res = null
    }
    if (seq !== seqRef.current || ctrl.signal.aborted) return
    if (res?.success && res.data && Array.isArray(res.data.items)) {
      const keep = Number(res.data.keep)
      setState({
        phase: 'ok',
        items: res.data.items.filter((r) => r && typeof r === 'object'),
        keep: Number.isFinite(keep) && keep > 0 ? keep : 20,
        masked: res.identity_masked === true || res.data.items.some((r) => r?.identity_masked === true),
      })
      return
    }
    if (isOldServer(res)) { setState((s) => ({ ...s, phase: 'unsupported' })); return }
    if (isGone(res)) { setState((s) => ({ ...s, phase: 'gone' })); return }
    setState((s) => ({ ...s, phase: 'failed' }))
  }, [monitorId])

  useEffect(() => {
    load()
    return () => { seqRef.current++; ctrlRef.current?.abort() }
  }, [load])

  const { phase, items, keep, masked } = state
  return (
    <section data-slot="hbm-conn-rejections" data-state={phase} className="flex min-w-0 flex-col gap-2">
      <div className="flex min-w-0 flex-wrap items-center gap-2">
        <h3 className={`${H} min-w-0 flex-1 [overflow-wrap:anywhere]`}>{t('hbm.rej.title')}</h3>
        {(phase === 'ok' || phase === 'failed') && (
          <Button type="button" size="sm" variant="ghost" data-slot="hbm-rej-refresh" className="pointer-coarse:h-10"
            onClick={load} aria-label={t('hbm.rej.refresh')}>
            <RefreshCw aria-hidden="true" />{t('hbm.rej.refresh')}
          </Button>
        )}
      </div>
      <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.rej.intro', keep)}</p>
      {phase === 'loading' && (
        <div className="flex flex-col gap-2" aria-busy="true" aria-label={t('hbm.rej.loading')}>
          <Skeleton className="h-12 w-full" /><Skeleton className="h-12 w-full" />
        </div>
      )}
      {phase === 'failed' && (
        <AlertBanner tone="danger" className="mb-0">
          <div className="flex min-w-0 flex-col gap-2">
            <span className="[overflow-wrap:anywhere]">{t('hbm.rej.readProblem')}</span>
            <div>
              <Button type="button" size="sm" variant="outline" data-slot="hbm-rej-retry" className="pointer-coarse:h-10" onClick={load}>
                <RefreshCw aria-hidden="true" />{t('hist.retry')}
              </Button>
            </div>
          </div>
        </AlertBanner>
      )}
      {phase === 'unsupported' && <p className="m-0 text-xs text-muted-foreground">{t('hbm.rej.unsupported')}</p>}
      {phase === 'gone' && <p className="m-0 text-xs text-muted-foreground">{t('hbm.rej.gone')}</p>}
      {phase === 'ok' && items.length === 0 && (
        <p data-slot="hbm-rej-empty" className="m-0 flex items-center gap-1.5 text-xs text-muted-foreground">
          <ShieldCheck aria-hidden="true" className="size-3.5 shrink-0" />{t('hbm.rej.empty')}
        </p>
      )}
      {phase === 'ok' && items.length > 0 && (
        <ul className="m-0 flex list-none flex-col gap-2 p-0">
          {items.map((r) => {
            const rel = r.at ? relativeTime(r.at, t) : null
            return (
              <li key={r.id ?? `${r.at}-${r.reason}`} data-slot="hbm-rej-row" data-reason={r.reason || ''}
                className="flex min-w-0 flex-col gap-1 rounded-md border bg-muted/30 px-3 py-2 text-xs">
                <p className="m-0 flex min-w-0 items-start gap-1.5 text-amber-700 dark:text-amber-400">
                  <ShieldAlert aria-hidden="true" className="mt-px size-3.5 shrink-0" />
                  <span className="min-w-0 font-medium [overflow-wrap:anywhere]">{t(rejectionReasonKey(r.reason))}</span>
                </p>
                <p className="m-0 text-muted-foreground [overflow-wrap:anywhere]">{t(rejectionFixKey(r.reason))}</p>
                <div className="flex min-w-0 flex-wrap items-center gap-x-3 gap-y-1 text-muted-foreground">
                  {r.at && <time dateTime={r.at} title={formatDateSec(r.at)}>{rel || formatDateSec(r.at)}</time>}
                  {r.signal && (
                    <Badge variant="outline" className="h-auto rounded-md px-1.5 py-0.5 text-[11px] whitespace-normal">
                      {t(signalLabelKey(r.signal))}
                    </Badge>
                  )}
                  {r.source_ip && <span className="font-mono [overflow-wrap:anywhere]">{t('hbm.rej.ip', r.source_ip)}</span>}
                  {r.user_agent && <span className="min-w-0 [overflow-wrap:anywhere]">{t('hbm.rej.ua', r.user_agent)}</span>}
                </div>
              </li>
            )
          })}
        </ul>
      )}
      {phase === 'ok' && items.length > 0 && masked && (
        <p data-slot="hbm-rej-masked" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.rej.masked')}</p>
      )}
    </section>
  )
}
