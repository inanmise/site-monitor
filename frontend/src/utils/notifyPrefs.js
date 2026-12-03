/**
 * Kişisel bildirim gösterim tercihleri (D2, 2026-12-03 — öneri 5): ikisi de AYRI ve VARSAYILAN KAPALI.
 *
 *   - `sm.notify.title` = '1' → sekme başlığında okunmamış bildirim sayısı: "(3) Sertifika Panosu · SiteMonitor".
 *     Belge başlığının TEK yazarı `hooks/usePageMeta` — ön eki orada ekler (favicon / logo kuralına dokunulmaz).
 *   - `sm.notify.desktop` = `{"on":true,"minLevel":"CRITICAL"}` → masaüstü bildirimi: yalnız sekme gizliyken, yalnız YENİ
 *     alarm açılışı (`alert_open`) bildirim kutusu öğeleri, seçilen en düşük seviye (varsayılan KRİTİK), öğe anahtarı başına
 *     bir kez (okundu kümesi + `sm.notify.shown:<kullanıcı>` — sekmeler arası tekrar yok; tarayıcı `tag` ile de birleştirir),
 *     kişisel push sessiz saatine uyar (pencerede ertelenen seviye gösterilmez). Tıklama alarmı açar.
 *
 * İkisi de kişisel tercih aynasıyla sunucuya gider (userPrefsModel.LOCAL_PREF_KEYS) ve kişisel depodadır (çıkışta silinir,
 * personalStorage `sm.notify.`). İzin YALNIZ kişi tercihi açarken (kullanıcı hareketiyle) istenir. Ek sunucu ucu YOK —
 * mevcut bildirim kutusu yoklaması (`/api/me/inbox`) kullanılır; masaüstü bildirimi açıkken o yoklama gizli sekmede de sürer.
 * Kapalıyken davranış bugünküyle aynıdır.
 */

export const TITLE_PREF_KEY = 'sm.notify.title'
export const DESKTOP_PREF_KEY = 'sm.notify.desktop'
/** Gösterilen bildirimlerin anahtarları — kişisel, YALNIZ bu tarayıcı (aynalanmaz), kullanıcıya göre. */
export const SHOWN_KEY_PREFIX = 'sm.notify.shown:'
/** Görünür bir sekmenin son "ben buradayım" damgası (ms) — başka sekme görünürken gizli sekme bildirmez. */
export const VISIBLE_STAMP_KEY = 'sm.notify.visibleAt'
export const NOTIFY_LEVELS = Object.freeze(['CRITICAL', 'HIGH', 'WARNING'])
const LEVEL_RANK = { CRITICAL: 3, HIGH: 2, WARNING: 1 }
export const SHOWN_MAX = 500
/** Görünür sekme damgası bu kadar yeniyse (ms) bildirim gösterilmez — görünür sekme her 30 sn'de bir yazar. */
export const VISIBLE_FRESH_MS = 45_000
const EVENT = 'sm:notify-prefs'

const store = () => { try { return globalThis.localStorage || null } catch { return null } }
const readRaw = (k) => { try { return store()?.getItem(k) ?? null } catch { return null } }

/** Ham değer → masaüstü tercihi (bozuk / bilinmeyen = kapalı, seviye varsayılanı KRİTİK). */
export function parseDesktopPref(raw) {
  let v = null
  try { v = raw ? JSON.parse(raw) : null } catch { v = null }
  const minLevel = v && NOTIFY_LEVELS.includes(v.minLevel) ? v.minLevel : 'CRITICAL'
  return { on: !!(v && v.on === true), minLevel }
}

let cache = { titleRaw: undefined, desktopRaw: undefined, value: null }
/** Anlık tercihler (useSyncExternalStore için KARARLI nesne: ham değerler değişmedikçe aynı nesne döner). */
export function getNotifyPrefs() {
  const titleRaw = readRaw(TITLE_PREF_KEY)
  const desktopRaw = readRaw(DESKTOP_PREF_KEY)
  if (cache.value && cache.titleRaw === titleRaw && cache.desktopRaw === desktopRaw) return cache.value
  cache = { titleRaw, desktopRaw, value: { title: titleRaw === '1', desktop: parseDesktopPref(desktopRaw) } }
  return cache.value
}
export const getTitlePref = () => getNotifyPrefs().title

/** Abone: aynı sekmedeki yazımlar (olay) + başka sekme (storage) — sunucudan gelen tercih App'te `notifyPrefsChanged`. */
export function subscribeNotifyPrefs(cb) {
  if (typeof window === 'undefined') return () => {}
  const onStorage = (e) => { if (!e.key || e.key.startsWith('sm.notify.')) cb() }
  window.addEventListener(EVENT, cb)
  window.addEventListener('storage', onStorage)
  return () => { window.removeEventListener(EVENT, cb); window.removeEventListener('storage', onStorage) }
}
export function notifyPrefsChanged() {
  try { window.dispatchEvent(new Event(EVENT)) } catch { /* ortam yok */ }
}

export function setTitlePref(on) {
  try { if (on) store()?.setItem(TITLE_PREF_KEY, '1'); else store()?.removeItem(TITLE_PREF_KEY) } catch { /* kapalı depo */ }
  notifyPrefsChanged()
}
export function setDesktopPref({ on, minLevel }) {
  const lvl = NOTIFY_LEVELS.includes(minLevel) ? minLevel : 'CRITICAL'
  try {
    // Kapalı + varsayılan seviye = anahtar yok (bugünkü durum); kapalı ama seviye seçilmişse seçim korunur
    if (!on && lvl === 'CRITICAL') store()?.removeItem(DESKTOP_PREF_KEY)
    else store()?.setItem(DESKTOP_PREF_KEY, JSON.stringify({ on: !!on, minLevel: lvl }))
  } catch { /* kapalı depo */ }
  notifyPrefsChanged()
}

/**
 * Tarayıcı desteği / izin: 'unsupported' (Notification API yok ya da güvenli bağlam değil), yoksa
 * `Notification.permission` ('default' | 'granted' | 'denied').
 */
export function notificationSupport(win = typeof window !== 'undefined' ? window : null) {
  try {
    if (!win || !('Notification' in win) || win.isSecureContext === false) return 'unsupported'
    const p = win.Notification.permission
    return p === 'granted' || p === 'denied' ? p : 'default'
  } catch { return 'unsupported' }
}

/** İzin ister (YALNIZ kullanıcı hareketinden çağrılır). → 'granted' | 'denied' | 'default' | 'unsupported'. */
export async function requestNotificationPermission(win = typeof window !== 'undefined' ? window : null) {
  if (notificationSupport(win) === 'unsupported') return 'unsupported'
  try {
    const r = await win.Notification.requestPermission()
    return r === 'granted' || r === 'denied' ? r : 'default'
  } catch { return notificationSupport(win) }
}

// ── Sessiz saat (backend QuietHours aynası: Europe/Istanbul sabit UTC+3, gece yarısını geçebilir, gün süzgeci
//    pencerenin BAŞLADIĞI güne, minLevel HIGH → yalnız UYARI, CRITICAL → UYARI + YÜKSEK ertelenir, KRİTİK asla) ──
const DAYS = ['MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT', 'SUN']
const HHMM = /^([01]\d|2[0-3]):([0-5]\d)$/
const ISTANBUL_OFFSET_MS = 3 * 3_600_000

let quietWindow = null
/** App /me `push_quiet` değerini bildirir (start, end, days, min_level). */
export function setQuietWindow(pushQuiet) { quietWindow = pushQuiet || null }
export function getQuietWindow() { return quietWindow }

/** Bu seviye `now` anında kişisel sessiz saatte ERTELENİR mi (o zaman masaüstü bildirimi de gösterilmez). */
export function quietDefers(pushQuiet, level, now = Date.now()) {
  const lv = String(level || '').toUpperCase()
  if (lv === 'CRITICAL' || !pushQuiet) return false
  const s = HHMM.exec(String(pushQuiet.start || '').trim())
  const e = HHMM.exec(String(pushQuiet.end || '').trim())
  if (!s || !e) return false
  const startMin = Number(s[1]) * 60 + Number(s[2])
  const endMin = Number(e[1]) * 60 + Number(e[2])
  if (startMin === endMin) return false
  const rawDays = Array.isArray(pushQuiet.days) ? pushQuiet.days : String(pushQuiet.days || '').split(',')
  const tokens = rawDays.map((d) => String(d).trim().toUpperCase()).filter(Boolean)
  const days = new Set(tokens.filter((d) => DAYS.includes(d)))
  if (tokens.length && !days.size) return false   // bozuk gün listesi = pencere YOK (sunucu kuralı)
  const minLevel = String(pushQuiet.min_level ?? pushQuiet.minLevel ?? '').toUpperCase() === 'CRITICAL' ? 'CRITICAL' : 'HIGH'
  if ((LEVEL_RANK[lv] || 1) >= LEVEL_RANK[minLevel]) return false
  const local = new Date(now + ISTANBUL_OFFSET_MS)
  const minuteOfDay = local.getUTCHours() * 60 + local.getUTCMinutes()
  const dow = (local.getUTCDay() + 6) % 7   // 0 = Pazartesi
  const dayOk = (offset) => !days.size || days.has(DAYS[(dow - offset + 7) % 7])
  if (endMin > startMin) return dayOk(0) && minuteOfDay >= startMin && minuteOfDay < endMin
  // Gece yarısını geçen pencere: bugün başlayan (start ≤ şimdi) ya da dün başlayan (şimdi < end)
  return (dayOk(0) && minuteOfDay >= startMin) || (dayOk(1) && minuteOfDay < endMin)
}

/** Seviye en düşük seçilen seviyeye ulaşıyor mu (KRİTİK > YÜKSEK > UYARI; bilinmeyen seviye = UYARI). */
export function levelPasses(level, minLevel) {
  return (LEVEL_RANK[String(level || '').toUpperCase()] || 1) >= (LEVEL_RANK[minLevel] || 3)
}

/**
 * Hangi öğeler için masaüstü bildirimi gösterilir (saf): yalnız `alert_open`, seviye eşiği, ilk yüklemedeki öğeler
 * (`baseline`) değil, okunmuş / temizlenmiş / gösterilmiş değil, sessiz saatte ertelenmiyor. Ertelenenler `skipped`.
 */
export function pickNotifications(items, { minLevel, baseline, seen, dismissed, shown, quiet, now = Date.now() }) {
  const show = []
  const skipped = []
  for (const it of items || []) {
    if (!it || it.kind !== 'alert_open' || !it.key) continue
    if (baseline?.has(it.key) || seen?.has(it.key) || dismissed?.has(it.key) || shown?.has(it.key)) continue
    if (!levelPasses(it.level, minLevel)) continue
    if (quietDefers(quiet, it.level, now)) { skipped.push(it); continue }
    show.push(it)
  }
  return { show, skipped }
}

/** Sekme başlığı ön eki: "(3) " / "(99+) " — kapalıysa ya da sayı yoksa boş. */
export function titlePrefix(on, count) {
  const n = Number(count)
  if (!on || !Number.isFinite(n) || n <= 0) return ''
  return `(${n > 99 ? '99+' : Math.floor(n)}) `
}

// ── Gösterilenler kümesi (kullanıcıya göre, kişisel) ──
export function readShown(username) {
  try {
    const raw = JSON.parse(store()?.getItem(SHOWN_KEY_PREFIX + String(username || '')) || '[]')
    return new Set(Array.isArray(raw) ? raw.filter((x) => typeof x === 'string') : [])
  } catch { return new Set() }
}
export function addShown(username, keys) {
  const cur = [...readShown(username)]
  for (const k of keys) if (!cur.includes(k)) cur.push(k)
  try { store()?.setItem(SHOWN_KEY_PREFIX + String(username || ''), JSON.stringify(cur.slice(-SHOWN_MAX))) } catch { /* kota */ }
}

/** Bu sekme görünür: ortak damgayı yazar ve yazılan değeri döner (sekme gizlenince {@link clearTabVisible} için). */
export function markTabVisible(now = Date.now()) {
  const v = String(now)
  try { store()?.setItem(VISIBLE_STAMP_KEY, v) } catch { /* kota */ }
  return v
}
/**
 * Sekme gizlendi: damgayı son yazan BU sekmeyse siler — yoksa kendi taze damgası (≤ 30 sn eski) gizlendikten sonraki
 * ilk yoklamada "başka bir sekme görünür" sanılır ve yeni alarm bildirilmeden tabana katılırdı. Başka sekme daha sonra
 * yazdıysa (değer farklı) dokunulmaz.
 */
export function clearTabVisible(ownStamp) {
  if (!ownStamp) return
  try { if (store()?.getItem(VISIBLE_STAMP_KEY) === ownStamp) store()?.removeItem(VISIBLE_STAMP_KEY) } catch { /* yok */ }
}
/** Başka (ya da bu) sekme son 45 sn içinde görünür müydü. */
export function anyTabRecentlyVisible(now = Date.now()) {
  const v = Number(readRaw(VISIBLE_STAMP_KEY))
  return Number.isFinite(v) && v > 0 && now - v >= 0 && now - v < VISIBLE_FRESH_MS
}

// ── Okunmamış sayı veri yolu (bildirim kutusu → usePageMeta) ──
const unreadByInstance = new Map()
const unreadListeners = new Set()
let unreadValue = 0
export function publishInboxUnread(instanceId, count) {
  if (count == null) unreadByInstance.delete(instanceId)
  else unreadByInstance.set(instanceId, Math.max(0, Number(count) || 0))
  const next = unreadByInstance.size ? Math.max(...unreadByInstance.values()) : 0
  if (next === unreadValue) return
  unreadValue = next
  unreadListeners.forEach((f) => { try { f() } catch { /* yoksay */ } })
}
export const getInboxUnread = () => unreadValue
export function subscribeInboxUnread(cb) { unreadListeners.add(cb); return () => unreadListeners.delete(cb) }
