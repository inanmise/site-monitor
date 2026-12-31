import { useCallback, useEffect, useId, useRef, useState } from 'react'
import { Mail } from 'lucide-react'
import { api } from '../../api/client'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { localeFor } from '../../i18n/dateLocale.js'
import ModalShell from '../ui/ModalShell.jsx'
import Field from '../ui/Field.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import { LoadingBlock } from '../ui/Progress.jsx'
import { focusFormError } from '../../utils/formErrors.js'
import { isUnsureResult } from '../../utils/unsureResult.js'
import { useToast } from '../ui/Toast.jsx'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Switch } from '@/components/shadcn/switch'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Label } from '@/components/shadcn/label'
import { Badge } from '@/components/shadcn/badge'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { BADGE_WRAP } from '../ui/badgeWrap.js'
import {
  MAIN_ID, MAX_VIEWS, changedBody, formFromData, isUnsupported, lastView, serverFieldErrors, toggleView, validateForm,
  viewKey, viewOptions,
} from './mydashMailModel.js'

/** AlertBanner ek öznitelik aktarmaz: test / e2e kancası sarmalayıcı divde. */
function Banner({ slot, tone, children }) {
  return (
    <div data-slot={slot} className="min-w-0">
      <AlertBanner tone={tone}>{children}</AlertBanner>
    </div>
  )
}

const LAST_TONE = Object.freeze({
  success: 'border-success/40 text-success', info: 'border-primary/40 text-primary', warning: 'border-warning/50 text-warning',
  danger: 'border-destructive/50 text-destructive', neutral: 'border-border text-muted-foreground',
})

/** Sunucu ISO zamanı (UTC, `Z`'li ya da Z'siz) → Türkiye saatiyle tarih + saat; okunamazsa null. */
function istanbulText(iso, lang) {
  if (typeof iso !== 'string' || !iso) return null
  const s = /[zZ]$|[+-]\d\d:?\d\d$/.test(iso) ? iso : `${iso}Z`
  const d = new Date(s)
  if (Number.isNaN(d.getTime())) return null
  try {
    return new Intl.DateTimeFormat(localeFor(lang), {
      timeZone: 'Europe/Istanbul', day: '2-digit', month: '2-digit', year: 'numeric', hour: '2-digit', minute: '2-digit',
    }).format(d)
  } catch {
    return null
  }
}

/**
 * Kişisel Panom sabah özeti aboneliği (P-D, 2026-12-25). Açılınca kişinin kaydını okur (zaman aşımlı, sıra korumalı);
 * okunamazsa "okunamadı + tekrar dene", eski podda "bu sürümde yok". Kayıt yalnız DEĞİŞEN alanları + sürümü gönderir;
 * hiçbir şey değişmediyse istek göndermeden kapanır. 409 = başka sekme / cihaz değiştirdi → bant + "son hâli yükle".
 * Sonuç bilinmiyorsa (zaman aşımı / ağ) kayıt yeniden okunur ve bunu söyler — körlemesine yeniden gönderilmez.
 */
export default function MydashMailDialog({ open, onClose }) {
  const t = useT()
  // Dil değişince yükleyici yeniden kurulmasın (açık formdaki değişiklikler gitmesin): metin ref üzerinden okunur.
  const tRef = useRef(t)
  tRef.current = t
  const { lang } = useLanguage()
  const toast = useToast()
  const bodyRef = useRef(null)
  const seq = useRef(0)
  const viewsLabelId = useId()
  const [phase, setPhase] = useState('loading')
  const [data, setData] = useState(null)
  const [base, setBase] = useState(null)
  const [form, setForm] = useState(null)
  const [errors, setErrors] = useState({})
  const [loadError, setLoadError] = useState(null)
  const [saving, setSaving] = useState(false)
  const [conflict, setConflict] = useState(null)
  const [note, setNote] = useState(null)

  const apply = useCallback((d) => {
    const f = formFromData(d)
    setData(d)
    setBase(f)
    setForm(f)
    setErrors({})
    setPhase('ok')
  }, [])

  const load = useCallback(async (opts = {}) => {
    const my = ++seq.current
    if (!opts.keepData) setPhase('loading')
    setLoadError(null)
    let res
    try { res = await api.me.getMydashMail() } catch (e) { res = { success: false, error: e?.message } }
    if (my !== seq.current) return false
    if (res?.success && res.data && typeof res.data === 'object') {
      apply(res.data)
      return true
    }
    if (isUnsupported(res)) { setPhase('unsupported'); return false }
    setLoadError(res?.error || tRef.current('mydash.mail.loadFailedText'))
    if (!opts.keepData) setPhase('failed')
    return false
  }, [apply])

  useEffect(() => {
    if (!open) return undefined
    setConflict(null)
    setNote(null)
    load()
    return () => { seq.current++ }
  }, [open, load])

  const set = (patch) => {
    setForm((f) => ({ ...f, ...patch }))
    const keys = Object.keys(patch).map((k) => (k === 'weekdaysOnly' ? 'weekdays_only' : k === 'dashboardId' ? 'dashboard_id' : k === 'views' ? 'saved_views' : k))
    setErrors((e) => {
      if (!keys.some((k) => e[k])) return e
      const next = { ...e }
      keys.forEach((k) => { delete next[k] })
      return next
    })
  }

  const submit = async () => {
    if (saving || phase !== 'ok' || !form || !base) return
    const client = validateForm(form)
    if (Object.keys(client).length) {
      const translated = Object.fromEntries(Object.entries(client).map(([k, v]) => [k, t(v, MAX_VIEWS)]))
      setErrors(translated)
      requestAnimationFrame(() => focusFormError(translated, bodyRef.current))
      return
    }
    const body = changedBody(form, base, data?.version)
    if (!body) { onClose(); return }
    setSaving(true)
    setConflict(null)
    setNote(null)
    let res
    try { res = await api.me.saveMydashMail(body) } catch (e) { res = { success: false, error: e?.message } } finally { setSaving(false) }
    if (res?.success && res.data) {
      toast.success(t('mydash.mail.saved'))
      apply(res.data)
      onClose()
      return
    }
    if (res?.status === 409) {
      setConflict(res.error || t('mydash.mail.conflictText'))
      return
    }
    const fields = serverFieldErrors(res)
    if (Object.keys(fields).length) {
      setErrors(fields)
      requestAnimationFrame(() => focusFormError(fields, bodyRef.current))
      return
    }
    if (isUnsupported(res)) { setPhase('unsupported'); return }
    if (isUnsureResult(res)) {
      // Kayıt sunucuya ulaşmış olabilir: son hâl okunur, kullanıcıya söylenir (yeniden gönderilmez)
      const ok = await load({ keepData: true })
      setNote(ok ? t('mydash.mail.unsureReloaded') : t('mydash.mail.unsureUnread'))
      return
    }
    toast.error(res?.error || t('mydash.mail.saveFailedText'))
  }

  const reloadLatest = async () => {
    setConflict(null)
    await load({ keepData: true })
  }

  const dashboards = Array.isArray(data?.dashboards) ? data.dashboards.filter((b) => b && typeof b.id === 'string') : []
  const dashOptions = form && !dashboards.some((b) => b.id === form.dashboardId)
    ? [...dashboards, { id: form.dashboardId, name: null, missing: true }]
    : dashboards
  const options = form ? viewOptions(data?.views, form.views) : []
  const last = lastView(data?.last)
  const lastAt = istanbulText(data?.last?.at, lang)
  const nextAt = istanbulText(data?.next_send, lang)
  const boardLabel = (b) => {
    if (b.missing) return t('mydash.mail.boardMissing')
    if (b.id === MAIN_ID) return b.name || t('mydash.title')
    return b.name || b.id
  }
  const full = form && form.views.length >= MAX_VIEWS

  return (
    <ModalShell open={open} onClose={onClose} title={t('mydash.mail.title')} icon={Mail} size="md" scrollBody busy={saving}
      footer={(
        <>
          <Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={onClose}>{t('dlg.cancel')}</Button>
          <Button type="button" className="pointer-coarse:h-10" onClick={submit} disabled={saving || phase !== 'ok' || !!conflict}
            data-slot="mydash-mail-save">{saving ? t('mydash.mail.saving') : t('mydash.mail.save')}</Button>
        </>
      )}>
      <div ref={bodyRef} className="flex min-w-0 flex-col gap-3" data-slot="mydash-mail" data-state={phase}>
        <p className="text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('mydash.mail.intro')}</p>
        {phase === 'loading' && <LoadingBlock label={t('mydash.mail.loading')} />}
        {phase === 'unsupported' && (
          <Banner tone="info" slot="mydash-mail-unsupported">{t('mydash.mail.unsupported')}</Banner>
        )}
        {phase === 'failed' && (
          <div className="flex flex-col gap-2" data-slot="mydash-mail-failed">
            <AlertBanner tone="danger">{loadError || t('mydash.mail.loadFailedText')}</AlertBanner>
            <div>
              <Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={() => load()} data-slot="mydash-mail-retry">
                {t('mydash.mail.retry')}
              </Button>
            </div>
          </div>
        )}
        {phase === 'ok' && form && (
          <form className="flex min-w-0 flex-col gap-1" noValidate onSubmit={(e) => { e.preventDefault(); submit() }}>
            {conflict && (
              <Banner tone="warning" slot="mydash-mail-conflict">
                <span className="block [overflow-wrap:anywhere]">{conflict}</span>
                <Button type="button" variant="outline" size="sm" className="mt-2 pointer-coarse:h-10" onClick={reloadLatest}
                  data-slot="mydash-mail-reload">{t('mydash.mail.reload')}</Button>
              </Banner>
            )}
            {note && <Banner tone="info" slot="mydash-mail-note">{note}</Banner>}
            {loadError && <Banner tone="warning" slot="mydash-mail-refresh-failed">{loadError}</Banner>}
            {data?.service_enabled === false && (
              <Banner tone="warning" slot="mydash-mail-service-off">{t('mydash.mail.serviceOff')}</Banner>
            )}
            {data?.has_email === false && (
              <Banner tone="warning" slot="mydash-mail-no-email">{t('mydash.mail.noEmail')}</Banner>
            )}
            {data?.prefs_unreadable === true && (
              <Banner tone="info" slot="mydash-mail-prefs-unreadable">{t('mydash.mail.prefsUnreadable')}</Banner>
            )}

            <div className="mb-3 flex min-h-10 items-start justify-between gap-3 rounded-md border border-border p-3" data-slot="mydash-mail-enabled-row">
              <Label htmlFor="mydash-mail-enabled" className="min-w-0 flex-1 flex-col items-start gap-0.5 font-semibold">
                <span className="[overflow-wrap:anywhere]">{t('mydash.mail.enabled')}</span>
                <span className="text-xs font-normal text-muted-foreground [overflow-wrap:anywhere]">{t('mydash.mail.enabledHint')}</span>
              </Label>
              <Switch id="mydash-mail-enabled" checked={form.enabled} onCheckedChange={(v) => set({ enabled: v === true })}
                data-slot="mydash-mail-enabled" />
            </div>

            <Field label={t('mydash.mail.time')} name="time" error={errors.time} hint={t('mydash.mail.timeHint')}>
              {({ id, describedBy, invalid }) => (
                <Input id={id} type="time" step={60} value={form.time} onChange={(e) => set({ time: e.target.value })}
                  aria-describedby={describedBy} aria-invalid={invalid} className="w-full max-w-40 pointer-coarse:h-10"
                  data-slot="mydash-mail-time" />
              )}
            </Field>

            <div className="mb-3 flex min-h-10 items-center gap-3" data-field="weekdays_only">
              <Checkbox id="mydash-mail-weekdays" checked={form.weekdaysOnly} onCheckedChange={(v) => set({ weekdaysOnly: v === true })}
                data-slot="mydash-mail-weekdays" />
              <Label htmlFor="mydash-mail-weekdays" className="min-w-0 [overflow-wrap:anywhere]">{t('mydash.mail.weekdays')}</Label>
            </div>

            <Field label={t('mydash.mail.board')} name="dashboard_id" error={errors.dashboard_id} hint={t('mydash.mail.boardHint')}>
              {({ id, describedBy, invalid }) => (
                <div className="w-full min-w-0 [&>[data-slot=native-select-wrapper]]:w-full">
                <NativeSelect id={id} value={form.dashboardId} onChange={(e) => set({ dashboardId: e.target.value })}
                  aria-describedby={describedBy} aria-invalid={invalid} className="w-full pointer-coarse:min-h-10"
                  data-slot="mydash-mail-board">
                  {dashOptions.map((b) => (
                    <NativeSelectOption key={b.id} value={b.id}>{boardLabel(b)}</NativeSelectOption>
                  ))}
                </NativeSelect>
                </div>
              )}
            </Field>

            <Field label={t('mydash.mail.views', form.views.length, MAX_VIEWS)} name="saved_views" error={errors.saved_views}
              hint={t('mydash.mail.viewsHint', MAX_VIEWS)}>
              {({ labelId, describedBy }) => (
                options.length ? (
                  <div role="group" aria-labelledby={labelId || viewsLabelId} aria-describedby={describedBy}
                    className="flex min-w-0 flex-col gap-1" data-slot="mydash-mail-views">
                    {options.map((o) => {
                      const k = viewKey(o)
                      const checked = form.views.some((v) => viewKey(v) === k)
                      const cid = `mdm-view-${k.replace(/[^a-zA-Z0-9]/g, '_')}`
                      const disabled = !checked && (full || o.missing)
                      return (
                        <div key={k} className="flex min-h-10 min-w-0 items-center gap-3" data-slot="mydash-mail-view"
                          data-missing={o.missing ? 'true' : undefined}>
                          <Checkbox id={cid} checked={checked} disabled={disabled}
                            onCheckedChange={() => set({ views: toggleView(form.views, o) })} />
                          <Label htmlFor={cid} className="min-w-0 flex-1 flex-wrap gap-x-2 [overflow-wrap:anywhere]">
                            <span className="font-medium">{o.name}</span>
                            <span className="text-xs text-muted-foreground">{t(`meta.tab.${o.list}.title`)}</span>
                            {o.missing && (
                              <Badge variant="outline" className={BADGE_WRAP} data-slot="mydash-mail-view-missing">{t('mydash.mail.viewMissing')}</Badge>
                            )}
                          </Label>
                        </div>
                      )
                    })}
                  </div>
                ) : (
                  <p id={viewsLabelId} className="text-sm text-muted-foreground" data-slot="mydash-mail-views-empty">
                    {data?.prefs_unreadable ? t('mydash.mail.viewsUnknown') : t('mydash.mail.viewsEmpty')}
                  </p>
                )
              )}
            </Field>

            <div className="flex min-w-0 flex-col gap-1 rounded-md border border-border p-3 text-sm" data-slot="mydash-mail-status">
              <div className="flex min-w-0 flex-wrap items-center gap-2" data-slot="mydash-mail-last" data-tone={last?.tone || 'none'}>
                <span className="text-muted-foreground">{t('mydash.mail.lastLabel')}</span>
                {last ? (
                  <>
                    <Badge variant="outline" className={`${BADGE_WRAP} ${LAST_TONE[last.tone] || LAST_TONE.neutral}`}>{t(last.key)}</Badge>
                    {lastAt && <span className="text-muted-foreground">{lastAt}</span>}
                  </>
                ) : <span>{t('mydash.mail.lastNone')}</span>}
              </div>
              <div className="flex min-w-0 flex-wrap items-center gap-2" data-slot="mydash-mail-next">
                <span className="text-muted-foreground">{t('mydash.mail.nextLabel')}</span>
                <span className="[overflow-wrap:anywhere]">
                  {!base?.enabled ? t('mydash.mail.nextOff')
                    : data?.service_enabled === false ? t('mydash.mail.nextServiceOff')
                      : (nextAt || t('mydash.mail.nextUnknown'))}
                </span>
              </div>
              <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('mydash.mail.scopeNote')}</p>
            </div>
          </form>
        )}
      </div>
    </ModalShell>
  )
}
