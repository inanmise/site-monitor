import { useEffect, useId, useRef, useState } from 'react'
import { CalendarClock, Hourglass, Pause, Trash2 } from 'lucide-react'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import { usePermissions } from '../../../contexts/PermissionsProvider.jsx'
import { useToast } from '../../ui/Toast.jsx'
import { useDialog } from '../../ui/Dialog.jsx'
import ModalShell from '../../ui/ModalShell.jsx'
import AlertBanner from '../../ui/AlertBanner.jsx'
import SimpleTooltip from '../../ui/SimpleTooltip.jsx'
import Field from '../../ui/Field.jsx'
import DateTimeField from '../../ui/DateTimeField.jsx'
import { MON_ACT } from '../../ui/CheckRunning.jsx'
import { useScheduleText } from '../../maintenance/maintenanceUi.jsx'
import {
  MAX_AHEAD_DAYS, PAUSE_MODES, REASON_MAX, canOfferPause, choiceProblem, parseInstant, pausePlanTypeOf, resumeAtOf,
  scheduleBody, scheduleOutcome, failReasonKey,
} from './pausePlanModel.js'
import { notifyPauseChanged } from './pausePlanStore.js'
import { usePausePlan } from './usePausePlan.js'
import { Button } from '@/components/shadcn/button'
import { Textarea } from '@/components/shadcn/textarea'
import { ToggleGroup, ToggleGroupItem } from '@/components/shadcn/toggle-group'
import {
  DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuLabel, DropdownMenuSeparator, DropdownMenuTrigger,
} from '@/components/shadcn/dropdown-menu'
import { cn } from '@/lib/utils'

const pad = (n) => String(n).padStart(2, '0')
/** Date → sunucunun UTC ISO'su (bölge eki yok) — DateTimeField sözleşmesi. */
function toIso(d) {
  return `${d.getUTCFullYear()}-${pad(d.getUTCMonth() + 1)}-${pad(d.getUTCDate())}T${pad(d.getUTCHours())}:${pad(d.getUTCMinutes())}:00`
}

/**
 * Süreli duraklatma (İ2 §7, 2026-12-03) — izleme kartında ve ayrıntı penceresinde TEK düğme. Etkin izlemede menü
 * "1 saat / 1 gün / 1 hafta / belirli bir tarihe kadar / süresiz duraklat" der; seçim onay penceresini (isteğe bağlı neden)
 * açar ve `POST /monitoring/pause-plans/{tür}/{id}` izlemeyi duraklatıp devam anını planlar. Duraklatılmış izlemede menü
 * "otomatik devam planla / kaldır" der. Plan sunucuda — tarayıcı kapalıyken de o anda izleme kendiliğinden devam eder.
 *
 * <p>Düğme YALNIZ yazabilen kullanıcıya çizilir (`canOfferPause`: izin + satırın `can_edit`'i); karar yine sunucunun.
 *
 * @param type    7/24 tür adı (kartın `noc.type`) — sertifika / erişilebilirlik desteklenmez (çizilmez)
 * @param monitor izleme satırı (`id`, `name`, `active`, `can_edit`)
 * @param variant 'icon' (kart / pencere başlığı) | 'button'
 * @param rowLabel erişilebilir adın satır kısmı
 * @param canEditRow sayfanın satır yazma kararı (`noc.canEdit`); false → çizilmez
 */
export default function TimedPauseAction({ type, monitor, variant = 'icon', rowLabel, className, canEditRow }) {
  const { canEdit } = usePermissions()
  const t = pausePlanTypeOf(type)
  if (canEditRow === false) return null
  if (!canOfferPause({ type: t, monitor, canEdit })) return null
  return <TimedPauseMenu type={t} monitor={monitor} variant={variant} rowLabel={rowLabel} className={className} />
}

function TimedPauseMenu({ type, monitor, variant, rowLabel, className }) {
  const t = useT()
  const toast = useToast()
  const { showConfirm } = useDialog()
  const { dateTimeOf } = useScheduleText()
  const paused = monitor.active === false
  const { status, plan } = usePausePlan(type, monitor.id, paused)
  const [dialog, setDialog] = useState(null)   // { mode }
  const [cancelling, setCancelling] = useState(false)
  const alive = useRef(true)
  useEffect(() => { alive.current = true; return () => { alive.current = false } }, [])

  const name = rowLabel || monitor.name || ''
  const label = paused ? t('pause.planAction') : t('pause.action')
  const named = name ? t('a11y.rowAction', name, label) : label
  const planAt = plan ? parseInstant(plan.resume_at) : null

  async function removePlan() {
    if (cancelling) return
    if (!await showConfirm({
      title: t('pause.removeTitle'), message: t('pause.removeConfirm', name), confirmText: t('pause.remove'), variant: 'warning',
    })) return
    setCancelling(true)
    let res = null
    try {
      res = await api.monitoring.pausePlans.cancel(type, monitor.id)
    } catch {
      res = null
    } finally {
      if (alive.current) setCancelling(false)
    }
    if (!alive.current) return
    const o = scheduleOutcome(res)
    if (o.kind === 'ok') {
      toast.success(t('pause.removed'))
      notifyPauseChanged(type, monitor.id, false)
    } else {
      toast.error(o.kind === 'unsupported' ? t('pause.unsupported') : (o.message || t('pause.failed')))
    }
  }

  const trigger = variant === 'button'
    ? (
      <Button type="button" variant="outline" size="sm" data-slot="timed-pause-trigger" data-paused={paused ? 'true' : undefined}
        className={cn('h-9 pointer-coarse:h-10', className)} aria-label={named}>
        <Hourglass aria-hidden="true" />{label}
      </Button>
    )
    : (
      <Button type="button" variant="outline" size="icon-sm" data-slot="timed-pause-trigger" data-paused={paused ? 'true' : undefined}
        className={cn(MON_ACT, 'pointer-coarse:size-10', className)} aria-label={named}>
        <Hourglass size={13} aria-hidden="true" />
      </Button>
    )

  return (
    // Kart bir "uzatılmış düğme": menü tıklaması kartın ayrıntısını açmasın
    <span data-slot="timed-pause" className="inline-flex" onClick={(e) => e.stopPropagation()}>
      <DropdownMenu>
        {variant === 'button'
          ? <DropdownMenuTrigger asChild>{trigger}</DropdownMenuTrigger>
          : <SimpleTooltip content={label}><DropdownMenuTrigger asChild>{trigger}</DropdownMenuTrigger></SimpleTooltip>}
        <DropdownMenuContent align="end" className="w-[min(20rem,calc(100vw-2rem))]" data-slot="timed-pause-menu">
          <DropdownMenuLabel className="whitespace-normal [overflow-wrap:anywhere]">
            {paused ? t('pause.menuPausedLabel') : t('pause.menuLabel')}
          </DropdownMenuLabel>
          {PAUSE_MODES.filter((m) => !(paused && m === 'indefinite')).map((m) => (
            <DropdownMenuItem key={m} data-slot="timed-pause-option" data-mode={m} className="pointer-coarse:min-h-10"
              onSelect={() => setDialog({ mode: m })}>
              {m === 'date' ? <CalendarClock aria-hidden="true" /> : m === 'indefinite' ? <Pause aria-hidden="true" /> : <Hourglass aria-hidden="true" />}
              {t((paused ? 'pause.optPaused.' : 'pause.opt.') + m)}
            </DropdownMenuItem>
          ))}
          {paused && status === 'loading' && (
            <DropdownMenuItem disabled className="pointer-coarse:min-h-10" data-slot="timed-pause-status">{t('pause.planLoading')}</DropdownMenuItem>
          )}
          {paused && status === 'failed' && (
            <DropdownMenuItem disabled className="whitespace-normal pointer-coarse:min-h-10" data-slot="timed-pause-status">{t('pause.planFailed')}</DropdownMenuItem>
          )}
          {paused && plan && (
            <>
              <DropdownMenuSeparator />
              <DropdownMenuItem disabled className="whitespace-normal [overflow-wrap:anywhere] pointer-coarse:min-h-10" data-slot="timed-pause-current">
                {planAt ? t('pause.currentPlan', dateTimeOf(planAt.getTime())) : t('pause.currentPlanUnknown')}
              </DropdownMenuItem>
              <DropdownMenuItem variant="destructive" data-slot="timed-pause-remove" className="pointer-coarse:min-h-10"
                disabled={cancelling} onSelect={removePlan}>
                <Trash2 aria-hidden="true" />{t('pause.remove')}
              </DropdownMenuItem>
            </>
          )}
        </DropdownMenuContent>
      </DropdownMenu>
      {dialog && (
        <TimedPauseDialog type={type} monitor={monitor} name={name} paused={paused} initialMode={dialog.mode}
          existing={plan} onClose={() => setDialog(null)}
          onDone={(choice, res) => {
            setDialog(null)
            const at = resumeAtOf(choice)
            const indefinite = choice.mode === 'indefinite'
            toast.success(indefinite ? t('pause.doneIndefinite', name)
              : t(paused ? 'pause.donePlanned' : 'pause.done', name, at ? dateTimeOf(at.getTime()) : '—'))
            notifyPauseChanged(type, monitor.id, res?.data?.active ?? false)
          }} />
      )}
    </span>
  )
}

function TimedPauseDialog({ type, monitor, name, paused, initialMode, existing, onClose, onDone }) {
  const t = useT()
  const { dateTimeOf } = useScheduleText()
  const labelId = useId()
  const [mode, setMode] = useState(initialMode)
  const [date, setDate] = useState(() => {
    const prev = existing ? parseInstant(existing.resume_at) : null
    const base = prev && prev.getTime() > Date.now() + 60_000 ? prev : new Date(Date.now() + 2 * 3600_000)
    return toIso(base)
  })
  const [reason, setReason] = useState(existing?.reason || '')
  const [errors, setErrors] = useState({})
  const [serverError, setServerError] = useState(null)
  const [unsupported, setUnsupported] = useState(false)
  const [saving, setSaving] = useState(false)
  const savingRef = useRef(false)
  const alive = useRef(true)
  useEffect(() => { alive.current = true; return () => { alive.current = false } }, [])

  const modes = PAUSE_MODES.filter((m) => !(paused && m === 'indefinite'))
  const choice = { mode, date, reason }
  const at = resumeAtOf(choice)
  const minDate = toIso(new Date(Date.now() + 2 * 60_000))
  const maxDate = toIso(new Date(Date.now() + MAX_AHEAD_DAYS * 86_400_000))

  async function submit() {
    if (savingRef.current) return
    const p = choiceProblem(choice)
    const e = {}
    if (p === 'reason_long') e.reason = t('pause.err.reasonLong', REASON_MAX)
    else if (p === 'date_required') e.date = t('pause.err.dateRequired')
    else if (p === 'date_past') e.date = t('pause.err.datePast')
    else if (p === 'date_too_far') e.date = t('pause.err.dateTooFar', MAX_AHEAD_DAYS)
    setErrors(e)
    if (Object.keys(e).length) return
    setServerError(null)
    savingRef.current = true
    setSaving(true)
    let res = null
    try {
      res = await api.monitoring.pausePlans.schedule(type, monitor.id, scheduleBody(choice))
    } catch {
      res = null
    } finally {
      savingRef.current = false
      if (alive.current) setSaving(false)
    }
    if (!alive.current) return
    const o = scheduleOutcome(res)
    if (o.kind === 'ok') { onDone(choice, res); return }
    if (o.kind === 'unsupported') { setUnsupported(true); return }
    if (o.kind === 'pausedNoPlan') {
      // izleme ŞİMDİ duraklatılmış: kart güncellenir; pencere açık kalır, kullanıcı planı yeniden kurabilir
      notifyPauseChanged(type, monitor.id, false)
      setServerError(o.message || t('pause.pausedNoPlan'))
      return
    }
    if (o.kind === 'field' && (o.field === 'minutes' || o.field === 'resume_at')) { setErrors({ date: o.message || t('pause.err.datePast') }); return }
    if (o.kind === 'field' && o.field === 'reason') { setErrors({ reason: o.message || t('pause.err.reasonLong', REASON_MAX) }); return }
    setServerError(o.message || (res ? t('pause.failed') : t('pause.unsure')))
  }

  return (
    <ModalShell open onClose={onClose} busy={saving} dismissOnBackdrop={false} scrollBody size="md" icon={Hourglass}
      title={paused ? t('pause.planTitle') : t('pause.title')}
      footer={<>
        <Button variant="secondary" onClick={onClose}>{t('pause.cancel')}</Button>
        <Button onClick={submit} disabled={saving || unsupported} aria-busy={saving || undefined} data-slot="timed-pause-submit">
          <Hourglass aria-hidden="true" />{saving ? '…' : (paused ? t('pause.savePlan') : t('pause.submit'))}
        </Button>
      </>}>
      {unsupported && <div data-slot="timed-pause-unsupported" className="mb-3"><AlertBanner tone="warning">{t('pause.unsupported')}</AlertBanner></div>}
      {serverError && <AlertBanner tone="danger" role="alert" title={t('pause.failedTitle')}>{serverError}</AlertBanner>}
      <p className="mt-0 mb-3 text-[0.86em] text-muted-foreground">{paused ? t('pause.planHint') : t('pause.hint')}</p>

      <div data-slot="timed-pause-target" className="mb-3.5 rounded-lg border bg-muted/30 px-3.5 py-2.5 text-sm">
        <div className="text-xs font-semibold tracking-wide text-muted-foreground uppercase">{t('pause.target')}</div>
        <div className="mt-0.5 font-semibold [overflow-wrap:anywhere]">{name || '—'}</div>
      </div>

      <div className="mb-3.5 flex flex-col gap-1.5">
        <span id={labelId} className="text-sm font-medium">{t('pause.durationLabel')}</span>
        <ToggleGroup type="single" variant="outline" size="sm" spacing={2} value={mode}
          onValueChange={(v) => { if (v) { setMode(v); setErrors({}) } }} aria-labelledby={labelId} disabled={saving}
          data-slot="timed-pause-modes" className="grid w-full grid-cols-2 sm:flex sm:w-fit sm:flex-wrap">
          {modes.map((m) => (
            <ToggleGroupItem key={m} value={m} data-mode={m} className="h-10 px-3 text-xs whitespace-normal sm:h-8 sm:pointer-coarse:h-10">
              {t('pause.mode.' + m)}
            </ToggleGroupItem>
          ))}
        </ToggleGroup>
      </div>

      {mode === 'date' && (
        <Field label={t('pause.dateLabel')} error={errors.date} hint={t('pause.dateHint', MAX_AHEAD_DAYS)}>
          {({ id, describedBy, invalid }) => (
            <div data-slot="timed-pause-date">
              <DateTimeField id={id} value={date} min={minDate} max={maxDate} invalid={invalid} describedBy={describedBy}
                onChange={(v) => { setDate(v); if (errors.date) setErrors((x) => ({ ...x, date: undefined })) }} />
            </div>
          )}
        </Field>
      )}

      {mode !== 'indefinite' && (
        <Field label={t('pause.reason')} error={errors.reason} hint={t('pause.reasonCount', reason.trim().length, REASON_MAX)}>
          {({ id, describedBy, invalid }) => (
            <Textarea id={id} data-slot="timed-pause-reason" rows={2} value={reason} aria-invalid={invalid} aria-describedby={describedBy}
              placeholder={t('pause.reasonPh')} onChange={(e) => { setReason(e.target.value); if (errors.reason) setErrors((x) => ({ ...x, reason: undefined })) }} />
          )}
        </Field>
      )}

      <div data-slot="timed-pause-summary" className="rounded-md bg-muted/50 px-3 py-2 text-[0.86em] leading-relaxed [overflow-wrap:anywhere]">
        {mode === 'indefinite'
          ? t('pause.summaryIndefinite')
          : at ? t(paused ? 'pause.summaryPlanned' : 'pause.summary', dateTimeOf(at.getTime())) : t('pause.summaryUnknown')}
        {!paused && <span className="mt-1 block text-muted-foreground">{t('pause.summaryAlarms')}</span>}
      </div>
    </ModalShell>
  )
}

/**
 * Duraklatılmış kartın / pencerenin notu: "Otomatik devam: 3 Ara 14:00" (İ2 §7). Plan yok, okunamadı ya da eski sunucu →
 * hiçbir şey çizilmez ("plan yok" diye yanlış söz verilmez). Devam başarısız olduysa (FAILED) uyarı tonunda söyler.
 */
export function PausePlanNote({ type, id, className }) {
  const t = useT()
  const { dateTimeOf } = useScheduleText()
  const pt = pausePlanTypeOf(type)
  const { plan } = usePausePlan(pt, id, !!pt && id != null)
  if (!plan) return null
  const at = parseInstant(plan.resume_at)
  const failed = plan.state === 'FAILED'
  // Başarısız planın nedeni kartta GÖRÜNÜR (inceleme 2026-12-03, ŞÜPHELİ-4) — yalnız ipucunda kalırsa dokunmatikte okunmaz.
  // sunucu yalnız neden KODU gönderir (ör. PERMISSION) — burada TR / EN cümleye çevrilir, ham metin basılmaz
  const reasonKey = failed ? failReasonKey(plan.last_error) : null
  const failReason = reasonKey ? t(reasonKey) : null
  const text = failed
    ? (failReason ? t('pause.noteFailedReason', failReason) : t('pause.noteFailed'))
    : at ? t('pause.note', dateTimeOf(at.getTime())) : t('pause.currentPlanUnknown')
  const tip = [plan.reason && t('pause.noteReason', plan.reason), plan.paused_by && t('pause.noteBy', plan.paused_by)]
    .filter(Boolean).join(' · ')
  const body = (
    <span data-slot="monitor-pause-plan" data-state={failed ? 'failed' : 'planned'}
      className={cn('inline-flex min-w-0 items-center gap-1 rounded-md border px-1.5 py-0.5 text-[11px] font-medium',
        failed ? 'border-amber-500/40 text-amber-700 dark:text-amber-300' : 'text-muted-foreground', className)}>
      <CalendarClock aria-hidden="true" className="size-3 shrink-0" />
      <span className="min-w-0 [overflow-wrap:anywhere]">{text}</span>
    </span>
  )
  return tip ? <SimpleTooltip content={tip}>{body}</SimpleTooltip> : body
}
