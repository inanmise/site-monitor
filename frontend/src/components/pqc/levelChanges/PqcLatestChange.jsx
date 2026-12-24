import { useEffect, useState } from 'react'
import { ArrowRight, History } from 'lucide-react'
import { api } from '../../../api/client'
import { useLanguage, useT } from '../../../i18n/index.jsx'
import { navigateTo } from '../../../utils/navigate.js'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'
import {
  LC_DOMAIN_KEY, LC_MAX_DAYS, NOTIFY_TONE_CLASS, changeTime, levelText, levelTone, notifyView, parseList,
} from './levelChangesModel.js'

/**
 * Sertifika penceresi → SSL sekmesi → Kuantum geçişi bölümündeki "Son değişiklik" satırı (2026-12-24). Kayıt başına TEK
 * dizinli okuma (`/api/pqc/level-changes?domain=…&size=1`) ve yalnız sekme açılınca — önbellekli kart listesine alan
 * eklemekten ucuz. Kapsam `all` istenir; sunucu izin vermiyorsa kendi kapsamına düşer.
 *
 * <p>Durumlar: okunuyor · değişiklik (seviyeler + zaman + bildirim sonucu) · son {@code LC_MAX_DAYS} günde değişiklik yok ·
 * okunamadı (sessiz, "yok" demez) · eski sunucu / yetki yok → hiçbir şey. "Geçmişi gör" pencereyi kapatıp Kuantum
 * Geçişi sayfasındaki geçmişi bu alan adıyla süzülmüş açar (`pqp_lcd`).
 *
 * <p>Test kancaları: `pqc-cert-last-change` (+ `data-state`), `pqc-cert-last-change-open`.
 */
export default function PqcLatestChange({ domain, onLeave = null }) {
  const t = useT()
  const { lang } = useLanguage()
  const supported = typeof api?.pqc?.levelChanges === 'function'
  const [view, setView] = useState({ state: 'loading', row: null })

  useEffect(() => {
    if (!supported || !domain) return undefined
    const ac = new AbortController()
    let alive = true
    setView({ state: 'loading', row: null })
    ;(async () => {
      let res
      try {
        res = await api.pqc.levelChanges({ scope: 'all', domain, size: 1, days: LC_MAX_DAYS }, { signal: ac.signal })
      } catch {
        res = { success: false, status: 0 }
      }
      if (!alive) return
      const p = parseList(res)
      if (p.ok) setView({ state: p.rows.length ? 'ok' : 'none', row: p.rows[0] || null })
      else setView({ state: p.kind === 'failed' ? 'failed' : 'hidden', row: null })
    })()
    return () => { alive = false; ac.abort() }
  }, [domain, supported])

  if (!supported || !domain || view.state === 'hidden') return null

  const open = () => {
    onLeave?.()
    navigateTo('quantum', { [LC_DOMAIN_KEY]: domain })
  }
  const link = (
    <Button type="button" variant="link" data-slot="pqc-cert-last-change-open"
      className="h-auto min-h-8 shrink-0 p-0 text-xs pointer-coarse:min-h-10" onClick={open}>
      <History aria-hidden="true" />{t('pqc.lastChange.open')}
    </Button>
  )
  const r = view.row
  const time = r ? changeTime(t, r.changed_at, lang) : null
  const nv = r ? notifyView(t, r.notify) : null

  return (
    <div data-slot="pqc-cert-last-change" data-state={view.state}
      className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1 rounded-md border bg-muted/30 px-3 py-2 text-xs">
      {view.state === 'loading' ? (
        <span className="text-muted-foreground" aria-busy="true">{t('pqc.lastChange.loading')}</span>
      ) : view.state === 'failed' ? (
        <span className="text-muted-foreground [overflow-wrap:anywhere]">{t('pqc.lastChange.unread')}</span>
      ) : view.state === 'none' ? (
        <>
          <span className="min-w-0 text-muted-foreground [overflow-wrap:anywhere]">{t('pqc.lastChange.none', LC_MAX_DAYS)}</span>
          {link}
        </>
      ) : (
        <>
          <span className="font-semibold">{t('pqc.lastChange.label')}</span>
          <span className="flex min-w-0 flex-wrap items-center gap-1">
            <Badge variant="outline" data-slot="pqc-cert-last-change-from" data-level={r.from_level || ''}
              className={cn('h-auto overflow-visible rounded-md whitespace-normal', levelTone(r.from_level))}>
              {levelText(t, r.from_level)}
            </Badge>
            <ArrowRight aria-hidden="true" className="size-3 shrink-0 text-muted-foreground" />
            <span className="sr-only">{t('pqp.lc.toSr')}</span>
            <Badge variant="outline" data-slot="pqc-cert-last-change-to" data-level={r.to_level || ''}
              className={cn('h-auto overflow-visible rounded-md whitespace-normal', levelTone(r.to_level))}>
              {levelText(t, r.to_level)}
            </Badge>
          </span>
          {(time?.ago || time?.abs) && (
            <span className="min-w-0 text-muted-foreground [overflow-wrap:anywhere]" title={time.abs || undefined}>
              · {[time.ago, time.abs].filter(Boolean).join(' · ')}
            </span>
          )}
          <span className="flex min-w-0 flex-wrap items-center gap-1">
            <span className="text-muted-foreground">· {t('pqc.lastChange.notify')}</span>
            <Badge variant="outline" data-slot="pqc-cert-last-change-notify" data-code={nv.code} data-tone={nv.tone}
              className={cn('h-auto max-w-full overflow-visible rounded-md whitespace-normal', NOTIFY_TONE_CLASS[nv.tone])}>
              {nv.text}
            </Badge>
          </span>
          {link}
        </>
      )}
    </div>
  )
}
