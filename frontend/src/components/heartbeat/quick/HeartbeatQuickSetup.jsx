/**
 * Nabız İzleme — "Hızlı kur" sihirbazı (H1, 2026-12-25). Tembel yüklenir (sayfa yalnız açılınca içe aktarır).
 *
 * Adımlar: (1) ad + takım + grup + etiket, (2) zamanlama hazır seçenekleri + tolerans, (3) özet + oluştur — MEVCUT
 * oluşturma ucu (`generate_key: true`) ve uzun formla AYNI 7/24 sorusu (`useNocSaveConfirm`), (4) anahtar + sinyal
 * adresi + dil örnekleri, (5) "İlk sinyal bekleniyor" canlı paneli (3 sn arayla en çok 15 dk; gizli sekmede durur,
 * görünür olunca sürer; sıra koruması + iptal).
 *
 * Kurallar: anahtar YALNIZ bu bileşenin ref'inde durur (depoya / adrese / toast'a yazılmaz); oluşturma cevabı belirsizse
 * (zaman aşımı / ağ / 502-504) liste ada göre yeniden okunur — bulunursa oluşturulmuş sayılır (anahtarı bilinmez),
 * bulunmazsa yeniden deneme önerilir, okunamazsa "yeniden denetle" — körlemesine ikinci istek yok.
 * Kurallar saf modelde: `quickSetupModel.js`.
 */
import { useCallback, useEffect, useId, useMemo, useRef, useState } from 'react'
import {
  ArrowLeft, ArrowRight, CalendarClock, Check, CircleAlert, CircleCheck, Hourglass, KeyRound, ListChecks,
  Radio, RefreshCw, RotateCcw, SlidersHorizontal, Zap,
} from 'lucide-react'
import { api, formatDateSec } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Label } from '@/components/shadcn/label'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { RadioGroup, RadioGroupItem } from '@/components/shadcn/radio-group'
import { FieldContent, FieldDescription, FieldLabel, FieldTitle, Field as ShField } from '@/components/shadcn/field'
import { cn } from '@/lib/utils'
import ModalShell from '../../ui/ModalShell.jsx'
import AlertBanner from '../../ui/AlertBanner.jsx'
import SearchableSelect from '../../ui/SearchableSelect.jsx'
import TagInput from '../../ui/TagInput.jsx'
import { PHONE_FULLSCREEN } from '../../ui/modalClasses.js'
import { Spinner } from '../../ui/Progress.jsx'
import { useDialog } from '../../ui/Dialog.jsx'
import { useNocSaveConfirm } from '../../noc/forms/useNocSaveConfirm.jsx'
import { FormField, FormGrid, FormSection } from '../../monitoring/MonitorForm.jsx'
import { describeCron } from '../../dbquery/scheduleModel.js'
import { cronText, scheduleSummary, serverFieldErrors } from '../../dbquery/dbqueryPageModel.js'
import { isUnsureResult } from '../../../utils/unsureResult.js'
import HeartbeatExamples, { CodeBlock } from '../HeartbeatExamples.jsx'
import HeartbeatGuideButton from '../HeartbeatGuideButton.jsx'
import { KEY_ENV, NAME_MAX, absolutePingUrl, extractKeyResponse, isGone, normalizeRow, signalLabelKey } from '../heartbeatModel.js'
import {
  CRON_MAX, DEFAULT_TAG, GRACE_MINUTES_MAX, GRACE_MINUTES_MIN, POLL_MAX_MS, POLL_MS, QS_PRESETS, QS_STEPS,
  emptyQuickForm, errorsByStep, findByName, firstErrorStep, firstSignalOf, isQuickDirty, presetSchedule,
  stepProblems, toLongForm, waitStep, withAutoGrace,
} from './quickSetupModel.js'

const STEP_ICON = { basics: ListChecks, schedule: CalendarClock, create: Zap, key: KeyRound, signal: Radio }
/** Bir geçmiş okumasının üst sınırı (istemci zaman aşımı) — bekleyiş 15 dk bütçesini ayrıca uygular. */
const POLL_READ_TIMEOUT_MS = 20_000
const DAYS = [1, 2, 3, 4, 5, 6, 7]
/** Zamanlama adımında kendi alanı olmayan sunucu hataları (listede gösterilir). */
const SCHEDULE_EXTRA = ['interval_seconds', 'schedule', 'schedule_mode', 'windows', 'blackouts', 'skip_dates']

/** Sunucu alan adı (`windows[0].from` …) → kök alan (`windows`). */
const rootField = (k) => String(k).split(/[[.]/)[0]

/** İstemci hata kodu → metin (alan adı sunucu alan adlarıyla aynı). */
function problemText(t, field, code) {
  if (typeof code !== 'string') return code
  switch (field) {
    case 'name':
      if (code === 'required') return t('mon.fieldRequired')
      if (code === 'tooLong') return t('hbm.form.nameTooLong', NAME_MAX)
      if (code === 'control') return t('hbm.qs.v.nameControl')
      if (code === 'taken') return t('hbm.qs.v.nameTaken')
      return code
    case 'team_id': return t('mon.teamRequired')
    case 'group_name': return t('mon.groupRequired')
    case 'tags': return t('mon.tagsRequired')
    case 'time': return t('hbm.qs.v.time')
    case 'day': return t('hbm.qs.v.day')
    case 'preset': return t('hbm.qs.v.preset')
    case 'cron_expression':
      if (code === 'required') return t('scripted.f.cronRequired')
      if (code === 'neverRuns') return t('hbm.qs.v.cronNever')
      if (code === 'tooFrequent') return t('hbm.qs.v.cronFrequent')
      return t('hbm.qs.v.cronInvalid', CRON_MAX)
    case 'grace_seconds': return t('hbm.qs.v.grace', GRACE_MINUTES_MIN, GRACE_MINUTES_MAX)
    default: return code
  }
}

/** Zamanlamanın insan dilindeki özeti (aralık → "Her 5 dk", cron → açıklama ya da ifadenin kendisi). */
function scheduleText(t, schedule) {
  if (!schedule) return '—'
  if (schedule.schedule_mode === 'CRON') {
    const expr = schedule.cron_expression
    return cronText(expr, t) || describeCron(expr, t) || t('dbq.card.cronRaw', expr)
  }
  return scheduleSummary(schedule, t)
}

/**
 * @param {object} props
 * @param {boolean} props.open
 * @param {() => void} props.onClose
 * @param {object} props.initialForm   sayfanın `newForm()` sonucu (uzun formun boş hâli — "Gelişmiş görünüm" bunu doldurur)
 * @param {(form: object) => object} props.toPayload  sayfanın `payloadFromForm` kuralı (gövde uzun formla aynı)
 * @param {{value: string, label: string}[]} props.teamOptions  yazılabilen takımlar (yalnız paylaşımla yazılanlar hariç)
 * @param {boolean} props.canPickTeam
 * @param {string|null} props.fixedTeamName  takım seçilemiyorsa gösterilen ad
 * @param {string[]} props.existingNames  sayfada görülen izleme adları (ad tekilliği ön denetimi; karar sunucunun)
 * @param {(row: object) => void} [props.onCreated]
 * @param {(longForm: object) => void} [props.onAdvanced]
 * @param {(row: object) => void} [props.onOpenMonitor]
 */
export default function HeartbeatQuickSetup({
  open, onClose, initialForm, toPayload, teamOptions = [], canPickTeam = false, fixedTeamName = null,
  existingNames = [], onCreated, onAdvanced, onOpenMonitor,
}) {
  const t = useT()
  const { showConfirm } = useDialog()
  const nocConfirm = useNocSaveConfirm()

  const [initialQuick] = useState(() => emptyQuickForm({
    teamId: initialForm?.teamId || (teamOptions.length === 1 ? teamOptions[0].value : ''),
    groupName: t('hbm.qs.defaultGroup'),
    tags: DEFAULT_TAG,
  }))
  const [f, setF] = useState(initialQuick)
  const [step, setStep] = useState(0)
  const [furthest, setFurthest] = useState(0)
  const [errors, setErrors] = useState({})
  const [saving, setSaving] = useState(false)
  const savingRef = useRef(false)
  const [banner, setBanner] = useState(null)
  const [unsure, setUnsure] = useState(null) // null | 'checking' | 'notFound' | 'unreadable' | 'taken'
  const [created, setCreated] = useState(null) // { row, hasKey, recovered }
  const keyRef = useRef(null)
  const [useRealKey, setUseRealKey] = useState(false)
  const [teamGroups, setTeamGroups] = useState([])
  const [teamTags, setTeamTags] = useState([])
  const bodyRef = useRef(null)
  const headingRef = useRef(null)
  const aliveRef = useRef(true)
  const realKeyId = useId()

  useEffect(() => {
    aliveRef.current = true
    return () => { aliveRef.current = false; keyRef.current = null }
  }, [])

  const known = useMemo(() => new Set((existingNames || []).map((n) => String(n ?? '').trim().toLowerCase()).filter(Boolean)), [existingNames])
  // Oluşturma başlarken görülen adlar: belirsiz cevapta liste yenilenmiş olabilir (sayfanın 30 sn yenilemesi bizim yeni
  // kaydımızı getirmiş olabilir) — "ad zaten vardı" kararı bu anlık görüntüden verilir.
  const knownAtCreateRef = useRef(known)

  // Takımın grupları ve etiketleri (öneri listeleri) — takım değişince yeniden okunur.
  useEffect(() => {
    const teamId = String(f.teamId || '')
    if (!teamId) { setTeamGroups([]); setTeamTags([]); return undefined }
    let alive = true
    api.monitoring.listGroups(teamId, 'heartbeat')
      .then((r) => { if (alive) setTeamGroups(r?.success && Array.isArray(r.data) ? r.data : []) })
      .catch(() => { if (alive) setTeamGroups([]) })
    api.monitoring.listTags(teamId)
      .then((r) => { if (alive) setTeamTags(r?.success && Array.isArray(r.data) ? r.data : []) })
      .catch(() => { if (alive) setTeamTags([]) })
    return () => { alive = false }
  }, [f.teamId])

  const stepName = QS_STEPS[step]
  const locked = created != null
  const counts = useMemo(() => {
    const by = errorsByStep(errors)
    return Object.fromEntries(QS_STEPS.map((s) => [s, Object.keys(by[s] || {}).length]))
  }, [errors])

  // Adım değişince gövde başa döner, başlık odak alır (ekran okuyucu yeni adımı okur).
  useEffect(() => {
    if (bodyRef.current) bodyRef.current.scrollTop = 0
    headingRef.current?.focus({ preventScroll: true })
  }, [step])

  const update = useCallback((patch, clear = []) => {
    setF((cur) => {
      const next = { ...cur, ...patch }
      return patch.graceMinutes !== undefined ? next : withAutoGrace(next)
    })
    if (clear.length) setErrors((cur) => {
      if (!clear.some((k) => k in cur)) return cur
      const next = { ...cur }
      for (const k of clear) delete next[k]
      return next
    })
  }, [])

  function clientProblems(name, form) {
    const out = stepProblems(name, form, { teamRequired: true })
    if (name === 'basics' && !out.name && known.has(String(form.name ?? '').trim().toLowerCase())) out.name = 'taken'
    return Object.fromEntries(Object.entries(out).map(([k, v]) => [k, problemText(t, k, v)]))
  }

  function focusError(errs) {
    const first = Object.keys(errs)[0]
    if (!first) return
    requestAnimationFrame(() => {
      const box = bodyRef.current?.querySelector(`[data-field="${first}"]`)
      const el = box?.querySelector('input, textarea, select, [role="combobox"], [role="radio"], button')
      el?.focus?.()
    })
  }

  function go(to) {
    setStep(to)
    setFurthest((cur) => Math.max(cur, to))
  }

  function next() {
    const errs = clientProblems(stepName, f)
    if (Object.keys(errs).length) {
      setErrors((cur) => ({ ...cur, ...errs }))
      focusError(errs)
      return
    }
    go(Math.min(step + 1, 2))
  }

  function jump(name) {
    const to = QS_STEPS.indexOf(name)
    if (to < 0) return
    if (locked && to < 3) return
    go(to)
  }

  async function close() {
    if (savingRef.current) return
    if (!locked && isQuickDirty(f, initialQuick)) {
      const ok = await showConfirm({
        title: t('dbq.form.discardTitle'), message: t('dbq.form.discardMsg'),
        confirmText: t('dbq.form.discard'), cancelText: t('dbq.form.keepEditing'), variant: 'danger',
      })
      if (!ok) return
    }
    onClose?.()
  }

  function advanced() {
    if (locked || savingRef.current) return
    onAdvanced?.(toLongForm(initialForm, f))
  }

  function finishCreated(row, key, recovered = false) {
    keyRef.current = key || null
    setCreated({ row, hasKey: !!key, recovered })
    setErrors({}); setBanner(null); setUnsure(null)
    onCreated?.(row)
    go(3)
  }

  async function resolveUnsure() {
    const name = String(f.name ?? '').trim()
    setUnsure('checking')
    let res = null
    try { res = await api.monitoring.getHeartbeatMonitors() } catch { res = null }
    if (!aliveRef.current) return
    if (!(res?.success && Array.isArray(res.data))) { setUnsure('unreadable'); return }
    const row = findByName(res.data, name)
    if (!row) { setUnsure('notFound'); return }
    // Ad zaten önceden görünen bir izlemenindi ya da başka takımda → bizim oluşturduğumuz değil.
    if (knownAtCreateRef.current.has(name.toLowerCase()) || String(row.team_id ?? '') !== String(f.teamId ?? '')) { setUnsure('taken'); return }
    finishCreated(normalizeRow(row), null, true)
  }

  async function create() {
    if (savingRef.current || locked) return
    const errs = { ...clientProblems('basics', f), ...clientProblems('schedule', f) }
    if (Object.keys(errs).length) {
      setErrors(errs)
      const to = firstErrorStep(errs)
      if (to) go(QS_STEPS.indexOf(to))
      focusError(errs)
      return
    }
    const long = toLongForm(initialForm, f)
    knownAtCreateRef.current = known
    savingRef.current = true
    setSaving(true); setBanner(null); setUnsure(null)
    try {
      const noc = await nocConfirm.ask({ type: 'HEARTBEAT', monitorId: null, nocNotify: !!long.nocNotify, locked: false, groupIds: long.nocGroupIds })
      if (!noc) return
      const form = noc.apply(long)
      const body = { ...toPayload(form), generate_key: true }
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
        noc.done(row?.id)
        finishCreated(row, out.key)
        return
      }
      if (isUnsureResult(res)) { await resolveUnsure(); return }
      const server = serverFieldErrors(res)
      const mapped = {}
      const others = []
      for (const [k, v] of Object.entries(server.fields || {})) {
        const root = rootField(k)
        if (root && Object.prototype.hasOwnProperty.call(errorsMapKeys, root)) mapped[root] = v
        else others.push(v)
      }
      if (Object.keys(mapped).length) {
        setErrors(mapped)
        const to = firstErrorStep(mapped)
        if (to && to !== 'create') go(QS_STEPS.indexOf(to))
        focusError(mapped)
      }
      if (others.length || !Object.keys(mapped).length) setBanner(others.length ? others.join(' · ') : (res?.error || t('hbm.page.saveFailed')))
    } finally {
      savingRef.current = false
      if (aliveRef.current) setSaving(false)
    }
  }

  const preset = presetSchedule(f)
  const urlInfo = useMemo(() => absolutePingUrl(created?.row?.ping_url || ''), [created])

  const footer = (
    <div className="flex w-full min-w-0 flex-wrap items-center justify-between gap-2">
      <div className="flex min-w-0 flex-wrap gap-2">
        {!locked && onAdvanced && (
          <Button type="button" variant="ghost" data-slot="hbm-qs-advanced" disabled={saving} onClick={advanced} className="pointer-coarse:h-10">
            <SlidersHorizontal aria-hidden="true" />{t('dbq.wiz.advanced')}
          </Button>
        )}
      </div>
      <div className="flex min-w-0 flex-wrap justify-end gap-2">
        {step > 0 && step < 3 && (
          <Button type="button" variant="outline" data-slot="hbm-qs-back" disabled={saving} onClick={() => go(step - 1)} className="pointer-coarse:h-10">
            <ArrowLeft aria-hidden="true" />{t('dbq.wiz.back')}
          </Button>
        )}
        {step === 4 && (
          <Button type="button" variant="outline" data-slot="hbm-qs-back-key" onClick={() => go(3)} className="pointer-coarse:h-10">
            <ArrowLeft aria-hidden="true" />{t('hbm.qs.backToKey')}
          </Button>
        )}
        {step < 2 && (
          <Button type="button" data-slot="hbm-qs-next" onClick={next} className="pointer-coarse:h-10">
            {t('dbq.wiz.next')}<ArrowRight aria-hidden="true" />
          </Button>
        )}
        {step === 2 && (
          <Button type="button" data-slot="hbm-qs-create" disabled={saving || unsure === 'checking'} onClick={create} className="pointer-coarse:h-10">
            {saving ? <Spinner size={14} inline decorative /> : <Zap aria-hidden="true" />}
            {t(unsure === 'notFound' ? 'hbm.qs.createAgain' : 'hbm.qs.create')}
          </Button>
        )}
        {step === 3 && (
          <Button type="button" data-slot="hbm-qs-to-signal" onClick={() => go(4)} className="pointer-coarse:h-10">
            {t('hbm.qs.waitSignal')}<ArrowRight aria-hidden="true" />
          </Button>
        )}
        {step === 4 && (
          <Button type="button" data-slot="hbm-qs-done" onClick={() => onClose?.()} className="pointer-coarse:h-10">
            <Check aria-hidden="true" />{t('hbm.qs.done')}
          </Button>
        )}
      </div>
    </div>
  )

  return (
    <ModalShell open={open} onClose={close} title={t('hbm.qs.title')} icon={Zap} size="lg" scrollBody busy={saving}
      dismissOnBackdrop={false} dismissOnEscape={false} bodyRef={bodyRef} footer={footer} className={PHONE_FULLSCREEN}>
      <div data-slot="hbm-quick-setup" data-step={stepName} className="flex min-w-0 flex-col gap-4">
        <StepIndicator t={t} step={step} furthest={furthest} counts={counts} locked={locked} onJump={jump} disabled={saving} />
        <div className="flex min-w-0 flex-col gap-1">
          <h3 ref={headingRef} tabIndex={-1} data-slot="hbm-qs-heading" className="m-0 text-base font-semibold outline-none">
            {t(`hbm.qs.step.${stepName}`)}
          </h3>
          <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">{t(`hbm.qs.stepHint.${stepName}`)}</p>
        </div>

        {stepName === 'basics' && (
          <BasicsStep t={t} f={f} update={update} errors={errors} teamOptions={teamOptions} canPickTeam={canPickTeam}
            fixedTeamName={fixedTeamName} teamGroups={teamGroups} teamTags={teamTags} />
        )}
        {stepName === 'schedule' && <ScheduleStep t={t} f={f} update={update} setF={setF} errors={errors} preset={preset} />}
        {stepName === 'create' && (
          <CreateStep t={t} f={f} preset={preset} teamOptions={teamOptions} fixedTeamName={fixedTeamName}
            banner={banner} unsure={unsure} onRecheck={resolveUnsure} errors={errors} />
        )}
        {stepName === 'key' && created && (
          <section data-slot="hbm-qs-key" className="flex min-w-0 flex-col gap-3">
            {created.hasKey ? (
              <>
                <AlertBanner tone="warning" title={t('hbm.reveal.onceTitle')}>{t('hbm.qs.keyOnce')}</AlertBanner>
                <CodeBlock slot="hbm-qs-key-value" title={t('hbm.reveal.keyLabel')} code={keyRef.current} copyLabel={t('hbm.reveal.copyKey')} />
                <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.reveal.storeHint', KEY_ENV)}</p>
              </>
            ) : (
              <AlertBanner tone="info" title={t(created.recovered ? 'hbm.qs.recoveredTitle' : 'hbm.page.noKeyYet')}>
                {t('hbm.qs.keyUnknown')}
              </AlertBanner>
            )}
            {urlInfo.url && (
              <CodeBlock slot="hbm-qs-url" title={t('hbm.conn.pingUrl')} code={urlInfo.url} copyLabel={t('hbm.conn.copyUrl')} />
            )}
            {urlInfo.relative && <p className="m-0 text-xs text-muted-foreground">{t('hbm.conn.relativeNote')}</p>}
            {created.hasKey && (
              <div className="flex items-start gap-2">
                <Checkbox id={realKeyId} checked={useRealKey} onCheckedChange={(v) => setUseRealKey(v === true)} data-slot="hbm-qs-real-key" />
                <Label htmlFor={realKeyId} className="text-sm leading-snug font-normal [overflow-wrap:anywhere]">{t('hbm.key.useInExamples')}</Label>
              </div>
            )}
            <h4 className="m-0 text-sm font-semibold">{t('hbm.ex.title')}</h4>
            <HeartbeatExamples pingUrl={urlInfo.url} keyValue={useRealKey && created.hasKey ? keyRef.current : null} />
          </section>
        )}
        {stepName === 'signal' && created && (
          <SignalStep t={t} row={created.row} onOpenMonitor={onOpenMonitor} />
        )}
        {nocConfirm.dialog}
      </div>
    </ModalShell>
  )
}

/** Sunucu alan hatalarından sihirbazın tanıdığı kök alanlar (adım haritası). */
const errorsMapKeys = Object.freeze({
  name: 1, team_id: 1, group_name: 1, tags: 1, cron_expression: 1, interval_seconds: 1, schedule: 1,
  schedule_mode: 1, windows: 1, blackouts: 1, skip_dates: 1, grace_seconds: 1,
})

function StepIndicator({ t, step, furthest, counts, locked, onJump, disabled }) {
  return (
    <ol data-slot="hbm-qs-steps" aria-label={t('dbq.wiz.stepsLabel')}
      className="m-0 grid list-none grid-cols-2 gap-1.5 p-0 min-[420px]:grid-cols-3 lg:grid-cols-5">
      {QS_STEPS.map((s, i) => {
        const Icon = STEP_ICON[s]
        const state = i === step ? 'current' : i < step || i <= furthest ? 'done' : 'todo'
        const n = Number(counts?.[s]) || 0
        const reachable = locked ? i >= 3 && i <= Math.max(step, furthest) : i <= Math.min(Math.max(step, furthest), 2)
        return (
          <li key={s} data-step={s} data-state={state} aria-current={i === step ? 'step' : undefined} className="min-w-0">
            <Button type="button" variant={i === step ? 'default' : 'outline'} disabled={disabled || !reachable}
              onClick={() => onJump(s)} data-errors={n || undefined}
              aria-label={n === 1 ? t('dbq.wiz.stepInvalid.one', i + 1, t(`hbm.qs.step.${s}`))
                : n ? t('dbq.wiz.stepInvalid', i + 1, t(`hbm.qs.step.${s}`), n) : t('dbq.wiz.stepNumbered', i + 1, t(`hbm.qs.step.${s}`))}
              className={cn('h-auto min-h-9 w-full justify-start gap-1.5 px-2 py-1.5 text-left text-xs whitespace-normal pointer-coarse:min-h-10',
                n && i !== step && 'border-destructive/60 text-destructive', state === 'todo' && 'text-muted-foreground')}>
              <span aria-hidden="true" className={cn('inline-flex size-5 shrink-0 items-center justify-center rounded-full border text-[10px] font-bold tabular-nums',
                i === step ? 'border-primary-foreground/60' : 'border-current')}>
                {state === 'done' && i !== step ? <Check className="size-3" /> : i + 1}
              </span>
              <Icon aria-hidden="true" className="hidden size-3.5 shrink-0 sm:block" />
              <span className="min-w-0 [overflow-wrap:anywhere]">{t(`hbm.qs.step.${s}`)}</span>
              {n > 0 && (
                <span aria-hidden="true" className="ml-auto inline-flex min-w-4 items-center justify-center rounded-full bg-destructive px-1 text-[10px] leading-4 font-bold text-white tabular-nums">{n}</span>
              )}
            </Button>
          </li>
        )
      })}
    </ol>
  )
}

function BasicsStep({ t, f, update, errors, teamOptions, canPickTeam, fixedTeamName, teamGroups, teamTags }) {
  const groupOptions = useMemo(() => {
    const names = new Set((teamGroups || []).map((g) => g?.name).filter(Boolean))
    if (f.groupName) names.add(f.groupName)
    return [...names].sort((a, b) => a.localeCompare(b)).map((n) => ({ value: n, label: n }))
  }, [teamGroups, f.groupName])
  return (
    <FormGrid>
      <FormField full label={t('hbm.form.name')} required name="name" error={errors.name} hint={t('hbm.qs.nameHint')}>
        {({ id, describedBy, invalid }) => (
          <Input id={id} aria-describedby={describedBy} aria-invalid={invalid || undefined} value={f.name} autoFocus
            placeholder={t('hbm.form.namePlaceholder')} data-slot="hbm-qs-name"
            onChange={(e) => update({ name: e.target.value }, ['name'])} />
        )}
      </FormField>
      <FormField label={t('ping.team')} required name="team_id" error={errors.team_id}>
        {({ id }) => canPickTeam
          ? <SearchableSelect id={id} value={f.teamId} onChange={(v) => update({ teamId: v == null ? '' : String(v) }, ['team_id'])}
              options={teamOptions} placeholder={t('hbm.qs.pickTeam')} searchThreshold={2} wrapLabels />
          : <Input id={id} value={fixedTeamName || t('ping.noTeam')} disabled />}
      </FormField>
      <FormField label={t('ping.group')} required name="group_name" error={errors.group_name} hint={t('hbm.qs.groupHint')}>
        {({ id }) => (
          <SearchableSelect id={id} value={f.groupName} onChange={(v) => update({ groupName: v == null ? '' : String(v) }, ['group_name'])}
            options={groupOptions} creatable onCreate={() => {}} searchThreshold={2} placeholder={t('ping.noGroup')} wrapLabels />
        )}
      </FormField>
      <FormSection title={t('mon.tagsTitle')} required name="tags" error={errors.tags} hint={t('mon.tagsHint')}>
        <TagInput value={f.tags} onChange={(v) => update({ tags: v }, ['tags'])} placeholder={t('mon.tagsPlaceholder')} suggestions={teamTags} />
      </FormSection>
    </FormGrid>
  )
}

function ScheduleStep({ t, f, update, setF, errors, preset }) {
  const headingId = useId()
  const summary = preset.schedule ? scheduleText(t, preset.schedule) : null
  const needsTime = f.preset === 'daily' || f.preset === 'weekdays' || f.preset === 'weekly'
  return (
    <div className="flex min-w-0 flex-col gap-4">
      <div data-field="preset" className="flex min-w-0 flex-col gap-2">
        <span id={headingId} className="text-sm font-medium">{t('hbm.qs.presetLabel')}</span>
        <RadioGroup value={f.preset} onValueChange={(v) => update({ preset: v }, ['preset', 'time', 'day', 'cron_expression', 'interval_seconds', 'schedule'])}
          aria-labelledby={headingId} data-slot="hbm-qs-presets" className="grid grid-cols-1 gap-2 sm:grid-cols-2">
          {QS_PRESETS.map((p) => {
            const rid = `${headingId}-${p}`
            return (
              <FieldLabel key={p} htmlFor={rid} className="w-full cursor-pointer" data-preset={p}>
                <ShField orientation="horizontal" className="min-h-10 items-start gap-2 px-3! py-2!">
                  <RadioGroupItem value={p} id={rid} className="mt-0.5" />
                  <FieldContent className="gap-0.5">
                    <FieldTitle className="text-sm">{t(`hbm.qs.preset.${p}`)}</FieldTitle>
                    <FieldDescription className="m-0 text-xs leading-snug [overflow-wrap:anywhere]">{t(`hbm.qs.presetHint.${p}`)}</FieldDescription>
                  </FieldContent>
                </ShField>
              </FieldLabel>
            )
          })}
        </RadioGroup>
      </div>
      {(needsTime || f.preset === 'cron') && (
        <FormGrid>
          {needsTime && (
            <FormField label={t('hbm.qs.time')} required name="time" error={errors.time} hint={t('hbm.qs.timeHint')}>
              {({ id, describedBy, invalid }) => (
                <Input id={id} type="time" step={60} value={f.time} aria-describedby={describedBy} aria-invalid={invalid || undefined}
                  data-slot="hbm-qs-time" onChange={(e) => update({ time: e.target.value }, ['time'])} className="max-w-40" />
              )}
            </FormField>
          )}
          {f.preset === 'weekly' && (
            <FormField label={t('hbm.qs.day')} required name="day" error={errors.day}>
              {({ id }) => (
                <NativeSelect id={id} value={String(f.day)} data-slot="hbm-qs-day" onChange={(e) => update({ day: Number(e.target.value) }, ['day'])}>
                  {DAYS.map((d) => <NativeSelectOption key={d} value={String(d)}>{t(`dbq.sched.dayLong.${d}`)}</NativeSelectOption>)}
                </NativeSelect>
              )}
            </FormField>
          )}
          {f.preset === 'cron' && (
            <FormField full label={t('hbm.qs.cron')} required name="cron_expression" error={errors.cron_expression} hint={t('hbm.qs.cronHint', CRON_MAX)}>
              {({ id, describedBy, invalid }) => (
                <Input id={id} value={f.cron} placeholder="0 3 * * 1-5" spellCheck={false} autoComplete="off"
                  aria-describedby={describedBy} aria-invalid={invalid || undefined} data-slot="hbm-qs-cron" className="font-mono"
                  onChange={(e) => update({ cron: e.target.value }, ['cron_expression'])} />
              )}
            </FormField>
          )}
        </FormGrid>
      )}
      <FormGrid>
        <FormField label={t('hbm.qs.grace')} required name="grace_seconds" error={errors.grace_seconds}
          hint={t('hbm.qs.graceHint', GRACE_MINUTES_MIN, GRACE_MINUTES_MAX)}>
          {({ id, describedBy, invalid }) => (
            <div className="flex min-w-0 flex-wrap items-center gap-2">
              <Input id={id} type="number" inputMode="numeric" min={GRACE_MINUTES_MIN} max={GRACE_MINUTES_MAX} step={1}
                value={f.graceMinutes} aria-describedby={describedBy} aria-invalid={invalid || undefined} data-slot="hbm-qs-grace"
                onChange={(e) => update({ graceMinutes: e.target.value, graceTouched: true }, ['grace_seconds'])} className="w-28" />
              <span className="text-sm text-muted-foreground">{t('hbm.qs.minutes')}</span>
              {f.graceTouched && (
                <Button type="button" variant="ghost" size="sm" data-slot="hbm-qs-grace-auto" className="pointer-coarse:h-10"
                  onClick={() => setF((cur) => withAutoGrace({ ...cur, graceTouched: false }))}>
                  <RotateCcw aria-hidden="true" />{t('hbm.qs.graceAuto')}
                </Button>
              )}
            </div>
          )}
        </FormField>
      </FormGrid>
      {SCHEDULE_EXTRA.some((k) => errors[k]) && (
        <ul data-slot="hbm-qs-schedule-errors" className="m-0 list-disc ps-5 text-sm text-destructive">
          {SCHEDULE_EXTRA.filter((k) => errors[k]).map((k) => <li key={k} data-field={k} className="[overflow-wrap:anywhere]">{errors[k]}</li>)}
        </ul>
      )}
      <div data-slot="hbm-qs-summary" className="flex min-w-0 flex-col gap-1 rounded-md border bg-muted/30 p-3 text-sm">
        <span className="font-medium">{t('hbm.qs.expect')}</span>
        <span data-slot="hbm-qs-schedule-text" className="[overflow-wrap:anywhere]">{summary || '—'}</span>
        {preset.unverified && <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.qs.cronUnverified')}</span>}
      </div>
    </div>
  )
}

function CreateStep({ t, f, preset, teamOptions, fixedTeamName, banner, unsure, onRecheck, errors }) {
  const teamName = teamOptions.find((o) => String(o.value) === String(f.teamId))?.label || fixedTeamName || '—'
  const createErrors = Object.entries(errorsByStep(errors).create || {})
  const rows = [
    ['name', t('hbm.form.name'), String(f.name ?? '').trim() || '—'],
    ['team', t('ping.team'), teamName],
    ['group', t('ping.group'), f.groupName || '—'],
    ['tags', t('mon.tagsTitle'), f.tags || '—'],
    ['schedule', t('hbm.qs.expect'), preset.schedule ? scheduleText(t, preset.schedule) : '—'],
    ['grace', t('hbm.qs.grace'), `${f.graceMinutes} ${t('hbm.qs.minutes')}`],
  ]
  return (
    <div className="flex min-w-0 flex-col gap-3">
      <dl data-slot="hbm-qs-review" className="m-0 grid min-w-0 grid-cols-1 gap-x-4 gap-y-2 rounded-md border p-3 text-sm sm:grid-cols-[auto_1fr]">
        {rows.map(([k, label, value]) => (
          <div key={k} data-row={k} className="contents">
            <dt className="font-medium text-muted-foreground">{label}</dt>
            <dd className="m-0 min-w-0 [overflow-wrap:anywhere]">{value}</dd>
          </div>
        ))}
      </dl>
      <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.qs.createNote')}</p>
      {unsure === 'checking' && (
        <AlertBanner tone="info" icon={Hourglass} title={t('hbm.qs.unsureChecking')}><span data-slot="hbm-qs-unsure" data-state="checking" /></AlertBanner>
      )}
      {unsure === 'notFound' && (
        <AlertBanner tone="warning" title={t('hbm.qs.unsureNotFoundTitle')}>
          <span data-slot="hbm-qs-unsure" data-state="notFound">{t('hbm.qs.unsureNotFound')}</span>
        </AlertBanner>
      )}
      {unsure === 'taken' && (
        <AlertBanner tone="warning" title={t('hbm.qs.unsureTakenTitle')}>
          <span data-slot="hbm-qs-unsure" data-state="taken">{t('hbm.qs.unsureTaken')}</span>
        </AlertBanner>
      )}
      {unsure === 'unreadable' && (
        <AlertBanner tone="warning" title={t('hbm.qs.unsureUnreadableTitle')}
          actions={(
            <Button type="button" size="sm" variant="outline" data-slot="hbm-qs-recheck" onClick={onRecheck} className="pointer-coarse:h-10">
              <RefreshCw aria-hidden="true" />{t('hbm.qs.recheck')}
            </Button>
          )}>
          <span data-slot="hbm-qs-unsure" data-state="unreadable">{t('hbm.qs.unsureUnreadable')}</span>
        </AlertBanner>
      )}
      {banner && <AlertBanner tone="danger" role="alert" title={t('hbm.qs.createProblem')}><span data-slot="hbm-qs-banner">{banner}</span></AlertBanner>}
      {createErrors.length > 0 && (
        <ul data-slot="hbm-qs-create-errors" className="m-0 list-disc ps-5 text-sm text-destructive">
          {createErrors.map(([k, v]) => <li key={k} className="[overflow-wrap:anywhere]">{v}</li>)}
        </ul>
      )}
    </div>
  )
}

/** "İlk sinyal bekleniyor" — 3 sn arayla geçmiş okur, en çok 15 dk; gizli sekmede durur, görünür olunca sürer. */
function SignalStep({ t, row, onOpenMonitor }) {
  const [wait, setWait] = useState({ state: 'waiting', signal: null })
  const [run, setRun] = useState(0)
  const [lastCheckAt, setLastCheckAt] = useState(null)
  const [readProblem, setReadProblem] = useState(false)
  const foundRef = useRef(false)
  const seqRef = useRef(0)
  const id = row?.id

  useEffect(() => {
    if (id == null || foundRef.current) return undefined
    let cancelled = false
    let timer = null
    let ctrl = null
    let paused = false
    const startedAt = Date.now()
    const seq = ++seqRef.current
    setWait({ state: 'waiting', signal: null })
    setReadProblem(false)

    async function tick() {
      timer = null
      if (cancelled || seq !== seqRef.current) return
      const d = waitStep({ startedAt, now: Date.now(), hidden: typeof document !== 'undefined' && document.visibilityState === 'hidden' })
      if (d.action === 'timeout') { setWait({ state: 'timeout', signal: null }); return }
      if (d.action === 'wait') { paused = true; setWait((w) => (w.state === 'paused' ? w : { state: 'paused', signal: null })); return }
      paused = false
      setWait((w) => (w.state === 'waiting' ? w : { state: 'waiting', signal: null }))
      ctrl = new AbortController()
      let res = null
      try {
        res = await api.monitoring.getHeartbeatHistory(id, { page: 0, size: 5 }, { signal: ctrl.signal, timeoutMs: POLL_READ_TIMEOUT_MS })
      } catch {
        res = null
      }
      ctrl = null
      if (cancelled || seq !== seqRef.current) return
      setLastCheckAt(Date.now())
      if (res?.success) {
        setReadProblem(false)
        const sig = firstSignalOf(res.data?.items)
        if (sig) { foundRef.current = true; setWait({ state: 'found', signal: sig }); return }
      } else if (isGone(res)) {
        setWait({ state: 'gone', signal: null })
        return
      } else {
        setReadProblem(true)
      }
      timer = setTimeout(tick, POLL_MS)
    }

    const onVisible = () => {
      if (cancelled || !paused || document.visibilityState !== 'visible') return
      paused = false
      tick()
    }
    document.addEventListener('visibilitychange', onVisible)
    tick()
    return () => {
      cancelled = true
      if (timer) clearTimeout(timer)
      ctrl?.abort()
      document.removeEventListener('visibilitychange', onVisible)
    }
  }, [id, run])

  const sig = wait.signal
  const ok = wait.state === 'found' && String(sig?.signal || '').toUpperCase() !== 'FAIL'
  return (
    <section data-slot="hbm-qs-signal" data-state={wait.state} aria-live="polite" className="flex min-w-0 flex-col gap-3">
      {(wait.state === 'waiting' || wait.state === 'paused') && (
        <div className="flex min-w-0 items-start gap-3 rounded-md border p-3">
          {wait.state === 'waiting' ? <Spinner size={18} decorative /> : <Hourglass aria-hidden="true" className="size-5 shrink-0 text-muted-foreground" />}
          <div className="flex min-w-0 flex-col gap-1 text-sm">
            <span className="font-medium">{t(wait.state === 'paused' ? 'hbm.qs.sig.paused' : 'hbm.qs.sig.waiting')}</span>
            <span className="text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.qs.sig.waitingHint', Math.round(POLL_MS / 1000), Math.round(POLL_MAX_MS / 60_000))}</span>
            {lastCheckAt && <span data-slot="hbm-qs-last-check" className="text-xs text-muted-foreground">{t('hbm.qs.sig.lastCheck', formatDateSec(new Date(lastCheckAt).toISOString()))}</span>}
            {readProblem && <span data-slot="hbm-qs-read-problem" className="text-xs text-warning [overflow-wrap:anywhere]">{t('hbm.qs.sig.readProblem')}</span>}
          </div>
        </div>
      )}
      {wait.state === 'found' && sig && (
        <AlertBanner tone={ok ? 'success' : 'warning'} icon={ok ? CircleCheck : CircleAlert}
          title={t(ok ? 'hbm.qs.sig.foundTitle' : 'hbm.qs.sig.foundFailTitle')}>
          <dl data-slot="hbm-qs-signal-detail" data-signal={sig.signal} className="m-0 grid grid-cols-1 gap-x-3 gap-y-1 text-sm sm:grid-cols-[auto_1fr]">
            <dt className="font-medium">{t('hbm.qs.sig.type')}</dt><dd className="m-0">{t(signalLabelKey(sig.signal))}</dd>
            <dt className="font-medium">{t('hbm.qs.sig.at')}</dt><dd className="m-0">{sig.received_at ? formatDateSec(sig.received_at) : '—'}</dd>
            {sig.run_id && <><dt className="font-medium">{t('hbm.qs.sig.runId')}</dt><dd className="m-0 [overflow-wrap:anywhere]">{sig.run_id}</dd></>}
            {sig.exit_code != null && <><dt className="font-medium">{t('hbm.qs.sig.exitCode')}</dt><dd className="m-0 tabular-nums">{sig.exit_code}</dd></>}
            {sig.message && <><dt className="font-medium">{t('hbm.qs.sig.message')}</dt><dd className="m-0 [overflow-wrap:anywhere] whitespace-pre-wrap">{sig.message}</dd></>}
          </dl>
        </AlertBanner>
      )}
      {wait.state === 'timeout' && (
        <AlertBanner tone="warning" icon={Hourglass} title={t('hbm.qs.sig.timeoutTitle', Math.round(POLL_MAX_MS / 60_000))}>
          <ul className="m-0 list-disc ps-5 text-sm">
            <li>{t('hbm.qs.sig.check1')}</li>
            <li>{t('hbm.qs.sig.check2', KEY_ENV)}</li>
            <li>{t('hbm.qs.sig.check3')}</li>
            <li>{t('hbm.qs.sig.check4')}</li>
          </ul>
        </AlertBanner>
      )}
      {wait.state === 'gone' && (
        <AlertBanner tone="warning" title={t('hbm.qs.sig.goneTitle')}>{t('hbm.qs.sig.gone')}</AlertBanner>
      )}
      <div className="flex min-w-0 flex-wrap gap-2">
        {wait.state === 'timeout' && (
          <Button type="button" variant="outline" size="sm" data-slot="hbm-qs-wait-again" className="pointer-coarse:h-10" onClick={() => setRun((n) => n + 1)}>
            <RefreshCw aria-hidden="true" />{t('hbm.qs.sig.waitAgain')}
          </Button>
        )}
        <HeartbeatGuideButton monitor={row} openSection="trouble" slot="hbm-qs-guide-trouble" label={t('hbm.qs.sig.troubleGuide')} />
        {wait.state === 'found' && onOpenMonitor && (
          <Button type="button" variant="outline" size="sm" data-slot="hbm-qs-open-monitor" className="pointer-coarse:h-10" onClick={() => onOpenMonitor(row)}>
            {t('hbm.qs.openMonitor')}<ArrowRight aria-hidden="true" />
          </Button>
        )}
      </div>
    </section>
  )
}
