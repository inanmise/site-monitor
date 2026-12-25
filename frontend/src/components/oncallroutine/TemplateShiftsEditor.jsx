import { memo, useEffect, useId, useRef, useState } from 'react'
import { ArrowDown, ArrowUp, Clock, Plus, Trash2, UserRound, X } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import Field from '../ui/Field.jsx'
import SearchableSelect from '../ui/SearchableSelect.jsx'
import { Button } from '@/components/shadcn/button'
import { Badge } from '@/components/shadcn/badge'
import { Card } from '@/components/shadcn/card'
import { Input } from '@/components/shadcn/input'
import { Label } from '@/components/shadcn/label'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { Spinner } from '@/components/shadcn/spinner'
import { cn } from '@/lib/utils'
import { api } from '../../api/client'
import { thrownResult } from './routineModel.js'
import { serverText } from './routineUi.jsx'
import { shiftCrossesMidnight } from './templateEditorModel.js'

/**
 * Şablon vardiyaları (N-C, 2026-12-24). Gün en çok `limits.shifts` vardiyaya bölünebilir (ad + başlangıç + bitiş, İstanbul
 * saati; yalnız SON vardiya gece yarısını geçebilir, örtüşme yok, boşluk serbest). Vardiya yoksa rutin bugünkü gibi çalışır.
 * Her vardiyanın kendi sorumlusu olur (vardiya başlangıcındaki alarm nöbetçisi, devralma varsa o). Görevin vardiyası görev
 * satırından seçilir ("Bütün gün" = vardiyasız).
 *
 * Props: `{ shifts, errors, locked, limits, actions, taskCounts: Map(id → görev sayısı) }`; `actions` = düzenleyicinin sabit
 * eylem nesnesi (`addShift`, `patchShift`, `removeShift`, `moveShift`).
 */
const ICON_BTN = 'pointer-coarse:size-10'
const WRAP_BADGE = 'h-auto whitespace-normal rounded-md overflow-visible'

const ShiftRow = memo(function ShiftRow({ shift, index, count, errors, locked, limits, actions, tasks }) {
  const t = useT()
  const p = `template.shifts.${shift.id}`
  const name = (shift.name || '').trim() || t('or.shift.untitled')
  const midnight = shiftCrossesMidnight(shift)
  const patch = (v, keys) => actions.patchShift(shift.id, v, keys)
  return (
    <li data-slot="or-tpl-shift" data-shift={shift.id} className="rounded-lg border border-border bg-card p-3 @container">
      <div className="flex items-start gap-2">
        <div className="grid min-w-0 flex-1 grid-cols-1 gap-3 @md:grid-cols-[minmax(0,2fr)_minmax(0,1fr)_minmax(0,1fr)]">
          <Field label={t('or.shift.name')} name={`${p}.name`} error={errors[`${p}.name`]}
            hint={t('or.tpl.countOf', (shift.name || '').length, limits.shift_name)} className="mb-0">
            {({ id, describedBy, invalid }) => (
              <Input id={id} value={shift.name || ''} disabled={locked} aria-describedby={describedBy} aria-invalid={invalid}
                placeholder={t('or.shift.namePh')} onChange={(e) => patch({ name: e.target.value }, ['name'])} />
            )}
          </Field>
          <Field label={t('or.shift.start')} name={`${p}.start`} error={errors[`${p}.start`]} className="mb-0">
            {({ id, describedBy, invalid }) => (
              <Input id={id} type="time" value={shift.start || ''} disabled={locked} aria-describedby={describedBy}
                aria-invalid={invalid} onChange={(e) => patch({ start: e.target.value }, ['start', 'end'])} />
            )}
          </Field>
          <Field label={t('or.shift.end')} name={`${p}.end`} error={errors[`${p}.end`]} className="mb-0">
            {({ id, describedBy, invalid }) => (
              <Input id={id} type="time" value={shift.end || ''} disabled={locked} aria-describedby={describedBy}
                aria-invalid={invalid} onChange={(e) => patch({ end: e.target.value }, ['start', 'end'])} />
            )}
          </Field>
        </div>
        {!locked && (
          <div className="flex shrink-0 items-center gap-0.5 pt-6">
            <Button type="button" variant="ghost" size="icon-sm" className={ICON_BTN} data-slot="or-tpl-shift-up"
              disabled={index === 0} aria-label={t('or.shift.up', name)} onClick={() => actions.moveShift(shift.id, -1)}>
              <ArrowUp aria-hidden="true" />
            </Button>
            <Button type="button" variant="ghost" size="icon-sm" className={ICON_BTN} data-slot="or-tpl-shift-down"
              disabled={index >= count - 1} aria-label={t('or.shift.down', name)} onClick={() => actions.moveShift(shift.id, 1)}>
              <ArrowDown aria-hidden="true" />
            </Button>
            <Button type="button" variant="ghost" size="icon-sm" className={cn(ICON_BTN, 'text-destructive hover:text-destructive')}
              data-slot="or-tpl-shift-delete" aria-label={t('or.shift.delete', name)} onClick={() => actions.removeShift(shift.id)}>
              <Trash2 aria-hidden="true" />
            </Button>
          </div>
        )}
      </div>
      <div className="mt-2 flex flex-wrap items-center gap-1.5">
        <Badge variant="secondary" className={WRAP_BADGE} data-slot="or-tpl-shift-tasks">
          {tasks === 0 ? t('or.shift.noTasks') : t(tasks === 1 ? 'or.shift.taskCount.one' : 'or.shift.taskCount', tasks)}
        </Badge>
        {midnight && <Badge variant="outline" className={WRAP_BADGE} data-slot="or-tpl-shift-midnight">{t('or.shift.midnight')}</Badge>}
      </div>
    </li>
  )
}, (a, b) => a.shift === b.shift && a.index === b.index && a.count === b.count && a.locked === b.locked
  && a.limits === b.limits && a.actions === b.actions && a.tasks === b.tasks
  && a.errors[`template.shifts.${a.shift.id}.name`] === b.errors[`template.shifts.${b.shift.id}.name`]
  && a.errors[`template.shifts.${a.shift.id}.start`] === b.errors[`template.shifts.${b.shift.id}.start`]
  && a.errors[`template.shifts.${a.shift.id}.end`] === b.errors[`template.shifts.${b.shift.id}.end`])

export function TemplateShiftsEditor({ shifts = [], errors = {}, locked = false, limits, actions, taskCounts = new Map() }) {
  const t = useT()
  const full = shifts.length >= limits.shifts
  return (
    <Card data-slot="or-tpl-shifts" data-count={shifts.length} className="gap-0 py-0 shadow-none">
      <div className="flex flex-col gap-1 px-4 pt-3.5 pb-3" data-field="template.shifts" tabIndex={-1}>
        <h3 className="flex items-center gap-2 text-base font-semibold leading-snug">
          <Clock aria-hidden="true" className="size-4 shrink-0 text-muted-foreground" />
          {t('or.shift.heading')}
          <span className="text-xs font-normal tabular-nums text-muted-foreground">{t('or.tpl.countOf', shifts.length, limits.shifts)}</span>
        </h3>
        <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="or-tpl-shifts-hint">
          {shifts.length ? t('or.shift.hint') : t('or.shift.hintNone')}
        </p>
        {errors['template.shifts'] && (
          <p className="m-0 text-xs text-destructive [overflow-wrap:anywhere]" role="alert">{errors['template.shifts']}</p>
        )}
      </div>
      {shifts.length > 0 && (
        <ol className="m-0 flex list-none flex-col gap-3 border-t border-border px-3 py-3 sm:px-4" data-slot="or-tpl-shift-list">
          {shifts.map((h, i) => (
            <ShiftRow key={h.id} shift={h} index={i} count={shifts.length} errors={errors} locked={locked} limits={limits}
              actions={actions} tasks={taskCounts.get(h.id) || 0} />
          ))}
        </ol>
      )}
      {!locked && (
        <div className="px-4 pb-3.5">
          <Button type="button" variant="outline" size="sm" className="pointer-coarse:h-10" data-slot="or-tpl-add-shift"
            disabled={full} onClick={() => actions.addShift()}>
            <Plus aria-hidden="true" /> {t('or.shift.add')}
          </Button>
          {full && <p className="m-0 mt-1.5 text-xs text-muted-foreground">{t('or.shift.full', limits.shifts)}</p>}
        </div>
      )}
    </Card>
  )
}

/**
 * Görevin vardiyası (görev satırı). Yalnız günlük ve tek seferlik görevlerde ve şablonda vardiya varken çizilir.
 * Değer yoksa "Bütün gün". Seçili vardiya şablondan kaldırıldıysa hata satırı sunucu / istemci doğrulamasından gelir.
 */
export function TaskShiftSelect({ name, value, options, error, locked, onChange }) {
  const t = useT()
  const id = useId()
  return (
    <div data-field={name} data-slot="or-tpl-task-shift" data-value={value || ''} className="flex min-w-[10rem] flex-col gap-1">
      <Label htmlFor={id} className="text-xs font-normal text-muted-foreground">{t('or.shift.taskLabel')}</Label>
      <NativeSelect id={id} value={value || ''} disabled={locked} aria-invalid={error ? true : undefined}
        aria-describedby={error ? `${id}-e` : undefined} className="min-w-[10rem]" onChange={(e) => onChange(e.target.value || null)}>
        <NativeSelectOption value="">{t('or.shift.wholeDay')}</NativeSelectOption>
        {options.map((h) => (
          <NativeSelectOption key={h.id} value={h.id}>
            {t('or.shift.label', h.name || t('or.shift.untitled'), h.start || '—', h.end || '—')}
          </NativeSelectOption>
        ))}
      </NativeSelect>
      {error && <p id={`${id}-e`} className="m-0 text-xs text-destructive [overflow-wrap:anywhere]" role="alert">{error}</p>}
    </div>
  )
}

/**
 * Görevin varsayılan sorumlusu (N-C). Takımın ETKİN üyelerinden seçilir (liste ilk açılışta okunur). Günlük sayfada bu
 * dönem için başkasına atanabilir; atama işareti engellemez — herkes işaretleyebilir.
 *
 * Props: `{ teamId, name (data-field), value (opak kimlik), known: Map(kimlik → kişi), locked, error, onChange(kimlik|null) }`.
 */
export function TaskAssigneeField({ teamId, name, value, known = null, locked = false, error = null, onChange }) {
  const t = useT()
  const uid = useId()
  const [open, setOpen] = useState(false)
  const [members, setMembers] = useState({ state: 'idle', items: [], res: null })
  const [pick, setPick] = useState('')
  const alive = useRef(true)
  useEffect(() => { alive.current = true; return () => { alive.current = false } }, [])

  async function loadMembers() {
    setMembers({ state: 'loading', items: [], res: null })
    let res
    try { res = await api.oncallRoutines.people(teamId) } catch (e) { res = thrownResult(e) }
    if (!alive.current || res === null) return
    const items = Array.isArray(res?.data) ? res.data : Array.isArray(res?.data?.items) ? res.data.items : null
    if (res?.success && items) setMembers({ state: 'ok', items, res: null })
    else setMembers({ state: 'failed', items: [], res })
  }

  const key = value == null ? null : String(value)
  const person = key == null ? null
    : members.items.find((p) => String(p?.user_id) === key) || (known && known.get ? known.get(key) : null) || null
  const deleted = person?.deleted === true
  const passive = !deleted && person?.active === false
  const notMember = person && !deleted && members.state === 'ok' && !members.items.some((p) => String(p?.user_id) === key)
  const options = members.items.filter((p) => p?.user_id != null).map((p) => ({ value: String(p.user_id), label: p.name || p.username }))

  return (
    <div data-field={name} data-slot="or-tpl-assignee" data-value={key || ''} className="flex flex-col gap-2 @lg:col-span-2">
      <span className="text-sm font-semibold" id={`${uid}-lbl`}>{t('or.assignTask.defaultLabel')}</span>
      <p className="m-0 text-xs text-muted-foreground">{t('or.assignTask.defaultHint')}</p>
      {key != null ? (
        <span className="inline-flex max-w-full items-center gap-1 self-start rounded-md border bg-muted/40 py-0.5 pr-0.5 pl-2 text-sm"
          data-slot="or-tpl-assignee-chip" aria-labelledby={`${uid}-lbl`}>
          <UserRound aria-hidden="true" className="size-3.5 shrink-0 text-muted-foreground" />
          <span className="min-w-0 [overflow-wrap:anywhere]">{deleted ? t('or.assign.deleted') : (person?.name || t('or.resp.unknownPerson'))}</span>
          {passive && <Badge variant="outline" className="rounded-md text-[11px]">{t('or.assign.passive')}</Badge>}
          {notMember && <Badge variant="outline" className="rounded-md text-[11px]" data-slot="or-tpl-assignee-left">{t('or.assignTask.notMember')}</Badge>}
          {!locked && (
            <Button type="button" size="icon-sm" variant="ghost" className="size-7 pointer-coarse:size-10" data-slot="or-tpl-assignee-clear"
              aria-label={t('or.assignTask.clearDefault')} onClick={() => onChange(null)}>
              <X aria-hidden="true" />
            </Button>
          )}
        </span>
      ) : (
        <p className="m-0 text-xs text-muted-foreground" data-slot="or-tpl-assignee-none">{t('or.assignTask.noDefault')}</p>
      )}
      {!locked && !open && (
        <Button type="button" size="sm" variant="outline" className="self-start pointer-coarse:min-h-10" data-slot="or-tpl-assignee-open"
          onClick={() => { setOpen(true); setPick(''); if (members.state !== 'ok' && members.state !== 'loading') loadMembers() }}>
          <UserRound aria-hidden="true" />{key != null ? t('or.assignTask.changeDefault') : t('or.assignTask.setDefault')}
        </Button>
      )}
      {!locked && open && (
        <div className="flex min-w-0 flex-col gap-2 rounded-md border bg-muted/30 p-2.5" data-slot="or-tpl-assignee-form">
          {members.state === 'loading' && <p className="m-0 flex items-center gap-2 text-xs text-muted-foreground"><Spinner />{t('or.assign.loading')}</p>}
          {members.state === 'failed' && (
            <p className="m-0 text-xs text-destructive" role="alert">{serverText(members.res, t, 'or.assign.peopleFailed')}</p>
          )}
          {members.state === 'ok' && (
            <div className="flex min-w-0 flex-col gap-2 sm:flex-row sm:items-start">
              <div className="min-w-0 flex-1">
                <SearchableSelect value={pick} onChange={setPick} options={options} wrapLabels ariaLabel={t('or.assignTask.defaultLabel')}
                  placeholder={t('or.assign.placeholder')} />
              </div>
              <Button type="button" size="sm" className="pointer-coarse:min-h-10" disabled={!pick} data-slot="or-tpl-assignee-pick"
                onClick={() => { onChange(pick); setOpen(false) }}>
                {t('or.assignTask.pick')}
              </Button>
            </div>
          )}
          <div className="flex justify-end">
            <Button type="button" size="sm" variant="ghost" className="pointer-coarse:min-h-10" onClick={() => setOpen(false)}>
              {t('or.tpl.contactsDone')}
            </Button>
          </div>
        </div>
      )}
      {error && <p className="m-0 text-xs text-destructive [overflow-wrap:anywhere]" role="alert">{error}</p>}
    </div>
  )
}
