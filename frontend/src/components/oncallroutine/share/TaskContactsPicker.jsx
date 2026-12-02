/**
 * Şablon görevinin "İlgili kişiler"i (Kişiye bildir Z2, 2026-12-02). Bu görevle ilgili not / sorun bildirilirken pencerede
 * tek tıkla eklenen kişiler (ör. veritabanı ekibinden biri). Takım üyelerinden seçilir ya da adla aranır (takım dışı etkin
 * kullanıcı). En çok 10 kişi. Silinmiş kişi "silinmiş hesap", pasif kişi "pasif" diye görünür (bildirim almaz).
 *
 * Props: `{ teamId, value: kimlikler, known: Map(kimlik → kişi), locked, error, onChange(kimlikler) }`.
 */
import { useEffect, useId, useMemo, useRef, useState } from 'react'
import { Plus, Search, UserPlus, X } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { InputGroup, InputGroupAddon, InputGroupInput } from '@/components/shadcn/input-group'
import { Spinner } from '@/components/shadcn/spinner'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import SearchableSelect from '../../ui/SearchableSelect.jsx'
import { thrownResult } from '../routineModel.js'
import { serverText } from '../routineUi.jsx'
import { TASK_CONTACTS_MAX } from '../templateEditorModel.js'
import { ExternalBadge } from './NotifyDialog.jsx'
import { SEARCH_DEBOUNCE_MS, hasId, searchable, toggleId } from './shareModel.js'

export default function TaskContactsPicker({ teamId, value = [], known = null, locked = false, error = null, onChange = () => {} }) {
  const t = useT()
  const uid = useId()
  const [adding, setAdding] = useState(false)
  const [members, setMembers] = useState({ state: 'idle', items: [], res: null })
  const [pick, setPick] = useState('')
  const [query, setQuery] = useState('')
  const [hits, setHits] = useState({ state: 'idle', items: [], res: null })
  const pool = useRef(new Map())
  const searchSeq = useRef(0)
  const alive = useRef(true)

  useEffect(() => {
    alive.current = true
    return () => { alive.current = false; searchSeq.current += 1 }
  }, [])

  const memberIds = useMemo(() => new Set(members.items.map((p) => String(p.user_id))), [members.items])

  async function loadMembers() {
    setMembers({ state: 'loading', items: [], res: null })
    let res
    try { res = await api.oncallRoutines.people(teamId) } catch (e) { res = thrownResult(e) }
    if (!alive.current || res === null) return
    const items = Array.isArray(res?.data) ? res.data : Array.isArray(res?.data?.items) ? res.data.items : null
    if (res?.success && items) {
      for (const p of items) if (p?.user_id != null) pool.current.set(String(p.user_id), p)
      setMembers({ state: 'ok', items, res: null })
    } else setMembers({ state: 'failed', items: [], res })
  }

  useEffect(() => {
    if (!adding) return undefined
    const q = query.trim()
    const my = ++searchSeq.current
    if (!searchable(q)) { setHits({ state: 'idle', items: [], res: null }); return undefined }
    const ac = typeof AbortController === 'function' ? new AbortController() : null
    const tm = setTimeout(async () => {
      setHits((h) => ({ ...h, state: 'loading' }))
      let res
      try { res = await api.oncallRoutines.shareSearch(teamId, q, { signal: ac?.signal }) } catch (e) { res = thrownResult(e) }
      if (my !== searchSeq.current || !alive.current || res === null) return
      if (res?.success && Array.isArray(res.data?.items)) {
        for (const p of res.data.items) if (p?.user_id != null) pool.current.set(String(p.user_id), p)
        setHits({ state: 'ok', items: res.data.items, res: null })
      } else setHits({ state: 'failed', items: [], res })
    }, SEARCH_DEBOUNCE_MS)
    return () => { clearTimeout(tm); ac?.abort() }
  }, [adding, query, teamId])

  function open() {
    setAdding(true)
    setPick('')
    setQuery('')
    if (members.state !== 'ok' && members.state !== 'loading') loadMembers()
  }

  function add(id) {
    if (id == null || id === '' || hasId(value, id)) return
    const next = toggleId(value, id, TASK_CONTACTS_MAX)
    if (next !== value) onChange(next)
    setPick('')
  }

  function personOf(id) {
    const k = String(id)
    return pool.current.get(k) || (known && known.get ? known.get(k) : null) || null
  }

  const full = value.length >= TASK_CONTACTS_MAX
  const options = members.items.filter((p) => p?.user_id != null && !hasId(value, p.user_id))
    .map((p) => ({ value: String(p.user_id), label: p.name || p.username }))

  return (
    <div data-slot="or-tpl-contacts" className="flex flex-col gap-2 @lg:col-span-2">
      <div className="flex items-center justify-between gap-2">
        <span className="text-sm font-semibold" id={`${uid}-lbl`}>{t('or.tpl.contacts')}</span>
        <span className="text-xs tabular-nums text-muted-foreground">{t('or.tpl.countOf', value.length, TASK_CONTACTS_MAX)}</span>
      </div>
      <p className="m-0 text-xs text-muted-foreground">{t('or.tpl.contactsHint')}</p>
      {value.length > 0 ? (
        <ul className="m-0 flex list-none flex-wrap gap-1.5 p-0" aria-labelledby={`${uid}-lbl`}>
          {value.map((id) => {
            const p = personOf(id)
            const deleted = p?.deleted === true
            const passive = !deleted && p?.active === false
            return (
              <li key={String(id)} className="max-w-full">
                <span className="inline-flex max-w-full items-center gap-1 rounded-md border bg-muted/40 py-0.5 pr-0.5 pl-2 text-sm" data-slot="or-tpl-contact">
                  <span className="min-w-0 [overflow-wrap:anywhere]">{deleted ? t('or.assign.deleted') : (p?.name || t('or.resp.unknownPerson'))}</span>
                  {passive && <Badge variant="outline" className="rounded-md text-[11px]">{t('or.assign.passive')}</Badge>}
                  {p && !deleted && members.state === 'ok' && !memberIds.has(String(id)) && <ExternalBadge />}
                  {!locked && (
                    <Button type="button" size="icon-sm" variant="ghost" className="size-7 pointer-coarse:size-10"
                      aria-label={t('or.share.remove', deleted ? t('or.assign.deleted') : (p?.name || ''))}
                      onClick={() => onChange(value.filter((x) => String(x) !== String(id)))}>
                      <X aria-hidden="true" />
                    </Button>
                  )}
                </span>
              </li>
            )
          })}
        </ul>
      ) : (
        <p className="m-0 text-xs text-muted-foreground" data-slot="or-tpl-contacts-none">{t('or.tpl.contactsNone')}</p>
      )}
      {!locked && !adding && (
        <Button type="button" size="sm" variant="outline" className="self-start pointer-coarse:min-h-10" disabled={full}
          data-slot="or-tpl-contacts-add" onClick={open}>
          <UserPlus aria-hidden="true" />{t('or.tpl.contactsAdd')}
        </Button>
      )}
      {!locked && adding && (
        <div className="flex min-w-0 flex-col gap-2 rounded-md border bg-muted/30 p-2.5" data-slot="or-tpl-contacts-form">
          <span id={`${uid}-mem`} className="text-xs font-medium text-muted-foreground">{t('or.tpl.contactsFromTeam')}</span>
          {members.state === 'loading' && <p className="m-0 flex items-center gap-2 text-xs text-muted-foreground"><Spinner />{t('or.assign.loading')}</p>}
          {members.state === 'failed' && (
            <p className="m-0 text-xs text-destructive" role="alert">{serverText(members.res, t, 'or.assign.peopleFailed')}</p>
          )}
          {members.state === 'ok' && (
            <div className="flex min-w-0 flex-col gap-2 sm:flex-row sm:items-start">
              <div className="min-w-0 flex-1">
                <SearchableSelect value={pick} onChange={setPick} options={options} wrapLabels ariaLabelledBy={`${uid}-mem`}
                  placeholder={t('or.assign.placeholder')} disabled={full} />
              </div>
              <Button type="button" size="sm" className="pointer-coarse:min-h-10" disabled={!pick || full} data-slot="or-tpl-contacts-pick"
                onClick={() => add(pick)}>
                <Plus aria-hidden="true" />{t('or.tpl.contactsAddOne')}
              </Button>
            </div>
          )}
          <span className="text-xs font-medium text-muted-foreground">{t('or.tpl.contactsOther')}</span>
          <InputGroup>
            <InputGroupAddon><Search aria-hidden="true" /></InputGroupAddon>
            <InputGroupInput value={query} onChange={(e) => setQuery(e.target.value)} maxLength={100} data-slot="or-tpl-contacts-search"
              placeholder={t('or.share.searchPlaceholder')} aria-label={t('or.share.searchPlaceholder')} disabled={full} />
          </InputGroup>
          {hits.state === 'loading' && <p className="m-0 flex items-center gap-2 text-xs text-muted-foreground"><Spinner />{t('or.share.searching')}</p>}
          {hits.state === 'failed' && <p className="m-0 text-xs text-destructive" role="alert">{serverText(hits.res, t, 'or.share.searchFailed')}</p>}
          {hits.state === 'ok' && hits.items.length === 0 && <p className="m-0 text-xs text-muted-foreground">{t('or.share.searchEmpty')}</p>}
          {hits.state === 'ok' && hits.items.length > 0 && (
            <ul className="m-0 flex list-none flex-col gap-0.5 rounded-lg border bg-card p-1">
              {hits.items.map((p) => (
                <li key={String(p.user_id)}>
                  <Button type="button" variant="ghost" disabled={full || hasId(value, p.user_id)} data-slot="or-tpl-contacts-hit"
                    className="h-auto min-h-9 w-full justify-start gap-2 whitespace-normal px-2 py-1.5 text-left pointer-coarse:min-h-10"
                    onClick={() => add(p.user_id)}>
                    <span className="flex min-w-0 flex-col">
                      <span className="text-sm [overflow-wrap:anywhere]">{p.name}</span>
                      {p.team_name && <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{p.team_name}</span>}
                    </span>
                  </Button>
                </li>
              ))}
            </ul>
          )}
          <div className="flex justify-end">
            <Button type="button" size="sm" variant="ghost" className="pointer-coarse:min-h-10" onClick={() => setAdding(false)}>{t('or.tpl.contactsDone')}</Button>
          </div>
        </div>
      )}
      {full && !locked && <p className="m-0 text-xs text-muted-foreground">{t('or.tpl.contactsFull', TASK_CONTACTS_MAX)}</p>}
      {error && <p className="m-0 text-xs text-destructive" role="alert">{error}</p>}
    </div>
  )
}
