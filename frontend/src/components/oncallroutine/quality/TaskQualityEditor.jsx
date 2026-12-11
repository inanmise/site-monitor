/**
 * Nöbet Rutinleri — şablon düzenleyicisinde görevin KALİTE alanları (paket A, 2026-12-11): ölçüm, kanıt, talimat + alt
 * adımlar, sistem doğrulaması, dört göz. Hepsi isteğe bağlıdır; hiçbiri seçilmezse görev eskisi gibi tek tıkla tiklenir.
 *
 * Görevin ayrıntılar bölümünde çizilir (`@lg:col-span-2`). Alan hatası anahtarları sunucununkiyle aynıdır
 * (`<tp>.measure.min`, `<tp>.steps.<n>.text`, `<tp>.verify.value` …) ve `data-field` ile odaklanılır.
 */
import { useId } from 'react'
import { Plus, Trash2 } from 'lucide-react'
import { useT } from '../../../i18n/index.jsx'
import Field from '../../ui/Field.jsx'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Textarea } from '@/components/shadcn/textarea'
import { Switch } from '@/components/shadcn/switch'
import { Label } from '@/components/shadcn/label'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import {
  EVIDENCE, MAX_INSTRUCTIONS, MAX_STEPS, MAX_STEP, MAX_UNIT, MEASURE_TYPES, OP_SYMBOL, VERIFY_OPS, newStepId,
} from './taskQualityModel.js'

function InlineError({ id, children }) {
  if (!children) return null
  return <p id={id} className="text-xs text-destructive [overflow-wrap:anywhere]">{children}</p>
}

export default function TaskQualityEditor({ task, tp, errors, locked, signalDefs, onChange }) {
  const t = useT()
  const uid = useId()
  const m = task.measure || null
  const steps = Array.isArray(task.steps) ? task.steps : []
  const v = task.verify || null
  const numeric = m && (m.type === 'number' || m.type === 'percent')

  const setMeasure = (patch) => onChange({ measure: { ...(m || { type: 'number', unit: '', min: '', max: '', required: false }), ...patch } }, ['measure'])
  const setStep = (i, text) => onChange({ steps: steps.map((s, j) => (j === i ? { ...s, text } : s)) }, ['steps'])

  return (
    <div data-slot="or-tpl-quality" className="flex flex-col gap-3 rounded-lg border border-dashed border-border p-3 @lg:col-span-2">
      <div>
        <span className="text-sm font-semibold">{t('or.q.tpl.title')}</span>
        <p className="text-xs text-muted-foreground">{t('or.q.tpl.hint')}</p>
      </div>

      {/* Ölçüm */}
      <div className="grid grid-cols-1 gap-3 @md:grid-cols-2" data-slot="or-tpl-measure">
        <Field label={t('or.q.tpl.measure')} name={`${tp}.measure.type`} error={errors[`${tp}.measure.type`]} className="mb-0">
          {({ id, describedBy, invalid }) => (
            <NativeSelect id={id} value={m?.type || ''} disabled={locked} aria-describedby={describedBy} aria-invalid={invalid}
              data-slot="or-tpl-measure-type"
              onChange={(e) => (e.target.value ? setMeasure({ type: e.target.value }) : onChange({ measure: null }, ['measure']))}>
              <NativeSelectOption value="">{t('or.q.tpl.measureNone')}</NativeSelectOption>
              {MEASURE_TYPES.map((k) => <NativeSelectOption key={k} value={k}>{t(`or.q.type.${k}`)}</NativeSelectOption>)}
            </NativeSelect>
          )}
        </Field>
        {m && (
          <div className="flex items-center gap-2 self-end pb-1 pointer-coarse:min-h-10">
            <Switch id={`${uid}-mreq`} checked={!!m.required} disabled={locked} data-slot="or-tpl-measure-required"
              onCheckedChange={(on) => setMeasure({ required: on })} />
            <Label htmlFor={`${uid}-mreq`} className="text-sm font-normal">{t('or.q.tpl.measureRequired')}</Label>
          </div>
        )}
        {numeric && (
          <>
            <Field label={t('or.q.tpl.unit')} name={`${tp}.measure.unit`} error={errors[`${tp}.measure.unit`]} className="mb-0">
              {({ id, describedBy, invalid }) => (
                <Input id={id} value={m.unit || ''} maxLength={MAX_UNIT} disabled={locked} aria-describedby={describedBy}
                  aria-invalid={invalid} placeholder={t('or.q.tpl.unitPh')} onChange={(e) => setMeasure({ unit: e.target.value })} />
              )}
            </Field>
            <div className="grid grid-cols-2 gap-2">
              <Field label={t('or.q.tpl.min')} name={`${tp}.measure.min`} error={errors[`${tp}.measure.min`]} className="mb-0">
                {({ id, describedBy, invalid }) => (
                  <Input id={id} inputMode="decimal" value={m.min || ''} disabled={locked} aria-describedby={describedBy}
                    aria-invalid={invalid} onChange={(e) => setMeasure({ min: e.target.value })} />
                )}
              </Field>
              <Field label={t('or.q.tpl.max')} name={`${tp}.measure.max`} error={errors[`${tp}.measure.max`]} className="mb-0">
                {({ id, describedBy, invalid }) => (
                  <Input id={id} inputMode="decimal" value={m.max || ''} disabled={locked} aria-describedby={describedBy}
                    aria-invalid={invalid} onChange={(e) => setMeasure({ max: e.target.value })} />
                )}
              </Field>
            </div>
            <p className="text-xs text-muted-foreground @md:col-span-2">{t('or.q.tpl.rangeHint')}</p>
          </>
        )}
      </div>

      {/* Kanıt */}
      <Field label={t('or.q.tpl.evidence')} name={`${tp}.evidence`} error={errors[`${tp}.evidence`]}
        hint={t('or.q.tpl.evidenceHint')} className="mb-0">
        {({ id, describedBy, invalid }) => (
          <NativeSelect id={id} value={task.evidence || 'none'} disabled={locked} aria-describedby={describedBy}
            aria-invalid={invalid} data-slot="or-tpl-evidence"
            onChange={(e) => onChange({ evidence: e.target.value === 'none' ? undefined : e.target.value }, ['evidence'])}>
            {EVIDENCE.map((k) => <NativeSelectOption key={k} value={k}>{t(`or.q.evidence.${k}`)}</NativeSelectOption>)}
          </NativeSelect>
        )}
      </Field>

      {/* Talimat */}
      <Field label={t('or.q.tpl.instructions')} name={`${tp}.instructions`} error={errors[`${tp}.instructions`]}
        hint={t('or.q.tpl.instructionsHint', (task.instructions || '').length, MAX_INSTRUCTIONS)} className="mb-0">
        {({ id, describedBy, invalid }) => (
          <Textarea id={id} rows={4} value={task.instructions || ''} disabled={locked} aria-describedby={describedBy}
            aria-invalid={invalid} data-slot="or-tpl-instructions" placeholder={t('or.q.tpl.instructionsPh')}
            onChange={(e) => onChange({ instructions: e.target.value || undefined }, ['instructions'])} />
        )}
      </Field>

      {/* Alt adımlar */}
      <div data-slot="or-tpl-steps" data-field={`${tp}.steps`} className="flex flex-col gap-2">
        <div className="flex items-center justify-between gap-2">
          <span className="text-sm font-medium">{t('or.q.tpl.steps')}</span>
          <span className="text-xs tabular-nums text-muted-foreground">{t('or.tpl.countOf', steps.length, MAX_STEPS)}</span>
        </div>
        <p className="text-xs text-muted-foreground">{t('or.q.tpl.stepsHint')}</p>
        {steps.length > 0 && (
          <ol className="flex flex-col gap-2">
            {steps.map((s, i) => {
              const ek = `${tp}.steps.${i}.text`
              return (
                <li key={s.id || i} data-field={ek} className="flex flex-col gap-1">
                  <div className="flex items-center gap-2">
                    <span aria-hidden="true" className="w-5 shrink-0 text-right text-xs tabular-nums text-muted-foreground">{i + 1}.</span>
                    <Input value={s.text} maxLength={MAX_STEP} disabled={locked} aria-label={t('or.q.tpl.stepN', i + 1)}
                      aria-invalid={errors[ek] ? true : undefined} aria-describedby={errors[ek] ? `${uid}-st${i}` : undefined}
                      data-slot="or-tpl-step" onChange={(e) => setStep(i, e.target.value)} />
                    {!locked && (
                      <Button type="button" variant="ghost" size="icon-sm" className="pointer-coarse:size-10"
                        aria-label={t('or.q.tpl.stepRemove', i + 1)} data-slot="or-tpl-step-remove"
                        onClick={() => onChange({ steps: steps.length > 1 ? steps.filter((_, j) => j !== i) : undefined }, ['steps'])}>
                        <Trash2 aria-hidden="true" />
                      </Button>
                    )}
                  </div>
                  <InlineError id={`${uid}-st${i}`}>{errors[ek]}</InlineError>
                </li>
              )
            })}
          </ol>
        )}
        {!locked && (
          <Button type="button" variant="outline" size="sm" className="self-start pointer-coarse:h-10" data-slot="or-tpl-step-add"
            disabled={steps.length >= MAX_STEPS}
            onClick={() => onChange({ steps: [...steps, { id: newStepId(steps), text: '' }] }, ['steps'])}>
            <Plus aria-hidden="true" />{t('or.q.tpl.stepAdd')}
          </Button>
        )}
        <InlineError>{errors[`${tp}.steps`]}</InlineError>
      </div>

      {/* Sistem doğrulaması */}
      <div data-slot="or-tpl-verify" className="flex flex-col gap-2">
        <div className="flex items-center gap-2 pointer-coarse:min-h-10">
          <Switch id={`${uid}-ver`} checked={!!v} disabled={locked} data-slot="or-tpl-verify-switch"
            onCheckedChange={(on) => onChange({ verify: on ? { signal: signalDefs[0]?.key || '', op: 'eq', value: '0' } : undefined }, ['verify'])} />
          <Label htmlFor={`${uid}-ver`} className="text-sm font-normal">{t('or.q.tpl.verify')}</Label>
        </div>
        <p className="text-xs text-muted-foreground">{t('or.q.tpl.verifyHint')}</p>
        {v && (
          <div className="grid grid-cols-1 gap-2 @md:grid-cols-[minmax(0,2fr)_minmax(0,1fr)_minmax(0,1fr)]">
            <Field label={t('or.q.tpl.verifySignal')} name={`${tp}.verify.signal`} error={errors[`${tp}.verify.signal`]} className="mb-0">
              {({ id, describedBy, invalid }) => (
                <NativeSelect id={id} value={v.signal || ''} disabled={locked} aria-describedby={describedBy} aria-invalid={invalid}
                  data-slot="or-tpl-verify-signal" onChange={(e) => onChange({ verify: { ...v, signal: e.target.value } }, ['verify'])}>
                  {!v.signal && <NativeSelectOption value="">{t('or.q.tpl.verifyChoose')}</NativeSelectOption>}
                  {signalDefs.map((d) => <NativeSelectOption key={d.key} value={d.key}>{t(`or.sig.${d.key}.label`)}</NativeSelectOption>)}
                </NativeSelect>
              )}
            </Field>
            <Field label={t('or.q.tpl.verifyOp')} name={`${tp}.verify.op`} error={errors[`${tp}.verify.op`]} className="mb-0">
              {({ id, describedBy, invalid }) => (
                <NativeSelect id={id} value={v.op || 'eq'} disabled={locked} aria-describedby={describedBy} aria-invalid={invalid}
                  data-slot="or-tpl-verify-op" onChange={(e) => onChange({ verify: { ...v, op: e.target.value } }, ['verify'])}>
                  {VERIFY_OPS.map((k) => <NativeSelectOption key={k} value={k}>{`${OP_SYMBOL[k]} ${t(`or.q.op.${k}`)}`}</NativeSelectOption>)}
                </NativeSelect>
              )}
            </Field>
            <Field label={t('or.q.tpl.verifyValue')} name={`${tp}.verify.value`} error={errors[`${tp}.verify.value`]} className="mb-0">
              {({ id, describedBy, invalid }) => (
                <Input id={id} inputMode="numeric" value={v.value ?? ''} disabled={locked} aria-describedby={describedBy}
                  aria-invalid={invalid} data-slot="or-tpl-verify-value"
                  onChange={(e) => onChange({ verify: { ...v, value: e.target.value } }, ['verify'])} />
              )}
            </Field>
          </div>
        )}
      </div>

      {/* Dört göz */}
      <div className="flex flex-col gap-1">
        <div className="flex items-center gap-2 pointer-coarse:min-h-10">
          <Switch id={`${uid}-4e`} checked={task.four_eyes === true} disabled={locked} data-slot="or-tpl-four-eyes"
            onCheckedChange={(on) => onChange({ four_eyes: on ? true : undefined }, ['four_eyes'])} />
          <Label htmlFor={`${uid}-4e`} className="text-sm font-normal">{t('or.q.tpl.fourEyes')}</Label>
        </div>
        <p className="text-xs text-muted-foreground">{t('or.q.tpl.fourEyesHint')}</p>
      </div>
    </div>
  )
}
