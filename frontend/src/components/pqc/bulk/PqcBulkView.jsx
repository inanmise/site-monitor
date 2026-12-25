import { memo, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Atom, Download, FileSpreadsheet, FileText, ListPlus, RefreshCw, ScanSearch, Square, Upload } from 'lucide-react'
import { api, formatDate } from '../../../api/client'
import { useLanguage, useT } from '../../../i18n/index.jsx'
import { useElementWidth } from '../../../hooks/useElementWidth.js'
import { importWithDeadline } from '../../../utils/importWithDeadline.js'
import { clientFailure } from '../../../utils/errorMessages.js'
import { downloadBlob } from '../../../utils/csvExport.js'
import { useToast } from '../../ui/Toast.jsx'
import PageHeader from '../../ui/PageHeader.jsx'
import StatusBlock from '../../ui/StatusBlock.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/shadcn/card'
import { Checkbox } from '@/components/shadcn/checkbox'
import { DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuTrigger } from '@/components/shadcn/dropdown-menu'
import { Input } from '@/components/shadcn/input'
import { Label } from '@/components/shadcn/label'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { Progress } from '@/components/shadcn/progress'
import { Skeleton } from '@/components/shadcn/skeleton'
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { Textarea } from '@/components/shadcn/textarea'
import { cn } from '@/lib/utils'
import PqcBadge from '../PqcBadge.jsx'
import { PQC_LEVELS, PQC_TONE } from '../pqcModel.js'
import { MAX_HOSTS, MAX_INPUT_CHARS, parseHostList } from './pqcHostListModel.js'
import {
  GONE_AFTER, MAX_FILE_BYTES, POLL_MAX_MS, POLL_MS, RESULT_SORTS, canAddToInventory, countLevels, exportRows, filterSort,
  chainKey, endKey, statusKey, isUnsupported, kexKey, levelOf, mergeResults, progressPct, splitResults, toCsv, unmeasuredKey,
  whyKey,
} from './pqcBulkModel.js'
import { PROTO_KINDS, PROTO_VERDICTS, VERDICT_TONE } from './pqcProtocolModel.js'
import PqcAddInventoryDialog from './PqcAddInventoryDialog.jsx'
import PqcProtocolResults from './PqcProtocolResults.jsx'
import PqDeepLine from '../PqDeepLine.jsx'

/** Sonuç tablosu ancak kapsayıcı bu genişlikteyse; altında kartlar (jsdom genişliği 0 → tablo). */
export const PQB_TABLE_MIN_PX = 760
const ERRORS_SHOWN = 20

function exportName(ext) {
  const d = new Date()
  const p = (n) => String(n).padStart(2, '0')
  return `quantum-bulk-scan-${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}-${p(d.getHours())}${p(d.getMinutes())}.${ext}`
}

/**
 * Kuantum geçişi paket B — toplu tarama (2026-12-11). En çok 200 ana bilgisayar yapıştır / dosyadan yükle; her biri
 * paket A'nın ölçüm motoruyla (TLS 1.3 + PQ anahtar değişimi, zincir + Chrome P-256 kuralı) sunucuda ölçülür. Sonuçlar
 * geldikçe görünür; seçilenler mevcut envanter ekleme yoluyla eklenir. Bilinmeyen hiçbir yerde yeşil değil.
 */
export default function PqcBulkView({ switcher = null, writeTeams = null, prefill = null, onPrefillUsed }) {
  const t = useT()
  const { lang } = useLanguage()
  const toast = useToast()
  const [list, setList] = useState({ state: 'loading', scans: [], limits: null, canStart: false })
  const [text, setText] = useState('')
  const [useProxy, setUseProxy] = useState(false)
  const [nodes, setNodes] = useState(false)
  const [starting, setStarting] = useState(false)
  const [startError, setStartError] = useState(null)
  const [activeId, setActiveId] = useState(null)
  const listSeq = useRef(0)
  const fileRef = useRef(null)

  const loadList = useCallback(async () => {
    const my = ++listSeq.current
    let res
    try { res = await api.pqc.bulkList() } catch { res = null }
    if (my !== listSeq.current) return
    if (res?.success && Array.isArray(res.data?.scans)) {
      setList({ state: 'ok', scans: res.data.scans, limits: res.data.limits || null, canStart: res.data.can_start === true })
      // Paket H: sayfa yeniden açılınca kişinin sürmekte olan taraması yeniden bağlanır (ilerleme / iptal görünür kalır)
      const live = res.data.scans.find((s) => s.status === 'RUNNING')
      if (live?.id != null) setActiveId((cur) => cur ?? live.id)
      return
    }
    if (isUnsupported(res)) { setList((l) => ({ ...l, state: 'unsupported' })); return }
    const status = Number(res?.errorInfo?.status ?? res?.status)
    setList((l) => ({ ...l, state: status === 403 ? 'forbidden' : (l.state === 'ok' ? 'stale' : 'failed') }))
  }, [])

  useEffect(() => { loadList() }, [loadList])

  // Tedarikçi sunucularından gelen ön doldurma (paket H): `{ text, useProxy, mixed, proxied, total }` — satırların vekil
  // seçimi kutuya taşınır; karışık seçimde kutu işaretsiz kalır ve not söyler. Düz metin (eski çağıran) da kabul edilir.
  const [prefillMixed, setPrefillMixed] = useState(null)
  useEffect(() => {
    if (!prefill) return
    if (typeof prefill === 'string') {
      setText(prefill)
      setPrefillMixed(null)
    } else {
      setText(typeof prefill.text === 'string' ? prefill.text : '')
      setUseProxy(prefill.useProxy === true)
      setPrefillMixed(prefill.mixed ? { proxied: prefill.proxied, total: prefill.total } : null)
    }
    onPrefillUsed?.()
  }, [prefill, onPrefillUsed])

  const parsed = useMemo(() => parseHostList(text), [text])
  const tooLong = text.length > MAX_INPUT_CHARS
  const running = list.scans.find((s) => s.status === 'RUNNING')

  const start = async () => {
    if (starting || tooLong || parsed.entries.length === 0) return
    setStarting(true)
    setStartError(null)
    let res
    try { res = await api.pqc.bulkStart(nodes ? { text, use_proxy: useProxy, nodes: true } : { text, use_proxy: useProxy }) } catch { res = null } finally { setStarting(false) }
    if (res?.success && res.data?.scan?.id) {
      setActiveId(res.data.scan.id)
      setPrefillMixed(null)
      toast.success(t('pqb.started', res.data.scan.total))
      loadList()
      return
    }
    if (isUnsupported(res)) { setList((l) => ({ ...l, state: 'unsupported' })); return }
    const code = res?.code ?? res?.errorInfo?.code
    if (code === 'PQC_SCAN_RUNNING' && res?.running_id) {
      setActiveId(res.running_id)
      toast.info(t('pqb.runningExists'))
      return
    }
    setStartError({ code, message: res?.error || res?.message || t('pqb.startFailed'), retry: res?.retry_after_seconds ?? null })
  }

  const onFile = async (e) => {
    const f = e.target.files?.[0]
    e.target.value = ''
    if (!f) return
    if (f.size > MAX_FILE_BYTES) { toast.error(t('pqb.fileTooLarge')); return }
    try {
      const body = await f.text()
      setText(body.length > MAX_INPUT_CHARS ? body.slice(0, MAX_INPUT_CHARS) : body)
      if (body.length > MAX_INPUT_CHARS) toast.info(t('pqb.fileCut', MAX_INPUT_CHARS.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR')))
    } catch {
      toast.error(t('pqb.fileUnreadable'))
    }
  }

  const header = (
    <PageHeader icon={ScanSearch} title={t('pqb.title')} description={t('pqb.desc')}
      actions={<Button variant="outline" data-slot="pqb-refresh" onClick={loadList}>
        <RefreshCw aria-hidden="true" />{t('pqp.refresh')}</Button>} />
  )

  if (list.state === 'unsupported') {
    return <div data-slot="pqb-page">{header}{switcher}<StatusBlock tone="neutral" icon={Atom} data-slot="pqb-unsupported"
      title={t('pqb.unsupportedTitle')} description={t('pqb.unsupportedBody')} /></div>
  }
  if (list.state === 'forbidden') {
    return <div data-slot="pqb-page">{header}{switcher}<StatusBlock tone="neutral" icon={Atom}
      title={t('pqp.forbiddenTitle')} description={t('pqp.forbiddenBody')} /></div>
  }
  if (list.state === 'failed') {
    return <div data-slot="pqb-page">{header}{switcher}<StatusBlock tone="danger" icon={Atom} role="alert"
      title={t('pqb.listFailedTitle')} description={t('pqb.listFailedBody')}
      actions={<Button data-slot="pqb-retry" onClick={() => { setList((l) => ({ ...l, state: 'loading' })); loadList() }}>
        {t('pqp.retry')}</Button>} /></div>
  }

  const limits = list.limits || {}
  return (
    <div data-slot="pqb-page" className="@container/pqb flex min-w-0 flex-col gap-4">
      {header}{switcher}
      {list.state === 'stale' && (
        <div role="status" data-slot="pqb-stale" className="rounded-lg border border-warning/40 bg-warning/10 px-3 py-2 text-sm text-warning">
          {t('pqb.listStale')}
        </div>
      )}
      {list.state === 'loading' ? <Skeleton className="h-48 w-full" /> : list.canStart ? (
        <Card data-slot="pqb-input">
          <CardHeader>
            <CardTitle>{t('pqb.inputTitle')}</CardTitle>
            <CardDescription>{t('pqb.inputDesc', MAX_HOSTS, limits.per_hour ?? '—', limits.deadline_seconds ? Math.round(limits.deadline_seconds / 60) : '—')}</CardDescription>
          </CardHeader>
          <CardContent className="flex flex-col gap-3">
            <Label htmlFor="pqb-text">{t('pqb.textLabel')}</Label>
            <Textarea id="pqb-text" data-slot="pqb-text" rows={8} value={text} spellCheck={false}
              aria-invalid={tooLong || undefined} aria-describedby="pqb-preview"
              placeholder={'example.com\nshop.example.com:8443\n10.20.30.40\nssh://git.example.com\nmx:example.com'}
              onChange={(e) => setText(e.target.value)} className="font-mono text-sm" />
            <Preview id="pqb-preview" parsed={parsed} tooLong={tooLong} t={t} />
            <div className="flex flex-wrap items-center gap-3">
              <Input ref={fileRef} type="file" accept=".txt,.csv,text/plain,text/csv" className="sr-only" tabIndex={-1}
                aria-hidden="true" onChange={onFile} data-slot="pqb-file-input" />
              <Button variant="outline" data-slot="pqb-file" onClick={() => fileRef.current?.click()}>
                <Upload aria-hidden="true" />{t('pqb.fromFile')}
              </Button>
              <Label className="flex min-h-10 cursor-pointer items-center gap-2 text-sm font-normal">
                <Checkbox checked={useProxy} onCheckedChange={(v) => { setUseProxy(v === true); setPrefillMixed(null) }} data-slot="pqb-proxy" />
                {t('pqb.useProxy')}
              </Label>
              <Label className="flex min-h-10 cursor-pointer items-center gap-2 text-sm font-normal">
                <Checkbox checked={nodes} onCheckedChange={(v) => setNodes(v === true)} data-slot="pqb-nodes" />
                {t('pqb.nodes')}
              </Label>
              <Button className="ms-auto" data-slot="pqb-start" onClick={start}
                disabled={starting || tooLong || parsed.entries.length === 0 || !!running}
                aria-busy={starting || undefined}>
                <ScanSearch aria-hidden="true" />{t('pqb.start', parsed.entries.length)}
              </Button>
            </div>
            {prefillMixed && (
              <p role="status" data-slot="pqb-prefill-mixed"
                className="m-0 rounded-lg border border-warning/40 bg-warning/10 px-3 py-2 text-sm text-warning [overflow-wrap:anywhere]">
                {t('pqb.prefillMixed', prefillMixed.proxied, prefillMixed.total)}
              </p>
            )}
            {nodes && (
              <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]" data-slot="pqb-nodes-note">{t('pqb.nodesNote')}</p>
            )}
            {running && <p className="m-0 text-sm text-muted-foreground" data-slot="pqb-running-note">{t('pqb.runningNote')}</p>}
            {startError && (
              <div role="alert" data-slot="pqb-start-error" data-code={startError.code || undefined}
                className="rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-sm text-destructive [overflow-wrap:anywhere]">
                {startError.message}
                {startError.retry != null && <span> {t('pqb.retryIn', startError.retry)}</span>}
              </div>
            )}
          </CardContent>
        </Card>
      ) : (
        <StatusBlock tone="neutral" icon={ScanSearch} data-slot="pqb-no-start"
          title={t('pqb.noStartTitle')} description={t('pqb.noStartBody')} />
      )}
      {list.state !== 'loading' && (
        <RecentScans scans={list.scans} activeId={activeId} onOpen={setActiveId} t={t} />
      )}
      {activeId && (
        <ActiveScan key={activeId} id={activeId} t={t} lang={lang} writeTeams={writeTeams}
          onFinished={loadList} canStart={list.canStart} />
      )}
    </div>
  )
}

function kindCounts(entries) {
  const c = { tls: 0, ssh: 0, mail: 0 }
  for (const e of entries) {
    const k = e.kind === 'ssh' || e.kind === 'mail' ? e.kind : 'tls'
    c[k] += 1
  }
  return c
}

function Preview({ id, parsed, tooLong, t }) {
  const errs = parsed.errors
  const kinds = kindCounts(parsed.entries)
  const protocol = kinds.ssh > 0 || kinds.mail > 0
  return (
    <div id={id} data-slot="pqb-preview" aria-live="polite" className="flex flex-col gap-1 text-sm">
      <p className="m-0">
        <span data-slot="pqb-count">{t('pqb.preview.hosts', parsed.entries.length, MAX_HOSTS)}</span>
        {errs.length > 0 && <span className="text-destructive"> · {t('pqb.preview.errors', errs.length)}</span>}
        {parsed.duplicates > 0 && <span className="text-muted-foreground"> · {t('pqb.preview.dups', parsed.duplicates)}</span>}
      </p>
      {protocol && (
        <p className="m-0 text-muted-foreground" data-slot="pqb-kind-counts" data-tls={kinds.tls} data-ssh={kinds.ssh} data-mail={kinds.mail}>
          {t('pqb.preview.kindCounts', kinds.tls, kinds.ssh, kinds.mail)}
        </p>
      )}
      {kinds.ssh > 0 && (
        <p className="m-0 rounded-md border border-primary/30 bg-primary/5 px-2 py-1.5 text-foreground [overflow-wrap:anywhere]" data-slot="pqb-ssh-note">
          {t('pqb.sshNote')}
        </p>
      )}
      {kinds.mail > 0 && (
        <p className="m-0 rounded-md border border-primary/30 bg-primary/5 px-2 py-1.5 text-foreground [overflow-wrap:anywhere]" data-slot="pqb-mail-note">
          {t('pqb.mailNote')}
        </p>
      )}
      {tooLong && <p role="alert" className="m-0 text-destructive" data-slot="pqb-too-long">{t('pqb.preview.tooLong', MAX_INPUT_CHARS)}</p>}
      {parsed.linesTruncated && <p className="m-0 text-warning" data-slot="pqb-lines-cut">{t('pqb.preview.linesCut')}</p>}
      {errs.length > 0 && (
        <ul data-slot="pqb-errors" className="m-0 flex max-h-40 list-none flex-col gap-0.5 overflow-auto rounded-md border p-2 text-xs">
          {errs.slice(0, ERRORS_SHOWN).map((e) => (
            <li key={`${e.line}-${e.code}`} data-slot="pqb-error" data-code={e.code} className="[overflow-wrap:anywhere]">
              <span className="font-semibold">{t('pqb.preview.line', e.line)}</span> {e.text} — {t(`pqb.err.${e.code}`)}
            </li>
          ))}
          {errs.length > ERRORS_SHOWN && <li className="text-muted-foreground">{t('pqb.preview.more', errs.length - ERRORS_SHOWN)}</li>}
        </ul>
      )}
    </div>
  )
}

const STATUS_TONE = {
  RUNNING: 'border-primary/40 bg-primary/10 text-primary',
  DONE: 'border-border bg-muted text-foreground',
  CANCELLED: 'border-border bg-muted text-muted-foreground',
  INTERRUPTED: 'border-warning/40 bg-warning/10 text-warning',
  FAILED: 'border-destructive/40 bg-destructive/10 text-destructive',
}

function ScanStatus({ scan, t }) {
  return (
    <Badge variant="outline" data-slot="pqb-status" data-status={scan.status}
      className={cn('rounded-md whitespace-normal', STATUS_TONE[scan.status] || STATUS_TONE.CANCELLED)}>
      {t(statusKey(scan.status))}
      {scan.end_reason ? ` · ${t(endKey(scan.end_reason))}` : ''}
    </Badge>
  )
}

function RecentScans({ scans, activeId, onOpen, t }) {
  if (!scans.length) return null
  return (
    <Card data-slot="pqb-recent">
      <CardHeader><CardTitle>{t('pqb.recentTitle')}</CardTitle></CardHeader>
      <CardContent>
        <ul className="m-0 flex list-none flex-col gap-2 p-0">
          {scans.map((s) => (
            <li key={s.id}>
              <Button variant={s.id === activeId ? 'secondary' : 'ghost'} data-slot="pqb-recent-row" data-id={s.id}
                aria-pressed={s.id === activeId} onClick={() => onOpen(s.id)}
                className="h-auto min-h-10 w-full flex-wrap justify-start gap-2 py-2 text-left whitespace-normal">
                <ScanStatus scan={s} t={t} />
                <span className="text-sm">{formatDate(s.created_at)}</span>
                <span className="text-sm text-muted-foreground">{t('pqb.recentCounts', s.done, s.total)}</span>
                <span className="flex flex-wrap gap-1">
                  {PQC_LEVELS.filter((l) => (s.levels?.[l] ?? 0) > 0).map((l) => (
                    <Badge key={l} variant="outline" className={cn('rounded-md text-[11px]', PQC_TONE[l])}>
                      {t(`pqc.short.${l}`)} {s.levels[l]}
                    </Badge>
                  ))}
                  {PROTO_KINDS.flatMap((k) => PROTO_VERDICTS.filter((v) => (s.protocols?.[k]?.[v] ?? 0) > 0).map((v) => (
                    <Badge key={`${k}-${v}`} variant="outline" data-slot="pqb-recent-proto" data-kind={k} data-verdict={v}
                      className={cn('rounded-md overflow-visible whitespace-normal text-[11px]', VERDICT_TONE[v])}>
                      {t(`pqp.proto.kind.${k}`)} · {t(`pqp.proto.short.${v}`)} {s.protocols[k][v]}
                    </Badge>
                  )))}
                </span>
              </Button>
            </li>
          ))}
        </ul>
      </CardContent>
    </Card>
  )
}

/** Açık tarama: sınırlı yoklama (POLL_MS, en çok POLL_MAX_MS), sıra koruması, iptal, sonuç tablosu. */
function ActiveScan({ id, t, lang, writeTeams, onFinished, canStart }) {
  const toast = useToast()
  const [state, setState] = useState('loading')   // loading | ok | failed | gone
  const [scan, setScan] = useState(null)
  const [results, setResults] = useState([])
  const [complete, setComplete] = useState(false)
  const [pollStopped, setPollStopped] = useState(false)
  const [nonce, setNonce] = useState(0)
  const [cancelling, setCancelling] = useState(false)
  const finishedRef = useRef(false)

  useEffect(() => {
    let stopped = false
    let timer = null
    const ctl = new AbortController()
    const startedAt = Date.now()
    let after = 0
    let failures = 0
    let notFound = 0
    setPollStopped(false)
    const tick = async () => {
      let res
      try { res = await api.pqc.bulkGet(id, after, { signal: ctl.signal }) } catch { res = null }
      if (stopped) return
      if (res?.success && res.data?.scan) {
        failures = 0
        notFound = 0
        after = Number(res.data.last_id) || after
        setScan(res.data.scan)
        const incoming = [...(res.data.results || []), ...(res.data.not_scanned || [])]
        if (incoming.length) setResults((prev) => mergeResults(prev, incoming))
        setState('ok')
        if (res.data.complete) {
          setComplete(true)
          if (!finishedRef.current) { finishedRef.current = true; onFinished?.() }
          return
        }
      } else {
        const status = Number(res?.errorInfo?.status ?? res?.status)
        const code = res?.code ?? res?.errorInfo?.code
        // Yalnız sunucunun KENDİ "bulunamadı" kodu (PQC_NOT_FOUND), art arda GONE_AFTER kez gelirse "silinmiş" sayılır. Eski pod
        // (genel NOT_FOUND / 405) ya da tek seferlik bir yanıt geçici hatadır — yoklama sürer, sınırda "devam et" sunulur.
        if (status === 404 && code === 'PQC_NOT_FOUND') {
          notFound += 1
          if (notFound >= GONE_AFTER) { setState('gone'); return }
        } else {
          notFound = 0
        }
        failures += 1
        if (failures >= 5) { setState((s) => (s === 'ok' ? 'ok' : 'failed')); setPollStopped(true); return }
      }
      if (Date.now() - startedAt > POLL_MAX_MS) { setPollStopped(true); return }
      timer = setTimeout(tick, POLL_MS)
    }
    tick()
    return () => { stopped = true; if (timer) clearTimeout(timer); ctl.abort() }
  }, [id, nonce, onFinished])

  const cancel = async () => {
    if (cancelling) return
    setCancelling(true)
    let res
    try { res = await api.pqc.bulkCancel(id) } catch { res = null } finally { setCancelling(false) }
    if (res?.success) toast.info(t('pqb.cancelSent'))
    else toast.error(res?.error || t('pqb.cancelFailed'))
  }

  if (state === 'gone') {
    return <StatusBlock tone="neutral" icon={ScanSearch} data-slot="pqb-gone" title={t('pqb.goneTitle')} description={t('pqb.goneBody')} />
  }
  if (state === 'failed') {
    return <StatusBlock tone="danger" icon={ScanSearch} role="alert" data-slot="pqb-scan-failed"
      title={t('pqb.scanFailedTitle')} description={t('pqb.scanFailedBody')}
      actions={<Button onClick={() => { setState('loading'); setNonce((n) => n + 1) }}>{t('pqp.retry')}</Button>} />
  }
  if (state === 'loading' || !scan) return <Skeleton className="h-40 w-full" data-slot="pqb-scan-loading" />

  const pct = progressPct(scan)
  const isRunning = scan.status === 'RUNNING'
  return (
    <Card data-slot="pqb-scan" data-status={scan.status} data-complete={complete || undefined}>
      <CardHeader>
        <CardTitle className="flex flex-wrap items-center gap-2">
          {t('pqb.scanTitle', formatDate(scan.created_at))}
          <ScanStatus scan={scan} t={t} />
        </CardTitle>
        <CardDescription>{t('pqb.scanDesc', scan.done, scan.total, scan.invalid_count ?? 0)}</CardDescription>
      </CardHeader>
      <CardContent className="flex flex-col gap-3">
        {isRunning && (
          <div className="flex flex-col gap-2" data-slot="pqb-progress">
            <Progress value={pct ?? 0} aria-label={t('pqb.progressAria', scan.done, scan.total)} />
            <div className="flex flex-wrap items-center gap-2 text-sm text-muted-foreground">
              <span aria-live="polite">{t('pqb.progress', scan.done, scan.total)}</span>
              {scan.cancel_requested ? <span>{t('pqb.cancelling')}</span> : (
                <Button variant="outline" className="ms-auto" data-slot="pqb-cancel" onClick={cancel}
                  aria-busy={cancelling || undefined} disabled={cancelling}>
                  <Square aria-hidden="true" />{t('pqb.cancel')}
                </Button>
              )}
            </div>
          </div>
        )}
        {pollStopped && !complete && (
          <div role="status" data-slot="pqb-poll-stopped"
            className="flex flex-wrap items-center gap-2 rounded-lg border border-warning/40 bg-warning/10 px-3 py-2 text-sm text-warning">
            {t('pqb.pollStopped')}
            <Button variant="outline" size="sm" className="pointer-coarse:h-10" onClick={() => setNonce((n) => n + 1)}>
              {t('pqb.resume')}
            </Button>
          </div>
        )}
        {!isRunning && scan.end_reason && (
          <p role="status" className="m-0 text-sm text-warning" data-slot="pqb-ended-note" data-reason={scan.end_reason}>
            {t('pqb.endedNote', t(endKey(scan.end_reason)))}
          </p>
        )}
        <ScanResults results={results} t={t} lang={lang} writeTeams={writeTeams} canAdd={canStart} complete={complete} />
      </CardContent>
    </Card>
  )
}

/** Paket K-B: TLS sonuçları ile SSH / e-posta sonuçları ayrı bölümlerde (farklı kararlar, ayrı dışa aktarım). */
function ScanResults({ results, t, lang, writeTeams, canAdd, complete }) {
  const { tls, proto } = useMemo(() => splitResults(results), [results])
  return (
    <>
      {(tls.length > 0 || proto.length === 0) && (
        <Results results={tls} t={t} lang={lang} writeTeams={writeTeams} canAdd={canAdd} complete={complete} />
      )}
      {proto.length > 0 && <PqcProtocolResults results={proto} t={t} />}
    </>
  )
}

function Results({ results, t, lang, writeTeams, canAdd, complete }) {
  const toast = useToast()
  const [level, setLevel] = useState('all')
  const [q, setQ] = useState('')
  const [sort, setSort] = useState('level')
  const [selected, setSelected] = useState(() => new Set())
  const [addOpen, setAddOpen] = useState(false)
  const [exporting, setExporting] = useState(false)
  const [wrapRef, width] = useElementWidth()
  const counts = useMemo(() => countLevels(results), [results])
  const rows = useMemo(() => filterSort(results, { level, q, sort }), [results, level, q, sort])
  const table = width === 0 || width >= PQB_TABLE_MIN_PX
  const addable = rows.filter(canAddToInventory)
  const chosen = results.filter((r) => selected.has(r.i) && canAddToInventory(r))

  const toggle = useCallback((i, on) => setSelected((prev) => {
    const n = new Set(prev)
    if (on) n.add(i); else n.delete(i)
    return n
  }), [])

  const exportCsv = () => {
    const ok = downloadBlob(exportName('csv'), new Blob([toCsv(exportRows(results, t))], { type: 'text/csv;charset=utf-8' }))
    if (ok === false) toast.error(t('pqb.x.failed'))
  }
  const exportXlsx = async () => {
    if (exporting) return
    setExporting(true)
    try {
      const mod = await importWithDeadline(() => import('./pqcBulkExport.js'))
      if (mod.exportBulkXlsx(exportRows(results, t), t) === false) toast.error(t('pqb.x.failed'))
    } catch (e) {
      toast.error(clientFailure(e, t).message)
    } finally {
      setExporting(false)
    }
  }

  if (results.length === 0) {
    return <p className="m-0 text-sm text-muted-foreground" data-slot="pqb-no-results">
      {complete ? t('pqb.noResults') : t('pqb.waiting')}</p>
  }

  return (
    <div ref={wrapRef} className="flex min-w-0 flex-col gap-3" data-slot="pqb-results">
      <div className="flex flex-wrap gap-2" role="group" aria-label={t('pqb.levelFilter')} data-slot="pqb-level-chips">
        {['all', ...PQC_LEVELS].map((l) => {
          const n = l === 'all' ? results.length : counts[l]
          if (l !== 'all' && n === 0) return null
          return (
            <Button key={l} variant={level === l ? 'secondary' : 'outline'} size="sm" aria-pressed={level === l}
              data-slot="pqb-chip" data-level={l} onClick={() => setLevel(l)}
              className={cn('h-auto min-h-8 whitespace-normal pointer-coarse:min-h-10', l !== 'all' && level === l && PQC_TONE[l])}>
              {l === 'all' ? t('pqb.all') : t(`pqc.short.${l}`)} · {n}
            </Button>
          )
        })}
      </div>
      <div className="flex flex-wrap items-center gap-2">
        <Input type="search" value={q} onChange={(e) => setQ(e.target.value)} placeholder={t('pqb.search')}
          aria-label={t('pqb.search')} data-slot="pqb-search" className="w-full sm:w-64" />
        <NativeSelect value={sort} onChange={(e) => setSort(e.target.value)} aria-label={t('pqb.sort')} data-slot="pqb-sort">
          {RESULT_SORTS.map((s) => <NativeSelectOption key={s} value={s}>{t(`pqb.sortBy.${s}`)}</NativeSelectOption>)}
        </NativeSelect>
        <div className="ms-auto flex flex-wrap gap-2">
          {canAdd && (
            <Button variant="outline" data-slot="pqb-add-open" disabled={chosen.length === 0} onClick={() => setAddOpen(true)}>
              <ListPlus aria-hidden="true" />{t('pqb.addSelected', chosen.length)}
            </Button>
          )}
          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <Button variant="outline" data-slot="pqb-export" aria-busy={exporting || undefined}>
                <Download aria-hidden="true" />{t('pqb.export')}
              </Button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end">
              <DropdownMenuItem data-slot="pqb-export-csv" onSelect={exportCsv}><FileText aria-hidden="true" />CSV</DropdownMenuItem>
              <DropdownMenuItem data-slot="pqb-export-xlsx" onSelect={exportXlsx}><FileSpreadsheet aria-hidden="true" />Excel</DropdownMenuItem>
            </DropdownMenuContent>
          </DropdownMenu>
        </div>
      </div>
      {canAdd && addable.length > 0 && (
        <Label className="flex min-h-10 w-fit cursor-pointer items-center gap-2 text-sm font-normal">
          <Checkbox data-slot="pqb-select-all"
            checked={addable.every((r) => selected.has(r.i)) ? true : addable.some((r) => selected.has(r.i)) ? 'indeterminate' : false}
            onCheckedChange={(v) => setSelected((prev) => {
              const n = new Set(prev)
              for (const r of addable) { if (v === true) n.add(r.i); else n.delete(r.i) }
              return n
            })} />
          {t('pqb.selectShown', addable.length)}
        </Label>
      )}
      {rows.length === 0 ? (
        <p className="m-0 text-sm text-muted-foreground" data-slot="pqb-filter-empty">{t('pqb.filterEmpty')}</p>
      ) : table ? (
        <Table data-slot="pqb-table" className="table-fixed">
          <TableHeader>
            <TableRow>
              {canAdd && <TableHead className="w-[6%] whitespace-normal"><span className="sr-only">{t('pqb.select')}</span></TableHead>}
              <TableHead className="w-[26%] whitespace-normal">{t('pqb.col.host')}</TableHead>
              <TableHead className="w-[14%] whitespace-normal">{t('pqb.col.level')}</TableHead>
              <TableHead className="w-[14%] whitespace-normal">{t('pqb.col.kex')}</TableHead>
              <TableHead className="w-[16%] whitespace-normal">{t('pqb.col.chain')}</TableHead>
              <TableHead className="w-[24%] whitespace-normal">{t('pqb.col.cert')}</TableHead>
            </TableRow>
          </TableHeader>
          <TableBody>
            {rows.map((r) => <ResultRow key={r.i} r={r} t={t} lang={lang} canAdd={canAdd} checked={selected.has(r.i)} onToggle={toggle} />)}
          </TableBody>
        </Table>
      ) : (
        <ul className="m-0 grid list-none gap-2 p-0 @xl/pqb:grid-cols-2" data-slot="pqb-cards">
          {rows.map((r) => <ResultCard key={r.i} r={r} t={t} lang={lang} canAdd={canAdd} checked={selected.has(r.i)} onToggle={toggle} />)}
        </ul>
      )}
      {addOpen && (
        <PqcAddInventoryDialog rows={chosen} writeTeams={writeTeams} onClose={(done) => {
          setAddOpen(false)
          if (done?.length) setSelected((prev) => { const n = new Set(prev); for (const i of done) n.delete(i); return n })
        }} />
      )}
    </div>
  )
}

function kexText(r, t) {
  if (r.status !== 'ok') return '—'
  const tls = r.tls13 === true ? 'TLS 1.3' : r.tls13 === false ? t('pqb.noTls13') : t('pqb.tlsUnknown')
  const kex = t(kexKey(r.pq_kex))
  return `${tls} · ${kex}${r.pq_group ? ` (${r.pq_group})` : ''}`
}

function certText(r, t, lang) {
  if (r.status !== 'ok') return null
  const parts = []
  if (r.issuer_cn) parts.push(r.issuer_cn)
  if (Number.isFinite(r.days_remaining)) parts.push(t('pqb.daysLeft', r.days_remaining.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR')))
  if (r.key_alg) parts.push(`${r.key_alg}${r.key_size ? ` ${r.key_size}` : ''}`)
  return parts.join(' · ') || '—'
}

function Unmeasured({ r, t }) {
  const key = unmeasuredKey(r)
  if (!key) return null
  return (
    <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="pqb-unmeasured" data-status={r.status}>
      {t(key)}{r.reason ? ` — ${t(whyKey(r.reason))}` : ''}{r.error ? ` — ${r.error}` : ''}
    </span>
  )
}

const ResultRow = memo(function ResultRow({ r, t, lang, canAdd, checked, onToggle }) {
  const label = `${r.host}:${r.port}`
  return (
    <TableRow data-slot="pqb-row" data-level={levelOf(r)} data-status={r.status}>
      {canAdd && (
        <TableCell>
          {canAddToInventory(r) && <Checkbox checked={checked} aria-label={t('pqb.selectRow', label)}
            onCheckedChange={(v) => onToggle(r.i, v === true)} data-slot="pqb-row-check" />}
        </TableCell>
      )}
      <TableCell className="whitespace-normal [overflow-wrap:anywhere]"><span className="font-medium">{r.host}</span>
        {Number(r.port) !== 443 && <span className="text-muted-foreground">:{r.port}</span>}</TableCell>
      <TableCell className="whitespace-normal">
        <PqcBadge cert={{ pqc_level: levelOf(r), pqc_reasons: r.reasons, domain: label }} rowLabel={label} />
      </TableCell>
      <TableCell className="whitespace-normal text-sm [overflow-wrap:anywhere]">
        {kexText(r, t)}
        {r.status === 'ok' && <PqDeepLine row={r} t={t} className="mt-1" />}
      </TableCell>
      <TableCell className="whitespace-normal text-sm">{r.status === 'ok' && r.chrome_p256 ? t(chainKey(r.chrome_p256)) : '—'}</TableCell>
      <TableCell className="whitespace-normal text-sm [overflow-wrap:anywhere]">
        {certText(r, t, lang)}<Unmeasured r={r} t={t} />
      </TableCell>
    </TableRow>
  )
})

const ResultCard = memo(function ResultCard({ r, t, lang, canAdd, checked, onToggle }) {
  const label = `${r.host}:${r.port}`
  return (
    <li data-slot="pqb-card" data-level={levelOf(r)} data-status={r.status}
      className="flex min-w-0 flex-col gap-2 rounded-lg border bg-card p-3">
      <div className="flex min-w-0 items-start gap-2">
        {canAdd && canAddToInventory(r) && (
          <Checkbox checked={checked} aria-label={t('pqb.selectRow', label)} className="mt-1"
            onCheckedChange={(v) => onToggle(r.i, v === true)} data-slot="pqb-row-check" />
        )}
        <span className="min-w-0 flex-1 font-medium [overflow-wrap:anywhere]">{label}</span>
        <PqcBadge cert={{ pqc_level: levelOf(r), pqc_reasons: r.reasons, domain: label }} rowLabel={label} />
      </div>
      <dl className="m-0 grid grid-cols-[auto_1fr] gap-x-3 gap-y-1 text-sm">
        <dt className="text-muted-foreground">{t('pqb.col.kex')}</dt>
        <dd className="m-0 [overflow-wrap:anywhere]">
          {kexText(r, t)}
          {r.status === 'ok' && <PqDeepLine row={r} t={t} className="mt-1" />}
        </dd>
        <dt className="text-muted-foreground">{t('pqb.col.chain')}</dt>
        <dd className="m-0">{r.status === 'ok' && r.chrome_p256 ? t(chainKey(r.chrome_p256)) : '—'}</dd>
        <dt className="text-muted-foreground">{t('pqb.col.cert')}</dt>
        <dd className="m-0 [overflow-wrap:anywhere]">{certText(r, t, lang) ?? '—'}</dd>
      </dl>
      <Unmeasured r={r} t={t} />
    </li>
  )
})
