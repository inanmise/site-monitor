/**
 * Açılış sekmesi seçimi (2026-10-02, öneri 23) — kullanıcının girişte açılacak sekmesi. Sıra kenar çubuğu sırası
 * (components/Nav.jsx SECTIONS + kullanıcı menüsündeki Ayarlar), etiketler kenar çubuğunun anahtarları. Pano listede YOK:
 * seçicinin varsayılan seçeneği "Pano (varsayılan)" — saklanan değer boştur.
 *
 * <p>Görünürlük App.jsx / Nav ile AYNI kurallar: Ayarlar yalnız rol ADMIN, SQL Playground yalnız global yönetici,
 * Haftalık Raporlar yalnız modül açıksa. Kimlikler App.jsx VALID_TABS'ta olmalı (kapı: landingTabs.test.js).
 */
export const LANDING_TAB_ORDER = Object.freeze([
  { id: 'mydash', labelKey: 'nav.myDashboard' },
  { id: 'all', labelKey: 'nav.all' },
  { id: 'quantum', labelKey: 'nav.quantum' },
  { id: 'domains', labelKey: 'nav.domains' },
  { id: 'manualcerts', labelKey: 'nav.manualCerts' },
  { id: 'uptime', labelKey: 'nav.uptime' },
  { id: 'forecast', labelKey: 'nav.forecast' },
  { id: 'renewal', labelKey: 'nav.renewal' },
  { id: 'renewal-guide', labelKey: 'nav.renewalGuide' },
  { id: 'monitoring', labelKey: 'nav.monitoringOverview' },
  { id: 'status', labelKey: 'nav.statusPage' },
  { id: 'http', labelKey: 'nav.http' },
  { id: 'ping', labelKey: 'nav.ping' },
  { id: 'port', labelKey: 'nav.port' },
  { id: 'dns', labelKey: 'nav.dns' },
  { id: 'domain', labelKey: 'nav.domainmon' },
  { id: 'keyword', labelKey: 'nav.keyword' },
  { id: 'page', labelKey: 'nav.page' },
  { id: 'pagespeed', labelKey: 'nav.pagespeed' },
  { id: 'scripted', labelKey: 'nav.scripted' },
  { id: 'dbquery', labelKey: 'nav.dbquery' },
  { id: 'heartbeat', labelKey: 'nav.heartbeat' },
  { id: 'warnings', labelKey: 'nav.warnings' },
  { id: 'incidents', labelKey: 'nav.incidents' },
  { id: 'maintenance', labelKey: 'nav.maintenance' },
  { id: 'alerthistory', labelKey: 'nav.alertHistory' },
  { id: 'storms', labelKey: 'nav.storms' },
  { id: 'noc', labelKey: 'nav.noc' },
  { id: 'stats', labelKey: 'nav.stats' },
  { id: 'weakalgo', labelKey: 'nav.weakAlgo' },
  { id: 'dataquality', labelKey: 'nav.dataQuality' },
  { id: 'weeklyreports', labelKey: 'nav.weeklyReports' },
  { id: 'incident-history', labelKey: 'nav.incidentHistory' },
  { id: 'executive', labelKey: 'nav.executiveSummary' },
  { id: 'channelreports', labelKey: 'nav.channelReports' },
  // Nöbet Rutinleri (2026-11-26): takımın nöbet kontrol listesi — modül kapalıysa sayfa "erişim yok" der
  { id: 'oncallroutines', labelKey: 'nav.oncallRoutines' },
  // Hatırlatmalar (2026-12-11): takım / kişisel hatırlatmalar — izin yoksa sayfa "erişim yok" der
  { id: 'reminders', labelKey: 'nav.reminders' },
  // Yıl Özeti (2026-12-31): rol ADMIN (genel + kapsamlı yönetici) VE `year_review.read` görüntüleme izni — Nav ile aynı kural
  { id: 'yearreview', labelKey: 'nav.yearReview' },
  { id: 'activity', labelKey: 'nav.activity' },
  { id: 'myactivity', labelKey: 'nav.myActivity' },
  { id: 'system', labelKey: 'nav.system' },
  { id: 'monitorchanges', labelKey: 'nav.monitorChanges' },
  { id: 'admin', labelKey: 'nav.admin' },
  { id: 'health', labelKey: 'nav.health' },
  { id: 'permissions', labelKey: 'nav.permissions' },
  { id: 'sqlplayground', labelKey: 'nav.sqlPlayground' },
  { id: 'login-issues', labelKey: 'nav.loginIssues' },
  { id: 'help', labelKey: 'nav.help' },
  { id: 'settings', labelKey: 'nav.settings' },
])

/**
 * Kullanıcının GERÇEKTEN açabildiği sekmeler (Pano hariç), kenar çubuğu sırasıyla. Kurallar Nav.jsx'in `show`
 * koşullarıyla BİREBİR (H paketi 2026-11-26): Yönetici Özeti rol ADMIN (kapsamlı yönetici / müdür dahil — takım özeti)
 * ya da AUDIT; Kanal Teknik Hata Raporları `/api/me/permissions` `scope.channel_reports` false DEĞİLSE (bilinmiyor /
 * eski sunucu = gösterilir, menüyle aynı). Görünmeyen bir sekme kayıtlı açılış sekmesiyse App Pano'da kalır
 * (resolveLandingTab), kayıt silinmez.
 *
 * Yıl Özeti: rol ADMIN VE `year_review.read` görüntüleme izni (Nav ile aynı); izin anlık görüntüsü okunmadıysa
 * (`yearReviewReadable` null / verilmedi) yalnız rol kuralı uygulanır — okununca false gizler.
 *
 * @param {{ systemRole?: string, globalAdmin?: boolean, weeklyReportsVisible?: boolean,
 *           channelReportsVisible?: boolean|null, yearReviewReadable?: boolean|null }} [opts]
 *        `channelReportsVisible`: null / verilmedi = bilinmiyor → göster; `yearReviewReadable`: false → gizle
 */
export function landingTabOptions({ systemRole, globalAdmin, weeklyReportsVisible, channelReportsVisible = null,
  yearReviewReadable = null } = {}) {
  return LANDING_TAB_ORDER.filter(({ id }) => {
    if (id === 'settings') return systemRole === 'ADMIN'
    if (id === 'sqlplayground') return !!globalAdmin
    if (id === 'weeklyreports') return !!weeklyReportsVisible
    if (id === 'executive') return !!globalAdmin || systemRole === 'ADMIN' || systemRole === 'AUDIT'
    if (id === 'channelreports') return channelReportsVisible !== false
    if (id === 'yearreview') return systemRole === 'ADMIN' && yearReviewReadable !== false
    return true
  })
}

/**
 * Kayıtlı açılış sekmesi Kanal Teknik Hata Raporları iken izin kapsamı için EN ÇOK bu kadar beklenir (inceleme bulgusu 6);
 * sonra görünürlük hâlâ bilinmiyorsa açılış sekmesi uygulanmaz (Pano'da kalınır) — kullanıcı geç taşınmaz.
 */
export const LANDING_SCOPE_WAIT_MS = 5000

/**
 * Kanal Teknik Hata Raporları menüde görünür mü — ÜÇ durumlu: true / false / null (BİLİNMİYOR). İzin anlık görüntüsü
 * okunana dek, okuma BAŞARISIZSA da null (H paketi inceleme, 2026-11-26): bilinmeyen ≠ görünür — açılış sekmesi kararı en
 * çok LANDING_SCOPE_WAIT_MS bekler, sonra Pano'da kalır (izni okunamayan sekmeye taşınmaz); açılış seçenekleri null'ı menü
 * gibi "göster" sayar (landingTabOptions). Okununca menü kuralı: `scope.channel_reports !== false` (kapsam yok = eski
 * sunucu → görünür).
 */
export function channelReportsVisibility(scope, loaded) {
  if (!loaded) return null
  return scope?.channel_reports !== false
}
