import { useState, useEffect, useCallback, useRef, useMemo, lazy, Suspense } from 'react'
import { Activity, ChevronRight, Database, Globe, HeartPulse, Plug, Radar, Rocket, Server, TrendingUp, Users, Zap } from 'lucide-react'
import { api } from '../../api/client'
import { errorInfoOf } from '../../utils/errorMessages.js'
import { formatPercent } from '../../i18n/dateLocale.js'
import { useT } from '../../i18n/index.jsx'
import { useDialog } from '../ui/Dialog.jsx'
import { useVisibleInterval } from '../../hooks/useVisibleInterval'
import { useIsMobile } from '../../hooks/use-mobile.js'
import { usePermissions } from '../../contexts/PermissionsProvider.jsx'
import { useGlobalAdmin } from './useGlobalAdmin.js'
import { readUrlParam } from '../../hooks/useUrlQuerySync.js'
import { LoadingBlock } from '../ui/Progress.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import LazySection from '../ui/LazySection.jsx'
import { Button } from '@/components/shadcn/button'
import { Card } from '@/components/shadcn/card'
import { SECTION_KEYS, deriveOverall, deriveKpis, sectionLevels, executorStats, poolStats, heartbeatState, relTime, formatDurationShort, scanPollStep } from './health/healthModel.js'
import { HealthSection, HealthSkeleton } from './health/HealthParts.jsx'
import { HealthStatusBanner, HealthStickyBar, HealthKpiGrid } from './health/HealthStatusBanner.jsx'
import SystemSection from './health/SystemSection.jsx'
import SchedulerSection from './health/SchedulerSection.jsx'
import IntegrationsSection from './health/IntegrationsSection.jsx'
import HeartbeatSection from './health/HeartbeatSection.jsx'
import HttpSection from './health/HttpSection.jsx'
import WatchdogSection from './health/WatchdogSection.jsx'   // Kendi kendini izleme (2026-10-11)
import ErrorBoundary from '../ErrorBoundary.jsx'
// Metrikler (2026-10-13): pod başına dakikalık kalıcı örnekler — tam sayfa alt görünüm, ilk açılışta yüklenir
const MetricsView = lazy(() => import('./metrics/MetricsView.jsx'))
// Ağır alt parçalar TEMBEL (2026-11-06, performans PF4 O3): gönderim günlükleri, kullanıcı / veritabanı panelleri ve
// pencereler yalnız açılınca indirilir — Sistem Sağlığı ilk açılışta yalnız özet + bölüm başlıklarını yükler.
const ChartModal = lazy(() => import('./ChartModal.jsx'))
const HeartbeatHistoryModal = lazy(() => import('./HeartbeatHistoryModal.jsx'))
const SmtpLogView = lazy(() => import('./SmtpLogView.jsx'))   // SMTP Gönderim Logu v2 — tam sayfa alt görünüm (2026-09-19)
const PushLogView = lazy(() => import('./PushLogView.jsx'))   // Webhook Push Gönderim Logu — tam sayfa alt görünüm (2026-09-19)
const UserActivityPanel = lazy(() => import('./useractivity/UserActivityPanel.jsx'))   // Kullanıcı / Oturum paneli
const DbAnalyticsPanel = lazy(() => import('./DbAnalyticsPanel.jsx'))   // Veritabanı Analitiği (2026-09-26 yeniden tasarım)
const DbGrowthSection = lazy(() => import('./dbgrowth/DbGrowthSection.jsx'))   // Veritabanı büyümesi (2026-11-13) — yalnız bölüm açılınca
const WeeklyAvailLogsModal = lazy(() => import('./health/WeeklyAvailLogsModal.jsx'))
const HttpExplorerModal = lazy(() => import('./httpmetrics/HttpExplorerModal.jsx'))   // İstek Gezgini penceresi (gezgin içeride tembel yüklenir)
const DeploymentHistoryPanel = lazy(() => import('./DeploymentHistoryPanel.jsx'))   // yalnız bölüm açılınca

/**
 * Sistem Sağlığı (2026-09-27 yeniden tasarım — operasyon durum konsolu).
 *
 * Üstte genel durum bandı (Sağlıklı / Bozulma / Kritik + sebepler → bölüme atlar) ve KPI ızgarası (tıklanınca ilgili
 * bölüm açılır ve oraya kaydırılır); altında katlanır bölümler (ui/CollapsibleSection, `?sec=` derin bağlantısı,
 * `sm:tab-params` olayı). Seviye kararları `health/healthModel.js`'te (saf), parçalar `health/*`. Bölümler:
 * Uygulama ve JVM · Zamanlayıcı ve yürütücüler · Veritabanı (DbAnalyticsPanel) · Entegrasyonlar · Heartbeat ·
 * HTTP istekleri · Kullanıcı/Oturum · Sürüm & Dağıtım (EN SONDA, 2026-09-11 kararı; not en altta 2026-09-12).
 */
const SECTION_META = {
  watchdog: { icon: Radar, label: 'wd.section' },
  sys: { icon: Server, label: 'health.sectionApp' },
  sched: { icon: Zap, label: 'health.sectionSched' },
  db: { icon: Database, label: 'health.dbTitle' },
  dbgrowth: { icon: TrendingUp, label: 'dbg.section' },
  integrations: { icon: Plug, label: 'health.sectionIntegrations' },
  heartbeat: { icon: HeartPulse, label: 'health.hbTitle' },
  http: { icon: Globe, label: 'http.shortTitle' },
  users: { icon: Users, label: 'uact.section' },
  releases: { icon: Rocket, label: 'deploy.section' },
}
const ORDER = ['watchdog', 'sys', 'sched', 'db', 'dbgrowth', 'integrations', 'heartbeat', 'http', 'users', 'releases']

function initialSection() {
  const sec = readUrlParam('sec', '')
  if (SECTION_KEYS.includes(sec)) return sec
  // Paylaşılan bir kullanıcı-etkinliği bağlantısı (u_* süzgeçleri) o bölümü açık getirir (QA ISSUE-001).
  try { return [...new URLSearchParams(window.location.search).keys()].some((k) => k.startsWith('u_')) ? 'users' : null } catch { return null }
}

export default function SystemHealth({ systemRole, globalAdmin: globalAdminProp, username, preFilterDomain, openSmtpModalOnLoad, onSmtpPreFilterConsumed }) {
  const isAdmin = systemRole === 'ADMIN'
  // Theme G (20.165.1): global-yalnız eylemler (zorla tarama, kilit bırakma, heartbeat, oturum sonlandırma, SMTP yeniden
  // gönder, push yeniden kuyruk) `systemRole === 'ADMIN'` ile DEĞİL — kapsamlı müdür de ADMIN ama sunucu 403 verir.
  // App prop'u verir; yoksa `scope.global_admin` (K1); bilinmiyorsa gizli.
  const globalAdmin = useGlobalAdmin(globalAdminProp)
  // 2026-09-19 (ürün kararı): HER bölüm her kademeye açık — Kullanıcı/Oturum da. Yazma (anomali onayı, oturum
  // sonlandırma) global admin / AUDIT'te kalır.
  const canViewUserActivity = true
  const canActUserActivity = !!globalAdmin || systemRole === 'AUDIT'
  const t = useT()
  const isMobile = useIsMobile()
  const { showConfirm } = useDialog()
  const { canView: canViewRes, canEdit: canEditRes, canExecute: canExecRes } = usePermissions()
  const canViewReleases = canViewRes('release_history.read')
  // Sürüm geçmişi yazma (DeploymentHistoryController.requireEdit): yetki + kapsamlı müdür DEĞİL (bootstrap admin global)
  const canEditReleases = canEditRes('release_history.edit') && !(isAdmin && !globalAdmin)

  const [health, setHealth] = useState(null)
  const [metrics, setMetrics] = useState([])
  const [metricsPod, setMetricsPod] = useState(null)   // JVM grafiklerini yanıtlayan pod (çok pod R2b, MP-37a) — ayrı istek
  const [httpMetrics, setHttpMetrics] = useState(null)
  const [userActivity, setUserActivity] = useState(null)
  const [configChecks, setConfigChecks] = useState(null)   // yapılandırma sağlığı (LDAP) — yalnız global admin
  const [watchdog, setWatchdog] = useState(null)           // kendi kendini izleme (2026-10-11)
  const [watchdogError, setWatchdogError] = useState(null)
  const canActSystem = canExecRes('system_health.actions')
  // İnceleme 2026-12-24: global-yalnız eylemler sunucunun matris yetkisini de ister (SmtpLogView / PushLogView ile aynı kural)
  // — yetkisi kapatılmış global yönetici 403 alacağı düğmeyi görmez.
  const canForceRun = !!globalAdmin && canExecRes('scheduler.run')
  const canForceRelease = !!globalAdmin && canExecRes('system_health.scheduler_lock')
  const canRefreshHeartbeat = !!globalAdmin && canActSystem
  const canTerminateSession = !!globalAdmin && canExecRes('system_health.terminate')
  const [loadErrors, setLoadErrors] = useState({ health: false, metrics: false, http: false, users: false, watchdog: false })
  const [loading, setLoading] = useState(true)
  const [refreshing, setRefreshing] = useState(false)
  const [paused, setPaused] = useState(false)
  const [lastChecked, setLastChecked] = useState(null)
  const [msg, setMsg] = useState(null)

  const [openSection, setOpenSection] = useState(initialSection)
  const sectionRefs = useRef({})
  // Tek açık bölüm: alttaki bir bölüm açılınca üstteki kapanır ve dokunulan başlık yukarı kayıp gözden kaçıyordu
  // (2026-10-09) → AÇILAN bölümün başlığı görünüme getirilir (goSection gibi; azaltılmış harekette animasyonsuz).
  // Açık mı, kabuk çizildikten sonra bölümün Collapsible kökünden okunur — kapatılan bölüm için kaydırma yok.
  const toggleSection = useCallback((key) => {
    setOpenSection((prev) => (prev === key ? null : key))
    setTimeout(() => {
      try {
        const el = sectionRefs.current[key]
        if (el?.querySelector?.(':scope > [data-state]')?.getAttribute('data-state') !== 'open') return
        const reduce = window.matchMedia?.('(prefers-reduced-motion: reduce)')?.matches
        el.scrollIntoView?.({ behavior: reduce ? 'auto' : 'smooth', block: 'start' })
      } catch { /* jsdom */ }
    }, 30)
  }, [])
  /** KPI / sebep tıklaması: bölümü aç ve oraya kaydır. */
  const goSection = useCallback((key) => {
    setOpenSection(key)
    setTimeout(() => { try { sectionRefs.current[key]?.scrollIntoView?.({ behavior: 'smooth', block: 'start' }) } catch { /* jsdom */ } }, 30)
  }, [])

  const [poolCardRefreshing, setPoolCardRefreshing] = useState(false)
  const [poolLastRefreshed, setPoolLastRefreshed] = useState(null)
  const [uactRefreshing, setUactRefreshing] = useState(false)
  const [hbRefreshing, setHbRefreshing] = useState(false)
  const [hbModalOpen, setHbModalOpen] = useState(false)
  const [releasing, setReleasing] = useState(false)
  const [triggering, setTriggering] = useState(false)
  const fastPollRef = useRef(null)   // { timer } — tarama hızlı yoklamasının KUŞAĞI (null = durdu)
  const watchdogRef = useRef(null)   // id ref'te: iptal edilebilir, unmount'ta temizlenir, kuşak kontrolü
  const pollState = useRef({ seenLive: false })
  const [modalChart, setModalChart] = useState(null)
  const [httpExp, setHttpExp] = useState(null)   // İstek Gezgini: null = kapalı | { endpoint? } (bölümden bir uçla açılış)
  const [waLogsModal, setWaLogsModal] = useState(false)

  // SMTP / Push tam sayfa alt görünümleri (`?view=smtp|push`, süzgeçler `m_*` / `p_*`).
  const [view, setView] = useState(() => { const v = readUrlParam('view', ''); return v === 'smtp' || v === 'push' || v === 'metrics' ? v : null })
  const [metricsInitial, setMetricsInitial] = useState(() => ({ range: readUrlParam('mx_range', ''), pod: readUrlParam('mx_pod', '') }))
  const [smtpPeriod, setSmtpPeriod] = useState('7d')
  const [smtpInitial, setSmtpInitial] = useState(null)
  const [pushPeriod, setPushPeriod] = useState('7d')
  const [pushKpi, setPushKpi] = useState(null)
  const [pushKpiFailed, setPushKpiFailed] = useState(false)   // özet okunamadı (null = henüz gelmedi ile ayrılır)
  const loadPushKpiRef = useRef(null)                          // refreshNow, aşağıda tanımlanan özet yükleyicisini çağırır
  const [pushInitial, setPushInitial] = useState(null)

  // Veritabanı analitiği: pencere (1/7/30) + payload — bölüm açılınca / pencere değişince
  const [dbDays, setDbDays] = useState(7)
  const [dbData, setDbData] = useState(null)
  const [dbLoading, setDbLoading] = useState(false)
  const [dbError, setDbError] = useState(null)
  const [dbUpdatedAt, setDbUpdatedAt] = useState(null)
  // BF2: pencere seçici yüklenirken açık — 7 → 30 → 1 hızlı tıklanınca ağır 30 günlük yanıt EN SON gelip "1 gün"
  // seçiliyken 30 günlük kovaları çiziyordu. Yalnız EN SON isteğin yanıtı + bayrak temizliği uygulanır.
  const dbSeq = useRef(0)

  // Aynı sekmedeyken App `sec`/`view` param'larını olayla iletir (çipten "Dağıtım geçmişi", SMTP derin bağlantısı).
  useEffect(() => {
    const on = (e) => {
      const s = e?.detail?.sec; if (SECTION_KEYS.includes(s)) setOpenSection(s)
      if (e?.detail?.view === 'smtp') {
        const d = e.detail
        setSmtpInitial({ range: d.m_range, status: d.m_status, domain: d.m_domain, recipient: d.m_rcpt, teamId: d.m_team, errorClass: d.m_cls, q: d.m_q })
        setView('smtp')
      }
      if (e?.detail?.view === 'push') {
        const d = e.detail
        setPushInitial({ range: d.p_range, status: d.p_status, username: d.p_user, teamId: d.p_team, errorClass: d.p_cls, level: d.p_level, q: d.p_q })
        setView('push')
      }
      if (e?.detail?.view === 'metrics') {
        setMetricsInitial({ range: e.detail.mx_range || '', pod: e.detail.mx_pod || '' })
        setView('metrics')
      }
    }
    window.addEventListener('sm:tab-params', on)
    return () => window.removeEventListener('sm:tab-params', on)
  }, [])

  // Bayat yanıt koruması (inceleme 2026-12-24): yavaş bir tur, sonra başlayan turun (ya da tarama hızlı yoklamasının) verisini
  // EZMEZ. `loadSeq` = tam tur; `healthSeq` = sağlık verisini yazan HER istek (tam tur, hızlı yoklama, havuz tazeleme) — yalnız
  // EN SON başlayan isteğin sağlık yanıtı uygulanır.
  const loadSeq = useRef(0)
  const healthSeq = useRef(0)
  const load = useCallback(async () => {
    const my = ++loadSeq.current
    const healthTok = ++healthSeq.current
    // allSettled: bir uç çökse de diğerleri yüklensin; her bölüm kendi hatasını loadErrors üzerinden gösterir.
    const [healthRes, metricsRes, httpRes, uactRes, cfgRes, wdRes] = await Promise.allSettled([
      api.admin.getSystemHealth(),
      api.admin.getMetrics(),
      api.admin.getHttpMetrics(),
      canViewUserActivity ? api.admin.getUserActivity() : Promise.resolve(null),
      // Yapılandırma sağlığı ucu global yöneticiye açık (settings.general edit); LDAP kartı yalnız oradan beslenir.
      globalAdmin ? api.admin.getConfigHealth() : Promise.resolve(null),
      api.admin.getWatchdog(),
    ])
    if (my !== loadSeq.current) return   // daha yeni bir tur başladı — sonucu onun yazılır (geç gelen eski tur değil)
    const errs = { health: false, metrics: false, http: false, users: false, watchdog: false }
    let anyOk = false
    if (healthRes.status === 'fulfilled' && healthRes.value?.success) {
      anyOk = true
      if (healthTok === healthSeq.current) { setHealth(healthRes.value.data); setPoolLastRefreshed(new Date()) }
    } else { errs.health = true }
    if (metricsRes.status === 'fulfilled' && metricsRes.value?.success) {
      anyOk = true
      setMetrics(metricsRes.value.data)
      setMetricsPod(metricsRes.value.served_by_pod || metricsRes.value.served_by || null)
    } else errs.metrics = true
    if (httpRes.status === 'fulfilled' && httpRes.value?.success) { anyOk = true; setHttpMetrics(httpRes.value.data) }
    else errs.http = true
    if (canViewUserActivity) {
      if (uactRes.status === 'fulfilled' && uactRes.value?.success) { anyOk = true; setUserActivity(uactRes.value.data) }
      else errs.users = true
    }
    if (globalAdmin && cfgRes.status === 'fulfilled' && cfgRes.value?.success) {
      const checks = cfgRes.value.data?.checks
      setConfigChecks(Array.isArray(checks) ? checks : null)
    }
    if (wdRes.status === 'fulfilled' && wdRes.value?.success) { anyOk = true; setWatchdog(wdRes.value.data); setWatchdogError(null) }
    else {
      // Uç yok (eski sürüm) ya da yetkisiz → bölüm yok. Başka her hata (ağ, 5xx) GÖRÜNÜR: bölüm hata bandıyla çizilir, genel
      // bant ve "yüklenemedi" şeridi söyler (inceleme 2026-12-24 — eskiden bölüm sessizce kayboluyordu).
      const st = wdRes.status === 'fulfilled' ? errorInfoOf(wdRes.value)?.status : undefined
      if (st === 403 || st === 404 || st === 405) { setWatchdog(null); setWatchdogError(null) }
      else {
        errs.watchdog = true
        setWatchdogError(wdRes.status === 'fulfilled' ? (wdRes.value?.error || true) : (wdRes.reason?.message || true))
      }
    }
    setLoadErrors(errs)
    // "Son kontrol" yalnız en az bir parça gerçekten okunduysa ilerler — her şey düştüyse eski zaman kalır
    if (anyOk) setLastChecked(new Date())
    setLoading(false)
  }, [canViewUserActivity, globalAdmin])

  // Gizli sekmede polling durur; Duraklat → aralık kapanır. Alt görünüm (SMTP / push günlüğü, metrikler) açıkken ana sayfanın
  // 6 uçlu turu da durur (görünmeyen sayfa için yük yok); dönüşte aralık yeniden kurulur ve hemen bir tur atılır.
  useVisibleInterval(load, paused || view ? 0 : 30000)
  useEffect(() => () => {                         // scan fast-poll + watchdog temizliği
    if (fastPollRef.current) { clearTimeout(fastPollRef.current.timer); fastPollRef.current = null }   // uçuştaki yanıt da yok sayılır
    if (watchdogRef.current) clearTimeout(watchdogRef.current)
  }, [])

  const refreshNow = useCallback(async () => {
    setRefreshing(true)
    // Push özeti ayrı yüklenir; "Tekrar dene" / "Yenile" onu da tazeler (okunamadıysa bant söyler)
    try { await Promise.all([load(), loadPushKpiRef.current?.()]) } finally { setRefreshing(false) }
  }, [load])

  // Hata YUTULMAZ (2026-09-26): reddedilen istek panelde bant + "Tekrar dene" olarak görünür.
  const dbVisible = openSection === 'db'
  const loadDbAnalytics = useCallback(async () => {
    const my = ++dbSeq.current
    setDbLoading(true); setDbError(null)
    try {
      const res = await api.admin.getDbAnalytics(dbDays)
      if (my !== dbSeq.current) return   // bayat yanıt — daha yeni bir pencere istendi
      if (res?.success) { setDbData(res.data); setDbUpdatedAt(new Date()) }
      else setDbError(res?.error || true)
    } catch (e) { if (my === dbSeq.current) setDbError(e?.message || true) }
    finally { if (my === dbSeq.current) setDbLoading(false) }
  }, [dbDays])
  useEffect(() => { if (dbVisible) loadDbAnalytics() }, [dbVisible, loadDbAnalytics])

  const refreshHeartbeat = useCallback(async () => {
    setHbRefreshing(true)
    try {
      const res = await api.admin.triggerHeartbeat()
      if (res?.success) setHealth((prev) => ({ ...prev, heartbeat: res.data }))
      else setMsg(res?.error || t('sys.error'))
    } catch (e) { setMsg(e?.message || t('sys.error')) } finally { setHbRefreshing(false) }
  }, [t])

  const refreshPool = useCallback(async () => {
    setPoolCardRefreshing(true)
    const tok = ++healthSeq.current
    try {
      const res = await api.admin.getSystemHealth()
      if (res?.success) {
        if (tok === healthSeq.current) { setHealth((prev) => ({ ...prev, ...res.data })); setPoolLastRefreshed(new Date()) }
      }
      else setMsg(res?.error || t('sys.error'))
    } catch (e) { setMsg(e?.message || t('sys.error')) } finally { setPoolCardRefreshing(false) }
  }, [t])

  const refreshUserActivity = useCallback(async () => {
    setUactRefreshing(true)
    try {
      const res = await api.admin.getUserActivity()
      if (res?.success) setUserActivity(res.data)
      else setMsg(res?.error || t('sys.error'))
    } catch (e) { setMsg(e?.message || t('sys.error')) } finally { setUactRefreshing(false) }
  }, [t])

  const replaceUrl = (mutate) => {
    try {
      const url = new URL(window.location.href)
      mutate(url.searchParams)
      const qs = url.searchParams.toString()
      window.history.replaceState(window.history.state, '', url.pathname + (qs ? `?${qs}` : '') + url.hash)
    } catch { /* history yoksay */ }
  }

  /** SMTP kartı / rozet / derin bağlantı → alt görünüm. overrides: { domain, status, range } (SmtpLogView initial). */
  const openSmtpModal = useCallback((overrides) => {
    const o = overrides && typeof overrides === 'object' && !('nativeEvent' in overrides) ? overrides : {}
    // Kart periyodu (1d/7d/15d/30d) sayfanın aralığına taşınır; 15d karşılığı yok → 30d.
    const range = o.range || ({ '1d': '24h', '7d': '7d', '15d': '30d', '30d': '30d' }[smtpPeriod] || '7d')
    setSmtpInitial({ range, ...o })
    setView('smtp')
    replaceUrl((p) => p.set('view', 'smtp'))
  }, [smtpPeriod])

  const openPushView = useCallback((overrides) => {
    const o = overrides && typeof overrides === 'object' && !('nativeEvent' in overrides) ? overrides : {}
    setPushInitial({ range: pushPeriod, ...o })
    setView('push')
    replaceUrl((p) => p.set('view', 'push'))
  }, [pushPeriod])

  // Kart KPI'sı: seçili periyot için push özeti (60 sn önbellekli uç; görünürken 60 sn'de bir tazelenir).
  // Yalnız EN SON isteğin yanıtı uygulanır: periyot hızlı değişince (ya da aralık tiki) geç gelen eski periyodun özeti
  // seçili periyodun KPI'sını ezmesin.
  const pushKpiSeq = useRef(0)
  const loadPushKpi = useCallback(async () => {
    const seq = ++pushKpiSeq.current
    try {
      const ms = pushPeriod === '24h' ? 24 * 3600e3 : pushPeriod === '30d' ? 30 * 86400e3 : 7 * 86400e3
      const r = await api.admin.pushLog.summary({ from: new Date(Date.now() - ms).toISOString().slice(0, 19) })
      if (seq === pushKpiSeq.current) { setPushKpi(r?.success ? (r.data?.kpi || {}) : null); setPushKpiFailed(!r?.success) }
    } catch { if (seq === pushKpiSeq.current) { setPushKpi(null); setPushKpiFailed(true) } }
  }, [pushPeriod])
  loadPushKpiRef.current = loadPushKpi
  // Alt görünüm açıkken özet de beklemede (ana sayfa görünmüyor); dönüşte hemen okunur.
  useEffect(() => { if (!view) loadPushKpi() }, [loadPushKpi, view])
  useVisibleInterval(loadPushKpi, view ? 0 : 60_000, false)

  const closeSubView = useCallback(() => {
    setView(null); setSmtpInitial(null); setPushInitial(null); setMetricsInitial({ range: '', pod: '' })
    replaceUrl((p) => { p.delete('view'); for (const k of [...p.keys()]) if (k.startsWith('m_') || k.startsWith('p_') || k.startsWith('mx_')) p.delete(k) })
  }, [])

  const openMetricsView = useCallback(() => {
    setMetricsInitial({ range: '', pod: '' })
    setView('metrics')
    replaceUrl((p) => { p.set('view', 'metrics'); for (const k of [...p.keys()]) if (k.startsWith('mx_')) p.delete(k) })
  }, [])

  useEffect(() => {
    if (openSmtpModalOnLoad) {
      openSmtpModal(preFilterDomain ? { domain: preFilterDomain } : undefined)
      onSmtpPreFilterConsumed?.()
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [openSmtpModalOnLoad, preFilterDomain])

  const handleForceRelease = async () => {
    if (!await showConfirm({ title: t('sys.forceRelease'), message: t('sys.lockReleaseConfirm'), confirmText: t('sys.forceRelease'), variant: 'danger' })) return
    setReleasing(true)
    // try/finally ŞART: request() ağ hatasında THROW eder; bayrak temizlenmezse düğme remount'a kadar kilitli kalır.
    // Sunucunun açıklayıcı iletisi gösterilir (inceleme 2026-12-24: eskiden her retti genel "hata" iletisiyle yutuyordu).
    try {
      const res = await api.admin.forceReleaseLock()
      setMsg(res?.success ? t('sys.lockReleased') : (res?.error || t('sys.error')))
    } catch (e) { setMsg(e?.message || t('sys.error')) }
    finally { setReleasing(false) }
    load()
  }

  /**
   * Tarama hızlı yoklaması (2 sn) — ZİNCİRLİ setTimeout (2026-10-09): bir sonraki istek ancak öncekinin yanıtından
   * sonra planlanır. Eskiden setInterval + await, yavaş sunucuda (GET 90 sn zaman aşımı) 5 dk boyunca ~45 ağır isteği
   * üst üste biriktirebiliyordu. Kuşak nesnesi: yeni tarama / watchdog / unmount eskisini durdurur, uçuştaki yanıt yok sayılır.
   * Bitiş kararı KÜMEDEN (2026-10-23, çok pod R2b, MP-34): canlı cert-check kilidi görüldü ve bitti, ya da kümenin son koşusu
   * değişti (`scanPollStep`) — eskiden yanıtlayan pod'un kendi bayrağına bakıyordu; ikinci pod'un ilk yanıtı "bitti" sayılıyordu.
   */
  const startScanPoll = useCallback((prevScan) => {
    if (fastPollRef.current) clearTimeout(fastPollRef.current.timer)
    if (watchdogRef.current) clearTimeout(watchdogRef.current)
    pollState.current = { seenLive: false }
    const gen = { timer: null }
    const alive = () => fastPollRef.current === gen
    const stop = () => { if (alive()) { clearTimeout(gen.timer); fastPollRef.current = null } }
    const step = async () => {
      if (!alive()) return
      let res = null
      const tok = ++healthSeq.current   // bu yanıt, ondan önce başlamış bir tam turun geç gelen sağlık verisini geçersiz kılar
      try { res = await api.admin.getSystemHealth() } catch { res = null }
      if (!alive()) return
      if (res?.success) {
        if (tok === healthSeq.current) setHealth(res.data)
        // Tamamlandı: kümede canlı kilit görüldü ve bitti VEYA kümenin son koşusu değişti (hızlı tarama)
        const step = scanPollStep(pollState.current, res.data, prevScan)
        pollState.current = { seenLive: step.seenLive, baseline: step.baseline }
        if (step.done) { stop(); load(); return }
      }
      gen.timer = setTimeout(step, 2000)
    }
    fastPollRef.current = gen
    gen.timer = setTimeout(step, 2000)
    // KUŞAK KONTROLÜ: watchdog yalnız KENDİ yoklamasını durdurur (eski tarama #1'in watchdog'u #2'yi susturuyordu).
    watchdogRef.current = setTimeout(stop, 300_000)
  }, [load])

  // UIA-D3 (20.165.1): sunucu reddederse (`success:false` — request() HTTP hatasında throw etmez) "tetiklendi" yazılmaz ve
  // 5 dk'lık 2 sn yoklaması başlamaz; yoklama yalnız gerçekten başlatılan taramada.
  const handleForceRun = async () => {
    setTriggering(true)
    let started = false
    try {
      const res = await api.runScheduler()
      if (res?.success) { started = true; setMsg(t('sys.checkTriggered')) }
      else setMsg(res?.error || t('sys.error'))
    } catch (e) { setMsg(e?.message || t('sys.error')) }
    finally { setTriggering(false) }
    if (started) startScanPoll(health?.scan)
  }

  // ── Türetimler (saf model) ──
  const overallLoadErrors = useMemo(() => ({ ...loadErrors, push: pushKpiFailed }), [loadErrors, pushKpiFailed])
  const overall = useMemo(() => deriveOverall({ health, httpMetrics, pushKpi, smtpPeriod, configChecks, loadErrors: overallLoadErrors, watchdog }),
    [health, httpMetrics, pushKpi, smtpPeriod, configChecks, overallLoadErrors, watchdog])
  const kpis = useMemo(() => (health ? deriveKpis({ health, httpMetrics, metrics, metricsPod, pushKpi, smtpPeriod, configChecks }) : null),
    [health, httpMetrics, metrics, metricsPod, pushKpi, smtpPeriod, configChecks])
  const levels = useMemo(() => sectionLevels(overall.reasons), [overall])
  const sectionLabel = useCallback((key) => t(SECTION_META[key]?.label || key), [t])

  if (view === 'smtp') {
    return (
      <div data-slot="system-health" className="py-1">
        <LazySection sectionKey="smtp">
          <SmtpLogView key={JSON.stringify(smtpInitial)} initial={smtpInitial} onBack={closeSubView} globalAdmin={globalAdmin} />
        </LazySection>
      </div>
    )
  }
  if (view === 'push') {
    return (
      <div data-slot="system-health" className="py-1">
        <LazySection sectionKey="push">
          <PushLogView key={JSON.stringify(pushInitial)} initial={pushInitial} onBack={closeSubView} globalAdmin={globalAdmin} />
        </LazySection>
      </div>
    )
  }
  if (view === 'metrics') {
    return (
      <div data-slot="system-health" className="py-1">
        <Suspense fallback={<LoadingBlock />}>
          <MetricsView key={JSON.stringify(metricsInitial)} initial={metricsInitial} onBack={closeSubView} />
        </Suspense>
      </div>
    )
  }

  // İskelet alt görünümlerden SONRA (inceleme 2026-12-24): `?view=smtp` derin bağlantısı ana sayfanın 6 uçlu turunu beklemez.
  if (loading && !health) return <HealthSkeleton label={t('sys.loading')} />

  const failedSections = Object.entries(loadErrors).filter(([, v]) => v)
    .map(([k]) => t(`health.part${k.charAt(0).toUpperCase() + k.slice(1)}`))

  // Kapalı bölüm özetleri (başlık ipucu)
  const ex = executorStats(health?.executor_pool)
  const pl = poolStats(health?.pool, health?.db_ms)
  const hbState = heartbeatState(health?.heartbeat)
  const summaries = {
    sys: [health?.build?.version && `v${health.build.version}`, health?.build?.environment, health?.memory && `${t('sys.memTitle')} ${formatPercent(health.memory.used_pct)}`].filter(Boolean).join(' · '),
    sched: [health?.scheduler?.running ? t('sys.running') : t('sys.idle'), relTime(health?.scheduler?.next_run, t), ex && t('health.queueShort', ex.queue, ex.cap)].filter(Boolean).join(' · '),
    db: pl ? [`${pl.active} / ${pl.max}`, pl.ms != null && `${pl.ms} ms`].filter(Boolean).join(' · ') : '',
    integrations: kpis ? t('health.kpiIntegrationsSub', kpis.integrations.ok, kpis.integrations.total) : '',
    heartbeat: health?.heartbeat ? (hbState.minutes != null ? t('health.hbMinutes').replace('{n}', hbState.minutes)
      : hbState.level === 'down' ? t('health.hbAlarm') : t('health.hbUnknown')) : '',
    http: httpMetrics?.summary ? [`${Number(httpMetrics.summary.total_requests ?? 0).toLocaleString()} ${t('http.totalReqs').toLowerCase()}`, `${formatPercent(httpMetrics.summary.error_rate_pct ?? 0)} ${t('http.errorRate').toLowerCase()}`, `${httpMetrics.summary.avg_ms ?? 0} ms`].join(' · ') : '',
    users: '', releases: '', dbgrowth: '',
    watchdog: watchdog ? (watchdog.enabled === false ? t('wd.status.DISABLED')
      : [t(`wd.status.${watchdog.status}`), (watchdog.checks || []).filter((c) => c.status === 'PROBLEM').length > 0
        && t('wd.problemCount', (watchdog.checks || []).filter((c) => c.status === 'PROBLEM').length)].filter(Boolean).join(' · ')) : '',
  }
  const refreshProps = { t, level: overall.level, lastChecked, paused, onTogglePause: () => setPaused((p) => !p), onRefresh: refreshNow, refreshing }

  const section = (key, children) => {
    const m = SECTION_META[key]
    return (
      <HealthSection key={key} id={key} icon={m.icon} label={sectionLabel(key)} level={key === 'users' || key === 'releases' || key === 'dbgrowth' ? null : levels[key]}
        summary={summaries[key] || undefined} open={openSection === key} onToggle={toggleSection} t={t}
        sectionRef={(el) => { sectionRefs.current[key] = el }}>
        {children}
      </HealthSection>
    )
  }
  const content = {
    watchdog: () => (
      <WatchdogSection t={t} data={watchdog} error={watchdogError} canAct={canActSystem} globalAdmin={!!globalAdmin}
        onChanged={(d) => setWatchdog(d)} />
    ),
    sys: () => <SystemSection t={t} health={health} metrics={metrics} metricsPod={metricsPod} metricsError={loadErrors.metrics} onRetry={refreshNow}
      onOpenChart={setModalChart} onOpenMetrics={openMetricsView} />,
    sched: () => (
      <SchedulerSection t={t} health={health} isAdmin={globalAdmin} canForceRun={canForceRun} canForceRelease={canForceRelease} poolLastRefreshed={poolLastRefreshed} poolRefreshing={poolCardRefreshing} onRefreshPool={refreshPool}
        triggering={triggering} onForceRun={handleForceRun} releasing={releasing} onForceRelease={handleForceRelease} />
    ),
    db: () => (
      <LazySection sectionKey="db">
        <DbAnalyticsPanel data={dbData} loading={dbLoading} error={dbError} days={dbDays} onDaysChange={setDbDays} onRefresh={loadDbAnalytics} updatedAt={dbUpdatedAt}
          appPool={health?.pool} />
      </LazySection>
    ),
    dbgrowth: () => (
      <LazySection sectionKey="dbgrowth">
        <DbGrowthSection isAdmin={isAdmin} />
      </LazySection>
    ),
    integrations: () => (
      <IntegrationsSection t={t} health={health} pushKpi={pushKpi} configChecks={configChecks} globalAdmin={!!globalAdmin}
        smtpPeriod={smtpPeriod} onSmtpPeriod={setSmtpPeriod} pushPeriod={pushPeriod} onPushPeriod={setPushPeriod}
        onOpenSmtp={openSmtpModal} onOpenPush={openPushView} onOpenWeeklyLogs={() => setWaLogsModal(true)} />
    ),
    heartbeat: () => (
      <HeartbeatSection t={t} heartbeat={health?.heartbeat} canRefresh={canRefreshHeartbeat} refreshing={hbRefreshing} onRefresh={refreshHeartbeat} onOpenHistory={() => setHbModalOpen(true)} />
    ),
    http: () => <HttpSection t={t} httpMetrics={httpMetrics} error={loadErrors.http} onRetry={refreshNow}
      onOpenExplorer={(focus) => setHttpExp(focus && typeof focus === 'object' && !('nativeEvent' in focus) ? focus : {})} />,
    users: () => (
      <LazySection sectionKey="users">
        <UserActivityPanel data={userActivity} error={loadErrors.users} refreshing={uactRefreshing} onRefresh={refreshUserActivity}
          isAdmin={isAdmin} globalAdmin={!!globalAdmin} canTerminate={canTerminateSession} canAck={canActUserActivity} username={username} onTerminated={refreshUserActivity} />
      </LazySection>
    ),
    releases: () => (
      <Suspense fallback={<LoadingBlock />}>
        <DeploymentHistoryPanel canEdit={canEditReleases} />
      </Suspense>
    ),
  }
  const visible = ORDER.filter((k) => (k === 'users' ? canViewUserActivity : k === 'releases' ? canViewReleases
    : k === 'watchdog' ? (watchdog != null || !!watchdogError) : true))   // uç yok / yetkisiz → bölüm yok; okuma hatası GÖRÜNÜR

  return (
    <div data-slot="system-health" className="flex flex-col gap-3 py-1">
      {isMobile && <HealthStickyBar {...refreshProps} />}

      <HealthStatusBanner {...refreshProps} reasons={overall.reasons} onGoSection={goSection} sectionLabel={sectionLabel} hideChip={isMobile} />

      {failedSections.length > 0 && !loading && (
        <AlertBanner tone="danger" role="alert" title={t('health.loadErrorTitle')} className="mb-0"
          actions={<Button type="button" variant="secondary" size="sm" className="pointer-coarse:h-10" onClick={refreshNow}>{t('err.reload')}</Button>}>
          {failedSections.join(', ')}.
        </AlertBanner>
      )}

      {msg && (
        <AlertBanner tone="info" className="mb-0" onDismiss={() => setMsg(null)} dismissLabel={t('app.close')}>{msg}</AlertBanner>
      )}

      <HealthKpiGrid t={t} kpis={kpis} onGoSection={goSection} sectionLabel={sectionLabel} />

      <Card data-slot="mx-entry" className="flex-row flex-wrap items-center gap-3 px-3 py-3 shadow-xs sm:px-4">
        <Activity aria-hidden="true" className="size-5 shrink-0 text-primary" />
        <div className="flex min-w-0 flex-1 basis-[220px] flex-col gap-0.5">
          <h3 className="m-0 text-sm font-semibold text-foreground">{t('mx.entry.title')}</h3>
          <p className="m-0 text-xs text-muted-foreground">{t('mx.entry.body')}</p>
        </div>
        <Button type="button" variant="outline" onClick={openMetricsView} className="w-full sm:w-auto pointer-coarse:h-10">
          {t('mx.entry.open')}<ChevronRight aria-hidden="true" />
        </Button>
      </Card>

      {visible.map((k) => section(k, openSection === k ? content[k]() : null))}

      {/* Pencereler tembel parça: ilk açılışta indirilir (ChartModal grafik yokken zaten hiçbir şey çizmiyordu) */}
      {/* Hata sınırı (son inceleme 2026-11-06): dağıtım sonrası bayat parça 404 dönerse yalnız pencere düşer, sayfa değil */}
      {modalChart && <ErrorBoundary key="m-chart"><Suspense fallback={null}><ChartModal chart={modalChart} onClose={() => setModalChart(null)} /></Suspense></ErrorBoundary>}

      {httpExp && <ErrorBoundary key="m-http"><Suspense fallback={null}><HttpExplorerModal t={t} focus={httpExp} onClose={() => setHttpExp(null)} /></Suspense></ErrorBoundary>}

      {hbModalOpen && <ErrorBoundary key="m-hb"><Suspense fallback={null}><HeartbeatHistoryModal onClose={() => setHbModalOpen(false)} /></Suspense></ErrorBoundary>}

      {waLogsModal && <ErrorBoundary key="m-wa"><Suspense fallback={null}><WeeklyAvailLogsModal t={t} onClose={() => setWaLogsModal(false)} /></Suspense></ErrorBoundary>}

      {/* Sayfa geneli not — EN ALTTA (2026-09-12, kullanıcı: bölümler arasında sahipsiz görünüyordu). */}
      <p data-testid="sys-refresh-note" className="mt-1 text-center text-xs text-muted-foreground">
        ↻ {paused ? t('health.autoRefreshPaused') : t('sys.autoRefresh')}{health?.build?.uptime_seconds != null && ` · ${t('deploy.uptime')}: ${formatDurationShort(health.build.uptime_seconds, t)}`}
      </p>
    </div>
  )
}
