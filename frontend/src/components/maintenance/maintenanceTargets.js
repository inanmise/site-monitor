/**
 * Bakım hedefi — TEK KAYNAK (İ1 madde 1, 2026-12-03; önce yalnız Bakım Pencereleri sayfasındaydı).
 *
 * <p>Bakım ANAHTAR bazlıdır: sunucu bir alarmı, alarm anahtarı ({@code alert_events.domain}) bakım penceresinin hedeflerinden
 * birine eşitse susturur (`MaintenanceService.isUnderMaintenance`). Anahtar türe göre değişir: URL (HTTP, İçerik, Sayfa,
 * Sayfa Hızı), host (Port, Ping), alan adı (DNS, Alan adı, Sertifika), izlemenin ADI (Sentetik, Veritabanı sorgusu, Nabız).
 * Bakım Pencereleri sayfası, izleme kartı / ayrıntı penceresi ve alarm penceresinin "Bakıma al" düğmesi bu tabloyu okur.
 *
 * <p>Satır: [tür, liste ucu (api.monitoring.*), izleme → anahtar, yanıt → dizi (isteğe bağlı)].
 */
export const MON_TYPES = [
  ['http', 'getHttpMonitors', (m) => m.url],
  ['port', 'getPortMonitors', (m) => m.host],
  ['keyword', 'getKeywordMonitors', (m) => m.url],
  ['ping', 'getPingMonitors', (m) => m.host],
  ['page', 'getPageMonitors', (m) => m.url],
  ['pagespeed', 'getPageSpeedMonitors', (m) => m.url],
  ['dns', 'getDnsMonitors', (m) => m.domain],
  ['domain', 'getDomainMonitors', (m) => m.domain],
  ['cert', 'getUptimeOverview', (m) => m.domain],
  // Sentetik: liste ucu {monitors:[…]} ile sarmalıyor ve alarm anahtarı monitörün ADI (SweepItem.domain = m.getName()).
  ['scripted', 'getScriptedMonitors', (m) => m.name, (d) => d?.monitors || []],
  // Veritabanı sorgusu (11. tür): alarm anahtarı izlemenin ADI (k6 emsali) — bakım hedefi de ad.
  ['dbquery', 'getDbQueryMonitors', (m) => m.name],
  ['heartbeat', 'getHeartbeatMonitors', (m) => m.name],
]

const KEY_OF = Object.freeze(Object.fromEntries(MON_TYPES.map(([type, , key]) => [type, key])))

/** Bakım hedefi türleri (Bakım Pencereleri seçicisinin türleri). */
export const MAINTENANCE_TYPES = Object.freeze(MON_TYPES.map(([type]) => type))

/** İzleme türü adı → bakım türü: büyük/küçük harf fark etmez; 7/24 tür adı `SSL` ve sayfa türü `uptime` envanterdir. */
export function maintenanceTypeOf(type) {
  const t = String(type ?? '').trim().toLowerCase()
  if (!t) return null
  if (t === 'ssl' || t === 'uptime') return 'cert'
  return KEY_OF[t] ? t : null
}

/**
 * İzleme satırı → `{type, target, name}` (sunucunun `targets` biçimi) ya da `null` (bilinmeyen tür / anahtarsız satır).
 * Ad yoksa hedef kullanılır.
 */
export function maintenanceTargetOf(type, monitor) {
  const t = maintenanceTypeOf(type)
  if (!t || !monitor || typeof monitor !== 'object') return null
  const raw = KEY_OF[t](monitor)
  const target = raw == null ? '' : String(raw).trim()
  if (!target) return null
  const name = monitor.name != null && String(monitor.name).trim() ? String(monitor.name).trim() : target
  return { type: t, target, name }
}

/**
 * Alarm → bakım hedefi: anahtar ALARMIN KENDİSİDİR (`alert.domain`) — sunucu tam bu değeri eşler; tür izleme sayfası
 * türünden (`family`: http, port, …, uptime → cert). Tür ya da anahtar bilinmiyorsa `null` (düğme çizilmez).
 */
export function alertMaintenanceTarget(alert, family, name) {
  const t = maintenanceTypeOf(family)
  const target = alert?.domain == null ? '' : String(alert.domain).trim()
  if (!t || !target) return null
  const n = name != null && String(name).trim() ? String(name).trim() : target
  return { type: t, target, name: n }
}
