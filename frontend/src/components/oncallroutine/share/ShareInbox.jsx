/**
 * "Bana iletilenler" paneli (Kişiye bildir Z3, 2026-12-02). Bana elle bildirilen sorun / notlar ve bana yapılan sorumlu
 * atamaları (son 30 gün); "Görülmeyenler" / "Tümü" seçimi. "Gördüm" bir satırı, "Tümünü gördüm" görülmeyenlerin hepsini
 * işaretler; "Aç" ilgili takım / gün / soruna gider (açılan satır görüldü sayılır). Okunamazsa hata + yeniden dene — asla
 * "iletilen yok" denmez. Takımın rutinini artık göremeyen kişide "Aç" çizilmez (bilgi yine okunur).
 *
 * Props: `{ open, onClose, onOpenItem(item) }`.
 */
import { useCallback, useEffect, useRef, useState } from 'react'
import { CheckCheck, Eye, Inbox, RefreshCw, SquareArrowOutUpRight } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Sheet, SheetContent, SheetDescription, SheetHeader, SheetTitle } from '@/components/shadcn/sheet'
import { Skeleton } from '@/components/shadcn/skeleton'
import { Spinner } from '@/components/shadcn/spinner'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import AlertBanner from '../../ui/AlertBanner.jsx'
import SegmentedControl from '../../ui/SegmentedControl.jsx'
import { useToast } from '../../ui/Toast.jsx'
import { SeverityBadge } from '../ProblemCard.jsx'
import { shortDate, thrownResult } from '../routineModel.js'
import { serverText } from '../routineUi.jsx'
import { refreshRoutineBadge } from '../useRoutineBadge.js'
import { ExternalBadge } from './NotifyDialog.jsx'
import { isOldServer, stampText } from './shareModel.js'

/** "Tümünü gördüm" tek istekte en çok bu kadar satır işaretler (sunucu sınırı 500). */
const SEEN_BATCH = 500

export default function ShareInbox({ open, onClose, onOpenItem = () => {} }) {
  const t = useT()
  const toast = useToast()
  const [status, setStatus] = useState('unseen')
  const [state, setState] = useState({ phase: 'idle', items: [], truncated: false, windowDays: 30, res: null })
  const [busy, setBusy] = useState(null)   // satır kimliği | 'all'
  const seq = useRef(0)
  const alive = useRef(true)
  const listStatus = useRef(null)   // ekrandaki satırların ait olduğu süzgeç

  useEffect(() => {
    alive.current = true
    return () => { alive.current = false; seq.current += 1 }
  }, [])

  const load = useCallback(async (st) => {
    const my = ++seq.current
    // Süzgeç değişti: önceki süzgecin satırları yenisinin altında görünmez (okuma başarısız olursa da) — 2026-12-10
    const other = listStatus.current !== st
    listStatus.current = st
    setState((s) => ({ ...s, phase: 'loading', res: null, ...(other ? { items: [], truncated: false } : {}) }))
    let res
    try { res = await api.oncallRoutines.inbox({ status: st === 'unseen' ? 'unseen' : undefined }) } catch (e) { res = thrownResult(e) }
    if (my !== seq.current || !alive.current || res === null) return
    if (res?.success && Array.isArray(res.data?.items)) {
      setState({ phase: 'ok', items: res.data.items, truncated: res.data.truncated === true,
        windowDays: Number(res.data.window_days) || 30, res: null })
    } else {
      setState((s) => ({ ...s, phase: isOldServer(res) ? 'old' : 'failed', res }))
    }
  }, [])

  useEffect(() => { if (open) load(status) }, [open, status, load])

  async function markSeen(ids, key) {
    if (!ids.length || busy) return
    setBusy(key)
    let res
    try { res = await api.oncallRoutines.markSeen({ ids: ids.slice(0, SEEN_BATCH) }) } catch (e) { res = thrownResult(e) }
    if (!alive.current) return
    setBusy(null)
    if (res === null) return
    if (res?.success) {
      const set = new Set(ids.map(String))
      const now = new Date().toISOString()
      setState((s) => ({
        ...s,
        items: status === 'unseen' ? s.items.filter((x) => !set.has(String(x.id)))
          : s.items.map((x) => (set.has(String(x.id)) && !x.seen_at ? { ...x, seen_at: now } : x)),
      }))
      refreshRoutineBadge({ immediate: true })
      return
    }
    toast.error(serverText(res, t, 'or.inbox.seenFailed'), { details: res })
  }

  function open1(item) {
    if (!item.seen_at) markSeen([item.id], item.id)
    onOpenItem(item)
  }

  const unseenIds = state.items.filter((x) => !x.seen_at).map((x) => x.id)

  return (
    <Sheet open={open} onOpenChange={(v) => { if (!v) onClose() }}>
      <SheetContent side="right" className="w-full gap-0 sm:max-w-md">
        <SheetHeader className="border-b">
          <SheetTitle>{t('or.inbox.title')}</SheetTitle>
          <SheetDescription>{t('or.inbox.description', state.windowDays)}</SheetDescription>
          <div className="flex min-w-0 flex-wrap items-center justify-between gap-2 pt-1">
            <SegmentedControl value={status} onChange={setStatus} ariaLabel={t('or.inbox.filter')} itemClassName="pointer-coarse:h-10"
              options={[{ value: 'unseen', label: t('or.inbox.unseen') }, { value: 'all', label: t('or.inbox.all') }]} />
            {unseenIds.length > 0 && (
              <Button type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" disabled={busy != null}
                data-slot="or-inbox-seen-all" onClick={() => markSeen(unseenIds, 'all')}>
                {busy === 'all' ? <Spinner /> : <CheckCheck aria-hidden="true" />}{t('or.inbox.seenAll')}
              </Button>
            )}
          </div>
        </SheetHeader>
        <div className="flex-1 overflow-y-auto px-4 py-3" data-slot="or-inbox-body" data-phase={state.phase}>
          {state.phase === 'loading' && state.items.length === 0 && (
            <div className="flex flex-col gap-2" aria-busy="true"><Skeleton className="h-20 w-full" /><Skeleton className="h-20 w-full" /></div>
          )}
          {state.phase === 'old' && <p className="m-0 text-sm text-muted-foreground" data-slot="or-inbox-old">{t('or.inbox.unsupported')}</p>}
          {state.phase === 'failed' && (
            <div data-slot="or-inbox-failed">
              <AlertBanner tone="danger" role="alert" className="mb-0" details={state.res}
                actions={(
                  <Button type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" onClick={() => load(status)}>
                    <RefreshCw aria-hidden="true" />{t('or.retry')}
                  </Button>
                )}>
                {serverText(state.res, t, 'or.inbox.loadFailed')}
              </AlertBanner>
            </div>
          )}
          {state.phase === 'ok' && state.items.length === 0 && (
            <div className="flex flex-col items-center gap-2 py-8 text-center" data-slot="or-inbox-empty">
              <Inbox aria-hidden="true" className="size-6 text-muted-foreground" />
              <p className="m-0 text-sm text-muted-foreground">{status === 'unseen' ? t('or.inbox.emptyUnseen') : t('or.inbox.emptyAll')}</p>
            </div>
          )}
          {state.items.length > 0 && (
            <ul className="m-0 flex list-none flex-col gap-2 p-0">
              {state.items.map((it) => (
                <li key={it.id} className="flex min-w-0 flex-col gap-1.5 rounded-lg border bg-card p-3" data-slot="or-inbox-item"
                  data-id={it.id} data-kind={it.kind} data-seen={it.seen_at ? 'true' : 'false'}>
                  <div className="flex min-w-0 flex-wrap items-center gap-1.5">
                    <Badge variant={it.kind === 'ASSIGN' ? 'secondary' : 'outline'} className="rounded-md">
                      {it.kind === 'ASSIGN' ? t('or.inbox.kindAssign') : t(`or.share.src.${it.source || 'PROBLEM'}`)}
                    </Badge>
                    {it.severity && <SeverityBadge severity={it.severity} />}
                    {!it.seen_at && <Badge className="rounded-md" data-slot="or-inbox-new">{t('or.inbox.new')}</Badge>}
                    {it.external && <ExternalBadge />}
                  </div>
                  {it.title && <p className="m-0 text-sm font-medium [overflow-wrap:anywhere]">{it.title}</p>}
                  <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
                    {t('or.inbox.from', it.sender_name || t('or.ev.system'), it.team_name || '—')}
                    {stampText(it.created_at) && <> · {stampText(it.created_at)}</>}
                    {it.day && <> · {t('or.inbox.day', shortDate(it.day, true))}</>}
                  </p>
                  {it.message && (
                    <p className="m-0 rounded-md bg-muted/50 px-2.5 py-1.5 text-sm whitespace-pre-wrap [overflow-wrap:anywhere]" data-slot="or-inbox-message">
                      {it.message}
                    </p>
                  )}
                  {it.excerpt && <p className="m-0 text-sm whitespace-pre-wrap text-muted-foreground [overflow-wrap:anywhere]">{it.excerpt}</p>}
                  <div className="flex min-w-0 flex-wrap items-center gap-2">
                    {it.can_open !== false && (
                      <Button type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" data-slot="or-inbox-open"
                        onClick={() => open1(it)}>
                        <SquareArrowOutUpRight aria-hidden="true" />{t('or.inbox.open')}
                      </Button>
                    )}
                    {!it.seen_at ? (
                      <Button type="button" size="sm" variant="ghost" className="pointer-coarse:min-h-10" disabled={busy != null}
                        data-slot="or-inbox-seen" onClick={() => markSeen([it.id], it.id)}>
                        {busy === it.id ? <Spinner /> : <Eye aria-hidden="true" />}{t('or.inbox.seen')}
                      </Button>
                    ) : (
                      <span className="text-xs text-muted-foreground">{t('or.inbox.seenAt', stampText(it.seen_at))}</span>
                    )}
                  </div>
                </li>
              ))}
            </ul>
          )}
          {state.truncated && <p className="mt-2 mb-0 text-xs text-muted-foreground" data-slot="or-inbox-truncated">{t('or.inbox.truncated')}</p>}
        </div>
      </SheetContent>
    </Sheet>
  )
}
