import { useCallback, useEffect, useRef, useState } from 'react'
import { Activity, RefreshCw, ShieldAlert } from 'lucide-react'
import { api } from '../../../api/client'
import { useT, useDateLocale } from '../../../i18n/index.jsx'
import { formatIncidentTime } from '../../../utils/incidentMeta.js'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card } from '@/components/shadcn/card'
import { cn } from '@/lib/utils'
import { AlertLevelBadge, AlertTypeChip } from './AlertBadges.jsx'
import { alertLink, monitorRefOf } from './alertHistoryModel.js'

/**
 * Alarm penceresinin canlı bağlamı (İ1 madde 2, 2026-12-03): "Şu an" kartı (izlemenin son kontrolü + "Şimdi kontrol et"),
 * aynı alarm anahtarındaki görünür açık alarmlar ve alarm anındaki arıza sınıfı. Veri ayrı bir uçtan gelir
 * (`GET /admin/alerts/{id}/live-context`: `live`, `live_error`, `can_check`, `related_open`, `failure_class`,
 * `confirm_info`, `monitor_ref`); eski sunucu (404) ya da okuma hatası → kartlar çizilmez. Bilinmeyen / okunamayan ASLA
 * yeşil değildir.
 */

/** Tür → "Şimdi kontrol et" ucu (`api.monitoring.*`) — sunucu `AlertLiveContextService.checkable` ile aynı aileler. */
export const LIVE_TRIGGER = Object.freeze({
  http: 'triggerHttpCheck', keyword: 'triggerKeywordCheck', ping: 'triggerPingCheck', port: 'triggerPortCheck',
  dns: 'triggerDnsCheck', page: 'triggerPageCheck', pagespeed: 'triggerPageSpeedCheck', scripted: 'triggerScriptedCheck',
  dbquery: 'triggerDbQueryCheck', domain: 'triggerDomainCheck',
})

/**
 * Son kontrol durumu → rozet görünümü; `up` dışındaki HER durum yeşil değildir (bilinmeyen / kontrol yok gri). `up` yalnız
 * KESİNTİ türü alarmlarda gelir (sunucu `AlertLiveContextService.forAlarm`, İ1 inceleme M1); yavaşlık, sertifika / alan adı
 * süresi, DNS / içerik değişimi, sorgu eşiği gibi türlerde kontrolün çalışması sorunun bittiği anlamına gelmez → `ran` (nötr).
 */
export const LIVE_TONE = Object.freeze({
  up: { variant: 'outline', className: 'border-success/40 bg-success/10 text-success' },
  ran: { variant: 'secondary', className: '' },
  down: { variant: 'destructive', className: '' },
  warn: { variant: 'warning', className: '' },
  unknown: { variant: 'secondary', className: '' },
  none: { variant: 'secondary', className: '' },
})

/** `live-context` yanıtı → canlı bağlam (saf; test edilir). Başarısız / eski sunucu → `null` (kartlar çizilmez). */
export function alertExtraFrom(res) {
  if (!res?.success) return null
  return {
    resolved: res.resolved === true,
    monitorRef: monitorRefOf({ monitor_ref: res.monitor_ref }),
    hasLive: (res.live != null && typeof res.live === 'object') || res.live_error === true,
    live: res.live && typeof res.live === 'object' ? res.live : null,
    liveError: res.live_error === true,
    canCheck: res.can_check === true,
    related: Array.isArray(res.related_open) ? res.related_open : null,
    failureClass: res.failure_class && typeof res.failure_class === 'object' && res.failure_class.label ? res.failure_class : null,
    confirmInfo: res.confirm_info && typeof res.confirm_info === 'object' ? res.confirm_info : null,
  }
}

/**
 * Alarmın canlı bağlamını okur (`GET /admin/alerts/{id}/live-context` — açılışta bir kez; `reload` ile yeniden). Sıra
 * güvenli: alarm değişirse ya da yeniden okuma başlarsa eski yanıt uygulanmaz. Okunamadıysa `failed`: kartlar çizilmez
 * (asla "kontrol yok" denmez); yenilemede okunamazsa son veri kalır.
 */
export function useAlertExtra(id) {
  const [state, setState] = useState({ id: null, status: 'idle', extra: null })
  const [nonce, setNonce] = useState(0)
  const seq = useRef(0)
  useEffect(() => {
    if (id == null) return undefined
    const my = ++seq.current
    let alive = true
    setState((s) => (s.id === id && s.extra ? { ...s, refreshing: true } : { id, status: 'loading', extra: null }))
    Promise.resolve().then(() => api.admin.getAlertLiveContext(id)).catch(() => null).then((res) => {
      if (!alive || my !== seq.current) return
      const extra = alertExtraFrom(res)
      setState((s) => (extra ? { id, status: 'ok', extra }
        : (s.id === id && s.extra ? { ...s, refreshing: false, refreshFailed: true } : { id, status: 'failed', extra: null })))
    })
    return () => { alive = false }
  }, [id, nonce])
  const reload = useCallback(() => setNonce((n) => n + 1), [])
  return { ...state, reload }
}

/** "Şu an" kartı — sunucu `live` / `live_error` göndermediyse hiçbir şey çizmez. */
export function AlertLiveCard({ alert: a, extra, onChecked, className }) {
  const t = useT()
  const locale = useDateLocale()
  const [busy, setBusy] = useState(false)
  const [result, setResult] = useState(null)   // { ok, text }
  const alive = useRef(true)
  // Kurulumda yeniden true: StrictMode bağla-çöz-bağla döngüsünde temizlik bayrağı düşürür, ikinci bağlanış kaldırmazsa
  // yanıt hiç uygulanmaz (düğme "kontrol ediliyor"da kalır)
  useEffect(() => { alive.current = true; return () => { alive.current = false } }, [])
  if (!extra?.hasLive) return null
  const live = extra.live
  const status = extra.liveError ? 'unknown' : (live?.status || 'unknown')
  const monitorRef = extra.monitorRef
  const fn = monitorRef?.type ? LIVE_TRIGGER[monitorRef.type] : null
  const canCheck = extra.canCheck && fn && monitorRef?.monitorId != null && !a?.resolved && !extra.resolved

  async function check() {
    if (busy || !canCheck) return
    setBusy(true)
    setResult(null)
    let res = null
    try { res = await api.monitoring[fn](monitorRef.monitorId) } catch { res = null } finally {
      if (alive.current) setBusy(false)
    }
    if (!alive.current) return
    if (res?.success && res.data?.skipped) {
      // Sentetik (k6) kontrol hiç yürütülemedi, kayıt yazılmadı (İ1 inceleme L4) — "tamamlandı" denmez, sebebi söylenir
      const reason = res.data.skipped_code === 'MANUAL_POOL_BUSY' ? t('scripted.manualPoolBusy') : (res.data.skipped_reason || '')
      setResult({ ok: false, text: t('alh.live.skipped', reason) })
    } else if (res?.success && res.data?.queued) {
      // Koşum sunucunun bekleme penceresini aştı, arkada sürüyor — sonuç birkaç saniye içinde gelir; kart yeniden okunmaz
      setResult({ ok: true, queued: true, text: t('alh.live.queued') })
    } else if (res?.success) {
      setResult({ ok: true, text: t('alh.live.checked') })
      onChecked?.()
    } else {
      setResult({ ok: false, text: res?.error || t('alh.live.checkFailed') })
    }
  }

  const closedNow = !a?.resolved && extra.resolved === true
  const statusText = extra.liveError ? t('alh.live.unreadable')
    : status === 'none' ? t('alh.live.none') : LIVE_TONE[status] ? t('alh.live.status.' + status) : t('alh.live.status.unknown')
  // Türün kendi değeri (yalnız sunucu gönderdiyse): yavaşlıkta yanıt süresi, süre dolumu alarmında kalan gün
  const responseMs = Number.isFinite(live?.response_ms) ? Math.round(live.response_ms) : null
  const daysLeft = Number.isFinite(live?.days_left) ? Math.trunc(live.days_left) : null
  return (
    <Card data-slot="alert-live" data-status={status} className={cn('mt-4 gap-0 py-0 shadow-none', className)}>
      <div className="flex flex-wrap items-center gap-2 px-4 pt-3">
        <h3 className="m-0 inline-flex items-center gap-1.5 text-xs font-bold tracking-wide text-muted-foreground uppercase">
          <Activity aria-hidden="true" className="size-3.5" />{t('alh.live.title')}
        </h3>
        <Badge variant={(LIVE_TONE[status] || LIVE_TONE.unknown).variant} data-slot="alert-live-status"
          className={cn('h-auto max-w-full overflow-visible rounded-md whitespace-normal', (LIVE_TONE[status] || LIVE_TONE.unknown).className)}>
          {statusText}
        </Badge>
        {live?.last_check_at && (
          <span className="text-xs text-muted-foreground" data-slot="alert-live-time" title={live.last_check_at}>
            {t('alh.live.lastCheck', formatIncidentTime(live.last_check_at, locale))}
          </span>
        )}
        {live?.manual && <Badge variant="outline" className="h-auto rounded-md text-[11px]">{t('alh.live.manual')}</Badge>}
        {live?.recheck && <Badge variant="outline" className="h-auto rounded-md text-[11px]">{t('alh.live.recheck')}</Badge>}
      </div>
      <div className="flex flex-col gap-1.5 px-4 py-2.5 text-sm">
        {status === 'ran' && (
          <div data-slot="alert-live-ran-hint" className="text-xs text-muted-foreground">{t('alh.live.ranHint')}</div>
        )}
        {responseMs != null && (
          <div data-slot="alert-live-response" className="tabular-nums">
            <span className="font-semibold">{t('alh.live.responseMs')}:</span> {t('alh.live.ms', responseMs)}
          </div>
        )}
        {daysLeft != null && (
          <div data-slot="alert-live-days" className="tabular-nums">
            {daysLeft < 0 ? t('alh.live.daysExpired', -daysLeft) : <><span className="font-semibold">{t('alh.live.daysLeft')}:</span> {daysLeft}</>}
          </div>
        )}
        {live?.failure_label && (
          <div data-slot="alert-live-failure" className="[overflow-wrap:anywhere]">
            <span className="font-semibold">{t('alh.live.failure')}:</span> {live.failure_label}
          </div>
        )}
        {live?.error_short && (
          <div data-slot="alert-live-error" className="text-muted-foreground [overflow-wrap:anywhere]">{live.error_short}</div>
        )}
        {canCheck && (
          <div className="mt-1 flex flex-wrap items-center gap-2">
            <Button type="button" variant="outline" size="sm" className="h-9 pointer-coarse:h-10" disabled={busy}
              aria-busy={busy || undefined} onClick={check} data-slot="alert-live-check">
              <RefreshCw aria-hidden="true" className={cn(busy && 'animate-spin motion-reduce:animate-none')} />
              {busy ? t('alh.live.checking') : t('alh.live.checkNow')}
            </Button>
            <span className="text-xs text-muted-foreground">{t('alh.live.checkHint')}</span>
          </div>
        )}
        {result && (
          <div role="status" data-slot="alert-live-result" data-ok={result.ok ? 'true' : 'false'} data-queued={result.queued ? 'true' : undefined}
            className={cn('text-xs [overflow-wrap:anywhere]', result.ok ? 'text-muted-foreground' : 'text-destructive')}>
            {result.text}
          </div>
        )}
        {closedNow && <div data-slot="alert-live-closed" className="text-xs text-muted-foreground">{t('alh.live.closedNow')}</div>}
      </div>
    </Card>
  )
}

/** Alarm anındaki arıza sınıfı ("Hata türü · İlk adım") — sunucu `failure_class` gönderdiyse. */
export function AlertFailureClass({ extra }) {
  const t = useT()
  const fc = extra?.failureClass
  if (!fc) return null
  return (
    <div data-slot="alert-failure-class" className="flex items-start gap-1.5 border-t px-4 py-2 text-xs">
      <ShieldAlert aria-hidden="true" className="mt-px size-3.5 shrink-0 text-muted-foreground" />
      <span className="min-w-0 [overflow-wrap:anywhere]">
        <span className="font-semibold">{t('alh.failureClass')}:</span> {fc.label}{fc.phase ? ` (${fc.phase})` : ''}
        {fc.first_step && <span className="mt-0.5 block text-muted-foreground">{t('alh.failureFirstStep')}: {fc.first_step}</span>}
      </span>
    </div>
  )
}

/** Aynı alarm anahtarındaki görünür açık alarmlar (yalnız bilgi). Liste okunamadıysa (`null`) çizilmez. */
export function AlertRelatedOpen({ extra, domain }) {
  const t = useT()
  const locale = useDateLocale()
  const rows = extra?.related
  if (!Array.isArray(rows) || rows.length === 0) return null
  return (
    <section data-slot="alert-related-open" className="mt-4">
      <h3 className="mt-0 mb-2 text-xs font-bold tracking-wide text-muted-foreground uppercase">
        {t('alh.relatedOpen', rows.length)}
      </h3>
      <ul className="m-0 flex list-none flex-col gap-1.5 p-0">
        {rows.map((r) => (
          <li key={r.id} data-slot="alert-related-item" className="flex flex-wrap items-center gap-1.5 text-sm">
            <AlertLevelBadge level={r.alert_level} />
            <AlertTypeChip type={r.alert_type} />
            <span className="text-xs text-muted-foreground">{formatIncidentTime(r.created_at, locale)}</span>
            {r.acknowledged && <Badge variant="outline" className="h-auto rounded-md text-[11px]">{t('alh.relatedAcked')}</Badge>}
            <a href={alertLink({ id: r.id, alert_type: r.alert_type, domain: domain })}
              className="inline-flex min-h-8 items-center text-xs font-medium text-primary underline-offset-2 hover:underline pointer-coarse:min-h-10">
              {t('alh.relatedOpenLink', r.id)}
            </a>
          </li>
        ))}
      </ul>
    </section>
  )
}

