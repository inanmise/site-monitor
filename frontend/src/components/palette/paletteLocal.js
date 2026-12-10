/**
 * Komut paletinin İSTEMCİ kaynakları (2026-12-03, D1 — "tek giriş noktası"): Ayarlar bölümleri, Yönetim alt sekmeleri,
 * kayıtlı görünümler ve kılavuz başlıkları. Saf işlevler + tablolar; React yok.
 *
 * <p>Ayarlar / Yönetim tabloları `AdminSettings.jsx` GROUPS + GLOBAL_ONLY_SECTIONS ve `AdminPanel.jsx` TAB_GROUPS'un
 * BİLİNÇLİ kopyasıdır (o bileşenler ağır tembel parçalar; palete çekilirlerse paletle birlikte yüklenirlerdi). Eşitlik
 * kapısı `paletteLocal.test.js` iki kaynağı okuyup karşılaştırır — bölüm eklenip burası unutulursa test kırmızı.
 *
 * <p>Görünürlük kuralları ekranların kendi kurallarıdır: Ayarlar yalnız Ayarlar sekmesini görene (rol ADMIN), GLOBAL_ONLY
 * bölümler yalnız global yöneticiye; Yönetim alt sekmesi `adminOnly` → rol ADMIN, `perm` → o görüntüleme izni (izin
 * anlık görüntüsü henüz yoksa GÖSTERİLMEZ — temkinli). Kayıtlı görünüm yalnız GÖRÜNÜR sekmeninkiler.
 */
import { matches } from './paletteModel.js'

export const SETTINGS_SECTIONS = Object.freeze([
  { id: 'general', labelKey: 'settings.navGeneral', groupKey: 'settings.grpPlatform' },
  { id: 'branding', labelKey: 'settings.navBranding', groupKey: 'settings.grpPlatform' },
  { id: 'monitorgroups', labelKey: 'settings.navMonitorGroups', groupKey: 'settings.grpPlatform' },
  { id: 'platforms', labelKey: 'settings.navPlatforms', groupKey: 'settings.grpPlatform' },
  { id: 'holidays', labelKey: 'settings.navHolidays', groupKey: 'settings.grpPlatform' },
  { id: 'sysmaint', labelKey: 'settings.navSysMaint', groupKey: 'settings.grpPlatform' },
  { id: 'techerror', labelKey: 'settings.navChannelReports', groupKey: 'settings.grpPlatform' },
  { id: 'oncallroutines', labelKey: 'settings.navOncallRoutines', groupKey: 'settings.grpPlatform' },
  { id: 'grafana', labelKey: 'settings.navGrafana', groupKey: 'settings.grpPlatform' },
  { id: 'alarmfeed', labelKey: 'settings.navAlarmFeed', groupKey: 'settings.grpPlatform' },
  { id: 'k6engine', labelKey: 'settings.navK6Engine', groupKey: 'settings.grpPlatform' },
  { id: 'themes', labelKey: 'settings.navThemes', groupKey: 'settings.grpAppearance' },
  { id: 'smtp', labelKey: 'settings.navSmtp', groupKey: 'settings.grpNotifications' },
  { id: 'weeklyavail', labelKey: 'settings.navWeeklyAvail', groupKey: 'settings.grpNotifications' },
  { id: 'weeklyreports', labelKey: 'settings.navWeeklyReports', groupKey: 'settings.grpNotifications' },
  { id: 'certinvreport', labelKey: 'settings.navCertInvReport', groupKey: 'settings.grpNotifications' },
  { id: 'storm', labelKey: 'settings.navStorm', groupKey: 'settings.grpNotifications' },
  { id: 'userpush', labelKey: 'settings.navUserPush', groupKey: 'settings.grpNotifications' },
  { id: 'noc', labelKey: 'settings.navNoc', groupKey: 'settings.grpNotifications' },
  { id: 'loginmethods', labelKey: 'settings.navLoginMethods', groupKey: 'settings.grpSecurity' },
  { id: 'loginanomaly', labelKey: 'settings.navLoginAnomaly', groupKey: 'settings.grpSecurity' },
  { id: 'ldap', labelKey: 'settings.navLdap', groupKey: 'settings.grpSecurity' },
  { id: 'secrets', labelKey: 'settings.navSecrets', groupKey: 'settings.grpSecurity' },
  { id: 'domaindiag', labelKey: 'settings.navDomainDiag', groupKey: 'settings.grpData' },
  { id: 'retention', labelKey: 'settings.navRetention', groupKey: 'settings.grpData' },
  { id: 'database', labelKey: 'settings.navDatabase', groupKey: 'settings.grpData' },
])

/** AdminSettings.GLOBAL_ONLY_SECTIONS ile aynı — kapsamlı müdür bu bölümlerde yalnız "global yönetici" notu görür. */
export const SETTINGS_GLOBAL_ONLY = Object.freeze(new Set(['smtp', 'ldap', 'database', 'secrets', 'weeklyreports', 'sysmaint', 'loginmethods',
  'weeklyavail', 'certinvreport', 'k6engine', 'alarmfeed']))

export const ADMIN_TABS = Object.freeze([
  { id: 'thresholds', labelKey: 'admin.tabThresholds', groupKey: 'admin.groupCert', adminOnly: true },
  { id: 'contacts', labelKey: 'admin.tabContacts', groupKey: 'admin.groupNotify', adminOnly: false },
  { id: 'notifyGroups', labelKey: 'admin.tabNotifyGroups', groupKey: 'admin.groupNotify', adminOnly: false },
  { id: 'forwards', labelKey: 'fwd.tab', groupKey: 'admin.groupNotify', adminOnly: false, perm: 'alerts.forwards' },
  { id: 'whoNotified', labelKey: 'admin.tabWhoNotified', groupKey: 'admin.groupNotify', adminOnly: false },
  { id: 'teams', labelKey: 'admin.tabTeams', groupKey: 'admin.groupOrg', adminOnly: false },
  { id: 'users', labelKey: 'admin.tabUsers', groupKey: 'admin.groupOrg', adminOnly: false },
  { id: 'sharing', labelKey: 'admin.tabSharing', groupKey: 'admin.groupOrg', adminOnly: false },
  // Ayrıcalıklı erişim (Y2): yalnız global görüntüleyici (global yönetici / AUDIT) — AdminPanel `globalViewer` kuralı
  { id: 'privileged', labelKey: 'admin.tabPrivileged', groupKey: 'admin.groupOrg', adminOnly: false, globalViewer: true },
  { id: 'changes', labelKey: 'admin.tabChanges', groupKey: 'admin.groupAudit', adminOnly: false },
])

/** Kayıtlı görünümü palette açılamayan listeler (durum-tabanlı: URL değil bileşen ayarlarıyla uygulanır). */
const NON_URL_VIEW_LISTS = new Set(['admin-users'])

/** Ayarlar bölümleri — yalnız sorgu varken (boş sorguda "Ayarlar" sayfası zaten Sayfalar'da). */
export function settingsItems({ t, needle, settingsVisible, globalAdmin }) {
  if (!needle || !settingsVisible) return []
  return SETTINGS_SECTIONS
    .filter((s) => globalAdmin === true || !SETTINGS_GLOBAL_ONLY.has(s.id))
    .filter((s) => matches(needle, t(s.labelKey), t(s.groupKey), s.id))
    .map((s) => ({ kind: 'setting', id: s.id, label: t(s.labelKey), sub: `${t('nav.settings')} · ${t(s.groupKey)}`, tab: 'settings', params: { sec: s.id } }))
}

/** Yönetim alt sekmeleri — yalnız sorgu varken; `perm` izni anlık görüntü gelmeden gösterilmez. */
export function adminItems({ t, needle, adminVisible, systemRole, canView, permsLoaded, globalAdmin }) {
  if (!needle || !adminVisible) return []
  // AdminPanel ile aynı: global görüntüleyici = global yönetici ya da AUDIT (bilinmiyorsa gösterilmez)
  const globalViewer = globalAdmin === true || systemRole === 'AUDIT'
  return ADMIN_TABS
    .filter((a) => !a.adminOnly || systemRole === 'ADMIN')
    .filter((a) => !a.globalViewer || globalViewer)
    .filter((a) => !a.perm || (permsLoaded === true && typeof canView === 'function' && canView(a.perm)))
    .filter((a) => matches(needle, t(a.labelKey), t(a.groupKey), a.id))
    .map((a) => ({ kind: 'admintab', id: a.id, label: t(a.labelKey), sub: `${t('nav.admin')} · ${t(a.groupKey)}`, tab: 'admin', params: { g_tab: a.id } }))
}

/**
 * Kayıtlı görünümler — görünür sekmelerin listeleri (`listKey` = sekme kimliği). Boş sorguda hepsi (grup tavanıyla),
 * sorguda adı ya da sekme adı eşleşenler. Görünüm parametreleri olduğu gibi uygulanır (applyTabView).
 */
export function viewItems({ needle, tabs, viewsFor }) {
  if (typeof viewsFor !== 'function') return []
  const out = []
  for (const tb of tabs || []) {
    if (!tb?.id || NON_URL_VIEW_LISTS.has(tb.id)) continue
    let views = []
    try { views = viewsFor(tb.id) || [] } catch { views = [] }
    for (const v of views) {
      if (!v || typeof v.name !== 'string') continue
      if (!matches(needle, v.name, tb.label)) continue
      out.push({ kind: 'view', id: `${tb.id}:${v.name}`, label: v.name, sub: tb.label, tab: tb.id, params: { ...(v.params || {}) } })
    }
  }
  return out
}

/** Kılavuzdan okunan başlık sınırı (metin ~340 KB; numaralı `###` başlıkları ~200). */
export const GUIDE_HEADING_MAX = 600
const HEADING_LINE_MAX = 300

/**
 * Kılavuz metninin numaralı `### N.M Başlık` satırları → `[{ number, title }]`. Satır başına sabit desen, satır uzunluğu
 * önce sınırlanır (doğrusal); `####` ve numarasız başlıklar alınmaz (çekmece yalnız `### N.M` bölümünü açabilir).
 */
export function parseGuideHeadings(md) {
  const out = []
  if (typeof md !== 'string' || !md) return out
  for (const raw of md.split(/\r?\n/)) {
    if (!raw.startsWith('### ') || raw.length > HEADING_LINE_MAX) continue
    const m = /^###\s+(\d{1,2}(?:\.\d{1,3}){1,2})\s+(\S.*)$/.exec(raw)
    if (!m) continue
    out.push({ number: m[1], title: m[2].replace(/[*_`]/g, '').trim() })
    if (out.length >= GUIDE_HEADING_MAX) break
  }
  return out
}

/** Kılavuz başlıkları — yalnız en az iki karakterlik sorguda (başlık ya da bölüm numarası). */
export function guideItems({ needle, headings, minQuery = 2 }) {
  if (!needle || String(needle).trim().length < minQuery || !Array.isArray(headings)) return []
  return headings
    .filter((h) => matches(needle, h.title, h.number))
    .map((h) => ({ kind: 'guide', id: h.number, label: h.title, sub: `§${h.number}`, section: h.number }))
}
