import { useEffect, useState } from 'react'
import { CheckCircle2, RefreshCw } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { Textarea } from '@/components/shadcn/textarea'
import { useLanguage, useT } from '../../i18n/index.jsx'
import Field from '../ui/Field.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import { dueText, repeatText } from './reminderFormat.js'

/**
 * "Tamamlandı" penceresi (2026-12-11): isteğe bağlı not (≤ 1000) ile tamamlama. Tekrarlı hatırlatmada bir sonraki tarih
 * sunucu tarafından ileri alınır — pencere bunu önceden söyler. `onConfirm(note)` çağıranın işi (istek + sonuç); `busy` ve
 * `error` çağırandan gelir.
 */
export const COMPLETE_NOTE_MAX = 1000

export default function CompleteDialog({ open, item, nowMs, busy = false, error = null, onCancel, onConfirm }) {
  const t = useT()
  const { lang } = useLanguage()
  const [note, setNote] = useState('')
  useEffect(() => { if (open) setNote('') }, [open, item?.id])
  if (!open || !item) return null
  const repeat = repeatText(item, t)
  const tooLong = note.trim().length > COMPLETE_NOTE_MAX
  return (
    <ModalShell open={open} onClose={() => { if (!busy) onCancel() }} title={t('rm.complete.title')} icon={CheckCircle2}
      size="sm" busy={busy} dismissOnBackdrop={false}
      footer={(
        <div className="flex w-full flex-wrap justify-end gap-2">
          <Button type="button" variant="outline" disabled={busy} onClick={onCancel} data-slot="rm-complete-cancel">{t('rm.cancel')}</Button>
          <Button type="button" disabled={busy || tooLong} onClick={() => onConfirm(note.trim())} data-slot="rm-complete-confirm">
            {busy && <RefreshCw aria-hidden="true" className="animate-spin motion-reduce:animate-none" />}
            {t('rm.complete.confirm')}
          </Button>
        </div>
      )}>
      <div className="flex min-w-0 flex-col gap-3" data-slot="rm-complete-dialog">
        <p className="text-sm font-semibold [overflow-wrap:anywhere]">{item.title}</p>
        <p className="text-sm text-muted-foreground [overflow-wrap:anywhere]">
          {repeat ? t('rm.complete.repeatNote', repeat, dueText(item, nowMs, t, lang)) : t('rm.complete.onceNote')}
        </p>
        {error && <div data-slot="rm-complete-error" className="min-w-0"><AlertBanner tone="danger">{error}</AlertBanner></div>}
        <Field label={t('rm.complete.note')} name="note" hint={t('rm.complete.noteHint', COMPLETE_NOTE_MAX)}
          error={tooLong ? t('rm.err.noteTooLong', COMPLETE_NOTE_MAX) : undefined}>
          {({ id, describedBy, invalid }) => (
            <Textarea id={id} value={note} rows={3} aria-describedby={describedBy} aria-invalid={invalid}
              data-slot="rm-complete-note" onChange={(e) => setNote(e.target.value)} />
          )}
        </Field>
      </div>
    </ModalShell>
  )
}
