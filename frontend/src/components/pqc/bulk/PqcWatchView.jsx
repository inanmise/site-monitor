import { memo, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { ArrowDownRight, ArrowUpRight, Building2, EllipsisVertical, Plus, RefreshCw, ScanSearch } from 'lucide-react'
import { api, formatDate } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import { useElementWidth } from '../../../hooks/useElementWidth.js'
import { useToast } from '../../ui/Toast.jsx'
import { useDialog } from '../../ui/Dialog.jsx'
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
import { Skeleton } from '@/components/shadcn/skeleton'
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { cn } from '@/lib/utils'
import { PQC_LEVELS, PQC_TONE } from '../pqcModel.js'
import { MAX_HOSTS } from './pqcHostListModel.js'
import { historyStrip, isUnsupported, stripCellKind, watchScanRequest, watchSummary } from './pqcBulkModel.js'
import { mergeTeams } from './PqcAddInventoryDialog.jsx'
import { VERDICT_STRIP, VERDICT_TONE, failureKey, failureOf, hostLabel, isProtocolRow, normalizeVerdict } from './pqcProtocolModel.js'
import { KindChip, VerdictBadge } from './PqcProtocolParts.jsx'
import { isUnsureResult } from '../../../utils/unsureResult.js'
import PqDeepLine from '../PqDeepLine.jsx'

/** Liste tablosu ancak kapsayıcı bu genişlikteyse; altında kartlar (jsdom genişliği 0 → tablo). */
export const PQW_TABLE_MIN_PX = 900

const STRIP_TONE = {
  CRITICAL: 'bg-destructive',
  RISK: 'bg-orange-500',
  PARTIAL: 'bg-warning',
  READY: 'bg-success',
  UNKNOWN: 'bg-muted-foreground/40',
  NOT_APPLICABLE: 'bg-muted-foreground/40',
}

/**
 * Kuantum geçişi paket B — tedarikçi izleme listesi (2026-12-11). Takımın dış ana bilgisayarları her gün bir kez
 * ölçülür (küme başına tek koşum); son 30 günün seviyesi ve değişim görünür. Bildirim / alarm YOK. Okuma takım
 * kapsamıyla, yazma takımın kendi envanter yazma yetkisiyle (paylaşım ve 7/24 genişletmez).
 */
export default function PqcWatchView({ switcher = null, onScanNow, writeTeams = null }) {
  const t = useT()
  const toast = useToast()
  const { showConfirm, showPrompt } = useDialog()
  const [state, setState] = useState('loading')   // loading | ok | stale | failed | forbidden | unsupported
  const [data, setData] = useState(null)
  const [team, setTeam] = useState('all')
  const [adminTeams, setAdminTeams] = useState([])
  const seq = useRef(0)

  const load = useCallback(async () => {
    const my = ++seq.current
    let res
    try { res = await api.pqc.watchList() } catch { res = null }
    if (my !== seq.current) return
    if (res?.success && Array.isArray(res.data?.hosts)) { setData(res.data); setState('ok'); return }
    if (isUnsupported(res)) { setState('unsupported'); return }
    const status = Number(res?.errorInfo?.status ?? res?.status)
    setState((s) => (status === 403 ? 'forbidden' : (s === 'ok' || s === 'stale') ? 'stale' : 'failed'))
  }, [])

  useEffect(() => { load() }, [load])
  useEffect(() => {
    if (!data?.can_edit) return undefined
    let off = false
    api.admin.getTeams().then((res) => {
      if (!off && res?.success && Array.isArray(res.data)) setAdminTeams(res.data)
    }).catch(() => {})
    return () => { off = true }
  }, [data?.can_edit])

  const addTeams = useMemo(() => {
    if (!data?.can_edit) return []
    const all = mergeTeams(writeTeams, adminTeams)
    const ids = data.write_team_ids
    return ids == null ? all : all.filter((tm) => ids.map(String).includes(String(tm.id)))
  }, [data, writeTeams, adminTeams])

  const header = (
    <PageHeader icon={Building2} title={t('pqw.title')} description={t('pqw.desc')}
      actions={<Button variant="outline" data-slot="pqw-refresh" onClick={load}><RefreshCw aria-hidden="true" />{t('pqp.refresh')}</Button>} />
  )
  if (state === 'unsupported') {
    return <div data-slot="pqw-page">{header}{switcher}<StatusBlock tone="neutral" icon={Building2} data-slot="pqw-unsupported"
      title={t('pqb.unsupportedTitle')} description={t('pqb.unsupportedBody')} /></div>
  }
  if (state === 'forbidden') {
    return <div data-slot="pqw-page">{header}{switcher}<StatusBlock tone="neutral" icon={Building2}
      title={t('pqp.forbiddenTitle')} description={t('pqp.forbiddenBody')} /></div>
  }
  if (state === 'failed') {
    return <div data-slot="pqw-page">{header}{switcher}<StatusBlock tone="danger" icon={Building2} role="alert"
      title={t('pqw.failedTitle')} description={t('pqw.failedBody')}
      actions={<Button data-slot="pqw-retry" onClick={() => { setState('loading'); load() }}>{t('pqp.retry')}</Button>} /></div>
  }
  if (state === 'loading' || !data) {
    return <div data-slot="pqw-page" data-state="loading">{header}{switcher}<Skeleton className="h-48 w-full" /></div>
  }

  // Seçili takım yenilenen listede yoksa (takım silindi / kapsam değişti) ya da seçici gizliyse (≤ 1 takım) süzgeç "tümü"ne
  // döner — görünmeyen bir süzgeç listeyi sessizce boş göstermez (render sırasında; efekt değil)
  const teams = Array.isArray(data.teams) ? data.teams : []
  const teamOk = team === 'all' || (teams.length > 1 && teams.some((tm) => String(tm.id) === team))
  if (!teamOk) setTeam('all')
  const effTeam = teamOk ? team : 'all'
  const hosts = effTeam === 'all' ? data.hosts : data.hosts.filter((h) => String(h.team_id) === effTeam)

  // Satırın vekil seçimi toplu taramaya taşınır (paket H): "Şimdi ölç" tek satır, "Tümünü ölç" süzgeçteki satırlar
  const scanAll = () => onScanNow?.(watchScanRequest(hosts, MAX_HOSTS))
  // Yazma: istek fırlarsa (ağ / zaman aşımı) ya da ağ geçidi keserse sonuç bilinmiyor — yazım sunucuda olmuş OLABİLİR:
  // liste yeniden okunur ve kullanıcıya "kontrol edin" denir (körlemesine yeniden deneme yok)
  const write = async (call, okKey) => {
    let res
    try { res = await call() } catch { res = null }
    if (res?.success) { toast.success(t(okKey)); load(); return }
    if (isUnsureResult(res)) { toast.error(t('pqw.unsure')); load(); return }
    toast.error(res?.error || t('pqw.saveFailed'))
  }
  const editNote = async (h) => {
    const note = await showPrompt({ title: t('pqw.noteTitle', h.host), message: t('pqw.noteBody'), defaultValue: h.note || '',
      placeholder: t('pqw.notePlaceholder') })
    if (note == null) return
    await write(() => api.pqc.watchUpdate(h.id, { note }), 'pqw.saved')
  }
  const toggleProxy = (h) => write(() => api.pqc.watchUpdate(h.id, { use_proxy: !h.use_proxy }), 'pqw.saved')
  const remove = async (h) => {
    const ok = await showConfirm({ title: t('pqw.removeTitle'), message: t('pqw.removeBody', h.host), confirmText: t('pqw.remove'),
      cancelText: t('pqb.add.cancel'), variant: 'danger' })
    if (!ok) return
    await write(() => api.pqc.watchDelete(h.id), 'pqw.removed')
  }
  const actions = { scan: (h) => onScanNow?.(watchScanRequest([h], 1)), editNote, toggleProxy, remove }

  return (
    <div data-slot="pqw-page" data-state="ok" className="@container/pqw flex min-w-0 flex-col gap-4">
      {header}{switcher}
      {state === 'stale' && (
        <div role="status" data-slot="pqw-stale" className="rounded-lg border border-warning/40 bg-warning/10 px-3 py-2 text-sm text-warning">
          {t('pqp.staleNote')}
        </div>
      )}
      <p className="m-0 text-sm text-muted-foreground" data-slot="pqw-how">{t('pqw.how', data.max_per_team ?? 200)}</p>
      {data.truncated === true && (
        <p role="status" className="m-0 rounded-lg border border-warning/40 bg-warning/10 px-3 py-2 text-sm text-warning"
          data-slot="pqw-truncated">{t('pqw.truncated', hosts.length)}</p>
      )}
      <Summary hosts={hosts} t={t} truncated={data.truncated === true} />
      {data.can_edit && <AddForm teams={addTeams} t={t} onAdded={load} />}
      <div className="flex flex-wrap items-center gap-2">
        {teams.length > 1 && (
          <NativeSelect value={effTeam} onChange={(e) => setTeam(e.target.value)} aria-label={t('pqw.teamFilter')} data-slot="pqw-team">
            <NativeSelectOption value="all">{t('pqw.allTeams')}</NativeSelectOption>
            {teams.map((tm) => <NativeSelectOption key={tm.id} value={String(tm.id)}>{tm.name || t('pqw.teamUnnamed')}</NativeSelectOption>)}
          </NativeSelect>
        )}
        {hosts.length > 0 && (
          <Button variant="outline" className="ms-auto" data-slot="pqw-scan-all" onClick={scanAll}>
            <ScanSearch aria-hidden="true" />{t('pqw.scanAll', Math.min(hosts.length, MAX_HOSTS))}
          </Button>
        )}
      </div>
      {hosts.length === 0 ? (
        <StatusBlock tone="neutral" icon={Building2} data-slot="pqw-empty" title={t('pqw.emptyTitle')} description={t('pqw.emptyBody')} />
      ) : <HostList hosts={hosts} today={data.today} days={data.history_days ?? 30} t={t} actions={actions} />}
    </div>
  )
}

function Summary({ hosts, t, truncated = false }) {
  const s = watchSummary(hosts)
  // Liste sunucuda kesildiyse (LIST_MAX) toplam bir ALT sınırdır — "en az N"; seviye sayıları yalnız gösterilenleri sayar.
  const tiles = [
    { key: 'total', label: t('pqw.tile.total'), value: truncated ? t('pqw.atLeast', s.total) : s.total, tone: '' },
    ...PQC_LEVELS.filter((l) => l !== 'NOT_APPLICABLE' && l !== 'UNKNOWN')
      .map((l) => ({ key: l, label: t(`pqc.short.${l}`), value: s.levels[l], tone: s.levels[l] > 0 ? PQC_TONE[l] : '' })),
    // paket K-B: SSH / e-posta satırları kendi kararlarıyla (hibrit / kısmi / yalnız klasik) — seviye kutucuklarına girmez
    ...(s.protocol > 0 ? ['PQ_HYBRID', 'PARTIAL', 'CLASSIC_ONLY']
      .filter((v) => v !== 'PARTIAL' || s.verdicts.PARTIAL > 0)
      .map((v) => ({ key: `proto-${v}`, label: t(`pqw.tile.proto.${v}`), value: s.verdicts[v],
        tone: s.verdicts[v] > 0 ? VERDICT_TONE[v] : '' })) : []),
    { key: 'unmeasured', label: t('pqw.tile.unmeasured'), value: s.unmeasured + s.levels.UNKNOWN, tone: '' },
    { key: 'worse', label: t('pqw.tile.worse'), value: s.worse, tone: s.worse > 0 ? PQC_TONE.CRITICAL : '' },
  ]
  return (
    <div className={cn('grid grid-cols-2 gap-2 @md/pqw:grid-cols-4', s.protocol > 0 ? '@3xl/pqw:grid-cols-5' : '@3xl/pqw:grid-cols-7')}
      data-slot="pqw-tiles">
      {tiles.map((x) => (
        <div key={x.key} data-slot="pqw-tile" data-key={x.key} className={cn('rounded-lg border p-3', x.tone)}>
          <div className="text-xs [overflow-wrap:anywhere]">{x.label}</div>
          <div className="text-2xl font-semibold tabular-nums">{x.value}</div>
        </div>
      ))}
    </div>
  )
}

function AddForm({ teams, t, onAdded }) {
  const toast = useToast()
  const [teamId, setTeamId] = useState(() => (teams.length === 1 ? String(teams[0].id) : ''))
  const [host, setHost] = useState('')
  const [note, setNote] = useState('')
  const [useProxy, setUseProxy] = useState(false)
  const [busy, setBusy] = useState(false)
  const [errors, setErrors] = useState({})
  useEffect(() => { if (teams.length === 1 && !teamId) setTeamId(String(teams[0].id)) }, [teams, teamId])

  const submit = async (e) => {
    e.preventDefault()
    if (busy) return
    const errs = {}
    if (!teamId) errs.team_id = t('pqw.err.team')
    if (!host.trim()) errs.host = t('pqw.err.host')
    setErrors(errs)
    if (Object.keys(errs).length) return
    setBusy(true)
    let res
    try { res = await api.pqc.watchAdd({ team_id: Number(teamId), host: host.trim(), note: note.trim() || null, use_proxy: useProxy }) } catch { res = null } finally { setBusy(false) }
    if (res?.success) {
      toast.success(t('pqw.added', res.data?.host || host.trim()))
      setHost(''); setNote(''); setErrors({})
      onAdded?.()
      return
    }
    const field = res?.field
    if (field && ['host', 'note', 'team_id'].includes(field)) setErrors({ [field]: res.error })
    else toast.error(res?.error || t('pqw.saveFailed'))
  }

  return (
    <Card data-slot="pqw-add">
      <CardHeader><CardTitle>{t('pqw.addTitle')}</CardTitle><CardDescription>{t('pqw.addDesc')}</CardDescription></CardHeader>
      <CardContent>
        <form onSubmit={submit} className="grid gap-3 @2xl/pqw:grid-cols-2" noValidate>
          <div className="flex flex-col gap-1" data-field="team_id">
            <Label htmlFor="pqw-add-team">{t('pqb.add.team')}</Label>
            {teams.length === 0 ? <p className="m-0 text-sm text-warning" data-slot="pqw-add-no-team">{t('pqb.add.noTeam')}</p> : (
              <NativeSelect id="pqw-add-team" value={teamId} onChange={(e) => setTeamId(e.target.value)} data-slot="pqw-add-team"
                aria-invalid={!!errors.team_id || undefined}>
                <NativeSelectOption value="">{t('pqb.add.pickTeam')}</NativeSelectOption>
                {teams.map((tm) => <NativeSelectOption key={tm.id} value={String(tm.id)}>{tm.name}</NativeSelectOption>)}
              </NativeSelect>
            )}
            {errors.team_id && <p role="alert" className="m-0 text-sm text-destructive">{errors.team_id}</p>}
          </div>
          <div className="flex flex-col gap-1" data-field="host">
            <Label htmlFor="pqw-add-host">{t('pqw.host')}</Label>
            <Input id="pqw-add-host" value={host} onChange={(e) => setHost(e.target.value)} placeholder="partner.example.com:443"
              aria-invalid={!!errors.host || undefined} data-slot="pqw-add-host" spellCheck={false} aria-describedby="pqw-add-host-hint" />
            <p id="pqw-add-host-hint" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="pqw-add-host-hint">
              {t('pqw.addHint')}
            </p>
            {/^\s*ssh:\/\//i.test(host) && (
              <p className="m-0 text-xs text-foreground [overflow-wrap:anywhere]" data-slot="pqw-add-ssh-note">{t('pqb.sshNote')}</p>
            )}
            {errors.host && <p role="alert" className="m-0 text-sm text-destructive [overflow-wrap:anywhere]" data-slot="pqw-add-host-error">{errors.host}</p>}
          </div>
          <div className="flex flex-col gap-1 @2xl/pqw:col-span-2" data-field="note">
            <Label htmlFor="pqw-add-note">{t('pqw.note')}</Label>
            <Input id="pqw-add-note" value={note} maxLength={200} onChange={(e) => setNote(e.target.value)} data-slot="pqw-add-note"
              placeholder={t('pqw.notePlaceholder')} aria-invalid={!!errors.note || undefined} />
            {errors.note && <p role="alert" className="m-0 text-sm text-destructive">{errors.note}</p>}
          </div>
          <div className="flex flex-wrap items-center gap-3 @2xl/pqw:col-span-2">
            <Label className="flex min-h-10 cursor-pointer items-center gap-2 text-sm font-normal">
              <Checkbox checked={useProxy} onCheckedChange={(v) => setUseProxy(v === true)} data-slot="pqw-add-proxy" />
              {t('pqb.useProxy')}
            </Label>
            <Button type="submit" className="ms-auto" disabled={busy || teams.length === 0} aria-busy={busy || undefined} data-slot="pqw-add-submit">
              <Plus aria-hidden="true" />{t('pqw.add')}
            </Button>
          </div>
        </form>
      </CardContent>
    </Card>
  )
}

function HostList({ hosts, today, days, t, actions }) {
  const [ref, width] = useElementWidth()
  const table = width === 0 || width >= PQW_TABLE_MIN_PX
  return (
    <div ref={ref} className="min-w-0" data-slot="pqw-list">
      {table ? (
        <Table data-slot="pqw-table" className="table-fixed">
          <TableHeader>
            <TableRow>
              <TableHead className="w-[26%] whitespace-normal">{t('pqw.col.host')}</TableHead>
              <TableHead className="w-[16%] whitespace-normal">{t('pqw.col.team')}</TableHead>
              <TableHead className="w-[16%] whitespace-normal">{t('pqw.col.level')}</TableHead>
              <TableHead className="w-[14%] whitespace-normal">{t('pqw.col.change')}</TableHead>
              <TableHead className="w-[20%] whitespace-normal">{t('pqw.col.history', days)}</TableHead>
              <TableHead className="w-[8%] whitespace-normal"><span className="sr-only">{t('pqw.col.actions')}</span></TableHead>
            </TableRow>
          </TableHeader>
          <TableBody>
            {hosts.map((h) => (
              <TableRow key={h.id} data-slot="pqw-row" data-level={h.last_level || 'none'} data-kind={rowKind(h)}
                data-verdict={rowVerdict(h) || undefined}>
                <TableCell className="whitespace-normal [overflow-wrap:anywhere]"><HostName h={h} t={t} /></TableCell>
                <TableCell className="whitespace-normal [overflow-wrap:anywhere]">{h.team_name || t('pqw.teamUnnamed')}</TableCell>
                <TableCell className="whitespace-normal"><LastLevel h={h} t={t} /></TableCell>
                <TableCell className="whitespace-normal"><Change h={h} t={t} /></TableCell>
                <TableCell><Strip h={h} today={today} days={days} t={t} /></TableCell>
                <TableCell><RowMenu h={h} t={t} actions={actions} /></TableCell>
              </TableRow>
            ))}
          </TableBody>
        </Table>
      ) : (
        <ul className="m-0 grid list-none gap-2 p-0 @xl/pqw:grid-cols-2" data-slot="pqw-cards">
          {hosts.map((h) => (
            <li key={h.id} data-slot="pqw-card" data-level={h.last_level || 'none'} data-kind={rowKind(h)}
              data-verdict={rowVerdict(h) || undefined} className="flex min-w-0 flex-col gap-2 rounded-lg border bg-card p-3">
              <div className="flex min-w-0 items-start gap-2">
                <div className="min-w-0 flex-1"><HostName h={h} t={t} /></div>
                <RowMenu h={h} t={t} actions={actions} />
              </div>
              <div className="text-sm text-muted-foreground [overflow-wrap:anywhere]">{h.team_name || t('pqw.teamUnnamed')}</div>
              <div className="flex flex-wrap items-center gap-2"><LastLevel h={h} t={t} /><Change h={h} t={t} /></div>
              <Strip h={h} today={today} days={days} t={t} />
            </li>
          ))}
        </ul>
      )}
    </div>
  )
}

/** Satırın denetim türü (eski sunucu `kind` göndermez → TLS). */
function rowKind(h) {
  return isProtocolRow(h) ? h.kind : 'tls'
}

/** Protokol satırının son kararı (yalnız başarılı ölçümde; yoksa null). */
function rowVerdict(h) {
  if (!isProtocolRow(h) || h.last_status !== 'OK' || !h.last_verdict) return null
  return normalizeVerdict(h.last_verdict)
}

function HostName({ h, t }) {
  const proto = isProtocolRow(h)
  return (
    <div className="flex min-w-0 flex-col items-start gap-0.5">
      {proto && <KindChip kind={h.kind} t={t} />}
      <span className="font-medium [overflow-wrap:anywhere]" data-slot="pqw-host">
        {proto ? hostLabel(h) : `${h.host}${Number(h.port) !== 443 ? `:${h.port}` : ''}`}
      </span>
      {h.use_proxy && <span className="text-xs text-muted-foreground">{t('pqw.viaProxy')}</span>}
      {h.note && <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="pqw-note">{h.note}</span>}
    </div>
  )
}

function LastLevel({ h, t }) {
  if (isProtocolRow(h)) return <LastVerdict h={h} t={t} />
  if (h.last_status !== 'OK' || !h.last_level) {
    const key = h.last_status ? `pqw.status.${['ERROR', 'TIMEOUT', 'INTERRUPTED', 'SCANNING'].includes(h.last_status) ? h.last_status : 'ERROR'}` : 'pqw.notYet'
    return <span className="text-sm text-muted-foreground" data-slot="pqw-last" data-state="unmeasured">{t(key)}</span>
  }
  const level = PQC_LEVELS.includes(h.last_level) ? h.last_level : 'UNKNOWN'
  return (
    <div className="flex flex-col gap-0.5" data-slot="pqw-last" data-state="ok">
      <Badge variant="outline" className={cn('w-fit rounded-md whitespace-normal', PQC_TONE[level])}>{t(`pqc.short.${level}`)}</Badge>
      {h.last && typeof h.last === 'object' && <PqDeepLine row={h.last} t={t} />}
      {h.last_scan_at && <span className="text-xs text-muted-foreground">{formatDate(h.last_scan_at)}</span>}
    </div>
  )
}

/** Paket K-B: SSH / e-posta satırının son kararı; ölçülemediyse nedeni (asla yeşil değil). */
function LastVerdict({ h, t }) {
  const v = rowVerdict(h)
  if (!h.last_status || h.last_status !== 'OK') {
    const key = h.last_status ? `pqw.status.${['ERROR', 'TIMEOUT', 'INTERRUPTED', 'SCANNING'].includes(h.last_status) ? h.last_status : 'ERROR'}` : 'pqw.notYet'
    return <span className="text-sm text-muted-foreground" data-slot="pqw-last" data-state="unmeasured">{t(key)}</span>
  }
  const f = h.last && typeof h.last === 'object' ? failureOf({ ...h.last, kind: h.kind }) : null
  return (
    <div className="flex flex-col gap-0.5" data-slot="pqw-last" data-state={v && v !== 'UNKNOWN' ? 'ok' : 'unmeasured'} data-verdict={v || 'UNKNOWN'}>
      <VerdictBadge verdict={v || 'UNKNOWN'} t={t} short />
      {f && <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="pqw-last-failure">{t(failureKey(f))}</span>}
      {h.last_scan_at && <span className="text-xs text-muted-foreground">{formatDate(h.last_scan_at)}</span>}
    </div>
  )
}

function Change({ h, t }) {
  const c = h.change
  if (!c) return <span className="text-sm text-muted-foreground" data-slot="pqw-change" data-dir="none">—</span>
  const worse = c.direction === 'worse'
  const Icon = worse ? ArrowDownRight : ArrowUpRight
  const lvl = (l) => (c.kind ? t(`pqp.proto.short.${normalizeVerdict(l)}`) : t(`pqc.short.${PQC_LEVELS.includes(l) ? l : 'UNKNOWN'}`))
  return (
    <span data-slot="pqw-change" data-dir={c.direction}
      className={cn('inline-flex flex-wrap items-center gap-1 text-sm', worse ? 'text-destructive' : 'text-foreground')}>
      <Icon aria-hidden="true" className="size-4" />
      {t(worse ? 'pqw.worse' : 'pqw.better', lvl(c.from), lvl(c.to))}
    </span>
  )
}

const Strip = memo(function Strip({ h, today, days, t }) {
  const cells = historyStrip(h.history, today, days)
  if (!cells.length) return <span className="text-sm text-muted-foreground">—</span>
  const label = (c) => `${c.day}: ${c.level ? t(`pqc.short.${c.level}`) : c.verdict ? t(`pqp.proto.short.${c.verdict}`)
    : c.status ? t(`pqw.status.${['ERROR', 'TIMEOUT', 'INTERRUPTED', 'SCANNING'].includes(c.status) ? c.status : 'ERROR'}`) : t('pqw.noData')}`
  return (
    <div className="flex h-6 w-full min-w-0 gap-px" role="img" data-slot="pqw-strip"
      aria-label={t('pqw.stripAria', isProtocolRow(h) ? hostLabel(h) : h.host, cells.filter((c) => c.level || c.verdict).length, cells.length)}>
      {cells.map((c) => (
        <span key={c.day} title={label(c)} data-slot="pqw-cell" data-day={c.day} data-level={c.level || 'none'}
          data-verdict={c.verdict || undefined} data-kind={stripCellKind(c)}
          className={cn('min-w-0 flex-1 rounded-[2px]', c.level ? STRIP_TONE[c.level] : c.verdict ? VERDICT_STRIP[c.verdict]
            : stripCellKind(c) === 'running' ? 'bg-muted-foreground/30' : c.status ? 'bg-warning/50' : 'bg-muted')} />
      ))}
    </div>
  )
})

function RowMenu({ h, t, actions }) {
  return (
    <DropdownMenu>
      <DropdownMenuTrigger asChild>
        <Button variant="ghost" size="icon" aria-label={t('pqw.rowMenu', h.host)} data-slot="pqw-row-menu">
          <EllipsisVertical aria-hidden="true" />
        </Button>
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end">
        <DropdownMenuItem data-slot="pqw-scan-now" onSelect={() => actions.scan(h)}>{t('pqw.scanNow')}</DropdownMenuItem>
        {h.can_edit && <>
          <DropdownMenuItem data-slot="pqw-edit-note" onSelect={() => actions.editNote(h)}>{t('pqw.editNote')}</DropdownMenuItem>
          <DropdownMenuItem data-slot="pqw-toggle-proxy" onSelect={() => actions.toggleProxy(h)}>
            {h.use_proxy ? t('pqw.proxyOff') : t('pqw.proxyOn')}
          </DropdownMenuItem>
          <DropdownMenuItem data-slot="pqw-remove" variant="destructive" onSelect={() => actions.remove(h)}>{t('pqw.remove')}</DropdownMenuItem>
        </>}
      </DropdownMenuContent>
    </DropdownMenu>
  )
}
