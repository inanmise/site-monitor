/**
 * Renkli panel kutularının TANIMLARI (2026-10-13) — bağımlılıksız modül: hem katalog (myDashModel) hem okuma modeli
 * (statModel) buradan okur (döngüsel içe aktarma olmasın).
 */

/**
 * Kutu tanımları — SIRA katalog ve "Renkli panel duvarı" sırasıdır. `source` = okunan uç (aynı kaynak tek istek),
 * `perm` = görmek için gereken izin(ler) (myDashModel.WIDGET_CATALOG'a eklenir), `tab` = "Sayfayı aç".
 * `th` = kutu başına özel eşik çeşidi (P-C, 2026-12-24; UserPreferencesService.THRESHOLD_KINDS ile aynı): `count` sayaç
 * (değer ≥ `crit` kırmızı, ≥ `warn` turuncu, altı yeşil), `rate` yüzde (≥ `warn` yeşil, ≥ `crit` turuncu, altı kırmızı),
 * `age` dakika (≥ `crit` kırmızı, altı turuncu). `thDefault` = eşik yokken uygulanan değerler — bugünkü renk kuralıyla BİREBİR
 * aynı. `th` yok = eşik almaz (hizmet kesintileri, kuantum kritik).
 */
export const STAT_DEFS = Object.freeze([
  { type: 'stat_alarms_critical', source: 'alerts',   perm: 'alerts.read',     tab: 'alerthistory', th: 'count', thDefault: { crit: 1 } },
  // `tabParams`: başlıktaki "sayfayı aç" görünümü (7/24 sekmesinin varsayılanı operatör olmayana Kapsam — konsol açılsın)
  { type: 'stat_noc_overdue',     source: 'noc',      perm: ['alerts.read', '@noc_console'], tab: 'noc',
    tabParams: { n_view: 'console', n_cnoc: 'sent', n_ccall: 'no', n_cst: 'open' }, th: 'count', thDefault: { crit: 1 } },
  { type: 'stat_alarm_oldest',    source: 'alerts',   perm: 'alerts.read',     tab: 'alerthistory', th: 'age', thDefault: { crit: 30 } },
  { type: 'stat_alarms_unacked',  source: 'alerts',   perm: 'alerts.read',     tab: 'alerthistory', th: 'count', thDefault: { warn: 1 } },
  { type: 'stat_monitors_down',   source: 'overview', perm: 'monitoring.read', tab: 'monitoring', th: 'count', thDefault: { crit: 1 } },
  { type: 'stat_monitors_stale',  source: 'overview', perm: 'monitoring.read', tab: 'monitoring', th: 'count', thDefault: { warn: 1 } },
  { type: 'stat_success_rate',    source: 'overview', perm: 'monitoring.read', tab: 'monitoring', th: 'rate', thDefault: { warn: 99, crit: 95 } },
  { type: 'stat_teams_failing',   source: 'overview', perm: 'monitoring.read', tab: 'monitoring', th: 'count', thDefault: { crit: 1 } },
  { type: 'stat_service_outages', source: 'status',   perm: null,              tab: 'status' },
  { type: 'stat_incidents_severe', source: 'status',  perm: 'incidents.view',  tab: 'incident-history', th: 'count', thDefault: { crit: 1 } },
  { type: 'stat_certs_expired',   source: 'stats',    perm: null,              tab: 'all', th: 'count', thDefault: { crit: 1 } },
  { type: 'stat_certs_week',        source: 'stats',    perm: null,              tab: 'all', th: 'count', thDefault: { crit: 1 } },
  { type: 'stat_certs_month',       source: 'stats',    perm: null,              tab: 'all', th: 'count', thDefault: { warn: 1 } },
  { type: 'stat_cert_errors',     source: 'stats',    perm: null,              tab: 'all', th: 'count', thDefault: { warn: 1 } },
  // Kanal teknik hata raporu (R14, 2026-10-17): bu dönem raporu başlanmamış AKTİF kanal — bir görevdir, kesinti değil
  // (varsa turuncu). Kaynak `GET /tech-error-reports/period-summary` (yalnız sayılar, sunucuda 30 sn önbellek; eski pod →
  // genel bakış), 403 → yetki yok, gri. `@channel_reports` sahte izni: modül kullanıcının takımlarına kapalıysa (menü de
  // gizli — `/api/me/permissions` scope.channel_reports === false) panel sunulmaz. `preset: false`: "Renkli panel duvarı"
  // hazır düzeni DEĞİŞMEZ (kullanıcı kararı — mevcut duvarlar aynı kalır); "Kutu ekle"den eklenir.
  { type: 'stat_channel_reports_missing', source: 'channels', perm: ['tech_error_reports.read', '@channel_reports'], tab: 'channelreports',
    tabParams: { te_st: 'missing' }, preset: false, th: 'count', thDefault: { warn: 1 } },
  // Kuantum geçişi (paket G1, 2026-12-12): kendi kapsamımdaki KRİTİK (Chrome P-256 CA kuralından etkilenen) sertifika sayısı.
  // Kaynak Kuantum Geçişi sayfasının `GET /api/pqc/overview`; 0 yalnız kararlaştırılmış en az bir sertifika varken yeşil.
  // `preset: false`: hazır düzenlere girmez, yalnız "Kutu ekle"den.
  { type: 'stat_pqc_critical', source: 'pqc', perm: 'inventory.list', tab: 'quantum', preset: false },
])

export const STAT_TYPES = Object.freeze(STAT_DEFS.map((d) => d.type))
/** "Renkli panel duvarı" hazır düzenine giren tanımlar (`preset: false` olmayanlar) — SIRA korunur. */
export const STAT_PRESET_DEFS = Object.freeze(STAT_DEFS.filter((d) => d.preset !== false))
const BY_TYPE = new Map(STAT_DEFS.map((d) => [d.type, d]))
export function statDef(type) { return BY_TYPE.get(type) || null }
