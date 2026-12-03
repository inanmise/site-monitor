/**
 * Sayfa başlığı + meta açıklaması (2026-10-08, kullanıcı isteği: "her sayfada meta başlığı ve açıklaması olsun").
 *
 * Metinler i18n'de: sekmeler `meta.tab.<sekme>.title|description`, sekme dışı ekranlar (giriş, oturum bildirimleri,
 * 404…) `meta.page.<ad>.title|description` — TR ve EN birlikte. Tarayıcı sekmesindeki başlık
 * "<Sayfa> · <marka>" biçimindedir; marka beyaz-etiket `tab_title` (yoksa `app_name`, o da yoksa "SiteMonitor").
 * Kapı: test/pageMeta-gate.test.js (her VALID_TABS anahtarında iki dilde başlık ≤ 60, açıklama 50–160 karakter).
 */

export const META_BRAND = 'SiteMonitor'
export const META_SEPARATOR = ' · '
/** Tam başlık ("<Sayfa> · SiteMonitor") üst sınırı — arama motoru/sekme kesme sınırı. */
export const META_TITLE_MAX = 60
export const META_DESCRIPTION_MIN = 50
export const META_DESCRIPTION_MAX = 160

/** Sekme dışı ekranlar. */
export const META_PAGES = Object.freeze([
  'loading', 'login', 'sessionExpired', 'accountInactive', 'maintenance', 'changePassword', 'notFound', 'restricted',
  // Kanal raporlarının Görsel paneli penceresi (2026-10-18, ?tab=channelreports&te_view=images)
  'imagesPanel',
  // Nöbet rutini Görsel paneli penceresi (2026-12-03, ?tab=oncallroutines&or_view=images)
  'routineImagesPanel',
  // Aktivite ayrıntı sayfası (?tab=activity&act=<id>) ve izleme zaman çizelgesi (?tab=activity&amon=<TYPE>:<id>) — 2026-11-05
  'activityDetail', 'activityTimeline',
])

export const tabMetaKey = (tab) => `meta.tab.${tab}`
export const pageMetaKey = (page) => `meta.page.${page}`

/** "<Sayfa> · <marka>"; sayfa adı yoksa yalnız marka. */
export function formatTitle(pageTitle, brand) {
  const b = String(brand ?? '').trim() || META_BRAND
  const p = String(pageTitle ?? '').trim()
  return p ? `${p}${META_SEPARATOR}${b}` : b
}

/**
 * App'in o anki durumundan meta anahtarı. Öncelik giriş sayfasındaki bildirimlerle aynı: pasif hesap > bakım >
 * oturum süresi doldu > düz giriş.
 */
export function appMetaKey({
  authChecked, user, mustChangePwd, tab, validTabs, restricted = false,
  accountInactive = false, maintenance = false, sessionExpired = false, imagesPanel = false,
  routineImagesPanel = false,
}) {
  if (!authChecked) return pageMetaKey('loading')
  if (!user) {
    if (accountInactive) return pageMetaKey('accountInactive')
    if (maintenance) return pageMetaKey('maintenance')
    if (sessionExpired) return pageMetaKey('sessionExpired')
    return pageMetaKey('login')
  }
  if (mustChangePwd) return pageMetaKey('changePassword')
  if (imagesPanel) return pageMetaKey('imagesPanel')
  if (routineImagesPanel) return pageMetaKey('routineImagesPanel')
  if (!validTabs?.has?.(tab)) return pageMetaKey('notFound')
  if (restricted) return pageMetaKey('restricted')
  return tabMetaKey(tab)
}

/**
 * Alt sayfa başlığı (2026-11-05, aktivite inceleme FR D16): bir sekmenin içindeki rota (Aktivite → ayrıntı sayfası,
 * izleme zaman çizelgesi) kendi başlığını İSTER, YAZMAZ — tek yazar `usePageMeta` kalır. Değer `{ tab, key, name }`:
 * `tab` etkin sekmeyken `usePageMeta` sekmenin anahtarı yerine `key`'i (`meta.page.<ad>`) kullanır; `name` verilirse
 * başlık "<name> — <sayfa>". Sekme sökülünce (ya da liste rotasına dönünce) null.
 */
let subPageMeta = null
const subPageListeners = new Set()
export function setSubPageMeta(value) {
  const next = value && value.tab && value.key ? { tab: String(value.tab), key: String(value.key), name: value.name ? String(value.name) : null } : null
  const cur = subPageMeta
  if (cur === next || (cur && next && cur.tab === next.tab && cur.key === next.key && cur.name === next.name)) return
  subPageMeta = next
  subPageListeners.forEach((fn) => { try { fn() } catch { /* dinleyici hatası yazımı durdurmaz */ } })
}
export const getSubPageMeta = () => subPageMeta
export function subscribeSubPageMeta(fn) {
  subPageListeners.add(fn)
  return () => subPageListeners.delete(fn)
}

/**
 * Başlık ve açıklamayı belgeye yazar. `<meta name="description">` yoksa oluşturulur (index.html'de var; testler ve
 * harness sayfaları için savunmacı). Değişmeyen değer yeniden yazılmaz.
 */
export function applyPageMeta(title, description, doc = globalThis.document) {
  if (!doc) return
  if (title && doc.title !== title) doc.title = title
  if (description == null) return
  let tag = doc.head?.querySelector('meta[name="description"]')
  if (!tag) {
    tag = doc.createElement('meta')
    tag.setAttribute('name', 'description')
    doc.head?.appendChild(tag)
  }
  if (tag.getAttribute('content') !== description) tag.setAttribute('content', description)
}
