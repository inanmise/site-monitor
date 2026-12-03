/**
 * Sorun kartının "Yanıtlar" bölümü (Kişiye bildir Z5, 2026-12-02). Kapalı başlar ("Yanıtlar (n)"); açılınca yanıtlar
 * okunur (okunamazsa hata + yeniden dene — asla "yanıt yok" denmez). Yazma kutusu (≤ 2000, Ctrl/⌘+Enter) yalnız
 * sunucunun `can_write` dediği kişide. Kişi yalnız KENDİ yanıtını siler (onaylı). Her yanıt soruna bildirilen kişilere,
 * sorumluya ve açana push ile gider (e-posta en çok 10 dakikada bir birleşik).
 *
 * Props: `{ problemId, count, onCountChange(n) }`.
 */
import { useCallback, useEffect, useId, useRef, useState } from 'react'
import { ChevronDown, ChevronUp, MessageSquare, RefreshCw, Send, Trash2 } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Skeleton } from '@/components/shadcn/skeleton'
import { Spinner } from '@/components/shadcn/spinner'
import { Textarea } from '@/components/shadcn/textarea'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import { serverFieldErrors } from '../../../utils/formErrors.js'
import { isUnsureResult } from '../../../utils/unsureResult.js'
import { useUnsavedWork } from '../../../utils/unsavedWork.js'
import AlertBanner from '../../ui/AlertBanner.jsx'
import { useDialog } from '../../ui/Dialog.jsx'
import { useToast } from '../../ui/Toast.jsx'
import { codeOf, thrownResult } from '../routineModel.js'
import { serverText } from '../routineUi.jsx'
import { COMMENT_MAX, isOldServer, stampText } from './shareModel.js'

const ACTION = 'pointer-coarse:min-h-10'

export default function ProblemComments({ problemId, count = null, onCountChange = () => {} }) {
  const t = useT()
  const uid = useId()
  const toast = useToast()
  const { showConfirm } = useDialog()
  const [open, setOpen] = useState(false)
  const [state, setState] = useState({ status: 'idle', items: [], canWrite: false, res: null })
  const [draft, setDraft] = useState('')
  // Yazılmış ama gönderilmemiş yanıt: Görsel panelinin "Ana pencerede aç"ı sayfayı yeniden bağlayıp metni kaybetmesin
  useUnsavedWork(draft.trim() !== '')
  const [draftErr, setDraftErr] = useState(null)
  const [busy, setBusy] = useState(null)   // 'add' | <silinen yanıt kimliği>
  const seq = useRef(0)
  const alive = useRef(true)
  const cbRef = useRef(onCountChange)
  cbRef.current = onCountChange

  useEffect(() => {
    alive.current = true
    return () => { alive.current = false; seq.current += 1 }
  }, [])

  // Kartın sayısı okunan / eklenen / silinen yanıtlarla eşit kalsın (güncelleyici içinde üst bileşen çağrılmaz)
  useEffect(() => {
    if (state.status === 'ok') cbRef.current(state.items.length)
  }, [state.status, state.items.length])

  const load = useCallback(async () => {
    const my = ++seq.current
    setState((s) => ({ ...s, status: 'loading', res: null }))
    let res
    try { res = await api.oncallRoutines.comments(problemId) } catch (e) { res = thrownResult(e) }
    if (my !== seq.current || !alive.current || res === null) return
    if (res?.success && Array.isArray(res.data?.items)) {
      setState({ status: 'ok', items: res.data.items, canWrite: res.data.can_write === true, res: null })
    } else {
      setState((s) => ({ ...s, status: isOldServer(res) ? 'old' : 'failed', res }))
    }
  }, [problemId])

  function toggle() {
    const next = !open
    setOpen(next)
    if (next && state.status !== 'ok' && state.status !== 'loading') load()
  }

  async function add() {
    const text = draft.trim()
    if (!text) { setDraftErr(t('or.cmt.empty')); return }
    if (text.length > COMMENT_MAX) { setDraftErr(t('or.cmt.tooLong', COMMENT_MAX)); return }
    if (busy) return
    setBusy('add'); setDraftErr(null)
    let res
    try { res = await api.oncallRoutines.addComment(problemId, { body: text }) } catch (e) { res = thrownResult(e) } finally {
      if (alive.current) setBusy(null)
    }
    if (!alive.current) return
    if (res === null) return
    if (res?.success && res.data?.comment) {
      setDraft('')
      setState((s) => ({ ...s, items: [...s.items, res.data.comment] }))
      return
    }
    const fields = serverFieldErrors(res)
    if (fields?.body) { setDraftErr(fields.body); return }
    if (isUnsureResult(res)) { toast.error(t('or.cmt.unsure'), { details: res }); load(); return }
    toast.error(serverText(res, t, 'or.cmt.addFailed'), { details: res })
  }

  async function remove(c) {
    const yes = await showConfirm({
      title: t('or.cmt.deleteTitle'), message: t('or.cmt.deleteBody'), confirmText: t('or.cmt.delete'),
      cancelText: t('or.cancel'), variant: 'danger',
    })
    if (!yes || !alive.current) return
    setBusy(c.id)
    let res
    try { res = await api.oncallRoutines.deleteComment(problemId, c.id) } catch (e) { res = thrownResult(e) } finally {
      if (alive.current) setBusy(null)
    }
    if (!alive.current) return
    if (res === null) return
    if (res?.success || codeOf(res) === 'COMMENT_NOT_FOUND') {
      setState((s) => ({ ...s, items: s.items.filter((x) => x.id !== c.id) }))
      return
    }
    toast.error(isUnsureResult(res) ? t('or.cmt.unsureDelete') : serverText(res, t, 'or.cmt.deleteFailed'), { details: res })
  }

  const onKeyDown = (e) => {
    if (e.isComposing || e.keyCode === 229) return
    if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) { e.preventDefault(); e.stopPropagation(); add() }
  }

  const shownCount = state.status === 'ok' ? state.items.length : (Number.isFinite(Number(count)) ? Number(count) : null)
  const listId = `${uid}-list`

  return (
    <div className="flex min-w-0 flex-col gap-2" data-slot="or-problem-comments" data-open={open ? 'true' : 'false'}>
      <Button type="button" size="sm" variant="ghost" className={`self-start ${ACTION}`} aria-expanded={open} aria-controls={listId}
        data-slot="or-problem-comments-toggle" onClick={toggle}>
        <MessageSquare aria-hidden="true" />
        {t('or.cmt.title')}
        {shownCount != null && <Badge variant="outline" className="rounded-md tabular-nums">{shownCount}</Badge>}
        {open ? <ChevronUp aria-hidden="true" /> : <ChevronDown aria-hidden="true" />}
      </Button>
      {open && (
        <div id={listId} className="flex min-w-0 flex-col gap-2 rounded-md border bg-muted/20 p-2.5">
          {state.status === 'loading' && state.items.length === 0 && (
            <div className="flex flex-col gap-2" aria-busy="true"><Skeleton className="h-10 w-full" /><Skeleton className="h-10 w-full" /></div>
          )}
          {state.status === 'old' && <p className="m-0 text-sm text-muted-foreground" data-slot="or-problem-comments-old">{t('or.cmt.unsupported')}</p>}
          {state.status === 'failed' && (
            <div data-slot="or-problem-comments-failed">
              <AlertBanner tone="danger" role="alert" className="mb-0" details={state.res}
                actions={(
                  <Button type="button" size="sm" variant="outline" className={ACTION} onClick={load} data-slot="or-problem-comments-retry">
                    <RefreshCw aria-hidden="true" />{t('or.retry')}
                  </Button>
                )}>
                {serverText(state.res, t, 'or.cmt.loadFailed')}
              </AlertBanner>
            </div>
          )}
          {state.status === 'ok' && state.items.length === 0 && (
            <p className="m-0 text-sm text-muted-foreground" data-slot="or-problem-comments-empty">{t('or.cmt.none')}</p>
          )}
          {state.items.length > 0 && (
            <ol className="m-0 flex list-none flex-col gap-2 p-0" data-slot="or-problem-comments-list">
              {state.items.map((c) => (
                <li key={c.id} className="flex min-w-0 flex-col gap-1 rounded-md bg-card px-2.5 py-2" data-slot="or-problem-comment" data-id={c.id}>
                  <div className="flex min-w-0 flex-wrap items-center justify-between gap-x-2 gap-y-1">
                    <span className="min-w-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
                      <span className="font-medium text-foreground">{c.author_name || t('or.resp.unknownPerson')}</span>
                      {stampText(c.created_at) && <> · {stampText(c.created_at)}</>}
                    </span>
                    {c.can_delete === true && (
                      <Button type="button" size="icon-sm" variant="ghost" className="text-destructive pointer-coarse:size-10"
                        disabled={busy != null} aria-label={t('or.cmt.deleteLabel', c.author_name || '')}
                        data-slot="or-problem-comment-delete" onClick={() => remove(c)}>
                        {busy === c.id ? <Spinner /> : <Trash2 aria-hidden="true" />}
                      </Button>
                    )}
                  </div>
                  <p className="m-0 text-sm whitespace-pre-wrap [overflow-wrap:anywhere]">{c.body}</p>
                </li>
              ))}
            </ol>
          )}
          {state.status === 'ok' && state.canWrite && (
            <div className="flex min-w-0 flex-col gap-1.5" onKeyDown={onKeyDown}>
              <label htmlFor={`${uid}-draft`} className="sr-only">{t('or.cmt.placeholder')}</label>
              <Textarea id={`${uid}-draft`} value={draft} rows={2} maxLength={COMMENT_MAX} data-slot="or-problem-comment-input"
                placeholder={t('or.cmt.placeholder')} disabled={busy === 'add'} aria-invalid={draftErr ? 'true' : undefined}
                className="min-h-14 resize-y text-sm [overflow-wrap:anywhere]"
                onChange={(e) => { setDraft(e.target.value); if (draftErr) setDraftErr(null) }} />
              {draftErr && <p className="m-0 text-xs text-destructive" role="alert">{draftErr}</p>}
              <div className="flex min-w-0 flex-wrap items-center justify-between gap-2">
                <span className="text-xs text-muted-foreground">{t('or.cmt.hint')}</span>
                <Button type="button" size="sm" className={ACTION} disabled={busy === 'add' || !draft.trim()}
                  data-slot="or-problem-comment-send" aria-keyshortcuts="Control+Enter" onClick={add}>
                  {busy === 'add' ? <Spinner /> : <Send aria-hidden="true" />}{t('or.cmt.send')}
                </Button>
              </div>
            </div>
          )}
        </div>
      )}
    </div>
  )
}
