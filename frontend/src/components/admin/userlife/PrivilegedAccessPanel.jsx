import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import {
  Database, Download, FileSpreadsheet, FileText, Infinity as InfinityIcon, KeyRound, RefreshCw, Search, ShieldAlert,
  ShieldCheck, Siren, UserCog, UserRound, Users,
} from 'lucide-react'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import { useToast } from '../../ui/Toast.jsx'
import AlertBanner from '../../ui/AlertBanner.jsx'
import StatusBlock from '../../ui/StatusBlock.jsx'
import MonitorStatsBar from '../../MonitorStatsBar.jsx'
import { downloadBlob } from '../../../utils/csvExport.js'
import { importWithDeadline } from '../../../utils/importWithDeadline.js'
import { readUrlParam } from '../../../hooks/useUrlQuerySync.js'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/shadcn/card'
import { InputGroup, InputGroupAddon, InputGroupInput } from '@/components/shadcn/input-group'
import { Skeleton } from '@/components/shadcn/skeleton'
import {
  DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuTrigger,
} from '@/components/shadcn/dropdown-menu'
import { PRIV_SECTIONS, permanentGrantCount, privilegedSheetRows, shortDay, visibleSections } from './privilegedModel.js'

const loadXlsxWriter = () => importWithDeadline(() => import('../../../utils/xlsxWriter.js'))

const SECTION_ICON = {
  global_admins: ShieldAlert, scoped_admins: UserCog, audit: ShieldCheck, bootstrap: KeyRound, widened_roles: Users,
  sql_playground: Database, secret_reveal: KeyRound, noc_operators: Siren, write_grants: InfinityIcon, local_accounts: UserRound,
}
const WRAP_BADGE = 'h-auto max-w-full justify-start rounded-md text-left font-normal whitespace-normal [overflow-wrap:anywhere] overflow-visible'

/**
 * Yönetim → Ayrıcalıklı erişim (Y2 §11, 2026-12-03) — "kim neye güçlü erişime sahip?" SALT OKUR envanteri. Yalnız global
 * yönetici + AUDIT (sunucu 403). Bölümler sunucunun kodlarıyla; KPI kutusu bölümü süzer (URL `g_psec`), arama (`g_pq`)
 * kişi / takım / rol içinde. CSV sunucudan (denetlenir), Excel aynı satırlardan tarayıcıda. Okunamayan bölüm "boş"
 * DEĞİL — bantta adıyla söylenir.
 */
export default function PrivilegedAccessPanel() {
  const t = useT()
  const toast = useToast()
  const [st, setSt] = useState({ status: 'loading', data: null })
  const [section, setSection] = useState(() => {
    const v = readUrlParam('g_psec', '')
    return PRIV_SECTIONS.includes(v) ? v : ''
  })
  const [q, setQ] = useState(() => readUrlParam('g_pq', '') || '')
  const [exporting, setExporting] = useState(null)
  const seq = useRef(0)

  const load = useCallback(async (fresh = false) => {
    const my = ++seq.current
    setSt((s) => ({ status: s.data ? 'refreshing' : 'loading', data: s.data }))
    let res
    try { res = await api.admin.privilegedAccess({ fresh }) } catch { res = null }
    if (my !== seq.current) return
    if (res?.success) setSt({ status: 'ok', data: res.data || {} })
    else setSt((s) => ({ status: res?.status === 403 ? 'forbidden' : 'failed', data: s.data, error: res?.error || null }))
  }, [])

  useEffect(() => { load(false); return () => { seq.current++ } }, [load])

  useEffect(() => {
    try {
      const url = new URL(window.location.href)
      if (section) url.searchParams.set('g_psec', section); else url.searchParams.delete('g_psec')
      if (q) url.searchParams.set('g_pq', q); else url.searchParams.delete('g_pq')
      const qs = url.searchParams.toString()
      window.history.replaceState(window.history.state, '', url.pathname + (qs ? `?${qs}` : '') + url.hash)
    } catch { /* en iyi çaba */ }
  }, [section, q])

  const panel = st.data
  const sections = useMemo(() => visibleSections(panel, { section, q }), [panel, section, q])
  const counts = panel?.counts || {}
  const unreadable = Array.isArray(panel?.unreadable) ? panel.unreadable : []

  async function exportCsv() {
    setExporting('csv')
    try {
      const res = await api.admin.privilegedAccessCsv()
      if (res?.success) toast.success(t('priv.exported', res.name))
      else toast.error(res?.error || t('priv.exportFailed'))
    } catch (e) {
      toast.error(e?.message || t('priv.exportFailed'))
    } finally { setExporting(null) }
  }

  async function exportXlsx() {
    setExporting('xlsx')
    try {
      const res = await api.admin.privilegedAccessJson()
      if (!res?.success) { toast.error(res?.error || t('priv.exportFailed')); return }
      let mod
      try { mod = await loadXlsxWriter() } catch (e) { toast.error(e?.message || t('priv.exportFailed')); return }
      const p = (n) => String(n).padStart(2, '0')
      const d = new Date()
      const name = `ayricalikli-erisim-${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}.xlsx`
      const bytes = mod.buildXlsx([{
        name: t('priv.sheet'), rows: privilegedSheetRows(res.data?.panel, t),
        headerRows: 1, freezeHeader: true, autoFilter: true, widths: [26, 18, 30, 12, 10, 8, 14, 60],
      }])
      if (!downloadBlob(name, new Blob([bytes], { type: mod.XLSX_MIME }))) { toast.error(t('priv.exportFailed')); return }
      toast.success(t('priv.exported', name))
    } catch (e) {
      toast.error(e?.message || t('priv.exportFailed'))
    } finally { setExporting(null) }
  }

  if (st.status === 'loading') {
    return (
      <div data-slot="priv-panel" data-state="loading" className="flex flex-col gap-3">
        <Skeleton className="h-20 w-full" />
        <Skeleton className="h-40 w-full" />
      </div>
    )
  }
  if (!panel) {
    return (
      <div data-slot="priv-panel" data-state={st.status}>
        <StatusBlock tone={st.status === 'forbidden' ? 'neutral' : 'danger'} icon={ShieldAlert}
          title={t(st.status === 'forbidden' ? 'priv.forbidden' : 'priv.failed')}
          description={st.status === 'forbidden' ? null : (st.error || null)}
          actions={st.status === 'forbidden' ? null : (
            <Button type="button" variant="outline" onClick={() => load(false)} className="pointer-coarse:h-10" data-slot="priv-retry">
              <RefreshCw aria-hidden="true" /> {t('priv.retry')}
            </Button>
          )}
          className="rounded-lg border py-8" />
      </div>
    )
  }

  const permanent = permanentGrantCount(panel)
  const kpis = [
    { key: 'global_admins', Icon: ShieldAlert, cls: 'error', label: t('priv.sec.global_admins'), value: counts.global_admins ?? 0 },
    { key: 'scoped_admins', Icon: UserCog, cls: 'warning', label: t('priv.sec.scoped_admins'), value: counts.scoped_admins ?? 0 },
    { key: 'audit', Icon: ShieldCheck, cls: 'total', label: t('priv.sec.audit'), value: counts.audit ?? 0 },
    { key: 'sql_playground', Icon: Database, cls: 'warning', label: t('priv.sec.sql_playground'), value: counts.sql_playground ?? 0 },
    { key: 'secret_reveal', Icon: KeyRound, cls: 'warning', label: t('priv.sec.secret_reveal'), value: counts.secret_reveal ?? 0 },
    { key: 'noc_operators', Icon: Siren, cls: 'total', label: t('priv.sec.noc_operators'),
      value: unreadable.includes('noc_operators') ? '—' : (counts.noc_operators ?? 0) },
    { key: 'write_grants', Icon: InfinityIcon, cls: permanent > 0 ? 'warning' : 'paused', label: t('priv.sec.write_grants'),
      value: unreadable.includes('write_grants') ? '—' : (counts.write_grants ?? 0),
      hint: unreadable.includes('write_grants') ? null : t('priv.permanentHint', permanent) },
    { key: 'local_accounts', Icon: UserRound, cls: 'paused', label: t('priv.sec.local_accounts'), value: counts.local_accounts ?? 0 },
  ]

  return (
    <div data-slot="priv-panel" data-state={st.status} className="flex min-w-0 flex-col gap-4">
      <Card className="min-w-0 gap-3 py-4">
        <CardHeader className="px-4">
          <CardTitle className="text-base">{t('priv.title')}</CardTitle>
          <CardDescription className="[overflow-wrap:anywhere]">{t('priv.desc')}</CardDescription>
        </CardHeader>
        <CardContent className="flex min-w-0 flex-col gap-3 px-4">
          <div className="flex min-w-0 flex-wrap items-center gap-2">
            <InputGroup className="w-full sm:max-w-xs">
              <InputGroupInput value={q} onChange={(e) => setQ(e.target.value)} aria-label={t('priv.search')}
                placeholder={t('priv.search')} name="priv-search" data-page-search className="pointer-coarse:h-10" />
              <InputGroupAddon><Search aria-hidden="true" /></InputGroupAddon>
            </InputGroup>
            <Button type="button" variant="outline" onClick={() => load(true)} disabled={st.status === 'refreshing'}
              className="pointer-coarse:h-10" data-slot="priv-refresh">
              <RefreshCw aria-hidden="true" /> {t('priv.refresh')}
            </Button>
            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <Button type="button" variant="outline" disabled={!!exporting} className="pointer-coarse:h-10" data-slot="priv-export">
                  <Download aria-hidden="true" /> {t('priv.export')}
                </Button>
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end">
                <DropdownMenuItem onSelect={exportCsv} data-slot="priv-export-csv"><FileText aria-hidden="true" /> CSV</DropdownMenuItem>
                <DropdownMenuItem onSelect={exportXlsx} data-slot="priv-export-xlsx"><FileSpreadsheet aria-hidden="true" /> Excel</DropdownMenuItem>
              </DropdownMenuContent>
            </DropdownMenu>
            {panel.generated_at && (
              <span className="text-xs text-muted-foreground">{t('priv.generatedAt', shortDay(panel.generated_at), panel.generated_at.slice(11, 16))}</span>
            )}
          </div>
          {st.status === 'failed' && (
            <AlertBanner tone="warning" className="mb-0">{t('priv.refreshFailed')}</AlertBanner>
          )}
          {unreadable.length > 0 && (
            <div data-slot="priv-unreadable">
              <AlertBanner tone="warning" className="mb-0">
                {t('priv.unreadable', unreadable.map((s) => t(`priv.sec.${s}`)).join(', '))}
              </AlertBanner>
            </div>
          )}
          {(counts.privileged_never_logged_in ?? 0) > 0 && (
            <p className="m-0 text-sm text-amber-700 dark:text-amber-300" data-slot="priv-never">
              {t('priv.neverNote', counts.privileged_never_logged_in)}
            </p>
          )}
        </CardContent>
      </Card>

      <MonitorStatsBar dense items={kpis} activeFilter={section || null} className="mb-0"
        onStatClick={(key) => setSection((v) => (v === key ? '' : key))} />

      {sections.length === 0 ? (
        <StatusBlock tone="neutral" icon={Search} title={t('priv.noMatch')} className="rounded-lg border border-dashed py-6" />
      ) : sections.map(({ key, rows }) => (
        <PrivSection key={key} sectionKey={key} rows={rows} panel={panel} t={t} unreadable={unreadable.includes(key)} />
      ))}
    </div>
  )
}

function PrivSection({ sectionKey, rows, panel, t, unreadable }) {
  const Icon = SECTION_ICON[sectionKey] || Users
  return (
    <Card className="min-w-0 gap-2 py-4" data-slot="priv-section" data-section={sectionKey}>
      <CardHeader className="px-4">
        <CardTitle className="flex min-w-0 items-center gap-2 text-sm">
          <Icon aria-hidden="true" className="size-4 shrink-0 text-muted-foreground" />
          <span className="min-w-0 [overflow-wrap:anywhere]">{t(`priv.sec.${sectionKey}`)}</span>
          <Badge variant="outline" className="shrink-0 tabular-nums">{unreadable ? '—' : rows.length}</Badge>
        </CardTitle>
        <CardDescription className="[overflow-wrap:anywhere]">{t(`priv.secDesc.${sectionKey}`)}</CardDescription>
      </CardHeader>
      <CardContent className="min-w-0 px-4">
        {unreadable ? (
          <p className="m-0 text-sm text-amber-700 dark:text-amber-300">{t('priv.sectionUnreadable')}</p>
        ) : rows.length === 0 ? (
          <p className="m-0 text-sm text-muted-foreground">{t('priv.empty')}</p>
        ) : (
          <ul className="m-0 flex min-w-0 list-none flex-col divide-y rounded-md border p-0">
            {rows.map((r, i) => (
              <li key={`${sectionKey}-${r.id ?? r.grant_id ?? `${r.role}-${r.resource}-${r.action}`}-${i}`}
                data-slot="priv-row" className="flex min-w-0 flex-col gap-1 px-3 py-2 md:flex-row md:flex-wrap md:items-center md:gap-3">
                {sectionKey === 'widened_roles' ? <RoleRow r={r} t={t} />
                  : sectionKey === 'write_grants' ? <GrantRow r={r} t={t} />
                    : <PersonRow r={r} t={t} sectionKey={sectionKey} panel={panel} />}
              </li>
            ))}
          </ul>
        )}
      </CardContent>
    </Card>
  )
}

function PersonRow({ r, t, sectionKey }) {
  return (
    <>
      <div className="min-w-0 flex-1">
        <div className="flex min-w-0 flex-wrap items-center gap-1.5">
          <span className="min-w-0 font-medium [overflow-wrap:anywhere]">{r.display_name || r.username}</span>
          <Badge variant="outline" className="font-normal">{r.system_role}</Badge>
          <Badge variant="outline" className="font-normal text-muted-foreground">{r.auth_source === 'LDAP' ? 'AD' : t('priv.local')}</Badge>
          {r.active === false && <Badge variant="destructive">{t('priv.passive')}</Badge>}
          {r.never_logged_in
            ? <Badge variant="outline" className="border-amber-500/50 font-normal text-amber-800 dark:text-amber-200" data-slot="priv-never-badge">{t('priv.neverLoggedIn')}</Badge>
            : <span className="text-xs text-muted-foreground">{t('priv.lastLogin', shortDay(r.last_login_at))}</span>}
        </div>
        <div className="font-mono text-xs text-muted-foreground [overflow-wrap:anywhere]">{r.username}{r.email ? ` · ${r.email}` : ''}</div>
      </div>
      {(r.all_teams || (Array.isArray(r.teams) && r.teams.length > 0)) && (
        <div className="flex min-w-0 flex-wrap items-center gap-1 md:max-w-[50%] md:justify-end" data-slot="priv-teams">
          {r.all_teams
            ? <Badge variant="secondary" className={WRAP_BADGE}>{t('priv.allTeams')}</Badge>
            : r.teams.map((tm) => <Badge key={tm.team_id} variant="secondary" className={WRAP_BADGE}>{tm.team_name || t('priv.unknownTeam')}</Badge>)}
        </div>
      )}
      {sectionKey === 'bootstrap' && <p className="m-0 basis-full text-xs text-muted-foreground">{t('priv.bootstrapNote')}</p>}
    </>
  )
}

function RoleRow({ r, t }) {
  return (
    <div className="flex min-w-0 flex-wrap items-center gap-1.5">
      <Badge variant="outline" className="font-normal">{r.role}</Badge>
      <span className="min-w-0 font-mono text-sm [overflow-wrap:anywhere]">{r.resource}.{r.action}</span>
      <span className="text-xs text-muted-foreground">{t('priv.activeUsers', r.active_users ?? 0)}</span>
    </div>
  )
}

function GrantRow({ r, t }) {
  const who = r.grantee_user_name || r.grantee_team_name || t('priv.unknownTeam')
  return (
    <div className="flex min-w-0 flex-wrap items-center gap-1.5">
      <span className="min-w-0 font-medium [overflow-wrap:anywhere]">{r.owner_team_name || t('priv.unknownTeam')}</span>
      <span aria-hidden="true" className="text-muted-foreground">→</span>
      <span className="min-w-0 [overflow-wrap:anywhere]">{who}</span>
      <Badge variant="outline" className="font-normal">{t(`access.level.${r.level}`)}</Badge>
      {r.expires_at
        ? <span className="text-xs text-muted-foreground">{t('priv.expiresOn', shortDay(r.expires_at))}</span>
        : <Badge variant="outline" className="border-amber-500/50 font-normal text-amber-800 dark:text-amber-200" data-slot="priv-permanent">{t('priv.noExpiry')}</Badge>}
      {r.grantee_active === false && <Badge variant="destructive">{t('priv.passive')}</Badge>}
    </div>
  )
}
