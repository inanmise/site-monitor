import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { ExternalLink, MonitorSmartphone, Search } from 'lucide-react'
import { api } from '../../../api/client'
import { useLanguage, useT } from '../../../i18n/index.jsx'
import { navigateTo } from '../../../utils/navigate.js'
import { useElementWidth } from '../../../hooks/useElementWidth.js'
import PageHeader from '../../ui/PageHeader.jsx'
import StatusBlock from '../../ui/StatusBlock.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/shadcn/card'
import { Input } from '@/components/shadcn/input'
import { Label } from '@/components/shadcn/label'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { Skeleton } from '@/components/shadcn/skeleton'
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { cn } from '@/lib/utils'
import { CATEGORIES, CLIENT_CATALOG, COMPILED_AT, filterCatalog } from './clientCompatCatalog.js'

/** Katalog tablosu ancak kapsayıcı bu genişlikteyse; altında kartlar (jsdom genişliği 0 → tablo). */
export const COMPAT_TABLE_MIN_PX = 760

const SUPPORT_TONE = {
  current: 'border-primary/30 bg-primary/5',
  version: 'border-warning/40 bg-warning/10 text-warning',
  library: 'border-border text-muted-foreground',
  os: 'border-border text-muted-foreground',
  rare: 'border-warning/40 bg-warning/10 text-warning',
  none: 'border-destructive/40 bg-destructive/10 text-destructive',
}
const HELLO_TONE = {
  sends: 'border-primary/30 bg-primary/5',
  depends: 'border-border text-muted-foreground',
  drops: 'border-destructive/40 bg-destructive/10 text-destructive',
  not_client: 'border-border text-muted-foreground',
}

function dayText(iso, lang) {
  const [y, m, d] = String(iso).split('-').map(Number)
  if (!y || !m || !d) return iso
  return new Date(Date.UTC(y, m - 1, d)).toLocaleDateString(lang === 'en' ? 'en-GB' : 'tr-TR',
    { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' })
}

/**
 * Kuantum geçişi paket G2 — eski istemci uyumluluğu (2026-12-12): istemci aileleri katalogu (saf veri, emin olunmayan
 * sürüm yazılmaz) + envanterde büyük ClientHello'yu düşüren yollar (paket F4 sondası). Bilinmeyen hiçbir yerde yeşil değil.
 */
export default function PqcCompatView({ switcher = null }) {
  const t = useT()
  const { lang } = useLanguage()
  const L = lang === 'en' ? 'en' : 'tr'
  const [q, setQ] = useState('')
  const [category, setCategory] = useState('all')
  const entries = useMemo(() => filterCatalog(CLIENT_CATALOG, { q, category }), [q, category])

  return (
    <div data-slot="pqcc-page" className="@container/pqcc flex min-w-0 flex-col gap-4">
      <PageHeader icon={MonitorSmartphone} title={t('pqcc.title')} description={t('pqcc.desc')} />
      {switcher}
      <HelloImpact t={t} />
      <Card data-slot="pqcc-catalog">
        <CardHeader>
          <CardTitle>{t('pqcc.catalogTitle')}</CardTitle>
          <CardDescription data-slot="pqcc-compiled">{t('pqcc.compiled', dayText(COMPILED_AT, lang))}</CardDescription>
        </CardHeader>
        <CardContent className="flex flex-col gap-3">
          <p className="m-0 text-sm text-muted-foreground" data-slot="pqcc-rule">{t('pqcc.rule')}</p>
          <div className="flex flex-wrap items-end gap-2">
            <div className="flex min-w-0 flex-1 basis-56 flex-col gap-1">
              <Label htmlFor="pqcc-q">{t('pqcc.search')}</Label>
              <div className="relative">
                <Search aria-hidden="true" className="pointer-events-none absolute start-2.5 top-1/2 size-4 -translate-y-1/2 text-muted-foreground" />
                <Input id="pqcc-q" value={q} onChange={(e) => setQ(e.target.value)} className="ps-8 pointer-coarse:h-10"
                  placeholder={t('pqcc.searchPh')} data-slot="pqcc-search" data-page-search spellCheck={false} />
              </div>
            </div>
            <div className="flex min-w-0 flex-col gap-1">
              <Label htmlFor="pqcc-cat">{t('pqcc.category')}</Label>
              <NativeSelect id="pqcc-cat" value={category} onChange={(e) => setCategory(e.target.value)} data-slot="pqcc-category">
                <NativeSelectOption value="all">{t('pqcc.cat.all')}</NativeSelectOption>
                {CATEGORIES.map((c) => <NativeSelectOption key={c} value={c}>{t(`pqcc.cat.${c}`)}</NativeSelectOption>)}
              </NativeSelect>
            </div>
            <p className="m-0 text-sm text-muted-foreground" aria-live="polite" data-slot="pqcc-count">
              {t('pqcc.count', entries.length, CLIENT_CATALOG.length)}
            </p>
          </div>
          {entries.length === 0
            ? <div data-slot="pqcc-no-match"><StatusBlock tone="neutral" icon={Search} title={t('pqcc.noMatch')}
                actions={<Button variant="outline" onClick={() => { setQ(''); setCategory('all') }}>{t('pqv.clear')}</Button>} /></div>
            : <CatalogList entries={entries} L={L} t={t} />}
        </CardContent>
      </Card>
    </div>
  )
}

function SupportBadge({ code, t, kind = 'st' }) {
  const tone = kind === 'hello' ? HELLO_TONE[code] : SUPPORT_TONE[code]
  return (
    <Badge variant="outline" data-code={code} className={cn('w-fit rounded-md whitespace-normal text-start', tone)}>
      {t(`pqcc.${kind}.${code}`)}
    </Badge>
  )
}

/** Kaynak bağlantıları (sürüm / tarih anan girdilerde zorunlu — katalog kapısı); yeni sekmede açılır. */
function Sources({ entry, t }) {
  if (!Array.isArray(entry.sources) || entry.sources.length === 0) return null
  return (
    <span data-slot="pqcc-sources" className="mt-1 flex flex-wrap gap-x-3 gap-y-1 text-xs">
      <span className="text-muted-foreground">{t('pqcc.sources')}:</span>
      {entry.sources.map((url, i) => (
        <a key={url} href={url} target="_blank" rel="noopener noreferrer" data-slot="pqcc-source"
          className="inline-flex items-center gap-1 underline underline-offset-2 [overflow-wrap:anywhere] pointer-coarse:min-h-10">
          {t('pqcc.sourceN', i + 1)}<ExternalLink aria-hidden="true" className="size-3" />
        </a>
      ))}
    </span>
  )
}

function CatalogList({ entries, L, t }) {
  const [ref, width] = useElementWidth()
  const table = width === 0 || width >= COMPAT_TABLE_MIN_PX
  return (
    <div ref={ref} className="min-w-0" data-slot="pqcc-list">
      {table ? (
        <Table data-slot="pqcc-table" className="table-fixed">
          <TableHeader>
            <TableRow>
              <TableHead className="w-[24%] whitespace-normal">{t('pqcc.col.client')}</TableHead>
              <TableHead className="w-[14%] whitespace-normal">{t('pqcc.col.tls13')}</TableHead>
              <TableHead className="w-[14%] whitespace-normal">{t('pqcc.col.pq')}</TableHead>
              <TableHead className="w-[14%] whitespace-normal">{t('pqcc.col.hello')}</TableHead>
              <TableHead className="w-[34%] whitespace-normal">{t('pqcc.col.note')}</TableHead>
            </TableRow>
          </TableHeader>
          <TableBody>
            {entries.map((e) => (
              <TableRow key={e.id} data-slot="pqcc-row" data-id={e.id}>
                <TableCell className="whitespace-normal align-top">
                  <span className="font-medium [overflow-wrap:anywhere]">{e.name[L]}</span>
                  <span className="block text-xs text-muted-foreground">{t(`pqcc.cat.${e.category}`)}</span>
                </TableCell>
                <TableCell className="whitespace-normal align-top"><SupportBadge code={e.tls13} t={t} /></TableCell>
                <TableCell className="whitespace-normal align-top"><SupportBadge code={e.pq} t={t} /></TableCell>
                <TableCell className="whitespace-normal align-top"><SupportBadge code={e.hello} t={t} kind="hello" /></TableCell>
                <TableCell className="whitespace-normal align-top text-sm [overflow-wrap:anywhere]">{e.note[L]}<Sources entry={e} t={t} /></TableCell>
              </TableRow>
            ))}
          </TableBody>
        </Table>
      ) : (
        <ul className="m-0 grid list-none gap-2 p-0" data-slot="pqcc-cards">
          {entries.map((e) => (
            <li key={e.id} data-slot="pqcc-card" data-id={e.id} className="flex min-w-0 flex-col gap-2 rounded-lg border bg-card p-3">
              <div>
                <span className="font-medium [overflow-wrap:anywhere]">{e.name[L]}</span>
                <span className="block text-xs text-muted-foreground">{t(`pqcc.cat.${e.category}`)}</span>
              </div>
              <dl className="m-0 grid grid-cols-1 gap-2 text-sm">
                <div className="flex flex-col gap-1"><dt className="text-xs text-muted-foreground">{t('pqcc.col.tls13')}</dt><dd className="m-0"><SupportBadge code={e.tls13} t={t} /></dd></div>
                <div className="flex flex-col gap-1"><dt className="text-xs text-muted-foreground">{t('pqcc.col.pq')}</dt><dd className="m-0"><SupportBadge code={e.pq} t={t} /></dd></div>
                <div className="flex flex-col gap-1"><dt className="text-xs text-muted-foreground">{t('pqcc.col.hello')}</dt><dd className="m-0"><SupportBadge code={e.hello} t={t} kind="hello" /></dd></div>
              </dl>
              <p className="m-0 text-sm [overflow-wrap:anywhere]">{e.note[L]}</p>
              <Sources entry={e} t={t} />
            </li>
          ))}
        </ul>
      )}
    </div>
  )
}

/** Envanterdeki etkisi: büyük ClientHello'yu düşüren yollar (Kuantum Geçişi özetinin `hello_compat` bloğu). */
function HelloImpact({ t }) {
  const [state, setState] = useState('loading')   // loading | ok | failed | unsupported | forbidden
  const [h, setH] = useState(null)
  const seq = useRef(0)
  const ctrl = useRef(null)
  // Paket H (2026-12-24): istemci HTTP durumunu taşır (403 → erişim yok, 404 / 405 → bu sürümde yok), açık zaman aşımı
  // (api.pqc.overview), iptal edilebilir — kart kapanınca bekleyen okuma bırakılır.
  const load = useCallback(async () => {
    const my = ++seq.current
    ctrl.current?.abort()
    const ac = new AbortController()
    ctrl.current = ac
    let res
    try { res = await api.pqc.overview({ scope: 'mine' }, { signal: ac.signal }) } catch { res = null }
    if (my !== seq.current) return
    ctrl.current = null
    if (res?.success && res.data) {
      if (res.data.hello_compat && typeof res.data.hello_compat === 'object') { setH(res.data.hello_compat); setState('ok') }
      else setState('unsupported')
      return
    }
    const status = Number(res?.status ?? res?.errorInfo?.status)
    if (status === 403) setState('forbidden')
    else if (status === 404 || status === 405) setState('unsupported')
    else setState('failed')
  }, [])
  useEffect(() => {
    load()
    return () => { seq.current++; ctrl.current?.abort() }
  }, [load])

  let body
  if (state === 'loading') body = <Skeleton className="h-16 w-full" />
  else if (state === 'failed') {
    body = (
      <div role="alert" data-slot="pqcc-impact-failed" className="flex flex-wrap items-center gap-2 text-sm text-destructive">
        {t('pqcc.impactFailed')}
        <Button variant="outline" size="sm" className="pointer-coarse:h-10" onClick={() => { setState('loading'); load() }}>{t('pqp.retry')}</Button>
      </div>
    )
  } else if (state === 'unsupported') body = <p className="m-0 text-sm text-muted-foreground" data-slot="pqcc-impact-unsupported">{t('pqcc.impactUnsupported')}</p>
  else if (state === 'forbidden') body = <p className="m-0 text-sm text-muted-foreground" data-slot="pqcc-impact-forbidden">{t('pqcc.impactForbidden')}</p>
  else {
    const failed = Number(h.failed) || 0
    const unknown = (Number(h.unknown) || 0) + (Number(h.not_asked) || 0)
    const rows = Array.isArray(h.failed_domains) ? h.failed_domains : []
    body = (
      <div className="flex flex-col gap-3" data-slot="pqcc-impact" data-failed={failed}>
        <div className="grid grid-cols-1 gap-2 @md/pqcc:grid-cols-3">
          <Tile slot="failed" label={t('pqcc.tile.dropped')} value={failed} tone={failed > 0 ? 'border-destructive/40 bg-destructive/10 text-destructive' : ''} />
          <Tile slot="ok" label={t('pqcc.tile.ok')} value={Number(h.ok) || 0} tone="" />
          <Tile slot="unknown" label={t('pqcc.tile.unknown')} value={unknown} tone="" />
        </div>
        {failed > 0 ? (
          <>
            <p className="m-0 text-sm" data-slot="pqcc-impact-sentence">{t('pqcc.impactSentence', failed)}</p>
            <ul className="m-0 flex list-none flex-col gap-1 p-0" data-slot="pqcc-impact-list">
              {rows.map((r) => (
                <li key={`${r.domain}:${r.port}`} className="min-w-0">
                  <Button variant="link" className="h-auto min-h-10 justify-start whitespace-normal p-0 text-start [overflow-wrap:anywhere]"
                    data-slot="pqcc-impact-domain"
                    onClick={() => navigateTo('dashboard', { domain: r.domain, open: 'cert' })}>
                    <ExternalLink aria-hidden="true" />
                    {r.domain}{Number(r.port) && Number(r.port) !== 443 ? `:${r.port}` : ''}
                    {r.team_name ? <span className="text-muted-foreground"> · {r.team_name}</span> : null}
                  </Button>
                </li>
              ))}
            </ul>
            {Number(h.failed_more) > 0 && <p className="m-0 text-xs text-muted-foreground" data-slot="pqcc-impact-more">{t('pqcc.impactMore', Number(h.failed_more))}</p>}
          </>
        ) : (
          <p className="m-0 text-sm text-muted-foreground" data-slot="pqcc-impact-none">
            {unknown > 0 ? t('pqcc.impactNoneUnknown', unknown) : t('pqcc.impactNone')}
          </p>
        )}
      </div>
    )
  }
  return (
    <Card data-slot="pqcc-impact-card" data-state={state}>
      <CardHeader>
        <CardTitle>{t('pqcc.impactTitle')}</CardTitle>
        <CardDescription>{t('pqcc.impactDesc')}</CardDescription>
      </CardHeader>
      <CardContent>{body}</CardContent>
    </Card>
  )
}

function Tile({ slot, label, value, tone }) {
  return (
    <div data-slot="pqcc-tile" data-key={slot} className={cn('rounded-lg border p-3', tone)}>
      <div className="text-xs [overflow-wrap:anywhere]">{label}</div>
      <div className="text-2xl font-semibold tabular-nums">{value}</div>
    </div>
  )
}
