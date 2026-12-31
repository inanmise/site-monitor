import { useState, useEffect, useLayoutEffect, useCallback, useRef, useMemo, lazy, Suspense } from 'react'
import { useVisibleInterval } from './hooks/useVisibleInterval'
import { useLatestCallback, useKeyedHandler } from './hooks/useLatestCallback.js'
import { replaceEqualDeep, keepSameSet } from './utils/replaceEqualDeep.js'
import { takeBootMe, discardBootMe } from './utils/bootPrefetch.js'
import { BarChart3, AlertOctagon, Inbox, CalendarDays, Loader2, LayoutDashboard, RefreshCw, PlayCircle } from 'lucide-react'
import { InputGroup, InputGroupAddon, InputGroupButton, InputGroupInput } from '@/components/shadcn/input-group'
import { SidebarProvider, SidebarInset } from '@/components/shadcn/sidebar'

import { api, formatDate } from './api/client'
import { useDialog } from './components/ui/Dialog.jsx'
import { deleteInventoryByDomain } from './utils/deleteInventory.js'
import { filterDeleted, useDeletedMarksVersion } from './utils/recentlyDeleted.js'
import { useToast } from './components/ui/Toast.jsx'
import { useT } from './i18n/index.jsx'
import { usePagination } from './hooks/usePagination.js'
import { teamsFromMe, grantWriteTeamsFromMe, grantLevelsFromMe, mergeWriteTeams, rowGrantAccess } from './hooks/useMonitorTeamPick.js'
import { canCheckCertRow } from './utils/certCheckScope.js'
import { matchesTag, tagNamesOf, matchesGroupOrTagText, matchesSearchText } from './utils/monitorFilters.js'
import PaginationBar from './components/ui/PaginationBar.jsx'
import InactivityCountdownText from './components/ui/InactivityCountdownText.jsx'
import { useUrlQuerySync, readUrlParam, PAGE_STATE_PARAMS, PAGE_STATE_PREFIXES } from './hooks/useUrlQuerySync.js'
import { useUserPrefsController, UserPrefsContext } from './hooks/useUserPrefs.js'   // kişisel tercihler (2026-10-02, öneri 23)
import { resolveDeviceLanding, searchHasOnlyTab, urlDefaultViewParams, PHONE_LANDING_MAX_WIDTH } from './hooks/userPrefsModel.js'
import { notifyPrefsChanged, setQuietWindow } from './utils/notifyPrefs.js'
import { useThemePrefSync } from './hooks/useThemePrefSync.js'   // tema seçimi sunucudan (2026-10-05)
import { LANDING_SCOPE_WAIT_MS, landingTabOptions } from './utils/landingTabs.js'
import { installLeaveBeacon } from './utils/tabPresence.js'
import { APPLY_VIEW_EVENT, applyTabView } from './utils/navigate.js'
import DashboardFilters from './components/dashboard/DashboardFilters.jsx'   // Genel Bakış kart araç çubuğu (2026-09-28)
import TlsLegacyChip from './components/tlsversions/TlsLegacyChip.jsx'   // "Eski TLS açık (N)" kısayolu (2026-12-24)
import { legacyOn as tlsLegacyOn, legacyQuickState } from './components/tlsversions/tlsVersionsModel.js'
import { PLATFORM_NONE, PLATFORM_URL_KEY, parsePlatformParam, serializePlatformParam, matchesPlatform, countPlatforms, buildPlatformOptions } from './utils/platformFilter.js'
import Login, { REMEMBER_KEY } from './pages/Login'
import AccountInactiveDialog from './components/AccountInactiveDialog.jsx'
import {
  ACCOUNT_INACTIVE_REDIRECT, accountInactiveFromUrl, accountInactiveSignaled, assignLocation, onAccountInactive,
  resetAccountInactiveSignal,
} from './utils/accountInactive.js'
import { onSessionExpired } from './utils/sessionExpiry.js'
// Kullanıcı adı ön eki (2026-10-21): kurala uymayan hesabın oturumu kesilince pasif hesap penceresinin ön ek kipi
import {
  USERNAME_PREFIX_REDIRECT, lastUsernamePrefixes, onUsernamePrefix, resetUsernamePrefixSignal, usernamePrefixFromUrl,
  usernamePrefixSignaled,
} from './utils/usernamePrefix.js'
// Sistem Bakım Modu (2026-10-02): şeritler + geri sayım penceresi (saniyelik tik kendi içinde) ve oturum kesimi sinyali
import SystemMaintenanceLayer from './components/maintenance/SystemMaintenanceLayer.jsx'
import {
  MAINTENANCE_REDIRECT, maintenanceFromUrl, maintenanceSignaled, onMaintenance, rememberWindow, resetMaintenanceSignal,
  serverOffset,
} from './utils/systemMaintenance.js'
import { OWNER_KEY, claimPersonalStorage, clearPersonalStorage, storageOwner } from './utils/personalStorage.js'
import { useRememberedOpen } from './hooks/useRememberedOpen.js'
import { dashboardStatsChips } from './components/ui/sectionSummary.js'
// Bekleyen sunucu çıkışı (2026-10-22, UIM-1): /logout düşse de istemci oturumu kapatır; sunucu çıkışı sonra yeniden denenir
import {
  clearIdleRemembered, clearLogoutPending, idleRememberedFresh, isLogoutPending, markIdleRemembered, markLogoutPending, pendingLogoutKeepsRemember, settlePendingLogout, startPendingLogoutRetry,
  tryServerLogout,
} from './utils/pendingLogout.js'
import Nav from './components/Nav'
import MobileTopBar from './components/nav/MobileTopBar.jsx'
import ThemePreviewBar from './components/theme/ThemePreviewBar.jsx'
import BrandLogo from './components/BrandLogo.jsx'
import { useStatusFavicon } from './hooks/useStatusFavicon.js'
import { useCertDeepLink } from './hooks/useCertDeepLink.js'
import { runWithConcurrency } from './utils/concurrentQueue.js'
import StatsPanel from './components/StatsPanel'
import CertificateCard from './components/CertificateCard'
const SharedCertificateModal = lazy(() => import('./components/SharedCertificateModal'))   // kart çipi → paylaşılan sertifika (2026-09-22)
// Açılış paketini küçült (2026-10-02, performans önerisi 22): yalnız kendi sekmesinde ya da isteğe bağlı açılan
// pencerede görünen ekranlar LAZY. Pano'nun ilk çiziminde görünen hiçbir şey burada değil (StatsPanel, kartlar,
// filtreler, Bugün paneli eager kalır — varsayılan ekranda yeni yükleme göstergesi yok).
//  • StatsView ('stats' sekmesi; recharts/shadcn chart'ı çeken tek eager yoldu) · CertificatesTable ('all') ·
//    RenewalAdvice ('renewal') · CertRenewalGuide ('renewal-guide') — aşağıdaki sekme <Suspense> sınırında.
//  • CertificateModal: HER ZAMAN bağlı (alan adı yokken null çizer, durumu açılışlar arasında korunur) — kendi
//    fallback={null} sınırında; chunk ilk çizimle birlikte arka planda iner, kart tıklandığında hazırdır. Pano
//    paketindeki en büyük kalemdi (Alarm geçmişi + Markdown editörü + sözdizimi renklendirici zinciri).
//  • CaDiversityModal / RenewalPlanModal: açıldıklarında bağlanır — kendi fallback={null} sınırlarında.
const StatsView = lazy(() => import('./components/StatsView'))
const CertificatesTable = lazy(() => import('./components/CertificatesTable'))
const CertificateModal = lazy(() => import('./components/CertificateModal'))
const CaDiversityModal = lazy(() => import('./components/CaDiversityModal'))
const RenewalPlanModal = lazy(() => import('./components/RenewalPlanModal'))   // Genel Bakış kartı 'Planla' (2026-09-19)
const RenewalAdvice = lazy(() => import('./components/RenewalAdvice'))
const CertRenewalGuide = lazy(() => import('./components/CertRenewalGuide'))
import CardDensityToggle from './components/ui/CardDensityToggle.jsx'
import { useNewDomainWarmup } from './hooks/useNewDomainWarmup.js'   // yeni alan adı kartı ısınırken kısa tazeleme (2026-09-28)
import { expiryKey } from './pages/forecastModel.js'   // bitiş günü YEREL gün (UTC dilimi geç saatte bir gün erken)
import PasswordChangeModal from './components/admin/PasswordChangeModal.jsx'
import { PermissionsProvider } from './contexts/PermissionsProvider.jsx'
import { UserDirectoryProvider } from './components/ui/UserDirectory.jsx'
import { TeamDirectoryProvider } from './components/ui/TeamDirectory.jsx'
import ErrorBoundary from './components/ErrorBoundary.jsx'
import CheckRunModal from './components/check/CheckRunModal.jsx'
import CheckTeamPicker, { NO_TEAM } from './components/check/CheckTeamPicker.jsx'
import AnnouncementBanner from './components/AnnouncementBanner.jsx'
import { LastLoginNotice } from './components/LastLoginInfo.jsx'
import GapsPrompt from './components/gaps/GapsPrompt.jsx'
import ResumeStrip from './components/ResumeStrip.jsx'
import { clearResume, rememberResume, takeResumeForLogin } from './utils/sessionResume.js'
import { LoadingBlock, Spinner } from './components/ui/Progress.jsx'
import StatusBlock from './components/ui/StatusBlock.jsx'
import CollapsibleSection from './components/ui/CollapsibleSection.jsx'
import PageHeader from './components/ui/PageHeader.jsx'
import { AlarmsPermissionProbe, MonitorPageBody, MonitorViewSwitch, useMonitorAlarmsView } from './components/monitoring/alarms/MonitorAlarms.jsx'
import ChannelReportsScopeProbe from './components/ChannelReportsScopeProbe.jsx'
import PermissionViewProbe from './components/PermissionViewProbe.jsx'
import { isTvModeActive, onTvModeChange } from './utils/tvMode.js'
import { TAB_META } from './components/palette/paletteModel.js'   // sekme başlığı ikonu = kenar çubuğundaki ikon
// Markalı 404 + sayfa meta'sı (2026-10-08): sekme anahtarları tek kaynakta; bilinmeyen/kapalı sekmede panel
import { VALID_TABS, NOT_FOUND_TAB, tabFromSearch, requestedTabParam } from './utils/appRoutes.js'
import { appMetaKey } from './utils/pageMeta.js'
import { INVENTORY_RENAMED_EVENT, renameRow } from './utils/inventoryEvent.js'
import { usePageMeta } from './hooks/usePageMeta.js'
import NotFoundPanel from './components/notfound/NotFoundPanel.jsx'

// Ağır/seyrek admin & rapor sekmeleri — lazy (kod-bölme): ilk yük küçülür, sekme
// açılınca yüklenir. Hepsi aşağıdaki tek <Suspense> sınırı altında render edilir.
// 9 izleme sayfasi — LAZY. Bunlar eager import ediliyordu ve asagidaki lazy()'leri fiilen
// etkisiz kiliyordu: her biri AlertHistory / CheckHistoryTab / recharts / CodeEditor zincirini
// de cekiyor, dolayisiyla "seyrek acilan sekme" diye ayrilan modullerin cogu zaten ana
// chunk'a giriyordu. Hepsi ZATEN tek bir <Suspense> siniri altinda render ediliyor —
// donusum yapisal degisiklik gerektirmedi.
const UptimePage = lazy(() => import('./components/UptimePage'))
const PortMonitorPage = lazy(() => import('./components/PortMonitorPage'))
const DnsMonitorPage = lazy(() => import('./components/DnsMonitorPage'))
const KeywordMonitorPage = lazy(() => import('./components/KeywordMonitorPage'))
const HttpMonitorPage = lazy(() => import('./components/HttpMonitorPage'))
const DomainMonitorPage = lazy(() => import('./components/DomainMonitorPage'))
const PingMonitorPage = lazy(() => import('./components/PingMonitorPage'))
const PageMonitorPage = lazy(() => import('./components/PageMonitorPage'))
const PageSpeedMonitorPage = lazy(() => import('./components/PageSpeedMonitorPage'))
const DbQueryMonitorPage = lazy(() => import('./components/DbQueryMonitorPage'))   // Veritabanı Sorgu İzleme (11. tür, 2026-10-31)
const HeartbeatMonitorPage = lazy(() => import('./components/HeartbeatMonitorPage'))   // Nabız İzleme (12. tür, 2026-11-26)
const MonitoringOverviewPage = lazy(() => import('./components/MonitoringOverviewPage'))   // İzleme Panosu (2026-09-30)
const StatusPage = lazy(() => import('./components/StatusPage'))   // Kurum içi Durum Sayfası (2026-10-01) — oturum açmış herkes
const StormStatusPage = lazy(() => import('./components/StormStatusPage'))   // Alarm Fırtınası (2026-09-30)
const DataQualityPage = lazy(() => import('./components/dataquality/DataQualityPage'))   // Veri Kalitesi (2026-10-10)
import { clearSharedFetches } from './utils/sharedFetch.js'   // Kişisel Panom paylaşılan istekleri (hafif, ana paket)
const MyDashPage = lazy(() => import('./components/mydash/MyDashPage'))   // Panom — kişisel pano + TV kipi (2026-10-11)
// Aylık Yönetici Özeti (2026-10-10): kurum geneli rapor — global yönetici + AUDIT; takım özeti — ayrıca takım müdürü
// (kapsamlı ADMIN). Sunucu ayrıca executive_summary.view ister ve kapsamı kendisi süzer.
const ExecutiveSummaryPage = lazy(() => import('./components/executive/ExecutiveSummaryPage'))
// Kanal teknik hata raporları (2026-10-13): kanal başına şablon + aylık rapor, PDF ve takım e-postasına gönderim.
// Herkese açık sekme; izin (tech_error_reports.read) ve takım kapsamı sunucuda.
const TechErrorReportsPage = lazy(() => import('./components/techerror/TechErrorReportsPage'))
// Nöbet Rutinleri (2026-11-26): takımın nöbetçi kontrol listesi — tembel parça
const OnCallRoutinesPage = lazy(() => import('./components/oncallroutine/OnCallRoutinesPage'))
const RemindersPage = lazy(() => import('./components/reminders/RemindersPage'))
const YearReviewPage = lazy(() => import('./components/yearreview/YearReviewPage'))
// Kuantum Geçişi analiz sayfası (paket D, 2026-12-11)
const PqcPage = lazy(() => import('./components/pqc/PqcPage'))
// Görsel paneli (2026-10-18): raporun yalnız görsel yuvaları, ayrı pencerede (`te_view=images`) — kenar çubuksuz kabuk
const ImagesPanelPage = lazy(() => import('./components/techerror/capture/ImagesPanelPage'))
// Nöbet rutini Görsel paneli (2026-12-03): takımın açık sorunlarının görsel alanları, ayrı pencerede (`or_view=images`)
const RoutineImagesPanelPage = lazy(() => import('./components/oncallroutine/RoutineImagesPanelPage'))
import {
  OPEN_RESULT_BLOCKED, OPEN_RESULT_OPENED, hasOpenDialog, imagesPanelReportFromSearch, isReportEditorSearch, onOpenReportRequest,
} from './components/techerror/capture/panelWindow.js'   // bağımlılıksız, küçük
// Nöbet rutini Görsel panelinin açılış / "Ana pencerede aç" yardımcıları — yalnız panelWindow.js'i içe alır (küçük)
import { onOpenRoutineRequest, routineOpenDecision, routinePanelFromSearch } from './components/oncallroutine/routinePanelWindow.js'
import { hasUnsavedWork } from './utils/unsavedWork.js'
// Sekmeler arası etkinlik (2026-10-18): öteki SiteMonitor sekmesi etkinken bu sekme hareketsizlik çıkışı yapmaz
import {
  ACTIVITY_EVENT, bindActivityUser, clearOwnActivityStamp, createPointerMoveFilter, latestOtherActivity, onOtherActivity,
  writeActivityStamp,
} from './utils/crossTabActivity.js'
import { emitSessionReset } from './utils/sessionResetBus.js'
const ScriptedMonitorPage = lazy(() => import('./components/ScriptedMonitorPage'))

const AdminPanel = lazy(() => import('./components/admin/AdminPanel'))
const AdminSettings = lazy(() => import('./components/admin/AdminSettings'))
const LoginIssueReports = lazy(() => import('./components/admin/LoginIssueReports'))
const PermissionMatrix = lazy(() => import('./components/admin/PermissionMatrix'))
const AlertHistory = lazy(() => import('./components/admin/AlertHistory'))
const IncidentsPage = lazy(() => import('./components/IncidentsPage'))
const MaintenanceWindowsPage = lazy(() => import('./components/MaintenanceWindowsPage'))
const InventoryManager = lazy(() => import('./components/admin/InventoryManager'))
const AuditLogViewer = lazy(() => import('./components/admin/AuditLogViewer'))
const MonitorChangesConsole = lazy(() => import('./components/admin/MonitorChangesConsole'))
// Zayıf Algoritma sayfası = bulgular + kripto envanteri / PQC sekmesi (2026-10-10)
const WeakAlgorithmPage = lazy(() => import('./components/admin/WeakAlgorithmPage'))
import TodayPanel from './components/TodayPanel.jsx'
import RecentChangesLine from './components/RecentChangesLine.jsx'
import HelpDrawer from './components/HelpDrawer.jsx'
import { TourProvider } from './components/tour/TourProvider.jsx'
import OnboardingChecklist from './components/tour/OnboardingChecklist.jsx'
import LandingSuggestCard from './components/dashboard/LandingSuggestCard.jsx'
import CertDashboardEmpty from './components/dashboard/CertDashboardEmpty.jsx'
import { scrollPageTopForTab } from './utils/tabScroll.js'
import SkipToContent from './components/SkipToContent.jsx'
import { MAIN_CONTENT_ID, focusPageHeadingAfterTabChange, installInputModality } from './utils/pageFocus.js'
import TourPageChip from './components/tour/TourPageChip.jsx'
import { readMirror, writeMirror, mergeState } from './components/tour/tourEngine.js'
import { Button } from '@/components/shadcn/button'
import { Badge } from '@/components/shadcn/badge'
import AlertBanner from './components/ui/AlertBanner.jsx'
import NocCoverageBanner from './components/noc/NocCoverageBanner.jsx'   // Genel Bakış 7/24 kapsam şeridi (2026-09-27)
const WeeklyReportsPage = lazy(() => import('./components/WeeklyReportsPage'))
const IncidentHistoryPage = lazy(() => import('./components/IncidentHistoryPage'))
const SystemHealth = lazy(() => import('./components/admin/SystemHealth'))
const SqlPlayground = lazy(() => import('./components/admin/SqlPlayground'))
const ActivityLog = lazy(() => import('./components/ActivityLog'))
const MyAuditLog = lazy(() => import('./components/MyAuditLog'))
const HelpPage = lazy(() => import('./components/HelpPage'))
const ExpiryForecastPage = lazy(() => import('./pages/ExpiryForecastPage'))
const WarningsPage = lazy(() => import('./pages/WarningsPage'))   // Dikkat Gerektiren Sertifikalar (2026-09-27)
const NocPage = lazy(() => import('./pages/NocPage'))   // 7/24 Konsolu + Kapsamı (2026-09-27; konsol 2026-10-04)
// Manuel (dosyadan yüklenen) sertifikalar (2026-10-06): ayrı sayfa + yükleme sihirbazı; Pano/Envanter "Domain Ekle"nin
// ikinci seçeneği "Dosyadan sertifika ekle" buraya `mc_upload=1` ile gelir.
const ManualCertsPage = lazy(() => import('./components/manualcert/ManualCertsPage'))
import AddCertSplitButton from './components/manualcert/AddCertSplitButton.jsx'
import { isManualCert } from './components/manualcert/manualCertModel.js'
import { displayNameOf } from './components/oncallroutine/displayName.js'
// Envanter formu (kart → Düzenle/Kopyala): MDEditor çektiği için lazy — kendi Suspense sınırında.
const InventoryFormModalForDomain = lazy(() =>
  import('./components/inventory/InventoryFormModal.jsx').then(m => ({ default: m.InventoryFormModalForDomain })))

/**
 * Hareketsizlik oturum kapatma — SUNUCUDAN gelir (Genel Ayarlar), varsayılan 60 dk.
 *
 * <p>Eskiden yalnız derleme zamanı ayarlanabiliyordu (VITE_INACTIVITY_MS, 5 dk): süreyi
 * değiştirmek yeniden derleyip dağıtmayı gerektiriyordu. Aşağıdaki sabitler artık YALNIZ
 * yedek: sunucu değeri gelmezse (eski sürüm, ağ hatası) kullanılır.
 */
const INACTIVITY_MS   = Number(import.meta.env.VITE_INACTIVITY_MS   ?? 3_600_000)
const WARN_BEFORE_MS  = Number(import.meta.env.VITE_WARN_BEFORE_MS  ?? 60_000)

/** Sunucu yanıtından hareketsizlik ayarını çıkarır; alan yoksa yedeğe düşer. */
function idleConfigFrom(res) {
  const mins = Number(res?.inactivity_minutes)
  const warn = Number(res?.inactivity_warn_seconds)
  const totalMs = Number.isFinite(mins) && mins > 0 ? mins * 60_000 : INACTIVITY_MS
  const warnMs = Number.isFinite(warn) && warn > 0 ? warn * 1000 : WARN_BEFORE_MS
  // Uyarı toplam süreyi AŞAMAZ; aşarsa uyarı hiç görünmez ve kullanıcı habersiz atılırdı.
  return { totalMs, warnMs: Math.min(warnMs, Math.max(1000, totalMs - 1000)) }
}

/** "Şimdi Kontrol Et" eşzamanlı kontrol sayısı. Erişilemeyen bir host'ta tek kontrol timeout'a
 *  (~6 sn) kadar sürüyor; sıralı koşumda bu, arkasındaki tüm domainleri bekletiyordu. Sınır küçük
 *  tutuluyor: her istek sunucuda bir Tomcat iş parçacığı tutar (max 100) ve tek pod aynı anda
 *  başka kullanıcılara da hizmet eder. */
const CHECK_CONCURRENCY = Number(import.meta.env.VITE_CHECK_CONCURRENCY ?? 6)

/** Pano veri dalgaları (2026-10-09, açılış performansı) — kaynak anahtarları App içindeki `loadSources`'ta. Sertifikalar
 *  ilk sırada istenir. Tam dalga: giriş, 5 dk tazelemesi, Yenile, envanter değişikliği. Kontrol dalgası: "Şimdi Kontrol Et"
 *  ve tek kart kontrolünden sonra (eskiden de yalnız bu üçü). */
const FULL_LOAD_WAVE = Object.freeze(['certs', 'stats', 'silent', 'paused', 'mailFail', 'extras', 'grants'])
// Girişten sonraki İLK dalga (2026-11-06, performans): paylaşım düzeylerini /me (ya da giriş yanıtı) az önce getirdi —
// `grants` aynı veriyi ikinci kez istemesin. 5 dk tazelemesi / Yenile tam dalgayı kullanır.
const INITIAL_LOAD_WAVE = Object.freeze(FULL_LOAD_WAVE.filter((k) => k !== 'grants'))
const CHECK_LOAD_WAVE = Object.freeze(['certs', 'stats', 'silent'])

// Oturum düşünce client.js hard reload ile /?session=expired'a yönlendirir → giriş formunda
// "oturum süresi doldu" bildirimi göstermek için bu bayrağı okuruz (AUTH-1).
function initialSessionExpired() {
  try { return new URLSearchParams(window.location.search).get('session') === 'expired' }
  catch { return false }
}

// Mail/derin-link ile gelen ?tab= değeri — yalnız bilinen sekme anahtarları kabul edilir.
/** Aynı sekmede param değişimi: handleTabChange(id, extraParams) → sayfalar bu olayı dinler (HelpPage view, SystemHealth sec). */
export const TAB_PARAMS_EVENT = 'sm:tab-params'
/**
 * Aktivite sayfasının rota anahtarları (ayrıntı / izleme zaman çizelgesi) — `activity/activityModel.ROUTE_URL_KEYS` ile
 * AYNI (sayfa tembel yüklenir; modeli içe aktarmak giriş parçasını büyütürdü — eşitlik testi activityModelFilters).
 */
export const ACTIVITY_ROUTE_KEYS = ['act', 'amon', 'atlr', 'atlf', 'atlt']
/** Programatik gezinme olayı — bkz. utils/navigate.js */
export const NAVIGATE_EVENT = 'sm:navigate'

// VALID_TABS tek kaynak: utils/appRoutes.js (2026-10-08 — sayfa meta kapısı ve 404 yönlendirmesi de okur).
/** Genel Bakış kart listesinin paylaşılabilir sayfa/boyut adresi (usePagination `url`; sabit referans). */
const DASH_PAGE_URL = Object.freeze({ pageKey: 'page', sizeKey: 'ps' })

function initialTabFromUrl() {
  try {
    const t = new URLSearchParams(window.location.search).get('tab')
    return t && VALID_TABS.has(t) ? t : null
  } catch { return null }
}

/**
 * Açılıştaki sekme: geçerli `?tab=` → kendisi; tanınmayan `?tab=` → NOT_FOUND_TAB (uygulama içi "Sayfa bulunamadı"
 * paneli — eskiden sessizce Pano açılıyordu); `?tab=` yok → null. Açılış sekmesi tercihi yalnız adreste `?tab=` YOKKEN
 * uygulanır (landingEligibleFromUrl), bayat bir tercih bu panele düşürmez — resolveLandingTab onu Pano'ya çevirir.
 */
function initialTabOrNotFound() {
  return tabFromSearch(window.location.search)
}

/**
 * Açılış sekmesi tercihi (2026-10-02, öneri 23) uygulanabilir mi: adreste `?tab=` YOK ve başka bir derin bağlantı paramı da
 * yok (`?domain=` e-posta bağlantısı da bir Pano derin bağlantısıdır). Yalnız oturum bildirimi (`session`) sayılmaz.
 * Derin bağlantı her zaman kazanır.
 */
function landingEligibleFromUrl() {
  try {
    return [...new URLSearchParams(window.location.search).keys()].every((k) => k === 'session')
  } catch { return false }
}

/**
 * Tarayıcının kişisel kayıt sahibi (utils/personalStorage) bu kullanıcı mı — ya da henüz kimse değil mi (B9 öncesi
 * kayıtlar). Değilse tarayıcıdaki tercihler önceki kişiye ait: kişisel tercih belgesine TAŞINMAZ (öneri 23).
 */
function sameStorageOwner(username) {
  const owner = storageOwner()
  return !owner || owner === String(username || '').trim()
}

/** /me ve giriş yanıtından kullanıcı menüsünün ihtiyaç duyduğu profil alanları (beyaz liste; telefon/sicil YOK). */
function profileFrom(r) {
  if (!r) return null
  return {
    user_id: r.user_id ?? null, display_name: r.display_name ?? null, first_name: r.first_name ?? null,
    last_name: r.last_name ?? null, email: r.email ?? null,
  }
}

/**
 * 7/24 izleme ekibi bilgisi (2026-10-04) — /me ve giriş yanıtından: operatör mü (takım üyeliği ya da eski AUDIT + arama
 * kaydı), üyesi olduğu 7/24 takımları, arama kaydı girebilir mi. Alan yoksa (eski sunucu) hepsi kapalı.
 */
function nocFrom(r) {
  return {
    operator: r?.noc_operator === true,
    canWrite: r?.noc_can_write === true,
    teams: Array.isArray(r?.noc_teams) ? r.noc_teams : [],
  }
}

/**
 * Yönetim kapsamı (2026-10-22, K2): `/me` (ve giriş yanıtı) `manage_team_ids` taşıyorsa o liste — sunucunun
 * `SessionScope.canManage`'ının takımları (yenileme planı, kart silme). Alan yoksa (eski sunucu, global yönetici) null =
 * bilinmiyor → kart eylemleri bugünkü rol kuralıyla.
 */
function manageIdsFrom(r) {
  return Array.isArray(r?.manage_team_ids) ? r.manage_team_ids : null
}

/**
 * Görüş kapsamı (2026-10-22, FE-1): `/me` (ve giriş yanıtı) `view_team_ids` = oturumun `viewTeamIds` listesi (sunucunun
 * `canView` takımları — sertifika `/check/{domain}` kapısı). Alan yoksa (eski sunucu, global görüntüleyici) null.
 */
function viewIdsFrom(r) {
  return Array.isArray(r?.view_team_ids) ? r.view_team_ids : null
}

/** "Geçerli" sertifika (UIM-18, K12): sunucu hükmü (`alert_level`) varsa yalnız `valid`; yoksa eski 30 gün bayrağı. */
function isValidCert(c) {
  if (c?.alert_level) return c.alert_level === 'valid'
  return !c?.warning && c?.status !== 'error'
}

/**
 * Tüm Sertifikalar başlığındaki SSL Checker (2026-09-27): shadcn InputGroup — alan + düğme tek kutu; telefonda başlığın altında
 * tam genişlik (48 px kutu, 40 px düğme — dokunma hedefi), geniş ekranda 22rem ve Pano boyu (36 px).
 *
 * <p>Metin BU bileşenin durumunda (2026-11-06, performans): eskiden App durumundaydı ve basılan her tuş bütün uygulamayı
 * (kart ızgarası dâhil) yeniden çiziyordu. İlk değer ve sekmeler arası taşıma App'teki ref'ten (`initialValue` /
 * `onValueChange`); gönderim başarılıysa (`onSubmit(metin)` → true) alan temizlenir — eskisiyle aynı.
 */
function SslCheckerHeaderInput({ initialValue = '', readInitial, onValueChange, onSubmit, busy }) {
  const t = useT()
  // `readInitial` bağlanma ANINDAKİ değeri okur (son inceleme 2026-11-06): yazmak App'i çizmediği için `initialValue` bayattır
  const [text, setText] = useState(() => (typeof readInitial === 'function' ? readInitial() : initialValue) ?? '')
  const change = (v) => { setText(v); onValueChange?.(v) }
  const submit = async () => {
    const ok = await onSubmit(text)
    if (ok === true) change('')
  }
  return (
    <InputGroup data-tour="add-domain" className="h-12 w-full max-sm:min-w-full sm:h-9 sm:w-[22rem]">
      <InputGroupInput type="text" placeholder={t('app.newDomainPlaceholder')} aria-label={t('app.newDomainPlaceholder')}
        value={text} onChange={(e) => change(e.target.value)}
        onKeyDown={(e) => e.key === 'Enter' && submit()} />
      <InputGroupAddon align="inline-end">
        <InputGroupButton variant="success" size="sm" className="h-10 sm:h-7" onClick={submit} disabled={busy}
          aria-busy={busy || undefined}>
          {busy ? t('app.checkingDomain') : t('app.checkBtn')}
        </InputGroupButton>
      </InputGroupAddon>
    </InputGroup>
  )
}

/** Çıkıştan önce bekleyen tercih yazımı (öneri 23) — en çok 3 sn; çevrimdışıyken çıkışı bekletmez. */
function boundedFlush(pf, ms = 3000) {
  if (!pf) return Promise.resolve()
  let timer
  return Promise.race([
    Promise.resolve(pf).catch(() => {}),
    new Promise((r) => { timer = setTimeout(r, ms) }),
  ]).finally(() => clearTimeout(timer))
}


export default function App() {
  const { showConfirm } = useDialog()
  const toast = useToast()
  const t = useT()
  // Görsel paneli penceresi mi (açılışta bir kez; panel adresi değişmez): kenar çubuğu / pano verisi yüklenmez
  const [imagesPanelReport] = useState(() => imagesPanelReportFromSearch())
  // Nöbet rutini Görsel paneli penceresi mi (2026-12-03; aynı kural): `{ teamId, day }` ya da null
  const [routinePanel] = useState(() => (imagesPanelReport ? null : routinePanelFromSearch()))
  // Herhangi bir Görsel paneli penceresi: pano verisi, ağ yoklaması, katalog okumaları yapılmaz; "Ana pencerede aç" isteğine
  // yanıt verilmez (panel kendisi ana pencere değildir)
  const panelMode = !!(imagesPanelReport || routinePanel)
  const [user, setUser] = useState(null)
  const [systemRole, setSystemRole] = useState('USER')
  // Faz 3b: yalnız global (yerel/bootstrap) admin global-only sekmeleri görür;
  // kapsamlı (scoped) müdür-admin systemRole==='ADMIN' olsa da görmemeli (backend 403 döner).
  const [globalAdmin, setGlobalAdmin] = useState(false)
  // Haftalık Raporlar modülü takım bazlı açılır (2026-09-16): sunucu /me + giriş yanıtında söyler.
  const [weeklyReportsVisible, setWeeklyReportsVisible] = useState(false)
  // 7/24 izleme ekibi operatörlüğü (2026-10-04): 7/24 sekmesinde konsol görünümü + arama düğmeleri buna göre açılır.
  const [noc, setNoc] = useState(() => nocFrom(null))
  // Kenar çubuğu açık/daraltılmış — shadcn SidebarProvider'a kontrollü verilir; eski anahtar ('sidebar-open')
  // korunur ki kullanıcının tercihi geçişte kaybolmasın. Hook, auth erken-return'lerinden ÖNCE (kural).
  const [sidebarOpen, setSidebarOpen] = useState(() => {
    try { return localStorage.getItem('sidebar-open') !== 'false' } catch { return true }
  })
  const onSidebarOpenChange = useCallback((next) => {
    setSidebarOpen(next)
    try { localStorage.setItem('sidebar-open', String(next)) } catch { /* depolama yok */ }
  }, [])
  const [teamId, setTeamId] = useState(null)
  const [teamName, setTeamName] = useState(null)
  // Kullanıcının TÜM takım üyelikleri (birincil takım ilk). Takım Yönetimi'ndeki haftalık e-posta
  // anahtarları üye bazlı açıldığı için gerekir; /me ve login yanıtı ikisi de team_ids döndürür.
  const [myTeamIds, setMyTeamIds] = useState([])
  // Yönetim kapsamındaki takımlar (K2, 2026-10-22) — null = bilinmiyor (alan yok); bkz. manageIdsFrom
  const [manageTeamIds, setManageTeamIds] = useState(null)
  // Görüş kapsamındaki takımlar (FE-1, 2026-10-22) — null = bilinmiyor (alan yok); bkz. viewIdsFrom
  const [viewTeamIds, setViewTeamIds] = useState(null)
  // Üyesi olunan takımlar (id+ad): izleme formlarında takım seçimi (2026-09-18) — /me team_ids × team_names
  const [myTeams, setMyTeams] = useState([])
  // Takım erişim paylaşımıyla düzenlenebilen takımlar (2026-10-12) — yalnız izleme / envanter formlarının takım seçicisine
  // eklenir (writeTeams); gezinme ve yönetim üyelikle (myTeams) kalır.
  const [grantWriteTeams, setGrantWriteTeams] = useState([])
  // Paylaşım düzeyleri `{ [teamId]: level }` — YALNIZ paylaşımla görülen kartın Kontrol / Düzenle / Sil kapısı (2026-10-12)
  const [grantLevels, setGrantLevels] = useState({})
  const writeTeams = useMemo(() => mergeWriteTeams(myTeams, grantWriteTeams), [myTeams, grantWriteTeams])
  // Kullanıcının kendi giriş güvenliği özeti (backend `login_info`): giriş yanıtından VE /me'den
  // gelir. AuthContext yok — üç tüketiciye (uyarı şeridi, Etkinliklerim, kullanıcı menüsü) prop.
  const [loginInfo, setLoginInfo] = useState(null)
  // "Kaldığınız yere dönün" (2026-12-03, D1): oturum düşmeden önceki sayfa — aynı kişi girince bir kez teklif edilir
  const [resumeOffer, setResumeOffer] = useState(null)
  // Kullanıcı menüsü başlık kartı (2026-09-27): /me ve giriş yanıtındaki AD profil alanları (ad soyad, e-posta).
  // Ayrı istek YOK — aynı yük. Telefon/sicil taşınmaz.
  const [profile, setProfile] = useState(null)
  // E1: kişi webhook push tercihi — /me ve login yanıtından gelir, Etkinliklerim'den yazılır.
  const [pushOptOut, setPushOptOut] = useState(false)
  // Kişisel push sessiz saati (2026-10-01) — /me `push_quiet` (null = tanımsız); Etkinliklerim kartından yazılır.
  const [pushQuiet, setPushQuiet] = useState(null)
  // Ürün turu durumu (2026-09-13): doğruluk kaynağı sunucu (/me + login yanıtı), localStorage yalnız ayna.
  const [tourState, setTourState] = useState(() => readMirror())
  const persistTourRef = useRef(null)   // openCertModal (useCallback, []) güncel persistTour'a ref'ten ulaşır
  const [authChecked, setAuthChecked] = useState(false)
  // Oturum düşüşünde (401 → /?session=expired) giriş formunda "oturum süresi doldu" bildirimi göster (AUTH-1).
  const [sessionExpiredNotice, setSessionExpiredNotice] = useState(initialSessionExpired)
  // Pasif hesap (2026-10-02, kullanıcı kararı): giriş sayfası bildirimi (`?session=inactive` ya da açılışta /me 401
  // ACCOUNT_INACTIVE) ve oturum açıkken gelen sinyalin bloklayan penceresi. Sinyal api/client.js → utils/accountInactive.
  const [accountInactiveNotice, setAccountInactiveNotice] = useState(accountInactiveFromUrl)
  const [inactiveDialogOpen, setInactiveDialogOpen] = useState(false)
  // Kullanıcı adı ön eki (2026-10-21): giriş sayfası bildirimi (`?session=prefix` ya da açılışta 401) ve oturum açıkken gelen
  // sinyalin kapatılamaz geri sayımlı penceresi (pasif hesap penceresinin ön ek kipi). Sinyal api/client.js → utils/usernamePrefix.
  const [prefixNotice, setPrefixNotice] = useState(usernamePrefixFromUrl)
  const [prefixDialog, setPrefixDialog] = useState(null)   // null | { prefixes: [...] }
  // Sistem Bakım Modu (2026-10-02, kullanıcı kararı): sunucunun EK `maintenance` bloğu (yoklama / me / giriş yanıtı) +
  // sunucu saati farkı. Bakım başlayınca oturum sunucuda kesilir (401 MAINTENANCE) → kısa geri sayımlı pencere (`ended`);
  // giriş sayfası `?session=maintenance` ile bakım kartını gösterir.
  const [maint, setMaint] = useState({ block: null, offset: 0 })
  const [maintEnded, setMaintEnded] = useState(false)
  const [maintNotice, setMaintNotice] = useState(maintenanceFromUrl)
  const applyMaintenance = useCallback((res) => {
    if (!res || typeof res !== 'object' || !('maintenance' in res)) return
    const block = res.maintenance && typeof res.maintenance === 'object' ? res.maintenance : null
    const offset = serverOffset(res.server_now)
    // "Tamamlandı" (`ended`, 2026-10-02) saklanmaz: giriş kartının ilk çizimi bir SONRAKİ bakımın kesiminde bitmiş pencereyi göstermesin
    if (block && block.state && block.state !== 'none' && block.state !== 'ended') rememberWindow(block)
    setMaint((prev) => (JSON.stringify(prev.block) === JSON.stringify(block) && Math.abs(prev.offset - offset) < 1500
      ? prev : { block, offset }))
  }, [])
  // Hareketsizlik şeridi (sabit, üstte) görünürken bakım şeritleri onun ALTINA iner — çakışmasınlar (2026-10-02).
  const inactivityRef = useRef(null)
  const [inactivityH, setInactivityH] = useState(0)
  const [tab, setTab] = useState('dashboard')
  // Sertifika Panosu "Sertifikalar | Alarmlar" görünümü (2026-11-19): App'te yaşar → URL'e yalnız pano açıkken yazar,
  // başka sekmeye geçince kapanır (o sekmenin kendi `mal` anahtarına dokunmaz). Ağır görünüm tembel yüklenir.
  // Açılışta `tab` durumu oturum okunana dek 'dashboard'dır; adres başka sekmeyi (?tab=http&mal=open) gösterirken pano
  // kancası yazarsa o sekmenin `mal`'ını SİLER (2026-11-19, yayın sonrası düzeltme) — yazım yalnız adres de panoyken.
  const dashUrlIsDash = (tabFromSearch(window.location.search) || 'dashboard') === 'dashboard'
  // `alerts.read` izni sağlayıcının ALTINDAN (AlarmsPermissionProbe) — App gövdesi sağlayıcının dışında
  const [dashAlarmsPerm, setDashAlarmsPerm] = useState(true)
  const dashAlarms = useMonitorAlarmsView('cert', { enabled: tab === 'dashboard' && dashUrlIsDash, allowed: dashAlarmsPerm })
  const closeDashAlarms = dashAlarms.close
  const syncDashAlarms = dashAlarms.syncFromUrl
  // Panoya dönüşte (Geri tuşu dahil) görünüm URL'den yeniden okunur; başka sekmenin `mal`'ı panoyu açmaz.
  useEffect(() => {
    if (tab === 'dashboard' && (tabFromSearch(window.location.search) || 'dashboard') === 'dashboard') syncDashAlarms()
    else closeDashAlarms()
  }, [tab, closeDashAlarms, syncDashAlarms])
  const tabRef = useRef(tab)
  tabRef.current = tab
  // Giriş türü izleyicisi (D3, öneri 14): sekme değişiminde odağın başlığa taşınması yalnız klavyeyle gelinince
  useEffect(() => installInputModality(), [])
  // Açılış sekmesi kararı oturum (giriş) başına bir kez: uygun mu (adreste derin bağlantı yok) + uygulandı mı.
  const landingRef = useRef({ eligible: false, done: true })
  // Varsayılan görünüm, soğuk açılış (D2 2026-12-03): adres YALNIZ `?tab=<liste>` taşıyorsa tercihler yüklenince bir kez.
  const coldViewRef = useRef({ eligible: false, done: true, tab: null })
  // handleTabChange tercihlere erişsin (tanım sırası: tercih denetleyicisi aşağıda kurulur)
  const prefsCtlRef = useRef(null)
  // Kayıtlı görünüm uygulandığında sayfanın yeniden bağlanması için (ErrorBoundary anahtarı) — bkz. APPLY_VIEW_EVENT.
  const [viewNonce, setViewNonce] = useState(0)
  const [pendingAddDomain, setPendingAddDomain] = useState(false)  // dashboard "domain ekle" → envantere geç + add modal
  const [wrResetNonce, setWrResetNonce] = useState(0)
  // Weekly Reports sekmesi zaten açıkken menüye tekrar tıklanınca açık raporu listeye döndür.
  // Ayrıca sekme değişince tarayıcı geçmişine kayıt bırak (pushState) → Geri/İleri düğmeleri
  // sekmeler arası gezinir. Bayat derin-link parametrelerini (monitor/domain/incident) URL'den temizle.
  // extraParams (opsiyonel): hedef sayfanın açılışta okuyacağı param'lar — ör. sürüm çipinden
  // Yardım → Yenilikler (`view=releases`) ya da Sistem Sağlığı → Sürüm & Dağıtım (`sec=releases`).
  // Temizlemeden SONRA yazılır ki PAGE_STATE_PARAMS süpürmesi onları da silmesin.
  const handleTabChange = (id, extraParams) => {
    if (id === 'weeklyreports' && tab === 'weeklyreports') setWrResetNonce((n) => n + 1)
    // Aktivite'nin ayrıntı sayfası / izleme zaman çizelgesi açıkken menüden "Aktivite"ye tekrar basmak listeye döner
    // (inceleme FR D1; Haftalık Raporlar emsali). Rota anahtarları silinir (geçmiş kaydıyla — tarayıcı Geri ayrıntıya
    // döner), sayfa olayla URL'yi yeniden okur. Liste süzgeçleri korunur.
    if (id === 'activity' && tab === 'activity' && !extraParams) {
      try {
        const url = new URL(window.location.href)
        const keys = ACTIVITY_ROUTE_KEYS.filter((k) => url.searchParams.has(k))
        if (keys.length) {
          keys.forEach((k) => url.searchParams.delete(k))
          const qs = url.searchParams.toString()
          window.history.pushState({ ...(window.history.state || {}), tab: 'activity', actDepth: 0 }, '', url.pathname + (qs ? `?${qs}` : '') + url.hash)
          window.dispatchEvent(new CustomEvent(TAB_PARAMS_EVENT, { detail: {} }))
        }
      } catch { /* history yoksay */ }
      return
    }
    if (id === tab && extraParams) {
      // Aynı sekme: sayfa yeniden mount olmaz, param'ı mount'ta okuyan sayfa görmezdi (ör. Yardım'dayken
      // çipten "Yenilikler"). URL'e yaz (geçmişe girmeden) + sayfaya olay gönder; HelpPage/SystemHealth dinler.
      try {
        const url = new URL(window.location.href)
        for (const [k, v] of Object.entries(extraParams)) if (v != null && v !== '') url.searchParams.set(k, String(v))
        const qs = url.searchParams.toString()
        window.history.replaceState(window.history.state, '', url.pathname + (qs ? `?${qs}` : '') + url.hash)
      } catch { /* history yoksay */ }
      window.dispatchEvent(new CustomEvent(TAB_PARAMS_EVENT, { detail: extraParams }))
      return
    }
    if (id !== tab) {
      // Kullanıcı kendisi başka sekmeye geçti: bekleyen açılış sekmesi kararı artık uygulanmaz (inceleme bulgusu 6 — Pano'ya
      // geri dönse de geç bir karar onu taşımasın)
      landingRef.current.done = true
      try {
        const url = new URL(window.location.href)
        url.searchParams.set('tab', id)
        // Sekme değişince önceki sayfanın TÜM durum paramları temizlenir (bayat filtre/sayfa/modal
        // başka sekmeye taşınmasın) — liste useUrlQuerySync.PAGE_STATE_PARAMS'ta merkezî.
        for (const p of PAGE_STATE_PARAMS) url.searchParams.delete(p)
        // Önekli aileler (ör. Denetim Kaydı'nın `a_*` filtreleri) sabit adla sayılamaz.
        for (const k of [...url.searchParams.keys()]) {
          if (PAGE_STATE_PREFIXES.some(pre => k.startsWith(pre))) url.searchParams.delete(k)
        }
        const deepLink = !!extraParams && Object.values(extraParams).some((v) => v != null && v !== '')
        if (deepLink) {
          for (const [k, v] of Object.entries(extraParams)) if (v != null && v !== '') url.searchParams.set(k, String(v))
        } else {
          // Varsayılan görünüm (D2): hedef adres-tabanlı bir listeyse ve bağlantı derin değilse sayfa bağlanmadan ÖNCE
          // adrese yazılır — sayfa onu kendi durum paramı gibi okur (ek istek yok). Derin bağlantı HER ZAMAN kazanır.
          const dv = urlDefaultViewParams(prefsCtlRef.current?.prefs?.savedViews, id)
          if (dv) for (const [k, v] of Object.entries(dv)) url.searchParams.set(k, String(v))
        }
        // Eski sekmenin `#çapa`sı (ör. Yönetici özeti içindekiler `#ex-sec-…`) yeni sekmeye TAŞINMAZ (H paketi inceleme
        // bulgusu 2): taşınınca sonraki her sekme değişiminde "çapa var" sanılıp başa dönülmüyordu.
        url.hash = ''
        const qs = url.searchParams.toString()
        window.history.pushState({ tab: id }, '', url.pathname + (qs ? `?${qs}` : ''))
      } catch { /* history yoksay */ }
      // Gerçek sekme değişimi → sayfa başa (H paketi 2026-11-26); hedefin mount odağı / kaydırması sonra koşar ve kazanır
      scrollPageTopForTab()
      // Klavyeyle gelindiyse odak yeni sayfanın başlığına (D3, öneri 14); fare / dokunmada odak oynatılmaz
      focusPageHeadingAfterTabChange(id, { isCurrent: (t) => tabRef.current === t })
    }
    setTab(id)
  }
  const [certs, setCertsRaw] = useState([])
  // Silme KALICI + iyimser (2026-10-07): sunucudan gelen her sertifika listesi "yakın zamanda silindi" işaretleriyle süzülür
  // (başka pod'un bayat önbelleği silinen kartı geri getiremez); bir yüzeyde (envanter, form, kart, Tüm Sertifikalar)
  // silinen kayıt Genel Bakış'tan ANINDA düşer — tam liste yüklemesi beklenmez.
  // Yapısal paylaşım (2026-11-06, performans): içeriği değişmeyen satır ESKİ nesnesiyle kalır — 5 dk tazelemesinde değişmeyen
  // kart (memo) yeniden çizilmez; liste tümüyle aynıysa durum hiç değişmez.
  const setCerts = useCallback((data) => setCertsRaw((prev) => replaceEqualDeep(prev, filterDeleted('cert', data || [], (c) => c.domain))), [])
  const deletedMarks = useDeletedMarksVersion()
  useEffect(() => { setCertsRaw((list) => filterDeleted('cert', list, (c) => c.domain)) }, [deletedMarks])
  // Pasif (izlemesi durdurulmuş) sertifikalar (2026-10-08): `certs` (aktif) İstatistik / Uyarılar / sayaçları da besler —
  // pasifler oraya KARIŞMAZ; ayrı okunur (loadData içinde, aynı dalgada) ve yalnız Pano kart listesine katılır. Silinen
  // pasif kart da "yakın zamanda silindi" işaretiyle ANINDA düşer (2026-10-09; eskiden sonraki yüklemeye kadar kalıyordu).
  const [pausedCerts, setPausedRaw] = useState([])
  // Pasif liste YERLEŞTİ Mİ (inceleme bulgusu 8): 'pending' | 'ok' | 'failed'. Başlangıç listesinin "kart" maddesi
  // "sertifika yok" kararını ancak aktif VE pasif liste okununca verir — yalnız pasif kartı olan takımda madde gizlenmez.
  // Bir kez okunduktan sonraki tazeleme hatası bilineni silmez (kartlar gibi).
  const [pausedState, setPausedState] = useState('pending')
  const setPausedCerts = useCallback((data) => setPausedRaw((prev) => replaceEqualDeep(prev, filterDeleted('cert', data || [], (c) => c.domain))), [])
  useEffect(() => { setPausedRaw((list) => filterDeleted('cert', list, (c) => c.domain)) }, [deletedMarks])
  const [stats, setStats] = useState(null)
  const [networkStatus, setNetworkStatus] = useState(null)
  const [networkBannerDismissed, setNetworkBannerDismissed] = useState(false)
  const [teamStats, setTeamStats] = useState(null)
  // İstatistik takım listesinin durumu (2026-11-13): loading | failed | ok — matris "yükleniyor" ile "okunamadı"yı ayırsın
  const [teamStatsStatus, setTeamStatsStatus] = useState('loading')
  const [weakAlgStats, setWeakAlgStats] = useState(null)
  // Pano istatistik şeridi (2026-12-25, kullanıcı: "istatistikler alanını daha görünür hâle getirelim"): seçim yoksa AÇIK;
  // kullanıcının aç/kapa seçimi kişisel depoda (`sm.stats.open.dashboard`, çıkışta silinir). Giriş / açılışta başka
  // kullanıcının seçimi okunmasın diye claimPersonalStorage'dan SONRA resync.
  const [statsVisible, setStatsVisible, resyncStatsVisible] = useRememberedOpen('dashboard', true)
  // Kapalı şeridin özet çipleri (toplam · kritik · uyarılı · süresi geçmiş); stats yokken boş → ipucu (asla "0")
  const dashStatsChips = useMemo(() => dashboardStatsChips(stats, t), [stats, t])
  const [selfPwdModalOpen, setSelfPwdModalOpen] = useState(false)
  const [mustChangePwd, setMustChangePwd] = useState(false)
  // Kişisel tercihler (2026-10-02, öneri 23): girişten sonra BİR KEZ yüklenir, ilk boyamayı bekletmez; favoriler, açılış
  // sekmesi, kayıtlı görünümler ve beyaz listeli tarayıcı tercihlerinin sunucu aynası. Hook auth erken-return'lerinden ÖNCE.
  // Zorunlu parola değişimi sürerken uç kapalı (AuthInterceptor) — değişimden sonra yüklenir.
  // Paylaşılan makine: tarayıcının kişisel kayıt sahibi (personalStorage) girişten ÖNCE başka biriyse önceki kişinin
  // tarayıcı tercihleri bu kullanıcının belgesine taşınmaz (sunucudakiler yine yazılır). Girişte belirlenir.
  const prefsMigrateRef = useRef(true)
  const prefsCtl = useUserPrefsController(mustChangePwd ? null : user, { canMigrate: () => prefsMigrateRef.current })
  const prefsFlushRef = useRef(null)
  prefsFlushRef.current = prefsCtl.flush
  prefsCtlRef.current = prefsCtl
  // `q` 12 izleme sayfası, Yenileme ve Alarm Geçmişi'nde de kullanılıyor: başka sekmede açılan adresin araması Pano
  // kartlarını süzmesin (2026-10-09) — yalnız Pano adresinden okunur.
  const [search, setSearch] = useState(() => ((initialTabFromUrl() ?? 'dashboard') === 'dashboard' ? readUrlParam('q', '') : ''))
  const [sortOrder, setSortOrder] = useState('default')
  const [modalCert, setModalCert] = useState(null)
  const [checkingDomain, setCheckingDomain] = useState(null)   // kart bazlı "çalıştır" kilidi
  // Envanter formu kaydedince açık sertifika modalına "verini tazele" der. Modal kendi 30 sn'lik
  // yoklamasıyla YALNIZ yeni bir KONTROL kaydını yakalıyor; envanter düzenlemesi kontrol üretmez,
  // dolayısıyla modalın Envanter sekmesi elle tazelenene kadar eski değerleri gösterirdi.
  const [certModalRefresh, setCertModalRefresh] = useState(0)
  const [invForm, setInvForm] = useState(null)                 // { domain, mode } — kart → envanter formu
  const [sharedCert, setSharedCert] = useState(null)           // domain — "N alan aynı sertifikayı paylaşıyor" penceresi (2026-09-22)
  const [deletingDomain, setDeletingDomain] = useState(null)   // kart silme sürerken çift tıklamayı kapatır
  // Envanter yazma yetkisi: inventory.crud yalnız bu iki rolde. Kart aksiyonları ve "Domain Ekle"
  // butonu aynı koşulu paylaşır. Kart bazında takım karşılaştırması YAPILMAZ — frontend'de
  // manage-scope listesi yok (/me yalnız üyelik döndürür); yönetilebilir bir takımı yanlışlıkla
  // gizlemektense backend'in 403'üne güveniyoruz (InventoryManager da böyle yapıyor).
  const canManageInventory = systemRole === 'ADMIN' || systemRole === 'TEAM_ADMIN'
  // "Domain Ekle" her kullanıcı seviyesinde (2026-09-18): USER varsayılanı inventory.crud/edit AÇIK; sunucu üyelik doğrular.
  // usePermissions App gövdesinde çalışmaz (provider aşağıda; bkz. cardActions) → rol tabanlı; asıl kapı uçta.
  const canAddInventory = canManageInventory || systemRole === 'USER'
  // Backend'deki SessionScope.isGlobalViewer'ın birebir karşılığı: kapsamsız (global) admin ya da
  // AUDIT. Kapsamlı müdür-admin buraya GİRMEZ — o da takım süzgeciyle çalışır.
  const globalViewer = globalAdmin || systemRole === 'AUDIT'
  // Yalnız erişim paylaşımıyla görülen kart (2026-10-12): Kontrol (EXECUTE+), Düzenle (EDIT+), Sil (DELETE) paylaşım
  // düzeyinden; diğer kartlarda null → rol kuralı aynen.
  const certGrantAccess = (cert) => rowGrantAccess(cert?.team_id, { memberTeamIds: myTeamIds, grantLevels, globalViewer })
  const isMemberTeam = (teamId) => teamId != null && myTeamIds.some((id) => String(id) === String(teamId))
  /** Takım yönetim kapsamında mı: true / false; K2 alanı yoksa null (bilinmiyor → çağıran bugünkü rol kuralını uygular). */
  const inManageScope = (teamId) => {
    if (globalAdmin) return true
    if (manageTeamIds == null) return null
    return teamId != null && manageTeamIds.some((id) => String(id) === String(teamId))
  }
  const canEditCert = (cert) => {
    const ga = certGrantAccess(cert)
    if (ga) return canAddInventory && ga.edit
    if (isMemberTeam(cert?.team_id)) return canAddInventory
    // Yönetici rolü: yönetim kapsamı biliniyorsa ona göre (7/24 operatörü müdür başka takımın kartını da görür, sunucu 403)
    const m = inManageScope(cert?.team_id)
    return canManageInventory && (m == null ? true : m)
  }
  /**
   * "Şimdi kontrol et" (kart, Uyarılar satırı, toplu koşu, pencere Çalıştır / Sağlık yenile / Tanıla): sunucunun
   * `/check/{domain}` kuralının aynası (`utils/certCheckScope`, 2026-10-22 UIM-9 + FE-1) — SY ya da UG takımı kendi görüş
   * kapsamında ya da EXECUTE+ paylaşımında. 7/24 genişlemesi çalıştırmaya girmez; satır sahip takımları taşımıyorsa
   * (eski sunucu) bugünkü kural — sunucunun kabul edeceği düğme hiç gizlenmez.
   */
  const checkCtx = useMemo(() => ({ globalViewer, viewTeamIds, memberTeamIds: myTeamIds, manageTeamIds, systemRole, grantLevels }),
    [globalViewer, viewTeamIds, myTeamIds, manageTeamIds, systemRole, grantLevels])
  const canCheckCert = (cert) => canCheckCertRow(cert, checkCtx)
  /** Yenileme planı (UIM-11): sunucu `inventory.crud` + `canManage` ister — paylaşım ve üyelik yetmez. K2 yoksa bugünkü kural. */
  const canPlanCert = (cert) => {
    if (!canAddInventory || certGrantAccess(cert)) return false
    const m = inManageScope(cert?.team_id)
    return m == null ? true : m
  }
  /** Kart / pencere silme (UIM-14): yönetim kapsamı ya da DELETE paylaşımı — üyelik yetmez (sunucu requireInventoryDeleter). */
  const canDeleteCert = (cert) => {
    const ga = certGrantAccess(cert)
    if (ga) return canAddInventory && ga.delete
    if (!canManageInventory) return false
    const m = inManageScope(cert?.team_id)
    return m == null ? true : m
  }
  const [caModal, setCaModal]     = useState(false)
  // SSL Checker metni (2026-11-06): durum alanın kendisinde; burada yalnız sekmeler arası taşınan son değer (çizim tetiklemez)
  const newDomainRef = useRef('')
  const [checkLoading, setCheckLoading] = useState(false)
  const [refreshing, setRefreshing] = useState(false)
  const [checkRun, setCheckRun] = useState(null)        // Şimdi Kontrol Et — akan ilerleme modalı (domain başına sonuç satırı)
  const [teamPickerOpen, setTeamPickerOpen] = useState(false)   // kontrol öncesi takım seçimi
  const [lastUpdate, setLastUpdate] = useState(null)
  // İlk sertifika listesi okunamadı (2026-10-22, UIM-4): "yükleniyor" sonsuza dek dönmesin — hata + Yeniden dene.
  // Liste bir kez geldiyse sonraki tazeleme hatası eldeki kartları bırakır (bayrak yalnız ilk veriden önce anlamlı).
  const [certsFailed, setCertsFailed] = useState(false)
  const [inactivityWarning, setInactivityWarning] = useState(false)
  // Boşta otomatik çıkış hatırlanan bir tarayıcıda oldu (2026-12-12): giriş ekranı "devam et" bildirimini gösterir
  const [idleRemembered, setIdleRemembered] = useState(false)
  const [idleCfg, setIdleCfg] = useState(() => ({ totalMs: INACTIVITY_MS, warnMs: WARN_BEFORE_MS }))
  const [warnDeadline, setWarnDeadline] = useState(0)   // otomatik çıkış anı; saniye sayacı InactivityCountdownText'te
  const [statsFilter, setStatsFilter] = useState(null)
  // İzleme durumu süzgeci (2026-10-08, kullanıcı: "pasif sertifikalar da kartlarda görünsün, süzülebilsin"): all | active | paused
  const [activityFilter, setActivityFilter] = useState('all')
  const [statusFilter, setStatusFilter] = useState('all')
  const [expiryFilter, setExpiryFilter] = useState('all')
  const [teamFilter, setTeamFilter] = useState('all')
  // Genel Bakış grup/etiket filtresi (2026-09-18, kullanıcı isteği): izleme sayfalarıyla aynı sözleşme.
  const [groupFilter, setGroupFilter] = useState('all')
  const [tagFilter, setTagFilter] = useState('all')
  // Genel Bakış platform süzgeci (2026-09-25, kullanıcı isteği): çoklu seçim (kod listesi; PLATFORM_NONE = girilmemiş).
  // Derin link ?platform=IIS,OPENSHIFT — yalnız pano açılışında okunur (başka sekmeye gelen link panoyu süzmesin).
  const [platformFilter, setPlatformFilter] = useState(() =>
    (initialTabFromUrl() ?? 'dashboard') === 'dashboard' ? parsePlatformParam(readUrlParam(PLATFORM_URL_KEY, null)) : [])
  const [platformCatalog, setPlatformCatalog] = useState([])   // Ayarlar → Platformlar (aktifler, sunucu sırası)
  const [activityRefreshKey, setActivityRefreshKey] = useState(0)
  const [silentAlertDomains, setSilentAlertDomains] = useState(new Set())
  // Genel Bakış kartı zengin görünümü (2026-09-19): /card-extras haritası + Kompakt/Zengin anahtarı.
  // Kullanıcı kararı 2026-09-27: İLK AÇILIŞTA (sayfa yüklemesi / yeni giriş) Zengin; oturum içinde son seçim hatırlanır
  // (durum App'te, sekme değişince kaybolmaz) — tarayıcıya YAZILMAZ; çıkışta Zengin'e döner.
  const [cardExtras, setCardExtras] = useState({})
  const [cardMode, setCardMode] = useState('rich')
  const [planRow, setPlanRow] = useState(null)
  const [confirmingDomain, setConfirmingDomain] = useState(null)
  const [mailFailureDomains, setMailFailureDomains] = useState(new Set())
  const [smtpPreFilterDomain, setSmtpPreFilterDomain] = useState(null)
  const [openSmtpModalOnLoad, setOpenSmtpModalOnLoad] = useState(false)

  const logoutTimer = useRef(null)
  const warnTimer = useRef(null)
  const countdownInterval = useRef(null)
  const refreshPollRef = useRef(null)
  const checkCancelRef = useRef(false)   // "Durdur" bayrağı — döngü kalan domainlere istek atmasın
  // Toplu kontrol koşusunun kimliği (2026-10-22, UIM-26): çıkış ya da yeni koşu eski koşuyu durdurur — eski döngünün
  // `finally`si yeni koşunun meşgul bayrağını, geç satırları yeni koşunun tablosunu bozmaz.
  const checkRunSeqRef = useRef(0)

  useEffect(() => {
    // Bekleyen çıkış (UIM-1): önceki çıkışta sunucuya ulaşılamadıysa oturum çerezi hâlâ geçerli — /me'den ÖNCE kapatılır,
    // F5 kullanıcıyı geri getirmez. Yine kapanamazsa /me sorulmaz (giriş formu; yeniden deneme giriş ekranı effect'inde).
    let cancelled = false
    // Açılış ön isteği (PF4 Y3a): main.jsx sözlükle paralel başlattıysa aynı söz alınır (ağda tek istek); yoksa kendi isteği
    const bootMe = () => (takeBootMe() ?? api.getMe()).then((res) => {
      if (res?.success) {
        prefsMigrateRef.current = sameStorageOwner(res.username)   // öneri 23: claim'den ÖNCE okunur
        claimPersonalStorage(res.username)   // B9: başka kullanıcının tarayıcıda kalan kişisel kayıtları silinir
        resyncStatsVisible()   // istatistik şeridi: bu kullanıcının saklı seçimi (ya da varsayılan açık)
        setUser(res.username)
        setSystemRole(res.system_role || 'USER')
        setGlobalAdmin(!!res.global_admin)
        setManageTeamIds(manageIdsFrom(res))
        setViewTeamIds(viewIdsFrom(res))
        setWeeklyReportsVisible(!!res.weekly_reports_visible)
        setNoc(nocFrom(res))
        setTeamId(res.team_id ?? null)
        setTeamName(res.team_name ?? null)
        setMyTeamIds(Array.isArray(res.team_ids) ? res.team_ids : [])
        setMyTeams(teamsFromMe(res))
        setGrantWriteTeams(grantWriteTeamsFromMe(res))
        setGrantLevels(grantLevelsFromMe(res))
        setMustChangePwd(!!res.must_change_password)
        setIdleCfg(idleConfigFrom(res))
        // Giriş güvenliği özeti — F5 sonrası login yanıtı yoktur, bu yüzden /me de aynı bloğu
        // döndürür; alınmazsa özet ve kullanıcı menüsü sayfa yenilemede boşalır.
        setLoginInfo(res.login_info ?? null)
        // D1: adreste derin bağlantı yoksa ve aynı kişiyse. Kayıt TÜKETİLİR — ikinci açılış çağrısı (StrictMode'un çift
        // etkisi, /me yeniden okuması) null döner ve gösterilen şeridi SİLMEMELİ (yalnız teklif varsa yazılır)
        { const offer = takeResumeForLogin(res.username); if (offer) setResumeOffer(offer) }
        setProfile(profileFrom(res))
        setPushOptOut(!!res.push_opt_out)
        setPushQuiet(res.push_quiet ?? null)
        { const ts = mergeState(res.tour ?? null, readMirror()); setTourState(ts); writeMirror(ts) }
        // Oturum aktif bayrağı: login yalnız bu sekmede yapılmamış olabilir (cookie reauth ya da
        // başka sekmede login). Bayrağı burada da set et ki oturum sonradan düş/süpersede olunca
        // client.js 401'i yakalayıp temiz /?session=expired'a yönlendirsin ("Yüklenemedi" yerine).
        try { sessionStorage.setItem('sm.session.active', '1') } catch { /* sessionStorage yok */ }
        landingRef.current = { eligible: landingEligibleFromUrl(), done: false }
        coldViewRef.current = { eligible: searchHasOnlyTab(window.location.search), done: false, tab: initialTabFromUrl() }
        // Mail "tıklayınız" linki: ?tab=weeklyreports → doğrudan ilgili sekme
        const dl = initialTabOrNotFound()   // tanınmayan ?tab= → "Sayfa bulunamadı" paneli (2026-10-08)
        if (dl) setTab(dl)
        // Olay satırına tıklama (cert alarmı): ?domain=<d> → panoyu o domaine filtrele. YALNIZ Pano hedefinde (Ek 3/4):
        // `?tab=domains&domain=` (Envanter çekmecesi) / `?tab=all&domain=` (Tüm Sertifikalar) kendi sayfasının anahtarı —
        // Pano araması da süzülüyor, kullanıcı Genel Bakış'a dönünce tek karta süzülmüş listeyle karşılaşıyordu.
        try {
          const fd = new URLSearchParams(window.location.search).get('domain')
          if (fd && (dl || 'dashboard') === 'dashboard' && !readUrlParam('q', null)) setSearch(fd)   // yeni ?q= paramı varsa o kazanır
        } catch { /* yoksay */ }
        applyMaintenance(res)   // Sistem Bakım Modu: şerit/pencere ilk yoklamayı (~15 sn) beklemesin
      }
      setAuthChecked(true)
    }).catch(() => setAuthChecked(true))
    if (!isLogoutPending()) {
      bootMe()   // bugünkü yol: hemen (eşzamanlı) — bekleyen çıkış yoksa açılış sırası değişmez
    } else {
      discardBootMe()   // çıkıştan ÖNCEKİ oturumun ön yanıtı kullanılmaz — çıkış kapanınca bootMe kendi isteğini atar
      // Süren bir giriş varsa (öteki sekme) açılış çıkışı başlatmaz — yanıtı yeni oturumun çerezini silebilirdi (D1)
      settlePendingLogout((signal) => api.logout({ signal, keepRemember: pendingLogoutKeepsRemember() }), undefined,
        { respectLoginHold: true }).then((done) => {
        if (cancelled) return
        if (done) bootMe()
        else setAuthChecked(true)
      })
    }
    return () => { cancelled = true }
  }, [applyMaintenance])   // applyMaintenance kararlı (useCallback []) — açılışta bir kez koşar

  // Tarayıcı Geri/İleri (popstate): URL'deki ?tab= / ?domain='e göre görünümü geri yükle.
  // handleTabChange pushState ile geçmiş kaydı bıraktığından buradaki dinleyici o kayıtları uygular.
  // Not: burada setTab (handleTabChange değil) — popstate sırasında yeni geçmiş kaydı ekleME.
  useEffect(() => {
    const onPop = () => {
      try {
        const p = new URLSearchParams(window.location.search)
        const nextTab = p.get('tab')
        // Geri ile tanınmayan bir ?tab= adresine dönülürse yine panel (2026-10-08); ?tab= yoksa Pano
        const target = nextTab ? (VALID_TABS.has(nextTab) ? nextTab : NOT_FOUND_TAB) : 'dashboard'
        // Geri / İleri'de başa KAYDIRILMAZ (H paketi inceleme bulgusu 3): tarayıcı o kaydın konumunu kendisi geri yükler;
        // burada scrollTo onunla yarışıyordu. Başa dönme yalnız gerçek sekme değişiminde (handleTabChange).
        // Kullanıcı gezindi: bekleyen açılış sekmesi kararı uygulanmaz (inceleme bulgusu 6)
        if (target !== tabRef.current) landingRef.current.done = true
        setTab(target)
        const d = p.get('domain')
        if (d && target === 'dashboard') setSearch(d)   // başka sekmenin `domain`'i Pano aramasına sızmaz (Ek 3/4)
      } catch { /* yoksay */ }
    }
    window.addEventListener('popstate', onPop)
    return () => window.removeEventListener('popstate', onPop)
  }, [])

  // Programatik sekme geçişi (2026-09-12): kartlar/palet/bildirim kutusu `navigateTo(tab, params)` yayar,
  // burada handleTabChange ile aynı yoldan (URL + geçmiş kaydı) uygulanır. Ref: handleTabChange her render'da yeni.
  const tabChangeRef = useRef(null)
  tabChangeRef.current = handleTabChange
  // Menü (memo) için KARARLI işleyiciler (2026-11-06, performans): çağrıldıklarında son çizimin işleyicisini çalıştırırlar
  const navTabChange = useLatestCallback(handleTabChange)
  const navLogout = useLatestCallback(handleLogout)   // function bildirimi — yukarı taşınır (hoisted)
  const openSelfPwd = useCallback(() => setSelfPwdModalOpen(true), [])
  useEffect(() => {
    const onNav = (e) => {
      const tab = e?.detail?.tab
      if (!tab || !VALID_TABS.has(tab)) return
      // Nöbet Rutinleri durumunu bağlanırken adresten okur: aynı sekmedeyken gelen param'lar (Panom kutusu, palet) sayfayı
      // yeni param'larla yeniden bağlar (kayıtlı görünüm yolu) — yalnız adres yazılsaydı görünüm değişmezdi.
      // Hatırlatmalar (2026-12-11) da durumunu bağlanırken adresten okur (Panom kutusu / bildirim kutusu `rm_id`)
      if ((tab === 'oncallroutines' || tab === 'reminders') && tabRef.current === tab && e.detail.params) {
        applyTabView(tab, e.detail.params)
        return
      }
      tabChangeRef.current?.(tab, e.detail.params)
      // Palet/bildirim sonuçları: ?domain= dashboard aramasına, ?team= takım süzgecine düşer — YALNIZ hedef Pano ise
      // (Ek 3/4, 2026-09-28): "Envanterde aç" (`domains` + domain), Envanter çekmecesinin "Sertifikayı aç"ı (`all` + domain)
      // ve Takım Yönetimi'nin "Alarmlar"ı (`alerthistory` + team) kendi sayfalarının anahtarını taşır; Pano araması / takım
      // süzgeci de süzülüyor, kullanıcı Genel Bakış'a dönünce kendisinin kurmadığı bir süzgeçle karşılaşıyordu.
      const p = e.detail.params || {}
      if (tab === 'dashboard') {
        if (p.domain) setSearch(String(p.domain))
        if (p.team) setTeamFilter(String(p.team))
      }
    }
    window.addEventListener(NAVIGATE_EVENT, onNav)
    return () => window.removeEventListener(NAVIGATE_EVENT, onNav)
  }, [])

  // Kayıtlı görünüm uygulama (2026-10-02, öneri 23 — utils/navigate.applyTabView): sekmenin TÜM sayfa-durumu paramları
  // silinir, görünümünkiler yazılır ve sayfa YENİDEN BAĞLANIR (ErrorBoundary anahtarı viewNonce) — sayfalar durumlarını
  // bağlanırken URL'den okur. Aynı sekmede geçmiş kaydı eklenmez (replaceState); başka sekmeye geçişte eklenir.
  useEffect(() => {
    const onApply = (e) => {
      const target = e?.detail?.tab
      if (!target || !VALID_TABS.has(target)) return
      const params = e.detail.params || {}
      try {
        const url = new URL(window.location.href)
        url.searchParams.set('tab', target)
        for (const p of PAGE_STATE_PARAMS) url.searchParams.delete(p)
        for (const k of [...url.searchParams.keys()]) {
          if (PAGE_STATE_PREFIXES.some((pre) => k.startsWith(pre))) url.searchParams.delete(k)
        }
        for (const [k, v] of Object.entries(params)) if (v != null && v !== '') url.searchParams.set(k, String(v))
        const qs = url.searchParams.toString()
        const path = url.pathname + (qs ? `?${qs}` : '') + url.hash
        if (target === tabRef.current) window.history.replaceState(window.history.state, '', path)
        else window.history.pushState({ tab: target }, '', path)
      } catch { /* history yoksay */ }
      setTab(target)
      setViewNonce((n) => n + 1)
    }
    window.addEventListener(APPLY_VIEW_EVENT, onApply)
    return () => window.removeEventListener(APPLY_VIEW_EVENT, onApply)
  }, [])

  // Kenar çubuğu tercihi sunucudan geldiyse (başka cihazda değiştirilmiş) hemen uygulanır — diğer ekranlar bir sonraki
  // açılışlarında localStorage'dan okur.
  useEffect(() => {
    if (!prefsCtl.hydratedKeys.includes('sidebar-open')) return
    try { setSidebarOpen(localStorage.getItem('sidebar-open') !== 'false') } catch { /* depolama yok */ }
  }, [prefsCtl.hydratedKeys])
  // Tema (2026-10-05, ürün kararı: seçim sonraki oturumlarda hatırlanır): sunucudaki seçim localStorage'a yazıldıysa
  // ThemeProvider onu HEMEN uygular (yeniden yükleme yok; yalnız okur → PUT döngüsü yok). Kapalı/bilinmeyen tema →
  // yönetici varsayılanı; saklı seçim silinmez.
  useThemePrefSync(prefsCtl.hydratedKeys)
  // Bildirim gösterim tercihleri (D2): sunucudan gelen seçim (başka cihaz) sekme başlığına / masaüstü bildirimine hemen yansır
  useEffect(() => {
    if (prefsCtl.hydratedKeys.some((k) => k.startsWith('sm.notify.'))) notifyPrefsChanged()
  }, [prefsCtl.hydratedKeys])
  // Masaüstü bildirimi kişisel push sessiz saatine uyar (D2) — /me `push_quiet` (Etkinliklerim'de kaydedilince güncellenir)
  useEffect(() => { setQuietWindow(pushQuiet) }, [pushQuiet])

  // Açılış sekmesi (öneri 23): YALNIZ adreste derin bağlantı yokken, tercihler yüklendikten sonra, girişte bir kez ve
  // kullanıcı bu arada başka sekmeye geçmediyse. Değer görünür sekmeler listesine karşı doğrulanır (bilinmeyen/yasak →
  // Pano). Saklanan değer yoksa davranış bugünküyle aynıdır. Geçmişe kayıt eklenmez (Geri seçilmemiş Pano'ya dönmesin).
  // Kanal Teknik Hata Raporları görünürlüğü (H paketi 2026-11-26): menüyle aynı kural, sağlayıcının altındaki
  // ChannelReportsScopeProbe'dan (true / false / null = okunmadı ya da okunamadı). Kayıtlı açılış sekmesi bu sekmeyse karar izin
  // okunana dek en çok 5 sn BEKLER; görünmüyorsa ya da 5 sn'de okunamadıysa Pano'da kalınır. Kullanıcı bu arada kendisi
  // başka sekmeye geçtiyse (handleTabChange / Geri) karar hiç uygulanmaz.
  const [chReportsVisible, setChReportsVisible] = useState(null)
  // Yıl Özeti açılış seçeneği Nav kuralıyla (rol ADMIN + `year_review.read` görüntüleme): null = izin okunmadı
  const [yearReviewReadable, setYearReviewReadable] = useState(null)
  const landingIds = useMemo(
    () => landingTabOptions({ systemRole, globalAdmin, weeklyReportsVisible, channelReportsVisible: chReportsVisible, yearReviewReadable })
      .map((o) => o.id).filter((id) => VALID_TABS.has(id)),
    [systemRole, globalAdmin, weeklyReportsVisible, chReportsVisible, yearReviewReadable])
  // Bekleme SINIRLI (inceleme bulgusu 6): izin anlık görüntüsü asılı kalırsa (istek ≤ 90 sn) karar o kadar bekleyip
  // kullanıcıyı geç taşıyordu. En çok LANDING_SCOPE_WAIT_MS (5 sn) beklenir; sonra görünürlük BİLİNMİYORSA açılış sekmesi
  // uygulanmaz, Pano'da kalınır. Zamanlayıcı aynı oturumun (landingRef nesnesi) kaydına yazar — yeni giriş yeni nesne açar.
  const [landingWaitTick, setLandingWaitTick] = useState(0)
  // Telefonda ayrı açılış (D2 2026-12-03): < 768 px'te önce `landingTabPhone`, yoksa / izinsizse `landingTab`.
  const landingWantsChReports = () => prefsCtl.landingTab === 'channelreports'
    || (window.innerWidth < PHONE_LANDING_MAX_WIDTH && prefsCtl.landingTabPhone === 'channelreports')
  useEffect(() => {
    const L = landingRef.current
    if (!user || !prefsCtl.ready || L.done || L.waitOver) return
    if (!landingWantsChReports() || chReportsVisible != null) return
    const id = setTimeout(() => {
      if (landingRef.current !== L) return
      L.waitOver = true
      setLandingWaitTick((n) => n + 1)
    }, LANDING_SCOPE_WAIT_MS)
    return () => clearTimeout(id)
  }, [user, prefsCtl.ready, prefsCtl.landingTab, prefsCtl.landingTabPhone, chReportsVisible])   // eslint-disable-line react-hooks/exhaustive-deps
  useEffect(() => {
    const L = landingRef.current
    if (!user || !prefsCtl.ready || L.done) return
    if (landingWantsChReports() && chReportsVisible == null) {
      if (!L.waitOver) return   // izin kapsamı okunana dek bekle (≤ 5 sn)
      L.done = true             // okunamadı: bilinmiyor → açılış sekmesi uygulanmaz, Pano'da kalınır
      return
    }
    L.done = true
    if (!L.eligible || tabRef.current !== 'dashboard' || !landingEligibleFromUrl()) return
    const target = resolveDeviceLanding(prefsCtl, landingIds, window.innerWidth < PHONE_LANDING_MAX_WIDTH)
    if (!target) return
    coldViewRef.current.done = true
    try {
      const url = new URL(window.location.href)
      url.searchParams.delete('session')
      url.searchParams.set('tab', target)
      // Açılış sekmesinin varsayılan görünümü de bağlanmadan önce yazılır (D2)
      const dv = urlDefaultViewParams(prefsCtl.prefs?.savedViews, target)
      if (dv) for (const [k, v] of Object.entries(dv)) url.searchParams.set(k, String(v))
      const qs = url.searchParams.toString()
      window.history.replaceState({ tab: target }, '', url.pathname + (qs ? `?${qs}` : '') + url.hash)
    } catch { /* history yoksay */ }
    setTab(target)
  }, [user, prefsCtl.ready, prefsCtl.landingTab, prefsCtl.landingTabPhone, landingIds, chReportsVisible, landingWaitTick])   // eslint-disable-line react-hooks/exhaustive-deps

  // Varsayılan görünüm, soğuk açılış (D2): adres yalnız `?tab=<adres-tabanlı liste>` taşıyorsa (paylaşılan / derin bağlantı
  // değil), tercihler yüklenince BİR KEZ uygulanır — kullanıcı bu arada sekme değiştirdiyse ya da adrese durum yazıldıysa
  // uygulanmaz. Sayfa zaten bağlandığı için yeniden bağlanır (applyTabView, geçmişe kayıt eklemez).
  useEffect(() => {
    const C = coldViewRef.current
    if (!user || !prefsCtl.ready || C.done) return
    C.done = true
    if (!C.eligible || !C.tab || tabRef.current !== C.tab || !searchHasOnlyTab(window.location.search)) return
    const dv = urlDefaultViewParams(prefsCtl.prefs?.savedViews, C.tab)
    if (dv) applyTabView(C.tab, dv)
  }, [user, prefsCtl.ready, prefsCtl.prefs])

  useEffect(() => {
    if (!user) return

    // Hareketsizlik çıkışı (UIM-1, 2026-10-22): /logout düşse de (uykudan uyanış, ağ kopması) istemci oturumu KAPANIR —
    // eskiden `await api.logout()` reddedince temizlik hiç koşmuyor, uygulama verisiyle ekranda kalıyordu.
    // D1: hareketsizlik çıkışından önce bulunulan sayfa (göreli yol) kaydedilir — aynı kişi girince "Kaldığınız yere dönün"
    // Boşta otomatik çıkış (2026-12-12, kullanıcı kararı): "beni hatırla" çerezi ve hatırlanan kullanıcı adı SİLİNMEZ
    const doAutoLogout = () => { rememberResume(); return logoutRef.current?.({ idle: true }) }

    // Sayaç `base` anından kurulur (kendi etkinliği: şimdi; öteki sekmenin etkinliği: onun damgası). Uyarı ve çıkıştan
    // ÖNCE öteki SiteMonitor sekmelerinin (ör. Görsel paneli penceresi) damgasına bakılır: daha yeniyse sayaç ondan
    // yeniden kurulur — paylaşılan oturum, kullanıcı başka sekmede çalışırken kapanmaz (2026-10-18). Tek sekmede birebir eski
    // davranış (kendi damgası okunmaz).
    const arm = (base) => {
      clearTimeout(logoutTimer.current)
      clearTimeout(warnTimer.current)
      clearInterval(countdownInterval.current)
      setInactivityWarning(false)
      const now = Date.now()

      // TV / duvar ekranı kipi (Panom, 2026-10-11) açıkken hareketsizlik uyarısı ve çıkışı ertelenir: sayaç yeniden kurulur
      warnTimer.current = setTimeout(() => {
        if (isTvModeActive()) { arm(Date.now()); return }   // TV kipi kullanıcı etkinliği sayılmaz: damga yazılmaz
        const other = latestOtherActivity()
        if (other > base) { arm(other); return }
        setWarnDeadline(Date.now() + idleCfg.warnMs)
        setInactivityWarning(true)
      }, Math.max(1000, base + idleCfg.totalMs - idleCfg.warnMs - now))

      logoutTimer.current = setTimeout(() => {
        if (isTvModeActive()) { arm(Date.now()); return }   // TV kipi kullanıcı etkinliği sayılmaz: damga yazılmaz
        const other = latestOtherActivity()
        if (other > base) { arm(other); return }
        doAutoLogout()
      }, Math.max(0, base + idleCfg.totalMs - now))
    }
    // Damgalar kullanıcıya bağlı (inceleme 2026-10-18): yalnız AYNI kullanıcının öteki sekmeleri bu sekmeyi açık tutar
    bindActivityUser(user)
    // Bu sekmenin etkinliği: damga (en çok 15 sn'de bir) + sayaç şimdiden
    const resetTimer = () => {
      writeActivityStamp()
      arm(Date.now())
    }

    // Yalnız KULLANICININ ürettiği olaylar (2. inceleme turu 2026-10-18): `scroll`u tarayıcı kendiliğinden de üretir (yoklanan
    // içerik yükseklik değiştirince kaydırma sabitleme / sıkıştırma) — başında kimse olmayan görünür sekme damga yazıp paylaşılan
    // oturumu açık tutuyordu; sayılmaz. Tekerlek, işaretçi basışı (fare / kalem / dokunma, tıklamayı da kapsar), tuş ve dokunma
    // sayılır; yakalama aşamasında (yayılımı durduran bileşenler de görülür). TV kipi değişmedi (onTvModeChange).
    const events = ['wheel', 'pointerdown', 'keydown', 'touchstart']
    const opts = { passive: true, capture: true }
    events.forEach((e) => document.addEventListener(e, resetTimer, opts))
    // Fare hareketi (3. inceleme turu): okurken fareyi oynatan kullanıcı eskisi gibi çıkarılmaz — ama yalnız işaretçi GERÇEKTEN
    // yer değiştirdiyse (≥ 4 px, ekran koordinatı). İmleç dururken tarayıcının ürettiği sahte `mousemove` aynı koordinatı taşır.
    const realMove = createPointerMoveFilter()
    const onMouseMove = (e) => { if (realMove(e)) resetTimer() }
    document.addEventListener('mousemove', onMouseMove, opts)
    // Uygulama içi eylem (ekrandan alma, yapıştırma, yükleme) — belge olayı üretmeyebilir
    window.addEventListener(ACTIVITY_EVENT, resetTimer)
    const offTv = onTvModeChange(resetTimer)   // kip açılınca görünen uyarı kalkar; kapanınca sayaç baştan başlar
    // Öteki sekme etkin: uyarı (varsa) kalkar, sayaç yeniden kurulur — kendi damgası YAZILMAZ (sekmeler birbirini beslemez)
    const offOther = onOtherActivity(() => arm(Date.now()))
    resetTimer()

    return () => {
      clearTimeout(logoutTimer.current)
      clearTimeout(warnTimer.current)
      clearInterval(countdownInterval.current)
      events.forEach((e) => document.removeEventListener(e, resetTimer, opts))
      document.removeEventListener('mousemove', onMouseMove, opts)
      window.removeEventListener(ACTIVITY_EVENT, resetTimer)
      offTv()
      offOther()
    }
    // idleCfg bağımlılıkta: ayar değiştiğinde (yeniden giriş / F5) zamanlayıcı YENİ süreyle
    // kurulmalı, yoksa eski süre oturum boyunca yaşamaya devam ederdi.
  }, [user, idleCfg])

  // Logout / unmount sonrası gelen geç response'lar setState etmesin → ref ile guard.
  const loadAliveRef = useRef(true)
  useEffect(() => () => { loadAliveRef.current = false }, [])

  // Dalga sırası (2026-10-09, açılış performansı): her yükleme dalgası artan bir numara alır; her kaynak en son UYGULANAN
  // dalganın numarasını tutar. Eski dalganın geç gelen yanıtı (iki kez Yenile; 5 dk tazelemesiyle elle tazelemenin
  // çakışması; ısınma döngüsü) daha yeni dalganın verisini EZEMEZ — daha yeni dalga henüz gelmediyse eski yanıt yine
  // gösterilir, yenisi gelince üzerine yazar. Oturum sıfırlanınca taban (`loadFloorRef`) yükselir: önceki oturumun
  // uçuştaki dalgaları yeni oturuma hiç yazamaz.
  const loadSeqRef = useRef(0)
  const loadFloorRef = useRef(0)
  const loadAppliedRef = useRef({})
  const acceptLoad = useCallback((key, seq) => {
    if (!loadAliveRef.current || seq <= loadFloorRef.current) return false   // unmount/logout'ta state'i kirletme
    if ((loadAppliedRef.current[key] ?? 0) > seq) return false
    loadAppliedRef.current[key] = seq
    return true
  }, [])

  // Pano veri kaynakları: istek + (yalnız başarılı yanıtta) uygulama. network-status + weak-algorithms burada YOK:
  // network → 60 sn tick tek kaynak; weak-algorithms → login'de bir kez (zayıf-algoritma verisi ancak saatlik sertifika
  // taramasıyla değişir). /stats/teams yalnız İstatistik sekmesinin (aşağıdaki effect). Pasif uç istemcide yoksa (eski
  // test sahtesi) atlanır. `after`: aynı dalgada o kaynak yerleşmeden uygulanmaz — pasif kartlar aktif liste gelmeden tek
  // başına çizilip aktifler sonradan üstlerine kaymasın (aktif liste düşerse pasifler yine gösterilir).
  const loadSources = useMemo(() => ({
    certs:    {
      fetch: () => api.getCertificates(),
      apply: (r) => { setCerts(r.data); setLastUpdate(r.timestamp); setCertsFailed(false) },
      fail: () => setCertsFailed(true),   // UIM-4: yalnız ilk veriden önce görünür (bkz. certsFailed)
    },
    // Aynı içerik → aynı başvuru (2026-11-06, performans): her dalgada yeni Set / nesne bütün kartları ve tüketenleri yeniden çizdiriyordu
    stats:    { fetch: () => api.getStats(), apply: (r) => setStats((prev) => replaceEqualDeep(prev, r.data)) },
    silent:   { fetch: () => api.getSilentAlertDomains(), apply: (r) => setSilentAlertDomains((prev) => keepSameSet(prev, new Set(r.data))) },
    paused:   {
      fetch: () => (typeof api.getPausedCertificates === 'function' ? api.getPausedCertificates() : null),
      ok: (r) => r?.success && Array.isArray(r.data), apply: (r) => { setPausedCerts(r.data); setPausedState('ok') }, after: 'certs',
      fail: () => setPausedState((s) => (s === 'ok' ? s : 'failed')),
    },
    mailFail: { fetch: () => api.getMailFailureDomains(), apply: (r) => setMailFailureDomains((prev) => keepSameSet(prev, new Set(r.data ?? []))) },
    extras:   { fetch: () => api.getCardExtras(), apply: (r) => setCardExtras((prev) => replaceEqualDeep(prev, r.data || {})) },
    // Paylaşım düzeyleri (2026-10-12): /me yalnız girişte okunuyordu — paylaşım eklenince / kaldırılınca kart düğmeleri ve
    // ekleme formlarının takım listesi yeniden girişe kadar bayat kalıyordu. Uç yoksa (eski test sahtesi) atlanır.
    grants:   {
      fetch: () => (typeof api.teamAccess?.myGrants === 'function' ? api.teamAccess.myGrants() : null),
      ok: (r) => r?.success && Array.isArray(r.data?.access_grants),
      apply: (r) => {
        setGrantLevels((prev) => replaceEqualDeep(prev, grantLevelsFromMe(r.data)))
        setGrantWriteTeams((prev) => replaceEqualDeep(prev, grantWriteTeamsFromMe(r.data)))
      },
    },
  }), [setCerts, setPausedCerts])

  /**
   * Bir veri dalgası (2026-10-09, kullanıcı bildirimi: "ilk açılışta sertifikalar yükleniyor yazısı uzun sürüyor"):
   * eskiden altı istek `Promise.allSettled` ile BİRLİKTE beklenip sonra yazılıyordu — kartlar en yavaş ucu (ağır sunucu
   * toplaması yapan /certificates/card-extras) bekliyordu. Artık her yanıt GELDİĞİ AN kendi durumunu yazar: sertifikalar
   * gelince kartlar çizilir, zengin kart ekleri / istatistik / sessiz alarm / pasif / posta hatası sonradan zenginleştirir.
   * Bir uç çökse de diğerleri yansır. Dönen söz TÜM dalga yerleşince `{ anahtar: yanıt | null }` ile çözülür, asla
   * reddetmez. `alive` (isteğe bağlı): false dönerse bu dalganın yanıtları yazılmaz (ısınma döngüsünün nesil sınaması).
   */
  const runLoadWave = useCallback((keys, alive) => {
    const seq = ++loadSeqRef.current
    const jobs = {}
    // Başarısızlık bildirimi (UIM-4): yalnız bu dalga hâlâ geçerliyse (oturum aynı, daha yeni bir yanıt uygulanmadı)
    const failNow = (key, src) => {
      if (!src.fail || (alive && !alive())) return
      if (!loadAliveRef.current || seq <= loadFloorRef.current || (loadAppliedRef.current[key] ?? 0) > seq) return
      src.fail()
    }
    for (const key of keys) {
      const src = loadSources[key]
      jobs[key] = (async () => {
        let res
        try { res = await src.fetch() } catch (e) { failNow(key, src); throw e }
        if (src.after && jobs[src.after]) await jobs[src.after].catch(() => {})
        if (!(src.ok ? src.ok(res) : res?.success)) { failNow(key, src); return res ?? null }
        if (alive && !alive()) return res
        if (acceptLoad(key, seq)) src.apply(res)
        return res
      })()
    }
    return Promise.allSettled(keys.map((k) => jobs[k])).then((settled) =>
      Object.fromEntries(keys.map((k, i) => [k, settled[i].status === 'fulfilled' ? settled[i].value : null])))
  }, [loadSources, acceptLoad])

  /** Tam pano yüklemesi (giriş, 5 dk tazelemesi, Yenile, envanter değişikliği). Dalga bitince çözülür (değer yok). */
  const loadData = useCallback(() => runLoadWave(FULL_LOAD_WAVE).then(() => undefined), [runLoadWave])

  // Tam veri yenilemesi (5 dk) GÖRÜNÜRLÜĞE DUYARLI (2026-10-01): gizli sekmede durur. Sekmeye dönünce yalnız süre
  // dolmuşsa yeniler — her sekme geçişinde 6 isteklik tam yükleme tetiklenmesin. İlk yükleme girişte (aşağıdaki effect).
  const DATA_REFRESH_MS = Number(import.meta.env.VITE_DATA_REFRESH_MS ?? 300_000)
  const lastDataLoadRef = useRef(0)
  // Görsel paneli penceresi pano verisini yüklemez (yalnız raporun görselleri — 2026-10-18)
  useEffect(() => {
    if (user && !panelMode) {
      loadAliveRef.current = true
      lastDataLoadRef.current = Date.now()
      runLoadWave(INITIAL_LOAD_WAVE)
    }
  }, [user, runLoadWave, panelMode])
  const refreshDataIfDue = useCallback(() => {
    if (Date.now() - lastDataLoadRef.current < DATA_REFRESH_MS - 1000) return
    lastDataLoadRef.current = Date.now()
    loadData()
  }, [loadData, DATA_REFRESH_MS])
  useVisibleInterval(refreshDataIfDue, user && !panelMode ? DATA_REFRESH_MS : 0, false)

  // Yeni eklenen alan adı "ısınıyor" (2026-09-28): ilk kontrol arka planda biterken kart boş değil "hesaplanıyor"
  // gösterir; veri gelene dek sertifika + kart ekleri kısa aralıklarla yeniden istenir. Döngü + oturuma bağlılık
  // hooks/useNewDomainWarmup.js'de. Hook auth kapısının (erken return) ÜSTÜNDE.
  const warmRefresh = useCallback(async (d, isAlive) => {
    // Aynı dalga düzeni (sıra numarası): ısınma yanıtı daha yeni bir tam yüklemeyi ezmez, eski bir tam yüklemenin geç
    // gelen ekleri de ısınmanın taze verisini ezmez. isAlive false → çıkış yapıldı: yeni oturumun durumuna yazma.
    const { certs, extras } = await runLoadWave(['certs', 'extras'], isAlive)
    if (!isAlive() || !loadAliveRef.current) return false
    const cert = certs?.success ? (certs.data || []).find((c) => c.domain === d) : null
    return !!(cert?.checked_at && extras?.success && extras.data?.[d])
  }, [runLoadWave])
  /** Yalnız zengin kart eklerini tazeler (yenileme onayı / planı sonrası) — aynı dalga düzeniyle. */
  const reloadCardExtras = useCallback(() => runLoadWave(['extras']), [runLoadWave])
  const warmingDomains = useNewDomainWarmup(Boolean(user), warmRefresh, loadData)

  // Lightweight 60s poll just for network outage status — keeps banner in sync
  // without waiting for the 5-minute full data refresh. Görünürlüğe duyarlı (2026-10-01): gizli sekmede durur, dönünce
  // hemen bir kez sorar (tek hafif istek). Girişte hemen (ms 0 → 60 sn geçişi ilk çağrıyı yapar).
  const networkTick = useCallback(async () => {
    const res = await api.getNetworkStatus()
    if (res?.success) {
      setNetworkStatus(prev => {
        if (res.data?.alarm && !prev?.alarm) setNetworkBannerDismissed(false)
        // Aynı içerik → aynı nesne (2026-10-09): her dakika tüm ağaç (50 kart) boşuna yeniden çizilmesin
        try { if (prev && JSON.stringify(prev) === JSON.stringify(res.data)) return prev } catch { /* karşılaştırılamaz → yeni */ }
        return res.data
      })
    }
  }, [])
  useVisibleInterval(networkTick, user && !panelMode ? 60_000 : 0)

  // Zayıf-algoritma rozetleri: login'de BİR KEZ (5 dk'lık loadData'dan çıkarıldı). Zayıf-algoritma
  // verisi ancak cert sweep'iyle (~saatlik) değişir → sık çekmeye gerek yok; sayfa yenilenince tazelenir.
  useEffect(() => {
    if (!user || panelMode) return
    let alive = true
    Promise.resolve(api.admin.getWeakAlgorithms())
      .then(r => { if (alive && r?.success) setWeakAlgStats(r) })
      .catch(() => { /* rozet en iyi-çaba: ağ hatası işlenmemiş ret bırakmasın (2026-10-09) */ })
    return () => { alive = false }
  }, [user, panelMode])

  // Platform kataloğu (pano platform süzgecinin seçenek adları/sırası): login'de BİR KEZ — aktif liste her oturuma
  // açık (GET /admin/platforms). Okunamazsa süzgeç yine çalışır: seçenekler veriden türer, ad = platform_name ya da kod.
  useEffect(() => {
    if (!user || panelMode) return
    let alive = true
    api.admin.listPlatforms()
      .then(r => { if (alive && r?.success && Array.isArray(r.data)) setPlatformCatalog(r.data) })
      .catch(() => { /* katalog yok → veriden türet */ })
    return () => { alive = false }
  }, [user, panelMode])

  // Süpersede edilen oturumu HIZLI yakala: kısa aralıklı hafif yoklama + sekmeye/pencereye
  // dönünce anında kontrol. Oturum başka yerden düşürüldüyse ping 401 döner ve client.js
  // otomatik /?session=expired'a yönlendirir — kullanıcı boştayken bile gecikme ~15 sn.
  useEffect(() => {
    if (!user) return
    const ms = Number(import.meta.env.VITE_SESSION_PING_MS ?? 15_000)
    // Sayfa kullanımı: sekme görünürken hangi sayfada olduğunu taşır (utils: yalnız sekme anahtarı)
    // Sistem Bakım Modu (2026-10-02): yoklama yanıtının EK `maintenance` bloğu + server_now → şerit/pencere (sunucu saatine göre)
    const ping = () => {
      Promise.resolve(api.sessionPing(document.visibilityState === 'visible' ? (new URLSearchParams(window.location.search).get('tab') || 'dashboard') : undefined))
        .then(applyMaintenance).catch(() => { /* yoklama hatası şeridi bozmaz */ })
    }
    const id = setInterval(ping, ms)
    const onVisible = () => { if (document.visibilityState === 'visible') ping() }
    document.addEventListener('visibilitychange', onVisible)
    window.addEventListener('focus', ping)
    return () => {
      clearInterval(id)
      document.removeEventListener('visibilitychange', onVisible)
      window.removeEventListener('focus', ping)
    }
  }, [user, applyMaintenance])

  // "Ayrıldım" sinyali (2026-10-02): kullanıcının SON açık sekmesi kapanınca sunucuya bildirilir → çevrimiçi sayımından
  // hemen düşer (utils/tabPresence.js). Çıkış/oturum kesmeleri oturum kaydını zaten siler; bu yalnız sekme kapanışı için.
  useEffect(() => {
    if (!user) return undefined
    return installLeaveBeacon()
  }, [user])

  // Uyarılar sekmesinin verisi (uyarılar + ağ kesinti geçmişi) pages/WarningsPage içinde yüklenir (2026-09-27).

  // PASİF HESAP SİNYALİ (2026-10-02, kullanıcı kararı). Oturum açıkken → bloklayan "Hesabınız pasife alındı" penceresi
  // (geri sayım + "Şimdi çıkış yap"); oturum yokken (açılış /me'si, remember-me çerezi pasif hesaba ait) → pencere YOK,
  // giriş sayfası pasif bildirimiyle açılır. Öteki sekmenin duyurusu da aynı yoldan gelir (her sekme kendi penceresi).
  const userRef = useRef(user)
  userRef.current = user

  // GÖRSEL PANELİNİN "Ana pencerede aç"ı (inceleme 2026-10-18): panel bu pencereye ileti gönderir; rapor UYGULAMA İÇİNDE
  // açılır (sayfa yeniden yüklenmez — açık form / kaydedilmemiş taslak eskiden `location.assign` ile kayboluyordu). Aynı
  // sekmedeysek sekme görünümü yeniden kurulur (Kanal raporları adres paramını yalnız açılışta okur), başka sekmedeysek
  // olağan sekme geçişi. Zaten o rapordaysak yalnız öne gelinir. Oturum yoksa / bu pencere panelin kendisiyse yanıt
  // verilmez: panel eski yola (adres) düşer. Yanıt gezinmeden ÖNCE gider (onOpenReportRequest).
  // 2. inceleme turu: bu pencerede açık bir pencere (sertifika penceresi, envanter formu, onay, TV kipi … — App durumu ya da
  // belgedeki dialog) ya da kaydedilmemiş iş (şablon / rapor taslağı, izin matrisi — `useUnsavedWork`) varsa rapor
  // AÇILMAZ: arkada sayfa değişmez, taslak sessizce bırakılmaz; panel ve bu pencere "önce kapatın / kaydedin" der.
  const appModalOpenRef = useRef(false)
  appModalOpenRef.current = !!(modalCert || invForm || sharedCert || planRow || caModal || checkRun || selfPwdModalOpen)
  const openReqUi = useRef({ t, toast })
  openReqUi.current = { t, toast }
  useEffect(() => onOpenReportRequest(({ reportId, channelId }) => {
    if (!userRef.current || panelMode) return null
    const front = () => { try { window.focus() } catch { /* yok */ } }
    if (isReportEditorSearch(window.location.search, reportId)) return { result: OPEN_RESULT_OPENED, run: front }
    if (appModalOpenRef.current || hasOpenDialog() || hasUnsavedWork()) {
      return { result: OPEN_RESULT_BLOCKED, run: () => { front(); openReqUi.current.toast.info(openReqUi.current.t('te.cap.mainBusyHere'), 10000) } }
    }
    const params = { te_view: 'report', te_rep: reportId, ...(channelId ? { te_ch: channelId } : {}) }
    return {
      result: OPEN_RESULT_OPENED,
      run: () => {
        if (tabRef.current === 'channelreports') applyTabView('channelreports', params)
        else tabChangeRef.current?.('channelreports', params)
        front()
      },
    }
  }), [panelMode])

  // NÖBET RUTİNİ GÖRSEL PANELİNİN "Ana pencerede aç"ı (2026-12-03): kanal raporu panelinin kuralının aynısı — gün UYGULAMA
  // İÇİNDE açılır; bu pencerede açık pencere ya da kaydedilmemiş iş varsa açılmaz (panel ve bu pencere "önce kapatın / kaydedin"
  // der). Zaten o takımın o günündeysek (sayfanın yayımladığı konum; adres varsayılan takımı ve bugünü yazmaz) yalnız öne
  // gelinir — sayfa yeniden bağlanmaz, "meşgul" denmez.
  useEffect(() => onOpenRoutineRequest(({ teamId, day }) => {
    if (!userRef.current || panelMode) return null
    const front = () => { try { window.focus() } catch { /* yok */ } }
    const decision = routineOpenDecision(window, teamId, day, () => appModalOpenRef.current || hasOpenDialog() || hasUnsavedWork())
    if (decision.kind === 'front') return { result: OPEN_RESULT_OPENED, run: front }
    if (decision.kind === 'blocked') {
      return { result: OPEN_RESULT_BLOCKED, run: () => { front(); openReqUi.current.toast.info(openReqUi.current.t('or.cap.mainBusyHere'), 10000) } }
    }
    const params = decision.params
    return {
      result: OPEN_RESULT_OPENED,
      run: () => {
        if (tabRef.current === 'oncallroutines') applyTabView('oncallroutines', params)
        else tabChangeRef.current?.('oncallroutines', params)
        front()
      },
    }
  }), [panelMode])

  useEffect(() => {
    const handle = () => {
      if (userRef.current) {
        clearTimeout(logoutTimer.current)
        clearTimeout(warnTimer.current)
        clearInterval(countdownInterval.current)
        setInactivityWarning(false)
        setInactiveDialogOpen(true)
      } else {
        setSessionExpiredNotice(false)
        setAccountInactiveNotice(true)
      }
    }
    const off = onAccountInactive(handle)
    // Açılış yarışı: /me yanıtı bu dinleyici bağlanmadan döndüyse sinyal kaçmasın.
    if (accountInactiveSignaled()) handle()
    return off
  }, [])

  // KULLANICI ADI ÖN EKİ SİNYALİ (2026-10-21): oturum açıkken → kapatılamaz geri sayımlı pencere, sonra /?session=prefix;
  // oturum yokken (açılışta /me ya da remember-me çerezi reddedildi) → pencere YOK, giriş sayfası bildirimiyle.
  useEffect(() => {
    const handle = (_src, prefixes) => {
      const list = Array.isArray(prefixes) ? prefixes : lastUsernamePrefixes()
      if (userRef.current) {
        clearTimeout(logoutTimer.current)
        clearTimeout(warnTimer.current)
        clearInterval(countdownInterval.current)
        setInactivityWarning(false)
        setPrefixDialog({ prefixes: list })
      } else {
        setSessionExpiredNotice(false)
        setPrefixNotice(true)
      }
    }
    const off = onUsernamePrefix(handle)
    if (usernamePrefixSignaled()) handle('local', lastUsernamePrefixes())
    return off
  }, [])

  // OTURUM DÜŞTÜ, YÖNLENDİRME SİGORTASI ATTI (2026-10-09): api/client.js 60 sn içinde 2 kez /?session=expired'a
  // yönlendirdiyse (çok kopyalı yanlış kurulum: /me bir kopyada 200, yoklama ötekinde 401) sayfayı yeniden yüklemez —
  // giriş formu burada, yönlendirmeyle AYNI "oturum süresi doldu" bildirimiyle açılır (utils/sessionExpiry.js).
  useEffect(() => onSessionExpired(() => {
    if (!userRef.current) return
    clearTimeout(logoutTimer.current)
    clearTimeout(warnTimer.current)
    clearInterval(countdownInterval.current)
    clearInterval(refreshPollRef.current)
    resetSessionData()
    setUser(null)
    setSystemRole('USER')
    setTeamId(null)
    setTeamName(null)
    setInactivityWarning(false)
    setRefreshing(false)
    setSessionExpiredNotice(true)
  }), [])   // eslint-disable-line react-hooks/exhaustive-deps

  // SİSTEM BAKIMI SİNYALİ (2026-10-02, kullanıcı kararı): oturum açıkken (401 MAINTENANCE — bakım başladı, oturum sunucuda
  // kesildi) → kısa geri sayımlı bakım penceresi, sonra /?session=maintenance; oturum yokken (açılışta /me ya da remember-me
  // çerezi bakımda reddedildi) → pencere YOK, giriş sayfası bakım kartıyla. Öteki sekmenin duyurusu da aynı yoldan gelir.
  useEffect(() => {
    const handle = () => {
      if (userRef.current) {
        clearTimeout(logoutTimer.current)
        clearTimeout(warnTimer.current)
        clearInterval(countdownInterval.current)
        setInactivityWarning(false)
        setMaintEnded(true)
      } else {
        setSessionExpiredNotice(false)
        setMaintNotice(true)
      }
    }
    const off = onMaintenance(handle)
    if (maintenanceSignaled()) handle()
    return off
  }, [])

  /** Bakım başladı (son 60 sn penceresi bitti / oturum kesildi): istemci temizliği + sunucu çıkışı (kısa süre sınırlı) +
   *  /?session=maintenance. Sunucu oturumu zaten kestiyse /logout zararsızdır (PUBLIC). */
  const finishMaintenanceLogout = useCallback(async () => {
    clearTimeout(logoutTimer.current)
    clearTimeout(warnTimer.current)
    clearInterval(countdownInterval.current)
    clearInterval(refreshPollRef.current)
    try { sessionStorage.removeItem('sm.session.active') } catch { /* sessionStorage yok */ }
    try { localStorage.removeItem(REMEMBER_KEY) } catch { /* depolama kapalı */ }
    clearPersonalStorage()   // B9: paylaşılan makinede sonraki kişiye son kullanılanlar / taslak yedeği kalmasın
    try {
      await Promise.race([Promise.resolve(api.logout()).catch(() => {}), new Promise((r) => setTimeout(r, 1500))])
    } catch { /* çıkış isteği başarısız: sunucu zaten kesti */ }
    assignLocation(MAINTENANCE_REDIRECT)
  }, [])

  /** Bakım bloğunu hemen tazele (admin "Uzat" / "Hemen bitir" sonrası) — tek yoklama. */
  const refreshMaintenance = useCallback(() => {
    Promise.resolve(api.sessionPing()).then(applyMaintenance).catch(() => {})
  }, [applyMaintenance])

  // Hareketsizlik şeridi yüksekliği (sabit konumlu; görünürken bakım şeritleri altına iner)
  useLayoutEffect(() => {
    if (!inactivityWarning) { setInactivityH(0); return undefined }
    const el = inactivityRef.current
    if (!el) return undefined
    const measure = () => setInactivityH(el.offsetHeight || 0)
    measure()
    if (typeof ResizeObserver === 'undefined') return undefined
    const ro = new ResizeObserver(measure)
    ro.observe(el)
    return () => ro.disconnect()
  }, [inactivityWarning])

  /** Geri sayım bitti / "Şimdi çıkış yap": hareketsizlik çıkışıyla AYNI istemci temizliği, ama 401 dönecek API çağrısı
   *  YOK (tercih yazımı, /logout) — sunucu oturumu zaten kesti, token'ları sildi, çerezi düşürdü. Sert yönlendirme tüm
   *  bellek durumunu da sıfırlar; giriş sayfası `?session=inactive` ile pasif bildirimini gösterir. */
  const finishInactiveLogout = useCallback(() => {
    clearTimeout(logoutTimer.current)
    clearTimeout(warnTimer.current)
    clearInterval(countdownInterval.current)
    clearInterval(refreshPollRef.current)
    try { sessionStorage.removeItem('sm.session.active') } catch { /* sessionStorage yok */ }
    try { localStorage.removeItem(REMEMBER_KEY) } catch { /* depolama kapalı */ }
    clearPersonalStorage()   // B9: paylaşılan makinede sonraki kişiye son kullanılanlar / taslak yedeği kalmasın
    assignLocation(ACCOUNT_INACTIVE_REDIRECT)
  }, [])

  /** Ön ek kuralı oturumu kesti (2026-10-21): pasif hesap çıkışıyla AYNI istemci temizliği (sunucu oturumu, token'ları ve
   *  çerezi zaten sildi — 401 dönecek çağrı YOK), sonra giriş sayfası `?session=prefix` bildirimiyle. */
  const finishPrefixLogout = useCallback(() => {
    clearTimeout(logoutTimer.current)
    clearTimeout(warnTimer.current)
    clearInterval(countdownInterval.current)
    clearInterval(refreshPollRef.current)
    try { sessionStorage.removeItem('sm.session.active') } catch { /* sessionStorage yok */ }
    try { localStorage.removeItem(REMEMBER_KEY) } catch { /* depolama kapalı */ }
    clearPersonalStorage()
    assignLocation(USERNAME_PREFIX_REDIRECT)
  }, [])


  /**
   * Oturum verisini sıfırlar (2026-10-09, hata düzeltmesi): sekme içi çıkış (elle ya da hareketsizlik) yalnız kimliği
   * temizliyordu; aynı sekmede giriş yapan SONRAKİ kullanıcı önceki kişinin (başka takımın) kartlarını, sayaçlarını ve
   * açık kalan pencerelerini kendi verisi gelene kadar görüyordu. Geç gelen yanıtlar da (loadAliveRef) artık yazılmaz;
   * sonraki girişte loadData etkisi bayrağı yeniden açar.
   */
  function resetSessionData() {
    loadAliveRef.current = false
    // Sekmeler arası etkinlik damgası silinir, sekme kullanıcıdan ayrılır: sonraki kullanıcının sekmelerini açık tutmaz
    clearOwnActivityStamp()
    // Tembel modüllerin oturum durumu (Kanal raporlarının ekran paylaşımı açıksa kapanır — 2026-10-18)
    emitSessionReset()
    // Kişisel Panom: önceki oturumun süren paylaşılan kutu istekleri yeni kullanıcıya geçmesin (2026-10-13)
    clearSharedFetches()
    setResumeOffer(null)   // D1: dönüş şeridi bu oturumundu
    // Kullanıcı adı ön eki sinyali bu oturuma aitti: sonraki girişte yeni bir kesim yine pencere + yönlendirme açsın
    resetUsernamePrefixSignal()
    // Uçuştaki (bu oturumun) her dalga artık eski: sonraki girişin dalgaları tabanın üstünden başlar
    loadFloorRef.current = loadSeqRef.current
    loadAppliedRef.current = {}
    // Süren "Şimdi Kontrol Et" koşusu durur (UIM-26): kalan alan adlarına — belki sonraki kullanıcının çereziyle — istek gitmez
    checkCancelRef.current = true
    checkRunSeqRef.current += 1
    setRefreshing(false); setCheckingDomain(null)
    setCerts([]); setPausedCerts([]); setPausedState('pending'); setStats(null); setTeamStats(null); setTeamStatsStatus('loading'); setCardExtras({})
    setSilentAlertDomains(new Set()); setMailFailureDomains(new Set()); setWeakAlgStats(null)
    setNetworkStatus(null); setLastUpdate(null); setCertsFailed(false)
    setModalCert(null); setInvForm(null); setSharedCert(null); setPlanRow(null); setCaModal(false); setCheckRun(null)
    setSearch(''); setSortOrder('default'); setStatusFilter('all'); setExpiryFilter('all'); setTeamFilter('all')
    setGroupFilter('all'); setTagFilter('all'); setStatsFilter(null); setPlatformFilter([]); setActivityFilter('all')
    // Önceki kullanıcının Kanal raporları görünürlüğü sonraki girişin açılış kararına taşınmasın (H paketi 2026-11-26)
    setChReportsVisible(null)
    setYearReviewReadable(null)
  }

  /**
   * İstemci tarafı oturum sonu (elle / hareketsizlik çıkışı ve öteki sekmenin çevrimdışı çıkışı — UIM-1/2, 2026-10-22):
   * zamanlayıcılar, oturum verisi, "beni hatırla", kişisel kayıtlar, kimlik. Sunucu çağrısı YOK — çağıran yapar.
   */
  function endSessionLocally({ keepRememberedUser = false } = {}) {
    clearTimeout(logoutTimer.current)
    clearTimeout(warnTimer.current)
    clearInterval(countdownInterval.current)
    clearInterval(refreshPollRef.current)
    resetSessionData()
    // Hatırlanan kullanıcı adı: boşta çıkışta kalır (giriş formu dolu açılır), elle çıkışta silinir
    if (!keepRememberedUser) {
      try { localStorage.removeItem(REMEMBER_KEY) } catch { /* depolama kapalı: çıkış yine tamamlanır */ }
    }
    clearPersonalStorage()   // B9: paylaşılan makinede sonraki kişiye son kullanılanlar / taslak yedeği kalmasın
    setCardMode('rich')      // sonraki giriş Genel Bakış'ı Zengin açar (2026-09-27)
    setUser(null)
    setSystemRole('USER')
    setTeamId(null)
    setTeamName(null)
    setManageTeamIds(null)
    setViewTeamIds(null)
    setInactivityWarning(false)
    setRefreshing(false)
    setSessionExpiredNotice(false)   // varsa "oturum süresi doldu" bildirimini temizle
    setIdleRemembered(false)         // boşta çıkış çağıran tarafından yeniden ayarlanır
  }

  /**
   * Çıkış (UIM-1, 2026-10-22): bekleyen tercih yazımı (≤ 3 sn) → sunucu çıkışı (≤ 3 sn, reddetmez) → istemci temizliği
   * HER DURUMDA. Sunucu onaylamadıysa `sm.logout.pending` bırakılır (temizlikten ÖNCE: öteki sekmeler sahip silinince
   * işareti görür) — açılış /me'den önce, giriş ekranı da çevrimiçi olunca yeniden dener; kullanıcıya söylenir.
   */
  async function logoutEverywhere({ idle = false } = {}) {
    clearInterval(countdownInterval.current)
    await boundedFlush(prefsFlushRef.current?.())   // bekleyen tercih yazımı (öneri 23)
    // Boşta çıkış (2026-12-12): sunucu "beni hatırla" belirtecini / çerezini silmez; yanıt bu tarayıcının hatırlandığını söylerse
    // giriş ekranı tek tıkla devam etmeyi önerir. Elle çıkış eskisi gibi her şeyi siler.
    let resp = null
    const { ok, late } = await tryServerLogout(async (signal) => {
      resp = await api.logout({ signal, keepRemember: idle })
      return resp
    })
    if (!ok) {
      const token = markLogoutPending(Date.now(), { keepRemember: idle })
      late.then((v) => { if (v) clearLogoutPending(token) }).catch(() => {})
    }
    const kept = idle && ok && resp?.remember_kept === true
    // Öteki sekmeler sahip silinince yoklamayla hatırlama çerezinden sessizce geri girmesin (işaret temizlikten ÖNCE)
    if (kept) markIdleRemembered()
    endSessionLocally({ keepRememberedUser: idle })
    setIdleRemembered(kept)
    if (!ok) toast.info(t('app.logoutPendingNotice'), 10000)
  }

  // Hareketsizlik zamanlayıcısı güncel işlevi ref'ten çağırır (effect yalnız user / idleCfg değişince yeniden kurulur)
  const logoutRef = useRef(null)
  logoutRef.current = logoutEverywhere

  async function handleLogout() {
    const ok = await showConfirm({
      title: t('app.logoutTitle'),
      message: t('app.logoutMsg'),
      variant: 'logout',
      confirmText: t('app.logoutConfirm'),
      cancelText: t('app.cancel'),
    })
    if (!ok) return
    clearResume()   // D1: elle çıkış — dönülecek yer teklif edilmez (paylaşılan makine)
    clearTimeout(logoutTimer.current)
    clearTimeout(warnTimer.current)
    clearInterval(countdownInterval.current)
    clearInterval(refreshPollRef.current)
    await logoutEverywhere()
  }

  // Giriş formu açıkken bekleyen sunucu çıkışını yeniden dene (UIM-1): çevrimiçi olunca ve aralıkla, sınırlı sayıda.
  useEffect(() => {
    if (!authChecked || user) return undefined
    return startPendingLogoutRetry((signal) => api.logout({ signal, keepRemember: pendingLogoutKeepsRemember() }))
  }, [authChecked, user])

  // Sekmeler arası kimlik (UIM-2, 2026-10-22): öteki sekmede çıkış / başka kullanıcının girişi `sm.storage.owner`'ı
  // değiştirir. Bu sekme o çerezle eski kimliği taşıyordu (yoklama kimlik dönmez) — artık: başka sahip → sayfa yeniden
  // yüklenir (/me gerçek kimliği verir); sahip silindi → çevrimdışı çıkış işareti varsa burada da yerel çıkış, yoksa hemen
  // bir yoklama (oturum kapandıysa 401 yolu yönlendirir).
  const endLocallyRef = useRef(null)
  endLocallyRef.current = endSessionLocally
  useEffect(() => {
    if (!user) return undefined
    const me = String(user).trim()
    const onStorage = (e) => {
      if (e.key !== OWNER_KEY && e.key !== null) return   // null = öteki sekmede localStorage.clear()
      const owner = e.key === null ? storageOwner() : (e.newValue || null)
      if (owner && owner === me) return
      if (owner) { assignLocation('/?session=expired'); return }
      if (idleRememberedFresh()) { endLocallyRef.current?.({ keepRememberedUser: true }); setIdleRemembered(true); return }
      if (isLogoutPending()) { endLocallyRef.current?.({ keepRememberedUser: pendingLogoutKeepsRemember() }); return }
      Promise.resolve(api.sessionPing()).then(applyMaintenance).catch(() => { /* yoklama hatası: sonraki tur */ })
    }
    window.addEventListener('storage', onStorage)
    return () => window.removeEventListener('storage', onStorage)
  }, [user, applyMaintenance])

  // "Şimdi Kontrol Et": her domain'i sırayla yeniden kontrol eder; başlangıç/bitiş/süre ölçüp
  // akan modala yazar (alt alta ✓ + zaman). Bittiğinde veriyi tazeler; "Kapat" ile kapanır.
  /**
   * Seçili takımlardaki sertifikaları SIRAYLA kontrol eder ve her satırın SONUCUNU saklar
   * (eskiden yanıt atılıyordu; kalan gün/bitiş/HTTP kolonları oradan geliyor).
   * @param teamKeys seçili takım anahtarları (team_id string'i veya NO_TEAM)
   */
  async function handleRefresh(teamKeys, teamLabel) {
    if (refreshing) return
    const keys = Array.isArray(teamKeys) && teamKeys.length ? teamKeys : null
    const scoped = keys
      ? checkableCerts.filter(c => keys.includes(c.team_id != null ? String(c.team_id) : NO_TEAM))
      : checkableCerts
    const domains = [...new Set(scoped.map(c => c.domain).filter(Boolean))].sort((a, b) => a.localeCompare(b))
    if (!domains.length) {
      // Bkz. useCheckRun: sessiz erken donus, tiklamanin kaybolmasi gibi okunuyordu.
      toast.info(t('check.noneInScope'))
      return
    }

    setRefreshing(true)
    const runId = ++checkRunSeqRef.current
    const live = () => checkRunSeqRef.current === runId
    try {
      checkCancelRef.current = false
      setCheckRun({ rows: [], total: domains.length, done: false, teamLabel: teamLabel || null,
        startedAt: Date.now(), finishedAt: null })

      async function checkOne(domain) {
        if (!live()) return
        const start = new Date()
        const t0 = Date.now()
        let ok = false, data = null, error = null
        try {
          const r = await api.checkDomain(domain)
          ok = !!r?.success
          data = r?.data ?? null
          if (!ok) error = r?.error || null
        } catch (e) { ok = false; error = e?.message || null }
        const end = new Date()
        // Sunucunun ölçtüğü süre daha doğru (ağ gecikmesi hariç); yoksa istemci kronometresi.
        const ms = Number.isFinite(data?.elapsed_ms) ? data.elapsed_ms : Date.now() - t0
        if (data?.status === 'error') { ok = false; error = error || data.error }
        // Satırlar TAMAMLANMA sırasında eklenir (alfabetik değil): yavaş bir domain arkasındakileri
        // bekletmesin. setCheckRun fonksiyonel güncelleme kullanır — eşzamanlı işçiler birbirinin
        // eklediği satırı ezmez.
        if (!live()) return   // çıkış / yeni koşu: geç satır yeni koşunun tablosuna yazılmaz
        setCheckRun(cr => cr ? { ...cr, rows: [...cr.rows, { domain, start, end, ms, ok, data, error }] } : cr)
      }

      // Kuyruğu SINIRLI sayıda işçiyle tüket. Eskiden döngü sıralıydı: timeout alan tek bir sertifika
      // (6 sn) arkasındaki TÜM domainleri bekletiyordu. Sunucu tarafı zaten paralel çalışabiliyor
      // (cert-check executor: core 20 / max 50). "Durdur" → uçuştakiler biter, yenisi başlamaz.
      await runWithConcurrency(domains, checkOne, {
        limit: CHECK_CONCURRENCY,
        shouldStop: () => checkCancelRef.current || !live(),
      })

      if (!live()) return   // oturum kapandı ya da yeni koşu başladı — bu koşunun sonu yazılmaz
      // Kontrol dalgası: her yanıt geldiği an yazılır (bkz. runLoadWave); tazeleme hatası yutulur — modal yine tamamlanır
      await runLoadWave(CHECK_LOAD_WAVE)
      setActivityRefreshKey(k => k + 1)
      if (live()) setCheckRun(cr => cr ? { ...cr, done: true, finishedAt: Date.now() } : cr)
    } finally {
      if (live()) setRefreshing(false)
    }
  }

  /** Tek kart için "şimdi koştur". Toplu taramayla aynı ucu kullanır (kalıcı kaydeder). */
  async function runSingleCheck(domain) {
    if (checkingDomain || refreshing) return
    setCheckingDomain(domain)
    try {
      const r = await api.checkDomain(domain)
      const d = r?.data
      if (!r?.success || d?.status === 'error') {
        toast.error(t('card.checkFailed', domain, r?.error || d?.error || '—'))
      } else {
        toast.success(t('card.checkOk', domain))
      }
      // Satır bazlı merge YAPILMAZ: /check yanıtı ham checker map'i; alert_level/team_name/tier
      // içermediği için merge kartın renk sınıfını, T rozetini ve takım satırını sessizce silerdi.
      await runLoadWave(CHECK_LOAD_WAVE)
      setActivityRefreshKey(k => k + 1)
    } catch (e) {
      toast.error(t('card.checkFailed', domain, e?.message || '—'))
    } finally {
      setCheckingDomain(null)
    }
  }

  /** Kart aksiyon prop'ları (aşağıda `cardActions`): her düğme sunucunun kapısıyla — Çalıştır `canCheckCert` (/check/{domain}
   *  kendi görüş kapsamını ister), Düzenle `canEditCert`, Sil `canDeleteCert` (2026-10-22, UIM-9/14). */
  /** Kart detayını açar. useCallback ŞART: CertificateCard memo'lu — her render'da yeni bir
   *  fonksiyon üretmek 50 kartın tamamını yeniden render ettirir ve memo'yu boşa çıkarır.
   *  Güncel listeyi ref'ten okur: `certs`i dep yapmak referansı her veri tazelemesinde
   *  değiştirirdi (state setter'ını okuma amaçlı çağırmak da gereksiz render üretir). */
  const certsRef = useRef(certs)
  useEffect(() => { certsRef.current = certs }, [certs])
  // Sertifika penceresi parçasını ilk veri geldikten sonra BOŞTA önceden yükle (2026-10-09): pencere artık yalnız açıkken
  // bağlı; ilk karta tıklama yine anında açılsın. requestIdleCallback yoksa kısa gecikmeli zamanlayıcı.
  const firstDataReady = lastUpdate != null
  useEffect(() => {
    if (!firstDataReady) return undefined
    const pre = () => { import('./components/CertificateModal').catch(() => {}) }
    if (typeof window.requestIdleCallback === 'function') {
      const id = window.requestIdleCallback(pre, { timeout: 5000 })
      return () => window.cancelIdleCallback?.(id)
    }
    const id = window.setTimeout(pre, 2500)
    return () => window.clearTimeout(id)
  }, [firstDataReady])
  // Pasif (izlemesi durdurulmuş) sertifikalar (2026-10-08): `certs` (aktif) İstatistik / Uyarılar / sayaçları da besler —
  // pasifler oraya KARIŞMAZ; ayrı okunur ve yalnız Pano kart listesine katılır. Pano açıkken ve her veri tazelemesinde
  // (lastUpdate) yeniden istenir. Hata Panoyu bozmaz: önceki liste kalır, uyarı çıkmaz.
  const pausedRef = useRef(pausedCerts)
  useEffect(() => { pausedRef.current = pausedCerts }, [pausedCerts])
  // Takım kırılımı (/stats/teams) yalnız İstatistik sekmesi açıkken (2026-10-09, performans): eskiden her sekmede 5 dk'da
  // bir isteniyordu, tek tüketicisi StatsView.
  // 2026-11-13: yalın biçim (`view=domains` — yalnız SY / UG alan listeleri); hata artık sessiz değil (durum `failed`,
  // son liste kalır).
  useEffect(() => {
    if (!user || tab !== 'stats') return undefined
    let alive = true
    Promise.resolve(api.getTeamStats?.({ lean: true }))
      .then((r) => {
        if (!alive) return
        if (r?.success) { setTeamStats(r.data); setTeamStatsStatus('ok') } else setTeamStatsStatus('failed')
      })
      .catch(() => { if (alive) setTeamStatsStatus('failed') })
    return () => { alive = false }
  }, [user, tab, lastUpdate])
  /** Alan adına göre kart satırı — önce aktif, sonra pasif liste (pencere / sağlık kısayolu pasif kartta da açılsın). */
  const findCertRow = useCallback((d) => certsRef.current.find((x) => x.domain === d) ?? pausedRef.current.find((x) => x.domain === d), [])
  /** Zengin kart eylemleri (2026-09-19): sağlık sekmesiyle aç · planlı yenilemeyi onayla · yenileme planla. */
  const openCertHealth = useCallback((d) => {
    const c = findCertRow(d)
    setModalCert(c ? { ...c, _tab: 'health' } : { domain: d, _tab: 'health' })
  }, [findCertRow])
  const confirmCardRenewal = useCallback(async (d) => {
    setConfirmingDomain(d)
    try {
      const r = await api.confirmCertificateRenewal(d)
      if (r?.success) { toast.success(t('ccx.confirmed', d)); await reloadCardExtras() }
      else toast.error(r?.error || t('mon.loadError'))
    } catch (e) { toast.error(String(e?.message || e)) } finally { setConfirmingDomain(null) }
  }, [toast, t, reloadCardExtras])
  const planCardRenewal = useCallback((cert, renewal) => {
    setPlanRow({ domain: cert.domain, renewal_planned_at: renewal?.planned_at || '', renewal_planned_note: renewal?.note || '',
      expiry_key: expiryKey(cert) })
  }, [])
  const toggleCardMode = useCallback(() => {
    setCardMode((m) => (m === 'rich' ? 'compact' : 'rich'))
  }, [])

  const openCertModal = useCallback((d) => {
    // Alan adı STRING beklenir (CertificateCard `onClick(cert.domain)` verir). Satır NESNESİ geçen bir
    // çağıran sessizce hiçbir şey açmıyordu (find hep undefined → modal kapalı), bu yüzden burada normalize
    // ediliyor — sınıfı tek yerde kapatır. (2026-09-22, paylaşılan sertifika penceresi)
    const domain = typeof d === 'string' ? d : d?.domain
    setModalCert(findCertRow(domain) ?? null)
    // Başlangıç listesi: ilk kart açıldı (sunucuya yalnız henüz işaretli değilse yazılır — TourProvider aynı kuralı sekmeler için uygular)
    const ts = readMirror(); if (ts && ts.status !== 'dismissed' && !ts.checklist?.card && !ts.checklist_hidden) persistTourRef.current?.({ checklist: { card: true } })
  }, [findCertRow])

  // Takip adı / alan adı değişti (2026-10-08): açık sertifika penceresi YENİ ada geçer, bulunduğu sekme korunur. Eskiden
  // pencere eski adla kalıyor, Sağlık / Kontrol geçmişi 404 dönüyordu. Olayı envanter formu yayar (utils/inventoryEvent.js).
  useEffect(() => {
    const on = (e) => {
      const { from, to } = e?.detail || {}
      if (!from || !to) return
      setModalCert((m) => (m && m.domain === from ? { ...renameRow(m, from, to), _renamedFrom: from } : m))
    }
    window.addEventListener(INVENTORY_RENAMED_EVENT, on)
    return () => window.removeEventListener(INVENTORY_RENAMED_EVENT, on)
  }, [])

  // SSL derin bağlantısı (2026-09-28, 7/24 Kapsamı): ?tab=dashboard&domain=<d>&open=cert → sertifika penceresi; open=noc →
  // envanter formu 7/24 alanına kaydırılmış. `domain` süzgeci yukarıda (getMe / sm:navigate) eskisi gibi. hooks/useCertDeepLink.js
  useCertDeepLink({
    ready: !!user && lastUpdate != null, tab, certs,
    openCert: openCertModal, openByDomain: (d) => setModalCert({ domain: d }),
    editCert: (d) => setInvForm({ domain: d, mode: 'edit' }), canEdit: canEditCert,
    onNotFound: () => toast.error(t('deepLink.notFound')),
    // Geri (Pano'dan ayrılış): YALNIZ kancanın açtığı ve hâlâ açık olan kapanır — kullanıcının elle açtığı pencere/form değil
    close: (kind) => (kind === 'form' ? setInvForm(null) : setModalCert(null)),
    shownCert: modalCert?.domain ?? null, shownForm: invForm?.domain ?? null,
  })

  /**
   * Karttan silme — detay modalinin başlığındaki çöp kutusuyla AYNI akış (ortak yardımcı):
   * aynı onay metni, aynı uçlar, aynı geri bildirim. Kart kısayolu eklenirken ikinci bir kopya
   * yazılsaydı yıkıcı bir eylemin onayı yüzeyden yüzeye ayrışırdı.
   *
   * <p>Silinen kart açık bir detay modaline aitse modal kapatılır: arkasında artık var olmayan
   * bir kaydın verisi durur ve oradaki her düğme 404 üretirdi.
   */
  async function deleteCertFromCard(domain) {
    setDeletingDomain(domain)
    // try/finally: yardımcı ağ hatasını yutuyor ama bayrağın temizlenmesi ÇAĞIRANIN işi —
    // beklenmedik bir istisnada düğme, kart yeniden çizilene kadar kilitli kalırdı.
    let deleted = false
    try {
      deleted = await deleteInventoryByDomain({ domain, showConfirm, toast, t })
    } finally {
      setDeletingDomain(null)
    }
    if (!deleted) return
    setModalCert(prev => (prev?.domain === domain ? null : prev))
    loadData()
  }

  // Kart işleyicileri — alan adı başına KARARLI (2026-11-06, performans). Kart memo'lu; eskiden `cardActions` her çizimde kart
  // başına beş yeni fonksiyon üretiyordu ve App'in her çizimi (SSL Checker'a basılan tuş, "Şimdi Kontrol Et"in her sonucu,
  // veri dalgası, onay diyaloğu) sayfadaki BÜTÜN kartları yeniden çiziyordu. İşleyici çağrıldığında son çizimin fonksiyonunu
  // çalıştırır (güncel durum okunur) — davranış eskisiyle aynı. Kapılar (hangi işleyici VAR) her çizimde yeniden hesaplanır.
  const checkHandlerFor = useKeyedHandler((domain) => runSingleCheck(domain))
  const editHandlerFor = useKeyedHandler((domain) => setInvForm({ domain, mode: 'edit' }))
  const duplicateHandlerFor = useKeyedHandler((domain) => setInvForm({ domain, mode: 'duplicate' }))
  const deleteHandlerFor = useKeyedHandler((domain) => deleteCertFromCard(domain))
  const contactsHandlerFor = useKeyedHandler((domain) => setInvForm({ domain, mode: 'edit', focus: 'contacts' }))
  const mailFailureHandlerFor = useKeyedHandler((domain) => {
    handleTabChange('health')
    setSmtpPreFilterDomain(domain)
    setOpenSmtpModalOnLoad(true)
  })

  function cardActions(cert) {
    const d = cert.domain
    return {
      // Çalıştır sunucunun kapısıyla (UIM-9): 7/24 operatörü başka takımın kartında görmez; paylaşımda EXECUTE+
      onCheckNow: cert.paused || !canCheckCert(cert) ? undefined : checkHandlerFor(d),
      checking: checkingDomain === d || refreshing,
      // 2026-09-18: USER kendi TAKIMININ kaydını düzenler/kopyalar (uç üyelik doğrular); silme yönetici işi.
      onEdit:      canEditCert(cert) ? editHandlerFor(d) : undefined,
      // Manuel (dosyadan yüklenen) kayıt kopyalanmaz: kopya bir ağ adresi değil, sertifikası da yüklenmemiş bir kayıt olurdu.
      onDuplicate: canEditCert(cert) && !isManualCert(cert) ? duplicateHandlerFor(d) : undefined,
      // Kapı Düzenle/Kopyala ile AYNI: rol tabanlı. usePermissions BURADA çalışmaz —
      // PermissionsProvider App'in KENDİ içinde render ediliyor, App gövdesi context'in
      // ÜSTÜNDE kalır ve canEdit daima false döner (düğme hiç çizilmezdi). Yetkinin asıl
      // kapısı zaten uçta: inventory.crud/edit + takım kapsamı; reddedilirse toast hatayı gösterir.
      onDelete: canDeleteCert(cert) ? deleteHandlerFor(d) : undefined,
      // "Sorumlu kişi yok" çipi (2026-09-20): form doğrudan Sorumlu Ekipler bölümünde açılır.
      onEditContacts: canEditCert(cert) ? contactsHandlerFor(d) : undefined,
      deleting: deletingDomain === d,
    }
  }

  /** SSL Checker gönderimi: alanın metnini alır; true → alan temizlenir (yalnız BAŞARIDA, eskisi gibi). */
  async function handleAddDomain(text) {
    const typed = String(text ?? '')
    if (!typed.trim() || checkLoading) return false
    let domain = typed.trim()
    domain = domain.replace(/^https?:\/\//i, '')
    domain = domain.split('/')[0]
    if (domain.includes(':')) domain = domain.split(':')[0]
    if (!domain) return false
    setCheckLoading(true)
    try {
      const res = await api.checkDomainPreview(domain)
      if (res?.data) {
        newDomainRef.current = ''
        setModalCert({ ...res.data, domain: res.data.domain || domain, _preview: true })
        return true
      } else {
        // BASARISIZLIK SESSIZDI: giris kutusu temizleniyor, modal acilmiyor, hicbir toast
        // cikmiyordu — kullanici tiklamanin islenip islenmedigini anlayamiyordu. Girdi de
        // artik yalnizca BASARIDA temizleniyor ki kullanici yazdigini duzeltebilsin.
        toast.error(t('card.checkFailed', domain, res?.error || '—'))
      }
    } catch (e) {
      // Ag hatasinda ayrica YAKALANMAMIS promise reddi olusuyordu.
      toast.error(t('card.checkFailed', domain, e?.message || '—'))
    } finally {
      setCheckLoading(false)
    }
  }

  // SSL Checker işleyicileri (kararlı): metin alanın durumunda; App yalnız son değeri ref'te tutar (sekme geçişinde taşınır)
  const setNewDomainText = useCallback((v) => { newDomainRef.current = v }, [])
  const readNewDomainText = useCallback(() => newDomainRef.current, [])
  const submitNewDomain = useLatestCallback(handleAddDomain)

  function handleLogin(userData) {
    // Duyuru "hero"su ve giriş güvenliği uyarısı her GERÇEK girişte bir kez görünsün
    // (sayfa yenilemede tekrar etmesin).
    try { sessionStorage.removeItem('sm.banner.heroShown') } catch { /* yoksay */ }
    try { sessionStorage.removeItem('sm.login.noticeShown') } catch { /* yoksay */ }
    // B9: oturum düşüp BAŞKA biri girdiyse öncekinin kişisel kayıtları silinir; aynı kişide (kesinti yedeği) korunur.
    // Kullanıcı adı ön eki sinyali (inceleme 2026-10-21): açılışta (ör. MP remember-me çerezi) verilmiş sinyal bu sayfa
    // ömrünü kilitlemesin — yeni oturumda kural sonradan keserse pencere + /?session=prefix yine çalışır
    resetUsernamePrefixSignal()
    // Pasif hesap / bakım sinyalleri de (UIA-H2, PKG-8b isteği): önceki oturumun sinyali yeni oturumda pencereyi kilitlemesin
    resetAccountInactiveSignal()
    resetMaintenanceSignal()
    // Yeni oturum açıldı: önceki (çevrimdışı) çıkışın bekleyen işareti bu oturumu kapatmasın (UIM-1)
    clearLogoutPending()
    clearIdleRemembered()
    setIdleRemembered(false)
    prefsMigrateRef.current = sameStorageOwner(userData.username)   // öneri 23: claim'den ÖNCE okunur
    claimPersonalStorage(userData.username)
    landingRef.current = { eligible: landingEligibleFromUrl(), done: false }
    setTab(initialTabOrNotFound() || 'dashboard')
    setUser(userData.username)
    resyncStatsVisible()   // claim'den sonra: bu kullanıcının saklı istatistik seçimi
    coldViewRef.current = { eligible: searchHasOnlyTab(window.location.search), done: false, tab: initialTabFromUrl() }
    setSystemRole(userData.system_role || 'USER')
    setGlobalAdmin(!!userData.global_admin)
    setManageTeamIds(manageIdsFrom(userData))
    setViewTeamIds(viewIdsFrom(userData))
    setWeeklyReportsVisible(!!userData.weekly_reports_visible)
    setNoc(nocFrom(userData))
    setTeamId(userData.team_id ?? null)
    setTeamName(userData.team_name ?? null)
    setMyTeamIds(Array.isArray(userData.team_ids) ? userData.team_ids : [])
    setMyTeams(teamsFromMe(userData))
    setGrantWriteTeams(grantWriteTeamsFromMe(userData))
    setGrantLevels(grantLevelsFromMe(userData))
    setIdleCfg(idleConfigFrom(userData))
    setMustChangePwd(!!userData.must_change_password)
    setLoginInfo(userData.login_info ?? null)
    { const offer = takeResumeForLogin(userData.username); if (offer) setResumeOffer(offer) }   // D1: aynı kişi + başka derin bağlantı yok → tek tık dönüş
    setProfile(profileFrom(userData))
    setPushOptOut(!!userData.push_opt_out)
    setPushQuiet(userData.push_quiet ?? null)
    { const ts = mergeState(userData.tour ?? null, readMirror()); setTourState(ts); writeMirror(ts) }
    setMaintNotice(false)
    setMaintEnded(false)
    applyMaintenance(userData)   // Sistem Bakım Modu: global yönetici bakımda girince admin şeridi hemen
  }

  /** Tur durumu yazımı: sunucu birleştirir ve güncel hâli döner; ayna da o hâle çekilir. */
  const persistTour = useCallback(async (patch) => {
    try {
      const r = await api.setTourState(patch)
      if (r?.success) { const ts = r.tour ?? null; setTourState(ts); writeMirror(ts) }
    } catch { /* çevrimdışı: ayna kalır, bir sonraki yazımda sunucu birleştirir */ }
  }, [])
  persistTourRef.current = persistTour
  const tourCtx = useMemo(() => ({
    role: systemRole, globalAdmin, canWrite: canManageInventory, mustChangePwd, tab,
    ready: !!user && !mustChangePwd && lastUpdate != null,   // veri geldi → karşılama kartı boş ekrana çıkmasın
  }), [systemRole, globalAdmin, canManageInventory, mustChangePwd, tab, user, lastUpdate])

  const weakDomainSet = useMemo(
    () => new Set((weakAlgStats?.data ?? []).map(d => d.domain)),
    [weakAlgStats]
  )

  // domain → envanter bilgisi (takım/tier/port) — kontrol tablosu satırlarını zenginleştirir.
  const certIndex = useMemo(() => {
    const idx = {}
    for (const c of certs) if (c?.domain) idx[c.domain] = { team_name: c.team_name, tier: c.tier, port: c.port }
    return idx
  }, [certs])

  // "Şimdi Kontrol Et" kapsamı: kartla AYNI kural (`canCheckCertRow`) — sunucunun reddedeceği alan adı toplu koşuya girmez
  // (7/24 operatörü tüm takımları görür, paylaşımla yalnız GÖRÜLEN kart da öyle; 2026-10-12 / UIM-9), kabul edeceği hiçbiri
  // de düşmez (UG takımı, müdürün astlarının takımı, UG'de EXECUTE paylaşımı — FE-1). Hepsi geçiyorsa AYNI dizi döner.
  const checkableCerts = useMemo(() => {
    if (globalViewer) return certs
    const out = certs.filter((c) => canCheckCertRow(c, checkCtx))
    return out.length === certs.length ? certs : out
  }, [certs, globalViewer, checkCtx])

  const issuerStats = useMemo(() => {
    const reachable = certs.filter(c => c.status !== 'error')
    if (reachable.length === 0) return null
    const counts = {}
    for (const c of reachable) {
      const key = c.issuer || c.issuer_cn || 'Unknown'
      counts[key] = (counts[key] ?? 0) + 1
    }
    const entries = Object.entries(counts).sort((a, b) => b[1] - a[1])
    const [dominantIssuer, dominantCount] = entries[0]
    const dominantPct = Math.round((dominantCount / reachable.length) * 100)
    return { uniqueCount: entries.length, dominantIssuer, dominantCount, dominantPct }
  }, [certs])

  // Sertifika doğrulama/güvenlik sorunları (süre & zayıf-algo hariç) — birleşik "Sertifika Sorunu" kartı.
  const certIssueStats = useMemo(() => {
    if (certs.length === 0) return null
    let total = 0, revoked = 0, chain = 0, trust = 0, deployment = 0
    for (const c of certs) {
      const r  = c.revocation_status === 'REVOKED'
      const ch = c.chain_status === 'BROKEN' || c.chain_status === 'INCOMPLETE'
      const tr = c.trust_status === 'UNTRUSTED'
      const d  = c.deployment_status === 'INCOMPLETE' || c.deployment_status === 'MISMATCH'
      if (r)  revoked++
      if (ch) chain++
      if (tr) trust++
      if (d)  deployment++
      if (r || ch || tr || d) total++
    }
    return { total, revoked, chain, trust, deployment }
  }, [certs])

  // Oturum açıldığında (login ya da zaten geçerli oturumla açılış) URL'deki
  // ?session=expired bildirimini adres çubuğundan temizle — login olunca
  // kaybolmuyordu. Diğer paramlar (ör. ?tab=) korunur.
  useEffect(() => {
    if (!user) return
    setAccountInactiveNotice(false)   // pasif bildirimi yalnız bir sonraki girişe dek (sonraki çıkışta tekrar görünmesin)
    setMaintNotice(false)             // bakım bildirimi de (2026-10-02)
    setPrefixNotice(false)            // kullanıcı adı ön eki bildirimi de (2026-10-21)
    try {
      const url = new URL(window.location.href)
      if (url.searchParams.has('session')) {
        url.searchParams.delete('session')
        const qs = url.searchParams.toString()
        window.history.replaceState({}, '', url.pathname + (qs ? `?${qs}` : '') + url.hash)
      }
    } catch { /* yoksay */ }
  }, [user])

  // ── Dashboard türetme zinciri + sayfalama hook'u ──────────────────────────
  // DİKKAT: usePagination bir HOOK — aşağıdaki koşullu erken-return'lerden (authChecked/user/mustChangePwd)
  // ÖNCE çağrılmak zorunda; sonrasına konursa login geçişinde hook sayısı değişir ve React
  // "Rendered more hooks" ile çöker (2026-08-05'te yaşandı). Zincir saf hesap, her render'da ucuz.
  const STAT_FILTER_FN = {
    total:      () => true,
    // Sunucu hükmü (alert_level, katman eşikleri) varsa o — eşikler `warning-days`'ten büyükse kart sarı/turuncu çizilip
    // "Geçerli" süzgecinde de çıkıyordu (UIM-18, 2026-10-22); yoksa eski bayrak kuralı
    valid:      (c) => isValidCert(c),
    critical:   (c) => c.alert_level ? c.alert_level === 'critical' : (c.warning === true && c.days_remaining != null && c.days_remaining <= 7),
    high:       (c) => c.alert_level ? c.alert_level === 'high'     : (c.warning === true && c.days_remaining != null && c.days_remaining > 7 && c.days_remaining <= 15),
    warning:    (c) => c.alert_level ? c.alert_level === 'warning' : (c.warning === true && c.status !== 'error'),
    error:      (c) => c.status === 'error',
    expiring7:  (c) => c.days_remaining != null && c.days_remaining >= 0 && c.days_remaining <= 7,
    expiring30: (c) => c.days_remaining != null && c.days_remaining >= 0 && c.days_remaining <= 30,
    expired:    (c) => c.days_remaining != null && c.days_remaining < 0,
    weak:       (c) => weakDomainSet.has(c.domain),
    certissue:  (c) => c.revocation_status === 'REVOKED' || c.chain_status === 'BROKEN' || c.chain_status === 'INCOMPLETE' || c.trust_status === 'UNTRUSTED' || c.deployment_status === 'INCOMPLETE' || c.deployment_status === 'MISMATCH',
    // Desteklenen TLS sürümleri (2026-12-24): TLS 1.0 ya da 1.1 açık (sunucu `tls_versions`; bilinmeyen eşleşmez)
    legacytls:  (c) => tlsLegacyOn(c),
  }
  const STAT_FILTER_LABEL = {
    total: t('stat.total'), valid: t('stat.valid'), critical: t('stat.critical'), high: t('stat.high'),
    warning: t('stat.warning'), error: t('stat.error'), expiring7: t('stat.expiring7'), expiring30: t('stat.expiring30'), expired: t('stat.expired'),
    weak: t('stat.weak'), certissue: t('stat.certIssue'), legacytls: t('tlsv.quick.filterLabel'),
  }

  function handleStatClick(key) {
    const next = statsFilter === key ? null : key
    setStatsFilter(next)
    handleTabChange('dashboard')
  }

  const STATUS_FILTER_FN = {
    all:     () => true,
    valid:   (c) => isValidCert(c),
    // valid ∪ warning ∪ error = hepsi: uyarı = hata olmayan ve geçerli olmayan (alert_level varsa onunla — UIM-18)
    warning: (c) => (c.alert_level ? c.alert_level !== 'error' && c.alert_level !== 'valid' : c.warning === true && c.status !== 'error'),
    error:   (c) => c.status === 'error',
  }
  const EXPIRY_FILTER_FN = {
    all:      () => true,
    expired:  (c) => c.days_remaining != null && c.days_remaining < 0,
    days7:    (c) => c.days_remaining != null && c.days_remaining >= 0 && c.days_remaining <= 7,
    days30:   (c) => c.days_remaining != null && c.days_remaining >= 0 && c.days_remaining <= 30,
    days90:   (c) => c.days_remaining != null && c.days_remaining >= 0 && c.days_remaining <= 90,
  }

  const statFn   = statsFilter ? STAT_FILTER_FN[statsFilter] : null
  // Pano kart kaynağı (2026-10-08): aktif + pasif. Aynı adın aktif kaydı varsa pasif ikizi gösterilmez (kart alan adıyla
  // anahtarlı). Seçenek listeleri (takım/grup/etiket/platform) ve toplam sayı TÜM kartlardan; süzgeç `activityFilter`.
  const pausedOnly = useMemo(() => {
    if (!pausedCerts.length) return []
    const act = new Set(certs.map((c) => c.domain))
    return pausedCerts.filter((p) => p?.domain && !act.has(p.domain))
  }, [certs, pausedCerts])
  const dashAll = useMemo(() => (pausedOnly.length ? [...certs, ...pausedOnly] : certs), [certs, pausedOnly])
  // Takımın sertifikası var mı — üçlü değer (true / false / null = bilinmiyor): false YALNIZ aktif ve pasif liste okundu ve
  // ikisi de boşsa. Başlangıç listesinin "card" maddesi ve açılış sayfası önerisi (D3) aynı değeri okur.
  const dashHasCerts = dashAll.length > 0 ? true : (lastUpdate != null && !certsFailed && pausedState === 'ok' ? false : null)
  const dashSource = activityFilter === 'active' ? certs : activityFilter === 'paused' ? pausedOnly : dashAll
  const statusFn = STATUS_FILTER_FN[statusFilter] ?? (() => true)
  const expiryFn = EXPIRY_FILTER_FN[expiryFilter] ?? (() => true)

  // Takım filtresi seçenekleri — cert listesinden türetilir (yeni endpoint yok).
  // MEMO ŞART: App saniyede bir yeniden render olabiliyor (inaktivite geri sayımı) ve "Şimdi Kontrol Et"
  // her sonuçta setCheckRun ile tüm ağacı tazeliyor; 1000 sertifikada Set+sort her seferde yeniden
  // koşuyordu. 8 monitör sayfasının hepsi bu bloğu zaten useMemo ile sarıyor, App sarmıyordu.
  const teamOptions = useMemo(() => {
    const names = new Set()
    let hasNone = false
    for (const c of dashAll) { if (c.team_name) names.add(c.team_name); else hasNone = true }
    const opts = [{ value: 'all', label: t('app.allTeams') }]
    ;[...names].sort((a, b) => a.localeCompare(b)).forEach((n) => opts.push({ value: n, label: n }))
    if (hasNone) opts.push({ value: '__none__', label: t('app.noTeam') })
    return opts
  }, [dashAll, t])
  const hasTeamOptions = teamOptions.some((o) => o.value !== 'all' && o.value !== '__none__')
  // Grup / etiket seçenekleri kart listesinden türer (envanter group_name/tags); "__none__" atanmamışları bulur.
  const groupOptions = useMemo(() => {
    const names = new Set(); let hasNone = false
    for (const c of dashAll) { if (c.group_name) names.add(c.group_name); else hasNone = true }
    const opts = [{ value: 'all', label: t('app.allGroups') }]
    ;[...names].sort((a, b) => a.localeCompare(b)).forEach((n) => opts.push({ value: n, label: n }))
    if (hasNone) opts.push({ value: '__none__', label: t('app.noGroup') })
    return opts
  }, [dashAll, t])
  const hasGroupOptions = groupOptions.length > 1
  const tagOptions = useMemo(() => {
    const names = tagNamesOf(dashAll)
    const opts = [{ value: 'all', label: t('mon.allTags') }]
    names.forEach((n) => opts.push({ value: n, label: n }))
    if (dashAll.some((c) => !(c.tags || '').trim())) opts.push({ value: '__none__', label: t('mon.noTags') })
    return opts
  }, [dashAll, t])
  const hasTagOptions = tagOptions.length > 1
  // "Filtreleri temizle" (2026-09-18): hepsini varsayılana döndürür — DashboardFilters çip satırında, çip varken görünür.
  const clearDashFilters = () => {
    setSearch(''); setSortOrder('default'); setStatusFilter('all'); setExpiryFilter('all')
    setTeamFilter('all'); setGroupFilter('all'); setTagFilter('all'); setStatsFilter(null); setPlatformFilter([])
    setActivityFilter('all')
  }
  // İzleme süzgeci seçenekleri — sayılarla (kullanıcı pasif kart olup olmadığını süzmeden görür)
  const activityOptions = useMemo(() => [
    { value: 'all', label: t('dash.flt.actAll', dashAll.length) },
    { value: 'active', label: t('dash.flt.actActive', certs.length) },
    { value: 'paused', label: t('dash.flt.actPaused', pausedOnly.length) },
  ], [dashAll.length, certs.length, pausedOnly.length, t])

  // Platform DIŞINDAKİ bütün süzgeçler (2026-09-25): platform seçeneklerinin sayıları buradan sayılır — her
  // seçenek "diğer süzgeçler + bu platform" ile kaç kart kalacağını söyler (faset sayısı; seçim sayıları kaydırmaz).
  // Süzgeçlerin istatistik kartı DIŞINDAKİ kısmı (etkinlik, durum, bitiş, takım, grup, etiket, arama). "Eski TLS açık (N)"
  // kısayolunun sayısı bu listeden (+ platform) sayılır — düğmedeki N, basınca görünen kart sayısıdır (2026-12-24).
  const nonStatFiltered = useMemo(() => dashSource.filter((c) => {
    if (!statusFn(c))              return false
    if (!expiryFn(c))              return false
    if (teamFilter !== 'all') {
      if (teamFilter === '__none__') { if (c.team_name) return false }
      else if (c.team_name !== teamFilter) return false
    }
    if (groupFilter !== 'all') {
      if (groupFilter === '__none__') { if (c.group_name) return false }
      else if (c.group_name !== groupFilter) return false
    }
    if (!matchesTag(c, tagFilter)) return false
    if (!search)                   return true
    if (matchesGroupOrTagText(c, search)) return true   // grup adı / etiket metni de aranır (2026-09-18)
    return matchesSearchText(search, [c.domain, c.issuer, c.subject])
  // Bağımlılıklar FİLTRE ANAHTARLARI: statusFn/expiryFn `?? (() => true)` ile her render'da YENİ
  // fonksiyon üretiyor; onları dep olarak vermek memo'yu tümüyle boşa çıkarırdı.
  }), [dashSource, statusFilter, expiryFilter, teamFilter, groupFilter, tagFilter, search])
  // İstatistik kartı süzgeci yalnız AKTİF kartları sayar (sayaçlar aktif envanterden) — pasif kart karışmaz. Süzgeç
  // yokken aynı dizi (kart listesinin kimliği değişmez). `weak` süzgeci zayıf alan adı kümesini okur.
  const preFiltered = useMemo(
    () => (statFn ? nonStatFiltered.filter((c) => !c.paused && statFn(c)) : nonStatFiltered),
    // eslint-disable-next-line react-hooks/exhaustive-deps -- statFn her render'da yeni; anahtarı statsFilter
    [nonStatFiltered, statsFilter, weakDomainSet])
  // "Eski TLS açık (N)" kısayolu: gösterilen kartlarla AYNI süzgeçler (istatistik kartı süzgeci hariç — kısayolun kendisi
  // o), yalnız AKTİF kartlar; alanı olmayan satır sayılmaz (okunamayan ayrı sayılır).
  const tlsLegacy = useMemo(
    () => legacyQuickState(nonStatFiltered.filter((c) => !c.paused && (platformFilter.length === 0 || matchesPlatform(c, platformFilter)))),
    [nonStatFiltered, platformFilter])
  const platformCounts = useMemo(() => countPlatforms(preFiltered), [preFiltered])
  const platformOptions = useMemo(() => buildPlatformOptions({
    catalog: platformCatalog, certs: dashAll, counts: platformCounts, selected: platformFilter, noneLabel: t('app.platformNone'),
  }), [platformCatalog, dashAll, platformCounts, platformFilter, t])
  // Katalog boş + hiçbir kartta platform yoksa süzgeç gizli (tek seçenek "Belirtilmemiş" olurdu); URL'den gelen seçim
  // varsa HER ZAMAN görünür — kaldırılabilsin.
  const showPlatformFilter = platformFilter.length > 0 || platformOptions.some((o) => o.value !== PLATFORM_NONE)
  // Genel Bakış'taki "SSL Checker" alanı artık DashboardFilters'ta (başlık satırının en sağı; telefonda araç çubuğunun sonu).
  // Tüm Sertifikalar BAŞLIĞINDAKİ SSL Checker (2026-09-27; metin alanın kendi durumunda — bkz. SslCheckerHeaderInput).
  const sslCheckerHeader = (
    <SslCheckerHeaderInput initialValue={newDomainRef.current} readInitial={readNewDomainText} onValueChange={setNewDomainText} onSubmit={submitNewDomain} busy={checkLoading} />
  )
  // "Şimdi Kontrol Et" — Tüm Sertifikalar başlığında ikincil düğme (Pano başlığıyla aynı görünüm); Envanter'e prop olarak geçer.
  const checkNowLabel = refreshing ? t('app.checkedOf', checkRun?.rows.length ?? 0, checkRun?.total ?? 0) : t('app.checkNow')
  // Pano boru hattının son halkası: platform (VEYA içinde) diğer süzgeçlerle VE. Sıralama/sayfalama/sayaçlar bunu izler.
  const filtered = useMemo(
    () => (platformFilter.length > 0 ? preFiltered.filter((c) => matchesPlatform(c, platformFilter)) : preFiltered),
    [preFiltered, platformFilter])

  function defaultPriority(c) {
    const al = c.alert_level
    const days = c.days_remaining
    const isError    = al ? al === 'error'    : c.status === 'error'
    const isExpired  = !isError && (al ? al === 'expired'  : (days != null && days < 0))
    const isCritical = !isError && !isExpired && (al ? al === 'critical' : (days != null && days <= 7))
    const isHigh     = !isError && !isExpired && !isCritical && (al ? al === 'high'     : (days != null && days <= 15))
    const isWarning  = !isError && !isExpired && !isCritical && !isHigh && (al ? al === 'warning'  : c.warning === true)
    if (isError)             return 0
    if (isExpired || isCritical) return 1
    if (isHigh)              return 2
    if (isWarning)           return 3
    return 4
  }

  const sorted = useMemo(() => [...filtered].sort((a, b) => {
    // Pasif (izlemesi durdurulmuş) kartlar her sıralamada SONDA — bayat bilgileri sorunlu aktif kartların önüne geçmez
    const pz = (a.paused ? 1 : 0) - (b.paused ? 1 : 0)
    if (pz !== 0) return pz
    if (sortOrder === 'asc')  return (a.days_remaining ?? 999999) - (b.days_remaining ?? 999999)
    if (sortOrder === 'desc') return (b.days_remaining ?? -1) - (a.days_remaining ?? -1)
    const pd = defaultPriority(a) - defaultPriority(b)
    if (pd !== 0) return pd
    return (a.days_remaining ?? 999999) - (b.days_remaining ?? 999999)
  }), [filtered, sortOrder])

  // Sayfalama standardı: "Tümü" seçeneği kaldırıldı (binlerce kart tek seferde render edilmesin; max 200/sayfa).
  // Sayfalama standardı (2026-09-26): süzgeç DEĞERİ değişince sayfa 1 (resetDeps; eskiden 12 ayrı elle `setPage(1)`),
  // `page`/`ps` adresi yalnız Genel Bakış sekmesindeyken okunur/yazılır (ps ön ayar listesine karşı doğrulanır).
  // UIM-25 (2026-10-22): sayfalama hook'u adresi YALNIZ bağlanırken okur ve App ilk çizimde `tab='dashboard'` ile başlar —
  // `?tab=alerthistory&page=5&ps=100` açılışında Pano sonradan 5. sayfada / 100'lük açılıyordu. Adres yalnız açılış sekmesi
  // Pano ise okunur; Pano'ya sonradan geçilince yalnız YAZILIR (o sırada adreste Pano'nun kendi paramı yok).
  const [dashUrlOk, setDashUrlOk] = useState(() => (initialTabFromUrl() ?? 'dashboard') === 'dashboard')
  useEffect(() => { if (!dashUrlOk && user && tab !== 'dashboard') setDashUrlOk(true) }, [dashUrlOk, user, tab])
  const dashPager = usePagination(sorted, {
    listKey: 'dashboard-certs', preset: 'page',
    resetDeps: [search, sortOrder, activityFilter, statusFilter, expiryFilter, teamFilter, groupFilter, tagFilter, statsFilter, platformFilter],
    url: tab === 'dashboard' && dashUrlOk ? DASH_PAGE_URL : null,
  })
  // Uyarılar sekmesinin sayfalaması artık pages/WarningsPage içinde (aynı listKey 'warnings-certs', URL wa_page/wa_ps).

  // Paylaşılabilir URL (dashboard): arama + sayfa. enabled guard ŞART — App her sekmede mount olduğundan
  // bu sync başka sekmedeki sayfanın q/page paramlarını ezerdi. Yazma yalnız q'ya (?domain= e-posta
  // linkleri okunmaya devam eder ama yeni linkler q üretir).
  useUrlQuerySync({
    q: search.trim() || null,
    [PLATFORM_URL_KEY]: serializePlatformParam(platformFilter),   // ?platform=IIS,__none__ (PAGE_STATE_PARAMS'ta)
  }, { enabled: tab === 'dashboard' })

  // KULLANICI KARARI (2026-08-06): marka logosu HER ZAMAN nötr yeşil ("ok") — navbar ve favicon
  // durumla renk değiştirmez; filo sağlığı rozet/sayaçlarda ve e-posta varyantlarında anlatılır.
  // Durum-duyarlı görünüm istenirse: deriveGlobalStatus(stats, networkStatus?.alarm) buraya bağlanır
  // (utils/brandStatus.js + hook hazır bekliyor). Hook erken-return'lerin ÜSTÜNDE kalmalı.
  useStatusFavicon('ok')
  // Sayfa başlığı + meta açıklaması (2026-10-08): her sekme, giriş/oturum ekranları ve "Sayfa bulunamadı" paneli kendi
  // "<Sayfa> · SiteMonitor" başlığını ve tek cümlelik açıklamasını taşır; dil değişince tazelenir. Hook erken-return'lerden ÖNCE.
  // Rolüne kapalı sekme (Ayarlar: ADMIN değil; SQL Playground: global admin değil) eskiden boş sayfaydı → "Erişim yok" paneli.
  const restrictedTab = (tab === 'settings' && systemRole !== 'ADMIN') || (tab === 'sqlplayground' && !globalAdmin)
    || (tab === 'executive' && !(systemRole === 'ADMIN' || systemRole === 'AUDIT'))
    || (tab === 'yearreview' && systemRole !== 'ADMIN')
  usePageMeta(appMetaKey({
    authChecked, user, mustChangePwd, tab, validTabs: VALID_TABS, restricted: restrictedTab,
    accountInactive: accountInactiveNotice, maintenance: maintNotice, sessionExpired: sessionExpiredNotice,
    imagesPanel: !!imagesPanelReport,
    routineImagesPanel: !!routinePanel,
  }))

  // Açık sertifika penceresinin CANLI satırı (UIM-17): liste her kontrol / tazelemede yenilenir; pencere açılış anının
  // `alert_level`'ında kalmasın. Önizlemede (envanterde yok) satır yok → açılış değeri.
  const liveModalRow = modalCert && !modalCert._preview
    ? (certs.find((c) => c.domain === modalCert.domain) ?? pausedCerts.find((c) => c.domain === modalCert.domain) ?? null)
    : null
  // İlk sertifika listesi okunamadı (UIM-4): Pano ve İstatistik aynı bloğu çizer; Yeniden dene tam dalgayı yeniden ister
  const retryCerts = () => { setCertsFailed(false); loadData() }
  const certsFailedBlock = (
    <div data-slot="dash-certs-failed">
      <StatusBlock tone="danger" icon={AlertOctagon} role="alert"
        title={t('app.certsLoadFailed')} description={t('app.certsLoadFailedHint')}
        actions={(
          <Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={retryCerts}>
            <RefreshCw aria-hidden="true" />{t('app.certsRetry')}
          </Button>
        )} />
    </div>
  )

  if (!authChecked) {
    return (
      <div className="loading" style={{ marginTop: 80, textAlign: 'center' }}>
        <BrandLogo status="muted" size={64} style={{ marginBottom: 12 }} />
        <div>{t('app.loading')}</div>
      </div>
    )
  }
  // Login ekranında da duyuru görünür (public /api/branding) — orada sol menü yok, tam genişlik doğru.
  if (!user) return (<><AnnouncementBanner /><Login onLogin={handleLogin}
    sessionExpired={sessionExpiredNotice && !accountInactiveNotice && !maintNotice && !prefixNotice} accountInactive={accountInactiveNotice}
    maintenanceEnded={maintNotice && !accountInactiveNotice} usernamePrefixDenied={prefixNotice && !accountInactiveNotice}
    idleRemembered={idleRemembered && !sessionExpiredNotice && !accountInactiveNotice && !maintNotice && !prefixNotice} /></>)
  if (mustChangePwd) {
    // User was auto-reset by an admin — block all of the app until they
    // pick a new password. PasswordChangeModal in forced-change mode hides
    // the cancel button and ignores overlay clicks.
    return (
      <>
        <PasswordChangeModal
          mode="forced-change"
          targetUser={{ id: null, username: user }}
          onClose={() => {}}
          onSuccess={() => setMustChangePwd(false)}
        />
        <AccountInactiveDialog open={inactiveDialogOpen} onExpire={finishInactiveLogout} />
        <AccountInactiveDialog variant="prefix" open={!!prefixDialog && !inactiveDialogOpen} prefixes={prefixDialog?.prefixes} onExpire={finishPrefixLogout} />
        <SystemMaintenanceLayer stripsHidden block={maint.block} offset={maint.offset} globalAdmin={globalAdmin}
          ended={maintEnded} onExpire={finishMaintenanceLogout} />
      </>
    )
  }

  // Oturum zaman aşımı şeridi (eski .inactivity-warning) — Tailwind + shadcn Button; telefonda sarar. Ana kabuk ve Görsel
  // paneli aynı şeridi çizer.
  const inactivityStrip = inactivityWarning ? (
    <div data-slot="inactivity-warning" ref={inactivityRef}
      className="fixed inset-x-0 top-0 z-(--z-critical) flex flex-wrap items-center justify-center gap-3 bg-linear-to-r from-[#e65c00] to-[#f9d423] px-4 py-3 text-[#1a1a1a] shadow-lg animate-in slide-in-from-top motion-reduce:animate-none sm:gap-5 sm:px-6 sm:py-3.5">
      <InactivityCountdownText deadline={warnDeadline} className="text-[.95em] [&_strong]:text-[1.1em] [&_strong]:tabular-nums"
        format={(sec) => t('app.inactivityWarn', `<strong>${sec}</strong>`)} />
      <Button type="button" size="sm" className="bg-[#1a1a1a] px-5 font-bold text-white hover:bg-zinc-800"
        onClick={() => setInactivityWarning(false)}>{t('app.stayLoggedIn')}</Button>
    </div>
  ) : null

  // GÖRSEL PANELİ (2026-10-18): ayrı pencerede raporun yalnız görsel yuvaları — kenar çubuğu, gezinme ve pano verisi yok.
  // Oturum kuralları (hareketsizlik, pasif hesap, bakım, 401) ana kabukla aynı yoldan işler.
  if (panelMode) {
    return (
      <>
        <AccountInactiveDialog open={inactiveDialogOpen} onExpire={finishInactiveLogout} />
        <AccountInactiveDialog variant="prefix" open={!!prefixDialog && !inactiveDialogOpen} prefixes={prefixDialog?.prefixes} onExpire={finishPrefixLogout} />
        {inactivityStrip}
        <SystemMaintenanceLayer block={maint.block} offset={maint.offset} globalAdmin={globalAdmin} ended={maintEnded}
          onExpire={finishMaintenanceLogout} onChanged={refreshMaintenance}
          style={inactivityH ? { marginTop: inactivityH } : undefined} />
        <Suspense fallback={<LoadingBlock label={t('app.loading')} />}>
          {imagesPanelReport
            ? <ImagesPanelPage reportId={imagesPanelReport} />
            : <RoutineImagesPanelPage teamId={routinePanel.teamId} day={routinePanel.day} />}
        </Suspense>
      </>
    )
  }

  return (
    <PermissionsProvider user={user}>
      <AlarmsPermissionProbe onChange={setDashAlarmsPerm} />
      <ChannelReportsScopeProbe onChange={setChReportsVisible} />
      <PermissionViewProbe resource="year_review.read" onChange={setYearReviewReadable} />
    <UserDirectoryProvider>
    <TeamDirectoryProvider>
    <TourProvider ctx={tourCtx} tourState={tourState} onPersist={persistTour}>
    <UserPrefsContext.Provider value={prefsCtl}>
    <SidebarProvider open={sidebarOpen} onOpenChange={onSidebarOpenChange} className="app-layout">
      {/* "İçeriğe geç" (D3, öneri 14): kabuğun ilk odaklanabilir öğesi — Tab ile görünür, <main>'e odak */}
      <SkipToContent />

      {/* Pasif hesap (2026-10-02): bloklayan, kapatılamaz pencere — geri sayım bitince giriş sayfasına */}
      <AccountInactiveDialog open={inactiveDialogOpen} onExpire={finishInactiveLogout} />
      {/* Kullanıcı adı ön eki (2026-10-21): aynı kalıp — hesap kurala uymuyor, geri sayım bitince giriş sayfasına */}
      <AccountInactiveDialog variant="prefix" open={!!prefixDialog && !inactiveDialogOpen} prefixes={prefixDialog?.prefixes} onExpire={finishPrefixLogout} />

      {inactivityStrip}

      <Nav activeTab={tab} onTabChange={navTabChange} username={user} teamName={teamName} myTeams={myTeams} systemRole={systemRole}
        globalAdmin={globalAdmin} loginInfo={loginInfo} profile={profile} weeklyReportsVisible={weeklyReportsVisible}
        onLogout={navLogout} onChangePassword={openSelfPwd} />

      {selfPwdModalOpen && user && (
        <PasswordChangeModal
          mode="self-change"
          targetUser={{ id: null, username: user }}
          onClose={() => setSelfPwdModalOpen(false)}
        />
      )}

      {/* bg-transparent: sayfa zemini .app-layout'tan (--bg); kartlar beyaz kalsın */}
      <SidebarInset id={MAIN_CONTENT_ID} className="app-main bg-transparent focus:outline-none">
        {/* Mobil (<768px): kenar çubuğu çekmece (Sheet) olur — menü düğmesi + marka + bildirimler burada */}
        <MobileTopBar onTabChange={handleTabChange} username={user} />
        {/* Bağlama duyarlı yardım (2026-09-12, #24): sağ altta "?", o sayfanın kılavuz bölümü yan panelde */}
        <HelpDrawer tab={tab} />
        <TourPageChip tab={tab} />
        {/* Sistem Bakım Modu (2026-10-02): duyuru / uyarı / admin şeridi + son 60 sn penceresi. Akış içinde; hareketsizlik
            şeridi (sabit) görünürken onun altına iner. */}
        <SystemMaintenanceLayer block={maint.block} offset={maint.offset} globalAdmin={globalAdmin} ended={maintEnded}
          onExpire={finishMaintenanceLogout} onChanged={refreshMaintenance}
          onOpenSettings={globalAdmin ? () => handleTabChange('settings', { sec: 'sysmaint' }) : undefined}
          style={inactivityH ? { marginTop: inactivityH } : undefined} />
        <AnnouncementBanner heroOnMount />
        {/* Tema önizlemesi (2026-10-05, Ayarlar → Görünüm → Temalar): yalnız bu sekmede, kaydedilmemiş — her sayfada görünür
            "önizlemeyi bitir" şeridi (yapışkan) */}
        <ThemePreviewBar />
        {/* Yalnız şüpheli durumda (önceki girişten bu yana başarısız deneme varsa) görünür. */}
        <LastLoginNotice info={loginInfo} />
        {/* D1: oturum düşmeden önceki sayfaya tek tık dönüş — kendiliğinden yönlendirme yok */}
        <ResumeStrip target={resumeOffer} onDone={() => setResumeOffer(null)} />
        {/* Giriş sonrası eksikler penceresi (2026-11-15): profil + kendi takımlarının veri kalitesi; menüden de açılır */}
        <GapsPrompt username={user} myTeamIds={myTeamIds} manageTeamIds={manageTeamIds} globalAdmin={globalAdmin}
          prefsSettled={prefsCtl.status === 'ready' || prefsCtl.status === 'failed'} />
        <div className="app-body focus:outline-none">

          {/* Genel Bakış: sayfa başlığı + eylem çubuğu (ui/PageHeader, 2026-09-27 kullanıcı isteği). "Şimdi Kontrol Et"
              ve "Domain Ekle" başlıksız bir kontrol satırında yüzüyordu; artık başlığın sağında, her sayfadaki
              yerinde: Yenile · Şimdi Kontrol Et (ikincil, ilerleme düğmenin üstünde) · Domain Ekle (BİRİNCİL, en sağda).
              Meta çipleri: sertifika sayısı + son güncelleme — kullanıcı "veri ne kadar taze" sorusunu başlıkta görür. */}
          {tab === 'dashboard' && (
            <PageHeader icon={LayoutDashboard} title={t('app.dashTitle')} description={t('app.dashDesc')}
              meta={dashAlarms.active ? null : (
                <>
                  <Badge variant="secondary" data-slot="dash-cert-count">
                    {/* Pasif kart varsa ayrı sayılır (2026-10-08); yoksa bugünkü metin */}
                    {pausedOnly.length > 0 ? t('app.certCountWithPaused', certs.length, pausedOnly.length) : t('app.certCount', certs.length)}
                  </Badge>
                  <span data-slot="dash-last-update">
                    {t('app.lastUpdate')} {lastUpdate ? formatDate(lastUpdate) : t('app.neverUpdated')}
                  </span>
                </>
              )}
              actions={dashAlarms.active ? null : (
                <>
                  <Button type="button" variant="outline" onClick={loadData} disabled={refreshing}
                    title={t('app.refresh')} aria-label={t('app.refresh')}>
                    <RefreshCw aria-hidden="true" /><span className="hidden md:inline">{t('app.refresh')}</span>
                  </Button>
                  <Button type="button" variant={canAddInventory ? 'secondary' : 'default'} data-tour="check-now"
                    onClick={() => setTeamPickerOpen(true)} disabled={refreshing}
                    title={t('app.checkNowTip')} aria-busy={refreshing || undefined}>
                    {refreshing
                      ? <><Spinner decorative inline /><span className="tabular-nums">{t('app.checkedOf', checkRun?.rows.length ?? 0, checkRun?.total ?? 0)}</span></>
                      : <><PlayCircle aria-hidden="true" />{t('app.checkNow')}</>}
                  </Button>
                  {canAddInventory && (
                    // Bölünmüş düğme (2026-10-06): ana düğme bugünkü "Domain Ekle" (envanter formu); ok menüsünde AYRI seçenek
                    // "Dosyadan sertifika ekle" → Manuel Sertifikalar sayfası, yükleme sihirbazı açık.
                    <AddCertSplitButton slot="dash-add-domain"
                      onAddDomain={() => { setPendingAddDomain(true); handleTabChange('domains') }}
                      onAddFromFile={() => handleTabChange('manualcerts', { mc_upload: '1' })} />
                  )}
                </>
              )}>
              <MonitorViewSwitch view={dashAlarms} monitorsLabel={t('mal.switch.certs')} />
            </PageHeader>
          )}
          {/* Tüm Sertifikalar / Domain Envanteri: eski üst kontrol satırı (.controls — Şimdi Kontrol Et + SSL Checker) kalktı
              (2026-09-27, iki başlık üst üste). Şimdi Kontrol Et her iki sayfanın kendi PageHeader'ında; SSL Checker Tüm
              Sertifikalar başlığında (sslCheckerHeader), Envanter'de "Domain ekle" ile aynı işi gördüğü için yok. */}

          {networkStatus?.alarm && !networkBannerDismissed && (
            // Ağ kesintisi uyarısı — ui/AlertBanner (shadcn Alert); eski .network-outage-banner'ın sol şeridi YOK.
            <AlertBanner tone="danger" role="alert" icon={AlertOctagon} className="mb-4"
              title={t('app.networkOutageTitle')}
              onDismiss={() => setNetworkBannerDismissed(true)} dismissLabel={t('app.dismiss')}>
              {t('app.networkOutageDesc',
                networkStatus.detected_at ? formatDate(networkStatus.detected_at) : '—')}
            </AlertBanner>
          )}

          {/* 7/24 kapsam şeridi (2026-09-27): kapsamdaki aktif izlemelerden 7/24 izleme ekibine GİTMEYENLER varsa sakin uyarı +
              "İncele" → 7/24 Kapsamı. Pano damgasıyla (lastUpdate) tazelenir — kendi yoklaması yok; oturumluk kapatılabilir. */}
          {tab === 'dashboard' && !dashAlarms.active && <NocCoverageBanner globalAdmin={globalAdmin} refreshKey={lastUpdate} />}

          {tab === 'dashboard' && !dashAlarms.active && (
            <div className="stats-section" data-tour="dash-stats">
              {/* shadcn Collapsible (ui/CollapsibleSection) — eski el yapımı div.stats-collapse-bar[role=button] */}
              <CollapsibleSection open={statsVisible} onOpenChange={setStatsVisible}
                icon={BarChart3} label={t('app.statistics')} hint={t('app.expandStats')} summary={dashStatsChips}
                toggleLabel={statsVisible ? t('app.collapseStats') : t('app.expandStats')}
                triggerClassName="mb-2" contentClassName="pt-1">
                <StatsPanel stats={stats} visible={statsVisible}
                  onStatClick={handleStatClick} activeFilter={statsFilter}
                  weakStats={weakAlgStats} issuerStats={issuerStats}
                  certIssueStats={certIssueStats}
                  onCaClick={() => setCaModal(true)} />
                {/* "Son 7 günde ne değişti" (2026-09-12, #7): anlık sayaçların altında tek satır hareket özeti */}
                <RecentChangesLine />
              </CollapsibleSection>
              {/* "Sizin için — bugün" (2026-09-12, #3): İstatistikler'in hemen altında ve onunla AYNI hizada — kart
                  kabının (.content, 24 px iç boşluk) DIŞINDA (2026-09-27, kullanıcı: "istatistiklerle simetrik değil"). */}
              <div data-slot="today-section">
                <TodayPanel onOpenDomain={(d) => setModalCert(certs.find(c => c.domain === d) ?? { domain: d })} />
              </div>
            </div>
          )}

          <div className="content">
           {/* Anahtar sekme + görünüm sayacı: kayıtlı görünüm uygulanınca sayfa yeniden bağlanır ve URL'den okur (öneri 23) */}
           <ErrorBoundary key={viewNonce ? `${tab}#${viewNonce}` : tab} onReload={() => setTab(tab)}>
            <Suspense fallback={<LoadingBlock label={t('tbl.loading')} fullWidth />}>
            {tab === 'dashboard' && dashAlarms.active && <MonitorPageBody view={dashAlarms} />}
            {tab === 'dashboard' && !dashAlarms.active && (
              <div className="tab-content active">
                {/* "Sizin için — bugün" paneli artık yukarıda, İstatistikler'in altında (stats-section içinde). */}
                {/* Başlangıç listesi (ürün turu, 2026-09-13): yeni kullanıcıya ilk adımlar; biter ya da kapatılırsa kaybolur.
                    H paketi (2026-11-26): yapamayacağı madde gösterilmez — rapor modülü kapalıysa "report", sertifikası
                    olmadığı KESİNSE "card" — aktif VE pasif liste okunduktan sonra (biri yüklenmeden / okunamadıysa
                    bilinmiyor → gösterilir; yalnız pasif kartı olan takımda da gösterilir — inceleme bulgusu 8). */}
                {/* Tek seferlik açılış sayfası önerisi (D3 2026-12-03, öneri 9): sertifika KESİN 0 ve izleme > 0 iken
                    "İzleme Panosu'nu / Kişisel Panom'u açılış sayfası yap" — onaysız açılış değişmez, yanıt kalıcı */}
                <LandingSuggestCard hasCertificates={dashHasCerts} prefs={prefsCtl} options={landingIds} />
                <OnboardingChecklist weeklyReportsVisible={weeklyReportsVisible} hasCertificates={dashHasCerts} />
                {/* Kart listesinin araç çubuğu (2026-09-28 yeniden tasarım): başlık + sonuç sayısı + SSL Checker, kart görünümü
                    (ortak ui/CardDensityToggle — kapı cardDensityStandard App.jsx'i okur), arama, süzgeç hapları (telefonda
                    "Süzgeçler (N)" alt Sheet'i), etkin süzgeç çipleri. Durum ve anlam BURADA kalır (boru hattı, URL q/platform,
                    sayfalama sıfırlama); bileşen yalnız değer + ayarlayıcı alır. */}
                <DashboardFilters
                  values={{ search, sort: sortOrder, activity: activityFilter, status: statusFilter, expiry: expiryFilter, team: teamFilter, group: groupFilter, tag: tagFilter, platform: platformFilter }}
                  setters={{ search: setSearch, sort: setSortOrder, activity: setActivityFilter, status: setStatusFilter, expiry: setExpiryFilter, team: setTeamFilter, group: setGroupFilter, tag: setTagFilter, platform: setPlatformFilter }}
                  options={{ activity: activityOptions, team: hasTeamOptions ? teamOptions : null, group: hasGroupOptions ? groupOptions : null, tag: hasTagOptions ? tagOptions : null, platform: showPlatformFilter ? platformOptions : null }}
                  onClearAll={clearDashFilters} shown={sorted.length} total={dashAll.length}
                  densityToggle={<CardDensityToggle value={cardMode} onChange={(v) => { if (v !== cardMode) toggleCardMode() }} tip={t('ccx.modeTip')} hideLabelsOnPhone />}
                  sslChecker={{ initialValue: newDomainRef.current, readInitial: readNewDomainText, onValueChange: setNewDomainText, onSubmit: submitNewDomain, busy: checkLoading }} />
                {/* "Eski TLS açık (N)" (2026-12-24): basınca kartlar TLS 1.0 / 1.1 açık olanlara süzülür, tekrar basınca
                    kalkar (istatistik süzgeci `legacytls`). Sayı 0 ama ölçülmemiş kart varsa nötr not — "sorun yok" denmez. */}
                <TlsLegacyChip className="mb-4" count={tlsLegacy.count} unknown={tlsLegacy.unknown} unreadable={tlsLegacy.unreadable}
                  active={statsFilter === 'legacytls'}
                  onToggle={() => setStatsFilter((s) => (s === 'legacytls' ? null : 'legacytls'))} />
                {/* İstatistik kartı süzgeci şeridi (davranış aynı; eskiden .dashboard-header içindeydi) */}
                {statsFilter && (
                  <div className="stats-filter-bar mb-4">
                    <span>
                      {t('app.filterPrefix')} <strong>{STAT_FILTER_LABEL[statsFilter]}</strong>
                      {t('app.filterCerts', filtered.length)}
                    </span>
                    <Button type="button" variant="outline" size="xs"
                      className="shrink-0 border-primary/50 font-semibold text-primary hover:bg-primary hover:text-primary-foreground max-md:h-10 pointer-coarse:h-10"
                      onClick={() => {
                        setStatsFilter(null)
                        setStatusFilter('all')
                        setExpiryFilter('all')
                        setGroupFilter('all')
                        setTagFilter('all')
                        setPlatformFilter([])
                        setSearch('')
                        setSortOrder('default')
                      }}
                    >
                      {t('app.clearFilter')}
                    </Button>
                  </div>
                )}
                {/* İlk liste okunamadı ama pasif kartlar var (UIM-4): aktif kartların yokluğu "hepsi pasif" diye okunmasın */}
                {certsFailed && lastUpdate == null && sorted.length > 0 && (
                  <div data-slot="dash-certs-failed-banner">
                    <AlertBanner tone="danger" role="alert" className="mb-4" title={t('app.certsLoadFailed')}
                      actions={<Button type="button" variant="outline" size="sm" className="pointer-coarse:h-10" onClick={retryCerts}><RefreshCw aria-hidden="true" />{t('app.certsRetry')}</Button>}>
                      {t('app.certsLoadFailedHint')}
                    </AlertBanner>
                  </div>
                )}
                {sorted.length === 0 && lastUpdate == null && certsFailed ? (
                  /* İlk sertifika listesi okunamadı (UIM-4, 2026-10-22): eskiden "yükleniyor" sonsuza dek dönüyordu — hata + Yeniden dene */
                  certsFailedBlock
                ) : sorted.length === 0 && lastUpdate == null ? (
                  /* İlk veri gelene kadar "Sertifika bulunamadı" DEĞİL yükleniyor (kullanıcı bildirimi 2026-09-21, QA ISSUE-006):
                     certs [] ile başlar, getCertificates yanıtı gecikince boş durum sahte "sertifika yok" algısı veriyordu.
                     lastUpdate yalnız ilk başarılı yanıtta dolar — tur kapısındaki "veri geldi" sinyaliyle aynı. */
                  <StatusBlock tone="neutral" icon={Loader2} loading title={t('app.loadingCerts')} role="status" />
                ) : sorted.length === 0 && dashHasCerts === false && !statsFilter ? (
                  /* Hiç sertifika yok (D3, öneri 9): eylemli boş durum — ekle / dosyadan ekle (yazabilene), İzleme Panosu, kılavuz.
                     Yalnız aktif VE pasif liste okunup ikisi de boşsa (dashHasCerts === false); pasif liste okunamadıysa düz blok. */
                  <CertDashboardEmpty canAdd={canAddInventory}
                    onAddDomain={() => { setPendingAddDomain(true); handleTabChange('domains') }}
                    onAddFromFile={() => handleTabChange('manualcerts', { mc_upload: '1' })}
                    canOpenMonitoring={landingIds.includes('monitoring')} />
                ) : sorted.length === 0 ? (
                  <StatusBlock tone="neutral" icon={Inbox} title={statsFilter ? t('app.noFilterCerts', STAT_FILTER_LABEL[statsFilter]) : t('app.noCerts')} description={dashAll.length > 0 ? t('empty.hintFilter') : t('empty.hintCerts')} />
                ) : (
                  <>
                    {/* Sertifika kart ızgarası: en küçük kart 340 px (2026-09-24), dar kapta tek sütun (mobil-önce) */}
                    <div data-slot="cert-grid" className="grid grid-cols-[repeat(auto-fill,minmax(min(340px,100%),1fr))] gap-3.5 sm:gap-5">
                      {dashPager.pageItems.map((cert, ci) => (
                        <CertificateCard key={cert.domain} cert={cert} onClick={openCertModal} tourId={ci === 0 ? 'first-card' : undefined}
                          extra={cardMode === 'rich' ? cardExtras[cert.domain] : undefined}
                          warming={warmingDomains.has(cert.domain)} extrasPending={cardMode === 'rich' && warmingDomains.has(cert.domain)}
                          // "Şu an" şeridi kartın içinde ek satırından türer (memo: her çizimde yeni nesne kartı yeniden çizdirirdi)
                          liveRow={cardExtras[cert.domain]}
                          // Onayla / Planla sunucunun kapısıyla (UIM-10/11): onay = envanter düzenleme; plan = yönetim kapsamı
                          onOpenHealth={openCertHealth} onConfirmRenewal={cert.paused || !canEditCert(cert) ? undefined : confirmCardRenewal}
                          onPlanRenewal={cert.paused || !canPlanCert(cert) ? undefined : planCardRenewal} confirming={confirmingDomain === cert.domain}
                          onOpenShared={setSharedCert}
                          hasSilentAlert={silentAlertDomains.has(cert.domain)}
                          hasMailFailure={mailFailureDomains.has(cert.domain)}
                          onMailFailureClick={mailFailureHandlerFor(cert.domain)}
                          isWeak={weakAlgStats != null ? weakDomainSet.has(cert.domain) : undefined}
                          {...cardActions(cert)} />
                      ))}
                    </div>
                    <PaginationBar {...dashPager} />
                  </>
                )}
              </div>
            )}

            {tab === 'stats' && (
              <div className="tab-content active">
                <PageHeader icon={TAB_META.stats.Icon} title={t('app.statsTitle')} description={t('app.statsDesc')} />
                {/* İlk liste okunamadı (UIM-4): "yükleniyor" ya da sahte "sertifika yok" yerine hata + Yeniden dene */}
                {certsFailed && lastUpdate == null ? certsFailedBlock : (
                  <StatsView certs={certs} teamStats={teamStats} teamStatsStatus={teamStats ? 'ok' : teamStatsStatus}
                    onRowClick={(d) => setModalCert(certs.find(c => c.domain === d) ?? null)}
                    canAddDomain={systemRole === 'ADMIN' || systemRole === 'TEAM_ADMIN'} loading={lastUpdate == null && !certsFailed}
                    onAddDomain={() => { setPendingAddDomain(true); handleTabChange('domains') }}
                    // 2026-11-13: son güncelleme + Yenile (App'in veri dalgası) ve satır eylemleri — Pano kartıyla AYNI kapılar
                    lastUpdate={lastUpdate} onRefresh={loadData}
                    cardActions={cardActions} canPlan={canPlanCert} onPlanRenewal={planCardRenewal} cardExtras={cardExtras} />
                )}
              </div>
            )}

            {/* Dikkat Gerektiren Sertifikalar — pages/WarningsPage (2026-09-27 shadcn + mobil web yeniden tasarımı). Veri
                (uyarılar + ağ kesinti geçmişi) sayfada yüklenir; App kart eylemlerini, pencereleri ve "Şimdi Kontrol Et"
                akışını prop'la verir. refreshKey = son güncelleme: 5 dk döngüsü / kontrol bitince liste de tazelenir. */}
            {tab === 'warnings' && (
              <div className="tab-content active">
                <WarningsPage certs={certs} refreshKey={lastUpdate} cardExtras={cardExtras}
                  silentAlertDomains={silentAlertDomains} mailFailureDomains={mailFailureDomains}
                  weakDomains={weakAlgStats != null ? weakDomainSet : null}
                  // Pano listesinde henüz olmayan alan (veri gelmeden) → pencere alan adıyla açılır, sessizce düşmez
                  onOpenCert={(d) => (certs.some((c) => c.domain === d) ? openCertModal(d) : setModalCert({ domain: d }))}
                  onOpenHealth={openCertHealth} onPlanRenewal={planCardRenewal} canPlan={canPlanCert} cardActions={cardActions}
                  // 'health' sekmesi: preFilterDomain/openSmtpModalOnLoad'ı SystemHealth tüketir (2026-08-19 düzeltmesi)
                  onMailFailure={(d) => { handleTabChange('health'); setSmtpPreFilterDomain(d); setOpenSmtpModalOnLoad(true) }}
                  onCheckAll={() => setTeamPickerOpen(true)} checkingAll={refreshing}
                  checkProgress={refreshing ? t('app.checkedOf', checkRun?.rows.length ?? 0, checkRun?.total ?? 0) : null} />
              </div>
            )}

            {tab === 'all' && (
              <div className="tab-content active">
                {/* Başlık + eylemler (2026-09-27): Şimdi Kontrol Et (ikincil) · SSL Checker (alan + yeşil düğme, en sağda) —
                    eskiden sayfanın üstündeki ayrı .controls satırındaydı. Telefonda eylemler başlığın altında tam genişlik. */}
                <PageHeader icon={TAB_META.all.Icon} title={t('app.allTitle')} description={t('app.allDesc')}
                  actions={(
                    <>
                      <Button type="button" variant="secondary" data-tour="check-now" className="h-10 sm:h-9 pointer-coarse:h-10"
                        onClick={() => setTeamPickerOpen(true)} disabled={refreshing}
                        title={t('app.checkNowTip')} aria-busy={refreshing || undefined}>
                        {refreshing ? <Spinner decorative inline /> : <PlayCircle aria-hidden="true" />}
                        <span className="tabular-nums">{checkNowLabel}</span>
                      </Button>
                      {sslCheckerHeader}
                    </>
                  )} />
                {/* refreshKey=lastUpdate: App'in 5 dk yenilemesi ve "Şimdi Kontrol Et" tabloya sessiz tazeleme olarak düşer (2026-09-13) */}
                <CertificatesTable
                  onRowClick={(d, tab) => { const c = findCertRow(d) ?? { domain: d }; setModalCert(tab ? { ...c, _tab: tab } : c) }}
                  refreshKey={lastUpdate}
                  onCheckNow={runSingleCheck} checkingDomain={refreshing ? '*' : checkingDomain}
                  // Düzenle satırın `can_manage`'ına göre (UIM-43): USER üyesi de kendi takımının kaydını düzenler
                  onEdit={canAddInventory ? (d) => setInvForm({ domain: d, mode: 'edit' }) : undefined}
                  canManage={canManageInventory} globalAdmin={globalAdmin} onRefresh={loadData}
                  // Başka takımın satırı (org geneli görünürlük, 2026-09-26): Pano listesinde yok → pencere satırla, salt okunur açılır
                  onOpenReadOnly={(row, tab) => setModalCert({ ...row, _readOnly: true, ...(tab ? { _tab: tab } : {}) })} />
              </div>
            )}

            {tab === 'renewal' && (
              <div className="tab-content active">
                {/* Açıklama + Yenile/Dışa aktar RenewalAdvice'ın kendi üst satırında — burada yalnız başlık */}
                <PageHeader icon={TAB_META.renewal.Icon} title={t('app.renewalTitle')} />
                <RenewalAdvice onSelectDomain={(d) => setModalCert(certs.find(c => c.domain === d) ?? { domain: d })} canPlanRow={canPlanCert} />
              </div>
            )}

            {tab === 'renewal-guide' && (
              <div className="tab-content active">
                <CertRenewalGuide isAdmin={systemRole === 'ADMIN'} />
              </div>
            )}

            {tab === 'activity' && (
              <div className="tab-content active">
                <PageHeader icon={TAB_META.activity.Icon} title={t('app.activityTitle')} description={t('app.activityDesc')} />
                <ActivityLog refreshTrigger={activityRefreshKey} />
              </div>
            )}

            {tab === 'myactivity' && (
              <div className="tab-content active">
                {/* Amaç cümlesi + Cihazlarım/Parola eylemleri MyAuditLog'un kendi üst satırında — burada yalnız başlık */}
                <PageHeader icon={TAB_META.myactivity.Icon} title={t('app.myAuditTitle')} />
                <MyAuditLog loginInfo={loginInfo} onChangePassword={() => setSelfPwdModalOpen(true)}
                  pushOptOut={pushOptOut}
                  onPushOptOutChange={async (v) => {
                    // İyimser güncelleme YOK: sunucu onayı gelmeden işaret değişmez — başarısız
                    // yazmada kullanıcı "kapattım" sanıp push almaya devam ederdi (tersi de kötü).
                    const res = await api.me.setPushOptOut(v)
                    if (res?.success) setPushOptOut(!!res.push_opt_out)
                  }}
                  pushQuiet={pushQuiet}
                  onPushQuietSave={async (body) => {
                    // Sunucu onayıyla güncellenir (iyimser değil); kart sonucu tost olarak bildirir.
                    const res = await api.me.setPushQuietHours(body)
                    if (res?.success) setPushQuiet(res.push_quiet ?? null)
                    return res
                  }}
                  // Açılış sekmesi (öneri 23): yalnız açabildiği sekmeler (Pano varsayılan seçenek, listede yok)
                  landingOptions={landingTabOptions({ systemRole, globalAdmin, weeklyReportsVisible, channelReportsVisible: chReportsVisible, yearReviewReadable }).filter((o) => VALID_TABS.has(o.id))} />
              </div>
            )}

            {tab === 'alerthistory' && (
              <div className="tab-content active">
                {/* Başlık AlertHistory'nin kendi ui/PageHeader'ında (2026-09-27) — burada ikinci bir <h2> çift başlık çizerdi */}
                {/* globalViewer + myTeamIds: 7/24 operatörü başka takımın uyarısını görür ama sahiplenemez/çözemez (sunucu 403) */}
                <AlertHistory urlSync globalViewer={globalViewer} myTeamIds={myTeamIds} primaryTeamId={teamId} />
              </div>
            )}

            {tab === 'incidents' && (
              <div className="tab-content active">
                <IncidentsPage systemRole={systemRole} teamId={teamId} teamName={teamName} />
              </div>
            )}

            {/* 7/24 Kapsamı (2026-09-27): hangi izlemeler gece kesintisinde 7/24 izleme ekibine gitmiyor, neden; tek tık aç,
                takım arama listesi. Görüş kapsamı sunucuda (viewTeamIds); refreshKey = Pano damgası (5 dk döngüsü). */}
            {tab === 'noc' && (
              <div className="tab-content active">
                <NocPage nocOperator={noc.operator} nocCanWrite={noc.canWrite} globalViewer={globalViewer}
                  systemRole={systemRole} globalAdmin={globalAdmin} myTeamIds={myTeamIds} myTeams={myTeams}
                  userId={profile?.user_id ?? null} refreshKey={lastUpdate} />
              </div>
            )}

            {tab === 'maintenance' && (
              <div className="tab-content active">
                <MaintenanceWindowsPage systemRole={systemRole} teamId={teamId} teamName={teamName} globalAdmin={globalAdmin} />
              </div>
            )}

            {tab === 'domains' && (
              <div className="tab-content active">
                <InventoryManager onInventoryChange={loadData} systemRole={systemRole} teams={writeTeams} globalAdmin={globalAdmin}   // USER: form takım kutusu üyesi olduğu takımlar (2026-09-18)
                  openAddSignal={pendingAddDomain} onAddConsumed={() => setPendingAddDomain(false)}
                  // "Şimdi Kontrol Et" Envanter başlığında (eski üst .controls satırının yerine, 2026-09-27)
                  onCheckNow={() => setTeamPickerOpen(true)} checkRunning={refreshing} checkLabel={checkNowLabel} />
              </div>
            )}

            {tab === 'manualcerts' && (
              <div className="tab-content active">
                {/* "Aç" pencereyi Pano'daki satırla açar (eylemler aynı); listede yoksa (yeni / başka takım) alan adıyla — salt okunur
                    satır salt okunur pencerede. */}
                <ManualCertsPage systemRole={systemRole} myTeams={writeTeams} globalAdmin={globalAdmin} onInventoryChange={loadData}
                  onOpenCert={(row) => {
                    const c = certsRef.current.find((x) => x.domain === row.domain)
                    const meta = { cert_source: 'MANUAL', manual_version: c?.manual_version ?? row.current_version?.version ?? null,
                      manual_uploaded_at: c?.manual_uploaded_at ?? row.current_version?.uploaded_at ?? null }
                    // Paylaşımla görülen satır (shared_access, 2026-10-12) yabancı salt okunur DEĞİL: tam pencere; Yeniden değerlendir /
                    // Düzenle / Sil paylaşım düzeyinden (cardActions → certGrantAccess)
                    if (row.can_manage === false && row.shared_access !== true) setModalCert({ ...(c || {}), ...row, ...meta, _readOnly: true })
                    else setModalCert(c ? { ...c, ...meta } : { domain: row.domain, team_id: row.team_id ?? null, ...meta })
                  }} />
              </div>
            )}

            {tab === 'admin' && (
              <div className="tab-content active">
                <PageHeader icon={TAB_META.admin.Icon} title={t('app.adminTitle')} description={t('app.adminDesc')} />
                <AdminPanel systemRole={systemRole} ownTeamId={teamId} myTeamIds={myTeamIds} currentUsername={user} globalAdmin={globalAdmin} manageTeamIds={manageTeamIds} />
              </div>
            )}

            {/* Yetki Yönetimi (2026-09-25): herkese açık; düzenleme yalnız global admin (sunucunun can_edit'i). */}
            {tab === 'permissions' && (
              <div className="tab-content active">
                {/* Başlık PermissionMatrix kendi header'ında (ikon + Reset) — çift başlık olmasın */}
                <PermissionMatrix />
              </div>
            )}

            {/* Uygulama ayarları — rol ADMIN (global VEYA kapsamlı müdür). Eskiden `user === 'admin'`
                sabit kapısıydı; 2026-09-10'da önce global_admin bayrağına, aynı gün ürün kararıyla
                kapsamlı müdüre de açıldı. Müdür için sır yüzeyleri (SMTP/LDAP/Secret Decryptor/Veritabanı)
                AdminSettings içinde "yalnız global yönetici" notuyla kilitli; backend aynı kapıyı uygular. */}
            {tab === 'settings' && systemRole === 'ADMIN' && (
              <div className="tab-content active">
                <AdminSettings globalAdmin={globalAdmin} />
              </div>
            )}

            {/* Denetim Logu (2026-09-25): herkese açık; admin/AUDIT sistem geneli, diğerleri ekip arkadaşlarının kayıtları. */}
            {tab === 'system' && (
              <div className="tab-content active">
                {/* Amaç, kapsam rozeti ve eylemler AuditLogViewer'ın kendi üst satırında — burada yalnız başlık */}
                <PageHeader icon={TAB_META.system.Icon} title={t('app.systemTitle')} />
                <AuditLogViewer fullScope={globalAdmin || systemRole === 'AUDIT'} />
              </div>
            )}

            {/* İzleme değişiklik konsolu — TÜM takım kullanıcılarına açık, takım-kapsamlı.
                Denetim konsolu (system sekmesi) güvenlik kaydını gösterir ve sistem-geneli
                olduğu için admin/AUDIT'te kalır; bu ekran ürün geçmişini gösterir: kim hangi
                izlemeyi ekledi/değiştirdi, hangi değerlerle. Uç zaten viewTeamIds ile
                sınırlıyor — menüyü gizlemek kullanıcıyı yalnız KENDİ verisinden mahrum bırakırdı.

                globalViewer, backend'deki SessionScope.isGlobalViewer'ın birebir karşılığı:
                kapsamlı müdür-admin systemRole==='ADMIN' olsa da globalAdmin DEĞİLDİR (yukarıdaki
                tanıma bakınız), yani o da takım süzgeciyle çalışır. */}
            {tab === 'monitorchanges' && (
              <div className="tab-content active">
                <PageHeader icon={TAB_META.monitorchanges.Icon} title={t('chg.consoleTitle')}
                  description={globalViewer ? t('chg.consoleSubtitle') : t('chg.consoleSubtitleTeam')} />
                <MonitorChangesConsole globalViewer={globalViewer} />
              </div>
            )}

            {tab === 'weakalgo' && (
              <div className="tab-content active">
                <PageHeader icon={TAB_META.weakalgo.Icon} title={t('app.weakAlgoTitle')} description={t('app.weakAlgoDesc')} />
                <WeakAlgorithmPage />
              </div>
            )}

            {/* Derin bağlantı da kapıdan geçer: modül kapalıysa sayfa hiç çizilmez (2026-09-16). */}
            {tab === 'weeklyreports' && weeklyReportsVisible && (
              <div className="tab-content active">
                <WeeklyReportsPage systemRole={systemRole} globalAdmin={globalAdmin} teamId={teamId} teamName={teamName} resetNonce={wrResetNonce} />
              </div>
            )}
            {tab === 'weeklyreports' && !weeklyReportsVisible && (
              <div className="tab-content active">
                <StatusBlock tone="info" icon={CalendarDays} title={t('wracc.hiddenTitle')} description={t('wracc.hiddenBody')} />
              </div>
            )}

            {tab === 'incident-history' && (
              <div className="tab-content active">
                <IncidentHistoryPage />
              </div>
            )}

            {tab === 'login-issues' && (
              <div className="tab-content active">
                {/* Kapsamlı müdür (ADMIN ama global değil): yönetici uçları 403 → kendi bildirimleri görünümü (2026-09-28) */}
                <LoginIssueReports scopedAdmin={systemRole === 'ADMIN' && !globalAdmin} />
              </div>
            )}

            {tab === 'sqlplayground' && globalAdmin && (
              <div className="tab-content active">
                {/* Başlık SqlPlayground'ın kendi ui/PageHeader'ında (2026-09-27) — burada ikinci bir <h2> çift başlık çizerdi */}
                <SqlPlayground />
              </div>
            )}

            {tab === 'health' && (
              <div className="tab-content active">
                <PageHeader icon={TAB_META.health.Icon} title={t('app.healthTitle')} description={t('app.healthDesc')} />
                <SystemHealth
                  systemRole={systemRole}
                  globalAdmin={globalAdmin}
                  username={user}
                  preFilterDomain={smtpPreFilterDomain}
                  openSmtpModalOnLoad={openSmtpModalOnLoad}
                  onSmtpPreFilterConsumed={() => {
                    setSmtpPreFilterDomain(null)
                    setOpenSmtpModalOnLoad(false)
                  }}
                />
              </div>
            )}

            {tab === 'help'     && <HelpPage />}
            {tab === 'uptime'   && <UptimePage   systemRole={systemRole} />}
            {tab === 'monitoring' && <MonitoringOverviewPage />}
            {tab === 'status' && <StatusPage />}
            {tab === 'storms' && <StormStatusPage canOpenSettings={systemRole === 'ADMIN'} />}
            {tab === 'mydash' && <MyDashPage nocConsole={noc.operator || globalViewer} />}
            {tab === 'dataquality' && <DataQualityPage globalAdmin={globalAdmin} />}
            {tab === 'executive' && (systemRole === 'ADMIN' || systemRole === 'AUDIT') && <ExecutiveSummaryPage globalAdmin={globalAdmin} />}
            {tab === 'channelreports' && <TechErrorReportsPage />}
            {tab === 'reminders' && <RemindersPage />}
            {tab === 'yearreview' && systemRole === 'ADMIN' && <YearReviewPage globalAdmin={globalAdmin} />}
            {tab === 'quantum' && <PqcPage writeTeams={writeTeams} globalAdmin={globalAdmin}
            canPlanRow={(row) => canPlanCert({ team_id: row?.team_id, domain: row?.domain })} />}
            {tab === 'oncallroutines' && <OnCallRoutinesPage meName={displayNameOf(profile, user)} managerPanel={systemRole === 'ADMIN' || systemRole === 'AUDIT'} />}
            {tab === 'http'     && <HttpMonitorPage systemRole={systemRole} teamId={teamId} teamName={teamName} myTeams={writeTeams} globalAdmin={globalAdmin} />}
            {tab === 'domain'   && <DomainMonitorPage systemRole={systemRole} teamId={teamId} teamName={teamName} myTeams={writeTeams} globalAdmin={globalAdmin} />}
            {tab === 'port'     && <PortMonitorPage systemRole={systemRole} teamId={teamId} teamName={teamName} myTeams={writeTeams} globalAdmin={globalAdmin} />}
            {tab === 'dns'      && <DnsMonitorPage  systemRole={systemRole} teamId={teamId} teamName={teamName} myTeams={writeTeams} globalAdmin={globalAdmin} />}
            {tab === 'keyword'  && <KeywordMonitorPage systemRole={systemRole} teamId={teamId} teamName={teamName} myTeams={writeTeams} globalAdmin={globalAdmin} />}
            {tab === 'ping'     && <PingMonitorPage systemRole={systemRole} teamId={teamId} teamName={teamName} myTeams={writeTeams} globalAdmin={globalAdmin} />}
            {tab === 'page'     && <PageMonitorPage systemRole={systemRole} teamId={teamId} teamName={teamName} myTeams={writeTeams} globalAdmin={globalAdmin} />}
            {tab === 'pagespeed' && <PageSpeedMonitorPage systemRole={systemRole} teamId={teamId} teamName={teamName} myTeams={writeTeams} globalAdmin={globalAdmin} />}
            {/* k6 da öteki türler gibi paylaşımla yazılabilen takımları alır (2026-10-16, kullanıcı kararı: tam düzenleme) */}
            {tab === 'scripted' && <ScriptedMonitorPage systemRole={systemRole} teamId={teamId} teamName={teamName} myTeams={writeTeams} globalAdmin={globalAdmin} />}
            {tab === 'dbquery'  && <DbQueryMonitorPage systemRole={systemRole} teamId={teamId} teamName={teamName} myTeams={writeTeams} globalAdmin={globalAdmin} />}
            {tab === 'heartbeat' && <HeartbeatMonitorPage systemRole={systemRole} teamId={teamId} teamName={teamName} myTeams={writeTeams} globalAdmin={globalAdmin} />}
            {tab === 'forecast' && <ExpiryForecastPage onSelectDomain={(d) => setModalCert(certs.find(c => c.domain === d) ?? { domain: d })} />}
            {/* Markalı 404 (2026-10-08): tanınmayan ?tab= → "Sayfa bulunamadı"; rolüne kapalı sekme → "Erişim yok" (eskiden boş) */}
            {tab === NOT_FOUND_TAB && (
              <NotFoundPanel requested={requestedTabParam(window.location.search)} onNavigate={handleTabChange} />
            )}
            {restrictedTab && <NotFoundPanel kind="restricted" onNavigate={handleTabChange} />}
            </Suspense>
           </ErrorBoundary>
          </div>

          <footer className="footer">
            <p>{t('app.lastUpdate')} {lastUpdate ? formatDate(lastUpdate) : t('app.neverUpdated')}</p>
          </footer>

        </div>
      </SidebarInset>

      {/* Çalıştır/Düzenle KARTLA AYNI kaynaktan (`cardActions`) gelir — modal içinde ikinci bir
          kontrol/düzenleme yolu tanımlanmaz. Önizleme (envanterde olmayan domain) modunda ikisi
          de anlamsız: kayıtlı adres yok, düzenlenecek envanter satırı yok. */}
      {/* Lazy (öneri 22) ve YALNIZ AÇIKKEN bağlı (2026-10-09, performans): eskiden kapalıyken de bağlıydı, bu yüzden Pano her
          açıldığında pencere parçası + bağımlılıkları (~2 MB) indirilip çalıştırılıyordu. Pencere her açılışta durumunu zaten
          sıfırlıyor; ilk tıklama gecikmesin diye parça ilk veri geldikten sonra boşta önceden yüklenir (aşağıdaki effect). */}
      {modalCert && (
      <Suspense fallback={null}>
      {/* Başlık durumu CANLI satırdan (UIM-17): pencere açıkken koşan kontrol listeyi tazeler; açılış anının seviyesi kalmaz */}
      <CertificateModal domain={modalCert?.domain} alertLevel={liveModalRow?.alert_level ?? modalCert?.alert_level} initialData={modalCert?._preview ? modalCert : undefined} previewMode={!!modalCert?._preview} currentUser={user} currentUserRole={systemRole} globalAdmin={globalAdmin} onClose={() => setModalCert(null)} initialTab={modalCert?._tab} renamedFrom={modalCert?._renamedFrom ?? null}
        manual={isManualCert(modalCert)} manualMeta={isManualCert(modalCert) ? { version: modalCert.manual_version ?? null, uploadedAt: modalCert.manual_uploaded_at ?? null } : null}
        refreshSignal={certModalRefresh}
        onDataChanged={loadData}
        readOnly={!!modalCert?._readOnly}
        readOnlyTeam={modalCert?._readOnly ? { id: modalCert.team_id, name: modalCert.team_name } : null}
        grantAccess={modalCert && !modalCert._preview && !modalCert._readOnly ? certGrantAccess(modalCert) : null}
        // Sağlık yenile / tanıla / sil sunucunun kapısıyla (UIM-9/14): kartın Çalıştır ve Sil kuralının AYNISI
        canCheck={modalCert && !modalCert._preview && !modalCert._readOnly ? canCheckCert(modalCert) : undefined}
        canDelete={modalCert && !modalCert._preview && !modalCert._readOnly ? canDeleteCert(modalCert) : undefined}
        // Kuantum bölümünde yenileme planı (2026-12-12, paket F2): kartın ek verisinden (yoksa "bilinmiyor"); Planla kartın kuralı
        pqcPlan={modalCert && !modalCert._preview ? {
          extra: cardExtras[modalCert.domain],
          canPlan: !modalCert._readOnly && canPlanCert(modalCert),
          onPlan: modalCert._readOnly ? undefined : () => planCardRenewal(modalCert, cardExtras[modalCert.domain]?.renewal),
        } : null}
        {...(modalCert && !modalCert._preview && !modalCert._readOnly ? cardActions(modalCert) : {})} />
      </Suspense>
      )}
      {caModal && <Suspense fallback={null}><CaDiversityModal certs={certs} onClose={() => setCaModal(false)} /></Suspense>}
      {planRow && (
        <Suspense fallback={null}>
          <RenewalPlanModal row={planRow} onClose={() => setPlanRow(null)}
            onSaved={async () => { setPlanRow(null); await reloadCardExtras() }}
            onCleared={async () => { setPlanRow(null); await reloadCardExtras() }} />
        </Suspense>
      )}

      {/* Kart → envanter formu (Düzenle / Kopyala). Kendi Suspense sınırı: yukarıdaki sınır sekme
          içeriğiyle birlikte kapanıyor ve eager import MDEditor'ü dashboard'un ilk chunk'ına sokardı. */}
      {/* Paylaşılan sertifika penceresi (2026-09-22): kart çipinden açılır; alan seçilince o alanın kartı açılır */}
      {sharedCert && (
        <Suspense fallback={null}>
          <SharedCertificateModal domain={sharedCert} onClose={() => setSharedCert(null)}
            onSelectDomain={(d) => { const c = findCertRow(d); if (c) openCertModal(d); else setModalCert({ domain: d, _preview: true }) }} />
        </Suspense>
      )}

      {invForm && (
        <Suspense fallback={null}>
          <InventoryFormModalForDomain
            domain={invForm.domain}
            mode={invForm.mode}
            focus={invForm.focus || null}
            // R4 (2026-09-25): InventoryManager yoluyla AYNI yetki sözleşmesi. canWrite sarmalayıcıda matristen
            // okunur (usePermissions App gövdesinde çalışmaz). Takım aktarımı yalnız rol ADMIN'de: sunucu
            // (updateInventory) TEAM_ADMIN ve USER için takımı mevcut değere sabitler.
            canManage={canManageInventory}
            // Yalnız paylaşımla görülen kartta takım aktarımı yok (2026-10-12) — sunucu takımı sabitler
            canMoveTeam={systemRole === 'ADMIN' && !certGrantAccess(certs.find((c) => c.domain === invForm.domain))}
            canOpenSettings={globalAdmin}   // 7/24 alanı "aktif grup yok" → Ayarlar bağlantısı yalnız global yöneticiye
            onClose={() => setInvForm(null)}
            // Mükerrer alan adı bandından aktarım / geri yükleme (2026-09-28): form kapanır, taşınan kaydın penceresi açılır
            onSaved={(_res, domain, opts) => { setInvForm(null); loadData(); setCertModalRefresh(k => k + 1); if (opts?.open && domain) setModalCert({ domain, team_id: opts.record?.team_id ?? null }) }}
          />
        </Suspense>
      )}

      {/* Şimdi Kontrol Et — önce takım seçimi, sonra akan sonuç tablosu */}
      {teamPickerOpen && (
        <CheckTeamPicker
          certs={checkableCerts}
          onClose={() => setTeamPickerOpen(false)}
          onStart={(keys, label) => { setTeamPickerOpen(false); handleRefresh(keys, label) }}
        />
      )}
      <CheckRunModal
        run={checkRun}
        certIndex={certIndex}
        onCancel={() => { checkCancelRef.current = true }}
        onClose={() => { checkCancelRef.current = true; setCheckRun(null) }}
      />
    </SidebarProvider>
    </UserPrefsContext.Provider>
    </TourProvider>
    </TeamDirectoryProvider>
    </UserDirectoryProvider>
    </PermissionsProvider>
  )
}
