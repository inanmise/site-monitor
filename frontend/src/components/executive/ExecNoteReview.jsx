import { useCallback, useEffect, useId, useRef, useState } from 'react'
import { MessageSquareText, Hourglass, Send, Lock, CircleAlert } from 'lucide-react'
import { api } from '../../api/client'
import { useT, useLanguage } from '../../i18n/index.jsx'
import { useToast } from '../ui/Toast.jsx'
import { useDialog } from '../ui/Dialog.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import { Spinner } from '../ui/Progress.jsx'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent, CardHeader, CardTitle, CardDescription } from '@/components/shadcn/card'
import { RichText, RichTextarea } from '../techerror/RichText.jsx'
import { fmtDateTime } from './executiveModel.js'

/** Sunucunun not sınırı (ExecutiveSummaryNoteService.MAX_CHARS) — yanıt `max_chars` getirmezse. */
export const NOTE_MAX_CHARS = 2000

/**
 * Yöneticinin notu — özetin en üstünde (e-posta ve PDF ile aynı yer). Yalnız not varsa çizilir.
 * Notu yazan ve zaman küçük satırda; metin zengin alt küme (kalın, madde) olarak işlenir.
 */
export function ExecNoteCard({ note }) {
  const t = useT()
  const { lang } = useLanguage()
  const titleId = useId()
  if (!note || !String(note.text || '').trim()) return null
  return (
    <Card data-slot="ex-note" role="region" aria-labelledby={titleId} className="gap-2 py-4 shadow-xs">
      <CardHeader className="px-4 sm:px-6">
        <CardTitle id={titleId} className="flex items-center gap-2 text-base">
          <MessageSquareText aria-hidden="true" className="size-4 text-muted-foreground" />{t('exec.note.title')}
        </CardTitle>
        {(note.updated_by || note.updated_at) && (
          <CardDescription data-slot="ex-note-by" className="[overflow-wrap:anywhere]">
            {t('exec.note.by', note.updated_by || '—', note.updated_at ? fmtDateTime(note.updated_at, lang) : '—')}
          </CardDescription>
        )}
      </CardHeader>
      <CardContent className="px-4 text-sm sm:px-6">
        <RichText text={note.text} slot="ex-note-text" />
      </CardContent>
    </Card>
  )
}

/**
 * Ay notu düzenleyici (kapsamın yapılandırıcısı). Kayıt yalnız metin değiştiyse gider; sürüm çakışması (409) "başkası
 * değiştirdi" der ve güncel notu yeniden okur. Gönderilmiş ayın notu kilitlidir (sunucu 409 `EXECUTIVE_NOTE_LOCKED`).
 */
export function ExecNoteEditor({ month, team, onSaved }) {
  const t = useT()
  const { lang } = useLanguage()
  const toast = useToast()
  const fieldId = useId()
  const hintId = useId()
  const seq = useRef(0)
  const [state, setState] = useState({ loading: true, error: null, view: null })
  const [text, setText] = useState('')
  const [busy, setBusy] = useState(false)
  const [fieldError, setFieldError] = useState(null)

  const load = useCallback(async () => {
    const my = ++seq.current
    setState((s) => ({ ...s, loading: true, error: null }))
    try {
      const res = await api.executiveSummary.note({ month, team })
      if (my !== seq.current) return
      if (res?.success && res.data) {
        setState({ loading: false, error: null, view: res.data })
        setText(res.data.text || '')
        setFieldError(null)
      } else {
        setState({ loading: false, error: res?.error || t('exec.note.loadFailed'), view: null })
      }
    } catch (e) {
      if (my === seq.current) setState({ loading: false, error: e?.message || t('exec.note.loadFailed'), view: null })
    }
  }, [month, team, t])
  useEffect(() => { load() }, [load])

  const view = state.view
  const max = view?.max_chars || NOTE_MAX_CHARS
  const saved = view?.text || ''
  const dirty = !!view && text.trim() !== saved.trim()
  const tooLong = text.trim().length > max
  const locked = view?.locked === true

  async function save() {
    if (!dirty || busy || tooLong || locked) return
    setBusy(true)
    setFieldError(null)
    try {
      const res = await api.executiveSummary.saveNote({ month, team, text, version: view.version ?? 0 })
      if (res?.success && res.data) {
        setState({ loading: false, error: null, view: res.data })
        setText(res.data.text || '')
        toast.success(t(res.data.text ? 'exec.note.saved' : 'exec.note.cleared'))
        onSaved?.()
      } else if (res?.status === 409 && res?.code === 'EXECUTIVE_NOTE_LOCKED') {
        toast.error(res?.error || t('exec.note.locked'))
        await load()
      } else if (res?.status === 409) {
        toast.error(t('exec.note.conflict'))
        await load()
      } else if (res?.field === 'text' || res?.fields?.text) {
        setFieldError(res?.fields?.text || res?.error || t('exec.note.tooLong', max))
      } else {
        toast.error(res?.error || t('exec.note.saveFailed'))
      }
    } catch (e) {
      toast.error(e?.message || t('exec.note.saveFailed'))
    } finally {
      setBusy(false)
    }
  }

  return (
    <Card data-slot="ex-note-editor" className="gap-3 py-4 shadow-xs">
      <CardHeader className="px-4 sm:px-6">
        <CardTitle className="flex items-center gap-2 text-base">
          <MessageSquareText aria-hidden="true" className="size-4 text-muted-foreground" />{t('exec.note.editTitle')}
        </CardTitle>
        <CardDescription id={hintId}>{t('exec.note.editHint', max)}</CardDescription>
      </CardHeader>
      <CardContent className="flex flex-col gap-3 px-4 sm:px-6">
        {state.loading && !view && <Spinner size={16} label={t('exec.loading')} />}
        {state.error && (
          <AlertBanner tone="danger" icon={CircleAlert}
            actions={<Button type="button" variant="outline" size="sm" onClick={load} className="h-10 lg:h-8 pointer-coarse:h-10">{t('exec.retry')}</Button>}>
            {state.error}
          </AlertBanner>
        )}
        {view && locked && (
          <AlertBanner tone="info" icon={Lock}>{t('exec.note.lockedInfo')}</AlertBanner>
        )}
        {view && (
          <>
            <RichTextarea id={fieldId} value={text} onChange={(v) => { setText(v); setFieldError(null) }} rows={5}
              maxLength={max + 200} disabled={locked || busy} describedBy={hintId} invalid={!!fieldError || tooLong}
              label={t('exec.note.editTitle')} />
            {(fieldError || tooLong) && (
              <p role="alert" data-slot="ex-note-error" className="m-0 text-sm text-destructive">{fieldError || t('exec.note.tooLong', max)}</p>
            )}
            <div className="flex flex-wrap items-center justify-between gap-2">
              <span data-slot="ex-note-count" className="text-xs text-muted-foreground tabular-nums">
                {t('exec.note.count', text.trim().length, max)}
                {view.updated_by ? ` · ${t('exec.note.by', view.updated_by, view.updated_at ? fmtDateTime(view.updated_at, lang) : '—')}` : ''}
              </span>
              {!locked && (
                <div className="flex flex-wrap gap-2">
                  {dirty && (
                    <Button type="button" variant="outline" onClick={() => { setText(saved); setFieldError(null) }} disabled={busy}
                      className="h-10 lg:h-9 pointer-coarse:h-10">{t('exec.cfg.cancel')}</Button>
                  )}
                  <Button type="button" data-slot="ex-note-save" onClick={save} disabled={!dirty || busy || tooLong}
                    aria-busy={busy || undefined} className="h-10 lg:h-9 pointer-coarse:h-10">
                    {busy ? <Spinner decorative size={14} /> : null}{t('exec.note.save')}
                  </Button>
                </div>
              )}
            </div>
          </>
        )}
      </CardContent>
    </Card>
  )
}

/**
 * Gönderim öncesi gözden geçirme şeridi — ay "bekliyor" iken: kendiliğinden gönderim zamanı + "Onayla ve gönder".
 * Sonuç bilinmiyorsa (zaman aşımı) sayfa yeniden okunur; düğme körlemesine tekrar göndermez (sunucu tek gönderim garanti).
 */
export function ExecReviewBanner({ review, month, team, onDone }) {
  const t = useT()
  const { lang } = useLanguage()
  const toast = useToast()
  const { showConfirm } = useDialog()
  const [busy, setBusy] = useState(false)
  if (!review?.awaiting) return null
  const when = review.auto_send_at ? fmtDateTime(review.auto_send_at, lang) : '—'

  async function approve() {
    if (busy) return
    const ok = await showConfirm({
      title: t('exec.review.confirmTitle'), message: t('exec.review.confirmMessage'), variant: 'warning',
      confirmText: t('exec.review.approve'), cancelText: t('exec.cfg.cancel'),
    })
    if (!ok) return
    setBusy(true)
    try {
      const res = await api.executiveSummary.approveReview({ month, team })
      if (res?.success) {
        toast.success(t('exec.review.sent'))
      } else if (res?.status === 409) {
        toast.info(res?.error || t('exec.review.notPending'))
      } else if (res?.status === 0 || res?.status >= 502 || res?.code === 'REQUEST_TIMEOUT') {
        toast.info(t('exec.review.unsure'))
      } else {
        toast.error(res?.error || t('exec.review.failed'))
      }
    } catch {
      toast.info(t('exec.review.unsure'))
    } finally {
      setBusy(false)
      onDone?.()
    }
  }

  return (
    <div data-slot="ex-review">
    <AlertBanner tone="warning" icon={Hourglass} title={t('exec.review.title')}
      actions={(
        <Button type="button" data-slot="ex-review-approve" onClick={approve} disabled={busy} aria-busy={busy || undefined}
          className="h-10 lg:h-8 pointer-coarse:h-10">
          {busy ? <Spinner decorative size={14} /> : <Send aria-hidden="true" />}{t('exec.review.approve')}
        </Button>
      )}>
      {t('exec.review.body', when, review.auto_send_days ?? 3)}
    </AlertBanner>
    </div>
  )
}
