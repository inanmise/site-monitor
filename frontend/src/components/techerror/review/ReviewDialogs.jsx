import { useMemo, useRef, useState } from 'react'
import { RefreshCw } from 'lucide-react'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import { useToast } from '../../ui/Toast.jsx'
import Field from '../../ui/Field.jsx'
import { Button } from '@/components/shadcn/button'
import { Textarea } from '@/components/shadcn/textarea'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { Alert, AlertDescription } from '@/components/shadcn/alert'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/shadcn/dialog'
import { isUnsureResult } from '../../../utils/unsureResult.js'
import { serverFieldErrors } from '../../../utils/formErrors.js'
import { isDraft, isOpen, noteSectionOptions, sectionTitleOf } from './reviewModel.js'

/** Değişiklik isteği notu (ret gerekçesi) üst sınırı — sunucunun onay notu sınırıyla aynı. */
export const REQUEST_NOTE_MAX = 1000

function AddNoteDialog({ reportId, sectionId, template, resolve, maxNote, onClose, onAdded, onReload }) {
  const t = useT()
  const toast = useToast()
  const options = useMemo(() => noteSectionOptions(template, resolve), [template, resolve])
  const [section, setSection] = useState(() => (sectionId && options.some((o) => o.id === sectionId) ? sectionId : (options[0]?.id || '')))
  const [field, setField] = useState('')
  const [note, setNote] = useState('')
  const [errors, setErrors] = useState({})
  const [failure, setFailure] = useState(null)
  const [saving, setSaving] = useState(false)
  const savingRef = useRef(false)
  const fields = options.find((o) => o.id === section)?.fields || []

  async function submit() {
    if (savingRef.current) return
    const trimmed = note.trim()
    const next = {}
    if (!section) next.section_id = t('te.rev.err.section')
    if (!trimmed) next.note = t('te.rev.err.noteRequired')
    else if (trimmed.length > maxNote) next.note = t('te.rev.err.noteTooLong', maxNote)
    setErrors(next)
    if (Object.keys(next).length) return
    savingRef.current = true
    setSaving(true)
    setFailure(null)
    try {
      const res = await api.techErrors.addReviewNote(reportId, { section_id: section, field_id: field || null, note: trimmed })
      if (res?.success && res.data) {
        onAdded(res.data)
        toast.success(t('te.rev.addedToast'))
        onClose()
        return
      }
      const fe = serverFieldErrors(res)
      if (fe && (fe.note || fe.section_id || fe.field_id)) {
        setErrors({ note: fe.note || null, section_id: fe.section_id || null, field_id: fe.field_id || null })
      } else if (isUnsureResult(res)) {
        toast.info(t('te.rev.unsure'), 8000)
        onReload()
        onClose()
      } else {
        setFailure(res?.error || t('te.rev.actionFailed'))
        onReload()
      }
    } catch (e) {
      if (isUnsureResult(e)) {
        toast.info(t('te.rev.unsure'), 8000)
        onReload()
        onClose()
      } else {
        setFailure(e?.message || t('te.rev.actionFailed'))
      }
    } finally {
      savingRef.current = false
      setSaving(false)
    }
  }

  return (
    <Dialog open onOpenChange={(o) => { if (!o && !savingRef.current) onClose() }}>
      <DialogContent className="max-h-[92dvh] overflow-y-auto sm:max-w-lg" data-slot="te-review-add-dialog">
        <DialogHeader>
          <DialogTitle>{t('te.rev.addTitle')}</DialogTitle>
          <DialogDescription>{t('te.rev.addBody')}</DialogDescription>
        </DialogHeader>
        {failure && (
          <Alert variant="destructive" className="mb-0" data-slot="te-review-add-failure">
            <AlertDescription className="[overflow-wrap:anywhere]">{failure}</AlertDescription>
          </Alert>
        )}
        <Field label={t('te.rev.section')} required error={errors.section_id} name="section_id">
          {({ id, describedBy, invalid }) => (
            <NativeSelect id={id} className="w-full" value={section} aria-describedby={describedBy} aria-invalid={invalid}
              data-slot="te-review-section-select"
              onChange={(e) => { setSection(e.target.value); setField(''); setErrors((x) => ({ ...x, section_id: null, field_id: null })) }}>
              {options.map((o) => <NativeSelectOption key={o.id} value={o.id}>{o.title}</NativeSelectOption>)}
            </NativeSelect>
          )}
        </Field>
        {fields.length > 0 && (
          <Field label={t('te.rev.field')} hint={t('te.rev.fieldHint')} error={errors.field_id} name="field_id">
            {({ id, describedBy, invalid }) => (
              <NativeSelect id={id} className="w-full" value={field} aria-describedby={describedBy} aria-invalid={invalid}
                data-slot="te-review-field-select"
                onChange={(e) => { setField(e.target.value); setErrors((x) => ({ ...x, field_id: null })) }}>
                <NativeSelectOption value="">{t('te.rev.wholeSection')}</NativeSelectOption>
                {fields.map((f) => <NativeSelectOption key={f.id} value={f.id}>{f.label}</NativeSelectOption>)}
              </NativeSelect>
            )}
          </Field>
        )}
        <Field label={t('te.rev.note')} required error={errors.note} name="note" hint={t('te.rev.noteHint', maxNote)}>
          {({ id, describedBy, invalid }) => (
            <Textarea id={id} rows={4} value={note} aria-describedby={describedBy} aria-invalid={invalid}
              data-slot="te-review-note-input"
              onChange={(e) => { setNote(e.target.value); setErrors((x) => ({ ...x, note: null })) }} />
          )}
        </Field>
        <DialogFooter className="flex-col-reverse gap-2 sm:flex-row">
          <Button type="button" variant="outline" disabled={saving} onClick={onClose} className="pointer-coarse:min-h-10">
            {t('te.cancel')}
          </Button>
          <Button type="button" disabled={saving} onClick={submit} data-slot="te-review-add-confirm" className="pointer-coarse:min-h-10">
            {saving ? <RefreshCw aria-hidden="true" className="animate-spin motion-reduce:animate-none" /> : null}
            {t('te.rev.addConfirm')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

function RequestChangesDialog({ reportId, template, resolve, drafts, draftNotes, onClose, onRequested, onReload, onChanged }) {
  const t = useT()
  const toast = useToast()
  const [note, setNote] = useState('')
  const [error, setError] = useState(null)
  const [failure, setFailure] = useState(null)
  const [saving, setSaving] = useState(false)
  const savingRef = useRef(false)
  const draftSections = useMemo(() => {
    const ids = []
    for (const n of draftNotes || []) {
      if (!n || isOpen(n) || !isDraft(n)) continue
      if (!ids.includes(n.section_id)) ids.push(n.section_id)
    }
    return ids.map((id) => sectionTitleOf(template, id, resolve) || t('te.rev.orphanLabel'))
  }, [draftNotes, template, resolve, t])

  async function submit() {
    if (savingRef.current) return
    const trimmed = note.trim()
    if (!drafts && !trimmed) { setError(t('te.rev.err.requestNote')); return }
    if (trimmed.length > REQUEST_NOTE_MAX) { setError(t('te.rev.err.noteTooLong', REQUEST_NOTE_MAX)); return }
    savingRef.current = true
    setSaving(true)
    setFailure(null)
    try {
      const res = await api.techErrors.requestChanges(reportId, { note: trimmed || null })
      if (res?.success && res.data) {
        onRequested(res.data)
        toast.success(t('te.rev.requestedToast'))
        onClose()
        return
      }
      const fe = serverFieldErrors(res)
      if (fe?.note) {
        setError(fe.note)
      } else if (isUnsureResult(res)) {
        toast.info(t('te.rev.unsureRequest'), 8000)
        onReload()
        onChanged()
        onClose()
      } else {
        setFailure(res?.error || t('te.rev.actionFailed'))
        onReload()
        onChanged()
      }
    } catch (e) {
      if (isUnsureResult(e)) {
        toast.info(t('te.rev.unsureRequest'), 8000)
        onReload()
        onChanged()
        onClose()
      } else {
        setFailure(e?.message || t('te.rev.actionFailed'))
      }
    } finally {
      savingRef.current = false
      setSaving(false)
    }
  }

  return (
    <Dialog open onOpenChange={(o) => { if (!o && !savingRef.current) onClose() }}>
      <DialogContent className="max-h-[92dvh] overflow-y-auto sm:max-w-lg" data-slot="te-review-request-dialog">
        <DialogHeader>
          <DialogTitle>{t('te.rev.requestTitle')}</DialogTitle>
          <DialogDescription>{t('te.rev.requestBody')}</DialogDescription>
        </DialogHeader>
        {failure && (
          <Alert variant="destructive" className="mb-0" data-slot="te-review-request-failure">
            <AlertDescription className="[overflow-wrap:anywhere]">{failure}</AlertDescription>
          </Alert>
        )}
        {drafts > 0 ? (
          <div className="flex flex-col gap-1 text-sm" data-slot="te-review-request-drafts">
            <p className="m-0 font-semibold">{drafts === 1 ? t('te.rev.requestDrafts.one') : t('te.rev.requestDrafts', drafts)}</p>
            <ul className="m-0 flex list-disc flex-col gap-0.5 ps-5">
              {draftSections.map((title, i) => <li key={`${i}:${title}`} className="[overflow-wrap:anywhere]">{title}</li>)}
            </ul>
          </div>
        ) : (
          <p className="m-0 text-sm text-muted-foreground" data-slot="te-review-request-nodrafts">{t('te.rev.requestNoDrafts')}</p>
        )}
        <Field label={t('te.rev.requestNote')} required={!drafts} error={error} name="note"
          hint={drafts ? t('te.rev.requestNoteHint') : null}>
          {({ id, describedBy, invalid }) => (
            <Textarea id={id} rows={3} value={note} aria-describedby={describedBy} aria-invalid={invalid}
              data-slot="te-review-request-note"
              onChange={(e) => { setNote(e.target.value); setError(null) }} />
          )}
        </Field>
        <DialogFooter className="flex-col-reverse gap-2 sm:flex-row">
          <Button type="button" variant="outline" disabled={saving} onClick={onClose} className="pointer-coarse:min-h-10">
            {t('te.cancel')}
          </Button>
          <Button type="button" variant="destructive" disabled={saving} onClick={submit} data-slot="te-review-request-confirm"
            className="pointer-coarse:min-h-10">
            {saving ? <RefreshCw aria-hidden="true" className="animate-spin motion-reduce:animate-none" /> : null}
            {t('te.rev.requestConfirm')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

/** Tembel parça (B): PO not ekleme ve "değişiklik iste" pencereleri — yalnız açılınca indirilir. */
export default function ReviewDialogs({ kind, ...props }) {
  if (kind === 'add') return <AddNoteDialog {...props} />
  if (kind === 'request') return <RequestChangesDialog {...props} />
  return null
}
