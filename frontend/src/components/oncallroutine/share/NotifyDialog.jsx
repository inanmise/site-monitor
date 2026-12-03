/**
 * Nöbet Rutinleri — "Kişiye bildir" penceresi (2026-12-02). Bir sorunu, görev notunu ya da günün notunu seçilen kişilere
 * push + e-posta ile iletir. Takımın etkin üyeleri işaret kutusuyla; hızlı çipler (nöbetçi, yöneticiler, görevin ilgili
 * kişileri) tek tıkla ekler; takım dışından etkin bir kullanıcı adla aranıp eklenebilir ("takım dışı" rozeti — yalnız
 * bildirim alır, rutin erişimi açılmaz). İsteğe bağlı kısa mesaj (≤ 500) ve takımın hazır kalıpları.
 *
 * Gönderim sonrası pencere alıcı başına sonucu gösterir (gönderildi / atlandı + neden, kanal başına). Sonucu belirsiz yanıtta
 * (ağ / zaman aşımı) körlemesine yeniden gönderilmez: "kartı yenileyip kontrol edin" denir. Ctrl/⌘+Enter gönderir.
 *
 * Props: `{ open, onClose, teamId, source: {kind, problemId?, itemId?, day?}, sourceLabel, taskId?, onSent(data) }`.
 */
import { useCallback, useEffect, useId, useMemo, useRef, useState } from 'react'
import { BellRing, Check, Mail, MailX, Search, Send, Users, X } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Checkbox } from '@/components/shadcn/checkbox'
import { InputGroup, InputGroupAddon, InputGroupInput } from '@/components/shadcn/input-group'
import { Skeleton } from '@/components/shadcn/skeleton'
import { Spinner } from '@/components/shadcn/spinner'
import { Textarea } from '@/components/shadcn/textarea'
import { cn } from '@/lib/utils'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import { serverFieldErrors } from '../../../utils/formErrors.js'
import { isUnsureResult } from '../../../utils/unsureResult.js'
import AlertBanner from '../../ui/AlertBanner.jsx'
import ModalShell from '../../ui/ModalShell.jsx'
import { PHONE_FULLSCREEN } from '../../ui/modalClasses.js'
import { codeOf, thrownResult } from '../routineModel.js'
import { serverText } from '../routineUi.jsx'
import {
  MAX_SHARE_RECIPIENTS, SEARCH_DEBOUNCE_MS, SHARE_MESSAGE_MAX, SHARES_PER_HOUR, addIds, chipGroups, hasId, isOldServer,
  reasonKey, searchable, selectedPeople, shareBody, shareSummary, toggleId,
} from './shareModel.js'

const ROW = 'flex min-h-9 min-w-0 cursor-pointer items-center gap-3 rounded-md px-2 py-1.5 hover:bg-muted/60 pointer-coarse:min-h-10'
/** Üye listesi bu kadar kişiyi geçince süzgeç kutusu çıkar. */
const MEMBER_FILTER_FROM = 8

function fold(s) {
  return String(s || '').toLocaleLowerCase('tr-TR').normalize('NFD').replace(/[̀-ͯ]/g, '')
}

export default function NotifyDialog({ open, onClose, teamId, source, sourceLabel, taskId = null, onSent = () => {} }) {
  const t = useT()
  const uid = useId()
  const [opts, setOpts] = useState({ state: 'idle', data: null, res: null })
  const [selected, setSelected] = useState([])
  const [message, setMessage] = useState('')
  const [filter, setFilter] = useState('')
  const [query, setQuery] = useState('')
  const [search, setSearch] = useState({ state: 'idle', items: [], truncated: false, res: null })
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(null)
  const [fieldErrors, setFieldErrors] = useState({})
  const [result, setResult] = useState(null)
  const [capNote, setCapNote] = useState(false)
  const optSeq = useRef(0)
  const searchSeq = useRef(0)
  const alive = useRef(true)
  const sendingRef = useRef(false)
  const pool = useRef(new Map())   // kimlik → kişi (seçili çiplerin adı arama sonucu değişse de kalsın)

  useEffect(() => {
    alive.current = true
    return () => { alive.current = false; optSeq.current += 1; searchSeq.current += 1 }
  }, [])

  // Açılışta sıfırla + seçenekleri oku (görev notu / görevli sorun: görevin ilgili kişileri de gelir)
  useEffect(() => {
    if (!open) return undefined
    setSelected([]); setMessage(''); setFilter(''); setQuery(''); setError(null); setFieldErrors({}); setResult(null)
    setCapNote(false); setSearch({ state: 'idle', items: [], truncated: false, res: null })
    pool.current = new Map()
    const my = ++optSeq.current
    const ac = typeof AbortController === 'function' ? new AbortController() : null
    setOpts({ state: 'loading', data: null, res: null })
    ;(async () => {
      let res
      try { res = await api.oncallRoutines.shareOptions(teamId, { taskId: taskId || undefined, signal: ac?.signal }) } catch (e) { res = thrownResult(e) }
      if (my !== optSeq.current || !alive.current || res === null) return
      if (res?.success && res.data && Array.isArray(res.data.people)) {
        for (const p of res.data.people) if (p?.user_id != null) pool.current.set(String(p.user_id), p)
        for (const g of chipGroups(res.data)) for (const p of g.people) if (!pool.current.has(String(p.user_id))) pool.current.set(String(p.user_id), p)
        setOpts({ state: 'ok', data: res.data, res: null })
      } else {
        setOpts({ state: isOldServer(res) ? 'old' : 'failed', data: null, res })
      }
    })()
    return () => { ac?.abort() }
  }, [open, teamId, taskId])

  // Takım dışı arama: yazma bitince (300 ms), en az 2 karakter; geç yanıt düşer
  useEffect(() => {
    if (!open) return undefined
    const q = query.trim()
    const my = ++searchSeq.current
    if (!searchable(q)) { setSearch({ state: 'idle', items: [], truncated: false, res: null }); return undefined }
    const ac = typeof AbortController === 'function' ? new AbortController() : null
    const tm = setTimeout(async () => {
      setSearch((s) => ({ ...s, state: 'loading' }))
      let res
      try { res = await api.oncallRoutines.shareSearch(teamId, q, { signal: ac?.signal }) } catch (e) { res = thrownResult(e) }
      if (my !== searchSeq.current || !alive.current || res === null) return
      if (res?.success && Array.isArray(res.data?.items)) {
        for (const p of res.data.items) if (p?.user_id != null) pool.current.set(String(p.user_id), { ...p, external: true })
        setSearch({ state: 'ok', items: res.data.items, truncated: res.data.truncated === true, res: null })
      } else {
        setSearch({ state: 'failed', items: [], truncated: false, res })
      }
    }, SEARCH_DEBOUNCE_MS)
    return () => { clearTimeout(tm); ac?.abort() }
  }, [open, query, teamId])

  const members = useMemo(() => (opts.data?.people || []).filter((p) => p?.user_id != null && p.is_me !== true), [opts.data])
  const memberIds = useMemo(() => new Set(members.map((p) => String(p.user_id))), [members])
  const shownMembers = useMemo(() => {
    const f = fold(filter.trim())
    return f ? members.filter((p) => fold(p.name).includes(f) || fold(p.username).includes(f)) : members
  }, [members, filter])
  const chips = useMemo(() => chipGroups(opts.data), [opts.data])
  const templates = useMemo(() => (Array.isArray(opts.data?.message_templates) ? opts.data.message_templates.filter((x) => typeof x === 'string' && x.trim()) : []), [opts.data])
  const chosen = useMemo(() => selectedPeople(selected, [...pool.current.values()]), [selected])
  const used = Number.isFinite(Number(opts.data?.sent_last_hour)) ? Number(opts.data.sent_last_hour) : null
  const pushOff = opts.data?.push_enabled === false

  const toggle = useCallback((id) => {
    const next = toggleId(selected, id)
    setCapNote(next === selected && !hasId(selected, id))
    setSelected(next)
    setFieldErrors((f) => (f.user_ids ? { ...f, user_ids: null } : f))
  }, [selected])

  const addGroup = useCallback((ids) => {
    const r = addIds(selected, ids)
    setCapNote(r.dropped > 0)
    setSelected(r.list)
    setFieldErrors((f) => (f.user_ids ? { ...f, user_ids: null } : f))
  }, [selected])

  const send = useCallback(async () => {
    if (sendingRef.current || !selected.length) return
    const msg = message.trim()
    if (msg.length > SHARE_MESSAGE_MAX) {
      setFieldErrors({ message: t('or.share.messageTooLong', SHARE_MESSAGE_MAX) })
      return
    }
    sendingRef.current = true
    setBusy(true); setError(null); setFieldErrors({})
    let res
    try { res = await api.oncallRoutines.share(teamId, shareBody(source, selected, msg)) } catch (e) { res = thrownResult(e) } finally {
      sendingRef.current = false
      if (alive.current) setBusy(false)
    }
    if (!alive.current) return
    if (res === null) return
    if (res?.success) {
      const sum = shareSummary(res.data)
      setResult(sum || { sent: 0, skipped: 0, rows: [] })
      onSent(res.data)
      return
    }
    const fields = serverFieldErrors(res)
    if (fields && (fields.user_ids || fields.message)) { setFieldErrors(fields); return }
    if (isUnsureResult(res)) { setError({ text: t('or.share.unsure'), res }); return }
    setError({ text: serverText(res, t, 'or.share.sendFailed'), res, code: codeOf(res) })
  }, [message, onSent, selected, source, t, teamId])

  const onKeyDown = (e) => {
    if (e.isComposing || e.keyCode === 229) return
    if (e.key === 'Enter' && (e.ctrlKey || e.metaKey) && !result) { e.preventDefault(); send() }
  }

  const canSend = opts.state === 'ok' && selected.length > 0 && !busy && !result
  const title = result ? t('or.share.resultTitle') : t('or.share.title')

  return (
    <ModalShell open={open} onClose={busy ? () => {} : onClose} busy={busy} size="md" icon={BellRing} scrollBody
      title={title} className={PHONE_FULLSCREEN}
      footer={(
        <div className="flex flex-wrap items-center justify-end gap-2">
          {result ? (
            <Button type="button" onClick={onClose} data-slot="or-share-done" className="pointer-coarse:min-h-10">{t('or.share.close')}</Button>
          ) : (
            <>
              <Button type="button" variant="ghost" onClick={onClose} disabled={busy} className="pointer-coarse:min-h-10">{t('or.cancel')}</Button>
              <Button type="button" onClick={send} disabled={!canSend} data-slot="or-share-send" aria-keyshortcuts="Control+Enter"
                className="pointer-coarse:min-h-10">
                {busy ? <Spinner /> : <Send aria-hidden="true" />}{t('or.share.send', selected.length)}
              </Button>
            </>
          )}
        </div>
      )}>
      <div data-slot="or-share-dialog" data-state={result ? 'done' : opts.state} className="flex min-w-0 flex-col gap-4" onKeyDown={onKeyDown}>
        {sourceLabel && (
          <p className="m-0 rounded-lg bg-muted/50 px-3 py-2 text-sm [overflow-wrap:anywhere]" data-slot="or-share-source">
            <span className="text-xs text-muted-foreground">{t(`or.share.src.${source?.kind || 'PROBLEM'}`)}: </span>{sourceLabel}
          </p>
        )}

        {result ? <ShareResult result={result} /> : (
          <>
            {opts.state === 'loading' && (
              <div className="flex flex-col gap-2" aria-busy="true" data-slot="or-share-loading">
                <Skeleton className="h-9 w-full" /><Skeleton className="h-24 w-full" />
              </div>
            )}
            {opts.state === 'old' && (
              <div data-slot="or-share-unsupported"><AlertBanner tone="info" className="mb-0">{t('or.share.unsupported')}</AlertBanner></div>
            )}
            {opts.state === 'failed' && (
              <div data-slot="or-share-options-failed">
                <AlertBanner tone="danger" role="alert" className="mb-0" details={opts.res}>
                  {serverText(opts.res, t, 'or.share.optionsFailed')}
                </AlertBanner>
              </div>
            )}

            {opts.state === 'ok' && (
              <>
                {chips.length > 0 && (
                  <div className="flex min-w-0 flex-wrap gap-2" data-slot="or-share-chips" role="group" aria-label={t('or.share.quickAdd')}>
                    {chips.map((g) => (
                      <Button key={g.key} type="button" size="sm" variant="outline" data-slot="or-share-chip" data-chip={g.key}
                        className="h-auto min-h-8 max-w-full whitespace-normal text-left pointer-coarse:min-h-10"
                        onClick={() => addGroup(g.ids)}>
                        <Users aria-hidden="true" />
                        <span className="min-w-0 [overflow-wrap:anywhere]">
                          {g.key === 'oncall' ? t('or.share.chipOncall', g.people[0]?.name || t('or.resp.unknownPerson'))
                            : g.key === 'managers' ? t('or.share.chipManagers', g.people.length)
                              : t('or.share.chipContacts', g.people.length)}
                        </span>
                      </Button>
                    ))}
                  </div>
                )}

                <section className="flex min-w-0 flex-col gap-2" aria-labelledby={`${uid}-members`}>
                  <h3 id={`${uid}-members`} className="m-0 text-sm font-semibold">{t('or.share.members')}</h3>
                  {members.length > MEMBER_FILTER_FROM && (
                    <InputGroup>
                      <InputGroupAddon><Search aria-hidden="true" /></InputGroupAddon>
                      <InputGroupInput value={filter} onChange={(e) => setFilter(e.target.value)} data-slot="or-share-member-filter"
                        placeholder={t('or.share.filterPlaceholder')} aria-label={t('or.share.filterPlaceholder')} />
                    </InputGroup>
                  )}
                  {members.length === 0 ? (
                    <p className="m-0 text-sm text-muted-foreground" data-slot="or-share-no-members">{t('or.share.noMembers')}</p>
                  ) : (
                    <ul className="m-0 flex max-h-56 list-none flex-col gap-0.5 overflow-y-auto rounded-lg border p-1" data-slot="or-share-members">
                      {shownMembers.map((p) => {
                        const id = `${uid}-m-${p.user_id}`
                        const checked = hasId(selected, p.user_id)
                        return (
                          <li key={String(p.user_id)} className="min-w-0">
                            <label htmlFor={id} className={ROW} data-slot="or-share-member">
                              <Checkbox id={id} checked={checked} onCheckedChange={() => toggle(p.user_id)} />
                              <span className="min-w-0 text-sm [overflow-wrap:anywhere]">{p.name || p.username}</span>
                            </label>
                          </li>
                        )
                      })}
                      {shownMembers.length === 0 && (
                        <li className="px-2 py-1.5 text-sm text-muted-foreground">{t('or.share.filterEmpty')}</li>
                      )}
                    </ul>
                  )}
                </section>

                <section className="flex min-w-0 flex-col gap-2" aria-labelledby={`${uid}-ext`}>
                  <h3 id={`${uid}-ext`} className="m-0 text-sm font-semibold">{t('or.share.external')}</h3>
                  <InputGroup>
                    <InputGroupAddon><Search aria-hidden="true" /></InputGroupAddon>
                    <InputGroupInput value={query} onChange={(e) => setQuery(e.target.value)} data-slot="or-share-search"
                      placeholder={t('or.share.searchPlaceholder')} aria-label={t('or.share.searchPlaceholder')} maxLength={100}
                      aria-describedby={`${uid}-ext-hint`} />
                  </InputGroup>
                  <p id={`${uid}-ext-hint`} className="m-0 text-xs text-muted-foreground">{t('or.share.externalHint')}</p>
                  {search.state === 'loading' && <p className="m-0 flex items-center gap-2 text-xs text-muted-foreground"><Spinner />{t('or.share.searching')}</p>}
                  {search.state === 'failed' && (
                    <p className="m-0 text-xs text-destructive" role="alert" data-slot="or-share-search-failed">
                      {serverText(search.res, t, 'or.share.searchFailed')}
                    </p>
                  )}
                  {search.state === 'ok' && (
                    search.items.length === 0 ? (
                      <p className="m-0 text-xs text-muted-foreground" data-slot="or-share-search-empty">{t('or.share.searchEmpty')}</p>
                    ) : (
                      <ul className="m-0 flex list-none flex-col gap-0.5 rounded-lg border p-1" data-slot="or-share-search-results">
                        {search.items.map((p) => {
                          const member = memberIds.has(String(p.user_id))
                          const checked = hasId(selected, p.user_id)
                          return (
                            <li key={String(p.user_id)} className="min-w-0">
                              <Button type="button" variant="ghost" data-slot="or-share-search-hit" aria-pressed={checked}
                                className="h-auto min-h-9 w-full justify-start gap-2 whitespace-normal px-2 py-1.5 text-left pointer-coarse:min-h-10"
                                onClick={() => toggle(p.user_id)}>
                                {checked ? <Check aria-hidden="true" /> : <span aria-hidden="true" className="size-4" />}
                                <span className="flex min-w-0 flex-col">
                                  <span className="text-sm [overflow-wrap:anywhere]">{p.name}</span>
                                  {p.team_name && <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{p.team_name}</span>}
                                </span>
                                {!member && <ExternalBadge className="ml-auto" />}
                              </Button>
                            </li>
                          )
                        })}
                        {search.truncated && <li className="px-2 py-1 text-xs text-muted-foreground">{t('or.share.searchTruncated')}</li>}
                      </ul>
                    )
                  )}
                </section>

                <section className="flex min-w-0 flex-col gap-2" aria-labelledby={`${uid}-sel`} data-slot="or-share-selected">
                  <h3 id={`${uid}-sel`} className="m-0 flex items-center gap-2 text-sm font-semibold">
                    {t('or.share.selected')}
                    <Badge variant={selected.length ? 'secondary' : 'outline'} className="rounded-md tabular-nums" data-slot="or-share-count">
                      {selected.length}/{MAX_SHARE_RECIPIENTS}
                    </Badge>
                  </h3>
                  {chosen.length === 0 ? (
                    <p className="m-0 text-xs text-muted-foreground">{t('or.share.noneSelected')}</p>
                  ) : (
                    <ul className="m-0 flex list-none flex-wrap gap-1.5 p-0">
                      {chosen.map((p) => (
                        <li key={String(p.id)} className="max-w-full">
                          <span className="inline-flex max-w-full items-center gap-1 rounded-md border bg-muted/40 py-0.5 pr-0.5 pl-2 text-sm" data-slot="or-share-selected-person">
                            <span className="min-w-0 [overflow-wrap:anywhere]">{p.name || t('or.resp.unknownPerson')}</span>
                            {(p.external || (!memberIds.has(String(p.id)))) && <ExternalBadge />}
                            <Button type="button" size="icon-sm" variant="ghost" className="size-7 pointer-coarse:size-10"
                              aria-label={t('or.share.remove', p.name || '')} onClick={() => toggle(p.id)}>
                              <X aria-hidden="true" />
                            </Button>
                          </span>
                        </li>
                      ))}
                    </ul>
                  )}
                  {capNote && <p className="m-0 text-xs text-amber-700 dark:text-amber-400" role="status" data-slot="or-share-cap">{t('or.share.capReached', MAX_SHARE_RECIPIENTS)}</p>}
                  {fieldErrors.user_ids && <p className="m-0 text-xs text-destructive" role="alert">{fieldErrors.user_ids}</p>}
                </section>

                <section className="flex min-w-0 flex-col gap-1.5">
                  <label htmlFor={`${uid}-msg`} className="text-sm font-medium">{t('or.share.message')}</label>
                  {templates.length > 0 && (
                    <div className="flex min-w-0 flex-wrap gap-1.5" role="group" aria-label={t('or.share.templates')} data-slot="or-share-templates">
                      {templates.map((tpl, i) => (
                        <Button key={i} type="button" size="sm" variant="secondary" data-slot="or-share-template"
                          className="h-auto min-h-7 max-w-full whitespace-normal text-left text-xs pointer-coarse:min-h-10"
                          onClick={() => setMessage(tpl.slice(0, SHARE_MESSAGE_MAX))}>
                          <span className="min-w-0 [overflow-wrap:anywhere]">{tpl}</span>
                        </Button>
                      ))}
                    </div>
                  )}
                  <Textarea id={`${uid}-msg`} value={message} rows={3} maxLength={SHARE_MESSAGE_MAX} data-slot="or-share-message"
                    aria-invalid={fieldErrors.message ? 'true' : undefined} aria-describedby={`${uid}-msg-hint`}
                    placeholder={t('or.share.messagePlaceholder')} className="text-sm [overflow-wrap:anywhere]"
                    onChange={(e) => { setMessage(e.target.value); if (fieldErrors.message) setFieldErrors((f) => ({ ...f, message: null })) }} />
                  <p id={`${uid}-msg-hint`} className="m-0 flex flex-wrap justify-between gap-2 text-xs text-muted-foreground">
                    <span>{t('or.share.messageHint')}</span>
                    <span className="tabular-nums">{message.length}/{SHARE_MESSAGE_MAX}</span>
                  </p>
                  {fieldErrors.message && <p className="m-0 text-xs text-destructive" role="alert">{fieldErrors.message}</p>}
                </section>

                <p className="m-0 flex items-start gap-2 rounded-lg bg-muted/50 px-3 py-2 text-xs text-muted-foreground" data-slot="or-share-notice">
                  <Mail aria-hidden="true" className="mt-px size-3.5 shrink-0" />
                  <span>
                    {pushOff ? t('or.share.channelsMailOnly') : t('or.share.channels')}
                    {' '}{used != null ? t('or.share.hourUsage', used, SHARES_PER_HOUR) : t('or.share.hourLimit', SHARES_PER_HOUR)}
                  </span>
                </p>
              </>
            )}

            {error && (
              <div data-slot="or-share-error" data-code={error.code || undefined}>
                <AlertBanner tone={error.code === 'RATE_LIMITED' ? 'warning' : 'danger'} role="alert" className="mb-0" details={error.res}>
                  {error.text}
                </AlertBanner>
              </div>
            )}
          </>
        )}
      </div>
    </ModalShell>
  )
}

/** "Takım dışı" rozeti — yalnız bildirim alır, rutin erişimi açılmaz. */
export function ExternalBadge({ className }) {
  const t = useT()
  return (
    <Badge variant="outline" data-slot="or-share-external" className={cn('shrink-0 rounded-md text-[11px]', className)}
      title={t('or.share.externalTitle')}>
      {t('or.share.externalBadge')}
    </Badge>
  )
}

/** Gönderim sonucu: alıcı başına satır (gönderildi / atlandı + neden; kanal durumu). */
function ShareResult({ result }) {
  const t = useT()
  return (
    <div className="flex min-w-0 flex-col gap-3" data-slot="or-share-result" data-sent={result.sent} data-skipped={result.skipped}>
      <AlertBanner tone={result.sent > 0 ? 'success' : 'warning'} className="mb-0" role="status">
        {result.sent > 0
          ? (result.skipped > 0 ? t('or.share.resultMixed', result.sent, result.skipped) : t('or.share.resultSent', result.sent))
          : t('or.share.resultNone', result.skipped)}
      </AlertBanner>
      {result.rows.length > 0 && (
        <ul className="m-0 flex list-none flex-col divide-y rounded-lg border p-0" data-slot="or-share-result-rows">
          {result.rows.map((r) => (
            <li key={r.key} className="flex min-w-0 flex-col gap-1 px-3 py-2" data-slot="or-share-result-row" data-skipped={r.skipped || undefined}>
              <span className="flex min-w-0 flex-wrap items-center gap-1.5 text-sm font-medium">
                <span className="min-w-0 [overflow-wrap:anywhere]">{r.name || t('or.resp.unknownPerson')}</span>
                {r.external && <ExternalBadge />}
              </span>
              {r.skipped ? (
                <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="or-share-result-skip">
                  {t('or.share.skippedBecause', t(reasonKey(r.skipped)))}
                </span>
              ) : (
                <span className="flex min-w-0 flex-wrap gap-x-3 gap-y-1 text-xs text-muted-foreground">
                  <ChannelState icon={r.mail === 'queued' ? Mail : MailX} ok={r.mail === 'queued'}
                    label={r.mail === 'queued' ? t('or.share.mailQueued') : t('or.share.mailSkipped', t(reasonKey(r.mailReason)))} />
                  <ChannelState icon={BellRing} ok={r.push === 'queued'}
                    label={r.push === 'queued' ? t('or.share.pushQueued') : t('or.share.pushSkipped', t(reasonKey(r.pushReason)))} />
                </span>
              )}
            </li>
          ))}
        </ul>
      )}
    </div>
  )
}

function ChannelState({ icon: Icon, ok, label }) {
  return (
    <span className={cn('inline-flex min-w-0 items-start gap-1', !ok && 'text-amber-700 dark:text-amber-400')}>
      <Icon aria-hidden="true" className="mt-px size-3.5 shrink-0" />
      <span className="min-w-0 [overflow-wrap:anywhere]">{label}</span>
    </span>
  )
}
