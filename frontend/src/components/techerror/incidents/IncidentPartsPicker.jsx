import { useT } from '../../../i18n/index.jsx'
import { Button } from '@/components/shadcn/button'
import { Checkbox } from '@/components/shadcn/checkbox'
import { DEFAULT_PARTS, DESCRIPTION_PARTS, FACT_PARTS, TEXT_PARTS, orderParts, partHintKey, partLabelKey } from './incidentImportModel.js'

/**
 * Olay kaydından konu alırken AÇIKLAMAYA alınacak bölümlerin seçimi (2026-12-24, kullanıcı isteği: "açıklamaya alınacak
 * bölümler kısmı daha da genişletilebilir; kullanıcı duruma göre seçimini sağlar"). İki grup: metin bölümleri (kök neden,
 * iş etkisi, çözüm, teknik açıklama) ve olay bilgileri (teknik hata adedi, etkilenen müşteri, zaman çizelgesi, kesinti,
 * sınıflandırma, servisler, kodlar, problem tipi, SLA). Hem kanal raporundaki "Olay kaydından al" penceresi hem olay
 * kaydındaki "Teknik hata raporuna ekle" penceresi bunu kullanır.
 *
 * <p>Denetimli: `value` (Set) + `onChange(nextSet)`. `idPrefix` sayfadaki benzersiz kimlik öneki.
 */
export default function IncidentPartsPicker({ value, onChange, idPrefix = 'te-inc-part', disabled = false }) {
  const t = useT()
  const set = value instanceof Set ? value : new Set(value || [])

  function toggle(p, on) {
    const next = new Set(set)
    if (on) next.add(p)
    else next.delete(p)
    onChange(new Set(orderParts([...next])))
  }

  const allOn = DESCRIPTION_PARTS.every((p) => set.has(p))
  const isDefault = set.size === DEFAULT_PARTS.length && DEFAULT_PARTS.every((p) => set.has(p))

  return (
    <fieldset className="m-0 flex min-w-0 flex-col gap-3 border-0 p-0" data-slot="te-inc-parts" disabled={disabled}>
      <legend className="mb-1 p-0 text-sm font-medium">{t('te.inc.parts')}</legend>
      <PartGroup id={`${idPrefix}-grp-text`} title={t('te.inc.partsText')} parts={TEXT_PARTS} set={set} idPrefix={idPrefix}
        onToggle={toggle} slot="te-inc-parts-text" disabled={disabled} />
      <PartGroup id={`${idPrefix}-grp-facts`} title={t('te.inc.partsFacts')} hint={t('te.inc.partsFactsHint')} parts={FACT_PARTS}
        set={set} idPrefix={idPrefix} onToggle={toggle} slot="te-inc-parts-facts" disabled={disabled} />
      <div className="flex flex-wrap gap-2" data-slot="te-inc-parts-actions">
        <Button type="button" size="sm" variant="outline" className="pointer-coarse:h-10" disabled={disabled || allOn}
          onClick={() => onChange(new Set(DESCRIPTION_PARTS))} data-slot="te-inc-parts-all">
          {t('te.inc.partsAll')}
        </Button>
        <Button type="button" size="sm" variant="outline" className="pointer-coarse:h-10" disabled={disabled || isDefault}
          onClick={() => onChange(new Set(DEFAULT_PARTS))} data-slot="te-inc-parts-default">
          {t('te.inc.partsDefault')}
        </Button>
        <Button type="button" size="sm" variant="ghost" className="pointer-coarse:h-10" disabled={disabled || set.size === 0}
          onClick={() => onChange(new Set())} data-slot="te-inc-parts-clear">
          {t('te.inc.partsClear')}
        </Button>
      </div>
      {set.size === 0 && <p className="m-0 text-xs text-muted-foreground" data-slot="te-inc-parts-none">{t('te.inc.partsNone')}</p>}
    </fieldset>
  )
}

function PartGroup({ id, title, hint, parts, set, idPrefix, onToggle, slot, disabled }) {
  const t = useT()
  return (
    <div role="group" aria-labelledby={`${id}-title`} aria-describedby={hint ? `${id}-hint` : undefined}
      className="flex min-w-0 flex-col gap-1.5" data-slot={slot}>
      <p id={`${id}-title`} className="m-0 text-xs font-medium uppercase tracking-wide text-muted-foreground">{title}</p>
      {hint && <p id={`${id}-hint`} className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{hint}</p>}
      <div className="grid gap-x-3 gap-y-1 sm:grid-cols-2">
        {parts.map((p) => {
          const hk = partHintKey(p)
          const cid = `${idPrefix}-${p}`
          return (
            <div key={p} className="flex min-h-10 items-start gap-2.5 py-1" data-slot="te-inc-part" data-part={p}>
              <Checkbox id={cid} className="mt-0.5" checked={set.has(p)} disabled={disabled} onCheckedChange={(c) => onToggle(p, c === true)}
                aria-labelledby={`${cid}-label`} aria-describedby={hk ? `${cid}-hint` : undefined} />
              <div className="flex min-w-0 flex-col gap-0.5">
                <label id={`${cid}-label`} htmlFor={cid} className="text-sm leading-snug [overflow-wrap:anywhere]">{t(partLabelKey(p))}</label>
                {hk && <span id={`${cid}-hint`} className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t(hk)}</span>}
              </div>
            </div>
          )
        })}
      </div>
    </div>
  )
}
