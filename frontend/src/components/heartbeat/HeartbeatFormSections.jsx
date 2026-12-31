import { useT } from '../../i18n/index.jsx'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import TagInput from '../ui/TagInput.jsx'
import { Input } from '@/components/shadcn/input'
import { Switch } from '@/components/shadcn/switch'
import { Label } from '@/components/shadcn/label'
import { Textarea } from '@/components/shadcn/textarea'
import { FormField, FormSection } from '../monitoring/MonitorForm.jsx'
import { durationText as secondsText } from '../dbquery/scheduleModel.js'
import {
  GRACE_MAX, GRACE_MIN, GRACE_PRESETS, MAX_SOURCES, MIN_RUNTIME_MAX, MIN_RUNTIME_MIN, PURPOSE_MAX, RUNTIME_MAX, RUNTIME_MIN,
  graceProblem, isGracePreset, minRuntimeProblem, parseSources, runtimeProblem, sourcesProblem,
} from './heartbeatModel.js'

/** Dakika ↔ saniye (en uzun çalışma süresi formda dakikayla girilir). */
export const minutesToSeconds = (v) => (v === '' || v == null || !Number.isFinite(Number(v)) ? null : Math.round(Number(v) * 60))
export const secondsToMinutes = (sec) => (Number.isFinite(Number(sec)) && Number(sec) > 0 ? String(Math.round(Number(sec) / 60)) : '')

/**
 * Formun istemci doğrulaması (sunucunun kuralları — sunucu yine karar verir): tolerans 30 sn – 24 sa, en uzun çalışma
 * süresi açıkken 1 dk – 24 sa, en kısa çalışma süresi açıkken 1 sn – 24 sa ve en uzundan kısa, izinli kaynaklar ≤ 20 ve her biri IPv4 / IPv6 / CIDR, amaç ≤ 2000. Dönüş `fe.check`'e
 * verilen `{ anahtar: metin | false }` nesnesi.
 */
export function heartbeatFieldProblems(form, t) {
  const g = graceProblem(form.graceSeconds)
  const rt = runtimeProblem(form.runtimeEnabled, minutesToSeconds(form.runtimeMinutes))
  const src = sourcesProblem(parseSources(form.allowedSources))
  const maxSec = form.runtimeEnabled && !rt ? minutesToSeconds(form.runtimeMinutes) : null
  const mn = minRuntimeProblem(form.minRuntimeEnabled, form.minRuntimeSeconds === '' ? '' : form.minRuntimeSeconds, maxSec)
  return {
    grace_seconds: g && t('hbm.form.graceRange', secondsText(GRACE_MIN, t), secondsText(GRACE_MAX, t)),
    max_runtime_seconds: rt && t('hbm.form.runtimeRange', secondsText(RUNTIME_MIN, t), secondsText(RUNTIME_MAX, t)),
    min_runtime_seconds: mn && (mn === 'not_below_max'
      ? t('hbm.form.minRuntimeBelowMax')
      : t('hbm.form.minRuntimeRange', secondsText(MIN_RUNTIME_MIN, t), secondsText(MIN_RUNTIME_MAX, t))),
    allowed_sources: src && (src.code === 'too_many' ? t('hbm.form.sourcesTooMany', MAX_SOURCES) : t('hbm.form.sourceInvalid', src.entry)),
    purpose: (form.purpose || '').trim().length > PURPOSE_MAX && t('hbm.form.purposeTooLong', PURPOSE_MAX),
  }
}

/** "Bu iş ne yapar?" — isteğe bağlı açıklama (alarm mailinde görünür). */
export function PurposeField({ value, onChange, fe }) {
  const t = useT()
  return (
    <FormField full label={t('hbm.form.purpose')} {...fe.fieldProps('purpose')} hint={t('hbm.form.purposeHint', PURPOSE_MAX)}>
      {({ id, describedBy }) => (
        <Textarea id={id} aria-describedby={describedBy} rows={2} maxLength={PURPOSE_MAX + 200} value={value}
          placeholder={t('hbm.form.purposePlaceholder')} onChange={(e) => { onChange(e.target.value); fe.clear('purpose') }} />
      )}
    </FormField>
  )
}

/**
 * Tolerans + en uzun çalışma süresi. Tolerans hazır seçeneklerden ya da "Özel" (saniye) — beklenen andan sonra sinyalin
 * gelmesi için tanınan süre; süre dolunca Gecikti alarmı. En uzun çalışma süresi isteğe bağlı: iş `/start` gönderiyorsa
 * ve bu sürede bitiş sinyali gelmezse Süre aşımı alarmı.
 */
export function GraceRuntimeSection({ form, setForm, fe, disabled = false }) {
  const t = useT()
  const custom = form.graceCustom || !isGracePreset(form.graceSeconds)
  const options = [
    ...GRACE_PRESETS.map((v) => ({ value: String(v), label: secondsText(v, t) })),
    { value: 'custom', label: t('hbm.form.graceCustom') },
  ]
  return (
    <FormSection title={t('hbm.form.timingTitle')} hint={t('hbm.form.timingHint')}>
      <div className="flex min-w-0 flex-col gap-4">
        <div className="flex min-w-0 flex-col gap-1.5" data-field="grace_seconds">
          <span className="text-sm font-semibold">{t('hbm.form.grace')}</span>
          <SegmentedControl value={custom ? 'custom' : String(form.graceSeconds)} ariaLabel={t('hbm.form.grace')}
            options={options.map((o) => ({ ...o, disabled }))} className="flex w-full flex-wrap" itemClassName="flex-1 basis-20"
            onChange={(v) => {
              if (v === 'custom') setForm((f) => ({ ...f, graceCustom: true }))
              else setForm((f) => ({ ...f, graceCustom: false, graceSeconds: Number(v) }))
              fe.clear('grace_seconds')
            }} />
          {custom && (
            <FormField label={t('hbm.form.graceSeconds')} {...fe.fieldProps('grace_seconds')}>
              {({ id, describedBy }) => (
                <Input id={id} aria-describedby={describedBy} type="number" inputMode="numeric" min={GRACE_MIN} max={GRACE_MAX}
                  disabled={disabled} value={form.graceSeconds}
                  onChange={(e) => { setForm((f) => ({ ...f, graceSeconds: e.target.value === '' ? '' : Number(e.target.value) })); fe.clear('grace_seconds') }} />
              )}
            </FormField>
          )}
          {!custom && fe.errors?.grace_seconds && <p role="alert" className="m-0 text-xs text-destructive">{fe.errors.grace_seconds}</p>}
          <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.form.graceHint')}</p>
        </div>

        <div className="flex min-w-0 flex-col gap-2" data-field="max_runtime_seconds">
          <div className="flex min-w-0 items-center gap-2">
            <Switch id="hbm-runtime-switch" checked={!!form.runtimeEnabled} disabled={disabled}
              onCheckedChange={(v) => { setForm((f) => ({ ...f, runtimeEnabled: v, runtimeMinutes: v && !f.runtimeMinutes ? '60' : f.runtimeMinutes })); fe.clear('max_runtime_seconds') }} />
            <Label htmlFor="hbm-runtime-switch" className="cursor-pointer text-sm font-semibold [overflow-wrap:anywhere]">{t('hbm.form.runtime')}</Label>
          </div>
          {form.runtimeEnabled && (
            <FormField label={t('hbm.form.runtimeMinutes')} {...fe.fieldProps('max_runtime_seconds')}>
              {({ id, describedBy }) => (
                <Input id={id} aria-describedby={describedBy} type="number" inputMode="numeric" min={1} max={1440} disabled={disabled}
                  value={form.runtimeMinutes}
                  onChange={(e) => { setForm((f) => ({ ...f, runtimeMinutes: e.target.value })); fe.clear('max_runtime_seconds') }} />
              )}
            </FormField>
          )}
          <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.form.runtimeHint')}</p>
        </div>

        {/* "Çok kısa bitti" (varsayılan KAPALI): yalnız iş /start da gönderiyorsa ölçülebilir — START yoksa olağan başarı. */}
        <div className="flex min-w-0 flex-col gap-2" data-field="min_runtime_seconds" data-slot="hbm-min-runtime">
          <div className="flex min-w-0 items-center gap-2">
            <Switch id="hbm-min-runtime-switch" checked={!!form.minRuntimeEnabled} disabled={disabled}
              onCheckedChange={(v) => { setForm((f) => ({ ...f, minRuntimeEnabled: v, minRuntimeSeconds: v && (f.minRuntimeSeconds === '' || f.minRuntimeSeconds == null) ? 30 : f.minRuntimeSeconds })); fe.clear('min_runtime_seconds') }} />
            <Label htmlFor="hbm-min-runtime-switch" className="cursor-pointer text-sm font-semibold [overflow-wrap:anywhere]">{t('hbm.form.minRuntime')}</Label>
          </div>
          {form.minRuntimeEnabled && (
            <FormField label={t('hbm.form.minRuntimeSeconds')} {...fe.fieldProps('min_runtime_seconds')}>
              {({ id, describedBy }) => (
                <Input id={id} aria-describedby={describedBy} type="number" inputMode="numeric" min={MIN_RUNTIME_MIN} max={MIN_RUNTIME_MAX}
                  disabled={disabled} value={form.minRuntimeSeconds ?? ''}
                  onChange={(e) => { setForm((f) => ({ ...f, minRuntimeSeconds: e.target.value === '' ? '' : Number(e.target.value) })); fe.clear('min_runtime_seconds') }} />
              )}
            </FormField>
          )}
          {!form.minRuntimeEnabled && fe.errors?.min_runtime_seconds && <p role="alert" className="m-0 text-xs text-destructive">{fe.errors.min_runtime_seconds}</p>}
          <p data-slot="hbm-min-runtime-hint" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.form.minRuntimeHint')}</p>
        </div>
      </div>
    </FormSection>
  )
}

/**
 * İzinli kaynaklar — isteğe bağlı IP / CIDR listesi (≤ 20). Doluysa yalnız bu adreslerden gelen sinyal kabul edilir.
 * Paylaşımla yazan (yönlendirme kilidi) bu listeyi değiştiremez (sunucu 403) — alan kilitli çizilir.
 */
export function AllowedSourcesSection({ value, onChange, fe, locked = false }) {
  const t = useT()
  return (
    <FormSection title={t('hbm.form.sources')} {...fe.fieldProps('allowed_sources')} hint={locked ? t('hbm.form.sourcesLocked') : t('hbm.form.sourcesHint', MAX_SOURCES)}>
      <div data-slot="hbm-sources" data-locked={locked ? 'true' : undefined}>
        {locked ? (
          <p className="m-0 font-mono text-xs [overflow-wrap:anywhere]">{value || t('hbm.conn.sourcesAny')}</p>
        ) : (
          <TagInput value={value} onChange={(v) => { onChange(v); fe.clear('allowed_sources') }} placeholder={t('hbm.form.sourcesPlaceholder')} />
        )}
      </div>
    </FormSection>
  )
}
