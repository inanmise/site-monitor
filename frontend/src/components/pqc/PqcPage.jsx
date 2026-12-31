import { Suspense, lazy, memo, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Atom, RefreshCw, ShieldAlert, CalendarClock, KeyRound, Link2, Layers, ListChecks, ArrowRight, Wrench, Building2, TrendingUp, ShieldCheck } from 'lucide-react'
import { api } from '../../api/client'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { navigateTo } from '../../utils/navigate.js'
import { useElementWidth } from '../../hooks/useElementWidth.js'
import { usePagination } from '../../hooks/usePagination.js'
import { PAGINATION_PRESETS } from '../../hooks/paginationPresets.js'
import PaginationBar from '../ui/PaginationBar.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/shadcn/card'
import { Skeleton } from '@/components/shadcn/skeleton'
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { cn } from '@/lib/utils'
import { usePermissions } from '../../contexts/PermissionsProvider.jsx'
import { useGlobalAdmin } from '../admin/useGlobalAdmin.js'
import { BADGE_WRAP } from '../ui/badgeWrap.js'
import PageHeader from '../ui/PageHeader.jsx'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import { readUrlParam, useUrlQuerySync } from '../../hooks/useUrlQuerySync.js'
import { PQP_VIEWS, normalizeView } from './bulk/pqcBulkModel.js'
import StatusBlock from '../ui/StatusBlock.jsx'
import LazySection from '../ui/LazySection.jsx'
import TeamScopeSwitch, { normalizeScope } from '../ui/TeamScopeSwitch.jsx'
import PqcBadge from './PqcBadge.jsx'
import PqcFixDialog from './PqcFixDialog.jsx'
import { fixInputFromRow } from './pqcFixModel.js'
import { CatalogNote, ExpiryCard, ExportMenu, TREND_SHARED_DAYS, TrendCard } from './PqcExtras.jsx'
import PqcPlanBlock from './PqcPlanBlock.jsx'
import PqGroupsCard from './PqGroupsCard.jsx'
import PqcSimulateCard from './PqcSimulateCard.jsx'
import { ActionSortSwitch, HndlSummary, PriorityBadges, TeamRanking } from './PqcPriorityParts.jsx'
import PqcWeeklyButton from './weekly/PqcWeeklyButton.jsx'
import LevelChangesCard from './levelChanges/LevelChangesCard.jsx'
import { LifetimeCard, RenewalRowBadges, RenewalTrapCard } from './PqcRenewalCards.jsx'
import { LC_DOMAIN_KEY } from './levelChanges/levelChangesModel.js'
// Paket K-D: yol haritası, kabul edilmiş risk, takım hızı, kritik satırdan hatırlatma
import PqcRoadmapCard from './roadmap/PqcRoadmapCard.jsx'
import PqcAcceptedRiskCard from './roadmap/PqcAcceptedRiskCard.jsx'
import PqcTeamPaceBadge from './roadmap/PqcTeamPaceBadge.jsx'
import PqcReminderButton from './roadmap/PqcReminderButton.jsx'
import { canAcceptRisk, serverToday, teamPaceOf } from './roadmap/pqcRoadmapModel.js'
import {
  PaceCard, PriorityBubbleCard, ReasonImpactCard, TeamHeatmap, TeamScoreTrendCard, TileSpark, useSeriesRead,
} from './charts/PqcCharts.jsx'
import { tileTrends, weekDeltaTone } from './charts/pqcChartsModel.js'
import {
  planOf, plansKnown, reconcilePlanOverrides, scoreTone, teamTargetOf, withPlanOverride,
} from './pqcPlanModel.js'
import { expiryKey } from '../../pages/forecastModel.js'
import { PQC_LEVELS, PQC_TONE, reasonTexts } from './pqcModel.js'
import {
  PQC_BAR, allLink, barSegments, countdownTone, levelCounts, num, pctOf, privatePkiView, reasonCounts, verdict,
} from './pqcPageModel.js'

const PqcBulkView = lazy(() => import('./bulk/PqcBulkView.jsx'))
const PqcWatchView = lazy(() => import('./bulk/PqcWatchView.jsx'))
// Paket G2: tedarikçi takibi ve eski istemci uyumluluğu ayrı (tembel) parçalar
const PqcVendorsView = lazy(() => import('./vendors/PqcVendorsView.jsx'))
const PqcCompatView = lazy(() => import('./compat/PqcCompatView.jsx'))
// Yenileme planı penceresi ve takım eğilimi (paket F2) yalnız açılınca iner
const RenewalPlanModal = lazy(() => import('../RenewalPlanModal.jsx'))
const PqcTeamTrendDialog = lazy(() => import('./PqcTeamTrendDialog.jsx'))
// Paket K-D: istisna kayıt defteri ve risk kabulü formu yalnız açılınca iner
const PqcExceptionRegister = lazy(() => import('./roadmap/PqcExceptionRegister.jsx'))
const PqcExceptionDialog = lazy(() => import('./roadmap/PqcExceptionDialog.jsx'))

/**
 * Kuantum Geçişi sekmesi (paket D + B): görünüm anahtarı `pqp_view` = overview (analiz) | bulk (toplu tarama) |
 * watch (tedarikçi listesi) | vendors (tedarikçi takibi, paket G2) | compat (eski istemci uyumluluğu, paket G2). Görünümler
 * ayrı (tembel) parçalardır.
 */
export default function PqcPage({ writeTeams = null, canPlanRow = null, globalAdmin: globalAdminProp = null }) {
  const t = useT()
  const [view, setView] = useState(() => normalizeView(readUrlParam('pqp_view')))
  const [prefill, setPrefill] = useState(null)
  useUrlQuerySync({ pqp_view: view === 'overview' ? null : view }, { debounceMs: 0 })
  // Sertifika penceresinin "Geçmişi gör" bağlantısı sekme açıkken gelirse (`sm:tab-params`) seviye değişiklikleri kartı
  // analiz görünümündedir: başka görünümdeyken analize dönülür; kart süzgeci adresten okur (2026-12-24)
  useEffect(() => {
    const on = (e) => { if (typeof e?.detail?.[LC_DOMAIN_KEY] === 'string') setView('overview') }
    window.addEventListener('sm:tab-params', on)
    return () => window.removeEventListener('sm:tab-params', on)
  }, [])
  const switcher = (
    <div className="mb-4 flex min-w-0" data-slot="pqp-view-switch">
      <SegmentedControl value={view} onChange={(v) => setView(normalizeView(v))} ariaLabel={t('pqb.view.label')}
        className="max-w-full flex-wrap"
        options={PQP_VIEWS.map((v) => ({ value: v, label: t(`pqb.view.${v}`) }))} />
    </div>
  )
  if (view === 'overview') return <PqcOverview switcher={switcher} canPlanRow={canPlanRow} writeTeams={writeTeams} globalAdmin={globalAdminProp} />
  const fallback = <div className="grid gap-3" aria-busy="true"><Skeleton className="h-36 w-full" /></div>
  // Alt görünümler tembel parça: hata sınırı görünüm başına (paket H) — bir parça yüklenemezse sayfanın geri kalanı ve
  // öbür görünümler çalışır; bayat paket ErrorBoundary'nin bilinen yolundan (bir kez yenileme) geçer
  return (
    <LazySection sectionKey={view} label={t(`pqb.view.${view}`)}
      fallback={<div data-slot="pqp-page">{switcher}{fallback}</div>}>
      {view === 'bulk'
        ? <PqcBulkView switcher={switcher} writeTeams={writeTeams} prefill={prefill} onPrefillUsed={() => setPrefill(null)} />
        : view === 'vendors' ? <PqcVendorsView switcher={switcher} />
          : view === 'compat' ? <PqcCompatView switcher={switcher} />
            : <PqcWatchView switcher={switcher} writeTeams={writeTeams} onScanNow={(req) => { setPrefill(req); setView('bulk') }} />}
    </LazySection>
  )
}

/** Takım tablosu ancak kapsayıcı bu genişlikteyse; altında kartlar (jsdom genişliği 0 → tablo). */
export const PQC_TEAM_TABLE_MIN_PX = 760

const HERO_TONE = {
  danger: 'border-destructive/40 bg-destructive/5',
  warning: 'border-warning/40 bg-warning/5',
  neutral: '',
}

function fmtNum(v, lang) {
  const n = num(v)
  return n == null ? '—' : n.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR')
}

/**
 * Yüzde metni dilin biçimiyle (paket H): TR "%12,5", EN "12.5%". `pct` 0–100 (pctOf'un tek ondalığı); null → ''.
 */
export function fmtPct(pct, lang) {
  if (pct == null || !Number.isFinite(pct)) return ''
  return new Intl.NumberFormat(lang === 'en' ? 'en-GB' : 'tr-TR', { style: 'percent', maximumFractionDigits: 1 })
    .format(pct / 100)
}

function fmtDate(iso, lang) {
  if (!iso) return '—'
  const [y, m, d] = String(iso).split('-').map(Number)
  if (!y || !m || !d) return '—'
  return new Date(Date.UTC(y, m - 1, d)).toLocaleDateString(lang === 'en' ? 'en-GB' : 'tr-TR',
    { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' })
}

/** Plan izni verilmediğinde sabit (kararlı referans — not alan kartlar yeniden çizilmesin). */
const NO_PLAN = () => false

// Kartlar `memo` (paket H, 2026-12-24): yenileme göstergesi / plan penceresi gibi sayfa durumları kartları yeniden çizmez;
// kartların aldığı her prop kararlıdır (veri aynı yanıtta aynı nesne, geri çağrılar useCallback).
const MemoHero = memo(Hero)
const MemoLevelTiles = memo(LevelTiles)
const MemoTrendCard = memo(TrendCard)
const MemoExpiryCard = memo(ExpiryCard)
const MemoReasonsCard = memo(ReasonsCard)
const MemoKexCard = memo(KexCard)
const MemoPqGroupsCard = memo(PqGroupsCard)
const MemoChainCard = memo(ChainCard)
const MemoTierCard = memo(TierCard)
const MemoTeamsCard = memo(TeamsCard)
const MemoPrivatePkiCard = memo(PrivatePkiCard)
const MemoActionsCard = memo(ActionsCard)
// Paket K-C: yenileme tuzağı + sertifika ömrü hazırlığı (blok yoksa — eski sunucu — kart çizilmez)
const MemoRenewalTrapCard = memo(RenewalTrapCard)
const MemoLifetimeCard = memo(LifetimeCard)
const MemoSimulateCard = memo(PqcSimulateCard)
const MemoPaceCard = memo(PaceCard)
const MemoReasonImpactCard = memo(ReasonImpactCard)
const MemoPriorityBubbleCard = memo(PriorityBubbleCard)
const MemoTeamScoreTrendCard = memo(TeamScoreTrendCard)
const MemoAcceptedRiskCard = memo(PqcAcceptedRiskCard)

/**
 * Kuantum Geçişi analiz sayfası (paket D, 2026-12-11; `?tab=quantum`). Chrome'un 15 Mart 2027 P-256 CA kuralına
 * geri sayım, seviye dağılımı, nedenler, anahtar değişimi, zincir / CA, katman ve takım kırılımı ve en kötüden eylem
 * listesi. Her sayı Tüm Sertifikalar tablosundaki `c_pq` süzgecinin satır sayısına eşittir (aynı liste + kapsam);
 * kutucuklar ve satırlar oraya götürür. Bilinmeyen hiçbir yerde yeşil değil.
 *
 * <p>Okuma (paket H, 2026-12-24): her okuma öncekini iptal eder (AbortController) ve sıra numarasıyla korunur; sayfa
 * kapanınca bekleyen okuma iptal edilir. Kapsam değişimi başarısız olursa gösterilen veri ve anahtar ÖNCEKİ görünümde
 * kalır, üstte "istenen görünüm okunamadı" bandı + yeniden dene; "Tüm takımlar" anahtarı son bilinen `visible_to_all`
 * ile kalır (bir okuma hatası onu gizlemez). Sunucu kapsamı düşürürse (izin yok) yeni istek atılmaz — anahtar yanıtı izler.
 */
function PqcOverview({ switcher = null, canPlanRow = null, writeTeams = null, globalAdmin: globalAdminProp = null }) {
  const t = useT()
  const { lang } = useLanguage()
  const [scope, setScope] = useState('mine')          // anahtarın gösterdiği kapsam
  const [state, setState] = useState('loading')       // loading | ok | failed | forbidden
  const [data, setData] = useState(null)
  const [dataScope, setDataScope] = useState(null)    // gösterilen verinin kapsamı
  const [canAll, setCanAll] = useState(false)         // son başarılı yanıtın visible_to_all değeri
  const [problem, setProblem] = useState(null)        // veri varken başarısız okuma: { scope }
  const [refreshing, setRefreshing] = useState(false)
  const seq = useRef(0)
  const ctrl = useRef(null)
  const scopeRef = useRef('mine')
  const dataScopeRef = useRef(null)
  // Yenileme planı (paket F2): kayıt / kaldırma sonrası yerel geçersiz kılma — sunucu özeti ≤ 30 sn bellekte; aynı
  // değeri dönünce ya da 2 dk sonra düşer. `planRow` = açık plan penceresinin satırı.
  const [overrides, setOverrides] = useState({})
  const [planRow, setPlanRow] = useState(null)
  // Paket K-D: istisna kayıt defteri ve eylem listesinden risk kabulü (yazma = sunucunun kuralı: genel yönetici, takımı
  // yöneten ya da takım üyesi — paylaşım ve 7/24 asla; düğme yalnız sunucu kabul edecekse çizilir)
  const [registerOpen, setRegisterOpen] = useState(false)
  const [acceptRow, setAcceptRow] = useState(null)
  const { canEdit, scope: permScope } = usePermissions()
  const globalAdmin = useGlobalAdmin(globalAdminProp)
  const canWriteInventory = canEdit('inventory.crud')
  const manageTeamIds = permScope?.manage_team_ids

  const load = useCallback(async ({ fresh = false, sc } = {}) => {
    const target = normalizeScope(sc ?? scopeRef.current)
    const my = ++seq.current
    ctrl.current?.abort()
    const ac = new AbortController()
    ctrl.current = ac
    setRefreshing(true)
    let res
    try {
      res = await api.pqc.overview({ scope: target, fresh }, { signal: ac.signal })
    } catch {
      res = { success: false, status: 0 }
    } finally {
      // Yalnız son okuma bayrağı kapatır; daha yeni bir okuma sürerken "yenileniyor" kalır.
      if (my === seq.current) setRefreshing(false)
    }
    if (my !== seq.current) return   // daha yeni bir okuma ya da sayfa kapandı
    ctrl.current = null
    if (res === null) return
    if (res?.success && res.data && res.data.levels) {
      const d = res.data
      const got = d.scope ? normalizeScope(d.scope) : target
      scopeRef.current = got
      dataScopeRef.current = got
      setScope(got)
      setData(d)
      setDataScope(got)
      setCanAll(d.visible_to_all === true)
      setProblem(null)
      setOverrides((o) => reconcilePlanOverrides(o, d.top))
      setState('ok')
      return
    }
    const status = Number(res?.status ?? res?.errorInfo?.status)
    if (status === 403) { setState('forbidden'); return }
    if (dataScopeRef.current != null) {
      // eski veri korunur; anahtar gösterilen verinin kapsamına döner (başka kapsamın sayıları yanlış etiketlenmez)
      scopeRef.current = dataScopeRef.current
      setScope(dataScopeRef.current)
      setProblem({ scope: target })
      return
    }
    setState('failed')
  }, [])

  useEffect(() => {
    load()
    return () => { seq.current++; ctrl.current?.abort() }
  }, [load])

  const changeScope = useCallback((v) => {
    const n = normalizeScope(v)
    if (n === scopeRef.current && n === dataScopeRef.current) return
    scopeRef.current = n
    setScope(n)
    setProblem(null)
    load({ sc: n })
  }, [load])

  const retryProblem = useCallback(() => {
    const target = problem?.scope ?? scopeRef.current
    scopeRef.current = target
    setScope(target)
    setProblem(null)
    load({ sc: target, fresh: true })
  }, [problem, load])

  const go = useCallback((params) => navigateTo('all', params), [])
  const shownScope = dataScope ?? scope
  // Paket H: tek sayfa düzeyi seri okuması (90 gün) — hız kartı, kutucuk kıvılcımları ve eğilim kartının 90 günlük görünümü
  // paylaşır; ilk özet gelmeden okunmaz, kapsam değişince yenilenir (eski yanıt düşer).
  const shared = useSeriesRead(dataScope ?? 'mine', TREND_SHARED_DAYS, dataScope != null)
  // Canlı sayılar (özet): kutucuk farkı ve hız kartının "şimdi"si günde bir yazılan görüntüden değil bundan gelir
  const liveLevels = data?.levels
  const trends = useMemo(() => (shared.state === 'ok' ? tileTrends(shared.data, { live: liveLevels }) : null),
    [shared.state, shared.data, liveLevels])
  const paceLive = useMemo(() => (liveLevels ? { critical: liveLevels.CRITICAL, unknown: liveLevels.UNKNOWN } : null), [liveLevels])
  const goLevel = useCallback((level) => navigateTo('all', allLink({ level, scope: shownScope })), [shownScope])

  const viewData = useMemo(() => {
    if (!data || !Array.isArray(data.top) || Object.keys(overrides).length === 0) return data
    const apply = (r) => withPlanOverride(r, overrides[r.domain])
    return { ...data, top: data.top.map(apply),
      ...(Array.isArray(data.top_by_priority) ? { top_by_priority: data.top_by_priority.map(apply) } : {}) }
  }, [data, overrides])
  const canPlan = typeof canPlanRow === 'function' ? canPlanRow : NO_PLAN
  const openPlan = useCallback((r) => setPlanRow({
    domain: r.domain, renewal_planned_at: r.renewal_planned_at || '', renewal_planned_note: r.renewal_planned_note || '',
    expiry_key: expiryKey(r),
  }), [])
  const canAccept = useCallback((r) => canWriteInventory && r?.level !== 'READY'
    && canAcceptRisk(r?.team_id, writeTeams, globalAdmin, manageTeamIds), [canWriteInventory, writeTeams, globalAdmin, manageTeamIds])
  const openAccept = useCallback((r) => setAcceptRow({
    domain: r.domain, teamId: r.team_id ?? null, teamName: r.team_name || null, level: r.level,
  }), [])
  const exceptionsChanged = useCallback(() => { load({ fresh: true }) }, [load])
  const openRegister = useCallback(() => setRegisterOpen(true), [])
  const closeRegister = useCallback(() => setRegisterOpen(false), [])
  const closeAccept = useCallback(() => setAcceptRow(null), [])
  const planDone = (domain, d) => {
    const at = d && typeof d.renewal_planned_at === 'string' && d.renewal_planned_at ? d.renewal_planned_at.slice(0, 10) : null
    setOverrides((o) => ({ ...o, [domain]: { at, note: at ? (d?.renewal_planned_note || null) : null, ts: Date.now() } }))
    setPlanRow(null)
    load({ fresh: true })
  }

  // Kapsam değişirken öbür kapsamın sayıları gösterilmez: başlığın altında iskelet
  const switching = refreshing && dataScope != null && scope !== dataScope
  const header = (
    <PageHeader icon={Atom} title={t('pqp.title')} description={t('pqp.desc')}
      actions={<>
        <TeamScopeSwitch value={scope} onChange={changeScope} visible={canAll} />
        <ExportMenu data={state === 'ok' && !switching ? data : null} scope={shownScope} />
        <PqcWeeklyButton />
        <Button variant="outline" data-slot="pqp-refresh" aria-busy={refreshing || undefined}
          onClick={() => load({ fresh: true })}>
          <RefreshCw className={cn(refreshing && 'animate-spin motion-reduce:animate-none')} aria-hidden="true" />
          {t('pqp.refresh')}
        </Button>
      </>} />
  )
  const skeleton = (
    <div className="grid gap-3" aria-busy="true" aria-label={t('pqp.loading')} data-slot="pqp-skeleton">
      <Skeleton className="h-36 w-full" />
      <div className="grid grid-cols-2 gap-3 sm:grid-cols-3 lg:grid-cols-6">
        {PQC_LEVELS.map((l) => <Skeleton key={l} className="h-20" />)}
      </div>
      <Skeleton className="h-64 w-full" />
    </div>
  )

  if (state === 'forbidden') {
    return <div data-slot="pqp-page">{header}{switcher}<StatusBlock tone="neutral" icon={ShieldAlert}
      title={t('pqp.forbiddenTitle')} description={t('pqp.forbiddenBody')} /></div>
  }
  if (state === 'failed') {
    return <div data-slot="pqp-page">{header}{switcher}<StatusBlock tone="danger" icon={ShieldAlert} role="alert"
      title={t('pqp.failedTitle')} description={t('pqp.failedBody')}
      actions={<Button onClick={() => { setState('loading'); load() }} data-slot="pqp-retry">{t('pqp.retry')}</Button>} /></div>
  }
  if (state === 'loading' || !data || switching) {
    return (
      <div data-slot="pqp-page" data-state="loading" className="@container/pqp flex min-w-0 flex-col gap-4">
        {header}{switcher}
        {skeleton}
      </div>
    )
  }

  const total = num(data.total)
  const v = verdict(data)
  const stale = problem != null && problem.scope === dataScope

  return (
    <div data-slot="pqp-page" data-state="ok" data-scope={dataScope} className="@container/pqp flex min-w-0 flex-col gap-4">
      {header}{switcher}
      {problem != null && (
        <div role="status" data-slot={stale ? 'pqp-stale' : 'pqp-scope-failed'}
          className="flex min-w-0 flex-wrap items-center gap-x-3 gap-y-2 rounded-lg border border-warning/40 bg-warning/10 px-3 py-2 text-sm text-warning">
          <span className="min-w-0 flex-1 basis-64 [overflow-wrap:anywhere]">
            {stale ? t('pqp.staleNote')
              : t('pqp.scopeFailed', t(problem.scope === 'all' ? 'scope.all' : 'scope.mine'), t(dataScope === 'all' ? 'scope.all' : 'scope.mine'))}
          </span>
          <Button type="button" variant="outline" size="sm" data-slot="pqp-problem-retry" onClick={retryProblem}
            className="pointer-coarse:h-10">
            {t('pqp.retry')}
          </Button>
        </div>
      )}
      <MemoHero data={data} verdict={v} lang={lang} t={t} />
      <CatalogNote catalog={data.catalog} lang={lang} />
      <MemoLevelTiles data={data} lang={lang} t={t} onGo={goLevel} trends={trends} />
      <PqcRoadmapCard data={data} lang={lang} t={t} />
      <MemoAcceptedRiskCard data={data} lang={lang} t={t} onOpenRegister={openRegister} />
      {total === 0 ? (
        <StatusBlock tone="neutral" icon={Atom} title={t('pqp.emptyTitle')} description={t('pqp.emptyBody')} />
      ) : (
        <>
          <MemoPaceCard shared={shared} lang={lang} live={paceLive} />
          <div className="grid min-w-0 gap-4 @3xl/pqp:grid-cols-2">
            <MemoTrendCard scope={shownScope} lang={lang} shared={shared} />
            <MemoExpiryCard data={data} lang={lang} />
          </div>
          <div className="grid min-w-0 gap-4 @3xl/pqp:grid-cols-2">
            <MemoReasonsCard data={data} lang={lang} t={t} />
            <MemoKexCard data={data} lang={lang} t={t} />
            <MemoPqGroupsCard data={data} lang={lang} />
            <MemoChainCard data={data} lang={lang} t={t} />
            <MemoTierCard data={data} lang={lang} t={t} />
          </div>
          {(data.reason_impact || Array.isArray(data.top_by_priority)) && (
            <div className="grid min-w-0 gap-4 @3xl/pqp:grid-cols-2">
              <MemoReasonImpactCard data={data} lang={lang} />
              <MemoPriorityBubbleCard data={data} lang={lang} />
            </div>
          )}
          <MemoTeamsCard data={data} lang={lang} t={t} scope={shownScope} onGo={go} />
          {Array.isArray(data.by_team) && data.by_team.some((r) => r && Object.prototype.hasOwnProperty.call(r, 'score')) && (
            <MemoTeamScoreTrendCard scope={shownScope} lang={lang} />
          )}
          <MemoPrivatePkiCard data={data} lang={lang} t={t} />
          <MemoRenewalTrapCard data={data} lang={lang} t={t} />
          <MemoLifetimeCard data={data} lang={lang} t={t} />
          <MemoActionsCard data={viewData} lang={lang} t={t} scope={shownScope} onGo={go} canPlan={canPlan} onPlan={openPlan}
            canAccept={canAccept} onAccept={openAccept} targetDate={data.target_date || null}
            today={typeof data?.timeline?.today === 'string' ? data.timeline.today : null} />
          <MemoSimulateCard data={data} scope={shownScope} lang={lang} />
        </>
      )}
      {/* Seviye değişiklikleri geçmişi (2026-12-24): sertifika sayısı 0 olan kapsamda da geçmiş kalabilir */}
      <LevelChangesCard scope={shownScope} lang={lang} />
      {planRow && (
        <Suspense fallback={null}>
          <RenewalPlanModal row={planRow} onClose={() => setPlanRow(null)}
            onSaved={(d) => planDone(planRow.domain, d)} onCleared={(d) => planDone(planRow.domain, d)} />
        </Suspense>
      )}
      {registerOpen && (
        <LazySection sectionKey="pqc-exception-register" label={t('pqx.reg.title')} fallback={null}>
          <PqcExceptionRegister open onClose={closeRegister} onChanged={exceptionsChanged} />
        </LazySection>
      )}
      {acceptRow && (
        <LazySection sectionKey="pqc-exception-accept" label={t('pqx.accept')} fallback={null}>
          <PqcExceptionDialog target={acceptRow} today={serverToday(data?.timeline?.today)} onClose={closeAccept} onSaved={exceptionsChanged} />
        </LazySection>
      )}
    </div>
  )
}

function Hero({ data, verdict: v, lang, t }) {
  const days = num(data.days_left)
  // Paket K-D: iç hedef gün tanımlıysa büyük geri sayım ona göre (negatif = geçti); Chrome günü alt satırda kalır
  const internal = typeof data.internal_target_date === 'string' && data.internal_target_date ? data.internal_target_date : null
  const targetDays = internal ? num(data.target_days_left) : null
  const big = internal ? targetDays : days
  const tone = countdownTone(big)
  const segs = barSegments(data)
  return (
    <Card data-slot="pqp-hero" data-tone={tone} data-verdict={v} className={cn('min-w-0', HERO_TONE[tone])}>
      <CardContent className="flex min-w-0 flex-col gap-4">
        <div className="flex min-w-0 flex-wrap items-start gap-4">
          <div className="flex items-center gap-3">
            <CalendarClock className="size-8 shrink-0 text-muted-foreground" aria-hidden="true" />
            <div>
              <div data-slot="pqp-days" data-target={internal ? 'internal' : 'chrome'} className="text-3xl font-semibold tabular-nums">
                {internal
                  ? (targetDays == null ? '—' : targetDays > 0 ? t('pqp.targetDaysLeft', fmtNum(targetDays, lang))
                    : targetDays === 0 ? t('pqp.targetToday') : t('pqp.targetPassed', fmtNum(-targetDays, lang)))
                  : (days == null ? '—' : days > 0 ? t('pqp.daysLeft', fmtNum(days, lang)) : days === 0 ? t('pqp.today') : t('pqp.passed', fmtNum(-days, lang)))}
              </div>
              {internal && (
                <div data-slot="pqp-target-date" className="text-sm font-medium">{t('pqp.targetDeadline', fmtDate(internal, lang))}</div>
              )}
              <div className="text-sm text-muted-foreground">
                {t('pqp.deadline', fmtDate(data.deadline, lang))}
                {internal && days != null && (
                  <span data-slot="pqp-chrome-days"> · {days > 0 ? t('pqp.daysLeft', fmtNum(days, lang)) : days === 0 ? t('pqp.today') : t('pqp.passed', fmtNum(-days, lang))}</span>
                )}
              </div>
            </div>
          </div>
          <p data-slot="pqp-verdict" className="min-w-0 flex-1 basis-64 text-sm [overflow-wrap:anywhere]">
            {t(`pqp.verdict.${v}`, fmtNum(v === 'risk' ? data.levels?.RISK : data.levels?.CRITICAL, lang))}
          </p>
        </div>
        <div className="flex flex-col gap-2">
          <div data-slot="pqp-bar" role="img" aria-label={t('pqp.barAria',
            levelCounts(data).map((r) => `${t(`pqc.short.${r.level}`)} ${fmtNum(r.count, lang)}`).join(', '))}
            className="flex h-3 w-full overflow-hidden rounded-full bg-muted">
            {segs.map((s) => (
              <span key={s.level} data-level={s.level} className={cn('h-full', PQC_BAR[s.level])} style={{ width: `${s.pct}%` }} />
            ))}
          </div>
          <ul className="flex flex-wrap gap-x-4 gap-y-1 text-xs text-muted-foreground" aria-hidden="true">
            {levelCounts(data).map((r) => (
              <li key={r.level} className="flex items-center gap-1.5">
                <span className={cn('inline-block size-2.5 rounded-sm', PQC_BAR[r.level])} />
                {t(`pqc.short.${r.level}`)} · {fmtNum(r.count, lang)}
              </li>
            ))}
          </ul>
        </div>
      </CardContent>
    </Card>
  )
}

/** Haftalık değişim metni (paket H): "+3 bu hafta" / "−5 bu hafta" / "bu hafta değişmedi"; bilinmiyorsa boş. */
function weekDeltaText(delta, lang, t) {
  if (num(delta) == null) return ''
  if (delta === 0) return t('pqp.tileDeltaFlat')
  return delta > 0 ? t('pqp.tileDeltaUp', fmtNum(delta, lang)) : t('pqp.tileDeltaDown', fmtNum(-delta, lang))
}

const DELTA_TONE = { good: 'text-success', bad: 'text-destructive', neutral: '' }

function LevelTiles({ data, lang, t, onGo, trends = null }) {
  const total = num(data.total)
  return (
    <ul data-slot="pqp-tiles" className="grid grid-cols-2 gap-3 sm:grid-cols-3 @5xl/pqp:grid-cols-6">
      {levelCounts(data).map(({ level, count }) => {
        const active = (count || 0) > 0
        const pct = fmtPct(pctOf(count, total), lang)
        const tr = trends?.[level] || null
        const deltaText = tr ? weekDeltaText(tr.weekDelta, lang, t) : ''
        const tone = tr ? weekDeltaTone(level, tr.weekDelta) : 'neutral'
        const base = pct ? t('pqp.tileAriaPct', t(`pqc.level.${level}`), fmtNum(count, lang), pct)
          : t('pqp.tileAria', t(`pqc.level.${level}`), fmtNum(count, lang))
        return (
          <li key={level} className="min-w-0">
            <Button type="button" variant="outline" data-slot="pqp-tile" data-level={level} data-count={count ?? ''}
              onClick={() => onGo(level)}
              aria-label={deltaText ? t('pqp.tileAriaDelta', base, deltaText) : base}
              className={cn('flex h-full min-h-20 w-full min-w-0 flex-col items-start justify-start gap-1 whitespace-normal rounded-xl p-3 text-left',
                active ? PQC_TONE[level] : 'border-border bg-card text-muted-foreground')}>
              <span className="flex w-full min-w-0 flex-wrap items-end justify-between gap-x-2 gap-y-1">
                <span className="text-2xl font-semibold tabular-nums">{fmtNum(count, lang)}</span>
                {tr && <TileSpark values={tr.spark} />}
              </span>
              <span className="text-xs font-medium [overflow-wrap:anywhere]">{t(`pqc.short.${level}`)}</span>
              <span data-slot="pqp-tile-pct" className="text-xs font-medium tabular-nums">{pct}</span>
              {deltaText && (
                <span data-slot="pqp-tile-delta" data-tone={tone} aria-hidden="true"
                  className={cn('text-xs font-medium tabular-nums [overflow-wrap:anywhere]', DELTA_TONE[tone])}>{deltaText}</span>
              )}
            </Button>
          </li>
        )
      })}
    </ul>
  )
}

function CountRow({ label, count, total, lang, slot, code, tone }) {
  const pct = pctOf(count, total)
  return (
    <li data-slot={slot} data-code={code} className="flex min-w-0 flex-col gap-1">
      <div className="flex min-w-0 items-start justify-between gap-3 text-sm">
        <span className={cn('min-w-0 [overflow-wrap:anywhere]', !count && 'text-muted-foreground')}>{label}</span>
        <span className="shrink-0 tabular-nums font-medium">{fmtNum(count, lang)}</span>
      </div>
      <div className="h-1.5 w-full overflow-hidden rounded-full bg-muted" aria-hidden="true">
        {pct != null && pct > 0 && <span className={cn('block h-full', tone || 'bg-primary/70')} style={{ width: `${Math.max(1, pct)}%` }} />}
      </div>
    </li>
  )
}

function ReasonsCard({ data, lang, t }) {
  const total = num(data.total)
  const rows = reasonCounts(data)
  return (
    <Card data-slot="pqp-reasons" className="min-w-0">
      <CardHeader>
        <CardTitle className="flex items-center gap-2 text-base"><ListChecks className="size-4" aria-hidden="true" />{t('pqp.reasonsTitle')}</CardTitle>
        <CardDescription>{t('pqp.reasonsDesc')}</CardDescription>
      </CardHeader>
      <CardContent>
        <ul className="flex flex-col gap-3">
          {rows.map((r) => (
            <CountRow key={r.code} slot="pqp-reason" code={r.code} label={t(`pqc.reason.${r.code}`)} count={r.count}
              total={total} lang={lang}
              tone={r.code === 'CHROME_P256_CA' ? 'bg-destructive' : r.code === 'PRIVATE_PKI' ? 'bg-muted-foreground/50' : 'bg-orange-500'} />
          ))}
        </ul>
      </CardContent>
    </Card>
  )
}

function KexCard({ data, lang, t }) {
  const net = num(data.network_total)
  const tls = data.tls13 || {}
  const groups = Array.isArray(data.kex_groups) ? data.kex_groups : []
  return (
    <Card data-slot="pqp-kex" className="min-w-0">
      <CardHeader>
        <CardTitle className="flex items-center gap-2 text-base"><KeyRound className="size-4" aria-hidden="true" />{t('pqp.kexTitle')}</CardTitle>
        <CardDescription>{t('pqp.kexDesc')}</CardDescription>
      </CardHeader>
      <CardContent className="flex flex-col gap-4">
        <ul className="flex flex-col gap-3">
          <CountRow slot="pqp-tls13" code="yes" label={t('pqp.tls13Yes')} count={num(tls.yes)} total={net} lang={lang} tone="bg-success" />
          <CountRow slot="pqp-tls13" code="no" label={t('pqp.tls13No')} count={num(tls.no)} total={net} lang={lang} tone="bg-orange-500" />
          <CountRow slot="pqp-tls13" code="unknown" label={t('pqp.tls13Unknown')} count={num(tls.unknown)} total={net} lang={lang} tone="bg-muted-foreground/45" />
        </ul>
        <div>
          <h3 className="mb-2 text-sm font-medium">{t('pqp.groupsTitle')}</h3>
          {groups.length === 0 ? (
            <p className="text-sm text-muted-foreground">{t('pqp.groupsNone')}</p>
          ) : (
            <ul className="flex flex-wrap gap-2">
              {groups.map((g) => (
                <li key={g.group} data-slot="pqp-group">
                  <Badge variant="outline" className="h-auto whitespace-normal rounded-md font-mono text-xs [overflow-wrap:anywhere]">
                    {g.group} · {fmtNum(g.count, lang)}
                  </Badge>
                </li>
              ))}
            </ul>
          )}
          {num(data.kex_unknown) > 0 && (
            <p data-slot="pqp-kex-unknown" className="mt-2 text-xs text-muted-foreground">{t('pqp.groupsUnknown', fmtNum(data.kex_unknown, lang))}</p>
          )}
        </div>
      </CardContent>
    </Card>
  )
}

function ChainCard({ data, lang, t }) {
  const total = num(data.total)
  const ch = data.chain || {}
  const cas = Array.isArray(data.by_ca) ? data.by_ca : []
  const caMax = cas.reduce((m, c) => Math.max(m, num(c.count) || 0), 0)
  return (
    <Card data-slot="pqp-chain" className="min-w-0">
      <CardHeader>
        <CardTitle className="flex items-center gap-2 text-base"><Link2 className="size-4" aria-hidden="true" />{t('pqp.chainTitle')}</CardTitle>
        <CardDescription>{t('pqp.chainDesc')}</CardDescription>
      </CardHeader>
      <CardContent className="flex flex-col gap-4">
        <ul className="flex flex-col gap-3">
          <CountRow slot="pqp-chain-row" code="affected" label={t('pqp.chain.affected')} count={num(ch.affected)} total={total} lang={lang} tone="bg-destructive" />
          <CountRow slot="pqp-chain-row" code="ok" label={t('pqp.chain.ok')} count={num(ch.ok)} total={total} lang={lang} tone="bg-success" />
          <CountRow slot="pqp-chain-row" code="private" label={t('pqp.chain.private')} count={num(ch.private)} total={total} lang={lang} tone="bg-muted-foreground/50" />
          <CountRow slot="pqp-chain-row" code="unknown" label={t('pqp.chain.unknown')} count={num(ch.unknown)} total={total} lang={lang} tone="bg-muted-foreground/45" />
        </ul>
        <div>
          <h3 className="mb-2 text-sm font-medium">{t('pqp.casTitle')}</h3>
          {cas.length === 0 ? (
            <p data-slot="pqp-cas-none" className="text-sm text-muted-foreground">{t('pqp.casNone')}</p>
          ) : (
            <ul className="flex flex-col gap-2.5">
              {cas.map((c) => (
                <li key={c.name} data-slot="pqp-ca" className="flex min-w-0 flex-col gap-1 text-sm">
                  <div className="flex min-w-0 items-start justify-between gap-3">
                    <span className="min-w-0 font-mono text-xs [overflow-wrap:anywhere]">{c.name}</span>
                    <span className="shrink-0 tabular-nums">{fmtNum(c.count, lang)}</span>
                  </div>
                  {caMax > 0 && num(c.count) > 0 && (
                    <div className="h-1.5 w-full overflow-hidden rounded-full bg-muted" aria-hidden="true">
                      <span data-slot="pqp-ca-bar" className="block h-full rounded-full bg-destructive/70"
                        style={{ width: `${Math.max(2, (100 * num(c.count)) / caMax)}%` }} />
                    </div>
                  )}
                </li>
              ))}
            </ul>
          )}
          {num(data.by_ca_total) > cas.length && (
            <p className="mt-2 text-xs text-muted-foreground">{t('pqp.casMore', fmtNum(data.by_ca_total - cas.length, lang))}</p>
          )}
        </div>
      </CardContent>
    </Card>
  )
}

/**
 * Özel PKI envanteri (2026-12-12, paket F4): kökü Chrome Root Store'da OLMAYAN zincirler veren CA'ya göre. Bilgi amaçlı —
 * Chrome'un 15 Mart 2027 kuralı uygulanmaz; kurum kendi PQC geçişini planlar. Eski sunucu bloğu göndermez → çizilmez.
 */
function PrivatePkiCard({ data, lang, t }) {
  const v = privatePkiView(data)
  if (!v) return null
  return (
    <Card data-slot="pqp-private" className="min-w-0">
      <CardHeader>
        <CardTitle className="flex flex-wrap items-center gap-2 text-base">
          <Building2 className="size-4" aria-hidden="true" />{t('pqp.privTitle')}
          <Badge variant="secondary" data-slot="pqp-private-info" className="h-auto rounded-md whitespace-normal">
            {t('pqp.privInfo')}
          </Badge>
        </CardTitle>
        <CardDescription>{t('pqp.privDesc')}</CardDescription>
      </CardHeader>
      <CardContent className="flex flex-col gap-3">
        {v.total === 0 || v.groups.length === 0 ? (
          <p data-slot="pqp-private-none" className="text-sm text-muted-foreground">{t('pqp.privNone')}</p>
        ) : (
          <>
            <p data-slot="pqp-private-total" className="text-sm">{t('pqp.privTotal', fmtNum(v.total, lang))}</p>
            {v.pqSigned > 0 && (
              <p data-slot="pqp-private-pqsigned" className="text-sm text-muted-foreground [overflow-wrap:anywhere]">
                {t('pqp.privPqSignedTotal', fmtNum(v.pqSigned, lang))}
              </p>
            )}
            <ul className="grid gap-2 @3xl/pqp:grid-cols-2">
              {v.groups.map((g) => (
                <li key={g.key} data-slot="pqp-private-group" className="flex min-w-0 flex-col gap-1.5 rounded-lg border p-3">
                  <div className="flex min-w-0 items-start justify-between gap-3">
                    <span className="min-w-0 font-medium [overflow-wrap:anywhere]" title={g.issuerDn || undefined}>
                      {g.issuer || t('pqp.privUnknownCa')}
                    </span>
                    <span className="shrink-0 tabular-nums text-muted-foreground">{t('pqp.privCount', fmtNum(g.count, lang))}</span>
                  </div>
                  {g.pqSigned > 0 && (
                    <span className="flex">
                      <Badge variant="secondary" data-slot="pqp-private-group-pqsigned"
                        className="h-auto gap-1 rounded-md font-normal whitespace-normal [overflow-wrap:anywhere]">
                        <Atom className="size-3" aria-hidden="true" />{t('pqp.privPqSigned', fmtNum(g.pqSigned, lang))}
                      </Badge>
                    </span>
                  )}
                  {(g.teams.length > 0 || g.teamless > 0) && (
                    <span data-slot="pqp-private-teams" className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
                      {[...g.teams,
                        g.teamsMore > 0 ? t('pqp.privMore', fmtNum(g.teamsMore, lang)) : null,
                        g.teamless > 0 ? t('pqp.privTeamless', fmtNum(g.teamless, lang)) : null,
                      ].filter(Boolean).join(' · ')}
                    </span>
                  )}
                  {g.domains.length > 0 && (
                    <div className="flex min-w-0 flex-wrap items-center gap-x-3 gap-y-0.5">
                      {g.domains.map((d) => (
                        <Button key={d} variant="link" data-slot="pqp-private-domain"
                          className="h-auto min-h-8 min-w-0 shrink pointer-coarse:min-h-10 justify-start whitespace-normal p-0 text-left font-mono text-xs [overflow-wrap:anywhere]"
                          onClick={() => navigateTo('dashboard', { domain: d, open: 'cert' })}>
                          {d}
                        </Button>
                      ))}
                      {g.domainsMore > 0 && (
                        <span data-slot="pqp-private-domains-more" className="text-xs text-muted-foreground">
                          {t('pqp.privMore', fmtNum(g.domainsMore, lang))}
                        </span>
                      )}
                    </div>
                  )}
                </li>
              ))}
            </ul>
            {v.groupsMore > 0 && (
              <p data-slot="pqp-private-groups-more" className="text-xs text-muted-foreground">
                {t('pqp.privGroupsMore', fmtNum(v.groupsMore, lang))}
              </p>
            )}
          </>
        )}
      </CardContent>
    </Card>
  )
}

/** Takım listesi bu sayıdan uzunsa sayfalanır (panel ön ayarının en küçük boyutu). */
const TEAM_PAGE_MIN = PAGINATION_PRESETS.panel.sizeOptions[0]

/** Takım / katman sütunları: yüklenen sertifikalar (Uygulanmaz) da sütun — Toplam sütunlarının toplamına eşit. */
const TEAM_LEVELS = ['CRITICAL', 'RISK', 'PARTIAL', 'READY', 'UNKNOWN', 'NOT_APPLICABLE']

function LevelMini({ levels, lang, t }) {
  return (
    <span className="flex flex-wrap gap-1">
      {TEAM_LEVELS.map((l) => {
        const n = num(levels?.[l]) || 0
        if (!n) return null
        return (
          <Badge key={l} variant="outline" data-level={l}
            className={cn('h-auto rounded-md whitespace-normal text-[11px]', PQC_TONE[l])}>
            {t(`pqc.short.${l}`)} {fmtNum(n, lang)}
          </Badge>
        )
      })}
    </span>
  )
}

function TierCard({ data, lang, t }) {
  const tiers = Array.isArray(data.by_tier) ? data.by_tier : []
  return (
    <Card data-slot="pqp-tiers" className="min-w-0">
      <CardHeader>
        <CardTitle className="flex items-center gap-2 text-base"><Layers className="size-4" aria-hidden="true" />{t('pqp.tiersTitle')}</CardTitle>
        <CardDescription>{t('pqp.tiersDesc')}</CardDescription>
      </CardHeader>
      <CardContent>
        <ul className="flex flex-col gap-3">
          {tiers.map((r) => (
            <li key={r.tier ?? 'none'} data-slot="pqp-tier" data-tier={r.tier ?? ''} className="flex min-w-0 flex-col gap-1.5">
              <div className="flex items-center justify-between gap-3 text-sm">
                <span className="font-medium">{r.tier == null ? t('pqp.tierNone') : t('pqp.tier', r.tier)}</span>
                <span className="tabular-nums text-muted-foreground">{fmtNum(r.total, lang)}</span>
              </div>
              <LevelMini levels={r.levels} lang={lang} t={t} />
            </li>
          ))}
        </ul>
      </CardContent>
    </Card>
  )
}

/** Puan tonu → sınıf (paket F2). Yalnız 'met' (hedefte, bilinmeyen yok) yeşil; bilinmeyen soluk, hedef altı uyarı. */
const SCORE_TONE = {
  met: 'border-success/40 bg-success/15 text-success',
  partial: 'border-border bg-card text-foreground',
  below: 'border-warning/40 bg-warning/10 text-warning',
  unknown: 'border-border bg-muted text-muted-foreground',
}

function ScoreButton({ r, name, target, lang, t, onOpen, className }) {
  const tone = scoreTone(r.score, target, r.score_unknown)
  const label = r.score == null ? '—' : fmtNum(r.score, lang)
  return (
    <Button type="button" variant="outline" data-slot="pqp-team-score" data-tone={tone} data-score={r.score ?? ''}
      aria-label={t('pqp.score.openAria', name, r.score == null ? t('pqp.score.none') : r.score, target)}
      className={cn('h-auto min-h-9 gap-1.5 whitespace-normal px-2 tabular-nums pointer-coarse:min-h-10', SCORE_TONE[tone], className)}
      onClick={onOpen}>
      <TrendingUp aria-hidden="true" className="size-3.5" />{label}
    </Button>
  )
}

/** Paket K-D: takımın bitmemiş istisnası olan sertifika sayısı (sunucu `accepted`; yoksa / 0 → çizilmez). */
function TeamAcceptedNote({ row, lang, t }) {
  const n = num(row?.accepted)
  if (!n) return null
  return (
    <p data-slot="pqp-team-accepted" className="m-0 mt-1 text-xs text-muted-foreground [overflow-wrap:anywhere]">
      {t('pqx.teamAccepted', fmtNum(n, lang))}
    </p>
  )
}

function TeamsCard({ data, lang, t, scope, onGo }) {
  const [ref, width] = useElementWidth()
  const rows = Array.isArray(data.by_team) ? data.by_team : []
  // Takım hazırlık puanı (paket F2): eski sunucu `score` göndermez → sütun çizilmez
  const scored = rows.some((r) => Object.prototype.hasOwnProperty.call(r, 'score'))
  const target = teamTargetOf(data)
  const [trend, setTrend] = useState(null)
  const org = data.score && typeof data.score === 'object' ? data.score : null
  const table = !width || width >= PQC_TEAM_TABLE_MIN_PX
  const name = (r) => r.team_id == null ? t('pqp.teamNone') : (r.team_name || t('pqp.teamUnnamed'))
  // takım bağlantısı yalnız takımla süzer: tablodaki satır sayısı bu satırın Toplam'ına eşit (en kötü seviye önce sıralı)
  const link = (r) => onGo(allLink({ teamId: r.team_id, teamless: r.team_id == null, scope }))
  // Takım sıralaması (paket G3): yalnız puan taşıyan sunucuda; görünüm URL'de (pqp_tv=rank). Anahtar kullanıcının SEÇİMİNİ
  // izler: puanın henüz okunmadığı / gelmediği an (yükleme, puansız yanıt) onu silmez — yalnız "Seviyeler" seçimi siler
  // Paket H: üçüncü görünüm "Isı haritası" (pqp_tv=heat) — takım × seviye; her sunucuda (puan gerekmez)
  const [tview, setTview] = useState(() => {
    const v = readUrlParam('pqp_tv')
    return v === 'rank' || v === 'heat' ? v : 'levels'
  })
  useUrlQuerySync({ pqp_tv: tview === 'rank' || tview === 'heat' ? tview : null }, { debounceMs: 0 })
  const ranking = scored && tview === 'rank'
  const heat = tview === 'heat'
  const viewOptions = [
    { value: 'levels', label: t('pqp.rank.viewLevels') },
    { value: 'heat', label: t('pqp.rank.viewHeat') },
    ...(scored ? [{ value: 'rank', label: t('pqp.rank.viewRank') }] : []),
  ]
  const cellGo = (r, level) => onGo(allLink({ teamId: r.teamId, teamless: r.teamId == null, level, scope }))
  const scoreCell = (r) => <ScoreButton r={r} name={name(r)} target={target} lang={lang} t={t} onOpen={() => setTrend(r)} />
  // Seviye görünümü sayfalı (paket H): yüzlerce takımlı kapsamda kart tek seferde yüzlerce satır çizmez
  const pager = usePagination(rows, { listKey: 'pqp-teams', preset: 'panel', resetDeps: [scope] })
  const paged = rows.length > TEAM_PAGE_MIN
  return (
    <Card data-slot="pqp-teams" data-view={ranking ? 'rank' : heat ? 'heat' : 'levels'} className="min-w-0">
      <CardHeader>
        <CardTitle className="text-base">{t('pqp.teamsTitle')}</CardTitle>
        <CardDescription>{t('pqp.teamsDesc')}</CardDescription>
        {scored && (
          <p data-slot="pqp-score-summary" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
            {t('pqp.score.summary', org?.score == null ? '—' : fmtNum(org.score, lang), target, fmtDate(data.team_target_date || data.deadline, lang))}
            {num(org?.unknown) > 0 && ` ${t('pqp.score.unknownNote', fmtNum(org.unknown, lang))}`}
          </p>
        )}
        {rows.length > 0 && (
          <div data-slot="pqp-teams-view" className="flex min-w-0">
            <SegmentedControl value={ranking ? 'rank' : heat ? 'heat' : 'levels'}
              onChange={(v) => setTview(v === 'rank' || v === 'heat' ? v : 'levels')} ariaLabel={t('pqp.rank.view')}
              className="max-w-full flex-wrap" options={viewOptions} />
          </div>
        )}
      </CardHeader>
      <CardContent ref={ref} data-layout={table ? 'table' : 'cards'}>
        {rows.length === 0 ? <p className="text-sm text-muted-foreground">{t('pqp.teamsNone')}</p> : heat ? (
          <TeamHeatmap data={data} lang={lang} name={(r) => (r.teamId == null ? t('pqp.teamNone') : (r.name || t('pqp.teamUnnamed')))}
            onCell={cellGo} />
        ) : ranking ? (
          <TeamRanking data={data} t={t} lang={lang} target={target} name={name} tableMinPx={PQC_TEAM_TABLE_MIN_PX}
            renderScore={scoreCell} />
        ) : table ? (
          <Table className="table-fixed">
            <TableHeader>
              <TableRow>
                <TableHead className={cn(scored ? 'w-[24%]' : 'w-[30%]', 'whitespace-normal')}>{t('pqp.colTeam')}</TableHead>
                {TEAM_LEVELS.map((l) => (
                  <TableHead key={l} className={cn(scored ? 'w-[9%]' : 'w-[10%]', 'whitespace-normal text-right')}>{t(`pqc.short.${l}`)}</TableHead>
                ))}
                <TableHead className={cn(scored ? 'w-[9%]' : 'w-[10%]', 'whitespace-normal text-right')}>{t('pqp.colTotal')}</TableHead>
                {scored && <TableHead className="w-[13%] whitespace-normal text-right">{t('pqp.score.col')}</TableHead>}
              </TableRow>
            </TableHeader>
            <TableBody>
              {pager.pageItems.map((r) => (
                <TableRow key={r.team_id ?? 'none'} data-slot="pqp-team" data-team={r.team_id ?? ''}>
                  <TableCell className="whitespace-normal">
                    <div className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1">
                      <Button variant="link" className="h-auto min-h-9 min-w-0 shrink pointer-coarse:min-h-10 justify-start whitespace-normal p-0 text-left [overflow-wrap:anywhere]"
                        data-slot="pqp-team-link" onClick={() => link(r)}>{name(r)}</Button>
                      <PqcTeamPaceBadge pace={teamPaceOf(data.team_pace, r.team_id)} teamName={name(r)} lang={lang} t={t} />
                    </div>
                    <TeamAcceptedNote row={r} lang={lang} t={t} />
                  </TableCell>
                  {TEAM_LEVELS.map((l) => (
                    <TableCell key={l} className={cn('text-right tabular-nums', !(r.levels?.[l]) && 'text-muted-foreground')}>
                      {fmtNum(r.levels?.[l], lang)}
                    </TableCell>
                  ))}
                  <TableCell className="text-right tabular-nums font-medium">{fmtNum(r.total, lang)}</TableCell>
                  {scored && (
                    <TableCell className="text-right">
                      <ScoreButton r={r} name={name(r)} target={target} lang={lang} t={t} onOpen={() => setTrend(r)} />
                    </TableCell>
                  )}
                </TableRow>
              ))}
            </TableBody>
          </Table>
        ) : (
          <ul className="grid gap-2 @xl/pqp:grid-cols-2">
            {pager.pageItems.map((r) => (
              <li key={r.team_id ?? 'none'} data-slot="pqp-team" data-team={r.team_id ?? ''}
                className="flex min-w-0 flex-col gap-2 rounded-lg border p-3">
                <div className="flex min-w-0 items-start justify-between gap-2">
                  <Button variant="link" className="h-auto min-h-10 min-w-0 shrink justify-start whitespace-normal p-0 text-left [overflow-wrap:anywhere]"
                    data-slot="pqp-team-link" onClick={() => link(r)}>{name(r)}</Button>
                  <span className="shrink-0 pt-2 text-sm tabular-nums text-muted-foreground">{fmtNum(r.total, lang)}</span>
                </div>
                <LevelMini levels={r.levels} lang={lang} t={t} />
                {teamPaceOf(data.team_pace, r.team_id) && (
                  <div className="flex min-w-0 flex-wrap items-center gap-2">
                    <PqcTeamPaceBadge pace={teamPaceOf(data.team_pace, r.team_id)} teamName={name(r)} lang={lang} t={t} />
                  </div>
                )}
                <TeamAcceptedNote row={r} lang={lang} t={t} />
                {scored && (
                  <div className="flex min-w-0 flex-wrap items-center gap-2 text-xs text-muted-foreground">
                    <span>{t('pqp.score.col')}:</span>
                    <ScoreButton r={r} name={name(r)} target={target} lang={lang} t={t} onOpen={() => setTrend(r)} />
                  </div>
                )}
              </li>
            ))}
          </ul>
        )}
        {!ranking && !heat && paged && <div className="mt-3"><PaginationBar {...pager} /></div>}
        {trend && (
          <Suspense fallback={null}>
            <PqcTeamTrendDialog team={trend} scope={scope} target={target} lang={lang} onClose={() => setTrend(null)} />
          </Suspense>
        )}
      </CardContent>
    </Card>
  )
}

function ActionsCard({ data, lang, t, scope, onGo, canPlan = () => false, onPlan, canAccept = NO_PLAN, onAccept, targetDate = null, today = null }) {
  // Sıra (paket G3): Seviye (sunucu `top`) | Öncelik (`top_by_priority`; eski sunucuda `top` istemcide sıralanır)
  const [sort, setSort] = useState(() => (readUrlParam('pqp_sort') === 'priority' ? 'priority' : 'level'))
  useUrlQuerySync({ pqp_sort: sort === 'priority' ? 'priority' : null }, { debounceMs: 0 })
  const levelRows = Array.isArray(data.top) ? data.top : []
  const rows = sort === 'priority' && Array.isArray(data.top_by_priority) ? data.top_by_priority : levelRows
  // "Nasıl düzeltilir" (2026-12-12, paket F1): satırın kendi seviyesi / nedenleri / P-256 halkasıyla rehber penceresi
  const [fix, setFix] = useState(null)
  // Yenileme planı (paket F2): alan yoksa (eski sunucu) plan satırı çizilmez; 'unavailable' → "okunamadı", asla "plan yok"
  const planSupported = typeof data.renewal_plans === 'string'
  const known = plansKnown(data)
  const cp = known && data.critical_plans && typeof data.critical_plans === 'object' ? data.critical_plans : null
  const planFor = (r) => (planSupported ? {
    plan: planOf(r, known),
    canPlan: canPlan(r),
    onPlan: () => { setFix(null); onPlan?.(r) },
  } : null)
  return (
    <Card data-slot="pqp-actions" className="min-w-0">
      <CardHeader>
        <CardTitle className="text-base">{t('pqp.actionsTitle')}</CardTitle>
        <CardDescription>{t('pqp.actionsDesc')}</CardDescription>
        {cp && num(data.levels?.CRITICAL) > 0 && (
          <p data-slot="pqp-plan-summary" data-late={num(cp.after_deadline) > 0 ? 'true' : 'false'}
            className={cn('m-0 text-xs [overflow-wrap:anywhere]', num(cp.after_deadline) > 0 ? 'text-warning' : 'text-muted-foreground')}>
            {t('pqp.plan.summary', fmtNum(cp.planned, lang), fmtNum(cp.unplanned, lang), fmtNum(cp.after_deadline, lang))}
          </p>
        )}
        {planSupported && !known && (
          <p data-slot="pqp-plan-unknown" className="m-0 text-xs text-muted-foreground">{t('pqp.plan.unavailable')}</p>
        )}
        <HndlSummary data={data} t={t} lang={lang} />
        {levelRows.length > 0 && Array.isArray(data.top_by_priority) && <ActionSortSwitch value={sort} onChange={(v) => setSort(v === 'priority' ? 'priority' : 'level')} t={t} />}
      </CardHeader>
      <CardContent className="flex flex-col gap-3">
        {rows.length === 0 ? (
          <p data-slot="pqp-actions-none" className="text-sm text-muted-foreground">{t('pqp.actionsNone')}</p>
        ) : (
          <ul className="flex flex-col divide-y">
            {rows.map((r) => { const fixIn = fixInputFromRow(r); const why = reasonTexts(t, r.reasons); return (
              <li key={`${r.domain}:${r.port ?? ''}`} data-slot="pqp-action" data-level={r.level}
                className="flex min-w-0 flex-wrap items-start gap-x-3 gap-y-1 py-2.5">
                <div className="flex min-w-0 flex-1 basis-56 flex-col gap-1">
                  <Button variant="link" data-slot="pqp-action-open"
                    className="h-auto min-h-9 min-w-0 shrink pointer-coarse:min-h-10 justify-start whitespace-normal p-0 text-left font-mono text-sm [overflow-wrap:anywhere]"
                    onClick={() => navigateTo('dashboard', { domain: r.domain, open: 'cert' })}>
                    {r.domain}{r.port && r.port !== 443 ? `:${r.port}` : ''}
                  </Button>
                  <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
                    {[r.team_name || (r.team_id == null ? t('pqp.teamNone') : null),
                      r.tier != null ? t('pqp.tier', r.tier) : null,
                      r.issuer_cn].filter(Boolean).join(' · ')}
                  </span>
                  {why.length > 0 && (
                    <span data-slot="pqp-action-reasons" className="text-xs [overflow-wrap:anywhere]">{why.join(' ')}</span>
                  )}
                  <PriorityBadges row={r} t={t} lang={lang} />
                  <RenewalRowBadges row={r} t={t} lang={lang} />
                  {r.exception?.expired === true && (
                    <div className="flex min-w-0 flex-wrap">
                      <Badge variant="outline" data-slot="pqp-action-exception-expired"
                        className={cn(BADGE_WRAP, 'border-warning/40 text-warning')}>
                        {t('pqx.expiredBadge', fmtDate(r.exception.end_date, lang))}
                      </Badge>
                    </div>
                  )}
                  {planSupported && known && (
                    <PqcPlanBlock variant="row" plan={planOf(r, known)} level={r.level} canPlan={canPlan(r)}
                      onPlan={() => onPlan?.(r)} domain={r.domain} />
                  )}
                </div>
                <div className="flex min-w-0 max-w-full shrink-0 flex-wrap items-center gap-2">
                  <PqcBadge cert={{ pqc_level: r.level, pqc_reasons: r.reasons }} rowLabel={r.domain}
                    onOpenDetail={() => navigateTo('dashboard', { domain: r.domain, open: 'cert' })} />
                  {fixIn && (
                    <Button type="button" variant="outline" size="sm" data-slot="pqp-action-fix"
                      aria-label={t('pqc.fix.openFor', r.domain)}
                      className="h-auto min-h-8 whitespace-normal pointer-coarse:min-h-10"
                      onClick={() => setFix({ input: fixIn, row: r })}>
                      <Wrench aria-hidden="true" />{t('pqc.fix.open')}
                    </Button>
                  )}
                  {onAccept && canAccept(r) && (
                    <Button type="button" variant="outline" size="sm" data-slot="pqp-action-accept"
                      aria-label={t('pqx.acceptFor', r.domain)}
                      className="h-auto min-h-8 whitespace-normal pointer-coarse:min-h-10"
                      onClick={() => onAccept(r)}>
                      <ShieldCheck aria-hidden="true" />{t('pqx.accept')}
                    </Button>
                  )}
                  {r.level === 'CRITICAL' && (
                    <PqcReminderButton domain={r.domain} teamId={r.team_id ?? null} targetDate={targetDate} today={today} compact />
                  )}
                </div>
              </li>
            ) })}
          </ul>
        )}
        {data.top_truncated && (
          <p data-slot="pqp-actions-more" className="text-xs text-muted-foreground">
            {t('pqp.actionsMore', fmtNum(rows.length, lang), fmtNum(data.top_total, lang))}
          </p>
        )}
        <div>
          <Button variant="outline" data-slot="pqp-actions-all" onClick={() => onGo(allLink({ scope }))}>
            {t('pqp.openAll')}<ArrowRight aria-hidden="true" />
          </Button>
        </div>
      </CardContent>
      <PqcFixDialog open={fix != null} onClose={() => setFix(null)} input={fix?.input} plan={fix ? planFor(fix.row) : null} />
    </Card>
  )
}
