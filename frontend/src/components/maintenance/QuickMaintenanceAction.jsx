import { useCallback, useEffect, useRef, useState } from 'react'
import { CircleStop, Wrench } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { usePermissions } from '../../contexts/PermissionsProvider.jsx'
import { useToast } from '../ui/Toast.jsx'
import { useDialog } from '../ui/Dialog.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import SimpleTooltip from '../ui/SimpleTooltip.jsx'
import Field from '../ui/Field.jsx'
import { MON_ACT } from '../ui/CheckRunning.jsx'
import { DurationPicker } from './MaintenanceEditor.jsx'
import { useScheduleText } from './maintenanceUi.jsx'
import { parseIso } from './maintenanceSchedule.js'
import {
  DEFAULT_MAX_MINUTES, QUICK_DESCRIPTION_MAX, QUICK_PRESETS, canOfferQuickMaintenance, endNowPlan, noteError,
  previewState, quickBody, quickWindowName,
} from './quickMaintenanceModel.js'
import { Button } from '@/components/shadcn/button'
import { Textarea } from '@/components/shadcn/textarea'
import {
  DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuLabel, DropdownMenuSeparator, DropdownMenuTrigger,
} from '@/components/shadcn/dropdown-menu'
import { cn } from '@/lib/utils'

/**
 * "Bakıma al" (İ1 madde 1, 2026-12-03) — izleme kartı, izleme ayrıntı penceresi ve alarm penceresinde TEK düğme:
 * menüden 30 dk / 1 sa / 2 sa / 4 sa ya da özel süre seçilir, onay penceresi (isteğe bağlı not + bu hedefte susacak
 * izlemeler) açılır, mevcut `POST /monitoring/maintenance/quick` ucuna gider. Hedef zaten bakımdaysa menü "Bakımı şimdi bitir"
 * der (Bakım Pencereleri sayfasıyla aynı kural, `endNowPlan`).
 *
 * <p>Düğme YALNIZ sunucu kabul edecekse çizilir (`canOfferQuickMaintenance`: izin + global yönetici ya da izlemenin takımı
 * yönetim kapsamında); asıl karar yine sunucunun — önizleme `can_start` false ise başlat kilitli ve nedeni yazılı.
 *
 * @param target  {type, target, name} — `maintenanceTargets.js` üretir; null ise hiçbir şey çizilmez
 * @param teamId  izlemenin (alarmın) takımı — kapsam ön kontrolü
 * @param variant 'icon' (kart / pencere başlığı, ipuçlu ikon) | 'button' (alarm penceresi, etiketli)
 * @param onChanged bakım başlatıldı / bitirildi — çağıran listeyi tazeleyebilir
 */
export default function QuickMaintenanceAction({ target, teamId, variant = 'icon', className, onChanged }) {
  const { canEdit, scope } = usePermissions()
  if (!target || !canOfferQuickMaintenance({ canManage: canEdit('maintenance.manage'), scope, teamId })) return null
  return <QuickMaintenanceMenu target={target} variant={variant} className={className} onChanged={onChanged} />
}

function QuickMaintenanceMenu({ target, variant, className, onChanged }) {
  const t = useT()
  const toast = useToast()
  const { showConfirm } = useDialog()
  const { minutes: fmtMinutes, dateTimeOf } = useScheduleText()
  const [menuOpen, setMenuOpen] = useState(false)
  const [dialog, setDialog] = useState(null)          // { minutes } — onay penceresi açık
  const [preview, setPreview] = useState({ kind: 'idle' })
  const seq = useRef(0)
  const abortRef = useRef(null)
  const alive = useRef(true)

  useEffect(() => {
    alive.current = true
    return () => { alive.current = false; abortRef.current?.abort() }
  }, [])

  const loadPreview = useCallback(async () => {
    const my = ++seq.current
    abortRef.current?.abort()
    const ctrl = new AbortController()
    abortRef.current = ctrl
    setPreview((p) => (p.kind === 'ok' ? { ...p, refreshing: true } : { kind: 'loading' }))
    let res = null
    try {
      res = await api.monitoring.maintenance.quickPreview(
        { targets: [{ type: target.type, target: target.target, name: target.name }] }, { signal: ctrl.signal })
    } catch { res = null }
    if (!alive.current || my !== seq.current) return
    setPreview(previewState(res))
  }, [target.type, target.target, target.name])

  function onMenuOpenChange(open) {
    setMenuOpen(open)
    if (open) loadPreview()
  }

  function openDialog(minutes) {
    setDialog({ minutes })
    if (preview.kind !== 'ok' && preview.kind !== 'loading') loadPreview()
  }

  async function endNow(w) {
    const recurring = !!w.recurrence && w.recurrence !== 'NONE'
    if (!await showConfirm({
      title: t('mw.endNow'), message: recurring ? t('mw.endNowRecurringConfirm', w.name) : t('mw.endNowConfirm', w.name),
      confirmText: t('mw.endNow'), variant: 'warning',
    })) return
    const plan = endNowPlan(w)
    let res = null
    try {
      res = plan.kind === 'pause'
        ? await api.monitoring.maintenance.pause(w.id)
        : await api.monitoring.maintenance.update(w.id, { durationMinutes: plan.durationMinutes })
    } catch { res = null }
    if (!alive.current) return
    if (!res?.success) { toast.error(res?.error || t('qm.endFailed')); return }
    toast.success(t('mw.ended'))
    loadPreview()
    onChanged?.()
  }

  const label = t('qm.action')
  const named = t('qm.actionFor', target.name)
  const active = preview.kind === 'ok' ? preview.active : []
  const trigger = variant === 'button'
    ? (
      <Button type="button" variant="outline" size="sm" data-slot="quick-maintenance-trigger"
        className={cn('h-9 pointer-coarse:h-10', className)} aria-label={named}>
        <Wrench aria-hidden="true" />{label}
      </Button>
    )
    : (
      <Button type="button" variant="outline" size="icon-sm" data-slot="quick-maintenance-trigger"
        className={cn(MON_ACT, 'pointer-coarse:size-10', className)} aria-label={named}>
        <Wrench size={13} aria-hidden="true" />
      </Button>
    )

  return (
    // Kart bir "uzatılmış düğme": menü tıklaması kartın detayını açmasın
    <span data-slot="quick-maintenance" className="inline-flex" onClick={(e) => e.stopPropagation()}>
      <DropdownMenu open={menuOpen} onOpenChange={onMenuOpenChange}>
        {variant === 'button'
          ? <DropdownMenuTrigger asChild>{trigger}</DropdownMenuTrigger>
          : <SimpleTooltip content={label}><DropdownMenuTrigger asChild>{trigger}</DropdownMenuTrigger></SimpleTooltip>}
        <DropdownMenuContent align="end" className="w-[min(20rem,calc(100vw-2rem))]" data-slot="quick-maintenance-menu">
          <DropdownMenuLabel className="whitespace-normal [overflow-wrap:anywhere]">{t('qm.menuLabel')}</DropdownMenuLabel>
          {QUICK_PRESETS.map((m) => (
            <DropdownMenuItem key={m} data-slot="quick-maintenance-preset" data-minutes={m}
              className="pointer-coarse:min-h-10" onSelect={() => openDialog(m)}>
              {fmtMinutes(m)}
            </DropdownMenuItem>
          ))}
          <DropdownMenuItem data-slot="quick-maintenance-custom" className="pointer-coarse:min-h-10" onSelect={() => openDialog(null)}>
            {t('qm.custom')}
          </DropdownMenuItem>
          {preview.kind === 'loading' && (
            <DropdownMenuItem disabled className="pointer-coarse:min-h-10" data-slot="quick-maintenance-status">{t('qm.previewLoading')}</DropdownMenuItem>
          )}
          {preview.kind === 'failed' && (
            <DropdownMenuItem disabled className="whitespace-normal pointer-coarse:min-h-10" data-slot="quick-maintenance-status">{t('qm.previewFailed')}</DropdownMenuItem>
          )}
          {active.length > 0 && (
            <>
              <DropdownMenuSeparator />
              <DropdownMenuLabel>{t('qm.activeLabel')}</DropdownMenuLabel>
              {active.slice(0, 3).map((w) => {
                const end = parseIso(w.end_at)
                const until = end == null ? '' : dateTimeOf(end)
                return w.can_end
                  ? (
                    <DropdownMenuItem key={w.id} variant="destructive" data-slot="quick-maintenance-end"
                      className="whitespace-normal [overflow-wrap:anywhere] pointer-coarse:min-h-10" onSelect={() => endNow(w)}>
                      <CircleStop aria-hidden="true" />{t('qm.endItem', w.name)}
                    </DropdownMenuItem>
                  )
                  : (
                    <DropdownMenuItem key={w.id} disabled data-slot="quick-maintenance-active"
                      className="whitespace-normal [overflow-wrap:anywhere] pointer-coarse:min-h-10">
                      {t('qm.activeUntil', w.name, until)}
                    </DropdownMenuItem>
                  )
              })}
            </>
          )}
        </DropdownMenuContent>
      </DropdownMenu>
      {dialog && (
        <QuickMaintenanceDialog
          target={target} initialMinutes={dialog.minutes} preview={preview} onRetry={loadPreview}
          onEndNow={endNow}
          onClose={() => setDialog(null)}
          onStarted={(res, minutes) => {
            setDialog(null)
            const end = Date.now() + minutes * 60_000
            toast.success(t('qm.started', target.name, dateTimeOf(end)))
            loadPreview()
            onChanged?.(res)
          }}
        />
      )}
    </span>
  )
}

function QuickMaintenanceDialog({ target, initialMinutes, preview, onRetry, onEndNow, onClose, onStarted }) {
  const t = useT()
  const { minutes: fmtMinutes, dateTimeOf, timeOf } = useScheduleText()
  const [minutes, setMinutes] = useState(initialMinutes ?? '')
  const [note, setNote] = useState('')
  const [errors, setErrors] = useState({})
  const [serverError, setServerError] = useState(null)
  const [saving, setSaving] = useState(false)
  const alive = useRef(true)
  // Çift tıklama iki pencere başlatmasın: durum güncellemesi bir sonraki çizime kadar görünmez, kilit ref ile tutulur
  const savingRef = useRef(false)
  // Kurulumda yeniden true: StrictMode bağla-çöz-bağla döngüsünde temizlik bayrağı düşürür, ikinci bağlanış kaldırmazsa
  // yanıt hiç uygulanmaz (düğme "kontrol ediliyor"da kalır)
  useEffect(() => { alive.current = true; return () => { alive.current = false } }, [])

  const ok = preview.kind === 'ok'
  const maxMinutes = ok ? preview.maxMinutes : DEFAULT_MAX_MINUTES
  const blocked = ok && !preview.canStart
  const blockText = !blocked ? null
    : preview.reason === 'permission' ? t('qm.reason.permission')
      : (preview.message || t('qm.reason.scope'))

  async function submit() {
    if (savingRef.current) return
    const e = {}
    const m = Number(minutes)
    if (minutes === '' || !Number.isInteger(m) || m < 1) e.duration = t('mw.durationRequired')
    else if (m > maxMinutes) e.duration = t('qm.durationTooLong', fmtMinutes(maxMinutes))
    if (noteError(note)) e.note = t('qm.noteTooLong', QUICK_DESCRIPTION_MAX)
    setErrors(e)
    if (Object.keys(e).length) return
    setServerError(null)
    savingRef.current = true
    setSaving(true)
    let res = null
    try {
      res = await api.monitoring.maintenance.quick(quickBody({
        target, minutes: m, note, name: quickWindowName(t('qm.namePrefix'), target.name),
      }))
    } catch { res = null } finally { savingRef.current = false }
    if (!alive.current) return
    setSaving(false)
    if (res?.success) { onStarted(res, m); return }
    if (res?.field === 'description') setErrors({ note: res.error || t('qm.noteTooLong', QUICK_DESCRIPTION_MAX) })
    else setServerError(res?.error || t('qm.startFailed'))
  }

  const m = Number(minutes)
  const endsAt = Number.isInteger(m) && m >= 1 ? timeOf(Date.now() + m * 60_000) : null
  const affected = ok ? preview.affected : null
  const shownMore = ok && affected && preview.affectedTotal > affected.length ? preview.affectedTotal - affected.length : 0

  return (
    <ModalShell open onClose={onClose} busy={saving} dismissOnBackdrop={false} scrollBody size="md" icon={Wrench}
      title={t('qm.title')}
      footer={<>
        <Button variant="secondary" onClick={onClose}>{t('mw.cancel')}</Button>
        <Button onClick={submit} disabled={saving || blocked} aria-busy={saving || undefined} data-slot="quick-maintenance-start">
          <Wrench aria-hidden="true" />{saving ? '…' : t('qm.start')}
        </Button>
      </>}>
      {serverError && <AlertBanner tone="danger" role="alert" title={t('qm.startFailed')}>{serverError}</AlertBanner>}
      {/* AlertBanner data-* özniteliklerini geçirmez — kanca saran öğede */}
      {blocked && <div data-slot="quick-maintenance-blocked" className="mb-3"><AlertBanner tone="warning">{blockText}</AlertBanner></div>}
      <p className="mt-0 mb-3 text-[0.86em] text-muted-foreground">{t('qm.hint')}</p>

      <div data-slot="quick-maintenance-target" className="mb-3.5 rounded-lg border bg-muted/30 px-3.5 py-2.5 text-sm">
        <div className="text-xs font-semibold tracking-wide text-muted-foreground uppercase">{t('qm.target')}</div>
        <div className="mt-0.5 font-semibold [overflow-wrap:anywhere]">{target.name}</div>
        <div className="mt-0.5 text-xs text-muted-foreground [overflow-wrap:anywhere]">
          {t('mw.type.' + target.type)} · <span className="font-mono">{target.target}</span>
        </div>
      </div>

      {ok && preview.active.length > 0 && (
        <div data-slot="quick-maintenance-already" className="mb-3"><AlertBanner tone="info">
          <ul className="m-0 flex list-none flex-col gap-1.5 p-0">
            {preview.active.slice(0, 3).map((w) => {
              const end = parseIso(w.end_at)
              return (
                <li key={w.id} className="flex flex-wrap items-center gap-2">
                  <span className="min-w-0 [overflow-wrap:anywhere]">{t('qm.alreadyActive', w.name, end == null ? '—' : dateTimeOf(end))}</span>
                  {w.can_end && (
                    <Button type="button" size="sm" variant="outline" className="h-8 pointer-coarse:h-10" onClick={() => onEndNow(w)}>
                      <CircleStop aria-hidden="true" />{t('mw.endNow')}
                    </Button>
                  )}
                </li>
              )
            })}
          </ul>
        </AlertBanner></div>
      )}

      <DurationPicker label={t('mw.durationLabel')} minutes={minutes} onChange={setMinutes} error={errors.duration} />

      <Field label={t('qm.note')} error={errors.note} hint={t('qm.noteCount', note.trim().length, QUICK_DESCRIPTION_MAX)}>
        {({ id, describedBy, invalid }) => (
          <Textarea id={id} data-slot="quick-maintenance-note" rows={2} value={note} aria-invalid={invalid} aria-describedby={describedBy}
            placeholder={t('qm.notePh')} onChange={(e) => { setNote(e.target.value); if (errors.note) setErrors((x) => ({ ...x, note: undefined })) }} />
        )}
      </Field>

      <section data-slot="quick-maintenance-affected" className="mb-3.5">
        <h3 className="m-0 mb-1 text-sm font-bold">{t('qm.affectedTitle')}</h3>
        <p className="m-0 mb-2 text-[0.82em] text-muted-foreground">{t('qm.affectedWhy')}</p>
        {preview.kind === 'loading' || preview.kind === 'idle' ? (
          <p className="m-0 text-sm text-muted-foreground" data-state="loading">{t('qm.previewLoading')}</p>
        ) : preview.kind === 'unsupported' ? (
          <p className="m-0 text-sm text-muted-foreground" data-state="unsupported">{t('qm.previewUnsupported')}</p>
        ) : preview.kind === 'failed' ? (
          <div className="flex flex-wrap items-center gap-2" data-state="failed">
            <span className="text-sm text-muted-foreground">{t('qm.previewFailed')}</span>
            <Button type="button" size="sm" variant="outline" className="h-8 pointer-coarse:h-10" onClick={onRetry}>{t('qm.retry')}</Button>
          </div>
        ) : preview.affectedError ? (
          <p className="m-0 text-sm text-muted-foreground" data-state="unreadable">{t('qm.affectedFailed')}</p>
        ) : affected.length === 0 && preview.hiddenCount === 0 ? (
          <p className="m-0 text-sm text-muted-foreground" data-state="empty">{t('qm.affectedNone')}</p>
        ) : (
          <>
            <ul className="m-0 flex list-none flex-col gap-1 p-0" data-state="ok">
              {affected.map((a) => (
                <li key={`${a.type}:${a.id}`} data-slot="quick-maintenance-affected-item" className="text-sm [overflow-wrap:anywhere]">
                  <span className="font-medium">{a.name || a.target}</span>
                  <span className="text-muted-foreground"> · {t('mw.type.' + a.type)}</span>
                </li>
              ))}
            </ul>
            {shownMore > 0 && <p className="m-0 mt-1 text-xs text-muted-foreground">{t('qm.affectedMore', shownMore)}</p>}
            {preview.hiddenCount > 0 && <p className="m-0 mt-1 text-xs text-muted-foreground" data-slot="quick-maintenance-hidden">{t('qm.affectedHidden', preview.hiddenCount)}</p>}
            {preview.affectedCapped && <p className="m-0 mt-1 text-xs text-muted-foreground">{t('qm.affectedCapped')}</p>}
          </>
        )}
      </section>

      <div data-slot="quick-maintenance-summary" className="rounded-md bg-muted/50 px-3 py-2 text-[0.86em] leading-relaxed [overflow-wrap:anywhere]">
        <span className="font-bold">{t('mw.summaryLabel')}:</span>{' '}
        {endsAt ? t('mw.quickSummary', target.name, endsAt) : t('mw.durationRequired')}
      </div>
    </ModalShell>
  )
}
