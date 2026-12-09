import { useEffect, useId, useMemo, useRef, useState } from 'react'
import { CalendarDays, CalendarPlus, RefreshCw } from 'lucide-react'
import { api } from '../../api/client'
import { useT, useDateLocale } from '../../i18n/index.jsx'
import { useToast } from '../ui/Toast.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import { readUrlParam } from '../../hooks/useUrlQuerySync.js'
import { usePagination } from '../../hooks/usePagination.js'
import { PAGINATION_PRESETS } from '../../hooks/paginationPresets.js'
import PaginationBar from '../ui/PaginationBar.jsx'
import { followLayout } from './PushPreferencesCard.jsx'
import {
  changedReminder, exportOnCallIcs, formatSlotTime, isUnsupported, readMine, reminderProblem,
} from './myOnCallModel.js'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/shadcn/card'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Label } from '@/components/shadcn/label'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { Separator } from '@/components/shadcn/separator'
import { Skeleton } from '@/components/shadcn/skeleton'
import { Switch } from '@/components/shadcn/switch'
import { cn } from '@/lib/utils'

const CARD = 'min-w-0 gap-3 py-4 shadow-none'
const TOUCH = 'pointer-coarse:h-10 max-sm:h-10'
/** Sayfalama çubuğu yalnız en küçük sayfa boyutundan uzun listede çizilir. */
const SLOT_PAGE_MIN = PAGINATION_PRESETS.modal.sizeOptions[0]
const NO_SLOTS = []

function minutesLabel(m, t) {
  if (m % 60 === 0) return t('myoncall.rem.hours', m / 60)
  return t('myoncall.rem.minutes', m)
}

function ChannelRow({ checked, disabled, onChange, label, slot, invalid, describedBy }) {
  const id = useId()
  return (
    <div data-slot={slot} className="flex min-w-0 items-center gap-2 pointer-coarse:min-h-10">
      <Checkbox id={id} checked={checked} disabled={disabled} aria-invalid={invalid || undefined}
        aria-describedby={describedBy} onCheckedChange={(v) => onChange(v === true)} />
      <Label htmlFor={id} className={cn('min-w-0 font-normal', disabled ? 'cursor-not-allowed opacity-70' : 'cursor-pointer')}>{label}</Label>
    </div>
  )
}

/**
 * "Nöbetlerim" (İ3 §12, 2026-12-03) — Etkinliklerim yan kartı: kişinin KENDİ yaklaşan nöbet dilimleri (Türkiye saati,
 * sürmekte olan ve yer değiştirme rozetiyle), `.ics` indirme (yalnız kendi dilimleri, kişi verisi yok) ve kişisel
 * başlangıç hatırlatması (varsayılan KAPALI; N dk önce push ve / veya e-posta; takım bildirimleri değişmez).
 *
 * Okuma hatası "okunamadı + yeniden dene" (asla "nöbetiniz yok"); eski sunucu (uç yok) → kısa not, kart boş değil.
 * `ma_sec=oncall` (hatırlatma e-postasındaki bağlantı) kartı bir kez görünür kaydırır ve odaklar.
 * Test kancaları: `my-oncall`, `my-oncall-slot` (+ `data-in-progress`), `my-oncall-ics`, `my-oncall-reminder`,
 * `my-oncall-rem-save`, `my-oncall-rem-error`.
 */
export default function MyOnCallCard() {
  const t = useT()
  const locale = useDateLocale()
  const toast = useToast()
  const switchId = useId()
  const minutesId = useId()
  const errId = useId()
  const cardRef = useRef(null)
  const focusOnce = useRef(readUrlParam('ma_sec') === 'oncall')

  const [state, setState] = useState('loading')   // loading | ready | failed | unsupported
  const [mine, setMine] = useState(null)
  const [reload, setReload] = useState(0)
  const [form, setForm] = useState(null)
  const [saving, setSaving] = useState(false)
  const [fieldError, setFieldError] = useState(null)
  const pager = usePagination(mine?.slots ?? NO_SLOTS, { listKey: 'my-oncall-slots', preset: 'modal' })

  useEffect(() => {
    let alive = true
    setState((s) => (s === 'ready' ? s : 'loading'))
    Promise.resolve().then(() => api.me.myOnCall()).then((res) => {
      if (!alive) return
      if (res?.success && res.data) {
        const m = readMine(res.data)
        setMine(m)
        setForm(m.reminder)
        setState('ready')
      } else if (isUnsupported(res)) setState('unsupported')
      else setState('failed')
    }).catch(() => { if (alive) setState('failed') })
    return () => { alive = false }
  }, [reload])

  useEffect(() => {
    if (state !== 'ready' || !focusOnce.current || !cardRef.current) return
    focusOnce.current = false
    const el = cardRef.current
    try { el.scrollIntoView?.({ behavior: 'smooth', block: 'start' }) } catch { /* yok */ }
    try { el.focus?.({ preventScroll: true }) } catch { /* yok */ }
    try {
      const url = new URL(window.location.href)
      if (url.searchParams.has('ma_sec')) { url.searchParams.delete('ma_sec'); window.history.replaceState(window.history.state, '', url) }
    } catch { /* yok */ }
    return followLayout(el)
  }, [state])

  const saved = mine?.reminder
  const changes = useMemo(() => changedReminder(form, saved), [form, saved])
  const dirty = Object.keys(changes).length > 0

  async function save() {
    const problem = reminderProblem(form)
    if (problem) { setFieldError({ field: problem, text: t('myoncall.rem.errChannels') }); return }
    if (!dirty) return
    setSaving(true)
    try {
      const res = await api.me.saveOnCallReminder(changes)
      if (res?.success) {
        const next = { enabled: !!res.data?.enabled, minutes: res.data?.minutes_before ?? form.minutes,
          push: res.data?.push !== false, mail: res.data?.mail === true }
        setMine((m) => ({ ...m, reminder: next }))
        setForm(next)
        setFieldError(null)
        toast.success(next.enabled ? t('myoncall.rem.savedOn') : t('myoncall.rem.savedOff'))
      } else if (res?.field) {
        setFieldError({ field: res.field, text: res.error || t('myoncall.rem.saveError') })
      } else if (isUnsupported(res)) {
        setState('unsupported')
      } else {
        toast.error(res?.error || t('myoncall.rem.saveError'))
      }
    } catch (e) {
      toast.error(e?.message || t('myoncall.rem.saveError'))
    } finally {
      setSaving(false)
    }
  }

  function downloadIcs() {
    const r = exportOnCallIcs(mine?.slots, t)
    if (r.ok) toast.success(t('myoncall.ics.done', r.count))
    else toast.error(t('myoncall.ics.failed'))
  }

  const title = (
    <CardTitle className="flex items-center gap-2 text-sm">
      <CalendarDays aria-hidden="true" className="size-4 text-primary" />{t('myoncall.title')}
    </CardTitle>
  )

  if (state !== 'ready' || !mine || !form) {
    return (
      <Card data-slot="my-oncall" data-state={state} className={CARD} aria-busy={state === 'loading' || undefined}>
        <CardHeader className="px-4">{title}</CardHeader>
        <CardContent className="flex flex-col gap-2 px-4">
          {state === 'failed' && (
            <AlertBanner tone="danger" role="alert" className="mb-0" title={t('myoncall.loadError')}
              actions={<Button type="button" variant="outline" size="sm" className={TOUCH} onClick={() => setReload((k) => k + 1)}>
                <RefreshCw aria-hidden="true" /> {t('myact.retry')}</Button>} />
          )}
          {state === 'unsupported' && <p className="m-0 text-xs text-muted-foreground">{t('myoncall.unsupported')}</p>}
          {state === 'loading' && (
            <>
              <span className="sr-only">{t('app.loading')}</span>
              <Skeleton className="h-9 w-full" />
              <Skeleton className="h-9 w-2/3" />
            </>
          )}
        </CardContent>
      </Card>
    )
  }

  const slots = mine.slots
  const shown = pager.pageItems
  const channelErr = fieldError?.field === 'channels' || fieldError?.field === 'push' || fieldError?.field === 'mail'

  return (
    <div ref={cardRef} tabIndex={-1} className="scroll-mt-18 outline-none md:scroll-mt-4" data-slot="my-oncall-anchor">
      <Card data-slot="my-oncall" data-state="ready" className={CARD}>
        <CardHeader className="gap-1.5 px-4">
          {title}
          <p className="m-0 text-xs leading-snug text-muted-foreground">{t('myoncall.desc', mine.days)}</p>
        </CardHeader>
        <CardContent className="flex min-w-0 flex-col gap-3 px-4">
          {slots.length === 0 ? (
            <p className="m-0 text-sm text-muted-foreground" data-slot="my-oncall-empty">{t('myoncall.empty', mine.days)}</p>
          ) : (
            <ul className="m-0 flex list-none flex-col gap-2 p-0" aria-label={t('myoncall.listLabel')}>
              {shown.map((s) => (
                <li key={`${s.team_id}-${s.starts_at}`} data-slot="my-oncall-slot" data-in-progress={s.in_progress ? 'true' : 'false'}
                  className="flex min-w-0 flex-col gap-1 rounded-md border px-3 py-2">
                  <span className="min-w-0 text-sm font-medium [overflow-wrap:anywhere]">
                    {String(s.team_name ?? '').trim() || t('myoncall.teamUnknown')}
                  </span>
                  <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
                    {t('myoncall.range', formatSlotTime(s.starts_at, locale) ?? '—', formatSlotTime(s.ends_at, locale) ?? '—')}
                  </span>
                  {(s.in_progress || s.override) && (
                    <span className="flex flex-wrap gap-1.5">
                      {s.in_progress && <Badge variant="secondary" className="font-normal">{t('myoncall.inProgress')}</Badge>}
                      {s.override && <Badge variant="outline" className="font-normal">{t('myoncall.override')}</Badge>}
                    </span>
                  )}
                </li>
              ))}
            </ul>
          )}
          {slots.length > SLOT_PAGE_MIN && <PaginationBar {...pager} />}
          {mine.truncated && <p className="m-0 text-xs text-muted-foreground" data-slot="my-oncall-truncated">{t('myoncall.truncated')}</p>}
          {slots.length > 0 && (
            <Button type="button" variant="outline" size="sm" className={cn('self-start', TOUCH)} data-slot="my-oncall-ics" onClick={downloadIcs}>
              <CalendarPlus aria-hidden="true" /> {t('myoncall.ics.button')}
            </Button>
          )}

          <Separator />

          <section data-slot="my-oncall-reminder" aria-label={t('myoncall.rem.title')} className="flex min-w-0 flex-col gap-2.5">
            <div className="flex min-w-0 items-start gap-3">
              <div className="flex min-w-0 flex-1 flex-col gap-0.5">
                <Label htmlFor={switchId} className="cursor-pointer leading-snug">{t('myoncall.rem.title')}</Label>
                <span className="text-xs leading-snug text-muted-foreground">{t('myoncall.rem.hint')}</span>
              </div>
              <Switch id={switchId} checked={form.enabled} disabled={saving} className="mt-0.5 shrink-0"
                onCheckedChange={(v) => { setForm((f) => ({ ...f, enabled: !!v })); setFieldError(null) }} />
            </div>
            <div className="flex min-w-0 flex-col gap-1">
              <Label htmlFor={minutesId} className={cn('text-xs', !form.enabled && 'opacity-70')}>{t('myoncall.rem.when')}</Label>
              <NativeSelect id={minutesId} value={String(form.minutes)} disabled={saving || !form.enabled}
                aria-invalid={fieldError?.field === 'minutes_before' || undefined}
                aria-describedby={fieldError?.field === 'minutes_before' ? errId : undefined}
                onChange={(e) => { setForm((f) => ({ ...f, minutes: Number(e.target.value) })); setFieldError(null) }}>
                {mine.minutes.map((m) => <NativeSelectOption key={m} value={String(m)}>{minutesLabel(m, t)}</NativeSelectOption>)}
              </NativeSelect>
            </div>
            <div role="group" aria-label={t('myoncall.rem.channels')} className="flex min-w-0 flex-col gap-1">
              <ChannelRow slot="my-oncall-rem-push" checked={form.push} disabled={saving || !form.enabled} label={t('myoncall.rem.push')}
                invalid={channelErr} describedBy={channelErr ? errId : undefined}
                onChange={(v) => { setForm((f) => ({ ...f, push: v })); setFieldError(null) }} />
              <ChannelRow slot="my-oncall-rem-mail" checked={form.mail} disabled={saving || !form.enabled} label={t('myoncall.rem.mail')}
                invalid={channelErr} describedBy={channelErr ? errId : undefined}
                onChange={(v) => { setForm((f) => ({ ...f, mail: v })); setFieldError(null) }} />
            </div>
            {fieldError && (
              <p id={errId} role="alert" data-slot="my-oncall-rem-error" className="m-0 text-xs text-destructive">{fieldError.text}</p>
            )}
            <div className="flex flex-wrap justify-end gap-2">
              {dirty && (
                <Button type="button" variant="ghost" size="sm" className={TOUCH} disabled={saving}
                  onClick={() => { setForm(saved); setFieldError(null) }}>{t('mypush.revert')}</Button>
              )}
              <Button type="button" size="sm" className={TOUCH} data-slot="my-oncall-rem-save" disabled={!dirty || saving}
                aria-busy={saving || undefined} onClick={save}>
                {saving ? t('mypush.saving') : t('mypush.save')}
              </Button>
            </div>
          </section>
        </CardContent>
      </Card>
    </div>
  )
}
