/**
 * Nabız İzleme — "crontab'dan içe aktar" (H1, 2026-12-25). Tembel yüklenir.
 *
 * Akış: crontab metni yapıştır ya da dosya seç (≤ 64 KB, ≤ 200 satır) → doğrusal ayrıştırıcı (`crontabImportModel.js`,
 * düzenli ifade yok) → önizleme (dahil et / ad / cron + açıklama / tolerans; takım, grup, etiket hepsi için) → MEVCUT
 * oluşturma ucuyla (`generate_key: true`) TEK TEK oluşturma, "Durdur" düğmesi, satır başına sonuç (oluşturuldu /
 * reddedildi + sunucu metni / sonuç bilinmiyor → koşu sonunda ada göre çözülür) → yalnız reddedilen ve atlananlar için
 * yeniden deneme → sarılmış crontab satırları (özgün satır + işin çıkış koduyla sinyal; anahtar `HB_KEY_<AD>` ortam
 * değişkeninden). Gerçek anahtarları başa yazma seçeneği varsayılan KAPALI ve uyarılı. Anahtarlar yalnız bu bileşenin
 * belleğinde (ref) durur — depoya, adrese, toast'a yazılmaz.
 */
import { useEffect, useId, useMemo, useRef, useState } from 'react'
import { CircleStop, ClipboardPaste, Download, FileUp, ListPlus, RefreshCw, TriangleAlert } from 'lucide-react'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Textarea } from '@/components/shadcn/textarea'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Switch } from '@/components/shadcn/switch'
import { Label } from '@/components/shadcn/label'
import { Badge } from '@/components/shadcn/badge'
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { cn } from '@/lib/utils'
import ModalShell from '../../ui/ModalShell.jsx'
import AlertBanner from '../../ui/AlertBanner.jsx'
import SearchableSelect from '../../ui/SearchableSelect.jsx'
import TagInput from '../../ui/TagInput.jsx'
import { PHONE_FULLSCREEN } from '../../ui/modalClasses.js'
import { Spinner } from '../../ui/Progress.jsx'
import { useDialog } from '../../ui/Dialog.jsx'
import { useToast } from '../../ui/Toast.jsx'
import { useNocSaveConfirm } from '../../noc/forms/useNocSaveConfirm.jsx'
import { FormField, FormGrid, FormSection } from '../../monitoring/MonitorForm.jsx'
import { describeCron } from '../../dbquery/scheduleModel.js'
import { cronText, serverFieldErrors } from '../../dbquery/dbqueryPageModel.js'
import { useElementWidth } from '../../../hooks/useElementWidth.js'
import { downloadBlob } from '../../../utils/csvExport.js'
import { isUnsureResult } from '../../../utils/unsureResult.js'
import { CodeBlock } from '../HeartbeatExamples.jsx'
import { NAME_MAX, absolutePingUrl, extractKeyResponse, normalizeRow } from '../heartbeatModel.js'
import { DEFAULT_TAG, GRACE_MINUTES_MAX, GRACE_MINUTES_MIN, findByName, stepProblems, toLongForm } from './quickSetupModel.js'
import {
  CRONTAB_MAX_BYTES, CRONTAB_MAX_LINES, duplicateNames, envNameFor, parseCrontab, retryKeys, rowQuickForm, wrappedOutput,
} from './crontabImportModel.js'

/** Önizleme tablosu bu kap genişliğinden itibaren (dar kapta kartlar). */
export const CT_TABLE_MIN_PX = 760
const FILE_NAME = 'crontab-nabiz.txt'

/** Bir satırın istemci doğrulaması (sunucu kuralları): alan → kod. */
function rowProblems(r, shared, dup) {
  const qf = rowQuickForm(r, shared)
  const out = { ...stepProblems('basics', qf), ...stepProblems('schedule', qf) }
  delete out.team_id; delete out.group_name; delete out.tags
  if (!out.name && dup) out.name = dup
  return out
}

function nameText(t, code) {
  if (code === 'required') return t('mon.fieldRequired')
  if (code === 'tooLong') return t('hbm.form.nameTooLong', NAME_MAX)
  if (code === 'control') return t('hbm.qs.v.nameControl')
  if (code === 'exists') return t('hbm.qs.v.nameTaken')
  if (code === 'duplicate') return t('hbm.ct.v.duplicate')
  return code
}

function cronHuman(t, expr) {
  return cronText(expr, t) || describeCron(expr, t) || t('dbq.card.cronRaw', expr)
}

/**
 * @param {object} props
 * @param {boolean} props.open
 * @param {() => void} props.onClose
 * @param {object} props.initialForm   sayfanın `newForm()` sonucu
 * @param {(form: object) => object} props.toPayload  sayfanın `payloadFromForm`
 * @param {{value: string, label: string}[]} props.teamOptions
 * @param {boolean} props.canPickTeam
 * @param {string|null} props.fixedTeamName
 * @param {string[]} props.existingNames
 * @param {() => void} [props.onCreated]  koşu sonunda bir kez (liste yenilenir)
 */
export default function CrontabImportDialog({
  open, onClose, initialForm, toPayload, teamOptions = [], canPickTeam = false, fixedTeamName = null,
  existingNames = [], onCreated,
}) {
  const t = useT()
  const toast = useToast()
  const { showConfirm } = useDialog()
  const nocConfirm = useNocSaveConfirm()
  const [namesAtOpen] = useState(() => [...(existingNames || [])])
  const [text, setText] = useState('')
  const [system, setSystem] = useState(false)
  const [inputProblem, setInputProblem] = useState(null)
  const [parsed, setParsed] = useState(null) // { rows, skipped, env, comments, tz }
  const [rows, setRows] = useState([])
  const [teamId, setTeamId] = useState(() => initialForm?.teamId || (teamOptions.length === 1 ? teamOptions[0].value : ''))
  const [groupName, setGroupName] = useState(() => t('hbm.qs.defaultGroup'))
  const [tags, setTags] = useState(DEFAULT_TAG)
  const [showErrors, setShowErrors] = useState(false)
  const [results, setResults] = useState({}) // key → { status, message?, row? }
  const [running, setRunning] = useState(false)
  const runningRef = useRef(false)
  const stopRef = useRef(false)
  const keysRef = useRef({})
  const aliveRef = useRef(true)
  const [includeKeys, setIncludeKeys] = useState(false)
  const [teamGroups, setTeamGroups] = useState([])
  const [teamTags, setTeamTags] = useState([])
  const [listRef, listWidth] = useElementWidth()
  const fileInputId = useId()
  const textId = useId()
  const systemId = useId()
  const keysId = useId()

  useEffect(() => {
    aliveRef.current = true
    return () => { aliveRef.current = false; stopRef.current = true; keysRef.current = {} }
  }, [])

  useEffect(() => {
    const id = String(teamId || '')
    if (!id) { setTeamGroups([]); setTeamTags([]); return undefined }
    let alive = true
    api.monitoring.listGroups(id, 'heartbeat')
      .then((r) => { if (alive) setTeamGroups(r?.success && Array.isArray(r.data) ? r.data : []) })
      .catch(() => { if (alive) setTeamGroups([]) })
    api.monitoring.listTags(id)
      .then((r) => { if (alive) setTeamTags(r?.success && Array.isArray(r.data) ? r.data : []) })
      .catch(() => { if (alive) setTeamTags([]) })
    return () => { alive = false }
  }, [teamId])

  const shared = useMemo(() => ({ teamId, groupName, tags }), [teamId, groupName, tags])
  const sharedProblems = useMemo(() => {
    const out = {}
    if (!String(teamId || '')) out.team_id = t('mon.teamRequired')
    if (!String(groupName || '').trim()) out.group_name = t('mon.groupRequired')
    if (!String(tags || '').trim()) out.tags = t('mon.tagsRequired')
    return out
  }, [teamId, groupName, tags, t])

  /**
   * Doğrulanacak / oluşturulacak satırlar: dahil + oluşturulmamış + sonucu bilinmeyen DEĞİL (sonucu bilinmeyen satır
   * körlemesine yeniden gönderilmez — "Yeniden denetle" ada göre çözer).
   */
  const pendingRows = useMemo(() => rows.filter((r) => r.include && !LOCKED_STATUSES.has(results[r.key]?.status)), [rows, results])
  const unknownKeys = useMemo(() => rows.filter((r) => results[r.key]?.status === 'unknown').map((r) => r.key), [rows, results])
  const doneRows = useMemo(() => rows.filter((r) => results[r.key]?.status === 'done'), [rows, results])
  // Bu koşuda oluşturulan adlar da "var" sayılır (yeniden denenen satır aynı adı alamaz).
  const takenNames = useMemo(() => [...namesAtOpen, ...doneRows.map((r) => r.name)], [namesAtOpen, doneRows])
  const dup = useMemo(() => duplicateNames(pendingRows, takenNames), [pendingRows, takenNames])
  const problems = useMemo(() => {
    const out = {}
    for (const r of pendingRows) {
      const p = rowProblems(r, shared, dup[r.key])
      if (Object.keys(p).length) out[r.key] = p
    }
    return out
  }, [pendingRows, shared, dup])
  const problemCount = Object.keys(problems).length + Object.keys(sharedProblems).length

  const groupOptions = useMemo(() => {
    const names = new Set((teamGroups || []).map((g) => g?.name).filter(Boolean))
    if (groupName) names.add(groupName)
    return [...names].sort((a, b) => a.localeCompare(b)).map((n) => ({ value: n, label: n }))
  }, [teamGroups, groupName])

  const retry = retryKeys(results)
  const ran = Object.keys(results).length > 0

  function parse() {
    const res = parseCrontab(text, { system, existingNames: namesAtOpen })
    if (res.error) {
      setInputProblem(res.error === 'TOO_MANY_LINES'
        ? t('hbm.ct.input.TOO_MANY_LINES', CRONTAB_MAX_LINES)
        : t(`hbm.ct.input.${res.error}`, Math.round(CRONTAB_MAX_BYTES / 1024), CRONTAB_MAX_LINES))
      setParsed(null); setRows([])
      return
    }
    setInputProblem(null)
    setParsed(res)
    setRows(res.rows)
    setResults({})
    keysRef.current = {}
    setShowErrors(false)
    if (!res.rows.length) setInputProblem(t('hbm.ct.input.NONE'))
  }

  async function onFile(e) {
    const file = e.target.files?.[0]
    e.target.value = ''
    if (!file) return
    if (file.size > CRONTAB_MAX_BYTES) {
      setInputProblem(t('hbm.ct.input.TOO_LARGE', Math.round(CRONTAB_MAX_BYTES / 1024), CRONTAB_MAX_LINES))
      return
    }
    try {
      setText(await file.text())
      setInputProblem(null)
    } catch {
      setInputProblem(t('hbm.ct.input.READ'))
    }
  }

  function patchRow(key, patch) {
    setRows((cur) => cur.map((r) => (r.key === key ? { ...r, ...patch } : r)))
  }

  function setAll(include) {
    setRows((cur) => cur.map((r) => (LOCKED_STATUSES.has(results[r.key]?.status) ? r : { ...r, include })))
  }

  /**
   * Sonucu bilinmeyen satırları ada göre çözer (adlar büyük/küçük harf duyarsız tekildir). Bulunan ve açılışta görünmeyen,
   * aynı takımdaki satır "oluşturuldu" sayılır (anahtarı bilinmez); başka takımda / önceden var → reddedildi; yok →
   * reddedildi (yeniden denenebilir); liste okunamazsa "bilinmiyor" kalır. Oluşturulan sayısını döndürür.
   */
  async function resolveUnknown(keys) {
    if (!keys.length) return 0
    let res = null
    try { res = await api.monitoring.getHeartbeatMonitors() } catch { res = null }
    if (!aliveRef.current) return 0
    const list = res?.success && Array.isArray(res.data) ? res.data : null
    const known = new Set(namesAtOpen.map((n) => String(n ?? '').trim().toLowerCase()))
    const patch = {}
    let recovered = 0
    for (const k of keys) {
      const r = rows.find((x) => x.key === k)
      const name = String(r?.name ?? '').trim()
      if (!list) { patch[k] = { status: 'unknown', message: t('hbm.ct.unknownUnreadable') }; continue }
      const hit = findByName(list, name)
      if (hit && !known.has(name.toLowerCase()) && String(hit.team_id ?? '') === String(teamId ?? '')) {
        patch[k] = { status: 'done', row: normalizeRow(hit), recovered: true }
        recovered++
      } else if (hit) {
        patch[k] = { status: 'rejected', message: t('hbm.qs.unsureTaken') }
      } else {
        patch[k] = { status: 'rejected', message: t('hbm.ct.unknownNotFound') }
      }
    }
    setResults((cur) => ({ ...cur, ...patch }))
    return recovered
  }

  async function recheckUnknown() {
    if (runningRef.current || !unknownKeys.length) return
    runningRef.current = true
    setRunning(true)
    let recovered = 0
    try {
      recovered = await resolveUnknown(unknownKeys)
    } finally {
      runningRef.current = false
      if (aliveRef.current) {
        setRunning(false)
        if (recovered > 0) onCreated?.()
      }
    }
  }

  async function run(onlyKeys = null) {
    if (runningRef.current) return
    setShowErrors(true)
    const todo = rows.filter((r) => r.include && !LOCKED_STATUSES.has(results[r.key]?.status) && (!onlyKeys || onlyKeys.includes(r.key)))
    if (!todo.length) { toast.info(t('hbm.ct.nothingToCreate')); return }
    if (Object.keys(sharedProblems).length || todo.some((r) => problems[r.key])) return
    runningRef.current = true
    stopRef.current = false
    setRunning(true)
    const created = { count: 0 }
    const unknown = []
    try {
      const noc = await nocConfirm.ask({ type: 'HEARTBEAT', monitorId: null, nocNotify: !!initialForm?.nocNotify, locked: false, groupIds: initialForm?.nocGroupIds })
      if (!noc) return
      setResults((cur) => {
        const next = { ...cur }
        for (const r of todo) next[r.key] = { status: 'pending' }
        return next
      })
      for (let i = 0; i < todo.length; i++) {
        const r = todo[i]
        if (stopRef.current || !aliveRef.current) {
          if (aliveRef.current) setResults((cur) => {
            const next = { ...cur }
            for (const x of todo.slice(i)) next[x.key] = { status: 'skipped' }
            return next
          })
          break
        }
        setResults((cur) => ({ ...cur, [r.key]: { status: 'running' } }))
        const long = toLongForm(initialForm, rowQuickForm(r, shared))
        const body = { ...toPayload(noc.apply(long)), generate_key: true }
        let res
        try {
          res = await api.monitoring.createHeartbeatMonitor(body)
        } catch (e) {
          res = e?.errorInfo ? { success: false, ...e.errorInfo } : null
        }
        if (!aliveRef.current) return
        if (res?.success) {
          const out = extractKeyResponse(res)
          const row = normalizeRow(out.row || res.data)
          if (out.key) keysRef.current[r.key] = out.key
          noc.done(row?.id)
          created.count++
          setResults((cur) => ({ ...cur, [r.key]: { status: 'done', row } }))
        } else if (isUnsureResult(res)) {
          unknown.push(r.key)
          setResults((cur) => ({ ...cur, [r.key]: { status: 'unknown' } }))
        } else {
          const fields = Object.values(serverFieldErrors(res).fields || {})
          setResults((cur) => ({ ...cur, [r.key]: { status: 'rejected', message: fields.length ? fields.join(' · ') : (res?.error || t('hbm.page.saveFailed')) } }))
        }
      }
      created.count += await resolveUnknown(unknown)
    } finally {
      runningRef.current = false
      if (aliveRef.current) {
        setRunning(false)
        if (created.count > 0) onCreated?.()
      }
    }
  }

  async function close() {
    if (runningRef.current) return
    const hasKeys = Object.keys(keysRef.current).length > 0
    if (hasKeys || (rows.length && !ran)) {
      const ok = await showConfirm({
        title: t(hasKeys ? 'hbm.ct.closeKeysTitle' : 'dbq.form.discardTitle'),
        message: t(hasKeys ? 'hbm.ct.closeKeysMsg' : 'dbq.form.discardMsg'),
        confirmText: t(hasKeys ? 'hbm.ct.closeKeysConfirm' : 'dbq.form.discard'), cancelText: t('dbq.form.keepEditing'), variant: 'danger',
      })
      if (!ok) return
    }
    onClose?.()
  }

  const output = useMemo(() => {
    if (!doneRows.length) return ''
    const taken = new Set()
    const created = doneRows.map((r) => ({
      row: r,
      envName: envNameFor(r.name, taken),
      pingUrl: absolutePingUrl(results[r.key]?.row?.ping_url || '').url,
      key: keysRef.current[r.key] || null,
    }))
    return wrappedOutput(created, {
      includeKeys,
      texts: {
        header: t('hbm.ct.out.header'),
        keyPlaceholder: () => t('hbm.ct.out.keyPlaceholder'),
        noWrap: (lineNo) => t('hbm.ct.out.noWrap', lineNo),
      },
    })
    // keysRef değişimi `results` ile birlikte gelir.
  }, [doneRows, results, includeKeys, t])
  const missingKeys = doneRows.some((r) => !keysRef.current[r.key])

  function download() {
    const ok = downloadBlob(FILE_NAME, new Blob([output], { type: 'text/plain;charset=utf-8' }))
    if (!ok) toast.error(t('hbm.ct.downloadFailed'))
  }

  const tableLayout = listWidth === 0 || listWidth >= CT_TABLE_MIN_PX
  const footer = (
    <div className="flex w-full min-w-0 flex-wrap items-center justify-between gap-2">
      <span data-slot="hbm-ct-summary" className="min-w-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">
        {parsed ? t('hbm.ct.summary', rows.filter((r) => r.include).length, rows.length, parsed.skipped.length) : ''}
      </span>
      <div className="flex min-w-0 flex-wrap justify-end gap-2">
        {running && (
          <Button type="button" variant="destructive" data-slot="hbm-ct-stop" onClick={() => { stopRef.current = true }} className="pointer-coarse:h-10">
            <CircleStop aria-hidden="true" />{t('hbm.ct.stop')}
          </Button>
        )}
        {!running && unknownKeys.length > 0 && (
          <Button type="button" variant="outline" data-slot="hbm-ct-recheck" onClick={recheckUnknown} className="pointer-coarse:h-10">
            <RefreshCw aria-hidden="true" />{t('hbm.qs.recheck')}
          </Button>
        )}
        {!running && ran && retry.length > 0 && (
          <Button type="button" variant="outline" data-slot="hbm-ct-retry" onClick={() => run(retry)} className="pointer-coarse:h-10">
            <RefreshCw aria-hidden="true" />{t('hbm.ct.retry', retry.length)}
          </Button>
        )}
        {parsed && rows.length > 0 && (
          <Button type="button" data-slot="hbm-ct-run" disabled={running} onClick={() => run()} className="pointer-coarse:h-10">
            {running ? <Spinner size={14} inline decorative /> : <ListPlus aria-hidden="true" />}
            {t('hbm.ct.create', pendingRows.length)}
          </Button>
        )}
      </div>
    </div>
  )

  return (
    <ModalShell open={open} onClose={close} title={t('hbm.ct.title')} icon={FileUp} size="xl" scrollBody busy={running}
      dismissOnBackdrop={false} dismissOnEscape={false} footer={footer} className={PHONE_FULLSCREEN}>
      <div data-slot="hbm-crontab-import" className="flex min-w-0 flex-col gap-4">
        <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.ct.intro')}</p>
        <section data-slot="hbm-ct-input" className="flex min-w-0 flex-col gap-2">
          <Label htmlFor={textId}>{t('hbm.ct.paste')}</Label>
          <Textarea id={textId} value={text} rows={7} spellCheck={false} disabled={running} data-slot="hbm-ct-text"
            placeholder={t('hbm.ct.placeholder')} className="font-mono text-xs"
            onChange={(e) => { setText(e.target.value); setInputProblem(null) }} />
          <div className="flex min-w-0 flex-wrap items-center gap-3">
            <Label htmlFor={fileInputId} className="inline-flex min-h-9 cursor-pointer items-center gap-1.5 rounded-md border px-3 text-sm font-medium hover:bg-accent pointer-coarse:min-h-10">
              <FileUp aria-hidden="true" className="size-4" />{t('hbm.ct.file')}
            </Label>
            <Input id={fileInputId} type="file" accept=".txt,.cron,.crontab,text/plain" className="sr-only" disabled={running} data-slot="hbm-ct-file" onChange={onFile} />
            <div className="flex items-center gap-2">
              <Switch id={systemId} checked={system} disabled={running} onCheckedChange={(v) => setSystem(v === true)} data-slot="hbm-ct-system" />
              <Label htmlFor={systemId} className="text-sm font-normal">{t('hbm.ct.system')}</Label>
            </div>
            <Button type="button" variant="secondary" size="sm" data-slot="hbm-ct-parse" disabled={running || !text.trim()} onClick={parse} className="pointer-coarse:h-10">
              <ClipboardPaste aria-hidden="true" />{t('hbm.ct.parse')}
            </Button>
          </div>
          <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.ct.limits', Math.round(CRONTAB_MAX_BYTES / 1024), CRONTAB_MAX_LINES)}</p>
          {inputProblem && <AlertBanner tone="warning" title={t('hbm.ct.inputTitle')}><span data-slot="hbm-ct-input-problem">{inputProblem}</span></AlertBanner>}
        </section>

        {parsed?.tz && (
          <AlertBanner tone="warning" icon={TriangleAlert} title={t('hbm.ct.tzWarnTitle')}>
            <span data-slot="hbm-ct-tz-warn" className="[overflow-wrap:anywhere]">{t('hbm.ct.tzWarn', String(parsed.tz).slice(0, 80))}</span>
          </AlertBanner>
        )}

        {parsed && rows.length > 0 && (
          <>
            <FormGrid>
              <FormField label={t('ping.team')} required name="team_id" error={showErrors ? sharedProblems.team_id : undefined}>
                {({ id }) => canPickTeam
                  ? <SearchableSelect id={id} value={teamId} onChange={(v) => setTeamId(v == null ? '' : String(v))} options={teamOptions}
                      placeholder={t('hbm.qs.pickTeam')} searchThreshold={2} wrapLabels disabled={running} />
                  : <Input id={id} value={fixedTeamName || t('ping.noTeam')} disabled />}
              </FormField>
              <FormField label={t('ping.group')} required name="group_name" error={showErrors ? sharedProblems.group_name : undefined}>
                {({ id }) => (
                  <SearchableSelect id={id} value={groupName} onChange={(v) => setGroupName(v == null ? '' : String(v))} options={groupOptions}
                    creatable onCreate={() => {}} searchThreshold={2} placeholder={t('ping.noGroup')} wrapLabels disabled={running} />
                )}
              </FormField>
              <FormSection title={t('mon.tagsTitle')} required name="tags" error={showErrors ? sharedProblems.tags : undefined} hint={t('hbm.ct.sharedHint')}>
                <TagInput value={tags} onChange={setTags} placeholder={t('mon.tagsPlaceholder')} suggestions={teamTags} disabled={running} />
              </FormSection>
            </FormGrid>
            {showErrors && problemCount > 0 && (
              <AlertBanner tone="danger" role="alert" title={t('hbm.ct.fixFirst', problemCount)}><span data-slot="hbm-ct-problems" /></AlertBanner>
            )}
            <div className="flex min-w-0 flex-wrap gap-2">
              <Button type="button" variant="outline" size="sm" data-slot="hbm-ct-all" disabled={running} onClick={() => setAll(true)} className="pointer-coarse:h-10">{t('hbm.ct.selectAll')}</Button>
              <Button type="button" variant="outline" size="sm" data-slot="hbm-ct-none" disabled={running} onClick={() => setAll(false)} className="pointer-coarse:h-10">{t('hbm.ct.selectNone')}</Button>
            </div>
            <div ref={listRef} data-slot="hbm-ct-rows" data-layout={tableLayout ? 'table' : 'cards'} className="min-w-0">
              {tableLayout
                ? <RowsTable t={t} rows={rows} results={results} problems={showErrors ? problems : {}} running={running} patchRow={patchRow} />
                : <RowsCards t={t} rows={rows} results={results} problems={showErrors ? problems : {}} running={running} patchRow={patchRow} />}
            </div>
          </>
        )}

        {parsed && parsed.env > 0 && (
          <p data-slot="hbm-ct-env-skipped" className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.ct.envSkipped', parsed.env)}</p>
        )}

        {parsed && parsed.skipped.length > 0 && (
          <section data-slot="hbm-ct-skipped" className="flex min-w-0 flex-col gap-2">
            <h4 className="m-0 text-sm font-semibold">{t('hbm.ct.skippedTitle', parsed.skipped.length)}</h4>
            <ul className="m-0 flex list-none flex-col gap-1.5 p-0">
              {parsed.skipped.map((s) => (
                <li key={s.lineNo} data-reason={s.reason} className="flex min-w-0 flex-col gap-0.5 rounded-md border px-3 py-2 text-sm">
                  <span className="font-medium">{t('hbm.ct.lineNo', s.lineNo)} · {t(`hbm.ct.skip.${s.reason}`)}</span>
                  <code className="font-mono text-xs [overflow-wrap:anywhere] whitespace-pre-wrap text-muted-foreground">{s.line}</code>
                </li>
              ))}
            </ul>
          </section>
        )}

        {doneRows.length > 0 && (
          <section data-slot="hbm-ct-output" className="flex min-w-0 flex-col gap-2">
            <h4 className="m-0 text-sm font-semibold">{t('hbm.ct.outTitle', doneRows.length)}</h4>
            <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.ct.outIntro')}</p>
            <div className="flex items-start gap-2">
              <Checkbox id={keysId} checked={includeKeys} onCheckedChange={(v) => setIncludeKeys(v === true)} data-slot="hbm-ct-include-keys" />
              <Label htmlFor={keysId} className="text-sm leading-snug font-normal [overflow-wrap:anywhere]">{t('hbm.ct.includeKeys')}</Label>
            </div>
            {includeKeys && (
              <AlertBanner tone="warning" icon={TriangleAlert} title={t('hbm.ct.keysWarnTitle')}>
                <span data-slot="hbm-ct-keys-warn">{t('hbm.ct.keysWarn')}</span>
              </AlertBanner>
            )}
            {missingKeys && <p data-slot="hbm-ct-missing-keys" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.ct.missingKeys')}</p>}
            <CodeBlock slot="hbm-ct-wrapped" title={t('hbm.ct.outCode')} code={output} copyLabel={t('hbm.ct.copy')} />
            <div>
              <Button type="button" variant="outline" size="sm" data-slot="hbm-ct-download" onClick={download} className="pointer-coarse:h-10">
                <Download aria-hidden="true" />{t('hbm.ct.download')}
              </Button>
            </div>
          </section>
        )}
        {nocConfirm.dialog}
      </div>
    </ModalShell>
  )
}

const STATUS_TONE = {
  pending: 'outline', running: 'secondary', done: 'default', rejected: 'destructive', unknown: 'outline', skipped: 'outline',
}

function StatusCell({ t, result }) {
  if (!result) return <span className="text-xs text-muted-foreground">—</span>
  return (
    <div data-slot="hbm-ct-status" data-status={result.status} className="flex min-w-0 flex-col gap-1">
      <Badge variant={STATUS_TONE[result.status] || 'outline'} className="h-auto min-h-5 w-fit rounded-md overflow-visible whitespace-normal">
        {result.status === 'running' && <Spinner size={10} inline decorative />}
        {t(`hbm.ct.status.${result.status}`)}
      </Badge>
      {result.message && <span className="text-xs [overflow-wrap:anywhere] text-destructive">{result.message}</span>}
      {result.recovered && <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.ct.recovered')}</span>}
    </div>
  )
}

function RowWarnings({ t, r }) {
  if (!r.warnings?.length) return null
  return (
    <ul data-slot="hbm-ct-warnings" className="m-0 flex list-none flex-col gap-0.5 p-0">
      {r.warnings.map((w) => (
        <li key={w} data-warn={w} className="text-xs text-warning [overflow-wrap:anywhere]">{t(`hbm.ct.warn.${w}`)}</li>
      ))}
    </ul>
  )
}

function NameInput({ t, r, problem, disabled, patchRow }) {
  const id = `hbm-ct-name-${r.key}`
  const errId = problem ? `${id}-e` : undefined
  return (
    <div className="flex min-w-0 flex-col gap-1">
      <Input id={id} value={r.name} disabled={disabled} aria-label={t('hbm.ct.nameFor', r.lineNo)} aria-invalid={problem ? true : undefined}
        aria-describedby={errId} data-slot="hbm-ct-name" onChange={(e) => patchRow(r.key, { name: e.target.value })} />
      {problem && <span id={errId} className="text-xs text-destructive [overflow-wrap:anywhere]">{nameText(t, problem)}</span>}
    </div>
  )
}

function GraceInput({ t, r, problem, disabled, patchRow }) {
  const id = `hbm-ct-grace-${r.key}`
  const errId = problem ? `${id}-e` : undefined
  return (
    <div className="flex min-w-0 flex-col gap-1">
      <div className="flex items-center gap-1.5">
        <Input id={id} type="number" inputMode="numeric" min={GRACE_MINUTES_MIN} max={GRACE_MINUTES_MAX} step={1} value={r.graceMinutes}
          disabled={disabled} aria-label={t('hbm.ct.graceFor', r.lineNo)} aria-invalid={problem ? true : undefined} aria-describedby={errId}
          data-slot="hbm-ct-grace" className="w-20" onChange={(e) => patchRow(r.key, { graceMinutes: e.target.value })} />
        <span className="text-xs text-muted-foreground">{t('hbm.qs.minutes')}</span>
      </div>
      {problem && <span id={errId} className="text-xs text-destructive [overflow-wrap:anywhere]">{t('hbm.qs.v.grace', GRACE_MINUTES_MIN, GRACE_MINUTES_MAX)}</span>}
    </div>
  )
}

/** Düzenlenemeyen / yeniden gönderilmeyen satır durumları (oluşturuldu, sonucu bilinmiyor). */
const LOCKED_STATUSES = new Set(['done', 'unknown'])

function rowLocked(results, r, running) {
  return running || LOCKED_STATUSES.has(results[r.key]?.status)
}

function RowsTable({ t, rows, results, problems, running, patchRow }) {
  return (
    <Table data-slot="hbm-ct-table" className="table-fixed">
      <TableHeader>
        <TableRow>
          <TableHead className="w-[7%] whitespace-normal">{t('hbm.ct.col.include')}</TableHead>
          <TableHead className="w-[28%] whitespace-normal">{t('hbm.ct.col.name')}</TableHead>
          <TableHead className="w-[30%] whitespace-normal">{t('hbm.ct.col.schedule')}</TableHead>
          <TableHead className="w-[15%] whitespace-normal">{t('hbm.ct.col.grace')}</TableHead>
          <TableHead className="w-[20%] whitespace-normal">{t('hbm.ct.col.status')}</TableHead>
        </TableRow>
      </TableHeader>
      <TableBody>
        {rows.map((r) => {
          const p = problems[r.key] || {}
          const locked = rowLocked(results, r, running)
          return (
            <TableRow key={r.key} data-slot="hbm-ct-row" data-key={r.key} data-include={r.include ? 'true' : 'false'} className="align-top">
              <TableCell className="whitespace-normal">
                <Checkbox checked={r.include} disabled={locked} aria-label={t('hbm.ct.includeFor', r.lineNo)} data-slot="hbm-ct-include"
                  onCheckedChange={(v) => patchRow(r.key, { include: v === true })} />
              </TableCell>
              <TableCell className="whitespace-normal">
                <NameInput t={t} r={r} problem={p.name} disabled={locked} patchRow={patchRow} />
                <span className="mt-1 block text-xs text-muted-foreground">{t('hbm.ct.lineNo', r.lineNo)}{r.user ? ` · ${r.user}` : ''}</span>
              </TableCell>
              <TableCell className="whitespace-normal">
                <code className="font-mono text-xs [overflow-wrap:anywhere]">{r.expr}</code>
                <span className="block text-xs [overflow-wrap:anywhere]">{cronHuman(t, r.expr)}</span>
                <code className="mt-1 block font-mono text-[11px] text-muted-foreground [overflow-wrap:anywhere] whitespace-pre-wrap">{r.command}</code>
                {p.cron_expression && <span className="block text-xs text-destructive">{t('hbm.qs.v.cronInvalid', 120)}</span>}
                <RowWarnings t={t} r={r} />
              </TableCell>
              <TableCell className="whitespace-normal">
                <GraceInput t={t} r={r} problem={p.grace_seconds} disabled={locked} patchRow={patchRow} />
              </TableCell>
              <TableCell className="whitespace-normal"><StatusCell t={t} result={results[r.key]} /></TableCell>
            </TableRow>
          )
        })}
      </TableBody>
    </Table>
  )
}

function RowsCards({ t, rows, results, problems, running, patchRow }) {
  return (
    <ul data-slot="hbm-ct-cards" className="m-0 flex list-none flex-col gap-2 p-0">
      {rows.map((r) => {
        const p = problems[r.key] || {}
        const locked = rowLocked(results, r, running)
        return (
          <li key={r.key} data-slot="hbm-ct-row" data-key={r.key} data-include={r.include ? 'true' : 'false'}
            className={cn('flex min-w-0 flex-col gap-2 rounded-md border p-3', !r.include && 'opacity-70')}>
            <div className="flex min-w-0 items-center gap-2">
              <Checkbox checked={r.include} disabled={locked} aria-label={t('hbm.ct.includeFor', r.lineNo)} data-slot="hbm-ct-include"
                onCheckedChange={(v) => patchRow(r.key, { include: v === true })} />
              <span className="text-xs text-muted-foreground">{t('hbm.ct.lineNo', r.lineNo)}{r.user ? ` · ${r.user}` : ''}</span>
            </div>
            <NameInput t={t} r={r} problem={p.name} disabled={locked} patchRow={patchRow} />
            <div className="flex min-w-0 flex-col gap-0.5">
              <code className="font-mono text-xs [overflow-wrap:anywhere]">{r.expr}</code>
              <span className="text-xs [overflow-wrap:anywhere]">{cronHuman(t, r.expr)}</span>
              <code className="font-mono text-[11px] text-muted-foreground [overflow-wrap:anywhere] whitespace-pre-wrap">{r.command}</code>
              {p.cron_expression && <span className="text-xs text-destructive">{t('hbm.qs.v.cronInvalid', 120)}</span>}
              <RowWarnings t={t} r={r} />
            </div>
            <GraceInput t={t} r={r} problem={p.grace_seconds} disabled={locked} patchRow={patchRow} />
            <StatusCell t={t} result={results[r.key]} />
          </li>
        )
      })}
    </ul>
  )
}
