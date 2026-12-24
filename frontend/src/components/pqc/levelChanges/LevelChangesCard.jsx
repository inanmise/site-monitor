import { memo, useCallback, useEffect, useRef, useState } from 'react'
import { ArrowRight, History, RefreshCw, X } from 'lucide-react'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import { navigateTo } from '../../../utils/navigate.js'
import { useElementWidth } from '../../../hooks/useElementWidth.js'
import { useServerPagination } from '../../../hooks/useServerPagination.js'
import { PAGINATION_PRESETS } from '../../../hooks/paginationPresets.js'
import { readUrlParam, useUrlQuerySync } from '../../../hooks/useUrlQuerySync.js'
import PaginationBar from '../../ui/PaginationBar.jsx'
import SegmentedControl from '../../ui/SegmentedControl.jsx'
import StatusBlock from '../../ui/StatusBlock.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/shadcn/card'
import { Skeleton } from '@/components/shadcn/skeleton'
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { cn } from '@/lib/utils'
import {
  KIND_TONE_CLASS, LC_DOMAIN_KEY, LC_KINDS, LC_KIND_KEY, LC_MAX_DAYS, LC_TABLE_MIN_PX, NOTIFY_TONE_CLASS, changeTime, kindOf,
  levelText, levelTone, normalizeDomain, normalizeKind, notifyView, parseList, teamsText,
} from './levelChangesModel.js'

const PAGE_MIN = PAGINATION_PRESETS.panel.sizeOptions[0]
const TAB_PARAMS_EVENT = 'sm:tab-params'

/**
 * "Seviye değişiklikleri" kartı (2026-12-24) — Kuantum Geçişi sayfası. Kuantum seviyesi kötüleşen / düzelen her
 * sertifikanın kaydı: alan adı, takım, önceki → yeni seviye, zaman (İstanbul), tür ve bildirimin gerçekten kime gittiği.
 * Alarm türü DEĞİLDİR (Alarm Geçmişi'nde görünmez); bu kart ve Aktivite akışı geçmişin yeridir.
 *
 * <p>Sunucu sayfalı (`useServerPagination`), tür süzgeci (`pqp_lck`), alan adı süzgeci (`pqp_lcd` — sertifika penceresinin
 * "Geçmişi gör" bağlantısı; sekme açıkken `sm:tab-params` olayıyla da gelir). Durumlar: yükleniyor / hazır / okunamadı
 * (+ yeniden dene; "değişiklik yok" DEĞİL) / yetki yok / eski sunucu ("bu sürümde yok"). Alan adı süzgeci varken kapsam
 * `all` istenir — sunucu izin vermiyorsa kendi kapsamına düşer.
 *
 * <p>Test kancaları: `pqp-level-changes` (+ `data-state`, `data-layout`), `pqp-lc-row` (+ `data-kind`, `data-notify`),
 * `pqp-lc-domain`, `pqp-lc-kind`, `pqp-lc-notify`, `pqp-lc-team-notify`, `pqp-lc-filter`, `pqp-lc-domain-filter`,
 * `pqp-lc-clear-domain`, `pqp-lc-retry`, `pqp-lc-truncated`.
 */
function LevelChangesCard({ scope = 'mine', lang }) {
  const t = useT()
  const [kind, setKind] = useState(() => normalizeKind(readUrlParam(LC_KIND_KEY)))
  const [domain, setDomain] = useState(() => normalizeDomain(readUrlParam(LC_DOMAIN_KEY)))
  const [state, setState] = useState('loading')   // loading | ok | failed | unsupported | forbidden
  const [rows, setRows] = useState([])
  const [truncated, setTruncated] = useState(false)
  const [refreshing, setRefreshing] = useState(false)
  const [nonce, setNonce] = useState(0)
  const seq = useRef(0)
  const ctrl = useRef(null)
  const cardRef = useRef(null)
  const scrollWanted = useRef(normalizeDomain(readUrlParam(LC_DOMAIN_KEY)) !== '')
  const [widthRef, width] = useElementWidth()
  useUrlQuerySync({ [LC_DOMAIN_KEY]: domain || null, [LC_KIND_KEY]: kind === 'all' ? null : kind }, { debounceMs: 0 })
  const effectiveScope = domain ? 'all' : scope
  const sp = useServerPagination({ listKey: 'pqp-level-changes', preset: 'panel', resetDeps: [effectiveScope, kind, domain] })
  const { apiPage, pageSize, bind } = sp
  // Süzgeç / kapsam değişince öbür süzgecin satırları yeni başlık altında gösterilmez: aynı render'da "yükleniyor"
  const filterKey = `${effectiveScope}|${kind}|${domain}`
  const [seenKey, setSeenKey] = useState(filterKey)
  if (seenKey !== filterKey) {
    setSeenKey(filterKey)
    setState('loading')
  }

  // Sekme AÇIKKEN gelen derin bağlantı (sertifika penceresi → "Geçmişi gör"): App paramları adrese yazıp olay yollar
  useEffect(() => {
    const on = (e) => {
      const d = e?.detail
      if (!d || typeof d[LC_DOMAIN_KEY] !== 'string') return
      const next = normalizeDomain(d[LC_DOMAIN_KEY])
      if (!next) return
      scrollWanted.current = true
      setDomain(next)
      setKind('all')
      setNonce((n) => n + 1)
    }
    window.addEventListener(TAB_PARAMS_EVENT, on)
    return () => window.removeEventListener(TAB_PARAMS_EVENT, on)
  }, [])

  // İstemci bu ucu tanımıyorsa (kısmi test sahtesi) kart hiç çizilmez
  const supported = typeof api?.pqc?.levelChanges === 'function'

  useEffect(() => {
    if (!supported) return undefined
    const my = ++seq.current
    ctrl.current?.abort()
    const ac = new AbortController()
    ctrl.current = ac
    setRefreshing(true)
    let alive = true
    ;(async () => {
      let res
      try {
        res = await api.pqc.levelChanges({
          scope: effectiveScope, domain: domain || null, kind, days: domain ? LC_MAX_DAYS : null, page: apiPage, size: pageSize,
        },
          { signal: ac.signal })
      } catch {
        res = { success: false, status: 0 }
      } finally {
        // Yalnız GÜNCEL okuma bayrağı indirir: yerine geçen yeni okuma sürerken bayrak açık kalır
        if (alive && my === seq.current) setRefreshing(false)
      }
      if (!alive || my !== seq.current) return
      ctrl.current = null
      const p = parseList(res)
      if (p.ok) {
        bind(res)
        setRows(p.rows)
        setTruncated(p.truncated)
        setState('ok')
        return
      }
      setState(p.kind)
    })()
    return () => { alive = false; ac.abort() }
  }, [effectiveScope, domain, kind, apiPage, pageSize, nonce, bind, supported])

  // Derin bağlantıyla gelindiyse kart görünür alana kaydırılır (ilk okuma bitince, bir kez)
  useEffect(() => {
    if (state === 'loading' || !scrollWanted.current) return
    scrollWanted.current = false
    cardRef.current?.scrollIntoView?.({ block: 'start', behavior: 'smooth' })
  }, [state])

  const retry = useCallback(() => { setState('loading'); setNonce((n) => n + 1) }, [])
  const refresh = useCallback(() => setNonce((n) => n + 1), [])
  const clearDomain = useCallback(() => setDomain(''), [])
  const openCert = useCallback((d) => navigateTo('dashboard', { domain: d, open: 'cert' }), [])

  const table = !width || width >= LC_TABLE_MIN_PX
  const now = Date.now()
  const kindOptions = LC_KINDS.map((k) => ({ value: k, label: t(`pqp.lc.kind.${k}`) }))
  const showBar = state === 'ok' && sp.total != null && sp.total > PAGE_MIN
  if (!supported) return null

  return (
    <Card ref={cardRef} data-slot="pqp-level-changes" data-state={state} className="min-w-0 scroll-mt-4">
      <CardHeader>
        <div className="flex min-w-0 flex-wrap items-start justify-between gap-2">
          <div className="flex min-w-0 flex-1 basis-64 flex-col gap-1">
            <CardTitle className="flex min-w-0 items-center gap-2 text-base">
              <History aria-hidden="true" className="size-4 shrink-0" />
              <span className="[overflow-wrap:anywhere]">{t('pqp.lc.title')}</span>
            </CardTitle>
            <CardDescription className="[overflow-wrap:anywhere]">{t('pqp.lc.desc')}</CardDescription>
          </div>
          <Button type="button" variant="outline" size="sm" data-slot="pqp-lc-refresh" aria-busy={refreshing || undefined}
            className="pointer-coarse:h-10" onClick={refresh}>
            <RefreshCw aria-hidden="true" className={cn(refreshing && 'animate-spin motion-reduce:animate-none')} />
            {t('pqp.refresh')}
          </Button>
        </div>
        <div className="flex min-w-0 flex-wrap items-center gap-2" data-slot="pqp-lc-filter">
          <SegmentedControl value={kind} onChange={(v) => setKind(normalizeKind(v))} ariaLabel={t('pqp.lc.kindLabel')}
            className="max-w-full flex-wrap" options={kindOptions} />
          {domain && (
            <span data-slot="pqp-lc-domain-filter"
              className="inline-flex min-w-0 max-w-full items-center gap-1 rounded-md border bg-muted px-2 py-0.5 text-xs">
              <span className="font-mono [overflow-wrap:anywhere]">{t('pqp.lc.domainFilter', domain)}</span>
              <Button type="button" variant="ghost" size="icon-xs" data-slot="pqp-lc-clear-domain"
                aria-label={t('pqp.lc.clearDomain')} className="shrink-0 pointer-coarse:size-10" onClick={clearDomain}>
                <X aria-hidden="true" />
              </Button>
            </span>
          )}
        </div>
      </CardHeader>
      <CardContent ref={widthRef} data-layout={table ? 'table' : 'cards'} className="flex min-w-0 flex-col gap-3">
        {state === 'loading' ? (
          <div className="grid gap-2" aria-busy="true" aria-label={t('pqp.lc.loading')} data-slot="pqp-lc-loading">
            <Skeleton className="h-10 w-full" /><Skeleton className="h-10 w-full" /><Skeleton className="h-10 w-full" />
          </div>
        ) : state === 'unsupported' ? (
          <StatusBlock tone="neutral" icon={History} title={t('pqp.lc.unsupportedTitle')} description={t('pqp.lc.unsupportedBody')} />
        ) : state === 'forbidden' ? (
          <StatusBlock tone="neutral" icon={History} title={t('pqp.lc.forbiddenTitle')} description={t('pqp.lc.forbiddenBody')} />
        ) : state === 'failed' ? (
          <StatusBlock tone="danger" icon={History} role="alert" title={t('pqp.lc.unreadTitle')} description={t('pqp.lc.unreadBody')}
            actions={<Button type="button" data-slot="pqp-lc-retry" className="pointer-coarse:h-10" onClick={retry}>{t('pqp.retry')}</Button>} />
        ) : rows.length === 0 ? (
          <p data-slot="pqp-lc-empty" className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">
            {domain ? t('pqp.lc.emptyDomain', LC_MAX_DAYS) : t(kind === 'all' ? 'pqp.lc.empty' : 'pqp.lc.emptyKind')}
          </p>
        ) : table ? (
          <Table className="table-fixed">
            <TableHeader>
              <TableRow>
                <TableHead className="w-[22%] whitespace-normal">{t('pqp.lc.colDomain')}</TableHead>
                <TableHead className="w-[22%] whitespace-normal">{t('pqp.lc.colTeam')}</TableHead>
                <TableHead className="w-[15%] whitespace-normal">{t('pqp.lc.colChange')}</TableHead>
                <TableHead className="w-[14%] whitespace-normal">{t('pqp.lc.colTime')}</TableHead>
                <TableHead className="w-[27%] whitespace-normal">{t('pqp.lc.colNotify')}</TableHead>
              </TableRow>
            </TableHeader>
            <TableBody>
              {rows.map((r) => (
                <TableRow key={r.id ?? `${r.domain}-${r.changed_at}`} data-slot="pqp-lc-row" data-kind={kindOf(r) || ''}
                  data-notify={notifyView(t, r.notify).code}>
                  <TableCell className="whitespace-normal align-top">
                    <DomainButton domain={r.domain} onOpen={openCert} t={t} />
                  </TableCell>
                  <TableCell className="whitespace-normal align-top text-sm [overflow-wrap:anywhere]">{teamsText(t, r)}</TableCell>
                  <TableCell className="whitespace-normal align-top"><ChangeCell r={r} t={t} /></TableCell>
                  <TableCell className="whitespace-normal align-top"><TimeCell r={r} t={t} lang={lang} now={now} /></TableCell>
                  <TableCell className="whitespace-normal align-top"><NotifyCell notify={r.notify} t={t} /></TableCell>
                </TableRow>
              ))}
            </TableBody>
          </Table>
        ) : (
          <ul className="m-0 flex list-none flex-col gap-2 p-0">
            {rows.map((r) => (
              <li key={r.id ?? `${r.domain}-${r.changed_at}`} data-slot="pqp-lc-row" data-kind={kindOf(r) || ''}
                data-notify={notifyView(t, r.notify).code}
                className="flex min-w-0 flex-col gap-2 rounded-lg border p-3">
                <DomainButton domain={r.domain} onOpen={openCert} t={t} />
                <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{teamsText(t, r)}</span>
                <ChangeCell r={r} t={t} />
                <TimeCell r={r} t={t} lang={lang} now={now} />
                <NotifyCell notify={r.notify} t={t} />
              </li>
            ))}
          </ul>
        )}
        {state === 'ok' && truncated && (
          <p data-slot="pqp-lc-truncated" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('pqp.lc.truncated')}</p>
        )}
        {showBar && <PaginationBar {...sp.bar} />}
      </CardContent>
    </Card>
  )
}

function DomainButton({ domain, onOpen, t }) {
  if (!domain) return <span className="text-sm text-muted-foreground">—</span>
  return (
    <Button type="button" variant="link" data-slot="pqp-lc-domain" aria-label={t('pqp.lc.openCert', domain)}
      className="h-auto min-h-9 min-w-0 max-w-full shrink justify-start whitespace-normal p-0 text-left font-mono text-sm [overflow-wrap:anywhere] pointer-coarse:min-h-10"
      onClick={() => onOpen(domain)}>
      {domain}
    </Button>
  )
}

function LevelBadge({ level, t }) {
  return (
    <Badge variant="outline" data-slot="pqp-lc-level" data-level={level || ''}
      className={cn('h-auto overflow-visible rounded-md whitespace-normal', levelTone(level))}>
      {levelText(t, level)}
    </Badge>
  )
}

function ChangeCell({ r, t }) {
  const k = kindOf(r)
  return (
    <div className="flex min-w-0 flex-col gap-1.5">
      <span className="flex min-w-0 flex-wrap items-center gap-1" data-slot="pqp-lc-levels">
        <LevelBadge level={r.from_level} t={t} />
        <ArrowRight aria-hidden="true" className="size-3.5 shrink-0 text-muted-foreground" />
        <span className="sr-only">{t('pqp.lc.toSr')}</span>
        <LevelBadge level={r.to_level} t={t} />
      </span>
      {k && (
        <Badge variant="outline" data-slot="pqp-lc-kind" data-kind={k}
          className={cn('h-auto w-fit overflow-visible rounded-md whitespace-normal', KIND_TONE_CLASS[k])}>
          {t(k === 'REGRESS' ? 'pqp.lc.kindRegress' : 'pqp.lc.kindImprove')}
        </Badge>
      )}
    </div>
  )
}

function TimeCell({ r, t, lang, now }) {
  const { ago, abs } = changeTime(t, r.changed_at, lang, now)
  if (!ago && !abs) return <span className="text-sm text-muted-foreground">—</span>
  return (
    <span className="flex min-w-0 flex-col text-sm" data-slot="pqp-lc-time">
      {ago && <span>{ago}</span>}
      {abs && <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{abs}</span>}
    </span>
  )
}

function NotifyCell({ notify, t }) {
  const v = notifyView(t, notify)
  return (
    <div className="flex min-w-0 flex-col gap-1">
      <Badge variant="outline" data-slot="pqp-lc-notify" data-code={v.code} data-tone={v.tone}
        className={cn('h-auto w-fit max-w-full overflow-visible rounded-md text-left whitespace-normal', NOTIFY_TONE_CLASS[v.tone])}>
        {v.text}
      </Badge>
      {v.teams.map((tm) => (
        <span key={tm.key} data-slot="pqp-lc-team-notify" className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
          <span className="font-medium text-foreground">{tm.name}:</span> {tm.text}
        </span>
      ))}
    </div>
  )
}

export default memo(LevelChangesCard)
