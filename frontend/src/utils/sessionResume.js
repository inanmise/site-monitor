/**
 * "Kaldığınız yere dönün" (2026-12-03, D1): oturum düşünce (401 → /?session=expired), hareketsizlik çıkışında ya da
 * yönlendirmeden hemen önce kişinin bulunduğu sayfa (yalnız AYNI KÖKENLİ GÖRELİ yol + sorgu: `/?tab=…`) bu sekmenin
 * sessionStorage'ına, sahibinin özetiyle (kullanıcı adı yazılmaz — {@link activityUserKey}) yazılır. Aynı kişi yeniden
 * girince ve adreste başka bir derin bağlantı yoksa uygulama "Kaldığınız yere dönün: <sayfa>" şeridini gösterir — TEK TIK,
 * kendiliğinden yönlendirme YOK. Başka biri girerse kayıt silinir; elle çıkışta silinir; 12 saatten eskisi yok sayılır.
 *
 * <p>Açık yönlendirme yok: yol yalnız uygulama kabuğu (`/`, `/index.html` — {@link isKnownAppPath}) + bilinen sekme
 * ({@link VALID_TABS}); şema / alan / `//` / ters bölü taşıyan hiçbir değer yazılmaz, okunurken de yeniden denetlenir.
 * Döngü sigortası (`claimExpiredRedirect`) değişmez — bu modül yalnız yazar / okur, yönlendirmez.
 */
import { VALID_TABS, isKnownAppPath } from './appRoutes.js'
import { activityUserKey } from './crossTabActivity.js'
import { storageOwner } from './personalStorage.js'

export const RESUME_KEY = 'sm.session.resume'
export const RESUME_VERSION = 1
/** Bu süreden eski kayıt teklif edilmez (gece bırakılan sekme sabah başka iş için açılır). */
export const RESUME_MAX_AGE_MS = 12 * 60 * 60 * 1000
/** Yol + sorgu üst sınırı (adres çubuğu sınırlarının çok altında; daha uzunu yazılmaz). */
export const RESUME_PATH_MAX = 2000
/** Tek kullanımlık parametreler — dönüşte yeniden tetiklenmesin. `act` yalnız `ack` değerinde (Aktivite `act=<id>` korunur). */
export const RESUME_ONE_SHOT_PARAMS = ['session', 'n_call', 'open']
/** Ayrı pencere kipleri (görsel panelleri) — ana sekmeye "dönülecek yer" değildir. */
export const RESUME_PANEL_MODES = [['te_view', 'images'], ['or_view', 'images']]

function session() {
  try { return globalThis.sessionStorage || null } catch { return null }
}

/**
 * Göreli yolu doğrular ve sadeleştirir: `{ path, tab, params }` ya da null. Kabul: yalnız `/`-ile başlayan, `//` ve `\`
 * içermeyen, uygulama kabuğu yolu; `tab` bilinen bir sekme (sekmesiz yol = Pano = dönülecek yer yok → null).
 */
export function resumeTarget(rawPath) {
  const raw = String(rawPath ?? '')
  if (!raw.startsWith('/') || raw.startsWith('//') || raw.includes('\\') || raw.length > RESUME_PATH_MAX * 2) return null
  let url
  try { url = new URL(raw, 'http://resume.invalid') } catch { return null }
  if (url.origin !== 'http://resume.invalid' || !isKnownAppPath(url.pathname)) return null
  const sp = url.searchParams
  const tab = sp.get('tab')
  if (!tab || !VALID_TABS.has(tab)) return null
  if (RESUME_PANEL_MODES.some(([k, v]) => sp.get(k) === v)) return null
  for (const k of RESUME_ONE_SHOT_PARAMS) sp.delete(k)
  if (sp.get('act') === 'ack') sp.delete('act')
  // Yalın Pano (`?tab=dashboard` başka paramsız) varsayılan açılış — dönülecek bir yer değil
  if (tab === 'dashboard' && [...sp.keys()].every((k) => k === 'tab')) return null
  const qs = sp.toString()
  const path = `/?${qs}`
  if (path.length > RESUME_PATH_MAX) return null
  const params = {}
  for (const [k, v] of sp.entries()) if (k !== 'tab' && !(k in params)) params[k] = v
  return { path, tab, params }
}

/**
 * Bulunulan sayfayı kaydeder (401 / hareketsizlik çıkışı öncesi). Sahip bilinmiyorsa (giriş yapılmamış) ya da yol
 * dönülecek bir sayfa değilse yazılmaz. Asla atmaz.
 * @returns {boolean} yazıldı mı
 */
export function rememberResume({ owner = storageOwner(), now = Date.now(), href } = {}) {
  try {
    const u = activityUserKey(owner)
    if (!u) return false
    const loc = href != null ? href : `${globalThis.location?.pathname ?? '/'}${globalThis.location?.search ?? ''}`
    const target = resumeTarget(loc)
    const s = session()
    if (!target || !s) return false
    s.setItem(RESUME_KEY, JSON.stringify({ v: RESUME_VERSION, u, path: target.path, at: now }))
    return true
  } catch {
    return false
  }
}

export function clearResume() {
  try { session()?.removeItem(RESUME_KEY) } catch { /* depolama kapalı */ }
}

/** Kaydı okur ve doğrular (sürüm, yaş, yol). Bozuk / eski kayıt null (ve silinir). */
export function readResume(now = Date.now()) {
  const s = session()
  if (!s) return null
  let rec = null
  try { rec = JSON.parse(s.getItem(RESUME_KEY) || 'null') } catch { rec = null }
  if (!rec) return null
  const at = Number(rec.at)
  const target = rec.v === RESUME_VERSION && typeof rec.u === 'string' && Number.isFinite(at) && at <= now + 60_000
    && now - at <= RESUME_MAX_AGE_MS ? resumeTarget(rec.path) : null
  if (!target) { clearResume(); return null }
  return { ...target, u: rec.u, at }
}

/** Adreste giriş sonrası açılacak başka bir hedef var mı (`session` dışında herhangi bir param)? */
export function hasDeepLink(search) {
  try {
    const sp = new URLSearchParams(search ?? '')
    for (const k of sp.keys()) if (k !== 'session') return true
    return false
  } catch {
    return true
  }
}

/**
 * Giriş (ya da geçerli oturumla açılış) anı: aynı kişi + adreste başka derin bağlantı yok → `{ path, tab, params }`
 * (kayıt tüketilir: şerit tek seferlik). Başka kişi, derin bağlantı, eski / bozuk kayıt → null ve kayıt silinir.
 */
export function takeResumeForLogin(username, { search = globalThis.location?.search ?? '', now = Date.now() } = {}) {
  const rec = readResume(now)
  if (!rec) return null
  clearResume()
  const u = activityUserKey(username)
  if (!u || rec.u !== u || hasDeepLink(search)) return null
  return { path: rec.path, tab: rec.tab, params: rec.params }
}
