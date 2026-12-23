import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import {
  AlarmClock, Bell, CalendarDays, CalendarPlus, CheckCircle2, Flag, Inbox, LayoutGrid, ListPlus, Pencil, Plus, RefreshCw,
  Search, Sun,
} from 'lucide-react'
import { api } from '../../api/client'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { useUrlQuerySync } from '../../hooks/useUrlQuerySync.js'
import { usePagination } from '../../hooks/usePagination.js'
import { useLatestCallback } from '../../hooks/useLatestCallback.js'
import { isUnsureResult } from '../../utils/unsureResult.js'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { cn } from '@/lib/utils'
import MonitorStatsBar from '../MonitorStatsBar.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import MonthCalendar from '../ui/MonthCalendar.jsx'
import PageHeader from '../ui/PageHeader.jsx'
import PaginationBar from '../ui/PaginationBar.jsx'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import StatusBlock from '../ui/StatusBlock.jsx'
import { useDialog } from '../ui/Dialog.jsx'
import { useToast } from '../ui/Toast.jsx'
import CompleteDialog from './CompleteDialog.jsx'
import ListDialog from './ListDialog.jsx'
import ReminderCard from './ReminderCard.jsx'
import ReminderDialog from './ReminderDialog.jsx'
import { exportRemindersIcs } from './reminderIcs.js'
import {
  CATEGORIES, PRIORITIES, SORTS, calendarEvents, categoryCounts, codeOf, colorVars, completionSeen, filterItems, isActive,
  isUnsupported, listCounts, nowFrom, parseUrlState, sortItems, staleFilterPatch, urlMapping,
} from './reminderModel.js'
import { dayText } from './reminderFormat.js'

/**
 * Hatırlatmalar sayfası (`?tab=reminders`, 2026-12-11). Takım ya da kişisel hatırlatmalar: kart görünümü (telefonda tek sütun,
 * geniş ekranda ızgara) ya da ay takvimi; akıllı kategoriler (Bugün / Zamanlanmış / Tümü / Acil / Tamamlanmış) üstte sayım
 * kartları olarak, listeler kenarda sayılarıyla. Kategoriler ve süzgeçler İSTEMCİDE (sunucu görünen kayıtları tek okumada
 * verir; "şimdi" sunucunun `server_now`'ıdır). Adres: `rm_` önekli anahtarlar; `rm_id` bir kaydı açar, `rm_act=complete`
 * e-postadaki "Tamamlandı" bağlantısıdır (pencere açılır — onay kullanıcıdadır).
 *
 * Okunamayan liste "okunamadı + yeniden dene"dir (asla "hatırlatma yok"); eski pod (404 / 405) "bu sürümde yok".
 */
const CAT_META = {
  today: { Icon: Sun, cls: 'warning' },
  scheduled: { Icon: CalendarDays, cls: 'total' },
  all: { Icon: Inbox, cls: 'total' },
  flagged: { Icon: Flag, cls: 'high' },
  done: { Icon: CheckCircle2, cls: 'valid' },
}

export default function RemindersPage() {
  const t = useT()
  const { lang } = useLanguage()
  const toast = useToast()
  const { showConfirm } = useDialog()
  const initial = useMemo(() => parseUrlState(typeof window !== 'undefined' ? window.location.search : ''), [])
  const [filters, setFilters] = useState(() => ({
    cat: initial.cat, list: initial.list, q: initial.q, view: initial.view, owner: initial.owner,
    prio: initial.prio, tag: initial.tag, sort: initial.sort, team: initial.team,
  }))
  const [data, setData] = useState(null)
  const [state, setState] = useState('loading')   // loading | ok | failed | unsupported | forbidden
  const [refreshing, setRefreshing] = useState(false)
  const [clock, setClock] = useState({ server: Date.now(), at: Date.now() })
  const [tick, setTick] = useState(0)
  const [dialog, setDialog] = useState(null)       // { id } | { initial } | null
  const [listDlg, setListDlg] = useState(null)     // { list } | { defaults } | null
  const [complete, setComplete] = useState(null)   // { item, busy, error }
  const [busyId, setBusyId] = useState(null)
  const seq = useRef(0)
  const hasData = useRef(false)   // sessiz yenilemede eski veri korunur (kapanış eski `data`yı görmez)
  const deepLink = useRef(initial.openId ? { id: initial.openId, act: initial.act } : null)

  useUrlQuerySync(urlMapping(filters))

  const load = useCallback(async ({ silent = false } = {}) => {
    const my = ++seq.current
    if (silent) setRefreshing(true)
    else setState((s) => (s === 'ok' ? s : 'loading'))
    let res
    try { res = await api.reminders.list() } catch { res = { success: false, status: 0 } }
    if (my !== seq.current) return
    setRefreshing(false)
    if (res === null) return
    if (res?.success && res.data && Array.isArray(res.data.items)) {
      setData(res.data)
      hasData.current = true
      setClock({ server: nowFrom(res.data.server_now), at: Date.now() })
      setState('ok')
      return
    }
    const status = Number(res?.errorInfo?.status ?? res?.status)
    if (isUnsupported(res)) setState('unsupported')
    else if (status === 403) setState('forbidden')
    else if (!silent || !hasData.current) setState('failed')
    else toast.error(t('rm.err.refreshFailed'))
  // eslint-disable-next-line react-hooks/exhaustive-deps -- toast kararlı; testlerdeki sahte toast her çağrıda yeni nesne verebilir
  }, [t])

  useEffect(() => { load() }, [load])
  // "Şimdi" dakikada bir ilerler (bugün / gecikti hesabı sayfa açık kalınca da doğru)
  useEffect(() => {
    const id = setInterval(() => setTick((n) => n + 1), 60_000)
    return () => clearInterval(id)
  }, [])
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const nowMs = useMemo(() => clock.server + (Date.now() - clock.at), [clock, tick])

  const items = useMemo(() => (Array.isArray(data?.items) ? data.items : []), [data])
  const lists = useMemo(() => (Array.isArray(data?.lists) ? data.lists : []), [data])
  const listById = useMemo(() => new Map(lists.map((l) => [String(l.id), l])), [lists])
  const teams = useMemo(() => (Array.isArray(data?.teams) ? data.teams : []), [data])
  const writableTeams = teams.filter((x) => x.can_write)
  const canCreate = state === 'ok' && (data?.can_personal !== false || writableTeams.length > 0)

  // Kategori dışındaki süzgeçler — sayım kartları bu kümeyi sayar (kartın kendi süzgeci hariç)
  const base = useMemo(() => filterItems(items, { ...filters, cat: null },
    nowMs, (id) => listById.get(String(id))?.name || ''), [items, filters, nowMs, listById])
  const counts = useMemo(() => categoryCounts(base, nowMs), [base, nowMs])
  const visible = useMemo(() => sortItems(filterItems(base, { cat: filters.cat }, nowMs), filters.sort),
    [base, filters.cat, filters.sort, nowMs])
  const lCounts = useMemo(() => listCounts(filterItems(items, { ...filters, cat: null, list: '' }, nowMs,
    (id) => listById.get(String(id))?.name || '')), [items, filters, nowMs, listById])
  const allTags = useMemo(() => {
    const s = new Map()
    for (const it of items) for (const x of it.tags || []) if (!s.has(x.toLocaleLowerCase('tr'))) s.set(x.toLocaleLowerCase('tr'), x)
    return [...s.values()].sort((a, b) => a.localeCompare(b, 'tr'))
  }, [items])
  const pager = usePagination(visible, { listKey: 'reminders', preset: 'page', resetDeps: [filters] })

  const setF = (patch) => setFilters((f) => ({ ...f, ...patch }))
  const filtersActive = !!(filters.q || filters.list || filters.owner !== 'any' || filters.prio !== 'any' || filters.tag || filters.team)
  const clearFilters = () => setF({ q: '', list: '', owner: 'any', prio: 'any', tag: '', team: '' })

  // ── Adresteki takım / liste süzgeci yüklenen veride yoksa (silinmiş / görünmez) temizlenir ─────────────────────────
  // Aksi hâlde tüm hatırlatmalar açıklamasız gizlenir (tek takımda takım seçimi çizilmediği için temizlenemezdi de).
  useEffect(() => {
    if (state !== 'ok' || !data) return
    const patch = staleFilterPatch(filters, data)
    if (!Object.keys(patch).length) return
    setFilters((f) => ({ ...f, ...patch }))
    toast.info(t('rm.f.staleCleared'))
  // eslint-disable-next-line react-hooks/exhaustive-deps -- yalnız veri / süzgeç değişince; toast kararlı
  }, [state, data, filters.team, filters.list])

  // ── Derin bağlantı (rm_id + rm_act=complete): veri yüklenince bir kez ──────────────────────────────────────────────
  useEffect(() => {
    const dl = deepLink.current
    if (!dl || state !== 'ok') return
    deepLink.current = null
    try {
      const url = new URL(window.location.href)
      url.searchParams.delete('rm_id')
      url.searchParams.delete('rm_act')
      window.history.replaceState(window.history.state, '', url.pathname + (url.search ? url.search : '') + url.hash)
    } catch { /* kısıtlı ortam */ }
    const item = items.find((x) => String(x.id) === String(dl.id))
    if (dl.act === 'complete' && item && isActive(item) && item.can_edit !== false) setComplete({ item, busy: false, error: null })
    else if (dl.act === 'complete' && item && !isActive(item)) { toast.info(t('rm.toast.alreadyDone')); setDialog({ id: item.id }) }
    else setDialog({ id: dl.id })
  }, [state, items, t, toast])

  // ── Satır işlemleri (kartlar memo; işleyiciler kararlı) ────────────────────────────────────────────────────────────
  const upsert = (row) => {
    if (!row || row.id == null) return
    setData((d) => (d ? { ...d, items: d.items.some((x) => x.id === row.id) ? d.items.map((x) => (x.id === row.id ? { ...x, ...row } : x)) : [row, ...d.items] } : d))
  }
  const dropRow = (id) => setData((d) => (d ? { ...d, items: d.items.filter((x) => String(x.id) !== String(id)) } : d))

  const failText = (res, fallback) => (isUnsureResult(res) ? t('rm.err.unsureAction')
    : codeOf(res) === 'CONCURRENT_MODIFICATION' ? t('rm.err.changedMeanwhile')
      : (typeof res?.error === 'string' && res.error.trim() ? res.error : t(fallback)))

  const onOpen = useLatestCallback((item) => setDialog({ id: item.id }))
  const onComplete = useLatestCallback((item) => setComplete({ item, busy: false, error: null }))
  const onIcs = useLatestCallback((item) => {
    const r = exportRemindersIcs([item], t, 'hatirlatma')
    if (!r.ok) toast.error(r.count === 0 ? t('rm.ics.nothing') : t('rm.ics.failed'))
  })
  const onReopen = useLatestCallback(async (item) => {
    if (busyId) return
    setBusyId(item.id)
    let res
    try { res = await api.reminders.reopen(item.id, { version: item.version }) } catch { res = { success: false, status: 0 } } finally { setBusyId(null) }
    if (res === null) return
    if (res?.success) {
      upsert(res.data?.reminder || res.data)
      toast.success(t('rm.toast.reopened'))
      load({ silent: true })
      return
    }
    toast.error(failText(res, 'rm.err.reopenFailed'))
    load({ silent: true })
  })
  const onValidity = useLatestCallback(async (item, action) => {
    if (busyId) return
    if (action === 'remove') {
      const yes = await showConfirm({
        title: t('rm.validity.removeTitle'), message: t('rm.validity.removeBody', item.title),
        confirmText: t('rm.validity.removeConfirm'), cancelText: t('rm.cancel'), variant: 'danger',
      })
      if (!yes) return
    }
    setBusyId(item.id)
    let res
    try { res = await api.reminders.validity(item.id, action) } catch { res = { success: false, status: 0 } } finally { setBusyId(null) }
    if (res === null) return
    if (res?.success) {
      if (action === 'remove') { dropRow(item.id); toast.success(t('rm.toast.deleted')) } else { upsert(res.data?.reminder || res.data); toast.success(t('rm.toast.kept')) }
      load({ silent: true })
      return
    }
    toast.error(failText(res, 'rm.err.saveFailed'))
  })
  const onDelete = useLatestCallback(async (item) => {
    if (busyId) return
    const yes = await showConfirm({
      title: t('rm.delete.title'), message: t('rm.delete.body', item.title),
      confirmText: t('rm.delete.confirm'), cancelText: t('rm.cancel'), variant: 'danger',
    })
    if (!yes) return
    setBusyId(item.id)
    let res
    try { res = await api.reminders.remove(item.id) } catch { res = { success: false, status: 0 } } finally { setBusyId(null) }
    if (res === null) return
    if (res?.success || Number(res?.errorInfo?.status ?? res?.status) === 404) {
      dropRow(item.id)
      toast.success(t('rm.toast.deleted'))
      load({ silent: true })
      return
    }
    toast.error(failText(res, 'rm.err.deleteFailed'))
  })

  async function confirmComplete(note) {
    const item = complete?.item
    if (!item || complete.busy) return
    setComplete((c) => ({ ...c, busy: true, error: null }))
    let res
    // Sözleşme 3: `version` her zaman gider (sunucu ister) — hangi dönemin tamamlandığını o bağlar
    try { res = await api.reminders.complete(item.id, { ...(note ? { note } : {}), version: item.version }) } catch { res = { success: false, status: 0 } }
    if (res === null) { setComplete(null); return }
    if (res?.success) {
      const row = res.data?.reminder || null
      upsert(row)
      setComplete(null)
      if (res.data?.advanced && res.data?.next_due_date) {
        toast.success(t('rm.toast.advanced', dayText(res.data.next_due_date, lang, { withYear: true })))
      } else toast.success(t('rm.toast.completed'))
      load({ silent: true })
      return
    }
    const code = codeOf(res)
    // Kilit çatışması (503): sunucu işlemi geri aldı — pencere açık kalır, not korunur; birkaç saniye sonra yeniden onay.
    if (code === 'LOCK_CONFLICT') {
      setComplete((c) => (c && c.item?.id === item.id ? { ...c, busy: false, error: t('rm.complete.lockConflict') } : c))
      return
    }
    if (isUnsureResult(res)) { setComplete(null); toast.error(t('rm.err.unsureAction')); load({ silent: true }); return }
    if (code === 'REMINDER_ALREADY_DONE') {
      setComplete((c) => (c && c.item?.id === item.id ? null : c))
      toast.info(t('rm.toast.alreadyDone'))
      load({ silent: true })
      return
    }
    if (code === 'CONCURRENT_MODIFICATION') {
      // Kayıt bu arada değişti — taze kayıttan NE olduğu ayırt edilir (`completionSeen`): bu dönem gerçekten tamamlandıysa
      // (ya da kayıt bittiyse) pencere kapanır — ikinci tıklama bir SONRAKİ dönemi tamamlamaz; yalnız düzenlendiyse (tarih ya
      // da başka alan) pencere taze sürümle kalır ve kullanıcı YENİDEN onaylar — "başkası tamamladı" denmez.
      load({ silent: true })
      let fresh = null
      try { fresh = await api.reminders.get(item.id) } catch { fresh = null }
      const raw = fresh?.success ? (fresh.data?.reminder || fresh.data) : null
      const row = raw && typeof raw === 'object' && String(raw.id) === String(item.id) ? raw : null
      const mine = (c) => !!c && c.item?.id === item.id
      if (!row) {
        setComplete((c) => (mine(c) ? null : c))
        toast.error(t('rm.err.changedMeanwhile'))
        return
      }
      const seen = completionSeen(item, row)
      if (seen === 'done' || seen === 'completed') {
        setComplete((c) => (mine(c) ? null : c))
        if (seen === 'done') toast.info(t('rm.toast.alreadyDone'))
        else if (row.due_date) toast.info(t('rm.complete.periodMoved', dayText(row.due_date, lang, { withYear: true })))
        else toast.info(t('rm.toast.alreadyDone'))
        return
      }
      const samePeriod = (row.due_date ?? null) === (item.due_date ?? null)
      const dateNow = row.due_date ? dayText(row.due_date, lang, { withYear: true }) : t('rm.state.undated')
      const error = samePeriod
        ? t('rm.complete.changedSamePeriod')
        : t(seen === 'edited' ? 'rm.complete.dateEdited' : 'rm.complete.changedUnknown', dateNow)
      setComplete((c) => (mine(c) ? { ...c, item: row, busy: false, error } : c))
      return
    }
    setComplete((c) => ({ ...c, busy: false, error: failText(res, 'rm.err.completeFailed') }))
  }

  function exportList() {
    const r = exportRemindersIcs(visible, t)
    if (r.count === 0) { toast.info(t('rm.ics.nothing')); return }
    if (!r.ok) { toast.error(t('rm.ics.failed')); return }
    toast.success(r.skipped ? t('rm.ics.doneSkipped', r.count, r.skipped) : t('rm.ics.done', r.count))
  }

  /**
   * Yeni hatırlatma varsayılanları süzgeçlerden. Süzgeçteki takım (ya da takım listesi) yalnız YAZILABİLİRSE kullanılır —
   * okuyup yazamadığı takım seçiliyken "Yeni hatırlatma" kaydedilemeyen bir takımla açılmasın (2026-12-24); takım istenmişse
   * ilk yazılabilir takım.
   */
  const newDefaults = () => {
    const canTeam = (id) => id != null && id !== '' && writableTeams.some((x) => String(x.id) === String(id))
    const found = filters.list && filters.list !== 'none' ? listById.get(String(filters.list)) : null
    const l = found && (found.owner_type !== 'TEAM' || canTeam(found.team_id)) ? found : null
    const wantTeam = l ? l.owner_type === 'TEAM' : filters.owner === 'team'
    const teamId = l?.owner_type === 'TEAM' ? l.team_id
      : canTeam(filters.team) ? filters.team
        : wantTeam || filters.team ? (writableTeams[0]?.id ?? null) : null
    return {
      owner_type: l ? l.owner_type : (filters.owner === 'team' ? 'TEAM' : filters.owner === 'personal' ? 'USER' : undefined),
      team_id: teamId,
      list_id: l ? l.id : null,
      flagged: filters.cat === 'flagged',
    }
  }

  // ── Çizim ───────────────────────────────────────────────────────────────────────────────────────────────────────────
  const header = (
    <PageHeader icon={AlarmClock} title={t('rm.title')} description={t('rm.desc')}
      actions={state === 'ok' && (
        <>
          <Button type="button" variant="outline" onClick={() => load({ silent: true })} disabled={refreshing}
            data-slot="rm-refresh" aria-label={t('rm.refresh')}>
            <RefreshCw aria-hidden="true" className={cn(refreshing && 'animate-spin motion-reduce:animate-none')} />
            <span className="max-sm:sr-only">{t('rm.refresh')}</span>
          </Button>
          <Button type="button" variant="outline" onClick={exportList} data-slot="rm-ics-list">
            <CalendarPlus aria-hidden="true" />{t('rm.ics.list')}
          </Button>
          {canCreate && (
            <Button type="button" onClick={() => setDialog({ initial: newDefaults() })} data-slot="rm-new">
              <Plus aria-hidden="true" />{t('rm.new')}
            </Button>
          )}
        </>
      )} />
  )

  if (state === 'loading') return <div className="flex min-w-0 flex-col" data-slot="rm-page" data-state="loading">{header}<StatusBlock loading title={t('rm.loading')} /></div>
  if (state === 'unsupported') return <div className="flex min-w-0 flex-col" data-slot="rm-page" data-state="unsupported">{header}<StatusBlock tone="neutral" title={t('rm.unsupported')} description={t('rm.unsupportedBody')} /></div>
  if (state === 'forbidden') return <div className="flex min-w-0 flex-col" data-slot="rm-page" data-state="forbidden">{header}<StatusBlock tone="neutral" title={t('rm.forbidden')} description={t('rm.forbiddenBody')} /></div>
  if (state === 'failed') {
    return (
      <div className="flex min-w-0 flex-col" data-slot="rm-page" data-state="failed">
        {header}
        <StatusBlock tone="danger" title={t('rm.loadFailed')} description={t('rm.loadFailedBody')}
          actions={<Button type="button" variant="outline" onClick={() => load()} data-slot="rm-retry"><RefreshCw aria-hidden="true" />{t('rm.retry')}</Button>} />
      </div>
    )
  }

  const statItems = CATEGORIES.map((c) => ({
    key: c, Icon: CAT_META[c].Icon, label: t(`rm.cat.${c}`), value: counts[c], cls: CAT_META[c].cls, hint: t(`rm.cat.${c}Hint`),
  }))
  const groups = groupLists(lists, t)

  return (
    <div className="flex min-w-0 flex-col gap-4" data-slot="rm-page" data-state="ok">
      {header}
      {data?.settings?.enabled === false && (
        <div data-slot="rm-disabled-note" className="min-w-0"><AlertBanner tone="info">{t('rm.disabledNote')}</AlertBanner></div>
      )}
      {data?.truncated && <div data-slot="rm-truncated" className="min-w-0"><AlertBanner tone="warning">{t('rm.truncated')}</AlertBanner></div>}

      <MonitorStatsBar items={statItems} activeFilter={filters.cat}
        onStatClick={(key) => setF({ cat: key === filters.cat ? 'all' : key })} />

      {items.length === 0 && lists.length === 0 ? (
        // İlk kullanım: ne hatırlatma ne liste var — boş durum sayfa genişliğinde, ortada (sağ sütunda kaymış görünmez);
        // süzgeç / görünüm araç çubuğu da gösterilmez (süzülecek bir şey yok).
        <div className="min-w-0 rounded-xl border border-dashed" data-slot="rm-empty-start">
          <StatusBlock tone="neutral" icon={Bell} title={t('rm.empty')} description={t('rm.emptyBody')}
            actions={canCreate && (
              <>
                <Button type="button" onClick={() => setDialog({ initial: newDefaults() })} data-slot="rm-empty-new">
                  <Plus aria-hidden="true" />{t('rm.new')}
                </Button>
                <Button type="button" variant="outline" onClick={() => setListDlg({ defaults: newDefaults() })} data-slot="rm-empty-list-new">
                  <ListPlus aria-hidden="true" />{t('rm.lists.new')}
                </Button>
              </>
            )} />
        </div>
      ) : (
      <div className="grid min-w-0 gap-4 lg:grid-cols-[15rem_minmax(0,1fr)]">
        <nav aria-label={t('rm.lists.title')} data-slot="rm-lists"
          className="flex min-w-0 flex-col gap-2 rounded-xl border bg-card p-3 lg:self-start">
          <div className="flex min-w-0 items-center justify-between gap-2">
            <h2 className="text-sm font-semibold">{t('rm.lists.title')}</h2>
            {canCreate && (
              <Button type="button" size="sm" variant="ghost" className="pointer-coarse:min-h-10"
                onClick={() => setListDlg({ defaults: newDefaults() })} data-slot="rm-list-new">
                <ListPlus aria-hidden="true" />{t('rm.lists.new')}
              </Button>
            )}
          </div>
          <ul className="flex min-w-0 flex-wrap gap-1.5 lg:flex-col lg:flex-nowrap">
            <ListItem active={!filters.list} label={t('rm.lists.all')} count={Object.values(lCounts).reduce((a, b) => a + b, 0)}
              onClick={() => setF({ list: '' })} slotKey="all" />
            <ListItem active={filters.list === 'none'} label={t('rm.list.none')} count={lCounts.none || 0}
              onClick={() => setF({ list: 'none' })} slotKey="none" />
          </ul>
          {groups.map((g) => (
            <div key={g.key} className="flex min-w-0 flex-col gap-1.5" data-slot="rm-list-group">
              <h3 className="mt-1 text-xs font-semibold text-muted-foreground [overflow-wrap:anywhere]">{g.label}</h3>
              <ul className="flex min-w-0 flex-wrap gap-1.5 lg:flex-col lg:flex-nowrap">
                {g.lists.map((l) => (
                  <ListItem key={l.id} active={filters.list === String(l.id)} label={l.name} color={l.color}
                    count={lCounts[String(l.id)] || 0} slotKey={String(l.id)}
                    onClick={() => setF({ list: String(l.id) })}
                    onEdit={l.can_edit !== false ? () => setListDlg({ list: l }) : null}
                    editLabel={t('rm.lists.edit', l.name)} />
                ))}
              </ul>
            </div>
          ))}
        </nav>

        <section className="flex min-w-0 flex-col gap-3" aria-label={t(`rm.cat.${filters.cat}`)}>
          {items.length > 0 && (<>
          <div className="flex min-w-0 flex-wrap items-end gap-2" data-slot="rm-toolbar">
            <div className="relative min-w-0 flex-1 basis-56">
              <Search aria-hidden="true" className="pointer-events-none absolute top-1/2 left-2.5 size-4 -translate-y-1/2 text-muted-foreground" />
              <Input type="search" value={filters.q} data-page-search data-slot="rm-search" placeholder={t('rm.search')}
                aria-label={t('rm.search')} className="pl-8" onChange={(e) => setF({ q: e.target.value.slice(0, 200) })} />
            </div>
            <NativeSelect value={filters.owner} aria-label={t('rm.f.owner')} data-slot="rm-f-owner-filter"
              onChange={(e) => setF({ owner: e.target.value })}>
              <NativeSelectOption value="any">{t('rm.f.ownerAny')}</NativeSelectOption>
              <NativeSelectOption value="team">{t('rm.f.ownerTeam')}</NativeSelectOption>
              <NativeSelectOption value="personal">{t('rm.f.ownerPersonal')}</NativeSelectOption>
            </NativeSelect>
            {(teams.length > 1 || filters.team) && (
              <NativeSelect value={filters.team} aria-label={t('rm.f.team')} data-slot="rm-f-team-filter"
                onChange={(e) => setF({ team: e.target.value })}>
                <NativeSelectOption value="">{t('rm.f.teamAny')}</NativeSelectOption>
                {teams.map((x) => <NativeSelectOption key={x.id} value={String(x.id)}>{x.name}</NativeSelectOption>)}
                {filters.team && !teams.some((x) => String(x.id) === String(filters.team)) && (
                  <NativeSelectOption value={filters.team}>
                    {items.find((x) => String(x.team_id) === String(filters.team))?.team_name || t('rm.teamUnnamed')}
                  </NativeSelectOption>
                )}
              </NativeSelect>
            )}
            <NativeSelect value={filters.prio} aria-label={t('rm.f.prio')} data-slot="rm-f-prio-filter"
              onChange={(e) => setF({ prio: e.target.value })}>
              <NativeSelectOption value="any">{t('rm.f.prioAny')}</NativeSelectOption>
              {PRIORITIES.map((p) => <NativeSelectOption key={p} value={p}>{t(`rm.prio.${p}`)}</NativeSelectOption>)}
            </NativeSelect>
            {allTags.length > 0 && (
              <NativeSelect value={filters.tag} aria-label={t('rm.f.tag')} data-slot="rm-f-tag-filter"
                onChange={(e) => setF({ tag: e.target.value })}>
                <NativeSelectOption value="">{t('rm.f.tagAny')}</NativeSelectOption>
                {allTags.map((x) => <NativeSelectOption key={x} value={x}>#{x}</NativeSelectOption>)}
              </NativeSelect>
            )}
            <NativeSelect value={filters.sort} aria-label={t('rm.f.sort')} data-slot="rm-f-sort"
              onChange={(e) => setF({ sort: e.target.value })}>
              {SORTS.map((s) => <NativeSelectOption key={s} value={s}>{t(`rm.sort.${s}`)}</NativeSelectOption>)}
            </NativeSelect>
            <SegmentedControl value={filters.view} ariaLabel={t('rm.view')} onChange={(v) => setF({ view: v })}
              options={[
                { value: 'cards', label: t('rm.view.cards'), icon: LayoutGrid },
                { value: 'calendar', label: t('rm.view.calendar'), icon: CalendarDays },
              ]} />
            {filtersActive && (
              <Button type="button" variant="ghost" onClick={clearFilters} data-slot="rm-clear">{t('rm.f.clear')}</Button>
            )}
          </div>
          <p className="text-xs text-muted-foreground" data-slot="rm-count" aria-live="polite">
            {t('rm.countLine', visible.length)}
          </p>
          </>)}

          {items.length === 0 ? (
            // Liste var ama hatırlatma yok: boş durum sağ sütunun üstünde, liste kutusuyla aynı hizada başlar
            <div className="min-w-0 rounded-xl border border-dashed" data-slot="rm-empty-lists">
              <StatusBlock tone="neutral" icon={Bell} title={t('rm.empty')} description={t('rm.emptyBody')}
                actions={canCreate && <Button type="button" onClick={() => setDialog({ initial: newDefaults() })} data-slot="rm-empty-new"><Plus aria-hidden="true" />{t('rm.new')}</Button>} />
            </div>
          ) : filters.view === 'calendar' ? (
            <div data-slot="rm-calendar">
              <MonthCalendar ariaLabel={t('rm.view.calendar')} dense
                events={calendarEvents(visible, nowMs, { onOpen: (it) => setDialog({ id: it.id }) })} />
              {visible.some((it) => !it.due_date && !it.due_at) && (
                <p className="mt-2 text-xs text-muted-foreground" data-slot="rm-calendar-undated">
                  {t('rm.calendarUndated', visible.filter((it) => !it.due_date && !it.due_at).length)}
                </p>
              )}
            </div>
          ) : visible.length === 0 ? (
            <StatusBlock tone="neutral" title={t('rm.emptyFiltered')} description={t('rm.emptyFilteredBody')}
              actions={filtersActive || filters.cat !== 'all'
                ? <Button type="button" variant="outline" onClick={() => { clearFilters(); setF({ cat: 'all' }) }}>{t('rm.f.clear')}</Button>
                : null} />
          ) : (
            <div className="@container min-w-0">
              <ul className="grid min-w-0 grid-cols-1 gap-3 @2xl:grid-cols-2 @5xl:grid-cols-3" data-slot="rm-grid">
                {pager.pageItems.map((it) => (
                  <li key={it.id} className="min-w-0">
                    <ReminderCard item={it} list={it.list_id != null ? listById.get(String(it.list_id)) || null : null}
                      nowMs={nowMs} busy={busyId === it.id}
                      onOpen={onOpen} onComplete={onComplete} onReopen={onReopen} onValidity={onValidity}
                      onDelete={onDelete} onIcs={onIcs} />
                  </li>
                ))}
              </ul>
              {visible.length > pager.pageSize && <PaginationBar {...pager} />}
            </div>
          )}
        </section>
      </div>
      )}

      {dialog && (
        <ReminderDialog open reminderId={dialog.id ?? null} initial={dialog.initial || null} data={data}
          onClose={() => setDialog(null)}
          onSaved={(row) => { if (row) upsert(row); load({ silent: true }) }}
          onDeleted={(id) => { dropRow(id); load({ silent: true }) }}
          onChanged={() => load({ silent: true })} />
      )}
      {listDlg && (
        <ListDialog open list={listDlg.list || null} defaults={listDlg.defaults || null} data={data}
          onClose={() => setListDlg(null)}
          onSaved={() => load({ silent: true })}
          onDeleted={(id) => { if (filters.list === String(id)) setF({ list: '' }); load({ silent: true }) }} />
      )}
      {complete && (
        <CompleteDialog open item={complete.item} nowMs={nowMs} busy={complete.busy} error={complete.error}
          onCancel={() => setComplete(null)} onConfirm={confirmComplete} />
      )}
    </div>
  )
}

/** Listeler: önce kişisel, sonra takım adına göre; her grupta ad sırası. */
function groupLists(lists, t) {
  const personal = lists.filter((l) => l.owner_type === 'USER')
  const byTeam = new Map()
  for (const l of lists) {
    if (l.owner_type !== 'TEAM') continue
    const k = String(l.team_id)
    if (!byTeam.has(k)) byTeam.set(k, { key: `t${k}`, label: l.team_name || t('rm.teamUnnamed'), lists: [] })
    byTeam.get(k).lists.push(l)
  }
  const cmp = (a, b) => String(a.name).localeCompare(String(b.name), 'tr', { sensitivity: 'base', numeric: true })
  const out = []
  if (personal.length) out.push({ key: 'personal', label: t('rm.personal'), lists: [...personal].sort(cmp) })
  for (const g of [...byTeam.values()].sort((a, b) => a.label.localeCompare(b.label, 'tr'))) out.push({ ...g, lists: g.lists.sort(cmp) })
  return out
}

function ListItem({ active, label, count, color = null, onClick, onEdit = null, editLabel = '', slotKey }) {
  return (
    <li className="flex min-w-0 items-center gap-1 max-lg:max-w-full">
      <Button type="button" variant={active ? 'secondary' : 'ghost'} aria-pressed={active} onClick={onClick}
        data-slot="rm-list-item" data-list={slotKey} style={color ? colorVars(color) : undefined}
        className={cn('h-auto min-h-9 min-w-0 flex-1 justify-start gap-2 px-2 py-1.5 text-left whitespace-normal pointer-coarse:min-h-10',
          color && '[--rm-c:var(--rm-cl)] dark:[--rm-c:var(--rm-cd)]')}>
        {color && <span aria-hidden="true" className="size-2.5 shrink-0 rounded-full bg-(--rm-c)" />}
        <span className="min-w-0 flex-1 [overflow-wrap:anywhere]">{label}</span>
        <Badge variant="outline" className="shrink-0 tabular-nums" data-slot="rm-list-count">{count}</Badge>
      </Button>
      {onEdit && (
        <Button type="button" variant="ghost" size="icon" aria-label={editLabel} onClick={onEdit} data-slot="rm-list-edit"
          className="size-9 shrink-0 pointer-coarse:size-10">
          <Pencil aria-hidden="true" />
        </Button>
      )}
    </li>
  )
}
