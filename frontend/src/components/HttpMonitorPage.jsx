import { useState, useEffect, useCallback, useMemo, useRef, lazy, Suspense } from 'react'
import { sortMonitorsDefault } from '../utils/monitorSort.js'
import { freshestRow, mergeSavedRow, reloadAndSyncDetail, withRowFlags } from '../utils/monitorDetailSync.js'
import { formatPercent } from '../i18n/dateLocale.js'
import { api, formatDateSec } from '../api/client'
import { useT } from '../i18n/index.jsx'
import { useRunningChecks } from '../hooks/useRunningChecks.js'
import AlertBanner from './ui/AlertBanner.jsx'
import { useVisibleInterval } from '../hooks/useVisibleInterval'
import { useToast } from './ui/Toast.jsx'
import { useFormErrors } from '../hooks/useFormErrors.js'
import { useDialog } from './ui/Dialog.jsx'
import MonitorHowBox from './ui/MonitorHowBox.jsx'
import MonitorPageHeader from './monitoring/MonitorPageHeader.jsx'
import { MonitorPageBody, MonitorViewSwitch, useMonitorAlarmsView } from './monitoring/alarms/MonitorAlarms.jsx'
import SearchableSelect from './ui/SearchableSelect.jsx'
import NotifyChannels from './ui/NotifyChannels.jsx'
import IntervalSlider from './ui/IntervalSlider.jsx'
import TagInput from './ui/TagInput.jsx'
import { Trash2, Globe, FlaskConical, AlertTriangle, LayoutDashboard, CheckCircle2, TriangleAlert, ServerCrash, Siren, BellDot, ShieldCheck, Inbox, ChevronRight, Copy, Stethoscope, Activity } from 'lucide-react'
import { duplicateName } from '../utils/duplicateName.js'
import { normalizeUrl } from '../utils/normalizeUrl.js'
import { usePagination } from '../hooks/usePagination.js'
import { useUrlQuerySync, readUrlParam, readUrlInt, readSearchParam } from '../hooks/useUrlQuerySync.js'
import { useTeamOptions } from '../hooks/useTeamOptions.js'
import { formTeamSelect, routingLockOf, useMonitorTeamPick, withRoutingDefaults } from '../hooks/useMonitorTeamPick.js'
import { useMonitorResume } from '../hooks/useMonitorResume.js'
import { usePauseChanged } from './monitoring/pause/usePausePlan.js'
import { useCardDensity } from '../hooks/useCardDensity.js'
import CardDensityToggle from './ui/CardDensityToggle.jsx'
import CopyLinkButton from './ui/CopyLinkButton.jsx'
import MonitorCheckRunModal from './check/MonitorCheckRunModal.jsx'
import CheckTeamPicker, { monitorTeamBuckets } from './check/CheckTeamPicker.jsx'
import { CHECK_CONCURRENCY_BY_TYPE } from './check/monitorCheckColumns.jsx'
import { useCheckRun } from '../hooks/useCheckRun.js'
import MonitorModalActions from './ui/MonitorModalActions.jsx'
import PaginationBar from './ui/PaginationBar.jsx'
import AlertHistory from './admin/AlertHistory.jsx'
import { alertTypesFor } from '../utils/monitorAlertTypes.js'
import CheckHistoryTab from './history/CheckHistoryTab.jsx'
import HttpErrorDetail from './http/HttpErrorDetail.jsx'   // hata tanısı paneli (2026-09-22)
import ModalShell from './ui/ModalShell.jsx'
import { LoadingBlock } from './ui/Progress.jsx'
import StatusBlock from './ui/StatusBlock.jsx'
import MonitorEmptyState from './monitoring/MonitorEmptyState.jsx'
const ResponseTimeChart = lazy(() => import('./ResponseTimeChart.jsx'))
import MonitorStatsSection from './MonitorStatsSection.jsx'
import { matchesTeamAndGroup, monitorUrlState, matchesTag, tagNamesOf, matchesGroupOrTagText, matchesSearchText, matchesProxy } from '../utils/monitorFilters.js'
import { markMonitorDeleted, monitorKind, useWithoutDeleted } from '../utils/recentlyDeleted.js'
import MonitorCardMeta from './MonitorCardMeta.jsx'
import MonitorProxyField, { ProxyViaBadge } from './ui/MonitorProxyField.jsx'
import BulkActionBar from './ui/BulkActionBar.jsx'
import NocNotifyField from './noc/forms/NocNotifyField.jsx'
import { useNocSaveConfirm } from './noc/forms/useNocSaveConfirm.jsx'
import { nocIdsFrom, nocGroupIdsBody } from './noc/forms/nocFormModel.js'
import { useSparklines, useSla } from '../hooks/useSparklines.js'
import MonitorCardActions from './MonitorCardActions.jsx'
import { useMonitorDeepLink } from '../hooks/useMonitorDeepLink.js'
import { shouldCheckAfterSave, startCheckAfterSave } from '../utils/checkAfterSave.js'
import ChangeNoteField from './history/ChangeNoteField.jsx'
import { Button } from '@/components/shadcn/button'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Input } from '@/components/shadcn/input'
import { TabsContent } from '@/components/shadcn/tabs'
import { MonitorStatusBadge, CARD_CHECK } from './monitoring/MonitorCard.jsx'
import { MON_ACT, MON_ACT_TONE } from './ui/CheckRunning.jsx'
import { cn } from '@/lib/utils'
import HttpMonitorCard from './http/HttpMonitorCard.jsx'
import { metaRow as httpMetaRow } from './http/httpCardModel.js'
import HttpAdvancedRequestSection from './http/HttpAdvancedRequestSection.jsx'
import { ADV_EMPTY, advFormFrom, httpAdvancedPayload, httpAdvancedTestPayload, validateHttpAdvanced } from './http/httpAdvancedModel.js'
import { MonitorDetailModal, DetailDivider, DetailSummary, DetailInfoCard, DetailTabs, OnOff, useDeepLinkTab } from './monitoring/MonitorDetail.jsx'
import {
  MonitorFormModal, FormNoTeamAlert, FormGrid, FormField, CheckField, FormSection, FormHint, InlineField, LabelSlot,
} from './monitoring/MonitorForm.jsx'
import { useCardHandlers } from '../hooks/useCardHandlers.js'
const MonitorNotes = lazy(() => import('./MonitorNotes.jsx'))
const ChangeHistoryTab = lazy(() => import('./history/ChangeHistoryTab.jsx'))
// HTTP uçtan uca tanılama penceresi (2026-10-02) — tembel: yalnız açılınca iner, sayfa paketi büyümez
const HttpDiagnoseDialog = lazy(() => import('./http/diagnose/HttpDiagnoseDialog.jsx'))
const BaselineDialog = lazy(() => import('./baseline/BaselineDialog.jsx'))   // dinamik taban çizgisi (2026-11-12)

// Kontrol aralığı çubuğu duraklama noktaları (30 sn → 24 saat).
const INTERVALS = [
  { value: 30,    labelKey: 'http.iv30s' },
  { value: 60,    labelKey: 'http.iv1m'  },
  { value: 300,   labelKey: 'http.iv5m'  },
  { value: 600,   labelKey: 'http.iv10m' },
  { value: 900,   labelKey: 'http.iv15m' },
  { value: 1800,  labelKey: 'http.iv30m' },
  { value: 3600,  labelKey: 'http.iv1h'  },
  { value: 43200, labelKey: 'http.iv12h' },
  { value: 86400, labelKey: 'http.iv24h' },
]
const intervalIdx = (secs) => {
  const i = INTERVALS.findIndex(o => o.value === secs)
  if (i >= 0) return i
  let best = 0, bd = Infinity
  INTERVALS.forEach((o, j) => { const d = Math.abs(o.value - secs); if (d < bd) { bd = d; best = j } })
  return best
}
const REFRESH_INTERVAL = 60
const METHODS = ['GET', 'HEAD', 'POST']
const emptyForm = {
  name: '', url: '', method: 'GET', expectedStatus: '200-399', followRedirects: true, verifySsl: false, useProxy: 'AUTO',
  groupName: '', notificationGroupId: '', teamId: '', tags: '', notifyEmail: true, alertLevel: 'WARNING', notifyWebhook: true,
  checkSslErrors: false, sslExpiryReminders: false, domainExpiryReminders: false,
  sslReminderDays: '30,14,7', domainReminderDays: '30,14,7',
  intervalSeconds: 300, timeoutMs: 10000,
  confirmAttempts: 3, confirmIntervalSeconds: 30, recoveryChecks: 3, recoveryIntervalSeconds: 30, active: true,
  nocNotify: false, nocGroupIds: [],   // 7/24 izleme ekibi (2026-09-27): varsayılan KAPALI; [] = varsayılan gruplar
  ...ADV_EMPTY,   // Gelişmiş istek (2026-10-01): hepsi boş/kapalı — dokunulmazsa yüke HİÇ girmez (httpAdvancedModel)
}

/** Varsayılan takım listesi KARARLI (2026-11-06, PF4 O2): prop verilmezse her çizimde yeni `[]` kart ızgarası belleğini bozardı. */
const NO_TEAMS = Object.freeze([])
export default function HttpMonitorPage({ systemRole, teamId, teamName, myTeams = NO_TEAMS, globalAdmin = false }) {
  const t = useT()
  const alarmsView = useMonitorAlarmsView('http')   // İzlemeler | Alarmlar görünümü (2026-11-19)
  const toast = useToast()
  const { showConfirm } = useDialog()
  const isAdmin = systemRole === 'ADMIN'
  const isTeamAdmin = systemRole === 'TEAM_ADMIN'
  const canWrite = isAdmin || isTeamAdmin || systemRole === 'USER'
  const [teams, setTeams] = useState([])   // hook'tan ÖNCE tanımlı olmalı (TDZ)
  // Takım seçimi + "kendi takımı" kapısı artık ÜYESİ olunan tüm takımlar (2026-09-18); hook 9 sayfada ortak.
  const { canPickTeam, pickTeams, isOwnTeam, defaultTeamId, defaultTeamName, teamless } = useMonitorTeamPick({ isAdmin, adminTeams: teams, myTeams, teamId, teamName })
  const canManageRow = (m) => (typeof m?.can_edit === 'boolean' ? m.can_edit : (isAdmin || isOwnTeam(m)))   // sunucu bayrağı (2026-10-12, erişim paylaşımı); eski yanıtta rol kuralı
  // Toplu kontrolün adayı = kullanıcının TEK TEK de çalıştırabileceği satırlar. Yeni bir izin
  // kuralı UYDURULMUYOR; kartın ▶ düğmesiyle birebir aynı yüzey.
  // 2026-09-29: + sunucunun satır bayrağı `can_check` (tetik ucunun kapısıyla AYNI kural — kapsamlı yönetici görebildiği
  // ama çalıştıramadığı başka takım satırını "Şimdi Kontrol Et (N)" sayısına katmaz, toplu koşumda 403 yemez).
  const canCheckRow = (m) => (typeof m?.can_check === 'boolean' ? m.can_check : canManageRow(m))
  const canDeleteRow = (m) => (typeof m?.can_delete === 'boolean' ? m.can_delete : (isAdmin || (isTeamAdmin && isOwnTeam(m))))
  // Uçtan uca tanılama (2026-10-02): YALNIZ sunucunun satır bayrağı `can_diagnose` (= can_check + diagnostics.run). Liste
  // satırına da bakılır: "Şimdi kontrol et" açık detayın kopyasını tetik yanıtıyla DEĞİŞTİRİR ve o yanıtta bayrak olmayabilir
  // — pencere koşu ortasında sökülmesin.
  const canDiagnoseRow = (m) => !!m && (m.can_diagnose === true || monitors.some((x) => x.id === m.id && x.can_diagnose === true))
  // Toplu seçim (2026-09-12, #13): kart kutucuğu; yalnız yönetebildiği satırlar seçilebilir
  const [bulkSel, setBulkSel] = useState(() => new Set())
  const toggleBulk = (id) => setBulkSel((s) => { const n = new Set(s); if (n.has(id)) n.delete(id); else n.add(id); return n })

  const sparks = useSparklines('http')   // kart mini trendi (2026-09-12)
  const sla = useSla('http')   // 30 günlük kullanılabilirlik / hedef (2026-09-12, #11)
  // Kart yoğunluğu (2026-09-27): Kompakt / Zengin — her açılış Zengin başlar; Kompakt seçimi yalnız sayfada kalındıkça
  // geçerli, KALICI DEĞİL (kullanıcı kararı: sayfa değişip dönünce ya da yenileyince yeniden Zengin)
  const [density, setDensity] = useCardDensity('http')
  const [rawMonitors, setMonitors] = useState([])
  // Silme anında (2026-10-07): silinen kart tam liste yüklemesini BEKLEMEDEN düşer, bayat yanıt geri getiremez.
  const monitors = useWithoutDeleted(monitorKind('http'), rawMonitors)
  const [loading, setLoading] = useState(true)
  const [loadError, setLoadError] = useState(null)
  const [selected, setSelected] = useState(null)
  const [summary, setSummary] = useState({ total: 0, down: 0 })   // CheckHistoryTab onCounts besler
  const [modal, setModal] = useState(null)          // 'new' | monitor | null
  const fe = useFormErrors(modal)   // doğrulama hataları alanın altında + ilk hatalıya kaydırma (2026-09-30)
  // Opsiyonel "değişiklik nedeni" — form nesnesine DEĞİL ayrı tutulur: taslak/kirlilik
  // karşılaştırması form üzerinden yapılıyor ve not bir ayar değil, tek seferlik açıklama.
  const [changeNote, setChangeNote] = useState('')
  const [dupSource, setDupSource] = useState(null)  // Kopyala akışında kaynak monitör (rozet/ipucu için)
  const [form, setForm] = useState(emptyForm)
  const [teamGroups, setTeamGroups] = useState([])   // form takımı+türüne göre grup önerileri (sızıntısız, server-scoped)
  const [teamTags, setTeamTags] = useState([])   // takımın kullanımdaki etiketleri → TagInput önerileri (2026-09-22)
  const [defaults, setDefaults] = useState(null)
  const [saving, setSaving] = useState(false)
  // Tek kimlik yerine KUME: uzun suren bir kontrol digerlerini bekletmesin ve
  // once biten, hala sureni kilitten cikarmasin.
  const { isRunning, track } = useRunningChecks()
  const [testing, setTesting] = useState(false)
  // Form "Test" sırası (smokeSeq deseni, 2026-10-09): form açılışında/kapanışında artar → önceki formun geç dönen test
  // sonucu yeni forma DÜŞMEZ; "test ediliyor" yalnız GÜNCEL sıranın isteği bitince söner.
  const testSeq = useRef(0)
  const [deleting, setDeleting] = useState(null)   // satir bazli cift-tik korumasi
  const [testResult, setTestResult] = useState(null)
  const [advOpen, setAdvOpen] = useState(false)   // "Gelişmiş istek" bölümü — her form açılışında KAPALI başlar
  const [detailTab, setDetailTab] = useState('control')
  const deepLinkTab = useDeepLinkTab()   // ?monitor=…&mtab=changes derin bağlantısı — ilk açılışta bir kez
  // Modaldan koşturulan kontrol Kontrol Geçmişi sekmesini de tazelesin. Sekmenin kendi 30 sn'lik
  // canlı yenilemesi yetmiyor: 1. sayfa dışındaysan ya da özel aralık seçtiysen KAPALI. Sinyal,
  // sekmeyi remount ETMEDEN yeniden okutur (remount seçilen aralığı/sayfayı/filtreyi sıfırlardı).
  const [histReload, setHistReload] = useState(0)
  const [selCheck, setSelCheck] = useState(null)   // geçmişte tıklanan başarısız kontrol → tanı paneli (sentetikle aynı desen)
  // Uçtan uca tanılama penceresi (2026-10-02): { monitorId, runId } | null. Derin bağlantı ?monitor=<id>&hdx=<no> YALNIZ
  // kayıtlı çalıştırmayı açar (canlı koşu asla kendiliğinden başlamaz); `runId` gösterilen çalıştırmadır (URL'e yazılır).
  const [httpDx, setHttpDx] = useState(() => {
    const runId = readUrlInt('hdx', null), monitorId = readUrlInt('monitor', null)
    return runId && monitorId ? { monitorId, runId, initialRunId: runId } : null
  })
  const [baselineFor, setBaselineFor] = useState(null)   // dinamik taban çizgisi diyaloğu (2026-11-12)
  const [search, setSearch] = useState(readSearchParam)   // q, yoksa eski e-postaların domain'i (H paketi 2026-11-26)
  const [teamFilter, setTeamFilter] = useState(() => readUrlParam('team', 'all'))
  const [groupFilter, setGroupFilter] = useState(() => readUrlParam('group', 'all'))
  const [tagFilter, setTagFilter] = useState(() => readUrlParam('tag', 'all'))   // etiket filtresi (2026-09-18)
  const [proxyFilter, setProxyFilter] = useState(() => readUrlParam('via', 'all'))   // vekil süzgeci (2026-09-22): all | proxy | direct
  const [statFilter, setStatFilter] = useState(() => { const v = readUrlParam('stat', null); return v === 'total' ? null : v })
  // Etkin bir sayım süzgeci (paylaşılan bağlantı / kayıtlı görünüm / yeniden yükleme) şeritle AÇIK gelir: süzgeç bandı ve
  // "Filtreyi temizle" katlanmış şeridin içinde kalıp liste sessizce süzülmesin (2026-10-22, UIM-20)
  const [statsVisible, setStatsVisible] = useState(() => statFilter != null)
  const [loadNonce, setLoadNonce] = useState(0)   // her başarılı yüklemede artar: başlık çipi geri sayımı kendisi sayar, sayfa saniyede bir çizilmez (2026-10-01)

  // Liste yüklemesi sıra damgalı (2026-10-09): 60 sn yoklaması kaydetmeden ÖNCE başlayıp SONRA dönerse eski liste
  // yeniyi ezmesin — Düzenle açık detayda bile listedeki en yeni satırı kullanır.
  const loadSeqRef = useRef(0)
  const load = useCallback(async () => {
    const my = ++loadSeqRef.current
    // HATA DALI: eskiden else yoktu → API düşünce liste boş kalıyor ve ekran
    // "Henüz izleme yok, ekleyin" diyordu; kullanıcı monitörlerinin SİLİNDİĞİNİ sanıyordu.
    // Ayrıca useVisibleInterval her 60 sn sessizce başarısız olmaya devam ediyordu.
    // AG HATASI DA BU DALA DUSMELI: api/client.js request() ag hatasinda {success:false} DONDURMEZ,
    // throw eder (yalniz AbortError yumusak payload doner) ve bu cagrida timeoutMs verilmedigi
    // icin varsayilan 0 = timeout YOK. try/catch olmadan promise reject oluyordu: setLoadError de
    // setLoading(false) de HIC calismiyor, ekran iskelette kaliyor, hata bandi cikmiyor ve konsolda
    // yalnizca "unhandled rejection" goruluyordu. Yani hata dali yazilmisti ama EN SIK tetiklenen
    // hata turu ona hic ulasmiyordu.
    try {
      const res = await api.monitoring.getHttpMonitors()
      if (my !== loadSeqRef.current) return undefined   // bayat yanıt — daha yeni bir yükleme yolda
      if (res?.success) { setMonitors(res.data); setLoadError(null); return res.data }
      else setLoadError(res?.error || 'load failed')
    } catch (e) {
      if (my === loadSeqRef.current) setLoadError(e?.message || 'network error')
    } finally {
      if (my === loadSeqRef.current) { setLoading(false); setLoadNonce((n) => n + 1) }
    }
  }, [])
  // Duraklatılmış kartta / detayda tek tıkla "Sürdür" (2026-09-26, tüm izleme sayfalarında varsayılan): toplu işlem
  // çubuğuyla aynı yazma yolu ({ active: true }); açık detay penceresinin kopyası da etkin olarak işaretlenir.
  const { resume, isResuming } = useMonitorResume(api.monitoring.updateHttpMonitor, (r) => {
    load(); setMonitors((prev) => prev.map((x) => (x.id === r.id ? { ...x, active: true } : x)))
    setSelected((cur) => (cur && cur.id === r.id ? { ...cur, active: true } : cur))
  })
  // Süreli duraklatma (İ2 §7): karttan / pencereden duraklatılınca ya da planı değişince liste ve açık pencerenin kopyası
  usePauseChanged('http', (id, active) => {
    load(); setMonitors((prev) => prev.map((x) => (x.id === id ? { ...x, active } : x)))
    setSelected((cur) => (cur && cur.id === id ? { ...cur, active } : cur))
  })

  const checkable = monitors.filter(canCheckRow)
  const checkRun = useCheckRun({
    items: checkable,
    // Tekil yolun ta kendisi: kartın "kontrol ediliyor" göstergesi (track) ve sonucun
    // satıra işlenmesi toplu koşumda da AYNI koddan geçer — ikinci bir merge yolu yok.
    runOne: checkNow,
    concurrency: CHECK_CONCURRENCY_BY_TYPE.http,
  })

  // Koşum sırasında 60 sn'lik tazeleme DURUR: ortada gelen bir load() satırları sunucu anlık
  // görüntüsüyle değiştirip listeyi yeniden sıralar, kullanıcının baktığı kart zıplardı.
  // Koşum bitince ms 0'dan geri dönerken hook bir kez tetiklenir → merge edilmiş satırların
  // üzerine kanonik sunucu verisi gelir (panodaki açık yeniden çekmenin karşılığı).
  useVisibleInterval(load, checkRun.running ? 0 : REFRESH_INTERVAL * 1000)   // gizli sekmede polling durur

  // Form açıkken seçili takımın + bu türün gruplarını sunucudan getir (başka takım sızmaz).
  useEffect(() => {
    if (!modal || form.teamId === '' || form.teamId == null) { setTeamGroups([]); setTeamTags([]); return }
    let alive = true
    api.monitoring.listGroups(form.teamId, 'http').then(r => { if (alive && r?.success) setTeamGroups(r.data || []) })
    api.monitoring.listTags(form.teamId).then(r => { if (alive) setTeamTags(r?.success ? (r.data || []) : []) }).catch(() => { if (alive) setTeamTags([]) })
    return () => { alive = false }
  }, [modal, form.teamId])


  useEffect(() => {
    if (!isAdmin) return
    api.admin.getTeams().then(r => { if (r?.success) setTeams(r.data || []) })
  }, [isAdmin])

  useEffect(() => {
    api.monitoring.monitorDefaults?.()?.then(r => { if (r?.success) setDefaults(r.data?.http) })
  }, [])

  // Derin bağlantı ?monitor=<id> (e-posta CTA, 7/24 Kapsamı): TAM listeden açar; yoksa uyarır (hooks/useMonitorDeepLink)
  useMonitorDeepLink(monitors, openDetail, {
    loaded: !loading && !loadError, onNotFound: () => toast.error(t('deepLink.notFound')),
    onEdit: openEdit, canEdit: canManageRow, nocType: 'HTTP',   // open=noc: 7/24 Kapsamı "7/24 ayarını düzenle"
  })

  function openDetail(m) {
    setSelected(m); setSelCheck(null); setSummary({ total: 0, down: 0 }); setDetailTab(deepLinkTab())
    setHttpDx((cur) => (cur && cur.monitorId === m?.id ? cur : null))   // derin bağlantının kayıtlı çalıştırması yalnız KENDİ izlemesinde
  }
  function closeDetail() { setSelected(null); setSelCheck(null); setHttpDx(null); setBaselineFor(null) }
  function openBaseline(m) { if (m) setBaselineFor({ id: m.id, name: m.name || m.url }) }
  /** Tanılama penceresini aç — başlangıç ekranıyla (koşu kullanıcı "Tanılamayı başlat"a basınca). */
  function openDiagnose(m) { if (m) setHttpDx({ monitorId: m.id, runId: null, initialRunId: null }) }

  /** Uçuşan form testini geçersiz kılar (form açılışı / kapanışı): geç yanıt yeni forma düşmez, düğme kilitli kalmaz. */
  function cancelTest() { testSeq.current++; setTesting(false) }

  // Bildirim yönlendirmesi kilidi (inceleme 5): paylaşımla yazılan takımın kaydı ya da paylaşan takıma YENİ kayıt —
  // kanallar / seviye / grup / 7/24 kilitli; yeni kayıtta varsayılana çekilir (sunucu farklı değeri 403 ile reddeder).
  const routingLock = routingLockOf(modal, form.teamId, pickTeams)
  const nocConfirm = useNocSaveConfirm()   // kayıtta 7/24 onayı (2026-11-15)
  useEffect(() => { if (modal === 'new' && routingLock) setForm(f => withRoutingDefaults(f)) }, [modal, routingLock])

  function openNew() {
    cancelTest()
    setTestResult(null); setDupSource(null); setAdvOpen(false)
    setForm({ ...emptyForm, teamId: isAdmin ? '' : (defaultTeamId != null ? String(defaultTeamId) : ''),
      intervalSeconds: defaults?.intervalSeconds ?? emptyForm.intervalSeconds,
      timeoutMs: defaults?.timeoutMs ?? emptyForm.timeoutMs })
    setModal('new')
  }
  /** Monitör (snake_case) → form state eşlemesi. Edit ve Kopyala AYNI eşlemeyi kullanır → alan kaçmaz. */
  function formFrom(m) {
    return { name: m.name || '', url: m.url || '', method: m.method || 'GET',
      expectedStatus: m.expected_status || '200-399', followRedirects: m.follow_redirects !== false, verifySsl: !!m.verify_ssl, useProxy: m.use_proxy || 'AUTO',
      groupName: m.group_name || '', notificationGroupId: m.notification_group_id != null ? String(m.notification_group_id) : '', teamId: m.team_id != null ? String(m.team_id) : '', tags: m.tags || '',
      notifyEmail: m.notify_email !== false, alertLevel: m.alert_level || 'WARNING', notifyWebhook: m.notify_webhook !== false,
      checkSslErrors: !!m.check_ssl_errors, sslExpiryReminders: !!m.ssl_expiry_reminders, domainExpiryReminders: !!m.domain_expiry_reminders,
      sslReminderDays: m.ssl_reminder_days || '30,14,7', domainReminderDays: m.domain_reminder_days || '30,14,7',
      intervalSeconds: m.interval_seconds ?? 300, timeoutMs: m.timeout_ms ?? 10000,
      confirmAttempts: m.confirm_attempts ?? 3, confirmIntervalSeconds: m.confirm_interval_seconds ?? 30,
      recoveryChecks: m.recovery_checks ?? 3, recoveryIntervalSeconds: m.recovery_interval_seconds ?? 30,
      active: m.active !== false,
      nocNotify: !!m.noc_notify, nocGroupIds: nocIdsFrom(m.noc_group_ids),
      // Gelişmiş istek (2026-10-01): sırlar (parola/başlık) write-only — boş başlar; Kopyala onları TAŞIMAZ.
      ...advFormFrom(m) }
  }
  function openEdit(row) {
    // Güncel satır (2026-10-09): detay kopyası bayat olabilir (liste yenilemesi / geri alma) — form ondan kurulursa kayıt
    // eski değerleri sessizce geri yazar. Listedeki satır kopyanın üstüne birleştirilir (bkz. utils/monitorDetailSync).
    const m = freshestRow(row, monitors)
    cancelTest()
    setTestResult(null); setDupSource(null); setAdvOpen(false)
    setForm(formFrom(m))
    setChangeNote('')
    setModal(m)
  }
  /** Kopyala: kaynağın birebir kopyası, YENİ kayıt modunda (create). Ad "(Kopya)" sonekli;
   *  kullanıcı genelde yalnız URL'i değiştirip kaydeder. Mükerrer koruması backend'de. */
  function openDuplicate(m) {
    cancelTest()
    setTestResult(null); setDupSource(m); setAdvOpen(false)
    setForm({ ...formFrom(m), name: duplicateName(m.name || m.url) })
    setModal('new')
  }
  function closeEdit() { cancelTest(); setModal(null); setTestResult(null); setDupSource(null); setChangeNote('') }

  async function runTest() {
    if (!form.url.trim()) return
    const my = ++testSeq.current   // bu formun testi — form kapanır / başka forma geçilirse yanıtı yok sayılır
    setTesting(true); setTestResult(null)
    try {
      const res = await api.monitoring.testHttp({
        url: normalizeUrl(form.url), method: form.method, expectedStatus: form.expectedStatus?.trim() || '200-399',
        timeoutMs: Number(form.timeoutMs), verifySsl: form.verifySsl, followRedirects: form.followRedirects, useProxy: form.useProxy || 'AUTO',
        // Gelişmiş istek (2026-10-01): yalnız formda YAZILI dolu değerler — boş bölüm eski yükü üretir
        ...httpAdvancedTestPayload(form, { canEditHeaders: globalAdmin, method: form.method }),
      })
      if (my !== testSeq.current) return   // geç yanıt: başka formun (ya da kapanmış formun) sonucu DEĞİL
      setTestResult(res?.success ? res.data : { error: res?.error || t('http.testError') })
    } finally {
      if (my === testSeq.current) setTesting(false)
    }
  }

  async function save() {
    // Gelişmiş istek alanları (2026-10-01): hatalıysa bölüm AÇILIR ki alanın altındaki hata görünsün ve odak oraya gitsin.
    const advErrors = validateHttpAdvanced(form, { method: form.method, canEditHeaders: globalAdmin, t })
    if (Object.values(advErrors).some(Boolean)) setAdvOpen(true)
    // Doğrulama hataları ALANIN ALTINDA + ilk hatalıya kaydırma (2026-09-30) — tost yok, kullanıcı hatayı aramaz.
    if (fe.check({
      url: !form.url.trim() && t('mon.fieldRequired'),
      teamId: (form.teamId === '' || form.teamId == null) && t('mon.teamRequired'),
      groupName: !form.groupName?.trim() && t('mon.groupRequired'),   // grup + etiket zorunlu (2026-09-18)
      tags: !form.tags?.trim() && t('mon.tagsRequired'),
      ...advErrors,
    })) return
    // Kayıtta 7/24 onayı (2026-11-15): 7/24 bildirimi kapalıysa sorulur; Vazgeç → form açık kalır.
    const noc = await nocConfirm.ask({ type: 'HTTP', monitorId: modal === 'new' ? null : modal?.id,
      nocNotify: form.nocNotify, locked: routingLock, groupIds: form.nocGroupIds })
    if (!noc) return
    if (noc.asked && noc.nocNotify) setForm((prev) => ({ ...prev, nocNotify: true }))
    setSaving(true)
    try {
      const payload = {
        name: (form.name || form.url).trim(), url: normalizeUrl(form.url), method: form.method,
        expectedStatus: form.expectedStatus?.trim() || '200-399', followRedirects: form.followRedirects, verifySsl: form.verifySsl, useProxy: form.useProxy || 'AUTO',
        groupName: form.groupName?.trim() || null, teamId: form.teamId === '' ? null : Number(form.teamId), tags: form.tags?.trim() || null,
        // Bos = takim varsayilani -> takim adresi (zincirin kalani).
        notificationGroupId: form.notificationGroupId === '' || form.notificationGroupId == null
          ? null : Number(form.notificationGroupId),
        notifyEmail: form.notifyEmail, alertLevel: form.alertLevel || 'WARNING', notifyWebhook: form.notifyWebhook,
        checkSslErrors: form.checkSslErrors, sslExpiryReminders: form.sslExpiryReminders, domainExpiryReminders: form.domainExpiryReminders,
        sslReminderDays: form.sslReminderDays?.trim() || '30,14,7', domainReminderDays: form.domainReminderDays?.trim() || '30,14,7',
        intervalSeconds: Number(form.intervalSeconds), timeoutMs: Number(form.timeoutMs),
        confirmAttempts: Number(form.confirmAttempts), confirmIntervalSeconds: Number(form.confirmIntervalSeconds),
        recoveryChecks: Number(form.recoveryChecks), recoveryIntervalSeconds: Number(form.recoveryIntervalSeconds),
        active: form.active,
        nocNotify: noc.nocNotify, nocGroupIds: nocGroupIdsBody(form.nocGroupIds),
        // Gelişmiş istek (2026-10-01): YALNIZ değişen alanlar (yeni/kopya: boştan farklı olanlar) + yazılmış sırlar.
        // Bölüme dokunulmadıysa hiçbir anahtar eklenmez → yük 2026-10-01 öncesiyle birebir aynı.
        ...httpAdvancedPayload(form, modal === 'new' ? ADV_EMPTY : advFormFrom(modal), { canEditHeaders: globalAdmin }),
      }
      // Not yalnız YAZILDIYSA gönderilir — boş alan payload'a girmez.
      if (changeNote.trim()) payload.changeNote = changeNote.trim()
      const res = modal === 'new'
        ? await api.monitoring.createHttpMonitor(payload)
        : await api.monitoring.updateHttpMonitor(modal.id, payload)
      await load(); setSaving(false)
      // API doğrulama kuralı alan hatası (İ3 §15): sunucunun `rules[N].<alan>` hatası kuralın altına düşer, bölüm açılır
      if (!res?.success && typeof res?.field === 'string' && /^rules(\[|$)/.test(res.field)) {
        setAdvOpen(true)
        fe.check({ [res.field]: res.error || t('http.rules.errServer') })
        return
      }
      if (!res?.success) { toast.error(res?.error || 'Error'); return }
      noc.done(res.data?.id)
      // Açık detayın kopyası da sunucu satırıyla tazelenir (2026-10-09): aynı pencereden ikinci "Düzenle" bayat kopyadan
      // kurulup ilk düzenlemeyi geri yazmasın. Yeni kayıt / başka izleme → kopyaya dokunulmaz (kimlik kapısı).
      setSelected((prev) => mergeSavedRow(prev, res.data))
      toast.success(t('http.saved')); closeEdit()
      // İlk / taze kontrol (2026-09-28): yeni kart boş kalmasın, hedefi değişen kart eski sonucu göstermesin. Liste
      // YÜKLENDİKTEN sonra başlar → kart ızgarada, dönen göstergeyle bekler (bkz. utils/checkAfterSave). Gizli
      // parola/başlık satırda geri okunamaz → yazıldıysa ayrıca bildirilir.
      if (shouldCheckAfterSave('http', { isNew: modal === 'new', before: modal, after: res.data,
        extraChanged: payload.basicAuthPass !== undefined || payload.customHeaders !== undefined })) startCheckAfterSave(checkNow, res.data)
    } finally {
      setSaving(false)
    }
  }

  /**

   * Silme — KARTTAN (satır). Hedef her zaman AÇIK bir argümandır: {@code onClick={deleteMonitor}}

   * biçiminde bağlanırsa React olay nesnesini ilk argüman yapar ve hedef sessizce yanlış olur.

   *

   * <p>Onay ŞART ve projenin diyaloğuyla alınır: kart üzerindeki tek tık yıkıcı bir işlemi

   * tetikliyor, sunucu HARD delete yapıyor ve açık alarmları kapatıyor. Mesaj hedefin ADINI

   * taşır — "bu monitör" demek hangi kartta olduğumuzu doğrulamıyordu.

   *

   * <p>Hata TOAST ile bildirilir: {@code saveError} yalnız düzenleme modalının içinde

   * çiziliyor, karttan silerken modal KAPALI olduğu için 403/409 sessizce yutulur ve

   * kullanıcı silindi sanırdı.

   */

  async function deleteMonitor(m) {

    if (!m || m === 'new') return

    const ok = await showConfirm({

      title: t('mon.deleteTitle'),

      message: t('mon.deleteMsg', m.name || m.url),

      confirmText: t('http.delete'),

      cancelText: t('http.cancel'),

      variant: 'danger',

    })

    if (!ok) return

    setDeleting(m.id)
    try {

      const res = await api.monitoring.deleteHttpMonitor(m.id)

      setDeleting(null)

      if (!res?.success) { toast.error(res?.error || t('mon.deleteError')); return }

      // Kart HEMEN düşer (işaret), açık detay kapanır; liste arka planda tazelenir — arayüz beklemez.
      markMonitorDeleted('http', m.id, res)
      setSelected((s) => (s?.id === m.id ? null : s))
      toast.success(t('http.deleted'))

      load()
    } finally {
      setDeleting(null)
    }
  }


  async function del() {
    if (!modal || modal === 'new') return
    // Kalıcı silme (2026-10-07): düzenleme penceresinden de ADIYLA ve geri alınamaz olduğu söylenerek onay alınır.
    if (!await showConfirm({ title: t('mon.deleteTitle'), message: t('mon.deleteMsg', modal.name || modal.url),
      confirmText: t('http.delete'), cancelText: t('http.cancel'), variant: 'danger' })) return
    const res = await api.monitoring.deleteHttpMonitor(modal.id)
    if (!res?.success) { toast.error(res?.error || 'Error'); return }
    const id = modal.id
    markMonitorDeleted('http', id, res)   // anında düşer; tazeleme arka planda
    setSelected((s) => (s?.id === id ? null : s))
    toast.success(t('http.deleted')); closeEdit()
    load()
  }

  async function checkNow(m) {
    // DÖNÜŞ DEĞERİ toplu koşum içindir: satırın ✓/✕ tik'ini ve hata metnini o belirler.
    // Tekil çağıran (kart/modal düğmesi) sonucu yok sayar — davranışı değişmez.
    return track(m.id, async () => {
      const res = await api.monitoring.triggerHttpCheck(m.id)
      if (res?.success) {
        setMonitors(prev => prev.map(x => x.id === m.id ? { ...x, ...res.data } : x))
        // Geçmiş ARTIK tazeleniyor (setHistReload): sekmenin kendi 30 sn'lik canlı yenilemesi
        // 1. sayfa dışında ve özel aralıkta KAPALI, dolayısıyla modaldan koşturulan kontrolün
        // sonucu hiç görünmeyebiliyordu. Sinyal remount ETMEZ — seçilen aralık/sayfa/filtre kalır.
        // (Eski hatalı loadHistory(m.id, rangeDays) çağrısı geri GELMEDİ; not aşağıda duruyor.)
        // Buradaki eski loadHistory(m.id, rangeDays) çağrısı geçmiş yönetimi o bileşene taşınırken
        // temizlenmemişti; ikisi de TANIMSIZ olduğu için modal açıkken kontrol butonu ReferenceError
        // atıyor, altındaki setChecking(null) hiç çalışmıyor ve buton kalıcı kilitleniyordu.
        // İşlevsel güncelleme (bayat kapanış YOK): yanıt gelene kadar pencere kapanmış ya da başka izlemeye
        // geçilmiş olabilir — A'nın sonucu B'nin penceresini değiştirmesin / kapalı pencereyi yeniden açmasın.
        setSelected(prev => (prev?.id === m.id ? withRowFlags(prev, res.data) : prev))
        setHistReload(k => k + 1)
        return { ok: true, data: res.data }
      }
      return { ok: false, error: res?.error || null, data: res?.data ?? null }
    })
  }

  const { teamOptions, hasTeamOptions } = useTeamOptions(monitors)
  const teamSelectOptions = useMemo(() => [...(isAdmin ? [{ value: '', label: t('http.noTeam') }] : []),   // "takımsız" yalnız admin: üye için takım zorunlu (2026-09-18)
    ...pickTeams.map(tm => ({ value: String(tm.id), label: tm.name }))], [isAdmin, pickTeams, t])
  // Değişiklik geçmişi `teamId` farkını ADA çevirebilsin — çıplak sayı okunmuyor.
  const teamNameById = useMemo(
    () => Object.fromEntries(teams.map(tm => [tm.id, tm.name])), [teams])
  // Filtre seçenekleri (grup/etiket) rol fark etmeksizin GÖRÜNEN listenin tamamından türer (2026-09-18,
  // kullanıcı isteği: filtreleme her yetkide). Sunucu zaten kapsamı uyguluyor; burada bir daha daraltmak
  // müdür/izleyici gibi çok takım gören rollerin başka takımın grubunu seçememesine yol açıyordu.
  const groupMonitors = monitors
  const groupNames = useMemo(
    () => [...new Set(groupMonitors.map(m => m.group_name).filter(Boolean))].sort((a, b) => a.localeCompare(b)),
    [groupMonitors])
  const hasGroupOptions = groupNames.length > 0
  // Etiket filtresi: grupla aynı sözleşme ('all' / '__none__' / etiket). Seçenekler listedeki etiketlerden türer.
  const tagNames = useMemo(() => tagNamesOf(groupMonitors), [groupMonitors])
  // Kutu etiketsiz izleme varken de görünür: "Etiketsiz" seçeneği eski (etiketsiz) kayıtları bulmanın yolu.
  const hasTagOptions = tagNames.length > 0 || groupMonitors.some(m => !(m.tags || '').trim())
  const tagFilterOptions = useMemo(() => [{ value: 'all', label: t('mon.allTags') },
    ...tagNames.map(x => ({ value: x, label: x })),
    ...(groupMonitors.some(m => !(m.tags || '').trim()) ? [{ value: '__none__', label: t('mon.noTags') }] : [])],
    [tagNames, groupMonitors, t])
  const groupFilterOptions = useMemo(() => [{ value: 'all', label: t('http.allGroups') },
    ...groupNames.map(g => ({ value: g, label: g })),
    ...(groupMonitors.some(m => !m.group_name) ? [{ value: '__none__', label: t('http.noGroup') }] : [])],
    [groupNames, groupMonitors, t])
  // Form içi grup dropdown'ı takım+tür kapsamlı endpoint'ten (liste filtresi değil): admin başka takımın grubunu görmez.
  const groupSelectOptions = useMemo(() => teamGroups.map(g => ({ value: g.name, label: g.name })), [teamGroups])

  // Vekil süzgeci seçenekleri (2026-09-22): gerçekte kullanılan yola göre (proxy_effective).
  const proxyFilterOptions = useMemo(() => [{ value: 'all', label: t('mon.proxy.filterAll') },
    { value: 'proxy', label: t('mon.proxy.filterProxy') }, { value: 'direct', label: t('mon.proxy.filterDirect') }], [t])
  const scoped = useMemo(() => monitors.filter(m => {
    if (!matchesTeamAndGroup(m, teamFilter, groupFilter)) return false
    if (!matchesTag(m, tagFilter)) return false
    if (!matchesProxy(m, proxyFilter)) return false
    if (matchesGroupOrTagText(m, search)) return true   // grup adı / etiket metni de aranır (2026-09-18)
    if (!search.trim()) return true
    return matchesSearchText(search, [m.url, m.name, m.tags])
  }), [monitors, teamFilter, groupFilter, tagFilter, proxyFilter, search])

  const counts = useMemo(() => {
    const c = { total: scoped.length, up: 0, down: 0, error: 0, alarm: 0, unacked: 0 }
    for (const m of scoped) {
      if (m.status === 'up') c.up++
      else if (m.status === 'down') c.down++
      else if (m.status === 'error') c.error++
      if (m.active_alarm) { c.alarm++; if (!m.alarm_acknowledged) c.unacked++ }
    }
    return c
  }, [scoped])

  const displayMonitors = useMemo(() => {
    if (!statFilter || statFilter === 'total') return scoped
    const pred = {
      up:      m => m.status === 'up',
      down:    m => m.status === 'down',
      error:   m => m.status === 'error',
      alarm:   m => m.active_alarm,
      unacked: m => m.active_alarm && !m.alarm_acknowledged,
    }[statFilter]
    return pred ? scoped.filter(pred) : scoped
  }, [scoped, statFilter])

  // Sayfalama filtrelenmiş listenin ÜZERİNE. İstatistik kartları ise KAPSAM listesinden
  // (`scoped` = takım + grup + arama) sayılır; kart filtresi (statFilter) sayima GIRMEZ.
  // Kartlar ham `monitors` uzerinden sayilirsa filtre secilince liste daralir ama kartlar
  // kuresel sayiyi gostermeye devam eder (DNS/Port sayfalarinda tam bu olmustu).
  // Varsayılan kart sırası (2026-10-01): sorunlu önce → grup adı A→Z (grup içinde ad) → grupsuzlar ada göre
  const orderedMonitors = useMemo(() => sortMonitorsDefault(displayMonitors, 'http'), [displayMonitors])
  const pager = usePagination(orderedMonitors, {
    listKey: 'http-monitors', preset: 'page', resetDeps: [search, teamFilter, groupFilter, tagFilter, proxyFilter, statFilter],
    initialPage: readUrlInt('page', 1), initialSize: readUrlInt('ps', null),
  })

  // Paylaşılabilir URL: görünür durum (filtre/arama/sayfa/açık modal) adres çubuğunda yaşar;
  // varsayılan değerler param üretmez (temiz URL). Yazım debounce'lu replaceState (useUrlQuerySync).
  useUrlQuerySync({
    ...monitorUrlState({ teamFilter, groupFilter, tagFilter, proxyFilter, search, statFilter, pager }),
    monitor: selected?.id ?? null,
    mtab: selected && detailTab !== 'control' ? detailTab : null,
    // Tanılama penceresinde gösterilen çalıştırma (2026-10-02) — bağlantı paylaşılınca KAYITLI sonuç açılır
    hdx: selected && httpDx?.monitorId === selected.id && canDiagnoseRow(selected) ? (httpDx.runId ?? null) : null,
    // range/hfrom/hto/hst artık CheckHistoryTab'ın kendi URL senkronunda
  })

  const statItems = [
    { key: 'total',   Icon: LayoutDashboard, label: t('http.dashTotal'),   value: counts.total,   cls: 'total'    },
    { key: 'up',      Icon: CheckCircle2,    label: t('http.dashUp'),      value: counts.up,      cls: 'valid'    },
    { key: 'down',    Icon: TriangleAlert,   label: t('http.dashDown'),    value: counts.down,    cls: 'critical' },
    { key: 'error',   Icon: ServerCrash,     label: t('http.dashError'),   value: counts.error,   cls: 'error'    },
    { key: 'alarm',   Icon: Siren,           label: t('http.dashAlarm'),   value: counts.alarm,   cls: 'high'     },
    { key: 'unacked', Icon: BellDot,         label: t('http.dashUnacked'), value: counts.unacked, cls: 'warning'  , hint: t('mondash.unackedHint') },
  ]
  const onStatClick = (key) => setStatFilter(k => k === key ? null : key)

  const toggleStats = () => { if (statsVisible) setStatFilter(null); setStatsVisible(v => !v) }

  // Durum sözlüğü (kart şeridi / rozet / detay kenarı): up | down | unknown.
  const statusKey = (m) => (m?.status === 'up' ? 'up' : m?.status === 'unknown' ? 'unknown' : 'down')
  function statusBadge(m) {
    const s = m?.status
    const label = s === 'up' ? t('http.statusOk')
      : s === 'unknown' ? t('http.statusUnknown')
      : s === 'error' ? t('http.statusError') : t('http.statusDown')
    return <MonitorStatusBadge status={statusKey(m)}>{label}</MonitorStatusBadge>
  }

  const selectedTeamLabel = canPickTeam
    ? (pickTeams.find(tm => String(tm.id) === String(form.teamId))?.name || t('http.noTeam'))
    : (defaultTeamName || t('http.noTeam'))

  // Kart ızgarası (2026-11-06, performans PF4 O2): yalnız KENDİ verisi değişince çizilir. Form state'i bu
  // sayfada; eskiden formdaki her tuş 25–100 kartın hepsini yeniden çiziyordu. Çizim girdileri bağımlılık
  // listesinde; olay işleyicileri olay anında en güncel kopyadan okunur (useCardHandlers — bayat kapanış yok).
  const cardEv = useCardHandlers({ openDetail, toggleBulk, resume, checkNow, openEdit, openDuplicate, deleteMonitor })
  const cardGrid = useMemo(() => (
    <div className="upt-grid" data-tour="mon-cards" data-density={density}>
      {pager.pageItems.map(m => (
        /* Kart sunumu http/HttpMonitorCard'da (MonitorCard ailesi, stretched button). Sayfaya ait kablolama
           yuva olarak geçer: toplu seçim kutusu (seçim kümesi burada), meta (zorlanmış vekil kipinde yol rozeti kip
           çipine bırakılır — metaRow) ve eylemler (yetki + işleyiciler burada). */
        <HttpMonitorCard key={m.id} monitor={m} canEdit={canManageRow(m)} density={density} running={isRunning(m.id)} status={statusKey(m)} badge={statusBadge(m)} onOpen={() => cardEv.current.openDetail(m)}
          spark={sparks[String(m.id)]} sla={sla.data[String(m.id)]} slaTarget={sla.target} slaDays={sla.days}
          select={canManageRow(m) && (
            <Checkbox className={CARD_CHECK} checked={bulkSel.has(m.id)} onCheckedChange={() => cardEv.current.toggleBulk(m.id)} aria-label={t('bulk.selectOneFor', m.url)} />
          )}
          meta={<MonitorCardMeta monitor={httpMetaRow(m)} />}
          actions={(canManageRow(m) || canCheckRow(m) || canDeleteRow(m)) && (   // yalnız çalıştırma / silme yetkisi de (paylaşım, 2026-10-12)
            <MonitorCardActions onResume={canManageRow(m) ? () => cardEv.current.resume(m) : undefined} resuming={isResuming(m.id)} rowLabel={m.url}
              running={isRunning(m.id)}
              onCheck={canCheckRow(m) ? () => cardEv.current.checkNow(m) : undefined} onEdit={canManageRow(m) ? () => cardEv.current.openEdit(m) : undefined} onDuplicate={canManageRow(m) ? () => cardEv.current.openDuplicate(m) : undefined}
              checkTitle={t('http.check')} editTitle={t('http.edit')}
              onDelete={canDeleteRow(m) ? () => cardEv.current.deleteMonitor(m) : undefined}
              deleting={deleting === m.id} deleteTitle={t('http.delete')} />
          )} />
      ))}
    </div>
    // eslint-disable-next-line react-hooks/exhaustive-deps -- çizim girdileri tam; işleyiciler cardEv'den okunur
  ), [pager.pageItems, density, isRunning, isResuming, deleting, bulkSel, sparks, sla, t, isAdmin, isTeamAdmin, isOwnTeam])

  // ── Ekle / Düzenle formu ── (örtü tıklaması ve Escape KAPATMAZ — veri kaybı önlenir; bkz. MonitorFormModal)
  // Detay penceresi açıkken form ONUN İÇİNDE çizilir: ModalShell iç içe derinliği React ağacından okur,
  // böylece form (ve örtüsü) detay penceresinin ÜSTÜNDE katmanlanır — eskiden aynı katmandaki iki
  // elle kurulu örtü DOM sırasıyla üst üste biniyordu.
  const formModal = modal && (
    <MonitorFormModal onClose={closeEdit} icon={Globe}
      title={modal === 'new' ? t('http.modalNew') : t('http.modalEdit')}
      duplicate={!!dupSource} busy={saving}
      // Meşgul evresi BAŞLIKTA (Kaydediliyor… / Test ediliyor… N sn): alt bardaki düğme metinleri sabit kalır, hiçbir düğme kaymaz (2026-09-19, envanter formuyla aynı desen).
      busyLabel={saving ? t('mon.saving') : testing ? t('http.testing') : null}
      footer={<>
        <Button variant="secondary" className="mr-auto" onClick={runTest}
          aria-busy={testing || undefined} disabled={testing || !form.url.trim()}>
          <FlaskConical size={14} />{t('http.test')}
        </Button>
        {modal !== 'new' && canDeleteRow(modal) && <Button variant="destructive" onClick={del}><Trash2 size={14} />{t('http.delete')}</Button>}
        <Button variant="secondary" onClick={closeEdit}>{t('http.cancel')}</Button>
        <Button onClick={save} aria-busy={saving || undefined} disabled={saving || !form.url.trim() || !form.teamId}>{t('http.save')}</Button>
      </>}>
      {dupSource
        ? <AlertBanner tone="info" icon={Copy}>{t('mon.duplicateHint')}</AlertBanner>
        : <AlertBanner tone="info" icon={Globe}>{t('http.typeInfo')}</AlertBanner>}

      {modal === 'new' && teamless && <FormNoTeamAlert />}
      <FormGrid>
        <FormField full label={t('http.url')} required {...fe.fieldProps('url')} hint={t('http.urlHint')}>
          {({ id, describedBy }) => (
            <Input id={id} aria-describedby={describedBy} value={form.url} placeholder="https://example.com" autoFocus={!!dupSource}
              onChange={e => { setForm(f => ({ ...f, url: e.target.value })); fe.clear('url') }}
              onBlur={e => { const n = normalizeUrl(e.target.value); if (n !== e.target.value) setForm(f => ({ ...f, url: n })) }} />
          )}
        </FormField>

        <FormField label={t('http.method')}>
          {({ id }) => (
            <SearchableSelect id={id} value={form.method} onChange={v => setForm(f => ({ ...f, method: v }))}
              options={METHODS.map(x => ({ value: x, label: x }))} />
          )}
        </FormField>
        <FormField label={t('http.expectedStatus')}>
          {({ id }) => (
            <Input id={id} value={form.expectedStatus} placeholder="200, 2xx, 200-399" onChange={e => setForm(f => ({ ...f, expectedStatus: e.target.value }))} />
          )}
        </FormField>
        <CheckField checked={form.followRedirects} onCheckedChange={v => setForm(f => ({ ...f, followRedirects: v }))} label={t('http.followRedirects')} />
        <CheckField checked={form.verifySsl} onCheckedChange={v => setForm(f => ({ ...f, verifySsl: v }))} label={t('http.verifySsl')} />
        {/* Kurumsal vekil (2026-09-21): sertifika envanteriyle aynı karar; düzenlemede etkin sonuç ipucu */}
        <LabelSlot full>
          <MonitorProxyField value={form.useProxy} onChange={v => setForm(f => ({ ...f, useProxy: v }))}
            effective={modal && typeof modal === 'object' && modal.proxy_effective ? { via: modal.proxy_effective, source: modal.proxy_source, bypassed: modal.proxy_bypassed, mode: modal.use_proxy } : null} />
        </LabelSlot>

        <FormField label={t('http.name')}>
          {({ id }) => (
            <Input id={id} value={form.name} placeholder={form.url} onChange={e => setForm(f => ({ ...f, name: e.target.value }))} />
          )}
        </FormField>
        <FormField label={t('http.team')} required {...fe.fieldProps('teamId')}>
          {({ id }) => canPickTeam
            ? <SearchableSelect id={id} value={form.teamId} onChange={v => { setForm(f => ({ ...f, teamId: v })); fe.clear('teamId') }} {...formTeamSelect(modal, teamSelectOptions, pickTeams)} searchThreshold={2} />
            : <Input id={id} value={defaultTeamName || t('http.noTeam')} disabled />}
        </FormField>

        <FormField full label={t('http.group')} required {...fe.fieldProps('groupName')}>
          {({ id }) => (
            <SearchableSelect id={id} value={form.groupName} onChange={v => { setForm(f => ({ ...f, groupName: v })); fe.clear('groupName') }}
              options={[{ value: '', label: t('http.noGroup') }, ...groupSelectOptions]}
              creatable onCreate={() => {}} searchThreshold={2} placeholder={t('http.noGroup')} />
          )}
        </FormField>
        <NotifyChannels locked={routingLock}
          notifyEmail={form.notifyEmail} notifyWebhook={form.notifyWebhook}
          alertLevel={form.alertLevel} onAlertLevelChange={v => setForm(f => ({ ...f, alertLevel: v }))}
          onChange={patch => setForm(f => ({ ...f, ...patch }))}
          teamLabel={selectedTeamLabel} teamId={form.teamId}
          groupId={form.notificationGroupId}
          onGroupChange={v => setForm(f => ({ ...f, notificationGroupId: v }))} />
        <NocNotifyField disabled={routingLock} type="HTTP" checked={form.nocNotify} groupIds={form.nocGroupIds} canOpenSettings={globalAdmin}
          onChange={patch => setForm(f => ({ ...f, ...patch }))} />
        <IntervalSlider options={INTERVALS} value={form.intervalSeconds}
          onChange={v => setForm(f => ({ ...f, intervalSeconds: v }))} />
        <FormHint>{t('http.groupInfo')}</FormHint>

        {/* Etiketler */}
        <FormSection title={t('http.tagsTitle')} required {...fe.fieldProps('tags')} hint={t('http.tagsHint')}>
          <TagInput value={form.tags} onChange={v => { setForm(f => ({ ...f, tags: v })); fe.clear('tags') }} placeholder={t('http.tagsPlaceholder')} suggestions={teamTags} />
        </FormSection>

        {/* SSL + Domain kontrolleri */}
        <FormSection title={t('http.sslSectionTitle')} icon={ShieldCheck}>
          <CheckField checked={form.checkSslErrors} onCheckedChange={v => setForm(f => ({ ...f, checkSslErrors: v }))} label={t('http.checkSslErrors')} />
          <CheckField checked={form.sslExpiryReminders} onCheckedChange={v => setForm(f => ({ ...f, sslExpiryReminders: v }))} label={t('http.sslExpiryReminders')} />
          {form.sslExpiryReminders && (
            <InlineField label={t('http.reminderDays')}>
              {({ id }) => <Input id={id} className="h-8 w-36" value={form.sslReminderDays} placeholder="30,14,7" onChange={e => setForm(f => ({ ...f, sslReminderDays: e.target.value }))} />}
            </InlineField>
          )}
          <CheckField checked={form.domainExpiryReminders} onCheckedChange={v => setForm(f => ({ ...f, domainExpiryReminders: v }))} label={t('http.domainExpiryReminders')} />
          {form.domainExpiryReminders && (
            <InlineField label={t('http.reminderDays')}>
              {({ id }) => <Input id={id} className="h-8 w-36" value={form.domainReminderDays} placeholder="30,14,7" onChange={e => setForm(f => ({ ...f, domainReminderDays: e.target.value }))} />}
            </InlineField>
          )}
          <FormHint full={false}>{t('http.whoisHint')}</FormHint>
        </FormSection>

        {/* Alarm hassasiyeti */}
        <FormField label={t('http.confirmAttempts')}>
          {({ id }) => <Input id={id} type="number" min="0" max="10" value={form.confirmAttempts} onChange={e => setForm(f => ({ ...f, confirmAttempts: Number(e.target.value) }))} />}
        </FormField>
        <FormField label={t('http.confirmInterval')}>
          {({ id }) => <Input id={id} type="number" min="10" max="600" value={form.confirmIntervalSeconds} onChange={e => setForm(f => ({ ...f, confirmIntervalSeconds: Number(e.target.value) }))} />}
        </FormField>
        <FormField label={t('http.recoveryChecks')}>
          {({ id }) => <Input id={id} type="number" min="1" max="20" value={form.recoveryChecks} onChange={e => setForm(f => ({ ...f, recoveryChecks: Number(e.target.value) }))} />}
        </FormField>
        <FormField label={t('http.recoveryInterval')}>
          {({ id }) => <Input id={id} type="number" min="10" max="600" value={form.recoveryIntervalSeconds} onChange={e => setForm(f => ({ ...f, recoveryIntervalSeconds: Number(e.target.value) }))} />}
        </FormField>
        <FormField label={t('http.timeout')}>
          {({ id }) => <Input id={id} type="number" value={form.timeoutMs} onChange={e => setForm(f => ({ ...f, timeoutMs: Number(e.target.value) }))} />}
        </FormField>
        <CheckField checked={form.active} onCheckedChange={v => setForm(f => ({ ...f, active: v }))} label={t('http.active')} className="self-center" />
        <FormHint>ⓘ {t('http.confirmHint')}</FormHint>

        {/* Gelişmiş istek (2026-10-01, onaylı öneri 9): başlık / Basic auth / POST gövdesi / JSON doğrulaması / yavaş
            yanıt alarmı — varsayılan KAPALI, hepsi isteğe bağlı (components/http/HttpAdvancedRequestSection) */}
        <HttpAdvancedRequestSection form={form} setForm={setForm} fe={fe} method={form.method}
          canEditHeaders={globalAdmin} open={advOpen} onOpenChange={setAdvOpen}
          stored={modal && modal !== 'new'
            ? { hasHeaders: !!modal.has_custom_headers, headerNames: modal.custom_header_names, hasPass: !!modal.has_basic_auth_pass }
            : {}} />
      </FormGrid>

      {testResult && (
        <AlertBanner className="mt-3"
          tone={testResult.error ? 'danger' : testResult.condition_met ? 'success' : 'warning'}
          icon={testResult.error || !testResult.condition_met ? AlertTriangle : undefined}
          title={testResult.error ? t('http.testError') : testResult.condition_met ? t('http.testMet') : t('http.testNotMet')}>
          {testResult.error
            ? testResult.error
            : <>
                {testResult.http_status != null && <>HTTP {testResult.http_status}</>}
                {testResult.response_ms != null && <> · {testResult.response_ms}ms</>}
                {testResult.expected_status && <> · {t('http.expectedStatus')}: {testResult.expected_status}</>}
                {testResult.via && <> · {testResult.via === 'proxy' ? t('mon.proxy.effProxy') : t('mon.proxy.effDirect')}</>}
              </>}
        </AlertBanner>
      )}
      {/* Form testi düştüyse aynı tanı paneli (kaydetmeden önce "neden" görülsün) — 2026-09-22 */}
      {testResult && !testResult.condition_met && (testResult.error || testResult.http_status != null) && (
        <HttpErrorDetail t={t} check={{ id: 'test', ok: false, error: testResult.error, http_status: testResult.http_status, checked_at: new Date().toISOString(), error_detail: testResult.error_detail }} />
      )}
      {/* Yalnız DÜZENLEMEDE: "neden" sorusu ancak var olan bir şey değişince anlamlı. */}
      {modal !== 'new' && (
        <ChangeNoteField t={t} id="http-change-note" value={changeNote} onChange={setChangeNote} />
      )}
      {nocConfirm.dialog}
    </MonitorFormModal>
  )

  return (
    <div className="upt-page">
      <MonitorPageHeader showActions={!alarmsView.active} type="http" title={t('http.pageTitle')} subtitle={t('http.subtitle')}
        // "Arızalı" = kartı kırmızı olan her izleme: yanlış kod (down) + yanıt alınamayan (error: zaman aşımı / DNS / TLS)
        // — statusKey ikisini de 'down' çizer ve önce sıralar (2026-10-22, UIM-22)
        count={loading ? null : monitors.length} down={counts.down + counts.error}
        refreshEvery={REFRESH_INTERVAL} refreshResetKey={loadNonce} onRefresh={load} refreshing={loading} csv
        check={{ count: checkable.length, running: checkRun.running, done: checkRun.run?.rows.length ?? 0, total: checkRun.run?.total ?? 0, onOpen: checkRun.openPicker }}
        canWrite={canWrite} onNew={openNew} newLabel={t('http.addMonitor')}>
        <MonitorViewSwitch view={alarmsView} />
      </MonitorPageHeader>
      <MonitorPageBody view={alarmsView}>

      <MonitorHowBox bullets={[t('http.how1'), t('http.how2'), t('http.how3'), t('http.how4')]} />

      <MonitorStatsSection
        loading={loading} total={monitors.length}
        statsVisible={statsVisible} onToggle={toggleStats}
        items={statItems} activeFilter={statFilter}
        onStatClick={onStatClick} onClearFilter={() => setStatFilter(null)}
        shownCount={displayMonitors.length} />

      {!loading && monitors.length > 0 && (
        <div className="upt-toolbar" style={{ justifyContent: 'flex-end', gap: 8 }}>
          {/* Kart görünümü (Kompakt / Zengin) araç çubuğunun İLK öğesi: mr-auto süzgeçleri sağda tutar; telefonda satır sarar */}
          <CardDensityToggle value={density} onChange={setDensity} className="mr-auto" />
          {hasGroupOptions && <SearchableSelect value={groupFilter} onChange={setGroupFilter} options={groupFilterOptions} searchThreshold={2} ariaLabel={t('flt.group')} />}
          {hasTagOptions && <SearchableSelect value={tagFilter} onChange={setTagFilter} options={tagFilterOptions} searchThreshold={2} ariaLabel={t('flt.tag')} />}
          <SearchableSelect value={proxyFilter} onChange={setProxyFilter} options={proxyFilterOptions} ariaLabel={t('mon.proxy.label')} />
          {hasTeamOptions && <SearchableSelect value={teamFilter} onChange={setTeamFilter} options={teamOptions} ariaLabel={t('flt.team')} />}
          <Input type="text" className="w-full sm:w-auto sm:max-w-xs sm:min-w-[200px]" placeholder={t('http.searchPlaceholder')} aria-label={t('http.searchPlaceholder')}
            value={search} onChange={e => setSearch(e.target.value)} data-page-search="" />
        </div>
      )}

      {loading ? <LoadingBlock label={t('tbl.loading')} fullWidth /> : loadError && monitors.length === 0 ? (
        <AlertBanner tone="danger" title={t('mon.loadError')} role="alert"
          actions={<Button variant="secondary" size="sm" onClick={load}>{t('hist.retry')}</Button>}>
          {String(loadError)}
        </AlertBanner>
      ) : monitors.length === 0 ? (
        <MonitorEmptyState type="http" canWrite={canWrite} onNew={openNew} onImported={load} title={canWrite ? t('http.noMonitorsAdmin') : t('http.noMonitors')} description={canWrite ? t('empty.hintMonitorsAdmin') : t('empty.hintMonitors')} />
      ) : (
        <>
        <BulkActionBar selected={bulkSel} items={pager.pageItems.filter(canManageRow)} teams={teams} canDelete={canDeleteRow} nocType="HTTP"
          api={{ update: api.monitoring.updateHttpMonitor, remove: api.monitoring.deleteHttpMonitor }}
          onClear={() => setBulkSel(new Set())} onPrune={setBulkSel} onDone={load}
          onToggleAll={() => setBulkSel((s) => { const vis = pager.pageItems.filter(canManageRow); const all = vis.every((m) => s.has(m.id)); return all ? new Set() : new Set(vis.map((m) => m.id)) })} />
        {/* Süzgeç/arama hiçbir izlemeyi bırakmadıysa boş alan yerine açık mesaj (2026-09-22; vekil süzgeciyle görünür oldu) */}
        {displayMonitors.length === 0 && <StatusBlock tone="neutral" icon={Inbox} title={t('mon.noFilterMatch')} description={t('empty.hintFilter')} />}
        {cardGrid}
        <PaginationBar {...pager} />
        </>
      )}

      {/* ── Detay penceresi (ui/ModalShell) ── */}
      {selected && (
        <MonitorDetailModal onClose={closeDetail} status={statusKey(selected)} badge={statusBadge(selected)} title={selected.url} noc={{ type: 'HTTP', monitor: selected, canEdit: canManageRow(selected) }}
          actions={
            /* Hızlı eylemler KARTIN aynısı (MonitorModalActions): detayı açan kişi kontrol
               koşturmak ya da ayarı düzeltmek için modalı kapatıp karta dönmesin. Yetki
               kapıları da kartla birebir — modal ayrı bir yetki yüzeyi DEĞİL. */
            <MonitorModalActions
              onResume={canManageRow(selected) && !selected.active ? () => resume(selected) : undefined}
              resuming={isResuming(selected.id)}
              running={isRunning(selected.id)}
              onCheck={canCheckRow(selected) ? () => checkNow(selected) : undefined}
              checkTitle={t('http.check')}
              onEdit={canManageRow(selected) ? () => openEdit(selected) : undefined}
              editTitle={t('http.edit')}
              onDuplicate={canManageRow(selected) ? () => openDuplicate(selected) : undefined}
              onDelete={canDeleteRow(selected) ? () => deleteMonitor(selected) : undefined}
              deleting={deleting === selected.id}
              deleteTitle={t('http.delete')}
              onClose={closeDetail}>
              {/* Uçtan uca tanılama (2026-10-02) — yalnız `can_diagnose` satırında; paylaşılan eylem grubuna çocuk olarak
                  (MonitorModalActions değişmedi, diğer sekiz tür aynı çizilir) */}
              {canDiagnoseRow(selected) && (
                <Button type="button" variant="outline" size="icon-sm" data-slot="httpdx-open"
                  className={cn(MON_ACT, 'pointer-coarse:size-10', MON_ACT_TONE.edit)}
                  onClick={() => openDiagnose(selected)} title={t('httpdx.open')} aria-label={t('httpdx.open')}>
                  <Stethoscope size={13} aria-hidden="true" />
                </Button>
              )}
              {/* Dinamik taban çizgisi (2026-11-12) — yalnız düzenleyebilen; yanıt-süresi anomalisi yapılandırması */}
              {canManageRow(selected) && (
                <Button type="button" variant="outline" size="icon-sm" data-slot="baseline-open"
                  className={cn(MON_ACT, 'pointer-coarse:size-10', MON_ACT_TONE.edit)}
                  onClick={() => openBaseline(selected)} title={t('baseline.open')} aria-label={t('baseline.open')}>
                  <Activity size={13} aria-hidden="true" />
                </Button>
              )}
              <CopyLinkButton iconOnly variant="outline" />
            </MonitorModalActions>
          }>
          <DetailDivider className="mt-0" />
          <DetailSummary items={[
            { key: 'ok', value: summary.total > 0 ? formatPercent(Math.round((summary.total - summary.down) * 1000 / summary.total) / 10) : '—', label: t('http.sumOk'), hint: t('http.sumOkHint') },
            { key: 'total', value: summary.total, label: t('http.sumTotal'), hint: t('http.sumTotalHint') },
            { key: 'inc', value: summary.down, label: t('http.sumIncidents'), hint: t('http.sumIncidentsHint') },
            { key: 'method', value: selected.method || 'GET', label: t('http.method') },
            selected.http_status != null && { key: 'http', value: selected.http_status, label: 'HTTP' },
            selected.checked_at && { key: 'last', value: formatDateSec(selected.checked_at), label: t('http.lastCheck'), time: true },
          ]} />
          <DetailDivider />
          <DetailInfoCard title={t('http.reqSettings')} rows={[
            [t('http.expectedStatus'), selected.expected_status || '200-399'],
            [t('http.followRedirects'), <OnOff key="fr" on={selected.follow_redirects !== false} onText={t('http.on')} offText={t('http.off')} />],
            [t('http.verifySsl'), <OnOff key="vs" on={!!selected.verify_ssl} onText={t('http.on')} offText={t('http.off')} />],
            selected.proxy_effective && [t('mon.proxy.label'),
              <span key="px"><ProxyViaBadge via={selected.proxy_effective} source={selected.proxy_source} bypassed={selected.proxy_bypassed} /> <span className="text-muted-foreground">· {t(`mon.proxy.${selected.use_proxy || 'AUTO'}`)}</span></span>],
            [t('http.sslSectionTitle'), [selected.check_ssl_errors && t('http.checkSslErrors'), selected.ssl_expiry_reminders && t('http.sslExpiryReminders'), selected.domain_expiry_reminders && t('http.domainExpiryReminders')].filter(Boolean).join(' · ') || t('http.none')],
            // Gelişmiş istek (2026-10-01) — yalnız KULLANILIYORSA satır çizilir; sır değerleri hiç gelmez
            (selected.basic_auth_user || selected.has_custom_headers) && [t('http.adv.detailAuth'),
              [selected.basic_auth_user && t('http.adv.detailBasic', selected.basic_auth_user), selected.has_custom_headers && t('http.adv.detailHeaders')].filter(Boolean).join(' · ')],
            selected.method === 'POST' && selected.request_body && [t('http.adv.detailBody'),
              t('http.adv.detailBodyValue', selected.request_content_type || 'application/json', String(selected.request_body).length)],
            selected.json_path && [t('http.adv.detailJson'),
              selected.json_expected ? `${selected.json_path} = "${selected.json_expected}"` : t('http.adv.detailJsonExists', selected.json_path)],
            selected.slow_response_enabled && [t('http.adv.detailSlow'), t('http.adv.detailSlowValue', selected.slow_threshold_ms ?? 3000)],
          ]} />
          {/* Sekme değişince seçili kontrol DÜŞER. Tanı penceresi `detailTab === 'control'`
              koşuluyla gizleniyordu ama `selCheck` ayakta kalıyordu: kullanıcı pencere açıkken
              başka sekmeye geçip geri döndüğünde pencere kendiliğinden yeniden açılıyordu —
              üstelik 30 sn'lik canlı yenileme listeyi tazelediyse artık listede olmayan bir
              satırın tanısıyla. */}
          <DetailTabs value={detailTab} onValueChange={(v) => { setDetailTab(v); setSelCheck(null) }}
            countsFor={{ kind: 'http', monitorId: selected.id, notesType: 'HTTP', notesTarget: selected.url, openAlerts: selected.active_alarm ? 1 : 0 }}
            tabs={[['control', t('hist.tab')], ['alerts', t('http.tabAlerts')], ['chart', t('http.tabChart')],
              ['notes', t('http.tabGuide')],
              // Yapılandırma geçmişi — kontrol geçmişiyle (ilk sekme) KARIŞTIRILMAMALI:
              // orası "hedef ayakta mıydı", burası "ayarları kim değiştirdi".
              ['changes', t('chg.tab')]]}>
            <TabsContent value="control">
              <CheckHistoryTab kind="http" monitorId={selected.id} listKey="http-history" reloadSignal={histReload}
                columns={[t('http.colTime'), t('http.colStatus'), 'HTTP', t('http.colDetail')]}
                onCounts={(c) => setSummary({ total: c.total, down: c.fail })}
                renderRow={(c) => {
                  // Başarısız satırın Detay hücresi GERÇEK bir düğme (2026-09-23 kullanıcı isteği): tanı artık
                  // listenin altında değil, kendi penceresinde açılıyor. Düğme olması aynı zamanda klavyeyle
                  // (Tab + Enter/Space) açılmasını sağlıyor — eskiden salt `cursor:pointer` span'di.
                  const bad = !c.ok
                  const open = bad ? () => setSelCheck(c) : undefined
                  const clk = bad ? { style: { cursor: 'pointer' }, onClick: open } : {}
                  const detailText = c.error || (c.response_ms != null ? `${c.response_ms} ms` : '—')
                  return (<>
                    <span className="upt-rt-time" {...clk}>{formatDateSec(c.checked_at)}</span>
                    {/* Yanıt GELDİYSE (durum kodu var) hata metni "Hata" değil "Kapalı"dır — JSON doğrulaması (2026-10-01).
                        Bu tarihten önce hatalı satırların hiçbirinde durum kodu yoktu: eski satırlar aynı okunur. */}
                    <span className={c.ok ? 'upt-rt-up' : 'upt-rt-down'} {...clk}>{c.ok ? t('http.statusOk') : (c.error && c.http_status == null ? t('http.statusError') : t('http.statusDown'))}</span>
                    <span className="upt-rt-ms" {...clk}>{c.http_status ?? '—'}</span>
                    {bad
                      ? <Button type="button" variant="ghost" size="xs" onClick={open} title={c.error || undefined}
                          className="h-auto min-w-0 justify-between gap-2 px-1.5 py-0.5 text-left font-normal whitespace-normal text-destructive hover:bg-destructive/10 hover:text-destructive pointer-coarse:min-h-10"
                          /* Erişilebilir ad ZAMANI da taşır: aynı hata art arda tekrarladığında
                             (tipik durum — 32 satırın hepsi "HTTP connect timed out") yalnız hata
                             metniyle satırlar ekran okuyucuda birbirinin aynı okunuyor ve klavye
                             kullanıcısı hangi kontrolde olduğunu ayırt edemiyordu. */
                          aria-label={`${formatDateSec(c.checked_at)} · ${detailText} — ${t('httpdiag.rowOpenAria')}`}>
                          <span className="min-w-0 [overflow-wrap:anywhere]">{detailText}</span>
                          <span className="inline-flex shrink-0 items-center gap-0.5 text-xs font-semibold text-primary">{t('httpdiag.rowShow')}<ChevronRight size={12} aria-hidden="true" /></span>
                        </Button>
                      : <span className="upt-rt-ms">{detailText}</span>}
                  </>)
                }} />
            </TabsContent>

            <TabsContent value="alerts"><AlertHistory domain={selected.url} types={alertTypesFor('http')} /></TabsContent>

            <TabsContent value="chart">
              <Suspense fallback={<LoadingBlock label={t('modal.loading')} className="upt-modal-loading" />}>
                <ResponseTimeChart monitorId={selected.id} kind="http" slowThreshold={selected.slow_response_enabled ? selected.slow_threshold_ms : null} />
              </Suspense>
            </TabsContent>

            <TabsContent value="notes">
              <Suspense fallback={<LoadingBlock label={t('modal.loading')} className="upt-modal-loading" />}>
                <MonitorNotes type="HTTP" target={selected.url} teamId={selected.team_id}
                  // Yalnız paylaşımla görülen izlemede not / rehber yazmak DÜZENLEME ister (2026-10-12); diğerinde varsayılan
                  canManage={canManageRow(selected)} />
              </Suspense>
            </TabsContent>

            <TabsContent value="changes">
              <Suspense fallback={<LoadingBlock label={t('modal.loading')} className="upt-modal-loading" />}>
                <ChangeHistoryTab t={t} kind="http" monitorId={selected.id} teamNames={teamNameById}
                  canManage={canDeleteRow(selected)}
                  // Geri alma sonrası liste + açık detay kopyası tazelenir (2026-10-09) — sonraki "Düzenle" geri alınanı ezmesin
                  onRestored={() => reloadAndSyncDetail(load, selected.id, setSelected)} />
              </Suspense>
            </TabsContent>
          </DetailTabs>

          {/* Tanı KENDİ penceresinde (2026-09-23): iç içe modal — ModalShell derinliğe göre katmanlıyor,
              Escape yalnız en derindekini kapatıyor, odak geri Detay düğmesine dönüyor. */}
          <ModalShell open={detailTab === 'control' && !!selCheck} onClose={() => setSelCheck(null)}
            title={t('httpdiag.title')} icon={AlertTriangle} size="lg" closeLabel={t('httpdiag.close')}
            // Kayıtlı hatadan canlı tanılamaya tek adım (2026-10-02) — yalnız `can_diagnose`; yoksa altlık HİÇ çizilmez (eski görünüm)
            footer={canDiagnoseRow(selected) ? (
              <Button type="button" data-slot="httpdx-run-live" onClick={() => { setSelCheck(null); openDiagnose(selected) }}>
                <Stethoscope aria-hidden="true" /> {t('httpdx.runLive')}
              </Button>
            ) : undefined}>
            <HttpErrorDetail check={selCheck} t={t} className="hdiag--modal" />
          </ModalShell>

          {/* Uçtan uca tanılama penceresi (2026-10-02) — detayın İÇİNDE: iç içe kabuk, Escape yalnız onu kapatır */}
          {httpDx && httpDx.monitorId === selected.id && canDiagnoseRow(selected) && (
            <Suspense fallback={null}>
              <HttpDiagnoseDialog monitor={selected} initialRunId={httpDx.initialRunId}
                onRunChange={(runId) => setHttpDx((cur) => (cur ? { ...cur, runId } : cur))}
                onClose={() => setHttpDx(null)} />
            </Suspense>
          )}

          {/* Dinamik taban çizgisi penceresi (2026-11-12) — detayın İÇİNDE, iç içe kabuk */}
          {baselineFor && baselineFor.id === selected.id && canManageRow(selected) && (
            <Suspense fallback={null}>
              <BaselineDialog type="http" monitorId={selected.id} monitorName={baselineFor.name}
                onClose={() => setBaselineFor(null)} />
            </Suspense>
          )}

          {formModal}
        </MonitorDetailModal>
      )}
      {!selected && formModal}

      {/* Sayfa düzeyi toplu kontrol: önce takım seçimi, sonra akan sonuç tablosu.
          Depolama anahtarı TÜR BAŞINA ayrı — tek anahtar paylaşılsaydı buradaki seçim
          panonun sertifika seçimini ezerdi. */}
      {checkRun.pickerOpen && (
        <CheckTeamPicker
          buckets={monitorTeamBuckets(checkable)}
          storageKey="sm.checkRun.teams.http"
          descText={t('mon.checkAllTeamDesc')}
          totalText={(n) => t('mon.checkAllTeamTotal', n)}
          emptyText={t('mon.checkAllTeamEmpty')}
          onClose={checkRun.closePicker}
          onStart={(keys, label) => { checkRun.closePicker(); checkRun.start(keys, label) }} />
      )}
      <MonitorCheckRunModal run={checkRun.run} type="http"
        onCancel={checkRun.cancel} onClose={checkRun.close} />
      </MonitorPageBody>
    </div>
  )
}
