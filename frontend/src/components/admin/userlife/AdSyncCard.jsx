import { useCallback, useEffect, useRef, useState } from 'react'
import { ChevronDown, FlaskConical, Play, RefreshCw, UserX } from 'lucide-react'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import { useToast } from '../../ui/Toast.jsx'
import { useDialog } from '../../ui/Dialog.jsx'
import AlertBanner from '../../ui/AlertBanner.jsx'
import { readUrlParam } from '../../../hooks/useUrlQuerySync.js'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/shadcn/card'
import { Collapsible, CollapsibleContent, CollapsibleTrigger } from '@/components/shadcn/collapsible'
import { cn } from '@/lib/utils'
import { adSyncRunTone, driftFieldLabel, formatRunTime, runSummaryCount, runSummaryKey } from './adSyncModel.js'
import { isUnsureResult } from '../../../utils/unsureResult.js'
import { thrownResult } from '../../oncallroutine/routineModel.js'

/** Uç yoksa (eski istemci / test sahtesi) "atla"; istek fırlarsa null (= okunamadı). */
const SKIP = Object.freeze({ success: false, status: 403 })
function safeCall(fn) {
  if (typeof fn !== 'function') return Promise.resolve(SKIP)
  try { return Promise.resolve(fn()).catch(() => null) } catch { return Promise.resolve(null) }
}

const WRAP_BADGE = 'h-auto max-w-full justify-start rounded-md text-left font-normal whitespace-normal [overflow-wrap:anywhere] overflow-visible'

/**
 * Kullanıcılar ekranı → "AD hesap eşitlemesi" kartı (Y2 §7, 2026-12-03). Gecelik tur: AD'de devre dışı / bulunamayan /
 * süresi dolmuş LDAP hesapları OTOMATİK pasife alınır; AD okunamazsa ya da eşik aşılırsa tur HİÇBİR şey yapmadan durur.
 * Global görücü (global yönetici + AUDIT) durumu ve son turu görür; yalnız global yönetici "Şimdi çalıştır" / deneme turu.
 * Alan farkı listesi (`/ad-sync/drift`) SALT OKUR — kullanıcılar listesine erişen herkes kendi kapsamındaki satırları görür.
 * URL `g_adsync=1` kartı açık başlatır (pasife alma e-postasındaki bağlantı).
 */
export default function AdSyncCard({ globalViewer = false }) {
  const t = useT()
  const toast = useToast()
  const { showConfirm } = useDialog()
  const [open, setOpen] = useState(() => readUrlParam('g_adsync', null) === '1')
  const [status, setStatus] = useState({ state: globalViewer ? 'loading' : 'skip', data: null })
  const [drift, setDrift] = useState({ state: 'loading', data: null })
  const [showDrift, setShowDrift] = useState(false)
  const [busy, setBusy] = useState(false)
  const seq = useRef(0)
  // Tur başlatıldıktan sonraki gecikmeli yeniden okuma: bileşen kalkınca iptal edilir (kalkmış kartı okumaz)
  const reloadTimer = useRef(null)
  useEffect(() => () => { clearTimeout(reloadTimer.current); reloadTimer.current = null }, [])

  const load = useCallback(async () => {
    const my = ++seq.current
    const [s, d] = await Promise.all([
      globalViewer ? safeCall(api.admin.adSync) : Promise.resolve(SKIP),
      safeCall(api.admin.adSyncDrift),
    ])
    if (my !== seq.current) return
    if (globalViewer) {
      if (s?.success) setStatus({ state: 'ok', data: s.data || {} })
      else setStatus({ state: s?.status === 404 || s?.status === 405 ? 'unsupported' : s?.status === 403 ? 'skip' : 'failed', data: null })
    }
    if (d?.success) setDrift({ state: 'ok', data: d.data || {} })
    else setDrift({ state: d?.status === 404 || d?.status === 405 ? 'unsupported' : d?.status === 403 ? 'skip' : 'failed', data: null })
  }, [globalViewer])

  useEffect(() => { load(); return () => { seq.current++ } }, [load])

  // Sürüm bu özelliği bilmiyorsa ve kişi görücü değilse hiç çizilmez
  if (drift.state === 'unsupported' && (status.state === 'unsupported' || status.state === 'skip')) return null
  if (drift.state === 'skip' && status.state === 'skip') return null

  async function run(dryRun) {
    const ok = await showConfirm({
      title: t(dryRun ? 'adsync.dryTitle' : 'adsync.runTitle'),
      message: t(dryRun ? 'adsync.dryBody' : 'adsync.runBody'),
      confirmText: t(dryRun ? 'adsync.dryOk' : 'adsync.runOk'), cancelText: t('dlg.cancel'),
      variant: dryRun ? 'warning' : 'danger',
    })
    if (!ok) return
    setBusy(true)
    try {
      let res
      try { res = await api.admin.adSyncRun(dryRun) } catch (e) { res = thrownResult(e) }
      if (res?.success) toast.success(t(dryRun ? 'adsync.dryStarted' : 'adsync.started'))
      // Yanıt gelmedi / ağ geçidi kesti: tur sunucuda başlamış OLABİLİR — körlemesine yeniden denetme, durumu kontrol ettir
      else if (isUnsureResult(res)) toast.error(t('adsync.runUnsure'))
      else toast.error(res?.error || t('adsync.runFailed'))
      clearTimeout(reloadTimer.current)
      reloadTimer.current = setTimeout(() => { reloadTimer.current = null; load() }, 1500)
    } finally { setBusy(false) }
  }

  const s = status.data
  const last = s?.last
  const driftRows = Array.isArray(drift.data?.rows) ? drift.data.rows : []

  return (
    <Card className="mb-3 min-w-0 gap-2 py-3" data-slot="adsync-card" data-state={status.state}>
      <Collapsible open={open} onOpenChange={setOpen}>
        <CardHeader className="px-4">
          <CardTitle className="flex min-w-0 flex-wrap items-center gap-2 text-sm">
            <CollapsibleTrigger asChild>
              <Button type="button" variant="ghost" className="-ml-2 h-auto min-h-9 justify-start gap-2 px-2 py-1 text-left whitespace-normal pointer-coarse:min-h-10"
                data-slot="adsync-toggle" aria-expanded={open}>
                <ChevronDown aria-hidden="true" className={cn('size-4 shrink-0 transition-transform', open ? 'rotate-0' : '-rotate-90')} />
                <UserX aria-hidden="true" className="size-4 shrink-0 text-muted-foreground" />
                <span className="min-w-0 [overflow-wrap:anywhere]">{t('adsync.title')}</span>
              </Button>
            </CollapsibleTrigger>
            <AdSyncHeadline status={status} last={last} drift={drift} driftRows={driftRows} t={t} />
          </CardTitle>
        </CardHeader>
        <CollapsibleContent>
          <CardContent className="flex min-w-0 flex-col gap-3 px-4 pt-1">
            {status.state === 'failed' && (
              <AlertBanner tone="warning" className="mb-0" actions={(
                <Button type="button" variant="outline" size="sm" onClick={load} className="pointer-coarse:h-10"><RefreshCw aria-hidden="true" /> {t('adsync.retry')}</Button>
              )}>{t('adsync.statusFailed')}</AlertBanner>
            )}
            {s && <AdSyncStatus s={s} last={last} t={t} />}
            {s?.can_run && s.available !== false && (
              <div className="flex min-w-0 flex-wrap gap-2">
                <Button type="button" variant="outline" onClick={() => run(true)} disabled={busy || s.running || !s.ldap_configured}
                  className="pointer-coarse:h-10" data-slot="adsync-dry">
                  <FlaskConical aria-hidden="true" /> {t('adsync.dryRun')}
                </Button>
                <Button type="button" variant="destructive" onClick={() => run(false)} disabled={busy || s.running || !s.ldap_configured}
                  className="pointer-coarse:h-10" data-slot="adsync-run">
                  <Play aria-hidden="true" /> {t('adsync.runNow')}
                </Button>
              </div>
            )}
            <div className="flex min-w-0 flex-col gap-2" data-slot="adsync-drift" data-state={drift.state}>
              <p className="m-0 text-sm font-medium">{t('adsync.driftTitle')}</p>
              {drift.state === 'loading' && <p className="m-0 text-sm text-muted-foreground">{t('adsync.loading')}</p>}
              {drift.state === 'failed' && <p className="m-0 text-sm text-amber-700 dark:text-amber-300">{t('adsync.driftFailed')}</p>}
              {drift.state === 'unsupported' && <p className="m-0 text-sm text-muted-foreground">{t('adsync.unsupported')}</p>}
              {drift.state === 'ok' && drift.data?.available === false && <p className="m-0 text-sm text-muted-foreground">{t('adsync.driftNoRun')}</p>}
              {drift.state === 'ok' && drift.data?.available !== false && (
                driftRows.length === 0 ? <p className="m-0 text-sm text-muted-foreground">{t('adsync.driftNone', formatRunTime(drift.data.run_at))}</p> : (
                  <>
                    <div className="flex min-w-0 flex-wrap items-center gap-2">
                      <span className="text-sm">{t('adsync.driftCount', driftRows.length, formatRunTime(drift.data.run_at))}</span>
                      <Button type="button" variant="outline" size="sm" onClick={() => setShowDrift((v) => !v)} aria-expanded={showDrift}
                        className="pointer-coarse:h-10" data-slot="adsync-drift-toggle">
                        {showDrift ? t('adsync.driftHide') : t('adsync.driftShow')}
                      </Button>
                    </div>
                    {showDrift && (
                      <ul className="m-0 flex max-h-96 min-w-0 list-none flex-col divide-y overflow-y-auto rounded-md border p-0" data-slot="adsync-drift-list">
                        {driftRows.map((r) => (
                          <li key={String(r.id)} data-slot="adsync-drift-row" className="flex min-w-0 flex-wrap items-center gap-1.5 px-3 py-2 text-sm">
                            <span className="min-w-0 font-medium [overflow-wrap:anywhere]">{r.display_name || r.username}</span>
                            <span className="font-mono text-xs text-muted-foreground [overflow-wrap:anywhere]">{r.username}</span>
                            {(Array.isArray(r.fields) ? r.fields : []).map((f) => (
                              <Badge key={f} variant="outline" className={WRAP_BADGE}>{driftFieldLabel(f, t)}</Badge>
                            ))}
                          </li>
                        ))}
                      </ul>
                    )}
                    {drift.data.truncated && <p className="m-0 text-xs text-muted-foreground">{t('adsync.driftTruncated')}</p>}
                    <p className="m-0 text-xs text-muted-foreground">{t('adsync.driftReadOnly')}</p>
                  </>
                )
              )}
            </div>
          </CardContent>
        </CollapsibleContent>
      </Collapsible>
    </Card>
  )
}

function AdSyncHeadline({ status, last, drift, driftRows, t }) {
  if (status.state === 'ok' && status.data?.available === false) {
    return <Badge variant="outline" className={`${WRAP_BADGE} text-muted-foreground`} data-slot="adsync-headline">{t('adsync.notAvailable')}</Badge>
  }
  if (status.state === 'ok' && last) {
    const tone = adSyncRunTone(last)
    return (
      <Badge variant={tone === 'danger' ? 'destructive' : 'outline'} data-slot="adsync-headline" data-tone={tone}
        className={cn(WRAP_BADGE, tone === 'warning' && 'border-amber-500/50 text-amber-800 dark:text-amber-200')}>
        {t(runSummaryKey(last), runSummaryCount(last))}
      </Badge>
    )
  }
  if (drift.state === 'ok' && driftRows.length > 0) {
    return <Badge variant="outline" className={WRAP_BADGE} data-slot="adsync-headline">{t('adsync.driftShort', driftRows.length)}</Badge>
  }
  return null
}

function AdSyncStatus({ s, last, t }) {
  return (
    <div className="flex min-w-0 flex-col gap-1.5 text-sm" data-slot="adsync-status">
      {s.available === false ? <p className="m-0 text-muted-foreground">{t('adsync.notAvailableLong')}</p>
        : !s.ldap_configured ? <p className="m-0 text-muted-foreground">{t('adsync.notConfigured')}</p>
          : !s.enabled ? <p className="m-0 text-muted-foreground">{t('adsync.disabled')}</p>
            : <p className="m-0">{t('adsync.schedule', s.next_fire ? formatRunTime(s.next_fire) : '—', s.max_pct ?? '—', s.max_min ?? '—')}</p>}
      {s.running && <p className="m-0 text-amber-700 dark:text-amber-300">{t('adsync.running')}</p>}
      {s.runs_error && <p className="m-0 text-amber-700 dark:text-amber-300">{t('adsync.runsFailed')}</p>}
      {last && (
        <div className="flex min-w-0 flex-col gap-1" data-slot="adsync-last" data-status={last.status}>
          <p className="m-0 [overflow-wrap:anywhere]">
            {t('adsync.lastRun', formatRunTime(last.finished_at || last.started_at))} · {t(runSummaryKey(last), runSummaryCount(last))}
          </p>
          {Array.isArray(last.people) && last.people.length > 0 && (
            <ul className="m-0 flex min-w-0 list-none flex-col gap-1 p-0">
              {last.people.map((p, i) => (
                <li key={`${p.username}-${i}`} className="flex min-w-0 flex-wrap items-center gap-1.5">
                  <span className="min-w-0 [overflow-wrap:anywhere]">{p.name || p.username}</span>
                  <span className="font-mono text-xs text-muted-foreground [overflow-wrap:anywhere]">{p.username}</span>
                  <Badge variant="outline" className="font-normal">{t(`adsync.reason.${p.reason}`)}</Badge>
                </li>
              ))}
            </ul>
          )}
          {(last.people_total ?? 0) > (last.people?.length ?? 0) && (
            <p className="m-0 text-xs text-muted-foreground">{t('adsync.more', (last.people_total ?? 0) - (last.people?.length ?? 0))}</p>
          )}
        </div>
      )}
    </div>
  )
}
