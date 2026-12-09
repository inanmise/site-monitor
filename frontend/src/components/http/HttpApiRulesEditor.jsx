import { Plus, Trash2, ListChecks, Undo2 } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import { FormField, FormGrid, FormHint } from '../monitoring/MonitorForm.jsx'
import { ADV_LIMITS } from './httpAdvancedModel.js'
import {
  HEADER_OPS, JSON_OPS, MAX_RULES, RULE_KINDS, RULE_LIMITS, emptyRule, isMirrorable, simpleRules,
} from './httpRulesModel.js'

/**
 * HTTP izlemesinin "Yanıt doğrulaması" parçası (İ3 §15, 2026-12-03). İki kip:
 * <ul>
 *   <li><b>Basit</b> (varsayılan, eski davranış) — tek JSON yolu + beklenen değer; yük 2026-10-01'den beri aynı.</li>
 *   <li><b>Kural listesi</b> — ≤ 10 kural (JSON yolu + = ≠ &lt; &gt; içerir var düzenli ifade, yanıt başlığı, son adres,
 *       yanıt boyutu), VE / VEYA. Tek JSON = / var kuralına inen liste "Basit görünüme dön" ile geri çevrilebilir.</li>
 * </ul>
 * Hata anahtarları sunucununkiyle aynı (`rules[N].<alan>`, `rules`) — sunucu 400'ü de alanın altına düşer.
 *
 * <p>Test kancaları: kök `data-slot="http-rules"` (`data-mode` simple | rules), kural kutusu `http-rule` (`data-kind`),
 * ekle `http-rules-add`, kipe geç `http-rules-switch`, basite dön `http-rules-simple`.
 */
export default function HttpApiRulesEditor({ form, set, fe }) {
  const t = useT()
  const rules = form.rules || []
  const setRules = (next, clearKey) => set({ rules: next }, clearKey)
  const update = (i, patch) => {
    const next = rules.map((r, k) => (k === i ? { ...r, ...patch } : r))
    setRules(next)
    for (const key of Object.keys(patch)) fe.clear(`rules[${i}].${key}`)
    fe.clear('rules')
  }

  // Saklı listede okunamayan kural (İ3 inceleme M1): denetim onu ihlal sayar; burada görünmez — kayıt listeyi yeniden yazar
  const invalidBand = form.rulesInvalid > 0 ? (
    <AlertBanner tone="warning" className="mb-0" title={t('http.rules.invalidStoredTitle', form.rulesInvalid)}>
      <span data-slot="http-rules-invalid" data-count={form.rulesInvalid}>{t('http.rules.invalidStoredBody')}</span>
    </AlertBanner>
  ) : null

  if (!form.rulesMode) {
    return (
      <div data-slot="http-rules" data-mode="simple" className="flex min-w-0 flex-col gap-3">
        {invalidBand}
        <FormGrid>
          <FormField label={t('http.adv.jsonPath')} hint={t('http.adv.jsonPathHint')} {...fe.fieldProps('advJsonPath')}>
            {({ id, describedBy, invalid }) => (
              <Input id={id} aria-describedby={describedBy} aria-invalid={invalid} autoComplete="off" spellCheck={false}
                maxLength={ADV_LIMITS.maxJsonPath} value={form.jsonPath} placeholder="$.status" className="font-mono"
                onChange={(e) => set({ jsonPath: e.target.value }, 'advJsonPath')} />
            )}
          </FormField>
          <FormField label={t('http.adv.jsonExpected')} hint={t('http.adv.jsonExpectedHint')}>
            {({ id, describedBy }) => (
              <Input id={id} aria-describedby={describedBy} autoComplete="off" spellCheck={false}
                maxLength={ADV_LIMITS.maxJsonExpected} value={form.jsonExpected} placeholder="ok"
                onChange={(e) => set({ jsonExpected: e.target.value })} />
            )}
          </FormField>
        </FormGrid>
        <div className="flex min-w-0 flex-wrap items-center gap-2">
          <Button type="button" variant="outline" size="sm" data-slot="http-rules-switch" className="pointer-coarse:h-10"
            onClick={() => {
              const start = simpleRules(form)
              set({ rulesMode: true, rules: start.length ? start : [emptyRule('JSON')], ruleLogic: form.ruleLogic || 'AND' }, 'advJsonPath')
            }}>
            <ListChecks size={14} aria-hidden="true" />{t('http.rules.switch')}
          </Button>
          <span className="min-w-0 text-xs text-muted-foreground">{t('http.rules.switchHint')}</span>
        </div>
      </div>
    )
  }

  const mirrorable = isMirrorable(rules, form.ruleLogic)
  return (
    <div data-slot="http-rules" data-mode="rules" className="flex min-w-0 flex-col gap-3">
      {invalidBand}
      <FormHint full={false}>{t('http.rules.intro')}</FormHint>
      {rules.length >= 2 && (
        <div className="flex min-w-0 flex-wrap items-center gap-2">
          <span className="text-sm font-medium">{t('http.rules.logic')}</span>
          <SegmentedControl ariaLabel={t('http.rules.logic')} value={form.ruleLogic === 'OR' ? 'OR' : 'AND'}
            onChange={(v) => set({ ruleLogic: v })}
            options={[{ value: 'AND', label: t('http.rules.logicAnd') }, { value: 'OR', label: t('http.rules.logicOr') }]} />
        </div>
      )}
      {fe.errors?.rules && (
        <p role="alert" data-field="rules" className="text-sm font-medium text-destructive">{fe.errors.rules}</p>
      )}
      <ol className="flex min-w-0 flex-col gap-2.5">
        {rules.map((r, i) => (
          <li key={r.uid || i} data-slot="http-rule" data-kind={r.kind}
            className="flex min-w-0 flex-col gap-2.5 rounded-lg border bg-background p-3">
            <div className="flex min-w-0 flex-wrap items-end gap-2">
              <FormField label={t('http.rules.kind')} className="min-w-[10rem] flex-1">
                {({ id }) => (
                  <NativeSelect id={id} value={r.kind} className="w-full pointer-coarse:min-h-10"
                    onChange={(e) => {
                      const kind = e.target.value
                      const fresh = emptyRule(kind)
                      const next = rules.map((x, k) => (k === i ? { ...fresh, uid: x.uid } : x))
                      setRules(next)
                      for (const key of ['path', 'name', 'op', 'value', 'min', 'max']) fe.clear(`rules[${i}].${key}`)
                    }}>
                    {RULE_KINDS.map((k) => <NativeSelectOption key={k} value={k}>{t(`http.rules.kind.${k}`)}</NativeSelectOption>)}
                  </NativeSelect>
                )}
              </FormField>
              {(r.kind === 'JSON' || r.kind === 'HEADER') && (
                <FormField label={t('http.rules.op')} className="min-w-[10rem] flex-1" {...fe.fieldProps(`rules[${i}].op`)}>
                  {({ id, invalid }) => (
                    <NativeSelect id={id} value={r.op} aria-invalid={invalid} className="w-full pointer-coarse:min-h-10"
                      onChange={(e) => update(i, { op: e.target.value })}>
                      {(r.kind === 'JSON' ? JSON_OPS : HEADER_OPS).map((op) => (
                        <NativeSelectOption key={op} value={op}>{t(`http.rules.op.${op}`)}</NativeSelectOption>
                      ))}
                    </NativeSelect>
                  )}
                </FormField>
              )}
              <Button type="button" variant="ghost" size="icon" data-slot="http-rule-remove"
                aria-label={t('http.rules.remove', i + 1)} className="shrink-0 pointer-coarse:size-10"
                onClick={() => {
                  setRules(rules.filter((_, k) => k !== i))
                  fe.clear('rules')
                }}>
                <Trash2 size={16} aria-hidden="true" />
              </Button>
            </div>
            <RuleFields r={r} i={i} update={update} fe={fe} t={t} />
          </li>
        ))}
      </ol>
      <div className="flex min-w-0 flex-wrap items-center gap-2">
        <Button type="button" variant="outline" size="sm" data-slot="http-rules-add" className="pointer-coarse:h-10"
          disabled={rules.length >= MAX_RULES}
          onClick={() => { setRules([...rules, emptyRule(rules.length ? 'HEADER' : 'JSON')]); fe.clear('rules') }}>
          <Plus size={14} aria-hidden="true" />{t('http.rules.add')}
        </Button>
        {rules.length >= MAX_RULES && <span className="text-xs text-muted-foreground">{t('http.rules.limit', MAX_RULES)}</span>}
        <Button type="button" variant="ghost" size="sm" data-slot="http-rules-simple" className="pointer-coarse:h-10"
          disabled={!mirrorable} title={mirrorable ? undefined : t('http.rules.simpleBlocked')}
          onClick={() => {
            const r = rules[0]
            set({ rulesMode: false, jsonPath: r ? r.path : '', jsonExpected: r && r.op === 'EQ' ? String(r.value ?? '') : '' }, 'rules')
          }}>
          <Undo2 size={14} aria-hidden="true" />{t('http.rules.simple')}
        </Button>
      </div>
      {!mirrorable && <FormHint full={false}>{t('http.rules.simpleBlocked')}</FormHint>}
    </div>
  )
}

/** Türün alanları (değer kutuları). */
function RuleFields({ r, i, update, fe, t }) {
  const f = `rules[${i}]`
  if (r.kind === 'SIZE') {
    return (
      <FormGrid>
        <FormField label={t('http.rules.min')} hint={t('http.rules.sizeHint')} {...fe.fieldProps(`${f}.min`)}>
          {({ id, describedBy, invalid }) => (
            <Input id={id} aria-describedby={describedBy} aria-invalid={invalid} inputMode="numeric" autoComplete="off"
              value={r.min} placeholder="0" onChange={(e) => update(i, { min: e.target.value })} />
          )}
        </FormField>
        <FormField label={t('http.rules.max')} {...fe.fieldProps(`${f}.max`)}>
          {({ id, describedBy, invalid }) => (
            <Input id={id} aria-describedby={describedBy} aria-invalid={invalid} inputMode="numeric" autoComplete="off"
              value={r.max} placeholder={String(RULE_LIMITS.maxSizeBytes)} onChange={(e) => update(i, { max: e.target.value })} />
          )}
        </FormField>
      </FormGrid>
    )
  }
  if (r.kind === 'FINAL_URL') {
    return (
      <FormField label={t('http.rules.finalUrl')} hint={t('http.rules.finalUrlHint')} {...fe.fieldProps(`${f}.value`)}>
        {({ id, describedBy, invalid }) => (
          <Input id={id} aria-describedby={describedBy} aria-invalid={invalid} autoComplete="off" spellCheck={false}
            maxLength={2000} value={r.value} placeholder="https://ornek.com/panel" className="font-mono"
            onChange={(e) => update(i, { value: e.target.value })} />
        )}
      </FormField>
    )
  }
  const isJson = r.kind === 'JSON'
  return (
    <FormGrid>
      {isJson ? (
        <FormField label={t('http.adv.jsonPath')} {...fe.fieldProps(`${f}.path`)}>
          {({ id, describedBy, invalid }) => (
            <Input id={id} aria-describedby={describedBy} aria-invalid={invalid} autoComplete="off" spellCheck={false}
              maxLength={RULE_LIMITS.maxPath} value={r.path} placeholder="$.status" className="font-mono"
              onChange={(e) => update(i, { path: e.target.value })} />
          )}
        </FormField>
      ) : (
        <FormField label={t('http.rules.headerName')} hint={t('http.rules.headerNameHint')} {...fe.fieldProps(`${f}.name`)}>
          {({ id, describedBy, invalid }) => (
            <Input id={id} aria-describedby={describedBy} aria-invalid={invalid} autoComplete="off" spellCheck={false}
              maxLength={RULE_LIMITS.maxHeaderName} value={r.name} placeholder="X-Cache" className="font-mono"
              onChange={(e) => update(i, { name: e.target.value })} />
          )}
        </FormField>
      )}
      {r.op !== 'EXISTS' && (
        <FormField label={t('http.rules.value')}
          hint={isJson && r.op === 'REGEX' ? t('http.rules.regexHint') : !isJson ? t('http.rules.headerValueHint') : undefined}
          {...fe.fieldProps(`${f}.value`)}>
          {({ id, describedBy, invalid }) => (
            <Input id={id} aria-describedby={describedBy} aria-invalid={invalid} autoComplete="off" spellCheck={false}
              maxLength={RULE_LIMITS.maxValue} value={r.value}
              inputMode={r.op === 'LT' || r.op === 'GT' ? 'decimal' : undefined}
              placeholder={r.op === 'LT' || r.op === 'GT' ? '500' : r.op === 'REGEX' ? '^UP$' : isJson ? 'UP' : 'HIT'}
              className={r.op === 'REGEX' ? 'font-mono' : undefined}
              onChange={(e) => update(i, { value: e.target.value })} />
          )}
        </FormField>
      )}
    </FormGrid>
  )
}
