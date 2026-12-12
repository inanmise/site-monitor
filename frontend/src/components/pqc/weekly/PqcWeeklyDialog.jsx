import { memo, useCallback, useEffect, useId, useRef, useState } from 'react'
import { CalendarClock, Info, Mail, RefreshCw } from 'lucide-react'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import ModalShell from '../../ui/ModalShell.jsx'
import Field from '../../ui/Field.jsx'
import StatusBlock from '../../ui/StatusBlock.jsx'
import { useToast } from '../../ui/Toast.jsx'
import ToneBadge from '../../admin/ToneBadge.jsx'
import { ToggleRow } from '../../admin/SettingsControls.jsx'
import { Button } from '@/components/shadcn/button'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Input } from '@/components/shadcn/input'
import { Label } from '@/components/shadcn/label'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { Skeleton } from '@/components/shadcn/skeleton'
import { cn } from '@/lib/utils'
import {
  WEEKLY_DAYS, formOf, lastView, nextView, readFailureKind, saveOutcome, summary, weeklyChanges, weeklyProblems,
} from './pqcWeeklyModel.js'

/** Kanal satırı — shadcn Checkbox + Label, dokunmatikte satır en az 40 px. */
function ChannelRow({ checked, disabled, onChange, label, slot }) {
  const id = useId()
  return (
    <div data-slot={slot} className="flex min-w-0 items-center gap-2 pointer-coarse:min-h-10">
      <Checkbox id={id} checked={checked} disabled={disabled} onCheckedChange={(v) => onChange(v === true)} />
      <Label htmlFor={id} className={cn('min-w-0 font-normal [overflow-wrap:anywhere]', disabled ? 'cursor-not-allowed opacity-70' : 'cursor-pointer')}>
        {label}
      </Label>
    </div>
  )
}

/** Bir takımın kartı: kendi formu, yalnız değişen alanları gönderir; yönetemeyen salt okunur görür. */
const TeamCard = memo(function TeamCard({ row, onSaved }) {
  const t = useT()
  const toast = useToast()
  const [form, setForm] = useState(() => formOf(row))
  const [busy, setBusy] = useState(false)
  const [errors, setErrors] = useState({})
  const [base, setBase] = useState(row)
  if (base !== row) {
    // Sunucudan yeni satır gelince (kayıt sonrası / yenile) formu ona çek — kullanıcı eskisine göre bir şey değiştirmediyse
    // ya da form zaten yeni satırla aynıysa (az önce kaydedilen değerler). Etkide değil render sırasında: hızlı bir
    // tıklamayı geri almaz.
    setBase(row)
    const untouched = Object.keys(weeklyChanges(form, base)).length === 0
    const matches = Object.keys(weeklyChanges(form, row)).length === 0
    if (untouched || matches) setForm(formOf(row))
  }

  const canEdit = row?.can_edit === true
  const changes = weeklyChanges(form, row)
  const dirty = Object.keys(changes).length > 0
  const locked = !canEdit || busy
  const set = (patch) => { setForm((f) => ({ ...f, ...patch })); setErrors({}) }
  const nv = nextView(row)
  const lv = lastView(row?.last)

  const save = async () => {
    const problems = weeklyProblems(form)
    if (Object.keys(problems).length) { setErrors(Object.fromEntries(Object.entries(problems).map(([k, v]) => [k, t(v)]))); return }
    if (!dirty || busy) return
    setBusy(true)
    try {
      const res = await api.pqc.weeklySave(row.team_id, changes)
      const o = saveOutcome(res)
      if (o.kind === 'ok') {
        toast.success(o.changed ? t('pqc.wk.saved', row.team_name) : t('pqc.wk.noChange'))
        onSaved(res.data)
      } else if (o.kind === 'field') {
        setErrors({ [o.field]: o.message || t('pqc.wk.err.generic') })
      } else if (o.kind === 'unsupported') {
        toast.error(t('pqc.wk.unsupported'))
      } else if (o.kind === 'gone') {
        toast.error(t('pqc.wk.gone'))
      } else {
        toast.error(o.message || t('pqc.wk.saveFailed'))
      }
    } catch (e) {
      toast.error(e?.message || t('pqc.wk.saveFailed'))
    } finally {
      setBusy(false)
    }
  }

  const channelsErr = errors.channels || errors.mail || errors.push || errors.enabled
  return (
    <li data-slot="pqc-wk-team" data-team={row.team_id} data-enabled={row.enabled ? 'true' : 'false'}
      className="flex min-w-0 flex-col gap-3 rounded-lg border bg-card p-3 sm:p-4">
      <div className="flex min-w-0 flex-wrap items-start justify-between gap-2">
        <h3 data-slot="pqc-wk-team-name" className="m-0 min-w-0 flex-1 basis-48 text-sm font-semibold [overflow-wrap:anywhere]">
          {row.team_name || t('pqc.wk.teamUnnamed')}
        </h3>
        <ToneBadge tone={row.enabled ? 'info' : 'muted'} data-slot="pqc-wk-state">
          {row.enabled ? t('pqc.wk.on') : t('pqc.wk.off')}
        </ToneBadge>
      </div>

      {canEdit ? (
        <>
          <ToggleRow touch checked={form.enabled} disabled={locked} label={t('pqc.wk.enabled')}
            onChange={(v) => set({ enabled: v })} />
          <fieldset className="m-0 flex min-w-0 flex-col gap-1 border-0 p-0" data-field="channels">
            <legend className="mb-1 p-0 text-xs font-semibold text-muted-foreground">{t('pqc.wk.channels')}</legend>
            <ChannelRow slot="pqc-wk-mail" checked={form.mail} disabled={locked} onChange={(v) => set({ mail: v })} label={t('pqc.wk.mail')} />
            <ChannelRow slot="pqc-wk-push" checked={form.push} disabled={locked} onChange={(v) => set({ push: v })} label={t('pqc.wk.push')} />
            {channelsErr && <p role="alert" className="m-0 text-sm font-medium text-destructive [overflow-wrap:anywhere]">{channelsErr}</p>}
          </fieldset>
          <div className="grid min-w-0 grid-cols-1 gap-3 sm:grid-cols-2">
            <Field label={t('pqc.wk.day')} error={errors.day} name="day" className="mb-0">
              {({ id, describedBy, invalid }) => (
                <NativeSelect id={id} data-slot="pqc-wk-day" aria-describedby={describedBy} aria-invalid={invalid}
                  value={String(form.day)} disabled={locked} className="pointer-coarse:h-10 max-sm:h-10"
                  onChange={(e) => set({ day: Number(e.target.value) })}>
                  {WEEKLY_DAYS.map((d) => <NativeSelectOption key={d} value={String(d)}>{t(`oncall.wn.dayName.${d}`)}</NativeSelectOption>)}
                </NativeSelect>
              )}
            </Field>
            <Field label={t('pqc.wk.time')} hint={t('pqc.wk.timeHint')} error={errors.time} name="time" className="mb-0">
              {({ id, describedBy, invalid }) => (
                <Input id={id} type="time" step={60} data-slot="pqc-wk-time" aria-describedby={describedBy} aria-invalid={invalid}
                  value={form.time} disabled={locked} className="w-full sm:w-40 pointer-coarse:h-10"
                  onChange={(e) => set({ time: e.target.value })} />
              )}
            </Field>
          </div>
        </>
      ) : (
        <p data-slot="pqc-wk-readonly" className="m-0 flex min-w-0 items-start gap-1.5 text-sm text-muted-foreground">
          <Info aria-hidden="true" className="mt-0.5 size-4 shrink-0" />
          <span className="[overflow-wrap:anywhere]">
            {row.enabled
              ? t('pqc.wk.readonlyOn', t(`oncall.wn.dayName.${formOf(row).day}`), formOf(row).time,
                  [row.mail !== false ? t('pqc.wk.mail') : null, row.push !== false ? t('pqc.wk.push') : null].filter(Boolean).join(', '))
              : t('pqc.wk.readonlyOff')}
            {' '}{t('pqc.wk.readonlyWho')}
          </span>
        </p>
      )}

      <div className="flex min-w-0 flex-col gap-1.5 rounded-md bg-muted/40 px-2.5 py-2 text-xs">
        <div data-slot="pqc-wk-next" data-kind={nv.kind} className="[overflow-wrap:anywhere]">
          <span className="font-semibold">{t('pqc.wk.nextLabel')}</span>{' '}
          {dirty ? t('pqc.wk.nextAfterSave')
            : nv.kind === 'off' ? t('pqc.wk.nextOff')
              : nv.kind === 'soon' ? t('pqc.wk.nextSoon')
                : nv.kind === 'at' ? t('pqc.wk.nextAt', t(`oncall.wn.dayName.${nv.dow}`), nv.date, nv.time)
                  : t('pqc.wk.nextUnknown')}
        </div>
        <div data-slot="pqc-wk-last" data-status={lv?.status || undefined} className="flex min-w-0 flex-wrap items-center gap-1.5">
          <span className="font-semibold">{t('pqc.wk.lastLabel')}</span>
          {!lv ? <span>{t('pqc.wk.lastNone')}</span> : (
            <>
              <ToneBadge tone={lv.tone} className="rounded-md overflow-visible whitespace-normal">{t(lv.statusKey)}</ToneBadge>
              {lv.at && <span>{lv.at.date} {lv.at.time}</span>}
              {lv.reasonKey && <span className="min-w-0 [overflow-wrap:anywhere]">{t(lv.reasonKey)}</span>}
            </>
          )}
        </div>
      </div>

      {canEdit && (
        <div className="flex min-w-0 flex-wrap justify-end gap-2">
          {dirty && (
            <Button variant="ghost" disabled={busy} data-slot="pqc-wk-reset" onClick={() => { setForm(formOf(row)); setErrors({}) }}>
              {t('pqc.wk.reset')}
            </Button>
          )}
          <Button disabled={!dirty || busy} aria-busy={busy || undefined} data-slot="pqc-wk-save" onClick={save}>
            {busy ? t('pqc.wk.saving') : t('pqc.wk.save')}
          </Button>
        </div>
      )}
    </li>
  )
})

/**
 * "Haftalık özet" penceresi (2026-12-12, kuantum geçişi paket G1). Görülen her takımın haftalık kuantum özeti ayarı:
 * aç / kapat, e-posta / push, gün + saat (İstanbul), sıradaki gönderim ve son sonuç. Takımı yönetemeyen salt okunur görür.
 * Okuma hatası "okunamadı + tekrar dene", eski sunucu "bu sürümde yok" — asla boş liste değil.
 *
 * <p>Test kancaları: `pqc-wk-dialog`, `pqc-wk-list` (`data-state`), `pqc-wk-team` (`data-team`, `data-enabled`),
 * `pqc-wk-mail` / `pqc-wk-push` / `pqc-wk-day` / `pqc-wk-time`, `pqc-wk-save`, `pqc-wk-next`, `pqc-wk-last`.
 */
export default function PqcWeeklyDialog({ open, onClose }) {
  const t = useT()
  const [state, setState] = useState('loading')
  const [data, setData] = useState(null)
  const seq = useRef(0)

  const load = useCallback(async () => {
    const my = ++seq.current
    setState((s) => (s === 'ok' ? 'refreshing' : 'loading'))
    try {
      const res = await api.pqc.weekly()
      if (my !== seq.current) return
      if (res?.success && Array.isArray(res?.data?.teams)) { setData(res.data); setState('ok') }
      else setState(readFailureKind(res))
    } catch {
      if (my === seq.current) setState('failed')
    }
  }, [])

  useEffect(() => {
    if (!open) return undefined
    load()
    return () => { seq.current++ }
  }, [open, load])

  const onSaved = useCallback((row) => {
    if (!row || row.team_id == null) return
    setData((d) => d ? { ...d, teams: d.teams.map((r) => (r.team_id === row.team_id ? { ...r, ...row } : r)) } : d)
  }, [])

  if (!open) return null
  const teams = data?.teams || []
  const sum = summary(teams)
  const listState = state === 'refreshing' ? 'ok' : state
  return (
    <ModalShell open={open} onClose={onClose} size="lg" scrollBody icon={Mail}
      title={<span data-slot="pqc-wk-dialog" className="min-w-0 [overflow-wrap:anywhere]">{t('pqc.wk.title')}</span>}
      footer={<Button variant="outline" onClick={onClose} data-slot="pqc-wk-close">{t('pqc.wk.close')}</Button>}>
      <div className="flex min-w-0 flex-col gap-3">
        <p className="m-0 flex min-w-0 items-start gap-1.5 text-sm text-muted-foreground">
          <CalendarClock aria-hidden="true" className="mt-0.5 size-4 shrink-0" />
          <span className="[overflow-wrap:anywhere]">{t('pqc.wk.intro')}</span>
        </p>
        {listState === 'ok' && (
          <div className="flex min-w-0 flex-wrap items-center justify-between gap-2">
            <p data-slot="pqc-wk-summary" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
              {t('pqc.wk.summary', sum.total, sum.enabled)}
              {data?.truncated ? ` ${t('pqc.wk.truncated')}` : ''}
            </p>
            <Button variant="ghost" size="sm" data-slot="pqc-wk-refresh" aria-busy={state === 'refreshing' || undefined}
              className="pointer-coarse:h-10" onClick={load}>
              <RefreshCw aria-hidden="true" className={cn(state === 'refreshing' && 'animate-spin motion-reduce:animate-none')} />
              {t('pqc.wk.refresh')}
            </Button>
          </div>
        )}
        <div data-slot="pqc-wk-list" data-state={listState} className="min-w-0">
          {listState === 'loading' && (
            <div className="flex flex-col gap-3" aria-busy="true">
              <Skeleton className="h-40 w-full" /><Skeleton className="h-40 w-full" />
            </div>
          )}
          {listState === 'failed' && (
            <StatusBlock tone="danger" title={t('pqc.wk.failedTitle')} description={t('pqc.wk.failedBody')}
              actions={<Button onClick={load} data-slot="pqc-wk-retry">{t('pqc.wk.retry')}</Button>} />
          )}
          {listState === 'unsupported' && <StatusBlock tone="neutral" title={t('pqc.wk.unsupported')} />}
          {listState === 'forbidden' && <StatusBlock tone="neutral" title={t('pqc.wk.forbidden')} />}
          {listState === 'ok' && teams.length === 0 && (
            <StatusBlock tone="neutral" title={t('pqc.wk.noTeams')} description={t('pqc.wk.noTeamsBody')} />
          )}
          {listState === 'ok' && teams.length > 0 && (
            <ul className="m-0 grid min-w-0 list-none grid-cols-1 gap-3 p-0">
              {teams.map((row) => <TeamCard key={row.team_id} row={row} onSaved={onSaved} />)}
            </ul>
          )}
        </div>
      </div>
    </ModalShell>
  )
}
