import { useCallback, useEffect, useRef, useState } from 'react'
import { AlertTriangle, RefreshCw } from 'lucide-react'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import AlertBanner from '../../ui/AlertBanner.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Skeleton } from '@/components/shadcn/skeleton'
import { cn } from '@/lib/utils'
import { impactItemText, impactTone, sortImpactItems } from './impactModel.js'

/** Gösterilecek en çok kalem; fazlası "+N kalem daha" (sayılar her zaman tam). */
const MAX_SHOWN = 25

/**
 * Ayrılma / pasife alma etkisi (Y2 §5, 2026-12-03) — onay pencerelerinin gövdesi. Kişinin hangi alıcı / görev listelerinde
 * olduğunu sunucudan okur (`GET /admin/users/{id}/impact`); "tek kişi" kalemleri kırmızıdır. UYARIR, ENGELLEMEZ: okunamazsa da
 * işlem yapılabilir — metin bunu söyler. Okunamayan bölüm varken "etki yok" (yeşil) DENMEZ.
 *
 * Test kancaları: `data-slot="user-impact"` + `data-state` (loading | ok | failed | unsupported | forbidden), kalem
 * `user-impact-item` + `data-severity`.
 */
export default function UserImpactPanel({ userId, context = 'deactivate' }) {
  const t = useT()
  const [st, setSt] = useState({ status: 'loading', data: null })
  const seq = useRef(0)

  const load = useCallback(async () => {
    const my = ++seq.current
    setSt({ status: 'loading', data: null })
    let res
    try { res = await api.admin.userImpact(userId) } catch { res = null }
    if (my !== seq.current) return
    if (res?.success) { setSt({ status: 'ok', data: res.data || {} }); return }
    const status = res?.status
    if (status === 403) setSt({ status: 'forbidden', data: null })
    else if (status === 404 || status === 405) setSt({ status: 'unsupported', data: null })
    else setSt({ status: 'failed', data: null })
  }, [userId])

  useEffect(() => {
    load()
    return () => { seq.current++ }
  }, [load])

  if (st.status === 'loading') {
    return (
      <div data-slot="user-impact" data-state="loading" className="flex flex-col gap-2" aria-busy="true">
        <p className="m-0 text-sm text-muted-foreground">{t('uimp.loading')}</p>
        <Skeleton className="h-4 w-3/4" />
        <Skeleton className="h-4 w-1/2" />
      </div>
    )
  }
  if (st.status !== 'ok') {
    const key = st.status === 'forbidden' ? 'uimp.forbidden' : st.status === 'unsupported' ? 'uimp.unsupported' : 'uimp.failed'
    return (
      <div data-slot="user-impact" data-state={st.status}>
        <AlertBanner tone={st.status === 'failed' ? 'warning' : 'info'} className="mb-0"
          actions={st.status === 'failed' ? (
            <Button type="button" variant="outline" size="sm" className="pointer-coarse:h-10" onClick={load} data-slot="user-impact-retry">
              <RefreshCw aria-hidden="true" /> {t('uimp.retry')}
            </Button>
          ) : null}>
          {t(key)}
        </AlertBanner>
      </div>
    )
  }

  const d = st.data || {}
  const counts = d.counts || {}
  const unreadable = Array.isArray(d.unreadable) ? d.unreadable : []
  const items = sortImpactItems(d.items)
  const tone = impactTone(counts, unreadable)
  const shown = items.slice(0, MAX_SHOWN)
  const more = items.length - shown.length
  const headKey = tone === 'danger' ? 'uimp.head.critical' : tone === 'warning' ? 'uimp.head.warning'
    : tone === 'partial' ? 'uimp.head.partial' : tone === 'info' ? 'uimp.head.info' : 'uimp.head.clear'

  return (
    <div data-slot="user-impact" data-state="ok" data-tone={tone} data-context={context} className="flex min-w-0 flex-col gap-2">
      <p className={cn('m-0 flex items-start gap-2 text-sm font-medium',
        tone === 'danger' ? 'text-destructive' : tone === 'warning' ? 'text-amber-700 dark:text-amber-300' : 'text-foreground')}>
        {(tone === 'danger' || tone === 'warning') && <AlertTriangle aria-hidden="true" className="mt-0.5 size-4 shrink-0" />}
        <span className="min-w-0 [overflow-wrap:anywhere]">
          {tone === 'warning' ? t(headKey, counts.warning ?? 0) : t(headKey, counts.critical ?? 0, counts.warning ?? 0)}
        </span>
      </p>
      {shown.length > 0 && (
        <ul data-slot="user-impact-list" className="m-0 flex max-h-72 min-w-0 list-none flex-col gap-1.5 overflow-y-auto rounded-md border bg-muted/20 p-2">
          {shown.map((it, i) => {
            const { text, notes } = impactItemText(it, t)
            return (
              <li key={`${it.category}-${it.team_id ?? ''}-${i}`} data-slot="user-impact-item" data-severity={it.severity}
                data-category={it.category} className="flex min-w-0 flex-wrap items-center gap-1.5 text-sm">
                {it.severity === 'critical'
                  ? <Badge variant="destructive" className="shrink-0">{t('uimp.sev.critical')}</Badge>
                  : it.severity === 'warning'
                    ? <Badge variant="outline" className="shrink-0 border-amber-500/50 text-amber-800 dark:text-amber-200">{t('uimp.sev.warning')}</Badge>
                    : <Badge variant="outline" className="shrink-0 text-muted-foreground">{t('uimp.sev.info')}</Badge>}
                <span className="min-w-0 [overflow-wrap:anywhere]">{text}</span>
                {notes.map((n) => (
                  <Badge key={n} variant="secondary" className="h-auto max-w-full justify-start rounded-md text-left font-normal whitespace-normal [overflow-wrap:anywhere] overflow-visible">{n}</Badge>
                ))}
              </li>
            )
          })}
          {more > 0 && <li className="text-xs text-muted-foreground" data-slot="user-impact-more">{t('uimp.more', more)}</li>}
        </ul>
      )}
      {(counts.hidden ?? 0) > 0 && (
        <p className="m-0 text-xs text-muted-foreground" data-slot="user-impact-hidden">{t('uimp.hidden', counts.hidden)}</p>
      )}
      {unreadable.length > 0 && (
        <p className="m-0 text-xs text-amber-700 dark:text-amber-300" data-slot="user-impact-unreadable">
          {t('uimp.unreadable', unreadable.map((s) => t(`uimp.section.${s}`)).join(', '))}
        </p>
      )}
      <p className="m-0 text-xs text-muted-foreground">{t(context === 'delete' ? 'uimp.footDelete' : 'uimp.footDeactivate')}</p>
    </div>
  )
}
