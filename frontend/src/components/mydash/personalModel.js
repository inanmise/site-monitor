/**
 * Kişisel Panom — not ve hızlı bağlantılar kutularının saf kuralları (P-B, 2026-12-24). Sunucu
 * (UserPreferencesService.normalizeWidgetNote / normalizeQuickLinks / validLinkUrl) aynı kuralları uygular; kural dışı
 * değer sunucuda DÜŞER (istek reddedilmez), bu yüzden istemci aynı kuralla süzer ve formda alanın altında söyler.
 */
import { VALID_TABS } from '../../utils/appRoutes.js'

export const NOTE_TYPE = 'note'
export const QUICK_LINKS_TYPE = 'quick_links'
/** Not en çok bu kadar kod noktası — sunucu MAX_NOTE_CHARS ile aynı. */
export const NOTE_MAX = 1000
const NOTE_RAW_MAX = NOTE_MAX * 4
/** Bir kutuda en çok bağlantı — sunucu MAX_QUICK_LINKS ile aynı. */
export const LINKS_MAX = 12
/** Bağlantı adı kutu adı kuralıyla aynı (60 kod noktası; dashSettingsModel.TITLE_MAX — döngüsel içe aktarma olmasın diye kopya). */
export const LINK_LABEL_MAX = 60
export const LINK_URL_MAX = 500
export const LINK_PARAMS_MAX = 10
export const LINK_PARAM_VALUE_MAX = 200
/** Bağlantı hedefi olarak sunulmayan sekmeler (kendisi). */
const NOT_LINKABLE = new Set(['mydash'])
const PARAM_KEY_RE = /^[A-Za-z][A-Za-z0-9_]{0,39}$/
const TAB_RE = /^[a-z][a-z0-9-]{0,39}$/

function forbiddenCp(cp) {
  if (cp <= 0x1f || (cp >= 0x7f && cp <= 0x9f)) return true
  if (cp === 0x2028 || cp === 0x2029) return true
  if (cp >= 0xd800 && cp <= 0xdfff) return true
  if (cp === 0x200e || cp === 0x200f || cp === 0xfeff) return true
  if (cp >= 0x202a && cp <= 0x202e) return true
  if (cp >= 0x2066 && cp <= 0x2069) return true
  return false
}

/** Bağlantı adı → sorun kodu (`empty` | `tooLong` | `invalid`) ya da null — kutu adı kuralı (dashSettingsModel.titleProblem). */
export function labelProblem(raw) {
  const s = String(raw ?? '')
  if (s.length > LINK_LABEL_MAX * 4) return 'tooLong'
  const v = s.trim()
  if (!v) return 'empty'
  let n = 0
  for (const ch of v) {
    if (forbiddenCp(ch.codePointAt(0))) return 'invalid'
    n++
  }
  return n > LINK_LABEL_MAX ? 'tooLong' : null
}

const normalizeLabel = (raw) => (typeof raw === 'string' && !labelProblem(raw) ? raw.trim() : null)

const lfOf = (s) => String(s).replace(/\r\n?/g, '\n')
// Java String.strip() ile aynı küme yeterince yakın: baştaki / sondaki boşluk, sekme, satır sonu
const stripNote = (s) => lfOf(s).replace(/^[\s ]+|[\s ]+$/g, '')

/** Notun kod noktası sayısı (sayaç). */
export function noteLength(raw) {
  if (raw == null) return 0
  let n = 0
  for (const _ of stripNote(raw)) n++  // eslint-disable-line no-unused-vars
  return n
}

/** Not → sorun kodu (`tooLong` | `invalid`) ya da null. Boş not sorun değildir (kutu boş kalır). */
export function noteProblem(raw) {
  if (raw == null) return null
  const s = String(raw)
  if (s.length > NOTE_RAW_MAX) return 'tooLong'
  const v = stripNote(s)
  if (!v) return null
  let n = 0
  for (const ch of v) {
    const cp = ch.codePointAt(0)
    if (cp !== 0x0a && cp !== 0x09 && forbiddenCp(cp)) return 'invalid'
    n++
  }
  return n > NOTE_MAX ? 'tooLong' : null
}

/** Not → saklanacak metin ya da null (boş / kural dışı). */
export function normalizeNote(raw) {
  if (typeof raw !== 'string' || noteProblem(raw)) return null
  const v = stripNote(raw)
  return v || null
}

/** Bağlantı olarak seçilebilen sekmeler (geçerli sekme listesi, Panom hariç), sıra korunur. */
export function linkableTabs() {
  return [...VALID_TABS].filter((tab) => !NOT_LINKABLE.has(tab))
}

/** Sekme geçerli bir bağlantı hedefi mi (bilinen sekme, Panom değil)? */
export function isLinkableTab(tab) {
  return typeof tab === 'string' && TAB_RE.test(tab) && VALID_TABS.has(tab) && !NOT_LINKABLE.has(tab)
}

/**
 * Dış adresin yapı kuralı — sunucu validLinkUrl ile BİREBİR: http(s), ≤ 500, yalnız yazdırılabilir ASCII (boşluk ve
 * `" < > \ \`` yok), yetki bölümü boş değil, `@` (kullanıcı bilgisi) yok, port 1–5 rakam.
 */
export function validLinkUrl(v) {
  if (typeof v !== 'string' || !v || v.length > LINK_URL_MAX) return false
  for (let i = 0; i < v.length; i++) {
    const c = v.charCodeAt(i)
    if (c < 0x21 || c > 0x7e || c === 0x22 || c === 0x3c || c === 0x3e || c === 0x5c || c === 0x60) return false
  }
  const lower = v.toLowerCase()
  let start
  if (lower.startsWith('https://')) start = 8
  else if (lower.startsWith('http://')) start = 7
  else return false
  let end = v.length
  for (let i = start; i < v.length; i++) {
    const ch = v[i]
    if (ch === '/' || ch === '?' || ch === '#') { end = i; break }
  }
  const authority = v.slice(start, end)
  if (!authority || authority.includes('@')) return false
  if (authority.startsWith('[')) {
    const close = authority.indexOf(']')
    if (close < 2) return false
    const rest = authority.slice(close + 1)
    return !rest || /^:\d{1,5}$/.test(rest)
  }
  let host = authority
  const colon = authority.lastIndexOf(':')
  if (colon >= 0) {
    if (!/^\d{1,5}$/.test(authority.slice(colon + 1))) return false
    host = authority.slice(0, colon)
  }
  return !!host && !host.includes(':')
}

/**
 * Kullanıcının yazdığı adres → `{url}` (tarayıcının ayrıştırdığı ASCII biçim: Türkçe harfler kodlanır, alan adı punycode)
 * ya da `{problem}`: `empty` | `scheme` (http/https değil) | `credentials` (kullanıcı adı / parola) | `invalid` | `tooLong`.
 */
export function toLinkUrl(raw) {
  const s = String(raw ?? '').trim()
  if (!s) return { problem: 'empty' }
  if (/\s/.test(s)) return { problem: 'invalid' }
  let u
  try { u = new URL(s) } catch { return { problem: /^[a-z][a-z0-9+.-]*:/i.test(s) && !/^https?:/i.test(s) ? 'scheme' : 'invalid' } }
  const proto = u.protocol.toLowerCase()
  if (proto !== 'http:' && proto !== 'https:') return { problem: 'scheme' }
  if (u.username || u.password) return { problem: 'credentials' }
  const href = u.href
  if (href.length > LINK_URL_MAX) return { problem: 'tooLong' }
  if (!validLinkUrl(href)) return { problem: 'invalid' }
  return { url: href }
}

/**
 * Bu uygulamanın kendi adresi (`<origin>/?tab=x&...`) mı? Öyleyse uygulama içi bağlantıya çevrilir: `{tab, params}`;
 * değilse null. Bilinmeyen sekme ya da kural dışı parametre → null (dış adres olarak kalır).
 */
export function appLinkFromUrl(href, origin) {
  if (!href || !origin) return null
  let u
  try { u = new URL(href) } catch { return null }
  if (u.origin !== origin || (u.pathname !== '/' && u.pathname !== '/index.html')) return null
  const tab = u.searchParams.get('tab')
  if (!isLinkableTab(tab)) return null
  const params = {}
  for (const [k, v] of u.searchParams.entries()) {
    if (k === 'tab' || !v) continue
    if (!PARAM_KEY_RE.test(k) || v.length > LINK_PARAM_VALUE_MAX || Object.keys(params).length >= LINK_PARAMS_MAX) return null
    params[k] = v
  }
  return { tab, params }
}

function normalizeParams(raw) {
  if (raw == null) return {}
  if (typeof raw !== 'object' || Array.isArray(raw)) return null
  const keys = Object.keys(raw)
  if (keys.length > LINK_PARAMS_MAX) return null
  const out = {}
  for (const k of keys) {
    const v = raw[k]
    if (!PARAM_KEY_RE.test(k) || k === 'tab') return null
    if (!(typeof v === 'string' || typeof v === 'number' || typeof v === 'boolean')) return null
    const s = String(v)
    if (!s || s.length > LINK_PARAM_VALUE_MAX) return null
    for (const ch of s) if (forbiddenCp(ch.codePointAt(0))) return null
    out[k] = s
  }
  return out
}

/**
 * Saklanan / gönderilecek tek bağlantı → `{label, tab, params?}` | `{label, url}` ya da null (kural dışı). Sekme biçimi
 * sunucu kuralıyla denetlenir; bilinmeyen sekme SAKLANIR (yeni sürümün sekmesi eski istemcide düşmesin) ama çizimde
 * tıklanamaz (`linkTarget`).
 */
export function normalizeLink(raw) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null
  const label = normalizeLabel(raw.label)
  if (!label) return null
  const hasTab = raw.tab != null, hasUrl = raw.url != null
  if (hasTab === hasUrl) return null
  if (hasTab) {
    if (typeof raw.tab !== 'string' || !TAB_RE.test(raw.tab)) return null
    const params = normalizeParams(raw.params)
    if (!params) return null
    return Object.keys(params).length ? { label, tab: raw.tab, params } : { label, tab: raw.tab }
  }
  if (typeof raw.url !== 'string') return null
  const url = raw.url.trim()
  return validLinkUrl(url) ? { label, url } : null
}

/** Bağlantı listesi → en çok 12 geçerli bağlantı ya da null (boş / liste değil). */
export function normalizeLinks(raw) {
  if (!Array.isArray(raw) || raw.length > LINKS_MAX * 4) return null
  const out = []
  for (const r of raw) {
    if (out.length >= LINKS_MAX) break
    const l = normalizeLink(r)
    if (l) out.push(l)
  }
  return out.length ? out : null
}

export const sameLinks = (a, b) => JSON.stringify(normalizeLinks(a)) === JSON.stringify(normalizeLinks(b))

/**
 * Çizim hedefi: uygulama içi → `{kind:'tab', tab, params}` (bilinen sekme), dış → `{kind:'url', href}`; tıklanamaz
 * (bilinmeyen sekme / güvensiz adres) → `{kind:'none'}`.
 */
export function linkTarget(link) {
  if (!link) return { kind: 'none' }
  if (link.tab) return isLinkableTab(link.tab) ? { kind: 'tab', tab: link.tab, params: link.params || {} } : { kind: 'none' }
  if (link.url && validLinkUrl(link.url)) return { kind: 'url', href: link.url }
  return { kind: 'none' }
}

/** Dış adresin konak adı (satırın ikinci satırı) — okunamazsa ham adres. */
export function linkHost(url) {
  try { return new URL(url).host || url } catch { return url }
}

/**
 * Pano gövdesinin kişisel içeriği (inceleme 2026-12-25 — yayımlama / içe aktarma uyarıları): metni dolu bir not kutusu var mı
 * ve hızlı bağlantılar (etiket + hedef: dış adresin konağı ya da Site Monitor sekmesi). Kural kutu çiziminin kuralıyla aynı
 * ({@link normalizeNote}, {@link normalizeLinks}); geçersiz satır atlanır. Gövde okunamazsa boş sonuç.
 */
export function personalContentOf(body) {
  const widgets = Array.isArray(body?.widgets) ? body.widgets : []
  let hasNote = false
  const links = []
  for (const w of widgets) {
    if (!w || typeof w !== 'object') continue
    if (w.type === NOTE_TYPE && normalizeNote(w.note)) hasNote = true
    if (w.type !== QUICK_LINKS_TYPE) continue
    for (const l of normalizeLinks(w.links) || []) {
      if (l.url) links.push({ label: l.label, kind: 'url', host: linkHost(l.url) })
      else links.push({ label: l.label, kind: 'tab', tab: l.tab, known: isLinkableTab(l.tab) })
    }
  }
  return { hasNote, links }
}

/**
 * Düzenleme penceresinin taslak satırı → `{link}` ya da `{errors: {label?, target?}}`. Taslak:
 * `{label, kind: 'tab'|'url', tab, params, url}`. `origin` verilirse kendi uygulama adresi sekme bağlantısına çevrilir.
 */
export function draftToLink(draft, origin = null) {
  const errors = {}
  const lp = labelProblem(draft?.label)
  if (lp) errors.label = 'label_' + lp
  const label = String(draft?.label ?? '').trim()
  let candidate = null
  if (draft?.kind === 'url') {
    const r = toLinkUrl(draft.url)
    if (r.problem) errors.target = 'url_' + r.problem
    else {
      const app = appLinkFromUrl(r.url, origin)
      candidate = app ? { label, tab: app.tab, params: app.params } : { label, url: r.url }
    }
  } else if (!isLinkableTab(draft?.tab) && !(draft?.keptTab && draft.tab === draft.keptTab && TAB_RE.test(draft.tab))) {
    // Bu sürümün tanımadığı (yeni sürümde eklenmiş) saklı sekme, kullanıcı DEĞİŞTİRMEDİKÇE korunur — kayıt engellenmez
    errors.target = 'tab_empty'
  } else {
    candidate = { label, tab: draft.tab, params: draft?.params || null }
  }
  if (Object.keys(errors).length) return { link: null, errors }
  const link = normalizeLink(candidate)
  return link ? { link, errors: null } : { link: null, errors: { target: 'url_invalid' } }
}

/** Saklanan bağlantı → düzenleme taslağı. */
export function linkToDraft(link) {
  if (link?.url) return { label: link.label, kind: 'url', tab: '', params: null, url: link.url }
  const tab = link?.tab || ''
  return { label: link?.label || '', kind: 'tab', tab, params: link?.params || null, url: '', ...(tab && !isLinkableTab(tab) ? { keptTab: tab } : {}) }
}
