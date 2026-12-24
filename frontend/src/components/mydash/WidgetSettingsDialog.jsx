import { useRef, useState } from 'react'
import { Settings2 } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import Field from '../ui/Field.jsx'
import { focusFormError } from '../../utils/formErrors.js'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import AlertBanner from '../ui/AlertBanner.jsx'
import {
  TITLE_MAX, customThresholds, greenCountRange, normalizeTitle, sameThresholds, thresholdDefaults, thresholdKind,
  thresholdRuleParts, titleLength, titleProblem, validateThresholdInputs,
} from './dashSettingsModel.js'
import { NOTE_MAX, NOTE_TYPE, QUICK_LINKS_TYPE, normalizeNote, sameLinks } from './personalModel.js'
import { LinksEditor, NoteField, draftsOf, noteError, validateDrafts } from './PersonalSettingsFields.jsx'

/** Eşik alanlarının etiket / ipucu anahtarları — çeşide göre. */
const TH_FIELDS = Object.freeze({
  count: [['warn', 'mydash.wset.thWarn'], ['crit', 'mydash.wset.thCrit']],
  rate: [['warn', 'mydash.wset.thRateWarn'], ['crit', 'mydash.wset.thRateCrit']],
  age: [['crit', 'mydash.wset.thAgeCrit']],
})
const TH_HINT = Object.freeze({ count: 'mydash.wset.thHintCount', rate: 'mydash.wset.thHintRate', age: 'mydash.wset.thHintAge' })

const asText = (v) => (v == null ? '' : String(v))

/**
 * Kutu ayarları penceresi (P-C, 2026-12-24): kutunun ADI (boş = varsayılan çevrilmiş ad) ve — renkli panelde eşik varsa —
 * kendi EŞİKLERİ. Kurallar dashSettingsModel'den (sunucuyla aynı); alan hatası alanın altında. Kayıt yalnız DEĞİŞEN alanları
 * gönderir (`onSubmit({title?, thresholds?})`); hiçbir şey değişmediyse pencere istek göndermeden kapanır.
 */
export default function WidgetSettingsDialog({ widget, onSubmit, onClose }) {
  const t = useT()
  const bodyRef = useRef(null)
  const type = widget.type
  const kind = thresholdKind(type)
  const defaults = thresholdDefaults(type)
  const storedTh = customThresholds(type, widget.thresholds)
  const defaultTitle = t('mydash.w.' + type)
  const [title, setTitle] = useState(() => normalizeTitle(widget.title) || '')
  const [th, setTh] = useState(() => ({ warn: asText(storedTh?.warn), crit: asText(storedTh?.crit) }))
  const [tried, setTried] = useState(false)
  // P-B (2026-12-24): not ve hızlı bağlantılar — yalnız kendi türünde
  const isNote = type === NOTE_TYPE
  const isLinks = type === QUICK_LINKS_TYPE
  const [note, setNote] = useState(() => (isNote ? normalizeNote(widget.note) || '' : ''))
  const [drafts, setDrafts] = useState(() => (isLinks ? draftsOf(widget.links) : []))
  const origin = typeof window !== 'undefined' ? window.location.origin : null

  const titleErr = titleProblem(title)
  const thCheck = validateThresholdInputs(type, th)
  const noteErr = isNote ? noteError(note) : null
  const linkCheck = isLinks ? validateDrafts(drafts, origin) : { links: [], errors: {} }
  // Eşik ve bağlantı hataları kayıt denemesinden sonra (ilk alanı yazarken "ikisi de gerekli" uyarısı belirmesin); ad / not hatası hemen
  const errors = {
    title: titleErr ? t('mydash.wset.err.' + titleErr, TITLE_MAX) : null,
    note: noteErr ? t(noteErr, NOTE_MAX) : null,
    ...(tried ? Object.fromEntries(Object.entries(thCheck.errors).map(([k, [key, ...args]]) => ['th.' + k, t(key, ...args)])) : {}),
  }

  const submit = () => {
    setTried(true)
    const all = {
      title: titleErr ? 'x' : null,
      note: noteErr ? 'x' : null,
      ...Object.fromEntries(Object.keys(linkCheck.errors).map((k) => [k, 'x'])),
      ...Object.fromEntries(Object.keys(thCheck.errors).map((k) => ['th.' + k, 'x'])),
    }
    if (Object.values(all).some(Boolean)) {
      // Hata metinleri bir sonraki çizimde görünür; odak ilk hatalı alana
      setTimeout(() => focusFormError(all, bodyRef.current), 0)
      return
    }
    const patch = {}
    const nextTitle = normalizeTitle(title)
    if (nextTitle !== (normalizeTitle(widget.title) || null)) patch.title = nextTitle
    if (kind && !sameThresholds(thCheck.thresholds, storedTh) && (thCheck.thresholds || storedTh)) patch.thresholds = thCheck.thresholds
    if (isNote && (normalizeNote(note) || null) !== (normalizeNote(widget.note) || null)) patch.note = normalizeNote(note)
    if (isLinks && !sameLinks(linkCheck.links, widget.links)) patch.links = linkCheck.links.length ? linkCheck.links : null
    if (!Object.keys(patch).length) { onClose(); return }
    onSubmit(patch)
  }

  const resetThresholds = () => { setTh({ warn: '', crit: '' }) }
  const filled = (k) => String(th[k] ?? '').trim() !== ''
  // Yer tutucu (inceleme 2026-12-24): iki alan da boşken varsayılan değer (varsayılan kural geçerli); biri doluyken boş alan
  // KULLANILMAZ — adette "Kullanılmıyor" yazar (varsayılan değeri göstermek yanıltırdı), oranda iki alan birlikte gerekir.
  const placeholderOf = (k) => {
    const otherFilled = (TH_FIELDS[kind] || []).some(([key]) => key !== k && filled(key))
    if (otherFilled) return kind === 'count' ? t('mydash.wset.thNone') : ''
    return defaults && defaults[k] != null ? String(defaults[k]) : t('mydash.wset.thNone')
  }
  // Canlı kural önizlemesi: girilen değerlerle panelin uygulayacağı renk kuralı; değer hatalıyken kural söylenmez
  const thErrorCount = Object.keys(thCheck.errors).length
  const ruleParts = kind && !thErrorCount ? thresholdRuleParts(type, thCheck.thresholds) : []
  const ruleText = ruleParts.map(([key, ...args]) => t(key, ...args)).join(' · ')
  const greenRange = kind && !thErrorCount ? greenCountRange(type, thCheck.thresholds) : null
  const count = titleLength(title)

  return (
    <ModalShell open onClose={onClose} title={t('mydash.wset.dialogTitle', defaultTitle)} icon={Settings2} size="md" scrollBody
      footer={(
        <>
          <Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={onClose}>{t('dlg.cancel')}</Button>
          <Button type="button" className="pointer-coarse:h-10" onClick={submit} data-slot="mydash-wset-save">{t('mydash.wset.save')}</Button>
        </>
      )}>
      <form ref={bodyRef} className="flex min-w-0 flex-col gap-2" data-slot="mydash-wset" data-type={type}
        onSubmit={(e) => { e.preventDefault(); submit() }} noValidate>
        <Field label={t('mydash.wset.titleLabel')} name="title" error={errors.title}
          hint={`${t('mydash.wset.titleHint', defaultTitle)} · ${t('mydash.wset.titleCount', count, TITLE_MAX)}`}>
          {({ id, describedBy, invalid }) => (
            <Input id={id} value={title} onChange={(e) => setTitle(e.target.value)} placeholder={defaultTitle}
              aria-describedby={describedBy} aria-invalid={invalid} autoComplete="off" className="pointer-coarse:h-10"
              data-slot="mydash-wset-title" />
          )}
        </Field>
        {isNote && <NoteField value={note} onChange={setNote} error={errors.note} />}
        {isLinks && <LinksEditor drafts={drafts} onChange={setDrafts} errors={tried ? linkCheck.errors : {}} />}
        {kind && (
          <fieldset className="m-0 flex min-w-0 flex-col gap-1 border-0 p-0" data-slot="mydash-wset-thresholds" data-kind={kind}>
            <legend className="mb-1 text-sm font-semibold">{t('mydash.wset.thTitle')}</legend>
            <p className="m-0 mb-2 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t(TH_HINT[kind])}</p>
            <div className="grid min-w-0 grid-cols-1 gap-x-4 sm:grid-cols-2">
              {TH_FIELDS[kind].map(([k, label]) => (
                <Field key={k} label={t(label)} name={'th.' + k} error={errors['th.' + k]}>
                  {({ id, describedBy, invalid }) => (
                    <Input id={id} value={th[k]} inputMode={kind === 'rate' ? 'decimal' : 'numeric'} placeholder={placeholderOf(k)}
                      onChange={(e) => { const v = e.target.value; setTh((p) => ({ ...p, [k]: v })) }}
                      aria-describedby={describedBy} aria-invalid={invalid} autoComplete="off" className="pointer-coarse:h-10"
                      data-slot={'mydash-wset-th-' + k} />
                  )}
                </Field>
              ))}
            </div>
            <p className="m-0 mb-2 text-sm [overflow-wrap:anywhere]" role="status" aria-live="polite" data-slot="mydash-wset-rule"
              data-state={thErrorCount ? 'invalid' : thCheck.thresholds ? 'custom' : 'default'}>
              {thErrorCount ? t('mydash.wset.ruleInvalid')
                : t(thCheck.thresholds ? 'mydash.wset.rulePreview' : 'mydash.wset.ruleDefault', ruleText)}
            </p>
            {greenRange && (
              <div data-slot="mydash-wset-green-warn">
                <AlertBanner tone="warning" className="mb-2">{t('mydash.wset.greenWarn', greenRange)}</AlertBanner>
              </div>
            )}
            <div className="flex flex-wrap items-center gap-2">
              <Button type="button" variant="outline" size="sm" className="pointer-coarse:h-10" onClick={resetThresholds}
                disabled={!th.warn && !th.crit} data-slot="mydash-wset-th-reset">
                {t('mydash.wset.thReset')}
              </Button>
            </div>
          </fieldset>
        )}
      </form>
    </ModalShell>
  )
}
