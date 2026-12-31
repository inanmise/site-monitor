/**
 * Nabız İzleme (12. tür, 2026-11-26) — saf kurallar. Sunucu sözleşmesinin kalıcı adları burada; bileşenler ve testler
 * buradan okur (kapı `hbmServerContract.test.js` Java kaynağındaki listelerle karşılaştırır).
 *
 * Tür PASİFTİR: SiteMonitor hiçbir şeyi yoklamaz, zamanlanmış işler sinyal gönderir (POST `/api/public/heartbeat/<kimlik>`).
 * Bu yüzden "Şimdi kontrol et" yoktur; kart / detay durumu sunucunun `state` + `problems[]` + açık alarm alanlarından gelir.
 *
 * ANAHTAR KURALI: işin anahtarı (`hbk_…`) oluşturma / yenileme yanıtında gelir; 2026-12-25'ten beri anahtarı
 * yenileyebilen kişi Bağlantı sekmesinden yeniden görebilir (`POST …/key/reveal`, yalnız yeni anahtarlar). Değer YALNIZ
 * açan bileşenin durumunda / ref'inde yaşar; yerel depolamaya, taslağa, tosta, URL'ye ASLA yazılmaz, süre / odak kaybıyla
 * gizlenir. Örneklerde varsayılan yer tutucu `$SM_HEARTBEAT_KEY` (ortam değişkeni) — {@link KEY_ENV}.
 */
import { zonedMs } from '../../utils/relativeTime.js'
import { isValidIpEntry, normalizeIp } from '../admin/alarmfeed/alarmFeedModel.js'
export { KEY_ENV, KEY_HEADER, buildExample, buildExamples } from './heartbeatExamplesModel.js'

/** Durumlar — öncelik sırasıyla (sunucu `HeartbeatEvaluator.STATES`). */
export const STATES = Object.freeze(['PAUSED', 'NO_KEY', 'FAILED', 'OVERRUN', 'LATE', 'RUNNING', 'WAITING', 'UP'])
/** Sinyal / olay türleri (sunucu `HeartbeatEvaluator.SIGNALS`). */
export const SIGNALS = Object.freeze(['SUCCESS', 'FAIL', 'START', 'MISSED', 'OVERRUN'])
/** Zaman çizelgesi sonuçları. */
export const OUTCOMES = Object.freeze(['on_time', 'late', 'missed', 'failed', 'running', 'pending'])
/** `problems[]` öğeleri. */
export const PROBLEMS = Object.freeze(['LATE', 'FAIL', 'OVERRUN'])
/** Uç hata kodları (sunucu `HeartbeatPingController` + anahtar uçları + anahtarı yeniden gösterme `HeartbeatKeyRevealController`). */
export const ERROR_CODES = Object.freeze([
  'HEARTBEAT_KEY_MISSING', 'HEARTBEAT_UNAUTHORIZED', 'HEARTBEAT_KEY_IN_URL', 'HEARTBEAT_SOURCE_DENIED',
  'HEARTBEAT_UNKNOWN_SIGNAL', 'HEARTBEAT_DISABLED', 'HEARTBEAT_KEY_OWN_TEAM', 'HEARTBEAT_KEY_CHANGED',
  'HEARTBEAT_NO_KEY', 'HEARTBEAT_KEY_NOT_STORED', 'HEARTBEAT_KEY_UNREADABLE',
])
/** Etkinlik kaydı hata nedeni kodları (sunucu `ActivityLogService` / `HeartbeatAlarmText.CODE_*`; i18n `hbm.fail.*`). */
export const REASON_CODES = Object.freeze(['HB_LATE', 'HB_FAIL', 'HB_OVERRUN'])
/** Sorun durumları (kart sarı / kırmızı, varsayılan sıralamada öne). */
export const PROBLEM_STATES = Object.freeze(['FAILED', 'OVERRUN', 'LATE', 'NO_KEY'])

/** Tolerans (grace) hazır seçenekleri (sn) ve sınırlar. */
export const GRACE_PRESETS = Object.freeze([60, 300, 900, 1800, 3600])
export const GRACE_MIN = 30
export const GRACE_MAX = 86400
export const GRACE_DEFAULT = 300
/** En uzun çalışma süresi (sn) sınırları — boş = kapalı. */
export const RUNTIME_MIN = 60
export const RUNTIME_MAX = 86400
export const RUNTIME_DEFAULT = 3600
/** "Çok kısa bitti" en kısa çalışma süresi (sn) sınırları — boş = kapalı (varsayılan; sunucu `MIN_SHORT_RUN_SECONDS` / `MAX_…`). */
export const MIN_RUNTIME_MIN = 1
export const MIN_RUNTIME_MAX = 86400
/** Sinyalin sistemce yeniden yorumlanma gerekçesi (sunucu `HeartbeatEvent.REASON_*`; i18n `hbm.reason.*`). */
export const SIGNAL_REASONS = Object.freeze(['SHORT_RUN'])
/** Reddedilen istek gerekçeleri — sunucu `HeartbeatRejectionRecorder.REASONS` ile AYNI sıra (i18n `hbm.rej.reason.*|fix.*`). */
export const REJECTION_REASONS = Object.freeze(['KEY_MISSING', 'KEY_INVALID', 'KEY_IN_URL', 'SOURCE_DENIED', 'RATE_LIMITED'])
/** İzinli kaynak sayısı tavanı. */
export const MAX_SOURCES = 20
export const NAME_MAX = 200
export const PURPOSE_MAX = 2000
/** Anahtar yenilemede eski anahtarın geçerli kalacağı süre seçenekleri (dk). */
export const OVERLAP_OPTIONS = Object.freeze([0, 60, 1440])
/** Beklenen sinyal aralığının tabanı (sn) — sunucu `ScriptedSchedule.Kind.HEARTBEAT`. */
export const MIN_INTERVAL = 60
export const DEFAULT_INTERVAL = 3600

const isNum = (v) => typeof v === 'number' && Number.isFinite(v)

/** Satırın bilinen durumu ya da null (bilinmeyen / eksik → null; asla "UP" sayılmaz). */
export function stateOf(m) {
  const s = typeof m?.state === 'string' ? m.state : null
  return s && STATES.includes(s) ? s : null
}

/** Durum etiketinin i18n anahtarı. Bilinmeyen durum `hbm.stateUnknown` (ham kod gösterilmez). */
export function stateLabelKey(m) {
  if (m?.active === false) return 'hbm.state.PAUSED'
  const s = stateOf(m)
  return s ? `hbm.state.${s}` : 'hbm.stateUnknown'
}

/** Açık alarm var mı? Sunucunun `open_alerts` sayısı (eski kartların `active_alarm` alanı da okunur). */
export function hasOpenAlarm(m) {
  if (!m) return false
  if (m.active_alarm === true) return true
  const n = Number(m.open_alerts)
  return Number.isFinite(n) && n > 0
}

/** Açık alarmın seviyesi (CRITICAL / HIGH / WARNING) ya da null. */
export function alarmLevelOf(m) {
  const v = m?.open_alert_level ?? m?.alarm_level ?? null
  return typeof v === 'string' && v ? v : null
}

/**
 * Liste satırını kart ailesinin ortak alanlarıyla zenginleştirir (MonitorAlarmIcon / sayımlar `active_alarm` +
 * `alarm_level` okur). Satırı değiştirmez; alanlar zaten doğruysa AYNI nesne döner (kart belleği bozulmaz).
 * Anahtar (`key`) satıra asla girmez — yanlışlıkla gelmişse düşer.
 */
export function normalizeRow(m) {
  if (!m || typeof m !== 'object') return m
  const alarm = hasOpenAlarm(m)
  const level = alarm ? alarmLevelOf(m) : null
  const hasKey = Object.prototype.hasOwnProperty.call(m, 'key')
  if (m.active_alarm === alarm && (m.alarm_level ?? null) === level && !hasKey) return m
  const out = { ...m, active_alarm: alarm, alarm_level: level }
  if (hasKey) delete out.key
  return out
}

/** Satır listesini normalleştirir (değişmeyen satırlar aynı nesne). */
export function normalizeRows(list) {
  return Array.isArray(list) ? list.map(normalizeRow) : []
}

/**
 * Kart / detay durum sözlüğü (`up | warn | down | unknown`):
 *  - down: açık alarm ve seviyesi KRİTİK (varsayılan sıralamayla aynı kural — `monitorSort` heartbeat);
 *  - warn: başarısız / süre aşımı / gecikmiş / anahtarsız ya da kritik olmayan açık alarm;
 *  - up: YALNIZ anahtar var, son başarılı sinyal ZAMANINDA ve durum UP (ya da önceki çalışması zamanında olan RUNNING);
 *  - unknown: duraklatılmış, ilk sinyal bekleniyor, eksik / bilinmeyen durum. Bilinmeyen asla yeşil değildir.
 */
export function statusKey(m) {
  if (!m || m.active === false) return 'unknown'
  if (hasOpenAlarm(m) && alarmLevelOf(m) === 'CRITICAL') return 'down'
  const s = stateOf(m)
  if (s && PROBLEM_STATES.includes(s)) return 'warn'
  if (hasOpenAlarm(m)) return 'warn'
  const onTime = m.has_key === true && !!m.last_success_at && m.last_success_late !== true
  if ((s === 'UP' || s === 'RUNNING') && onTime) return 'up'
  return 'unknown'
}

/** Sinyal etiketi anahtarı (`hbm.signal.*`; bilinmeyen → `hbm.signalUnknown`). */
export function signalLabelKey(sig) {
  return typeof sig === 'string' && SIGNALS.includes(sig) ? `hbm.signal.${sig}` : 'hbm.signalUnknown'
}

/**
 * Sonuç → i18n anahtar parçası. Sunucu adı `failed` anahtarda KULLANILMAZ: `errorMessageQuality` kapısı adında "failed"
 * geçen her anahtarı hata iletisi sayar (≥ 25 karakter) — oysa bu bir rozet etiketi.
 */
const OUTCOME_KEY = Object.freeze({ on_time: 'onTime', late: 'late', missed: 'missed', failed: 'jobFail', running: 'running', pending: 'pending' })

/** Zaman çizelgesi sonuç etiketi anahtarı (`hbm.outcome.*`; bilinmeyen → `hbm.outcomeUnknown`). */
export function outcomeLabelKey(o) {
  return typeof o === 'string' && OUTCOMES.includes(o) ? `hbm.outcome.${OUTCOME_KEY[o]}` : 'hbm.outcomeUnknown'
}

/** Sonucun tonu (şerit / rozet): on_time iyi, running / pending nötr, diğerleri sorun. */
export function outcomeTone(o) {
  if (o === 'on_time') return 'up'
  if (o === 'late') return 'warn'
  if (o === 'missed' || o === 'failed') return 'down'
  return 'unknown'
}

/** Uç hata kodunun açıklama anahtarı (`hbm.err.*`) ya da null. */
export function errorTextKey(code) {
  return typeof code === 'string' && ERROR_CODES.includes(code) ? `hbm.err.${code}` : null
}

/** Yanıtın HTTP durumu (withStatus gövdesi ya da sayılamaz errorInfo). */
function statusOf(res) {
  const s = res?.status ?? res?.errorInfo?.status
  const n = Number(s)
  return Number.isFinite(n) ? n : null
}
function codeOf(res) {
  return res?.code ?? res?.errorInfo?.code ?? null
}

/** Eski pod / bu sürümde yok: 405 ya da kodu `NOT_FOUND` olan 404 (sözleşme "old-server rule"). */
export function isOldServer(res) {
  if (!res || res.success !== false) return false
  const s = statusOf(res)
  if (s === 405) return true
  return s === 404 && codeOf(res) === 'NOT_FOUND'
}

/** İzleme silinmiş: kodsuz 404. */
export function isGone(res) {
  if (!res || res.success !== false) return false
  return statusOf(res) === 404 && !codeOf(res)
}

// ── Tolerans / çalışma süresi / izinli kaynaklar ─────────────────────────────────────────────────────────

/** Tolerans alanı sorunu: `required` | `range` | null. */
export function graceProblem(v) {
  if (v === '' || v == null) return 'required'
  const n = Number(v)
  if (!Number.isInteger(n) || n < GRACE_MIN || n > GRACE_MAX) return 'range'
  return null
}

/** En uzun çalışma süresi sorunu (yalnız açıkken): `required` | `range` | null. */
export function runtimeProblem(enabled, v) {
  if (!enabled) return null
  if (v === '' || v == null) return 'required'
  const n = Number(v)
  if (!Number.isInteger(n) || n < RUNTIME_MIN || n > RUNTIME_MAX) return 'range'
  return null
}

/**
 * En kısa çalışma süresi sorunu (yalnız açıkken): `required` | `range` | `not_below_max` | null. `maxSeconds` = en uzun
 * çalışma süresi (açık değilse null) — ikisi birlikte açıksa en kısa < en uzun olmalı (sunucu kuralı).
 */
export function minRuntimeProblem(enabled, v, maxSeconds = null) {
  if (!enabled) return null
  if (v === '' || v == null) return 'required'
  const n = Number(v)
  if (!Number.isInteger(n) || n < MIN_RUNTIME_MIN || n > MIN_RUNTIME_MAX) return 'range'
  const max = Number(maxSeconds)
  if (maxSeconds != null && maxSeconds !== '' && Number.isFinite(max) && max > 0 && n >= max) return 'not_below_max'
  return null
}

/** Gerekçe kodu → i18n anahtarı; bilinmeyen / boş → null (ham kod ekrana düşmez). */
export const signalReasonKey = (code) => (SIGNAL_REASONS.includes(code) ? `hbm.reason.${code}` : null)
/** Ret gerekçesi → metin / ne yapmalı anahtarları; bilinmeyen → genel metin. */
export const rejectionReasonKey = (code) => (REJECTION_REASONS.includes(code) ? `hbm.rej.reason.${code}` : 'hbm.rej.reason.other')
export const rejectionFixKey = (code) => (REJECTION_REASONS.includes(code) ? `hbm.rej.fix.${code}` : 'hbm.rej.fix.other')

/**
 * Son 1 saatteki reddedilen istek sayısı: sayı ≥ 0 ya da BİLİNMİYOR (null). Alan YOKSA (eski sunucu / okunamadı) null —
 * "ret yok" demek değildir; kart / detay uyarısı yalnız bilinen bir sayı > 0 iken çizilir.
 */
export function rejectionsLastHour(m) {
  if (!m || !Object.prototype.hasOwnProperty.call(m, 'rejections_1h')) return null
  const n = Number(m.rejections_1h)
  return Number.isFinite(n) && n >= 0 ? Math.floor(n) : null
}

/** TagInput CSV → kaynak listesi (kırpılmış, küçük harf, tekrar yok, sıra korunur). */
export function parseSources(csv) {
  const out = []
  for (const part of String(csv ?? '').split(',')) {
    const s = normalizeIp(part)
    if (s && !out.includes(s)) out.push(s)
  }
  return out
}

/** Kaynak listesi → TagInput CSV. */
export function sourcesToCsv(list) {
  return Array.isArray(list) ? list.map((s) => String(s ?? '').trim()).filter(Boolean).join(', ') : ''
}

/**
 * İzinli kaynak listesinin sorunu: `{ code: 'too_many' }` ya da `{ code: 'invalid', entry, index }` ya da null.
 * Kural sunucunun (`alarmfeed/IpAllowList`) okumasıyla aynı: noktalı IPv4 (baştaki sıfır yok), IPv6, CIDR.
 */
export function sourcesProblem(list) {
  const arr = Array.isArray(list) ? list : []
  if (arr.length > MAX_SOURCES) return { code: 'too_many' }
  for (let i = 0; i < arr.length; i++) {
    if (!isValidIpEntry(arr[i])) return { code: 'invalid', entry: String(arr[i]), index: i }
  }
  return null
}

// ── Anahtar yanıtı ──────────────────────────────────────────────────────────────────────────────────────

/**
 * Oluşturma / yenileme yanıtından anahtarı ve satırı ayırır. İki biçim okunur: anahtar zarfın kökünde
 * (`{ success, key, data: row }`) ya da `data` içinde (`{ success, data: { key, key_hint, …, data: row } }`).
 * Dönen `row` içinde `key` YOKTUR (listeye / detaya giden kopya anahtar taşımaz).
 * @returns {{ key: string|null, row: object|null, keyHint: string|null, prevExpiresAt: string|null, keyCreatedAt: string|null }}
 */
export function extractKeyResponse(res) {
  const empty = { key: null, row: null, keyHint: null, prevExpiresAt: null, keyCreatedAt: null }
  if (!res || res.success === false) return empty
  const d = res.data && typeof res.data === 'object' ? res.data : null
  const nested = d && typeof d.key === 'string' && d.data && typeof d.data === 'object' ? d : null
  const holder = nested || res
  const key = typeof holder.key === 'string' && holder.key ? holder.key
    : (d && typeof d.key === 'string' && d.key ? d.key : null)
  let row = nested ? nested.data : (d && d.id != null ? d : null)
  if (row && Object.prototype.hasOwnProperty.call(row, 'key')) {
    row = { ...row }
    delete row.key
  }
  return {
    key,
    row,
    keyHint: holder.key_hint ?? row?.key_hint ?? null,
    prevExpiresAt: holder.prev_key_expires_at ?? row?.prev_key_expires_at ?? null,
    keyCreatedAt: holder.key_created_at ?? row?.key_created_at ?? null,
  }
}

// ── Bağlantı adresi ve örnekler ─────────────────────────────────────────────────────────────────────────

/**
 * Ping adresi tam URL'ye çevrilir: sunucu `site.monitor.app.base-url` tanımlı değilse yalnız yol döner — o zaman
 * tarayıcının kökü (SiteMonitor'ün adresi) eklenir. `relative` = adres göreliydi (ekranda not düşülür).
 */
export function absolutePingUrl(pingUrl, origin = (typeof window !== 'undefined' ? window.location.origin : '')) {
  const s = typeof pingUrl === 'string' ? pingUrl.trim() : ''
  if (!s) return { url: '', relative: false }
  if (/^https?:\/\//i.test(s)) return { url: s, relative: false }
  const base = String(origin || '').replace(/\/+$/, '')
  return { url: `${base}${s.startsWith('/') ? '' : '/'}${s}`, relative: true }
}

// ── Zaman ──────────────────────────────────────────────────────────────────────────────────────────────

/** Bir an geçti mi (geçerli değilse null). */
export function isPast(iso, now = Date.now()) {
  const at = zonedMs(iso)
  return Number.isFinite(at) ? at <= now : null
}

/** Önceki anahtarın örtüşmesi hâlâ sürüyor mu? */
export function overlapActive(m, now = Date.now()) {
  const at = zonedMs(m?.prev_key_expires_at)
  return Number.isFinite(at) && at > now
}

/** Süre (sn) → hazır seçenek mi? */
export function isGracePreset(sec) {
  return GRACE_PRESETS.includes(Number(sec))
}

/** Çalışma süresi (ms) var mı. */
export const hasDuration = (ms) => isNum(ms) && ms >= 0

/**
 * Saatlik sinyal şeridi (son 24 saat) — paylaşılan mini trend yanıtının saat kovalarından (`buckets[{t,n,fail}]`):
 * sinyal yoksa `none` (gri — günlük bir iş için olağan), hata / geç / kaçırma varsa `bad`, hepsi zamanındaysa `good`.
 * Sunucunun `ok` kuralı: zamanında SUCCESS = iyi; geç SUCCESS / FAIL / MISSED / OVERRUN = kötü; START sayılmaz.
 * @returns {Array<{ t: string, n: number, fail: number, tone: 'good'|'bad'|'none' }>} en çok 24 öğe (eskiden yeniye)
 */
export function signalStrip(spark) {
  const buckets = Array.isArray(spark?.buckets) ? spark.buckets : []
  return buckets.slice(-24).map((b) => {
    const n = Number(b?.n) || 0
    const fail = Number(b?.fail) || 0
    return { t: String(b?.t ?? ''), n, fail, tone: n === 0 ? 'none' : fail > 0 ? 'bad' : 'good' }
  })
}

/** Sunucu alan anahtarı → formun alan anahtarı (`allowed_sources[3]` → `allowed_sources`, camelCase → snake). */
const SERVER_FIELD_ALIAS = { teamId: 'team_id', groupName: 'group_name', intervalSeconds: 'interval_seconds', graceSeconds: 'grace_seconds',
  maxRuntimeSeconds: 'max_runtime_seconds', minRuntimeSeconds: 'min_runtime_seconds', allowedSources: 'allowed_sources' }
export function formFieldOf(key) {
  const k = String(key || '')
  const base = k.replace(/\[\d+\]$/, '')
  return SERVER_FIELD_ALIAS[base] || base
}
