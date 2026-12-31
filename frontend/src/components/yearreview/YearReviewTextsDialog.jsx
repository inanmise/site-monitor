import { useCallback, useEffect, useRef, useState } from 'react'
import { PenLine, Plus, RotateCcw, Trash2 } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Skeleton } from '@/components/shadcn/skeleton'
import { Textarea } from '@/components/shadcn/textarea'
import { api } from '../../api/client'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { isUnsureResult } from '../../utils/unsureResult.js'
import AlertBanner from '../ui/AlertBanner.jsx'
import { useDialog } from '../ui/Dialog.jsx'
import Field from '../ui/Field.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import { useToast } from '../ui/Toast.jsx'
import {
  TEXT_FIELDS, TEXT_LIMITS, failureKind, fmtStamp, mapHighlightErrors, rebaseTexts, serverFieldErrors, textLength,
  textsDiff, textsForm, validateTexts,
} from './yearReviewModel.js'

const LIMIT_OF = { intro: TEXT_LIMITS.intro, thanks: TEXT_LIMITS.thanks, invite: TEXT_LIMITS.invite }
const LANGS = ['tr', 'en']

/**
 * Yıl özeti metinleri (giriş, teşekkür, davet, vurgular) — yalnız genel yönetici. Her dil ayrı kayıt; açılışta sunucudan
 * okunur (varsayılanlar doldurulmuş hâlde), yalnız değişen alanlar + `version` gönderilir. Boş bırakılan alan
 * varsayılana döner. Başkası arada kaydettiyse (409) kim / ne zaman söylenir; "Son hâli yükle" güncel metinleri
 * getirir ve kullanıcının değiştirdiği alanları onların üstüne yeniden koyar (yazılan metin kaybolmaz, yeni sürüm taban
 * olur). Sonucu bilinmeyen kayıtta da aynı yol işler.
 */
export default function YearReviewTextsDialog({ open, year, initialLang = 'tr', onClose, onSaved }) {
  const t = useT()
  const { lang: uiLang } = useLanguage()
  const { showConfirm } = useDialog()
  const toast = useToast()
  const [lang, setLang] = useState(LANGS.includes(initialLang) ? initialLang : 'tr')
  const [load, setLoad] = useState({ state: 'loading' })
  const [form, setForm] = useState(null)
  const [base, setBase] = useState(null)
  const [meta, setMeta] = useState(null)
  const [errors, setErrors] = useState({})
  const [banner, setBanner] = useState(null)
  const [saving, setSaving] = useState(false)
  const [refreshing, setRefreshing] = useState(false)
  const seq = useRef(0)
  const ctrl = useRef(null)

  const read = useCallback(async (which) => {
    const my = ++seq.current
    ctrl.current?.abort()
    const ac = new AbortController()
    ctrl.current = ac
    setLoad({ state: 'loading' })
    setErrors({})
    setBanner(null)
    const res = await api.yearReview.texts(year, which, { signal: ac.signal })
    if (my !== seq.current) return
    if (res?.success && res.data) {
      const f = textsForm(res.data)
      setForm(f)
      setBase(f)
      setMeta(res.data)
      setLoad({ state: 'ok' })
      return
    }
    const kind = res ? failureKind(res) : 'failed'
    setLoad({ state: kind === 'unsupported' ? 'unsupported' : 'failed', message: res?.error || null })
  }, [year])

  /** Güncel metinleri okur; eski tabana göre değiştirilen alanlar korunur (rebaseTexts). Okunamazsa form olduğu gibi kalır. */
  const loadLatest = async () => {
    if (!form || !base || refreshing || saving) return
    const my = ++seq.current
    ctrl.current?.abort()
    const ac = new AbortController()
    ctrl.current = ac
    const typed = form
    const oldBase = base
    setRefreshing(true)
    try {
      const res = await api.yearReview.texts(year, lang, { signal: ac.signal })
      if (my !== seq.current) return
      if (res?.success && res.data) {
        const r = rebaseTexts(typed, oldBase, res.data)
        setForm(r.form)
        setBase(r.base)
        setMeta(res.data)
        setErrors({})
        const pending = textsDiff(r.form, r.base, res.data.version) !== null
        setBanner({ kind: 'rebased', kept: r.kept, pending })
        return
      }
      if (res) toast.error(res.error || t('yr.texts.readProblemBody'))
    } finally {
      if (my === seq.current) setRefreshing(false)
    }
  }

  useEffect(() => {
    if (!open) return undefined
    read(lang)
    return () => { seq.current += 1; ctrl.current?.abort() }
    // Dil değişimi `switchLang` ile okunur; burada yalnız açılış / yıl.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, year])

  const dirty = Boolean(form && base && textsDiff(form, base, meta?.version) !== null)
  const locked = saving || refreshing
  const keptText = (kept) => kept
    .map((k) => (k === 'highlights' ? t('yr.texts.highlightsTitle') : t(`yr.texts.field.${k}`)))
    .join(', ')

  const switchLang = async (next) => {
    if (next === lang || locked) return
    if (dirty) {
      const ok = await showConfirm({
        title: t('yr.texts.discardTitle'), message: t('yr.texts.discardBody'),
        confirmText: t('yr.texts.discardConfirm'), cancelText: t('yr.texts.keepEditing'),
      })
      if (!ok) return
    }
    setLang(next)
    read(next)
  }

  const close = async () => {
    if (locked) return
    if (dirty) {
      const ok = await showConfirm({
        title: t('yr.texts.discardTitle'), message: t('yr.texts.discardBody'),
        confirmText: t('yr.texts.discardConfirm'), cancelText: t('yr.texts.keepEditing'),
      })
      if (!ok) return
    }
    onClose?.()
  }

  const setField = (key, value) => {
    setForm((f) => ({ ...f, [key]: value }))
    setErrors((e) => (e[key] ? { ...e, [key]: undefined } : e))
  }

  const setHighlight = (i, part, value) => {
    setForm((f) => ({ ...f, highlights: f.highlights.map((h, j) => (j === i ? { ...h, [part]: value } : h)) }))
    const key = `highlights[${i}].${part}`
    setErrors((e) => (e[key] || e.highlights ? { ...e, [key]: undefined, highlights: undefined } : e))
  }

  const addHighlight = () => {
    setForm((f) => ({ ...f, highlights: [...f.highlights, { title: '', body: '' }] }))
  }

  const removeHighlight = (i) => {
    setForm((f) => ({ ...f, highlights: f.highlights.filter((_, j) => j !== i) }))
    // Satır kayınca alan hataları başka satıra yapışmasın: vurgu hatalarını temizle.
    setErrors((e) => Object.fromEntries(Object.entries(e).filter(([k]) => !k.startsWith('highlights'))))
  }

  const save = async () => {
    if (!form || locked) return
    const client = validateTexts(form)
    if (Object.keys(client).length) {
      setErrors(client)
      setBanner(null)
      return
    }
    const body = textsDiff(form, base, meta?.version)
    if (!body) {
      toast.info(t('yr.texts.nothingChanged'))
      onClose?.()
      return
    }
    setSaving(true)
    setBanner(null)
    try {
      const res = await api.yearReview.saveTexts(year, lang, body)
      if (res?.success && res.data) {
        const f = textsForm(res.data)
        setForm(f)
        setBase(f)
        setMeta(res.data)
        toast.success(t('yr.texts.saved'))
        onSaved?.(res.data, lang)
        onClose?.()
        return
      }
      if (!res) return
      if (res.code === 'CONCURRENT_MODIFICATION') {
        setBanner({
          kind: 'conflict',
          who: res.updated_by_name || null,
          when: res.updated_at || null,
        })
        return
      }
      if (isUnsureResult(res)) {
        setBanner({ kind: 'unsure' })
        return
      }
      const fieldErrs = mapHighlightErrors(serverFieldErrors(res), form)
      if (Object.keys(fieldErrs).length && res.code === 'VALIDATION_FAILED') {
        setErrors(fieldErrs)
        return
      }
      setBanner({ kind: 'server', message: res.error || null })
    } finally {
      setSaving(false)
    }
  }

  const errText = (key, limit) => {
    const v = errors[key]
    if (!v) return undefined
    return v.startsWith('yr.') ? t(v, limit) : v
  }

  const footer = load.state === 'ok' ? (
    <>
      <Button type="button" variant="outline" onClick={close} disabled={locked}>{t('yr.cancel')}</Button>
      <Button type="button" onClick={save} disabled={locked} data-slot="yr-texts-save">
        {saving ? t('yr.texts.saving') : t('yr.texts.save')}
      </Button>
    </>
  ) : (
    <Button type="button" variant="outline" onClick={close}>{t('yr.close')}</Button>
  )

  return (
    <ModalShell open={open} onClose={close} title={t('yr.texts.title', year)} icon={PenLine} size="lg" busy={locked}
      dismissOnBackdrop={false} scrollBody footer={footer}>
      <div data-slot="yr-texts" className="flex min-w-0 flex-col gap-4">
        <div className="flex flex-wrap items-center gap-3">
          <SegmentedControl value={lang} onChange={switchLang} ariaLabel={t('yr.texts.langLabel')}
            options={LANGS.map((l) => ({ value: l, label: t(`yr.texts.lang.${l}`) }))} />
          <p className="min-w-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('yr.texts.blankDefault')}</p>
        </div>

        {load.state === 'loading' && (
          <div data-slot="yr-texts-loading" className="flex flex-col gap-3" aria-busy="true">
            <Skeleton className="h-20 w-full" />
            <Skeleton className="h-20 w-full" />
            <Skeleton className="h-12 w-full" />
          </div>
        )}
        {load.state === 'unsupported' && (
          <AlertBanner tone="info" title={t('yr.unsupportedTitle')}>{t('yr.unsupported')}</AlertBanner>
        )}
        {load.state === 'failed' && (
          <AlertBanner tone="danger" title={t('yr.texts.readProblem')}
            actions={<Button type="button" size="sm" variant="outline" className="pointer-coarse:h-10"
              onClick={() => read(lang)}>{t('yr.retry')}</Button>}>
            {load.message || t('yr.texts.readProblemBody')}
          </AlertBanner>
        )}

        {load.state === 'ok' && form && (
          <>
            {meta?.updated_at ? (
              <p data-slot="yr-texts-meta" className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
                {t('yr.texts.lastSaved', meta.updated_by_name || t('yr.texts.someone'), fmtStamp(meta.updated_at, uiLang))}
              </p>
            ) : (
              <p data-slot="yr-texts-meta" className="text-xs text-muted-foreground">{t('yr.texts.defaultsInUse')}</p>
            )}

            {banner?.kind === 'conflict' && (
              <div data-slot="yr-texts-conflict">
                <AlertBanner tone="warning" role="alert" title={t('yr.texts.conflictTitle')}
                  actions={<Button type="button" size="sm" variant="outline" className="pointer-coarse:h-10"
                    onClick={loadLatest} disabled={locked} data-slot="yr-texts-load-latest">
                    <RotateCcw aria-hidden="true" />{refreshing ? t('yr.texts.loadingLatest') : t('yr.texts.loadLatest')}</Button>}>
                  {(banner.who || banner.when) && (
                    <span className="block" data-slot="yr-texts-conflict-who">
                      {t('yr.texts.conflictWho', banner.who || t('yr.texts.someone'), fmtStamp(banner.when, uiLang))}
                    </span>
                  )}
                  <span className="block">{t('yr.texts.conflictBody')}</span>
                </AlertBanner>
              </div>
            )}
            {banner?.kind === 'unsure' && (
              <div data-slot="yr-texts-unsure">
                <AlertBanner tone="warning" role="alert" title={t('yr.texts.unsureTitle')}
                  actions={<Button type="button" size="sm" variant="outline" className="pointer-coarse:h-10"
                    onClick={loadLatest} disabled={locked} data-slot="yr-texts-load-latest">
                    <RotateCcw aria-hidden="true" />{refreshing ? t('yr.texts.loadingLatest') : t('yr.texts.loadLatest')}</Button>}>
                  {t('yr.texts.unsureBody')}
                </AlertBanner>
              </div>
            )}
            {banner?.kind === 'rebased' && (
              <div data-slot="yr-texts-rebased" data-kept={banner.kept.join(',')}>
                <AlertBanner tone="info" role="status" title={t('yr.texts.rebasedTitle')}>
                  {banner.kept.length === 0
                    ? t('yr.texts.rebasedNone')
                    : banner.pending
                      ? t('yr.texts.rebasedKept', keptText(banner.kept))
                      : t('yr.texts.rebasedSaved')}
                </AlertBanner>
              </div>
            )}
            {banner?.kind === 'server' && (
              <AlertBanner tone="danger" role="alert" title={t('yr.texts.saveProblem')}>
                {banner.message || t('yr.texts.saveProblemBody')}
              </AlertBanner>
            )}

            {TEXT_FIELDS.map((key) => {
              const len = textLength(form[key])
              const limit = LIMIT_OF[key]
              return (
                <Field key={key} name={key} label={t(`yr.texts.field.${key}`)} error={errText(key, limit)}
                  hint={t('yr.texts.count', len, limit)} hintTone={len > limit ? 'warn' : undefined}>
                  {({ id, describedBy, invalid }) => (
                    <Textarea id={id} aria-describedby={describedBy} aria-invalid={invalid} rows={key === 'invite' ? 3 : 5}
                      value={form[key]} onChange={(e) => setField(key, e.target.value)} disabled={locked}
                      data-slot={`yr-texts-${key}`} />
                  )}
                </Field>
              )
            })}

            <fieldset className="m-0 flex min-w-0 flex-col gap-3 border-0 p-0" data-slot="yr-texts-highlights">
              <legend className="mb-1 text-sm font-semibold">{t('yr.texts.highlightsTitle')}</legend>
              <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
                {t('yr.texts.highlightsHint', TEXT_LIMITS.highlights)}
              </p>
              {errors.highlights && (
                <p className="text-xs text-destructive" data-slot="yr-texts-highlights-error">
                  {errText('highlights', TEXT_LIMITS.highlights)}
                </p>
              )}
              {form.highlights.length === 0 && (
                <p className="text-sm text-muted-foreground" data-slot="yr-texts-highlights-empty">
                  {t('yr.texts.noHighlights')}
                </p>
              )}
              <ol className="m-0 flex list-none flex-col gap-3 p-0">
                {form.highlights.map((h, i) => (
                  <li key={i} data-slot="yr-texts-highlight"
                    className="flex min-w-0 flex-col gap-2 rounded-lg border border-border bg-muted/30 p-3">
                    <div className="flex items-center justify-between gap-2">
                      <span className="text-xs font-semibold text-muted-foreground">{t('yr.texts.highlightN', i + 1)}</span>
                      <Button type="button" variant="ghost" size="sm" className="pointer-coarse:h-10"
                        onClick={() => removeHighlight(i)} disabled={locked}
                        aria-label={t('yr.texts.removeHighlight', i + 1)}>
                        <Trash2 aria-hidden="true" />{t('yr.texts.remove')}
                      </Button>
                    </div>
                    <Field name={`highlights[${i}].title`} label={t('yr.texts.highlightTitle')} className="mb-0"
                      error={errText(`highlights[${i}].title`, TEXT_LIMITS.highlightTitle)}
                      hint={t('yr.texts.count', textLength(h.title), TEXT_LIMITS.highlightTitle)}>
                      {({ id, describedBy, invalid }) => (
                        <Input id={id} aria-describedby={describedBy} aria-invalid={invalid} value={h.title}
                          onChange={(e) => setHighlight(i, 'title', e.target.value)} disabled={locked} />
                      )}
                    </Field>
                    <Field name={`highlights[${i}].body`} label={t('yr.texts.highlightBody')} className="mb-0"
                      error={errText(`highlights[${i}].body`, TEXT_LIMITS.highlightBody)}
                      hint={t('yr.texts.count', textLength(h.body), TEXT_LIMITS.highlightBody)}>
                      {({ id, describedBy, invalid }) => (
                        <Textarea id={id} aria-describedby={describedBy} aria-invalid={invalid} rows={2} value={h.body}
                          onChange={(e) => setHighlight(i, 'body', e.target.value)} disabled={locked} />
                      )}
                    </Field>
                  </li>
                ))}
              </ol>
              <div>
                <Button type="button" variant="outline" size="sm" className="pointer-coarse:h-10" onClick={addHighlight}
                  disabled={locked || form.highlights.length >= TEXT_LIMITS.highlights} data-slot="yr-texts-add">
                  <Plus aria-hidden="true" />{t('yr.texts.addHighlight')}
                </Button>
              </div>
            </fieldset>
          </>
        )}
      </div>
    </ModalShell>
  )
}
