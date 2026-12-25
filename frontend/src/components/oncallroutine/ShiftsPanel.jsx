/**
 * Nöbet Rutinleri — günün vardiyaları (N-C, 2026-12-24). Şablon gün içinde 0–4 vardiya tanımlarsa gün sayfasının rayında
 * çizilir; vardiyasız şablonda hiç görünmez (gün sayfası bugünkü gibi). Her vardiyanın kendi sorumlusu (vardiya başındaki
 * alarm nöbetçisi; vardiyayı devralan varsa o — gün devralması vardiyanın da üstündedir), bağlı görev ilerlemesi ve
 * "sonraki vardiyaya not"u vardır. Önceki vardiyanın notu her vardiyanın en üstünde görünür. Gün yine bir bütün olarak
 * tamamlanır; vardiya yalnız sorumluyu ve hatırlatmayı böler. Devralma YALNIZ rutini etkiler (alarm yönlendirmesi değişmez).
 */
import { useCallback, useRef, useState } from 'react'
import { Clock3, UserRoundCheck, UserRoundPlus, UserRoundX, CircleAlert, StickyNote } from 'lucide-react'
import { Card } from '@/components/shadcn/card'
import { Badge } from '@/components/shadcn/badge'
import { Spinner } from '@/components/shadcn/spinner'
import { cn } from '@/lib/utils'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { useToast } from '../ui/Toast.jsx'
import KebabMenu from '../ui/KebabMenu.jsx'
import { addDays, hmOf, shortDate, SHIFT_NOTE_MAX } from './routineModel.js'
import { serverFieldErrors } from '../../utils/formErrors.js'
import { PersonName, serverText } from './routineUi.jsx'
import { AssignDialog, SOURCE_TONE } from './ResponsibleCard.jsx'
import { NoteEditor } from './TaskNote.jsx'

/** Vardiya saat aralığı metni ("08:00–16:00", gece yarısını geçen son vardiya için "(ertesi gün)"). */
export function shiftTimeText(shift, t) {
  if (!shift) return ''
  const base = `${shift.start || '—'}–${shift.end || '—'}`
  return shift.crosses_midnight ? `${base} ${t('or.shift.nextDay')}` : base
}

/** Vardiyanın görünen adı (boşsa "Adsız vardiya"). */
export function shiftNameText(shift, t) {
  const n = String(shift?.name || '').trim()
  return n || t('or.shift.untitled')
}

export default function ShiftsPanel({ teamId, sheet, member = false, canManage = false, onChanged, onNoteSaved, loadPeople: sharedLoad = null }) {
  const t = useT()
  const shifts = Array.isArray(sheet?.shifts) ? sheet.shifts : []
  // Kişi listesi takım başına bir kez okunur (gün sayfası kendi okuyucusunu verirse o paylaşılır)
  const people = useRef({ teamId: null, list: null })
  const ownLoad = useCallback(async () => {
    const cur = people.current
    if (cur.teamId === teamId && cur.list) return cur.list
    const res = await api.oncallRoutines.people(teamId)
    const list = res?.success ? (Array.isArray(res.data) ? res.data : Array.isArray(res.data?.items) ? res.data.items : null) : null
    if (!list) throw Object.assign(new Error('people'), { res })
    people.current = { teamId, list }
    return list
  }, [teamId])
  const loadPeople = sharedLoad || ownLoad
  if (!shifts.length) return null
  const date = sheet?.date
  const today = sheet?.today
  // Sunucu kuralı: devralma anahtarının günü [bugün − 7, bugün + 56] içinde olmalı
  const inWindow = !!date && !!today && date >= addDays(today, -7) && date <= addDays(today, 56)
  const canSelf = !!sheet?.can_work && member && inWindow && !sheet?.deleted
  const scheduleOff = sheet?.responsible?.schedule_enabled === false || sheet?.responsible?.schedule_configured === false
  const canOther = !!sheet?.can_work && inWindow && !sheet?.deleted && (canManage || scheduleOff)
  return (
    <Card data-slot="or-shifts" className="gap-3 rounded-xl px-4 py-4">
      <div className="flex flex-col">
        <h3 className="m-0 flex items-center gap-1.5 text-sm font-semibold">
          <Clock3 aria-hidden="true" className="size-4 shrink-0" />{t('or.shift.title')}
        </h3>
        <p className="m-0 text-xs text-muted-foreground">{t('or.shift.hint')}</p>
      </div>
      <ol className="m-0 flex list-none flex-col gap-3 p-0">
        {shifts.map((s) => (
          <ShiftEntry key={s.id} shift={s} teamId={teamId} date={date} canSelf={canSelf} canOther={canOther}
            loadPeople={loadPeople} onChanged={onChanged} onNoteSaved={onNoteSaved} />
        ))}
      </ol>
    </Card>
  )
}

function ShiftEntry({ shift, teamId, date, canSelf, canOther, loadPeople, onChanged, onNoteSaved }) {
  const t = useT()
  const toast = useToast()
  const [busy, setBusy] = useState(false)
  const [dialog, setDialog] = useState(false)
  const r = shift.responsible || null
  const source = r?.source || 'NONE'
  const none = source === 'NONE' || !r?.name
  const assignment = r?.assignment || null
  const key = `${date}~${shift.id}`
  const name = shiftNameText(shift, t)
  const total = Number(shift.total) || 0
  const pending = Number(shift.pending) || 0
  const note = shift.note || {}
  const prevNote = shift.previous_note && String(shift.previous_note.note || '').trim() ? shift.previous_note : null

  const assign = useCallback(async (userId, assignNote = null, { onField } = {}) => {
    setBusy(true)
    try {
      const res = await api.oncallRoutines.assign(teamId, { scope: 'SHIFT', key, user_id: userId, ...(assignNote ? { note: assignNote } : {}) })
      if (res === null) return false
      if (res?.success) { toast.success(t('or.shift.took')); onChanged?.(); return true }
      const fields = serverFieldErrors(res)
      if (fields && onField) { onField(fields); return false }
      toast.error(serverText(res, t, 'or.resp.assignFailed'), { details: res })
      return false
    } catch (e) {
      toast.error(e?.message || t('or.resp.assignFailed'))
      return false
    } finally { setBusy(false) }
  }, [key, onChanged, t, teamId, toast])

  const takeSelf = useCallback(async () => {
    setBusy(true)
    try {
      const list = await loadPeople()
      const me = list.find((p) => p.is_me)
      if (!me) { toast.error(t('or.resp.notMember')); return }
      await assign(me.user_id)
    } catch (e) {
      toast.error(e?.res ? serverText(e.res, t, 'or.resp.peopleFailed') : t('or.resp.peopleFailed'))
    } finally { setBusy(false) }
  }, [assign, loadPeople, t, toast])

  const clear = useCallback(async () => {
    setBusy(true)
    try {
      const res = await api.oncallRoutines.clearAssignment(teamId, 'SHIFT', key)
      if (res === null) return
      if (res?.success) { toast.success(t('or.shift.cleared')); onChanged?.() }
      else toast.error(serverText(res, t, 'or.resp.clearFailed'), { details: res })
    } catch (e) { toast.error(e?.message || t('or.resp.clearFailed')) } finally { setBusy(false) }
  }, [key, onChanged, t, teamId, toast])

  const shiftAssignment = assignment?.scope === 'SHIFT' ? assignment : null
  const items = [
    canSelf && !r?.is_me && { label: t('or.shift.takeSelf'), icon: <UserRoundCheck aria-hidden="true" />, onClick: takeSelf },
    canOther && { label: t('or.shift.assignOther'), icon: <UserRoundPlus aria-hidden="true" />, onClick: () => setDialog(true) },
    // Sunucu kuralı: kendi devrimi kaldırabilirim; başkasınınkini yalnız atayabilen
    shiftAssignment && (canOther || (canSelf && !!r?.is_me)) && {
      label: t('or.shift.clear'), icon: <UserRoundX aria-hidden="true" />, onClick: clear,
    },
  ].filter(Boolean)

  const save = useCallback((text, version) => api.oncallRoutines.saveShiftNote(teamId, date, shift.id, { note: text, note_version: version }),
    [date, shift.id, teamId])
  const saved = useCallback((d) => onNoteSaved?.(shift.id, d), [onNoteSaved, shift.id])
  const showNote = !!shift.can_write_note || String(note.note || '').trim() !== ''

  return (
    <li data-slot="or-shift" data-shift={shift.id} data-current={shift.current ? 'true' : undefined} data-source={source}
      className={cn('flex flex-col gap-2 rounded-lg border px-3 py-3', shift.current && 'border-primary/40 bg-primary/5')}>
      {prevNote && (
        <div data-slot="or-shift-prev-note" className="flex flex-col gap-0.5 rounded-md bg-muted/60 px-2.5 py-2 text-xs">
          <span className="flex items-center gap-1.5 font-medium">
            <StickyNote aria-hidden="true" className="size-3.5 shrink-0" />
            <span className="min-w-0 [overflow-wrap:anywhere]">
              {prevNote.day && prevNote.day !== date
                ? t('or.shift.prevNoteDay', shiftNameText({ name: prevNote.shift_name }, t), shortDate(prevNote.day))
                : t('or.shift.prevNote', shiftNameText({ name: prevNote.shift_name }, t))}
            </span>
          </span>
          <p className="m-0 whitespace-pre-wrap [overflow-wrap:anywhere]">{prevNote.note}</p>
          {(prevNote.note_by_name || prevNote.note_at) && (
            <span className="text-muted-foreground [overflow-wrap:anywhere]">
              {[prevNote.note_by_name, hmOf(prevNote.note_at)].filter(Boolean).join(' · ')}
            </span>
          )}
        </div>
      )}
      <div className="flex flex-wrap items-start gap-2">
        <div className="flex min-w-[9rem] flex-1 basis-0 flex-col gap-1">
          <div className="flex flex-wrap items-center gap-1.5">
            <span className="text-sm font-semibold [overflow-wrap:anywhere]" data-slot="or-shift-name">{name}</span>
            <span className="text-xs text-muted-foreground tabular-nums" data-slot="or-shift-time">{shiftTimeText(shift, t)}</span>
            {shift.current && (
              <Badge variant="outline" data-slot="or-shift-now"
                className="h-auto rounded-md border-primary/30 bg-primary/10 px-1.5 py-0.5 text-[11px] text-primary whitespace-normal">
                {t('or.shift.now')}
              </Badge>
            )}
          </div>
          <div className="flex flex-wrap items-center gap-1.5 text-xs">
            <span className="text-muted-foreground">{t('or.shift.responsible')}</span>
            {none ? (
              <span className="font-medium" data-slot="or-shift-responsible-none">{t('or.shift.noResponsible')}</span>
            ) : (
              <PersonName name={r.name} isMe={!!r.is_me} className="font-medium" />
            )}
            <Badge variant="outline" data-slot="or-shift-source"
              className={cn('h-auto rounded-md px-1.5 py-0.5 text-[11px] whitespace-normal', SOURCE_TONE[source] || SOURCE_TONE.SCHEDULE)}>
              {t(`or.resp.source.${source}`)}
            </Badge>
          </div>
          {r && r.user_id != null && r.active === false && (
            <p className="m-0 flex items-start gap-1.5 text-xs text-amber-800 dark:text-amber-200" data-slot="or-shift-passive">
              <CircleAlert aria-hidden="true" className="mt-0.5 size-3.5 shrink-0" />{t('or.resp.passive')}
            </p>
          )}
          {r?.ignored_assignment && (
            <p className="m-0 flex items-start gap-1.5 text-xs text-amber-800 [overflow-wrap:anywhere] dark:text-amber-200"
              data-slot="or-shift-ignored">
              <CircleAlert aria-hidden="true" className="mt-0.5 size-3.5 shrink-0" />
              {r.ignored_assignment.name
                ? t('or.resp.ignoredAssignment', r.ignored_assignment.name)
                : t('or.resp.ignoredAssignmentUnnamed')}
            </p>
          )}
          {shiftAssignment?.note && (
            <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">“{shiftAssignment.note}”</p>
          )}
          <p className="m-0 text-xs text-muted-foreground tabular-nums" data-slot="or-shift-progress" data-pending={pending}>
            {total > 0 ? t('or.shift.progress', total - pending, total) : t('or.shift.noTasks')}
          </p>
        </div>
        {items.length > 0 && (
          <div className="ml-auto shrink-0" data-slot="or-shift-menu">
            {busy
              ? <Spinner className="m-2.5 size-4" />
              : <KebabMenu items={items} variant="labeled" label={t('or.shift.menu')} rowLabel={name} />}
          </div>
        )}
      </div>
      {showNote && (
        <NoteEditor slot="or-shift-note" label={t('or.shift.noteLabel')} value={note.note || ''} version={note.note_version || 0}
          save={save} onSaved={saved} readOnly={!shift.can_write_note} rows={2} maxLength={SHIFT_NOTE_MAX}
          draftKey={`sm.or.shiftnote.${teamId}.${date}.${shift.id}`} placeholder={t('or.shift.notePlaceholder')} />
      )}
      {dialog && (
        <AssignDialog date={date} loadPeople={loadPeople} busy={busy} title={t('or.shift.assignTitle')}
          scopes={[{ value: 'SHIFT', label: t('or.shift.scopeLabel', shortDate(date, true), name, shiftTimeText(shift, t)) }]}
          onClose={() => setDialog(false)}
          onAssign={async (_scope, userId, n, opts) => { if (await assign(userId, n, opts)) setDialog(false) }} />
      )}
    </li>
  )
}
