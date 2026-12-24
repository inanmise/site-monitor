import { useEffect, useState } from 'react'
import { Hourglass, Pin, RefreshCcw } from 'lucide-react'
import { api } from '../../api/client'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { Badge } from '@/components/shadcn/badge'
import { cn } from '@/lib/utils'
import { GuidanceLine, kcDate } from './PqcGuidance.jsx'
import { LIFETIME_REGIMES, insightView, parseInsight, renewalsText } from './pqcRenewalModel.js'
import { INFLIGHT_JOIN_MAX_MS } from '../../utils/timedFetch.js'
import { storageOwner } from '../../utils/personalStorage.js'

/**
 * Süren okumalar (kullanıcı × alan adı × port): aynı kayıt için ikinci bir okuma atılmaz, sürene katılınır — React
 * StrictMode'da efekt iki kez koşar, pencere kapatılıp hemen yeniden açılabilir. İstek kendi 20 sn zaman aşımıyla biter
 * (iptal edilmez; ayrılan çağıran yalnız sonucu yok sayar), biten yanıt tutulmaz; çok eski katılım bırakılır.
 */
const inflight = new Map()
const INFLIGHT_MAX = 50

function readInsight(domain, port) {
  const key = `${storageOwner() || ''}|${domain}|${port ?? ''}`
  const hit = inflight.get(key)
  if (hit && Date.now() - hit.at < INFLIGHT_JOIN_MAX_MS) return hit.promise
  const promise = (async () => {
    try {
      return await api.pqc.certInsight({ scope: 'all', domain, port })
    } catch {
      return { success: false, status: 0 }
    }
  })()
  if (inflight.size < INFLIGHT_MAX) {
    const entry = { promise, at: Date.now() }
    inflight.set(key, entry)
    promise.finally(() => { if (inflight.get(key) === entry) inflight.delete(key) })
  }
  return promise
}

/**
 * Sertifika penceresi → SSL sekmesi → Kuantum geçişi bölümündeki paket K-C satırları (2026-12-24): "yenilendi, hâlâ
 * etkilenen" hükmü + veren CA rehberi, sabitleme uyarısı ve ömür hazırlığı (200 / 100 / 47 gün). Kayıt başına TEK okuma
 * (`/api/pqc/cert-insight`, önbellekli liste + önbellekli yenileme grupları; yeni sorgu yok) ve yalnız sekme açılınca.
 *
 * <p>Durumlar: okunuyor · ok (gösterilecek bir şey varsa) · okunamadı (sessiz not, asla "yok") · kayıt bu kapsamda yok /
 * eski sunucu / yetki yok → hiçbir şey. Bilinmeyen geçmiş "bilinmiyor" der, asla "yenilenmedi".
 *
 * <p>Test kancaları: `pqc-cert-kc` (+ `data-state`), `pqc-cert-kc-trap` (+ `data-state` = hüküm), `pqc-cert-kc-pinned`,
 * `pqc-cert-kc-life`, `pqc-cert-kc-fit` (+ `data-key`, `data-fits`).
 */
export default function PqcCertInsight({ domain, port = null }) {
  const t = useT()
  const { lang } = useLanguage()
  const supported = typeof api?.pqc?.certInsight === 'function'
  const [view, setView] = useState({ state: 'loading', data: null })

  useEffect(() => {
    if (!supported || !domain) return undefined
    let alive = true
    setView({ state: 'loading', data: null })
    readInsight(domain, port).then((res) => {
      if (!alive) return
      const p = parseInsight(res)
      if (p.ok) setView({ state: 'ok', data: p.data })
      else setView({ state: p.kind === 'failed' ? 'failed' : 'hidden', data: null })
    })
    return () => { alive = false }
  }, [domain, port, supported])

  if (!supported || !domain || view.state === 'hidden') return null
  if (view.state === 'loading') {
    return (
      <p data-slot="pqc-cert-kc" data-state="loading" aria-busy="true" className="m-0 text-xs text-muted-foreground">
        {t('pqp.kc.cert.loading')}
      </p>
    )
  }
  if (view.state === 'failed') {
    return (
      <p data-slot="pqc-cert-kc" data-state="failed" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
        {t('pqp.kc.cert.unread')}
      </p>
    )
  }
  const v = insightView(view.data)
  if (!v) return null
  const { trap, pinning, lifetime } = v
  return (
    <div data-slot="pqc-cert-kc" data-state="ok" className="flex min-w-0 flex-col gap-2">
      {trap && (
        <div data-slot="pqc-cert-kc-trap" data-state={trap.state}
          className={cn('flex min-w-0 flex-col gap-1 rounded-md border px-3 py-2 text-xs leading-relaxed',
            trap.state === 'TRAP' && 'border-destructive/40 bg-destructive/5')}>
          <span className="flex min-w-0 flex-wrap items-center gap-2 font-semibold">
            <RefreshCcw aria-hidden="true" className="size-3.5 shrink-0" />
            <span className="[overflow-wrap:anywhere]">{t(`pqp.kc.cert.trap.${trap.state}`)}</span>
          </span>
          {trap.state === 'TRAP' && trap.renewedAt && (
            <span className="[overflow-wrap:anywhere]">{t('pqp.kc.cert.renewed', kcDate(trap.renewedAt, lang))}</span>
          )}
          {trap.state === 'UNKNOWN' && trap.historyDays != null && (
            <span className="text-muted-foreground [overflow-wrap:anywhere]">{t('pqp.kc.historyNote', trap.historyDays)}</span>
          )}
          {trap.guidance && (trap.state === 'TRAP' || trap.state === 'NOT_RENEWED' || trap.state === 'UNKNOWN') && (
            <GuidanceLine guidance={trap.guidance} t={t} lang={lang} />
          )}
        </div>
      )}
      {pinning && (
        <p data-slot="pqc-cert-kc-pinned"
          className="m-0 flex min-w-0 items-start gap-2 rounded-md border border-warning/40 bg-warning/5 px-3 py-2 text-xs leading-relaxed">
          <Pin aria-hidden="true" className="mt-0.5 size-3.5 shrink-0 text-warning" />
          <span className="[overflow-wrap:anywhere]">{t('pqp.kc.cert.pinned')}</span>
        </p>
      )}
      {lifetime && (
        <div data-slot="pqc-cert-kc-life" className="flex min-w-0 flex-col gap-1.5 rounded-md border px-3 py-2 text-xs leading-relaxed">
          <span className="flex min-w-0 flex-wrap items-center gap-2 font-semibold">
            <Hourglass aria-hidden="true" className="size-3.5 shrink-0" />
            <span className="[overflow-wrap:anywhere]">
              {lifetime.validityDays != null ? t('pqp.kc.cert.validity', lifetime.validityDays) : t('pqp.kc.lifeTitle')}
            </span>
          </span>
          <span className="flex min-w-0 flex-wrap gap-1">
            {LIFETIME_REGIMES.map((r) => {
              const f = lifetime.fits?.[r.key]
              return (
                <Badge key={r.key} variant="outline" data-slot="pqc-cert-kc-fit" data-key={r.key}
                  data-fits={f === true ? 'true' : f === false ? 'false' : 'unknown'}
                  className={cn('h-auto overflow-visible rounded-md whitespace-normal',
                    f === false && 'border-warning/40 text-warning')}>
                  {t(f === true ? 'pqp.kc.cert.fits' : f === false ? 'pqp.kc.cert.over' : 'pqp.kc.cert.fitUnknown', r.days)}
                </Badge>
              )
            })}
          </span>
          {lifetime.cadenceDays != null && (
            <span className="text-muted-foreground [overflow-wrap:anywhere]">
              {t(lifetime.cadenceSource === 'history' ? 'pqp.kc.cert.cadenceHistory' : 'pqp.kc.cert.cadenceValidity', lifetime.cadenceDays)}
            </span>
          )}
          {lifetime.renewals && (
            <span data-slot="pqc-cert-kc-renewals" className="text-muted-foreground [overflow-wrap:anywhere]">
              {renewalsText(t, lifetime.renewals, (n) => n.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR'))}
            </span>
          )}
          {lifetime.reasons.length > 0 && (
            <span className="[overflow-wrap:anywhere]">
              {t('pqp.kc.cert.manual', lifetime.reasons.map((x) => t(`pqp.kc.reason.${x}`)).join(', '))}
            </span>
          )}
        </div>
      )}
    </div>
  )
}
