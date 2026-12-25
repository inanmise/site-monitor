import { lazy, memo, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react'
import { MessageSquarePlus, MessageSquareWarning, RefreshCw, Undo2 } from 'lucide-react'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import { useToast } from '../../ui/Toast.jsx'
import LazySection from '../../ui/LazySection.jsx'
import { Alert, AlertDescription, AlertTitle } from '@/components/shadcn/alert'
import { Button } from '@/components/shadcn/button'
import { isUnsureResult } from '../../../utils/unsureResult.js'
import { FieldAuthorsContext, ReviewNotesContext, ReviewToolsContext } from './reviewContext.js'
import {
  ORPHAN_SECTION, approvalFingerprint, draftCount, notesBySection, openSectionIds, reviewForbidden, reviewUnsupported,
  sectionAuthorKeys, sectionTitleOf,
} from './reviewModel.js'

const ReviewDialogs = lazy(() => import('./ReviewDialogs.jsx'))

/** Kayıttan sonra "son değiştiren" + notlar bu kadar bekleyip yeniden okunur (her tuşta değil; art arda kayıtlar birleşir). */
export const AUTHORS_RELOAD_DELAY_MS = 1500

/**
 * Karşılaştırma ve gözden geçirme (B, 2026-12-25) — rapor düzenleyicisinin "son değiştiren" ve PO bölüm notları
 * sağlayıcısı. Tüm durum ve okumalar burada; değerler üç bağlamla dağıtılır. Çocuk öğeler (bölümler) ReportEditor'da
 * kurulur: bu bileşenin kendi durumu değişince yalnız bağlamı okuyan küçük yapraklar (FieldAuthorLine,
 * SectionReviewSlot, ReportReviewTools) yeniden çizilir — yazarken hiçbir okuma ya da yeniden çizim yok.
 *
 * <p>Okumalar: yazarlar rapor açılınca, sonra her kayıttan (sürüm değişince) `AUTHORS_RELOAD_DELAY_MS` sonra; notlar
 * açılışta, onay süreci değişince (istek / karar / bayatlama) ve kayıttan sonra. Her okuma sıra numarası + iptal ile;
 * eski sunucu (404 / 405) → özellik çizilmez; erişim yok (403) → "yetkiniz yok" notu, okuma kapanmaz (sonraki tetikte
 * yeniden denenir); geçici hata → son bilinen durum kalır (notlarda küçük bir "okunamadı" bandı).
 */
export function ReportReviewProvider({ reportId, version, approval, detail, template, resolve, uiLang, readOnly,
  onChanged, openSection, children }) {
  const t = useT()
  const toast = useToast()
  const [authors, setAuthors] = useState(null)
  const [listing, setListing] = useState(null)
  const [notesState, setNotesState] = useState('loading')   // loading | ok | failed | off | forbidden
  const [busyId, setBusyId] = useState(null)
  const [dialog, setDialog] = useState(null)                // null | { kind: 'add', sectionId } | { kind: 'request' }
  const onChangedRef = useRef(onChanged)
  onChangedRef.current = onChanged
  const openSectionRef = useRef(openSection)
  openSectionRef.current = openSection
  const authorsSeq = useRef(0)
  const notesSeq = useRef(0)
  const authorsOff = useRef(false)
  const notesOff = useRef(false)
  const lastReport = useRef(null)
  const busyRef = useRef(false)

  const loadAuthors = useCallback(async (signal) => {
    if (authorsOff.current || reportId == null) return
    const seq = ++authorsSeq.current
    let res
    try { res = await api.techErrors.fieldAuthors(reportId, { signal }) } catch { return }
    if (seq !== authorsSeq.current || signal?.aborted) return
    if (res?.success && res.data && typeof res.data === 'object') {
      const keys = res.data.keys && typeof res.data.keys === 'object' ? res.data.keys : null
      setAuthors(keys ? res.data : null)
    } else if (reviewUnsupported(res)) {
      authorsOff.current = true
      setAuthors(null)
    } else if (reviewForbidden(res)) {
      setAuthors(null)                                       // kapanmaz: sonraki tetikte yeniden denenir
    }
    // geçici hata: son bilinen yazarlar kalır (yoksa hiçbir satır çizilmez)
  }, [reportId])

  const loadNotes = useCallback(async (signal) => {
    if (notesOff.current || reportId == null) return
    const seq = ++notesSeq.current
    let res
    try { res = await api.techErrors.reviewNotes(reportId, { signal }) } catch (e) {
      if (seq === notesSeq.current && !signal?.aborted) setNotesState('failed')
      return
    }
    if (seq !== notesSeq.current || signal?.aborted) return
    if (res?.success && res.data && typeof res.data === 'object') {
      setListing(res.data)
      setNotesState('ok')
    } else if (reviewUnsupported(res)) {
      notesOff.current = true
      setListing(null)
      setNotesState('off')
    } else if (reviewForbidden(res)) {
      setListing(null)                                       // kapanmaz: sonraki tetikte yeniden denenir
      setNotesState('forbidden')
    } else {
      setNotesState('failed')
    }
  }, [reportId])

  // Rapor değişince sıfırdan; aynı raporda sürüm değişince (kayıt) gecikmeli yeniden okuma
  useEffect(() => {
    const ctrl = new AbortController()
    let timer = null
    const prev = lastReport.current
    lastReport.current = { reportId, version }
    if (!prev || prev.reportId !== reportId) {
      authorsOff.current = false
      notesOff.current = false
      setAuthors(null)
      setListing(null)
      setNotesState('loading')
      loadAuthors(ctrl.signal)
      loadNotes(ctrl.signal)
    } else if (prev.version === version) {
      // Aynı rapor + aynı sürüm (StrictMode'un ikinci efekti ya da bağımlılık yenilendi): önceki okuma iptal edildi → hemen
      loadAuthors(ctrl.signal)
      loadNotes(ctrl.signal)
    } else {
      timer = setTimeout(() => { loadAuthors(ctrl.signal); loadNotes(ctrl.signal) }, AUTHORS_RELOAD_DELAY_MS)
    }
    return () => { if (timer) clearTimeout(timer); ctrl.abort() }
  }, [reportId, version, loadAuthors, loadNotes])

  // Onay süreci değişince (istek, karar, bayatlama) notlar hemen yeniden okunur
  const fp = approvalFingerprint(detail, approval)
  const firstFp = useRef(true)
  useEffect(() => {
    if (firstFp.current) { firstFp.current = false; return undefined }
    const ctrl = new AbortController()
    loadNotes(ctrl.signal)
    return () => ctrl.abort()
  }, [fp, loadNotes])

  const retryNotes = useCallback(() => {
    setNotesState('loading')
    loadNotes(undefined)
  }, [loadNotes])

  const applyListing = useCallback((data) => {
    if (!data || typeof data !== 'object') return
    notesSeq.current += 1                                    // devam eden eski bir okuma bu sonucu ezmesin
    const { changed: _c, note: _n, ...rest } = data
    setListing(rest)
    setNotesState('ok')
  }, [])

  const reloadAll = useCallback(() => {
    loadNotes(undefined)
    loadAuthors(undefined)
  }, [loadAuthors, loadNotes])

  const onResolve = useCallback(async (noteId) => {
    if (busyRef.current) return
    busyRef.current = true
    setBusyId(noteId)
    try {
      const res = await api.techErrors.resolveReviewNote(reportId, noteId)
      if (res?.success && res.data) {
        applyListing(res.data)
        toast.success(t(res.data.changed === false ? 'te.rev.alreadyResolved' : 'te.rev.resolvedToast'))
      } else if (isUnsureResult(res)) {
        toast.info(t('te.rev.unsure'), 8000)
        reloadAll()
      } else {
        toast.error(res?.error || t('te.rev.actionFailed'), { details: res?.errorInfo })
        reloadAll()
      }
    } catch (e) {
      if (isUnsureResult(e)) {
        toast.info(t('te.rev.unsure'), 8000)
        reloadAll()
      } else {
        toast.error(e?.message || t('te.rev.actionFailed'))
      }
    } finally {
      busyRef.current = false
      setBusyId(null)
    }
  }, [reportId, applyListing, reloadAll, toast, t])

  const onRemove = useCallback(async (noteId) => {
    if (busyRef.current) return
    busyRef.current = true
    setBusyId(noteId)
    try {
      const res = await api.techErrors.deleteReviewNote(reportId, noteId)
      if (res?.success && res.data) {
        applyListing(res.data)
        toast.success(t('te.rev.draftDeleted'))
      } else if (isUnsureResult(res)) {
        toast.info(t('te.rev.unsure'), 8000)
        reloadAll()
      } else {
        toast.error(res?.error || t('te.rev.actionFailed'), { details: res?.errorInfo })
        reloadAll()
      }
    } catch (e) {
      if (isUnsureResult(e)) {
        toast.info(t('te.rev.unsure'), 8000)
        reloadAll()
      } else {
        toast.error(e?.message || t('te.rev.actionFailed'))
      }
    } finally {
      busyRef.current = false
      setBusyId(null)
    }
  }, [reportId, applyListing, reloadAll, toast, t])

  const onAdd = useCallback((sectionId) => setDialog({ kind: 'add', sectionId: sectionId || null }), [])
  const onRequest = useCallback(() => setDialog({ kind: 'request' }), [])
  const onJump = useCallback((sid) => {
    openSectionRef.current?.(sid)
    // Bölüm açıldıktan sonra karta kaydır (bir sonraki karede — kart yeni açılmış olabilir)
    requestAnimationFrame(() => {
      const el = typeof document !== 'undefined' ? document.querySelector(`[data-slot="te-section-review"][data-section="${String(sid).replace(/["\\]/g, '\\$&')}"]`) : null
      if (el?.scrollIntoView) el.scrollIntoView({ block: 'start', behavior: 'smooth' })
    })
  }, [])

  const sectionKeys = useMemo(() => sectionAuthorKeys(template), [template])
  const authorsValue = useMemo(() => (authors?.keys ? { keys: authors.keys, uiLang, sectionKeys } : null),
    [authors, uiLang, sectionKeys])

  const notes = listing?.notes
  const bySection = useMemo(() => notesBySection(notes, template), [notes, template])
  const canResolve = !!listing?.can_resolve
  const canAdd = !!listing?.can_add
  const canRequest = !!listing?.can_request_changes
  const notesValue = useMemo(() => (listing ? {
    bySection, template, resolve, uiLang, canResolve, canAdd, readOnly: !!readOnly, busyId, onResolve, onRemove, onAdd,
  } : null), [listing, bySection, template, resolve, uiLang, canResolve, canAdd, readOnly, busyId, onResolve, onRemove, onAdd])

  const openIds = useMemo(() => openSectionIds(bySection, template), [bySection, template])
  const drafts = useMemo(() => draftCount(notes), [notes])
  const toolsValue = useMemo(() => ({
    state: notesState, openIds, bySection, drafts, canAdd, canRequest, template, resolve, uiLang,
    isApprover: !!listing?.is_approver, capped: !!listing?.capped,
    onAdd, onRequest, onJump, onRetry: retryNotes,
  }), [notesState, openIds, bySection, drafts, canAdd, canRequest, template, resolve, uiLang, listing, onAdd, onRequest,
    onJump, retryNotes])

  const closeDialog = useCallback(() => setDialog(null), [])
  const afterRequest = useCallback((data) => {
    if (data?.review) applyListing(data.review)
    onChangedRef.current?.()
  }, [applyListing])

  return (
    <FieldAuthorsContext.Provider value={authorsValue}>
      <ReviewNotesContext.Provider value={notesValue}>
        <ReviewToolsContext.Provider value={toolsValue}>
          {children}
          {dialog && (
            <LazySection sectionKey={`te-rev-${dialog.kind}`} fallback={false}>
              <ReviewDialogs kind={dialog.kind} reportId={reportId} sectionId={dialog.sectionId || null} template={template}
                resolve={resolve} maxNote={Number(listing?.max_note) || 1000} drafts={drafts} draftNotes={notes}
                onClose={closeDialog} onAdded={applyListing} onRequested={afterRequest} onReload={reloadAll}
                onChanged={() => onChangedRef.current?.()} />
            </LazySection>
          )}
        </ReviewToolsContext.Provider>
      </ReviewNotesContext.Provider>
    </FieldAuthorsContext.Provider>
  )
}

/**
 * Rapor düzeyi gözden geçirme araçları (B): PO'nun açık notları varsa özet bandı ("PO 3 bölümde değişiklik istedi" +
 * bölüme git düğmeleri); onaylayıcıya onay beklenirken "Bölüme not ekle" ve "Değişiklik iste". Sağlayıcı yoksa ya da
 * eski sunucuda hiçbir şey çizmez.
 */
export const ReportReviewTools = memo(function ReportReviewTools() {
  const t = useT()
  const ctx = useContext(ReviewToolsContext)
  if (!ctx || ctx.state === 'off') return null
  if (ctx.state === 'forbidden') {
    return (
      <div className="flex flex-col gap-3" data-slot="te-review-tools">
        <Alert variant="default" className="mb-0" data-slot="te-review-forbidden">
          <MessageSquareWarning aria-hidden="true" />
          <AlertTitle className="line-clamp-none [overflow-wrap:anywhere]">{t('te.rev.noPermission')}</AlertTitle>
        </Alert>
      </div>
    )
  }
  const { openIds, bySection, drafts, canAdd, canRequest, template, resolve, onAdd, onRequest, onJump } = ctx
  const orphan = bySection.get(ORPHAN_SECTION)?.open || []
  const sectionCount = openIds.filter((id) => id !== ORPHAN_SECTION).length + (orphan.length ? 1 : 0)
  const showTools = canAdd || canRequest
  if (!openIds.length && !showTools && ctx.state !== 'failed') return null
  return (
    <div className="flex flex-col gap-3" data-slot="te-review-tools">
      {ctx.state === 'failed' && (
        <Alert variant="default" className="mb-0" data-slot="te-review-failed">
          <MessageSquareWarning aria-hidden="true" />
          <AlertTitle className="line-clamp-none">{t('te.rev.loadFailed')}</AlertTitle>
          <AlertDescription>
            <Button type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" data-slot="te-review-retry"
              onClick={ctx.onRetry}>
              <RefreshCw aria-hidden="true" /> {t('te.retry')}
            </Button>
          </AlertDescription>
        </Alert>
      )}
      {openIds.length > 0 && (
        <Alert variant="warning" className="mb-0" data-slot="te-review-summary" data-count={sectionCount}>
          <MessageSquareWarning aria-hidden="true" />
          <AlertTitle className="line-clamp-none [overflow-wrap:anywhere]">
            {sectionCount === 1 ? t('te.rev.summary.one') : t('te.rev.summary', sectionCount)}
          </AlertTitle>
          <AlertDescription className="flex flex-col gap-2">
            <p className="m-0">{t('te.rev.summaryHint')}</p>
            <div className="flex flex-wrap gap-2">
              {openIds.filter((id) => id !== ORPHAN_SECTION).map((sid) => {
                const n = bySection.get(sid)?.open?.length || 0
                return (
                  <Button key={sid} type="button" size="sm" variant="outline"
                    className="h-auto min-h-8 whitespace-normal bg-background text-left [overflow-wrap:anywhere] pointer-coarse:min-h-10"
                    data-slot="te-review-jump" data-section={sid} onClick={() => onJump(sid)}>
                    {t('te.rev.jump', sectionTitleOf(template, sid, resolve) || sid, n)}
                  </Button>
                )
              })}
            </div>
            {orphan.length > 0 && (
              <ul className="m-0 flex list-disc flex-col gap-1 ps-5" data-slot="te-review-orphans">
                {orphan.map((n) => (
                  <li key={n.id} className="[overflow-wrap:anywhere]">
                    <span className="font-semibold">{t('te.rev.orphanLabel')}</span> {n.note}
                  </li>
                ))}
              </ul>
            )}
          </AlertDescription>
        </Alert>
      )}
      {showTools && (
        <div className="flex flex-col gap-2 rounded-xl border bg-card p-3 sm:p-4" data-slot="te-review-toolbar">
          <p className="m-0 text-sm text-muted-foreground">{t('te.rev.toolbarHint')}</p>
          {drafts > 0 && (
            <p className="m-0 text-sm" data-slot="te-review-draft-count">
              {drafts === 1 ? t('te.rev.draftsPending.one') : t('te.rev.draftsPending', drafts)}
            </p>
          )}
          <div className="flex flex-wrap gap-2">
            {canAdd && (
              <Button type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" data-slot="te-review-add"
                onClick={() => onAdd(null)}>
                <MessageSquarePlus aria-hidden="true" /> {t('te.rev.add')}
              </Button>
            )}
            {canRequest && (
              <Button type="button" size="sm" variant="destructive" className="pointer-coarse:min-h-10" data-slot="te-review-request"
                onClick={onRequest}>
                <Undo2 aria-hidden="true" /> {drafts > 0 ? t('te.rev.requestWithCount', drafts) : t('te.rev.request')}
              </Button>
            )}
          </div>
        </div>
      )}
    </div>
  )
})
