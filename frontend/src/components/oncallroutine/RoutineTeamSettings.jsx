import { useCallback, useEffect, useId, useMemo, useRef, useState } from 'react'
import { Activity, BellRing, CalendarDays, Clock, Mail, MessageSquareText, PauseCircle, Plus, RotateCcw, Smartphone, Timer, Trash2, X } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { useToast } from '../ui/Toast.jsx'
import { useDialog } from '../ui/Dialog.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import StatusBlock from '../ui/StatusBlock.jsx'
import Field from '../ui/Field.jsx'
import { SettingsSaveBar } from '../admin/SettingsControls.jsx'
import { Button } from '@/components/shadcn/button'
import { Card } from '@/components/shadcn/card'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Input } from '@/components/shadcn/input'
import { Switch } from '@/components/shadcn/switch'
import { Label } from '@/components/shadcn/label'
import { Skeleton } from '@/components/shadcn/skeleton'
import { cn } from '@/lib/utils'
import { useUnsavedWork } from '../../utils/unsavedWork.js'
import { errorInfoOf } from '../../utils/errorMessages.js'
import { focusFormError, serverFieldErrors } from '../../utils/formErrors.js'
import { isUnsureResult } from '../../utils/unsureResult.js'
import { codeOf, errorKey, thrownResult } from './routineModel.js'
import {
  SETTINGS_MAX_TIMES, WEEKDAYS, istanbulStamp, normalizeSettings, settingsPatch, validateSettings,
  MESSAGE_TEMPLATES_MAX, MESSAGE_TEMPLATE_MAX_CHARS, SLA_MIN_HOURS, SLA_MAX_HOURS, RECURRING_MIN_COUNT, RECURRING_MAX_COUNT,
  RECURRING_MIN_DAYS, RECURRING_MAX_DAYS,
} from './templateEditorModel.js'

/**
 * Takımın NÖBET RUTİNİ AYARLARI (2026-11-26, `or_view=settings`): çalışma günleri, resmî tatiller, gün başlangıcı (o günün
 * kimin nöbet günü olduğunu belirler), hatırlatmalar (saatler, bölüm bitişi, sabah vadesi gelenler), tamamlama ve devir
 * bildirimleri (e-posta / push), rutini duraklatma. Kayıt YALNIZ değişen alanları + `version` gönderir (eşzamanlı kayıt
 * 409 alır — kimin ne zaman kaydettiği söylenir, son hâl yüklenebilir). Yetkisi olmayan aynı ekranı salt okunur görür.
 *
 * "Rutini sil" (2026-12-02): yalnız sunucunun `can_delete`'i (takım yöneticisi / genel yönetici + izin) ve kaydedilmiş bir
 * şablon varken; kaydedilmemiş değişiklik varken kapalı (önce kaydet / vazgeç). Silinmiş rutinin geri getirilmesi sayfanın
 * üstündeki banttadır.
 *
 * @param {{teamId: number|string, teamName?: string, canEdit: boolean, onSaved?: () => void, onDeleted?: () => void}} props
 */
function SwitchRow({ id, slot, label, hint, checked, disabled, onChange, field, error }) {
  return (
    <div data-field={field} className="flex flex-col gap-1">
      <div className="flex items-start justify-between gap-3">
        <div className="min-w-0">
          <Label htmlFor={id} className="text-sm font-medium leading-snug">{label}</Label>
          {hint && <p id={`${id}-h`} className="mt-0.5 text-xs text-muted-foreground">{hint}</p>}
        </div>
        <Switch id={id} data-slot={slot} checked={!!checked} disabled={disabled} aria-describedby={hint ? `${id}-h` : undefined}
          aria-invalid={error ? true : undefined} onCheckedChange={(v) => onChange(v === true)} className="mt-0.5 shrink-0" />
      </div>
      {error && <p data-slot="or-set-error" className="text-xs text-destructive">{error}</p>}
    </div>
  )
}

function SectionCard({ icon: Icon, title, description, children, slot }) {
  return (
    <Card data-slot={slot} className="gap-0 py-0 shadow-none">
      <div className="flex items-start gap-3 border-b border-border px-4 py-3">
        <span aria-hidden="true" className="mt-0.5 flex size-8 shrink-0 items-center justify-center rounded-lg bg-muted text-muted-foreground">
          <Icon className="size-4" />
        </span>
        <div className="min-w-0">
          <h3 className="text-sm font-semibold">{title}</h3>
          {description && <p className="text-xs text-muted-foreground">{description}</p>}
        </div>
      </div>
      <div className="flex flex-col gap-4 px-4 py-4">{children}</div>
    </Card>
  )
}

export default function RoutineTeamSettings({
  teamId, teamName = '', canEdit, canManage = false, onSaved = () => {}, onDeleted = () => {}, meName = null,
}) {
  const t = useT()
  const toast = useToast()
  const { showConfirm } = useDialog()
  const uid = useId()
  const [load, setLoad] = useState({ loading: true, error: null, info: null })
  const [base, setBase] = useState(null)
  const [form, setForm] = useState(null)
  // Sorun yönetimi bölümü (paket B) yalnız sunucu `problems` gönderiyorsa (eski sürüm göndermez; anahtarı yok sayardı)
  const [problemsKnown, setProblemsKnown] = useState(false)
  // N-C gün sonu bildirimleri (kanal özeti, müdür bildirimi) yalnız sunucu anahtarları gönderiyorsa (eski sürüm yok sayardı)
  const [dayNoticesKnown, setDayNoticesKnown] = useState(false)
  // N-B otomatik tamamlama yalnız sunucu `auto_complete` gönderiyorsa (eski sürüm anahtarı yok sayardı)
  const [autoKnown, setAutoKnown] = useState(false)
  const [meta, setMeta] = useState({
    version: 0, by: null, at: null, canEditTemplate: true, canDelete: false, deleted: null, templateVersion: 0,
  })
  const [saving, setSaving] = useState(false)
  const [deleting, setDeleting] = useState(false)
  const [errors, setErrors] = useState({})
  const [conflict, setConflict] = useState(null)
  const seq = useRef(0)
  const ctrl = useRef(null)
  const rootRef = useRef(null)
  const tRef = useRef(t)
  tRef.current = t

  const loadSettings = useCallback(async () => {
    const my = ++seq.current
    ctrl.current?.abort()
    const c = typeof AbortController !== 'undefined' ? new AbortController() : null
    ctrl.current = c
    setLoad({ loading: true, error: null, info: null })
    let res
    try {
      res = await api.oncallRoutines.template(teamId, c ? { signal: c.signal } : undefined)
    } catch (e) {
      if (my !== seq.current) return
      setLoad({ loading: false, error: thrownResult(e).error || tRef.current('or.set.loadFailed'), info: errorInfoOf(e) })
      return
    }
    if (my !== seq.current || res === null) return
    if (!res?.success || !res.data) {
      setLoad({ loading: false, error: res?.error || tRef.current('or.set.loadFailed'), info: errorInfoOf(res) })
      return
    }
    const d = res.data
    const s = normalizeSettings(d.settings)
    setBase(s)
    setForm(s)
    setProblemsKnown(!!d.settings && typeof d.settings.problems === 'object' && d.settings.problems != null)
    setDayNoticesKnown(!!d.settings && typeof d.settings.channel_summary === 'boolean' && typeof d.settings.manager_notice === 'boolean')
    setAutoKnown(!!d.settings && typeof d.settings.auto_complete === 'boolean')
    setMeta({
      version: Number.isInteger(d.settings_version) ? d.settings_version : 0,
      by: d.settings_updated_by_name || null,
      at: d.settings_updated_at || null,
      canEditTemplate: d.can_edit_template !== false,
      // Silme kapısı: yalnız sunucu açıkça true derse (eski sunucu / alan yok → düğme yok)
      canDelete: d.can_delete === true,
      deleted: d.deleted && typeof d.deleted === 'object' ? d.deleted : null,
      templateVersion: Number.isInteger(d.template_version) ? d.template_version : 0,
    })
    setErrors({})
    setConflict(null)
    setLoad({ loading: false, error: null, info: null })
  }, [teamId])

  useEffect(() => {
    loadSettings()
    return () => { seq.current += 1; ctrl.current?.abort() }
  }, [loadSettings])

  const editable = !!canEdit && meta.canEditTemplate
  const locked = !editable || saving
  const patch = useMemo(() => (base && form ? settingsPatch(base, form) : {}), [base, form])
  const dirty = Object.keys(patch).length > 0

  useUnsavedWork(dirty && editable)
  useEffect(() => {
    if (!dirty || !editable) return undefined
    const h = (e) => { e.preventDefault(); e.returnValue = '' }
    window.addEventListener('beforeunload', h)
    return () => window.removeEventListener('beforeunload', h)
  }, [dirty, editable])

  const clearErr = (...keys) => setErrors((m) => {
    if (!keys.some((k) => m[k])) return m
    const n = { ...m }
    for (const k of keys) delete n[k]
    return n
  })
  const set = (fn, ...keys) => { setForm((f) => (f ? fn(f) : f)); clearErr(...keys) }
  const setSub = (group, key, value, ...keys) => set((f) => ({ ...f, [group]: { ...f[group], [key]: value } }), ...keys)

  // Sorun yönetimi (paket B): grup → alan → değer
  const setProb = (group, key, value) => set((f) => ({
    ...f, problems: { ...f.problems, [group]: { ...f.problems[group], [key]: value } },
  }), `settings.problems.${group}.${key}`)

  const toggleWorkday = (d, on) => set((f) => {
    const s = new Set(f.workdays)
    if (on) s.add(d); else s.delete(d)
    return { ...f, workdays: [...s].sort((a, b) => a - b) }
  }, 'settings.workdays')

  const times = form?.reminders?.times || []
  const setTime = (i, v) => setSub('reminders', 'times', times.map((x, j) => (j === i ? v : x)), 'settings.reminders.times')
  const removeTime = (i) => setSub('reminders', 'times', times.filter((_, j) => j !== i), 'settings.reminders.times')
  const focusTime = useRef(null)
  const addTime = () => {
    if (times.length >= SETTINGS_MAX_TIMES) return
    focusTime.current = times.length
    setSub('reminders', 'times', [...times, ''], 'settings.reminders.times')
  }
  useEffect(() => {
    const i = focusTime.current
    if (i == null) return
    focusTime.current = null
    rootRef.current?.querySelector(`[data-slot="or-set-reminder-time"][data-index="${i}"]`)?.focus?.()
  })

  // Hazır mesaj kalıpları (Kişiye bildir Z7) — yalnız takım yöneticisi / genel yönetici değiştirir (sunucu da denetler)
  const tplRows = Array.isArray(form?.message_templates) ? form.message_templates : []
  const tplLocked = locked || !canManage
  const setTplRows = (rows) => set((f) => ({ ...f, message_templates: rows }), 'settings.message_templates')
  const focusTpl = useRef(null)
  const addTplRow = () => {
    if (tplRows.length >= MESSAGE_TEMPLATES_MAX) return
    focusTpl.current = tplRows.length
    setTplRows([...tplRows, ''])
  }
  useEffect(() => {
    const i = focusTpl.current
    if (i == null) return
    focusTpl.current = null
    rootRef.current?.querySelector(`[data-slot="or-set-msg-template"][data-index="${i}"]`)?.focus?.()
  })

  const togglePause = async (enabledNext) => {
    if (!enabledNext) {
      const ok = await showConfirm({
        title: t('or.set.pauseTitle'),
        message: t('or.set.pauseBody'),
        confirmText: t('or.set.pauseConfirm'),
        variant: 'warning',
      })
      if (!ok) return
    }
    set((f) => ({ ...f, enabled: enabledNext }), 'settings.enabled')
  }

  const showErrors = (map) => {
    setErrors(map)
    setTimeout(() => focusFormError(map, rootRef.current), 0)
  }

  const save = async () => {
    if (!editable || saving || !dirty || conflict) return
    const v = validateSettings(form, patch)
    if (Object.keys(v).length) {
      const m = {}
      for (const [k, e] of Object.entries(v)) m[k] = t(e.k, ...(e.a || []))
      showErrors(m)
      return
    }
    setSaving(true)
    try {
      let res
      try {
        res = await api.oncallRoutines.saveSettings(teamId, { version: meta.version, settings: patch })
      } catch (e) {
        toast.error(isUnsureResult(e) ? t('or.set.saveUnsure') : (e?.message || t('or.set.saveFailed')), { details: e })
        return
      }
      if (res === null) return
      if (res?.success) {
        const d = res.data || {}
        if (d.changed === false) {
          setBase(form)
          toast.info(t('or.set.noChange'))
          return
        }
        const saved = d.settings ? normalizeSettings(d.settings) : normalizeSettings(form)
        setBase(saved)
        setForm(saved)
        setErrors({})
        setMeta((m) => ({
          ...m,
          version: Number.isInteger(d.settings_version) ? d.settings_version : m.version + 1,
          // Kaydeden = ben (sunucunun adı / anı; yoksa oturumdaki ad ve yanıtın sunucu anı)
          by: d.settings_updated_by_name ?? meName ?? null,
          at: d.settings_updated_at ?? res.timestamp ?? new Date().toISOString(),
        }))
        toast.success(t('or.set.saved'))
        onSaved()
        return
      }
      const code = codeOf(res) || errorInfoOf(res)?.code
      if (code === 'CONCURRENT_MODIFICATION') {
        setConflict({ by: res.updated_by_name || null, at: res.updated_at || null })
        return
      }
      const fields = serverFieldErrors(res)
      if (fields) {
        showErrors(fields)
        return
      }
      if (isUnsureResult(res)) {
        toast.error(t('or.set.saveUnsure'), { details: res })
        return
      }
      toast.error(res?.error || (errorKey(code) ? t(errorKey(code)) : t('or.set.saveFailed')), { details: res })
    } finally {
      setSaving(false)
    }
  }

  const discard = () => {
    setForm(base)
    setErrors({})
  }

  const deleteRoutine = async () => {
    if (deleting || dirty) return
    const ok = await showConfirm({
      title: t('or.del.confirmTitle'),
      message: t('or.del.confirmBody', teamName || ''),
      body: (
        <ul className="m-0 flex list-disc flex-col gap-1 ps-5 text-sm text-muted-foreground" data-slot="or-del-confirm-list">
          <li>{t('or.del.confirmStops')}</li>
          <li>{t('or.del.confirmKeeps')}</li>
          <li>{t('or.del.confirmRestore')}</li>
        </ul>
      ),
      confirmText: t('or.del.confirmButton'),
      variant: 'danger',
    })
    if (!ok) return
    setDeleting(true)
    let res
    try {
      res = await api.oncallRoutines.deleteRoutine(teamId)
    } catch (e) {
      res = thrownResult(e)
    } finally {
      setDeleting(false)
    }
    if (res === null) return
    if (res?.success) {
      toast.success(res.data?.changed === false ? t('or.del.alreadyDeleted') : t('or.del.deleted'))
      onDeleted()
      return
    }
    if (isUnsureResult(res)) {
      toast.info(t('or.del.unsure'), 8000)
      onDeleted()
      return
    }
    const code = codeOf(res) || errorInfoOf(res)?.code
    toast.error(res?.error || (errorKey(code) ? t(errorKey(code)) : t('or.del.deleteFailed')), { details: res })
  }

  if (load.loading && !form) {
    return (
      <div data-slot="or-settings-loading" className="flex flex-col gap-3" aria-busy="true">
        <Skeleton className="h-36 w-full rounded-xl" />
        <Skeleton className="h-36 w-full rounded-xl" />
      </div>
    )
  }
  if (load.error && !form) {
    return (
      <div data-slot="or-settings-load-failed">
        <StatusBlock tone="danger" title={t('or.set.loadFailedTitle')} description={load.error} details={load.info || undefined}
          actions={<Button type="button" onClick={loadSettings} className="pointer-coarse:h-10"><RotateCcw aria-hidden="true" /> {t('or.tpl.retry')}</Button>} />
      </div>
    )
  }
  if (!form) return null

  const stamp = istanbulStamp(meta.at)
  const notice = (key, title, hint) => {
    const n = form[key]
    return (
      <div data-slot={`or-set-${key.replace('_', '-')}`} className="flex flex-col gap-3">
        <SwitchRow id={`${uid}-${key}-on`} label={title} hint={hint} checked={n.enabled} disabled={locked}
          onChange={(v) => setSub(key, 'enabled', v, `settings.${key}.mail`)} />
        <div data-field={`settings.${key}.mail`} className={cn('flex flex-col gap-2 ps-1', !n.enabled && 'opacity-60')}>
          <div className="flex flex-wrap gap-x-5 gap-y-2">
            <label className="flex min-h-10 items-center gap-2 text-sm">
              <Checkbox checked={n.mail} disabled={locked || !n.enabled}
                onCheckedChange={(v) => setSub(key, 'mail', v === true, `settings.${key}.mail`)} />
              <Mail aria-hidden="true" className="size-4 text-muted-foreground" /> {t('or.set.channelMail')}
            </label>
            <label className="flex min-h-10 items-center gap-2 text-sm">
              <Checkbox checked={n.push} disabled={locked || !n.enabled}
                onCheckedChange={(v) => setSub(key, 'push', v === true, `settings.${key}.mail`)} />
              <Smartphone aria-hidden="true" className="size-4 text-muted-foreground" /> {t('or.set.channelPush')}
            </label>
          </div>
          {errors[`settings.${key}.mail`] && <p data-slot="or-set-error" className="text-xs text-destructive">{errors[`settings.${key}.mail`]}</p>}
        </div>
      </div>
    )
  }

  return (
    <div ref={rootRef} data-slot="or-settings" data-editable={editable ? 'true' : 'false'} className="@container flex flex-col gap-4">
      <div className="min-w-0">
        <h2 className="text-base font-semibold">{t('or.set.heading')}</h2>
        {(meta.by || stamp) && (
          <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
            {meta.by && stamp ? t('or.tpl.savedBy', meta.by, `${stamp.date} ${stamp.hm}`) : t('or.set.neverSaved')}
          </p>
        )}
      </div>

      {!editable && (
        <div data-slot="or-set-readonly">
          <AlertBanner tone="info" className="mb-0">{t('or.set.readOnly')}</AlertBanner>
        </div>
      )}
      {conflict && (
        <div data-slot="or-set-conflict">
          <AlertBanner tone="warning" role="alert" className="mb-0" title={t('or.tpl.conflictTitle')}
            actions={(
              <Button type="button" size="sm" variant="outline" className="pointer-coarse:h-10" data-slot="or-set-conflict-load" onClick={loadSettings}>
                <RotateCcw aria-hidden="true" /> {t('or.tpl.loadLatest')}
              </Button>
            )}>
            {(() => {
              const st = istanbulStamp(conflict.at)
              return conflict.by && st ? t('or.set.conflictBody', conflict.by, `${st.date} ${st.hm}`) : t('or.set.conflictBodyPlain')
            })()}
          </AlertBanner>
        </div>
      )}
      {!form.enabled && (
        <div data-slot="or-set-paused">
          <AlertBanner tone="warning" className="mb-0" title={t('or.set.pausedTitle')}>{t('or.set.pausedBody')}</AlertBanner>
        </div>
      )}

      <div className="grid grid-cols-1 gap-4 @3xl:grid-cols-2">
        <SectionCard slot="or-set-days" icon={CalendarDays} title={t('or.set.daysTitle')} description={t('or.set.daysDesc')}>
          <div data-field="settings.workdays" className="flex flex-col gap-2">
            <span id={`${uid}-wd`} className="text-sm font-medium">{t('or.set.workdays')}</span>
            <div role="group" aria-labelledby={`${uid}-wd`} className="flex flex-wrap gap-2">
              {WEEKDAYS.map((d) => {
                const on = form.workdays.includes(d)
                return (
                  <label key={d} data-slot="or-set-workday" data-day={d} data-selected={on ? 'true' : 'false'}
                    className={cn('flex min-h-10 cursor-pointer items-center gap-2 rounded-lg border px-3 text-sm',
                      on ? 'border-primary bg-primary/5' : 'border-border', locked && 'cursor-default opacity-70')}>
                    <Checkbox checked={on} disabled={locked} aria-label={t(`or.weekday.${d}`)}
                      onCheckedChange={(v) => toggleWorkday(d, v === true)} />
                    <span aria-hidden="true">{t(`or.weekdayShort.${d}`)}</span>
                  </label>
                )
              })}
            </div>
            {errors['settings.workdays'] && <p data-slot="or-set-error" className="text-xs text-destructive">{errors['settings.workdays']}</p>}
          </div>
          <SwitchRow id={`${uid}-hol`} slot="or-set-holidays" label={t('or.set.skipHolidays')} hint={t('or.set.skipHolidaysHint')}
            checked={form.skip_holidays} disabled={locked}
            onChange={(v) => set((f) => ({ ...f, skip_holidays: v }), 'settings.skip_holidays')} />
          <Field label={t('or.set.dayStart')} name="settings.day_start" error={errors['settings.day_start']} hint={t('or.set.dayStartHint')}
            className="mb-0">
            {({ id, describedBy, invalid }) => (
              <Input id={id} type="time" value={form.day_start} disabled={locked} aria-describedby={describedBy} aria-invalid={invalid}
                className="w-36" onChange={(e) => set((f) => ({ ...f, day_start: e.target.value }), 'settings.day_start')} />
            )}
          </Field>
        </SectionCard>

        <SectionCard slot="or-set-reminders" icon={Clock} title={t('or.set.remindersTitle')} description={t('or.set.remindersDesc')}>
          <SwitchRow id={`${uid}-rem`} slot="or-set-reminders-on" label={t('or.set.remindersOn')} checked={form.reminders.enabled}
            disabled={locked} onChange={(v) => setSub('reminders', 'enabled', v, 'settings.reminders.enabled')} />
          <div data-field="settings.reminders.times" className={cn('flex flex-col gap-2', !form.reminders.enabled && 'opacity-60')}>
            <span id={`${uid}-times`} className="text-sm font-medium">{t('or.set.reminderTimes')}</span>
            {times.length === 0 && <p className="text-xs text-muted-foreground">{t('or.set.noTimes')}</p>}
            <div role="group" aria-labelledby={`${uid}-times`} className="flex flex-wrap gap-2">
              {times.map((tm, i) => (
                <div key={i} className="flex items-center gap-1">
                  <Input type="time" value={tm} data-slot="or-set-reminder-time" data-index={i} disabled={locked || !form.reminders.enabled}
                    aria-label={t('or.set.reminderTimeN', i + 1)} aria-invalid={errors['settings.reminders.times'] ? true : undefined}
                    className="w-32" onChange={(e) => setTime(i, e.target.value)} />
                  {editable && (
                    <Button type="button" variant="ghost" size="icon-sm" className="pointer-coarse:size-10" data-slot="or-set-reminder-remove"
                      disabled={locked || !form.reminders.enabled} aria-label={t('or.set.reminderRemoveN', i + 1)} onClick={() => removeTime(i)}>
                      <X aria-hidden="true" />
                    </Button>
                  )}
                </div>
              ))}
            </div>
            {editable && (
              <div>
                <Button type="button" variant="outline" size="sm" className="pointer-coarse:h-10" data-slot="or-set-reminder-add"
                  disabled={locked || !form.reminders.enabled || times.length >= SETTINGS_MAX_TIMES} onClick={addTime}>
                  <Plus aria-hidden="true" /> {t('or.set.reminderAdd')}
                </Button>
              </div>
            )}
            <p className="text-xs text-muted-foreground">{t('or.set.reminderTimesHint', SETTINGS_MAX_TIMES)}</p>
            {errors['settings.reminders.times'] && <p data-slot="or-set-error" className="text-xs text-destructive">{errors['settings.reminders.times']}</p>}
          </div>
          <SwitchRow id={`${uid}-dl`} label={t('or.set.sectionDeadlines')} hint={t('or.set.sectionDeadlinesHint')}
            checked={form.reminders.section_deadlines} disabled={locked || !form.reminders.enabled}
            onChange={(v) => setSub('reminders', 'section_deadlines', v)} />
          <SwitchRow id={`${uid}-dm`} label={t('or.set.dueMorning')} hint={t('or.set.dueMorningHint')}
            checked={form.reminders.due_morning} disabled={locked || !form.reminders.enabled}
            onChange={(v) => setSub('reminders', 'due_morning', v)} />
        </SectionCard>

        <SectionCard slot="or-set-notices" icon={BellRing} title={t('or.set.noticesTitle')} description={t('or.set.noticesDesc')}>
          {notice('completion_notice', t('or.set.completionNotice'), t('or.set.completionNoticeHint'))}
          {notice('handover_notice', t('or.set.handoverNotice'), t('or.set.handoverNoticeHint'))}
          {dayNoticesKnown && (
            <>
              <SwitchRow id={`${uid}-cs`} slot="or-set-channel-summary" field="settings.channel_summary"
                label={t('or.set.channelSummary')} hint={t('or.set.channelSummaryHint')} checked={form.channel_summary}
                disabled={locked} error={errors['settings.channel_summary']}
                onChange={(v) => set((f) => ({ ...f, channel_summary: v }), 'settings.channel_summary')} />
              <SwitchRow id={`${uid}-mn`} slot="or-set-manager-notice" field="settings.manager_notice"
                label={t('or.set.managerNotice')} hint={t('or.set.managerNoticeHint')} checked={form.manager_notice}
                disabled={locked} error={errors['settings.manager_notice']}
                onChange={(v) => set((f) => ({ ...f, manager_notice: v }), 'settings.manager_notice')} />
            </>
          )}
        </SectionCard>

        {autoKnown && (
          <SectionCard slot="or-set-auto" icon={Activity} title={t('or.set.autoTitle')} description={t('or.set.autoDesc')}>
            <SwitchRow id={`${uid}-ac`} slot="or-set-auto-complete" field="settings.auto_complete"
              label={t('or.set.autoComplete')} hint={t('or.set.autoCompleteHint')} checked={form.auto_complete}
              disabled={locked} error={errors['settings.auto_complete']}
              onChange={(v) => set((f) => ({ ...f, auto_complete: v }), 'settings.auto_complete')} />
          </SectionCard>
        )}

        {form.problems && problemsKnown && (
          <SectionCard slot="or-set-problems" icon={Timer} title={t('or.set.problemsTitle')} description={t('or.set.problemsDesc')}>
            <SwitchRow id={`${uid}-sla`} slot="or-set-sla-on" field="settings.problems.sla.enabled" label={t('or.set.slaOn')}
              hint={t('or.set.slaOnHint')} checked={form.problems.sla.enabled} disabled={locked}
              onChange={(v) => setProb('sla', 'enabled', v)} />
            <div className={cn('grid grid-cols-1 gap-3 sm:grid-cols-3', !form.problems.sla.enabled && 'opacity-60')}>
              {[['high_hours', 'or.set.slaHigh'], ['medium_hours', 'or.set.slaMedium'], ['low_hours', 'or.set.slaLow']].map(([k, lk]) => (
                <Field key={k} label={t(lk)} name={`settings.problems.sla.${k}`} error={errors[`settings.problems.sla.${k}`]}
                  hint={t('or.set.slaHoursHint', SLA_MIN_HOURS, SLA_MAX_HOURS)} className="mb-0">
                  {({ id, describedBy, invalid }) => (
                    <Input id={id} inputMode="numeric" data-slot={`or-set-sla-${k}`} value={String(form.problems.sla[k] ?? '')}
                      disabled={locked || !form.problems.sla.enabled} aria-describedby={describedBy} aria-invalid={invalid}
                      className="w-28" onChange={(e) => setProb('sla', k, e.target.value)} />
                  )}
                </Field>
              ))}
            </div>
            <p className="text-xs text-muted-foreground">{t('or.set.slaRule')}</p>
            <SwitchRow id={`${uid}-rec`} slot="or-set-recurring-on" field="settings.problems.recurring.enabled"
              label={t('or.set.recurringOn')} hint={t('or.set.recurringOnHint')} checked={form.problems.recurring.enabled}
              disabled={locked} onChange={(v) => setProb('recurring', 'enabled', v)} />
            <div className={cn('grid grid-cols-1 gap-3 sm:grid-cols-2', !form.problems.recurring.enabled && 'opacity-60')}>
              <Field label={t('or.set.recurringCount')} name="settings.problems.recurring.count"
                error={errors['settings.problems.recurring.count']}
                hint={t('or.set.recurringCountHint', RECURRING_MIN_COUNT, RECURRING_MAX_COUNT)} className="mb-0">
                {({ id, describedBy, invalid }) => (
                  <Input id={id} inputMode="numeric" data-slot="or-set-recurring-count" value={String(form.problems.recurring.count ?? '')}
                    disabled={locked || !form.problems.recurring.enabled} aria-describedby={describedBy} aria-invalid={invalid}
                    className="w-28" onChange={(e) => setProb('recurring', 'count', e.target.value)} />
                )}
              </Field>
              <Field label={t('or.set.recurringDays')} name="settings.problems.recurring.days"
                error={errors['settings.problems.recurring.days']}
                hint={t('or.set.recurringDaysHint', RECURRING_MIN_DAYS, RECURRING_MAX_DAYS)} className="mb-0">
                {({ id, describedBy, invalid }) => (
                  <Input id={id} inputMode="numeric" data-slot="or-set-recurring-days" value={String(form.problems.recurring.days ?? '')}
                    disabled={locked || !form.problems.recurring.enabled} aria-describedby={describedBy} aria-invalid={invalid}
                    className="w-28" onChange={(e) => setProb('recurring', 'days', e.target.value)} />
                )}
              </Field>
            </div>
          </SectionCard>
        )}

        <SectionCard slot="or-set-templates" icon={MessageSquareText} title={t('or.set.templatesTitle')} description={t('or.set.templatesDesc')}>
          <div data-field="settings.message_templates" className="flex flex-col gap-2">
            {!canManage && editable && (
              <p data-slot="or-set-templates-manager-only" className="m-0 text-xs text-muted-foreground">{t('or.set.templatesManagerOnly')}</p>
            )}
            {tplRows.length === 0 && (
              <p data-slot="or-set-templates-none" className="m-0 text-xs text-muted-foreground">{t('or.set.templatesNone')}</p>
            )}
            {tplRows.map((row, i) => (
              <div key={i} className="flex items-center gap-2">
                <Input value={row} maxLength={MESSAGE_TEMPLATE_MAX_CHARS} disabled={tplLocked} data-slot="or-set-msg-template" data-index={i}
                  aria-label={t('or.set.templateN', i + 1)} aria-invalid={errors['settings.message_templates'] ? true : undefined}
                  placeholder={t('or.set.templatePlaceholder')} className="min-w-0 flex-1 pointer-coarse:h-10"
                  onChange={(e) => setTplRows(tplRows.map((x, j) => (j === i ? e.target.value : x)))} />
                <span className="w-14 shrink-0 text-right text-xs tabular-nums text-muted-foreground">{String(row).length}/{MESSAGE_TEMPLATE_MAX_CHARS}</span>
                {!tplLocked && (
                  <Button type="button" variant="ghost" size="icon-sm" className="pointer-coarse:size-10" aria-label={t('or.set.templateRemove', i + 1)}
                    onClick={() => setTplRows(tplRows.filter((_, j) => j !== i))}>
                    <X aria-hidden="true" />
                  </Button>
                )}
              </div>
            ))}
            {!tplLocked && (
              <Button type="button" variant="outline" size="sm" className="self-start pointer-coarse:h-10" data-slot="or-set-templates-add"
                disabled={tplRows.length >= MESSAGE_TEMPLATES_MAX} onClick={addTplRow}>
                <Plus aria-hidden="true" /> {t('or.set.templateAdd')}
              </Button>
            )}
            {errors['settings.message_templates'] && <p data-slot="or-set-error" className="text-xs text-destructive">{errors['settings.message_templates']}</p>}
          </div>
        </SectionCard>

        <SectionCard slot="or-set-pause" icon={PauseCircle} title={t('or.set.pauseSection')} description={t('or.set.pauseDesc')}>
          <SwitchRow id={`${uid}-en`} slot="or-set-enabled" field="settings.enabled" label={t('or.set.enabled')}
            hint={form.enabled ? t('or.set.enabledHintOn') : t('or.set.enabledHintOff')} checked={form.enabled} disabled={locked}
            error={errors['settings.enabled']} onChange={togglePause} />
        </SectionCard>
      </div>

      {meta.canDelete && !meta.deleted && meta.templateVersion > 0 && (
        <Card data-slot="or-set-danger" className="gap-0 border-destructive/40 py-0 shadow-none">
          <div className="flex items-start gap-3 border-b border-destructive/30 px-4 py-3">
            <span aria-hidden="true" className="mt-0.5 flex size-8 shrink-0 items-center justify-center rounded-lg bg-destructive/10 text-destructive">
              <Trash2 className="size-4" />
            </span>
            <div className="min-w-0">
              <h3 className="text-sm font-semibold">{t('or.del.dangerTitle')}</h3>
              <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('or.del.dangerDesc')}</p>
            </div>
          </div>
          <div className="flex flex-col gap-2 px-4 py-4 sm:flex-row sm:items-center sm:justify-between">
            <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="or-set-danger-hint">
              {dirty ? t('or.del.saveFirst') : t('or.del.dangerHint')}
            </p>
            <Button type="button" variant="destructive" className="w-full shrink-0 pointer-coarse:h-10 sm:w-auto" data-slot="or-set-delete"
              disabled={deleting || dirty || saving} onClick={deleteRoutine}>
              <Trash2 aria-hidden="true" />{deleting ? t('or.del.deleting') : t('or.del.deleteButton')}
            </Button>
          </div>
        </Card>
      )}

      {editable && (
        <SettingsSaveBar dirty={dirty} saving={saving} onSave={save} onDiscard={discard} disabled={!!conflict} />
      )}
    </div>
  )
}
