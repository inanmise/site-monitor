import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { ChevronDown, ExternalLink, Globe, Plus, RefreshCw } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { usePermissions } from '../../contexts/PermissionsProvider.jsx'
import { navigateTo } from '../../utils/navigate.js'
import { usePagination } from '../../hooks/usePagination.js'
import PaginationBar from '../ui/PaginationBar.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card } from '@/components/shadcn/card'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Collapsible, CollapsibleContent, CollapsibleTrigger } from '@/components/shadcn/collapsible'
import { cn } from '@/lib/utils'
import RegistrableCreateDialog from './RegistrableCreateDialog.jsx'
import { BULK_MAX, canCreateItem, coverageResult, inventoryListDenied, isUncovered, summaryTone, visibleItems } from './registrableCoverageModel.js'

const TONE = {
  bad: 'border-destructive/40 bg-destructive/5 dark:bg-destructive/10',
  warn: 'border-amber-500/40 bg-amber-500/5 dark:bg-amber-500/10',
  ok: 'border-success/35',
  empty: '',
  unknown: '',
}
const STATE_TONE = {
  none: 'border-destructive/30 bg-destructive/10 text-destructive dark:bg-destructive/20',
  paused: 'border-amber-500/35 bg-amber-500/10 text-amber-800 dark:bg-amber-500/20 dark:text-amber-300',
  monitored_other: 'border-primary/25 bg-primary/10 text-primary dark:bg-primary/20',
  monitored: 'border-success/30 bg-success/10 text-success dark:bg-success/20',
}
const HOSTS_SHOWN = 3

/** Sayılı metin: 1 için `<anahtar>.one` ("1 endpoints" yazılmasın), aksi çoğul anahtar. */
const tn = (t, key, n, ...rest) => (n === 1 ? t(`${key}.one`, n, ...rest) : t(key, n, ...rest))

/**
 * Kayıt alanı (registrar) kapsaması kartı (2026-12-03, S1 madde 3) — Alan Adı sayfası ve Envanter hijyen bandı.
 * Sertifikası izlenen `app.ornek.com.tr`'nin bağlı olduğu `ornek.com.tr` kaydının bitişi için Alan Adı izlemesi yoksa
 * "N kayıt alanı izlenmiyor — en yakını 23 gün" der; ayrıntıda satır başına "İzleme oluştur" (mevcut oluşturma ucu) ve
 * seçilenler için toplu oluşturma. Hiçbir şeyi kendiliğinden oluşturmaz. Okunamayan veri "her şey izleniyor" DEĞİLDİR
 * (hata + yeniden dene); eski sunucu (404 / 405) ve yetkisizlik (403) kartı hiç çizmez.
 *
 * Test kancaları: `reg-coverage` (`data-state` loading | ok | failed, `data-tone`), `reg-coverage-summary`,
 * `reg-coverage-toggle`, `reg-coverage-row` (`data-registrable`, `data-state`), `reg-coverage-create`,
 * `reg-coverage-select`, `reg-coverage-bulk`, `reg-coverage-retry`, `reg-coverage-show-all`, `reg-coverage-paused-exists`.
 */
export default function RegistrableCoverageCard({ className, onCreated, defaultOpen = false }) {
  const t = useT()
  // Yüklü izin anlık görüntüsünde `inventory.list/view` YOKSA uç hiç çağrılmaz (her açılışta ACCESS_DENIED güvenlik
  // olayı yazılmasın — S1 inceleme L7); yüklenmemiş / bilinmeyen anlık görüntüde bugünkü gibi sorulur.
  const denied = inventoryListDenied(usePermissions())
  const [state, setState] = useState({ status: 'loading', data: null })
  const [open, setOpen] = useState(defaultOpen)
  const [showAll, setShowAll] = useState(false)
  const [selected, setSelected] = useState(() => new Set())
  const [dialogItems, setDialogItems] = useState(null)
  const seq = useRef(0)

  const load = useCallback(async (fresh = false) => {
    const my = ++seq.current
    const read = api.admin?.getRegistrableCoverage
    // İstemci bu ucu tanımıyorsa (sahte api / eski paket) kart hiç çizilmez — "okunamadı" yanlış alarmı olmaz
    if (typeof read !== 'function') { setState({ status: 'unsupported', data: null }); return }
    setState((s) => (s.data ? { ...s, refreshing: true } : { status: 'loading', data: null }))
    let res = null
    try { res = await read(fresh) } catch (e) { res = e }
    if (my !== seq.current) return
    const r = coverageResult(res)
    // Yenileme hatasında eldeki veri korunur (bayat şeridiyle); ilk okuma hatası "okunamadı"
    setState((s) => (r.status === 'failed' && s.data ? { ...s, refreshing: false, refreshFailed: true } : { ...r, refreshing: false, refreshFailed: false }))
  }, [])

  useEffect(() => { if (!denied) load(false) }, [load, denied])

  const items = state.data?.items
  const shown = useMemo(() => visibleItems(items, showAll), [items, showAll])
  const pager = usePagination(shown, { listKey: 'registrable-coverage', preset: 'panel', resetDeps: [showAll] })
  const selectable = useMemo(() => (items || []).filter(canCreateItem), [items])
  const chosen = useMemo(() => selectable.filter((i) => selected.has(i.registrable)), [selectable, selected])

  if (denied || state.status === 'unsupported' || state.status === 'forbidden') return null

  const summary = state.data?.summary
  const tone = state.status === 'ok' ? summaryTone(summary) : 'unknown'

  let headline
  if (state.status === 'loading') headline = t('regcov.loading')
  else if (state.status === 'failed') headline = t('regcov.failed')
  else if (tone === 'empty') headline = t('regcov.empty')
  else if (tone === 'ok') headline = tn(t, 'regcov.allCovered', summary.total)
  else {
    const d = summary.nearest_unmonitored_days
    headline = Number.isFinite(d)
      ? tn(t, d < 0 ? 'regcov.uncoveredExpired' : 'regcov.uncovered', summary.unmonitored, Math.abs(d))
      : tn(t, 'regcov.uncoveredUnknown', summary.unmonitored)
  }

  const toggleSel = (reg) => setSelected((prev) => {
    const next = new Set(prev)
    if (next.has(reg)) next.delete(reg); else if (next.size < BULK_MAX) next.add(reg)
    return next
  })

  const created = () => {
    setSelected(new Set())
    load(true)
    onCreated?.()
  }

  return (
    <Card data-slot="reg-coverage" data-state={state.status} data-tone={tone}
      className={cn('gap-0 rounded-xl py-0 shadow-none', TONE[tone], className)}>
      <Collapsible open={open} onOpenChange={setOpen}>
        <div className="flex min-w-0 flex-wrap items-center gap-2 px-4 py-3">
          <Globe aria-hidden="true" className="size-4 shrink-0 text-muted-foreground" />
          <div className="min-w-0 flex-1">
            <p className="text-xs font-semibold tracking-[.04em] text-muted-foreground uppercase">{t('regcov.title')}</p>
            <p data-slot="reg-coverage-summary" role="status"
              className={cn('text-sm font-medium [overflow-wrap:anywhere]', tone === 'bad' && 'text-destructive', tone === 'warn' && 'text-amber-800 dark:text-amber-300', tone === 'ok' && 'text-success')}>
              {headline}
            </p>
            {state.status === 'ok' && summary && (summary.unknown_expiry > 0 || summary.monitored_other > 0 || summary.unresolvable_hosts > 0) && (
              <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
                {[
                  summary.unknown_expiry > 0 && tn(t, 'regcov.unknownExpiry', summary.unknown_expiry),
                  summary.monitored_other > 0 && tn(t, 'regcov.otherTeam', summary.monitored_other),
                  summary.unresolvable_hosts > 0 && tn(t, 'regcov.unresolvable', summary.unresolvable_hosts),
                ].filter(Boolean).join(' · ')}
              </p>
            )}
            {state.refreshFailed && <p className="text-xs text-destructive">{t('regcov.refreshFailed')}</p>}
          </div>
          {state.status === 'failed' && (
            <Button type="button" variant="outline" size="sm" data-slot="reg-coverage-retry" className="pointer-coarse:h-10" onClick={() => load(true)}>
              <RefreshCw aria-hidden="true" />{t('regcov.retry')}
            </Button>
          )}
          {state.status === 'ok' && (items?.length ?? 0) > 0 && (
            <CollapsibleTrigger asChild>
              <Button type="button" variant="ghost" size="sm" data-slot="reg-coverage-toggle" className="pointer-coarse:h-10">
                {open ? t('regcov.hide') : t('regcov.show')}
                <ChevronDown aria-hidden="true" className={cn('transition-transform motion-reduce:transition-none', open && 'rotate-180')} />
              </Button>
            </CollapsibleTrigger>
          )}
        </div>
        <CollapsibleContent>
          <div className="flex min-w-0 flex-col gap-2 border-t px-4 py-3">
            <div className="flex min-w-0 flex-wrap items-center gap-2">
              <Button type="button" variant="outline" size="sm" data-slot="reg-coverage-show-all" aria-pressed={showAll}
                className="pointer-coarse:h-10" onClick={() => setShowAll((v) => !v)}>
                {showAll ? t('regcov.onlyUncovered') : t('regcov.includeCovered', items?.length ?? 0)}
              </Button>
              <Button type="button" variant="ghost" size="sm" className="pointer-coarse:h-10" disabled={state.refreshing} onClick={() => load(true)}>
                <RefreshCw aria-hidden="true" className={cn(state.refreshing && 'animate-spin motion-reduce:animate-none')} />{t('regcov.refresh')}
              </Button>
              {chosen.length > 0 && (
                <Button type="button" size="sm" data-slot="reg-coverage-bulk" className="ml-auto pointer-coarse:h-10" onClick={() => setDialogItems(chosen)}>
                  <Plus aria-hidden="true" />{t('regcov.bulkCreate', chosen.length)}
                </Button>
              )}
            </div>
            {state.data?.truncated && <p className="text-xs text-muted-foreground">{t('regcov.truncated')}</p>}
            {shown.length === 0 ? (
              <p className="py-2 text-sm text-muted-foreground">{t('regcov.noneUncovered')}</p>
            ) : (
              <ul className="m-0 flex list-none flex-col gap-2 p-0">
                {pager.pageItems.map((item) => (
                  <CoverageRow key={item.registrable} item={item} t={t}
                    selected={selected.has(item.registrable)} onToggle={toggleSel}
                    selectDisabled={!selected.has(item.registrable) && selected.size >= BULK_MAX}
                    onCreate={(i) => setDialogItems([i])} />
                ))}
              </ul>
            )}
            {shown.length > 0 && <PaginationBar {...pager} />}
          </div>
        </CollapsibleContent>
      </Collapsible>
      {dialogItems && (
        <RegistrableCreateDialog items={dialogItems} onClose={() => setDialogItems(null)} onCreated={created} />
      )}
    </Card>
  )
}

function CoverageRow({ item, t, selected, onToggle, selectDisabled, onCreate }) {
  const uncovered = isUncovered(item)
  const d = item.days
  const daysText = Number.isFinite(d)
    ? (d < 0 ? tn(t, 'regcov.daysExpired', -d) : d === 0 ? t('regcov.daysToday') : tn(t, 'regcov.daysLeft', d))
    : t('regcov.daysUnknown')
  const hosts = item.hosts || []
  const more = Math.max(0, (item.host_count ?? hosts.length) - HOSTS_SHOWN)
  const teams = (item.teams || []).map((tm) => tm.name || t('regcov.teamUnnamed'))
  const canSelect = canCreateItem(item)
  const pausedExists = item.state === 'paused' && item.monitor?.id != null
  return (
    <li data-slot="reg-coverage-row" data-registrable={item.registrable} data-state={item.state}
      className="flex min-w-0 flex-wrap items-start gap-x-2.5 gap-y-2 rounded-lg border bg-background px-3 py-2.5">
      {canSelect && (
        <Checkbox data-slot="reg-coverage-select" checked={selected} disabled={selectDisabled}
          onCheckedChange={() => onToggle(item.registrable)} className="mt-1"
          aria-label={t('regcov.selectRow', item.registrable)} />
      )}
      <div className="min-w-[12rem] flex-1">
        <div className="flex min-w-0 flex-wrap items-center gap-1.5">
          <span className="font-mono text-sm font-semibold [overflow-wrap:anywhere]">{item.registrable}</span>
          <Badge variant="outline" data-slot="reg-coverage-state"
            className={cn('h-auto rounded-md px-1.5 py-0.5 text-[11px] font-semibold whitespace-normal', STATE_TONE[item.state])}>
            {t(`regcov.state.${item.state}`)}
          </Badge>
          <span data-slot="reg-coverage-days" className={cn('text-xs font-semibold tabular-nums',
            !Number.isFinite(d) ? 'text-muted-foreground' : d <= 30 && uncovered ? 'text-destructive' : 'text-foreground')}>
            {daysText}
          </span>
        </div>
        <p className="mt-0.5 text-xs text-muted-foreground [overflow-wrap:anywhere]">
          {tn(t, 'regcov.hosts', item.host_count ?? hosts.length)}: {hosts.slice(0, HOSTS_SHOWN).map((h) => h.domain).join(', ')}
          {more > 0 ? ` ${tn(t, 'regcov.moreHosts', more)}` : ''}
        </p>
        {(item.registrar || teams.length > 0) && (
          <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
            {[item.registrar && t('regcov.registrar', item.registrar), teams.length > 0 && t('regcov.teams', teams.join(', '))].filter(Boolean).join(' · ')}
          </p>
        )}
      </div>
      <div className="flex min-w-0 flex-wrap items-center gap-1 sm:flex-col sm:items-end">
        {canSelect && (
          <Button type="button" variant="outline" size="sm" data-slot="reg-coverage-create" className="pointer-coarse:h-10"
            aria-label={t('a11y.rowAction', item.registrable, t('regcov.create.button'))} onClick={() => onCreate(item)}>
            <Plus aria-hidden="true" />{t('regcov.create.button')}
          </Button>
        )}
        {item.monitor?.id != null && (
          <Button type="button" variant="ghost" size="sm" data-slot="reg-coverage-open" className="pointer-coarse:h-10"
            aria-label={t('a11y.rowAction', item.registrable, t('regcov.openMonitor'))}
            onClick={() => navigateTo('domain', { monitor: item.monitor.id })}>
            <ExternalLink aria-hidden="true" />{t('regcov.openMonitor')}
          </Button>
        )}
        {pausedExists && (
          <span data-slot="reg-coverage-paused-exists" className="max-w-[14rem] text-[11px] text-muted-foreground sm:text-right">{t('regcov.pausedExists')}</span>
        )}
        {uncovered && !canSelect && !pausedExists && (
          <span data-slot="reg-coverage-no-create" className="max-w-[14rem] text-[11px] text-muted-foreground sm:text-right">{t('regcov.cannotCreate')}</span>
        )}
      </div>
    </li>
  )
}
