import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Copy, Handshake, Mail, Pencil, RefreshCw, Search } from 'lucide-react'
import { api } from '../../../api/client'
import { useLanguage, useT } from '../../../i18n/index.jsx'
import { useElementWidth } from '../../../hooks/useElementWidth.js'
import { useToast } from '../../ui/Toast.jsx'
import ModalShell from '../../ui/ModalShell.jsx'
import PageHeader from '../../ui/PageHeader.jsx'
import StatusBlock from '../../ui/StatusBlock.jsx'
import SegmentedControl from '../../ui/SegmentedControl.jsx'
import TeamScopeSwitch, { normalizeScope } from '../../ui/TeamScopeSwitch.jsx'
import { copyText } from '../../../utils/copyText.js'
import { isUnsureResult } from '../../../utils/unsureResult.js'
import { usePagination } from '../../../hooks/usePagination.js'
import PaginationBar from '../../ui/PaginationBar.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Label } from '@/components/shadcn/label'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { Skeleton } from '@/components/shadcn/skeleton'
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { Textarea } from '@/components/shadcn/textarea'
import { cn } from '@/lib/utils'
import { PQC_LEVELS, PQC_TONE } from '../pqcModel.js'
import { isUnsupported } from '../bulk/pqcBulkModel.js'
import {
  VENDOR_FILTERS, VENDOR_LIMITS, VENDOR_STATUSES, VENDOR_TABLE_MIN_PX, filterVendors, isOverdue, mailtoHref, statusOf,
  statusTone, tileCounts, vendorFieldProblems, vendorForm, vendorLetter, vendorSaveBody,
} from './pqcVendorModel.js'

const TONE = {
  success: 'border-success/40 bg-success/10 text-success',
  warning: 'border-warning/40 bg-warning/10 text-warning',
  info: 'border-primary/30 bg-primary/5 text-foreground',
  neutral: 'border-border text-muted-foreground',
}

/**
 * Kuantum geçişi paket G2 — tedarikçi / dış taraf takibi (2026-12-12). Envanterde "dış taraf" işaretli ve CRITICAL /
 * RISK seviyesindeki kayıtlar; her kayda bir talep (durum, tedarikçi, iletişim, son temas, beklenen gün, not) ve hazır
 * talep mektubu (TR / EN, istemcide üretilir — sunucu posta göndermez). Bilinmeyen hiçbir yerde yeşil değil.
 */
export default function PqcVendorsView({ switcher = null }) {
  const t = useT()
  const [scope, setScope] = useState('mine')
  const [state, setState] = useState('loading')   // loading | ok | failed | forbidden | unsupported
  const [data, setData] = useState(null)
  const [dataScope, setDataScope] = useState(null) // gösterilen verinin kapsamı
  const [canAll, setCanAll] = useState(false)      // son başarılı yanıtın visible_to_all değeri
  const [problem, setProblem] = useState(null)     // veri varken başarısız okuma: { scope }
  const [busy, setBusy] = useState(false)
  const [filter, setFilter] = useState('all')
  const [q, setQ] = useState('')
  const [editing, setEditing] = useState(null)     // inventory_id
  const [letterFor, setLetterFor] = useState(null) // inventory_id
  const seq = useRef(0)
  const ctrl = useRef(null)
  const scopeRef = useRef('mine')
  const dataScopeRef = useRef(null)

  // Okuma (paket H, 2026-12-24): yalnız açıkça çağrılır (ilk açılış, kapsam değişimi, yenile) — kapsam durumuna bağlı
  // bir etki yoktur, sunucu kapsamı düşürünce ikinci istek atılmaz. Başarısız kapsam değişiminde gösterilen veri ve
  // anahtar önceki görünümde kalır (başka kapsamın satırları yanlış etiketle gösterilmez) + üstte bant.
  const load = useCallback(async ({ sc } = {}) => {
    const target = normalizeScope(sc ?? scopeRef.current)
    const my = ++seq.current
    ctrl.current?.abort()
    const ac = new AbortController()
    ctrl.current = ac
    setBusy(true)
    let res
    try {
      res = await api.pqc.vendorList({ scope: target }, { signal: ac.signal })
    } catch {
      res = null
    } finally {
      // Yalnız son istek bayrağı kapatır; daha yeni bir okuma sürerken düğme meşgul kalır.
      if (my === seq.current) setBusy(false)
    }
    if (my !== seq.current) return null
    ctrl.current = null
    if (res?.success && Array.isArray(res.data?.items)) {
      const got = res.data.scope ? normalizeScope(res.data.scope) : target
      scopeRef.current = got
      dataScopeRef.current = got
      setScope(got)
      setDataScope(got)
      setData(res.data)
      setCanAll(res.data.visible_to_all === true)
      setProblem(null)
      setState('ok')
      return res.data
    }
    if (isUnsupported(res)) { setState('unsupported'); return null }
    const status = Number(res?.errorInfo?.status ?? res?.status)
    if (status === 403) { setState('forbidden'); return null }
    if (dataScopeRef.current != null) {
      scopeRef.current = dataScopeRef.current
      setScope(dataScopeRef.current)
      setProblem({ scope: target })
      return null
    }
    setState('failed')
    return null
  }, [])

  useEffect(() => {
    load()
    return () => { seq.current++; ctrl.current?.abort() }
  }, [load])

  const changeScope = useCallback((v) => {
    const n = normalizeScope(v)
    if (n === scopeRef.current && n === dataScopeRef.current) return
    scopeRef.current = n
    setScope(n)
    setProblem(null)
    load({ sc: n })
  }, [load])

  const retryProblem = () => {
    const target = problem?.scope ?? scopeRef.current
    scopeRef.current = target
    setScope(target)
    setProblem(null)
    load({ sc: target })
  }

  const today = data?.today || null
  const items = useMemo(() => data?.items || [], [data])
  // Kutucuklar sunucunun `counts` alanından (tüm kayıtlar; liste en çok 1000 satır taşır), yoksa istemci sayımı
  const counts = useMemo(() => tileCounts(data, items, today), [data, items, today])
  const shown = useMemo(() => filterVendors(items, { filter, q, today }), [items, filter, q, today])
  const editItem = editing == null ? null : items.find((it) => it.inventory_id === editing) || null
  const letterItem = letterFor == null ? null : items.find((it) => it.inventory_id === letterFor) || null
  const switching = busy && dataScope != null && scope !== dataScope

  const header = (
    <PageHeader icon={Handshake} title={t('pqv.title')} description={t('pqv.desc')}
      actions={<>
        <TeamScopeSwitch value={scope} onChange={changeScope} visible={canAll} />
        <Button variant="outline" data-slot="pqv-refresh" onClick={() => load()}><RefreshCw aria-hidden="true" />{t('pqp.refresh')}</Button>
      </>} />
  )
  if (state === 'unsupported') {
    return <div data-slot="pqv-page">{header}{switcher}<div data-slot="pqv-unsupported"><StatusBlock tone="neutral" icon={Handshake}
      title={t('pqb.unsupportedTitle')} description={t('pqb.unsupportedBody')} /></div></div>
  }
  if (state === 'forbidden') {
    return <div data-slot="pqv-page">{header}{switcher}<StatusBlock tone="neutral" icon={Handshake}
      title={t('pqp.forbiddenTitle')} description={t('pqp.forbiddenBody')} /></div>
  }
  if (state === 'failed') {
    return <div data-slot="pqv-page">{header}{switcher}<div data-slot="pqv-failed"><StatusBlock tone="danger" icon={Handshake} role="alert"
      title={t('pqv.failedTitle')} description={t('pqv.failedBody')}
      actions={<Button data-slot="pqv-retry" onClick={() => { setState('loading'); load() }}>{t('pqp.retry')}</Button>} /></div></div>
  }
  if (state === 'loading' || !data || switching) {
    return <div data-slot="pqv-page" data-state="loading">{header}{switcher}<Skeleton className="h-48 w-full" /></div>
  }
  const stale = problem != null && problem.scope === dataScope

  return (
    <div data-slot="pqv-page" data-state="ok" className="@container/pqv flex min-w-0 flex-col gap-4">
      {header}{switcher}
      {problem != null && (
        <div role="status" data-slot={stale ? 'pqv-stale' : 'pqv-scope-failed'}
          className="flex min-w-0 flex-wrap items-center gap-x-3 gap-y-2 rounded-lg border border-warning/40 bg-warning/10 px-3 py-2 text-sm text-warning">
          <span className="min-w-0 flex-1 basis-64 [overflow-wrap:anywhere]">
            {stale ? t('pqp.staleNote')
              : t('pqp.scopeFailed', t(problem.scope === 'all' ? 'scope.all' : 'scope.mine'), t(dataScope === 'all' ? 'scope.all' : 'scope.mine'))}
          </span>
          <Button type="button" variant="outline" size="sm" className="pointer-coarse:h-10" data-slot="pqv-problem-retry"
            onClick={retryProblem}>
            {t('pqp.retry')}
          </Button>
        </div>
      )}
      <p className="m-0 text-sm text-muted-foreground" data-slot="pqv-how">{t('pqv.how')}</p>
      {data.truncated === true && (
        <p role="status" data-slot="pqv-truncated" className="m-0 rounded-lg border border-warning/40 bg-warning/10 px-3 py-2 text-sm text-warning">
          {t('pqv.truncated', items.length)}
        </p>
      )}
      <Tiles counts={counts} filter={filter} onFilter={setFilter} t={t} />
      <div className="flex flex-wrap items-end gap-2">
        <div className="flex min-w-0 flex-col gap-1">
          <Label htmlFor="pqv-filter">{t('pqv.filter')}</Label>
          <NativeSelect id="pqv-filter" value={filter} onChange={(e) => setFilter(e.target.value)} data-slot="pqv-filter">
            {VENDOR_FILTERS.map((f) => <NativeSelectOption key={f} value={f}>{t(`pqv.filter.${f}`)}</NativeSelectOption>)}
          </NativeSelect>
        </div>
        <div className="relative flex min-w-0 flex-1 basis-56 flex-col gap-1">
          <Label htmlFor="pqv-q">{t('pqv.search')}</Label>
          <div className="relative">
            <Search aria-hidden="true" className="pointer-events-none absolute start-2.5 top-1/2 size-4 -translate-y-1/2 text-muted-foreground" />
            <Input id="pqv-q" value={q} onChange={(e) => setQ(e.target.value)} className="ps-8 pointer-coarse:h-10"
              placeholder={t('pqv.searchPh')} data-slot="pqv-search" data-page-search spellCheck={false} />
          </div>
        </div>
        <p className="m-0 text-sm text-muted-foreground" aria-live="polite" data-slot="pqv-count">
          {data.truncated === true ? t('pqv.countTruncated', shown.length, items.length) : t('pqv.count', shown.length, items.length)}
        </p>
      </div>
      {items.length === 0 ? (
        <div data-slot="pqv-empty"><StatusBlock tone="neutral" icon={Handshake} title={t('pqv.emptyTitle')}
          description={t('pqv.emptyBody', data.external_total ?? 0)} /></div>
      ) : shown.length === 0 ? (
        <div data-slot="pqv-no-match"><StatusBlock tone="neutral" icon={Search} title={t('pqv.noMatch')}
          actions={<Button variant="outline" onClick={() => { setFilter('all'); setQ('') }}>{t('pqv.clear')}</Button>} /></div>
      ) : (
        <VendorList items={shown} today={today} t={t} onEdit={setEditing} onLetter={setLetterFor} resetKey={`${filter}|${q}|${dataScope}`} />
      )}
      {editItem && (
        <EditDialog key={`${editItem.inventory_id}:${editItem.request?.version ?? 0}`} item={editItem} today={today}
          onClose={() => setEditing(null)} onSaved={() => load()} reload={load} />
      )}
      {letterItem && <LetterDialog item={letterItem} onClose={() => setLetterFor(null)} />}
    </div>
  )
}

function Tiles({ counts, filter, onFilter, t }) {
  const tiles = [
    { key: 'all', label: t('pqv.tile.total'), value: counts.total, tone: '' },
    ...VENDOR_STATUSES.map((s) => ({
      key: s, label: t(`pqv.status.${s}`), value: counts.by_status[s],
      tone: counts.by_status[s] > 0 && (s === 'NO_RESPONSE' || s === 'NOT_CONTACTED') ? TONE.warning : '',
    })),
    { key: 'overdue', label: t('pqv.tile.overdue'), value: counts.overdue, tone: counts.overdue > 0 ? PQC_TONE.CRITICAL : '' },
    { key: 'resolved', label: t('pqv.tile.resolved'), value: counts.resolved, tone: counts.resolved > 0 ? TONE.success : '' },
  ]
  return (
    <div className="grid grid-cols-2 gap-2 @md/pqv:grid-cols-3 @3xl/pqv:grid-cols-9" data-slot="pqv-tiles">
      {tiles.map((x) => (
        <Button key={x.key} type="button" variant="outline" aria-pressed={filter === x.key}
          data-slot="pqv-tile" data-key={x.key} onClick={() => onFilter(filter === x.key ? 'all' : x.key)}
          className={cn('h-auto min-h-16 flex-col items-start justify-start gap-1 whitespace-normal p-3 text-start', x.tone,
            filter === x.key && 'ring-2 ring-ring')}>
          <span className="text-xs font-normal [overflow-wrap:anywhere]">{x.label}</span>
          <span className="text-2xl font-semibold tabular-nums" data-at-least={counts.atLeast ? 'true' : undefined}>
            {counts.atLeast ? t('pqv.tile.atLeast', x.value) : x.value}
          </span>
        </Button>
      ))}
    </div>
  )
}

function VendorList({ items, today, t, onEdit, onLetter, resetKey }) {
  const [ref, width] = useElementWidth()
  const table = width === 0 || width >= VENDOR_TABLE_MIN_PX
  // Liste en çok 1000 satır taşır: hepsini birden çizmek yerine sayfalanır (kutucuk sayımları ve süzgeçler tüm liste
  // üzerinde kalır). Süzgeç / arama / kapsam değişince sayfa 1'e döner.
  const pager = usePagination(items, { listKey: 'pqc-vendors', preset: 'panel', resetDeps: [resetKey] })
  const rows = pager.pageItems
  return (
    <div className="flex min-w-0 flex-col gap-2">
      <div ref={ref} className="min-w-0" data-slot="pqv-list">
        {table ? (
          <Table data-slot="pqv-table" className="table-fixed">
            <TableHeader>
              <TableRow>
                <TableHead className="w-[28%] whitespace-normal">{t('pqv.col.endpoint')}</TableHead>
                <TableHead className="w-[17%] whitespace-normal">{t('pqv.col.team')}</TableHead>
                <TableHead className="w-[15%] whitespace-normal">{t('pqv.col.level')}</TableHead>
                <TableHead className="w-[26%] whitespace-normal">{t('pqv.col.status')}</TableHead>
                <TableHead className="w-[14%] whitespace-normal"><span className="sr-only">{t('pqv.col.actions')}</span></TableHead>
              </TableRow>
            </TableHeader>
            <TableBody>
              {rows.map((it) => (
                <TableRow key={it.inventory_id} data-slot="pqv-row" data-status={statusOf(it)} data-level={it.level}>
                  <TableCell className="whitespace-normal align-top"><Endpoint it={it} /></TableCell>
                  <TableCell className="whitespace-normal align-top [overflow-wrap:anywhere]">{it.team_name || t('pqw.teamUnnamed')}</TableCell>
                  <TableCell className="whitespace-normal align-top"><Level it={it} t={t} /></TableCell>
                  <TableCell className="whitespace-normal align-top"><StatusCell it={it} today={today} t={t} /></TableCell>
                  <TableCell className="whitespace-normal align-top"><Actions it={it} t={t} onEdit={onEdit} onLetter={onLetter} /></TableCell>
                </TableRow>
              ))}
            </TableBody>
          </Table>
        ) : (
          <ul className="m-0 grid list-none gap-2 p-0 @xl/pqv:grid-cols-2" data-slot="pqv-cards">
            {rows.map((it) => (
              <li key={it.inventory_id} data-slot="pqv-card" data-status={statusOf(it)} data-level={it.level}
                className="flex min-w-0 flex-col gap-2 rounded-lg border bg-card p-3">
                <Endpoint it={it} />
                <div className="text-sm text-muted-foreground [overflow-wrap:anywhere]">{it.team_name || t('pqw.teamUnnamed')}</div>
                <Level it={it} t={t} />
                <StatusCell it={it} today={today} t={t} />
                <Actions it={it} t={t} onEdit={onEdit} onLetter={onLetter} />
              </li>
            ))}
          </ul>
        )}
      </div>
      <PaginationBar {...pager} />
    </div>
  )
}

function Endpoint({ it }) {
  const port = Number(it.port) || 443
  return (
    <div className="flex min-w-0 flex-col">
      <span className="font-medium [overflow-wrap:anywhere]" data-slot="pqv-domain">{it.domain}{port !== 443 ? `:${port}` : ''}</span>
      {it.issuer_cn && <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{it.issuer_cn}</span>}
    </div>
  )
}

function Level({ it, t }) {
  const level = PQC_LEVELS.includes(it.level) ? it.level : 'UNKNOWN'
  return (
    <div className="flex flex-col gap-1" data-slot="pqv-level" data-active={it.active_issue === true ? 'true' : it.active_issue === false ? 'false' : 'unknown'}>
      <Badge variant="outline" className={cn('w-fit rounded-md whitespace-normal', PQC_TONE[level])}>{t(`pqc.short.${level}`)}</Badge>
      {it.active_issue === false && <span className="text-xs text-muted-foreground" data-slot="pqv-resolved">{t('pqv.resolvedNote')}</span>}
    </div>
  )
}

function StatusCell({ it, today, t }) {
  const s = statusOf(it)
  const r = it.request
  const overdue = isOverdue(it, today)
  return (
    <div className="flex min-w-0 flex-col gap-1" data-slot="pqv-status" data-tone={statusTone(it, today)}>
      <div className="flex flex-wrap items-center gap-1">
        <Badge variant="outline" className={cn('w-fit rounded-md whitespace-normal', TONE[statusTone(it, today)])}>{t(`pqv.status.${s}`)}</Badge>
        {overdue && <Badge variant="outline" className={cn('w-fit rounded-md', TONE.warning)} data-slot="pqv-overdue">{t('pqv.overdue')}</Badge>}
        {s === 'DONE' && it.active_issue && <span className="text-xs text-warning" data-slot="pqv-done-unverified">{t('pqv.doneUnverified')}</span>}
      </div>
      {r?.vendor_name && <span className="text-sm [overflow-wrap:anywhere]" data-slot="pqv-vendor">{r.vendor_name}</span>}
      {r?.expected_date && <span className="text-xs text-muted-foreground">{t('pqv.expectedOn', r.expected_date)}</span>}
      {r?.updated_by_name && <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('pqv.updatedBy', r.updated_by_name)}</span>}
    </div>
  )
}

function Actions({ it, t, onEdit, onLetter }) {
  return (
    <div className="flex flex-wrap gap-1">
      {it.can_edit && (
        <Button variant="outline" size="sm" className="pointer-coarse:h-10" data-slot="pqv-edit"
          aria-label={t('pqv.editAria', it.domain)} onClick={() => onEdit(it.inventory_id)}>
          <Pencil aria-hidden="true" />{t('pqv.edit')}
        </Button>
      )}
      <Button variant="outline" size="sm" className="pointer-coarse:h-10" data-slot="pqv-letter"
        aria-label={t('pqv.letterAria', it.domain)} onClick={() => onLetter(it.inventory_id)}>
        <Mail aria-hidden="true" />{t('pqv.letter')}
      </Button>
    </div>
  )
}

function FieldError({ id, error }) {
  if (!error) return null
  return <p id={id} role="alert" className="m-0 text-sm text-destructive [overflow-wrap:anywhere]">{error}</p>
}

function EditDialog({ item, today, onClose, onSaved, reload }) {
  const t = useT()
  const toast = useToast()
  const [form, setForm] = useState(() => vendorForm(item))
  const [errors, setErrors] = useState({})
  const [busy, setBusy] = useState(false)
  const [conflict, setConflict] = useState(null)
  const set = (f, v) => { setForm((x) => ({ ...x, [f]: v })); setErrors((e) => ({ ...e, [f]: undefined })) }

  const save = async (e) => {
    e?.preventDefault()
    if (busy) return
    const probs = vendorFieldProblems(form, item, today)
    if (Object.keys(probs).length) {
      setErrors(Object.fromEntries(Object.entries(probs).map(([f, p]) => [f, t(p.key, p.arg)])))
      return
    }
    const body = vendorSaveBody(form, item)
    if (!body) { toast.info(t('pqv.nothingChanged')); onClose(); return }
    setBusy(true)
    let res
    try { res = await api.pqc.vendorSave(item.inventory_id, body) } catch { res = null } finally { setBusy(false) }
    if (res?.success) {
      toast.success(t('pqv.saved', item.domain))
      onSaved?.()
      onClose()
      return
    }
    // Yanıt gelmedi (zaman aşımı / ağ / ağ geçidi): kayıt sunucuda yazılmış olabilir. "Kaydedilemedi" denmez; pencere
    // kapanır, liste yeniden okunur ve sonucun bilinmediği söylenir (kör yeniden deneme yok).
    if (isUnsureResult(res)) {
      toast.error(t('pqv.saveUnsure', item.domain))
      onSaved?.()
      onClose()
      return
    }
    const code = res?.code ?? res?.errorInfo?.code
    if (code === 'CONCURRENT_MODIFICATION') {
      setConflict({ by: res?.updated_by || null, at: res?.updated_at || null })
      return
    }
    if (res?.field && ['status', ...Object.keys(VENDOR_LIMITS), 'last_contact_date', 'expected_date'].includes(res.field)) {
      setErrors({ [res.field]: res.error })
      return
    }
    toast.error(res?.error || t('pqv.saveFailed'))
  }

  const field = (f, label, input) => (
    <div className="flex min-w-0 flex-col gap-1" data-field={f}>
      <Label htmlFor={`pqv-f-${f}`}>{label}</Label>
      {input}
      <FieldError id={`pqv-f-${f}-err`} error={errors[f]} />
    </div>
  )
  const inputProps = (f) => ({
    id: `pqv-f-${f}`, value: form[f], onChange: (e) => set(f, e.target.value), 'data-slot': `pqv-f-${f}`,
    'aria-invalid': !!errors[f] || undefined, 'aria-describedby': errors[f] ? `pqv-f-${f}-err` : undefined,
  })

  return (
    <ModalShell open onClose={onClose} title={t('pqv.editTitle', item.domain)} icon={Pencil} size="md" busy={busy} scrollBody
      footer={<>
        <Button variant="outline" onClick={onClose} disabled={busy}>{t('pqb.add.cancel')}</Button>
        <Button onClick={save} disabled={busy || !!conflict} aria-busy={busy || undefined} data-slot="pqv-save">{t('pqv.save')}</Button>
      </>}>
      <form onSubmit={save} noValidate className="grid gap-3 @container/pqvf" data-slot="pqv-form">
        {conflict && (
          <div role="alert" data-slot="pqv-conflict" className="flex flex-col gap-2 rounded-lg border border-warning/40 bg-warning/10 p-3 text-sm">
            <span>{conflict.by ? t('pqv.conflictBy', conflict.by) : t('pqv.conflict')}</span>
            <Button variant="outline" size="sm" className="w-fit pointer-coarse:h-10" data-slot="pqv-conflict-load"
              onClick={async () => { await reload() }}>{t('pqv.loadLatest')}</Button>
          </div>
        )}
        {field('status', t('pqv.f.status'), (
          <NativeSelect {...inputProps('status')}>
            {VENDOR_STATUSES.map((s) => <NativeSelectOption key={s} value={s}>{t(`pqv.status.${s}`)}</NativeSelectOption>)}
          </NativeSelect>
        ))}
        <div className="grid gap-3 @md/pqvf:grid-cols-2">
          {field('vendor_name', t('pqv.f.vendorName'), <Input {...inputProps('vendor_name')} placeholder={t('pqv.f.vendorNamePh')} />)}
          {field('vendor_contact', t('pqv.f.contact'), <Input {...inputProps('vendor_contact')} placeholder={t('pqv.f.contactPh')} spellCheck={false} />)}
          {field('last_contact_date', t('pqv.f.lastContact'), <Input type="date" {...inputProps('last_contact_date')} max={today || undefined} />)}
          {field('expected_date', t('pqv.f.expected'), <Input type="date" {...inputProps('expected_date')} />)}
        </div>
        {field('note', t('pqv.f.note'), <Textarea {...inputProps('note')} rows={4} placeholder={t('pqv.f.notePh')} />)}
        <p className="m-0 text-xs text-muted-foreground">{t('pqv.f.noteHint', VENDOR_LIMITS.note)}</p>
      </form>
    </ModalShell>
  )
}

function LetterDialog({ item, onClose }) {
  const t = useT()
  const toast = useToast()
  const { lang: uiLang } = useLanguage()
  const [lang, setLang] = useState(uiLang === 'en' ? 'en' : 'tr')
  const [date, setDate] = useState(item.request?.expected_date || '')
  const letter = useMemo(() => vendorLetter(item, { lang, requestDate: date || null, vendorName: item.request?.vendor_name }),
    [item, lang, date])
  const text = `${letter.subject}\n\n${letter.body}`
  const mail = mailtoHref(item.request?.vendor_contact, letter.subject, letter.body)
  const copy = async () => {
    const ok = await copyText(text)
    if (ok) toast.success(t('pqv.letterCopied'))
    else toast.error(t('pqv.copyFailed'))
  }
  return (
    <ModalShell open onClose={onClose} title={t('pqv.letterTitle', item.domain)} icon={Mail} size="lg" scrollBody
      footer={<>
        <Button variant="outline" onClick={onClose}>{t('pqv.close')}</Button>
        {mail && (
          <Button asChild variant="outline" data-slot="pqv-mailto">
            <a href={mail.href}><Mail aria-hidden="true" />{t('pqv.mailto')}</a>
          </Button>
        )}
        <Button onClick={copy} data-slot="pqv-copy"><Copy aria-hidden="true" />{t('pqv.copy')}</Button>
      </>}>
      <div className="flex flex-col gap-3" data-slot="pqv-letter-body">
        <div className="flex flex-wrap items-end gap-3">
          <div className="flex flex-col gap-1">
            <span className="text-sm font-medium" id="pqv-letter-lang">{t('pqv.letterLang')}</span>
            <SegmentedControl ariaLabel={t('pqv.letterLang')} value={lang} onChange={setLang}
              options={[{ value: 'tr', label: 'Türkçe' }, { value: 'en', label: 'English' }]} />
          </div>
          <div className="flex flex-col gap-1">
            <Label htmlFor="pqv-letter-date">{t('pqv.letterDate')}</Label>
            <Input id="pqv-letter-date" type="date" value={date} onChange={(e) => setDate(e.target.value)} data-slot="pqv-letter-date" />
          </div>
        </div>
        <p className="m-0 text-xs text-muted-foreground">{t('pqv.letterHint')}</p>
        {mail?.bodyOmitted && <p className="m-0 text-xs text-warning" data-slot="pqv-mailto-short">{t('pqv.mailtoShort')}</p>}
        {!mail && <p className="m-0 text-xs text-muted-foreground" data-slot="pqv-no-email">{t('pqv.noEmail')}</p>}
        <Label htmlFor="pqv-letter-text">{t('pqv.letterText')}</Label>
        <Textarea id="pqv-letter-text" readOnly value={text} rows={16} className="font-mono text-xs" data-slot="pqv-letter-text" />
      </div>
    </ModalShell>
  )
}
