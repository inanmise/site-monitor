/**
 * Kişisel Panom — kişiselleştirme (P-C, 2026-12-24). Saf model: kutu adı, renkli panel eşikleri, pano zaman aralığı,
 * yenileme sıklığı ve ayrı telefon düzeni. Sunucu (UserPreferencesService.normalizeDashboard) AYNI kuralları uygular ve
 * kural dışı değeri sessizce DÜŞÜRÜR (400 değil) — istemci buradaki kurallarla hiç kural dışı değer göndermez.
 *
 * <p>Belge biçimi (`dashboard`): `{v:1, widgets:[{id,type,size,style?,scope?,title?,thresholds?}], range?, refreshSec?,
 * phoneWidgets?}`. Alan yok = bugünkü davranış (varsayılan ad, varsayılan eşik, kutuya göre dönem, 60 sn, telefon =
 * masaüstü düzeni).
 */

import { statDef } from './statDefs.js'
import { NOTE_TYPE, QUICK_LINKS_TYPE, normalizeLinks, normalizeNote } from './personalModel.js'

/** Kutu adı üst sınırı (kod noktası) — UserPreferencesService.MAX_WIDGET_TITLE ile aynı. */
export const TITLE_MAX = 60
/** Bu uzunluğun üstündeki ham metin hiç işlenmez (sunucu aynı). */
const TITLE_RAW_MAX = 240
/** Pano zaman aralıkları — UserPreferencesService.DASHBOARD_RANGES ile aynı. Alan yok = kutuya göre. */
export const DASH_RANGES = Object.freeze(['24h', '7d'])
/** Yenileme sıklığı (saniye) — UserPreferencesService.REFRESH_SECONDS ile aynı; 60 = varsayılan (belgeye yazılmaz). */
export const REFRESH_SECS = Object.freeze([30, 60, 120, 300])
export const DEFAULT_REFRESH_SEC = 60
/** Telefon düzeni eşiği (px) — use-mobile.js MOBILE_BREAKPOINT ile aynı. */
export const PHONE_MAX_WIDTH = 768
/** Telefon düzeni kimlik listesi üst sınırı — UserPreferencesService (MAX_DASHBOARD_WIDGETS × 2) ile aynı. */
export const PHONE_IDS_MAX = 48
/**
 * Pano zaman aralığını İZLEYEN kutular: yalnız mevcut ucu aralık parametresi alanlar (alarm eğilimi `?range=24h|7d`).
 * Diğer kutular kendi sabit dönemini gösterir — sahte aralık YOK.
 */
export const RANGE_TYPES = Object.freeze(['alert_trend'])

/** Eşik üst sınırları — UserPreferencesService.MAX_COUNT_THRESHOLD / MAX_AGE_THRESHOLD_MIN ile aynı. */
export const TH_COUNT_MAX = 100_000
export const TH_AGE_MAX = 10_080

const ID_RE = /^[a-z0-9-]{1,40}$/

/** Adda izin verilmeyen kod noktası: kontrol (Cc), satır / paragraf ayırıcı, tek başına vekil, görünmez yön işaretleri, BOM. */
export function forbiddenCp(cp) {
  if (cp <= 0x1f || (cp >= 0x7f && cp <= 0x9f)) return true
  if (cp === 0x2028 || cp === 0x2029) return true
  if (cp >= 0xd800 && cp <= 0xdfff) return true
  if (cp === 0x200e || cp === 0x200f || cp === 0xfeff) return true
  if (cp >= 0x202a && cp <= 0x202e) return true
  if (cp >= 0x2066 && cp <= 0x2069) return true
  return false
}

function cpList(s) {
  const out = []
  for (const ch of s) out.push(ch.codePointAt(0))
  return out
}

/**
 * Ham ad → sorun kodu ya da null. Boş (yalnız boşluk) sorun DEĞİL — varsayılan ada döner. `tooLong` 60 kod noktasından uzun,
 * `invalid` yasak karakter içeriyor.
 */
export function titleProblem(raw) {
  if (raw == null) return null
  const s = String(raw)
  if (s.length > TITLE_RAW_MAX) return 'tooLong'
  const trimmed = s.trim()
  if (!trimmed) return null
  const cps = cpList(trimmed)
  if (cps.some(forbiddenCp)) return 'invalid'
  if (cps.length > TITLE_MAX) return 'tooLong'
  return null
}

/** Kod noktası sayısı (sayaç için — emoji iki UTF-16 birimi olsa da bir sayılır). */
export function titleLength(raw) { return raw == null ? 0 : cpList(String(raw).trim()).length }

/** Ham ad → kırpılmış geçerli ad ya da null (boş / kural dışı → varsayılan ad). */
export function normalizeTitle(raw) {
  if (typeof raw !== 'string') return null
  if (titleProblem(raw)) return null
  const s = raw.trim()
  return s || null
}

/** Kutunun gösterilen adı: özel ad ya da varsayılan (çevrilmiş) ad. */
export function widgetLabel(w, t) {
  return normalizeTitle(w?.title) || t('mydash.w.' + w?.type)
}

/** Erişilebilir ad: özel ad varsa "<özel> (<tür>)" — ekran okuyucu kutunun TÜRÜNÜ de duyar. */
export function widgetA11yName(w, t) {
  const custom = normalizeTitle(w?.title)
  const kind = t('mydash.w.' + w?.type)
  return custom ? t('mydash.titleWithKind', custom, kind) : kind
}

// ── Renkli panel eşikleri ──────────────────────────────────────────────────────────────────────────────────────

/** Türün eşik çeşidi (`count` | `rate` | `age`) ya da null (eşik almaz). */
export function thresholdKind(type) { return statDef(type)?.th || null }

/** Türün varsayılan eşikleri (statDefs `thDefault`) — eşik almayan tür → null. */
export function thresholdDefaults(type) {
  const d = statDef(type)
  return d?.th && d.thDefault ? { ...d.thDefault } : null
}

const INVALID = Symbol('invalid')

function wholeIn(v, lo, hi) {
  if (v == null) return null
  if (typeof v !== 'number' || !Number.isFinite(v) || !Number.isInteger(v) || v < lo || v > hi) return INVALID
  return v
}

function percentIn(v) {
  if (v == null) return null
  if (typeof v !== 'number' || !Number.isFinite(v) || v < 0 || v > 100) return INVALID
  const s = String(v)
  if (/e/i.test(s)) return INVALID
  const dec = s.split('.')[1]
  if (dec && dec.length > 2) return INVALID
  return v
}

/**
 * Eşik alanı → temiz `{warn?, crit?}` ya da null (eşik yok = varsayılan). Kurallar sunucuyla aynı:
 * `count`: tam sayı 1..100 000, en az biri, turuncu ≤ kırmızı; `rate`: iki sınır da 0..100 (en çok 2 ondalık), turuncu
 * alt sınır ≤ yeşil alt sınır; `age`: kırmızı dakika 1..10 080 (turuncu yok sayılır). Bilinmeyen anahtar düşer, kural dışı
 * değer TÜM eşiği düşürür.
 */
export function normalizeThresholds(type, raw) {
  const kind = thresholdKind(type)
  if (!kind || !raw || typeof raw !== 'object' || Array.isArray(raw)) return null
  let warn, crit
  if (kind === 'count') {
    warn = wholeIn(raw.warn, 1, TH_COUNT_MAX)
    crit = wholeIn(raw.crit, 1, TH_COUNT_MAX)
    if (warn === INVALID || crit === INVALID || (warn == null && crit == null)) return null
    if (warn != null && crit != null && warn > crit) return null
  } else if (kind === 'rate') {
    warn = percentIn(raw.warn)
    crit = percentIn(raw.crit)
    if (warn === INVALID || crit === INVALID || warn == null || crit == null || crit > warn) return null
  } else if (kind === 'age') {
    warn = null
    crit = wholeIn(raw.crit, 1, TH_AGE_MAX)
    if (crit === INVALID || crit == null) return null
  } else {
    return null
  }
  const out = {}
  if (warn != null) out.warn = warn
  if (crit != null) out.crit = crit
  return out
}

/** Eşik varsayılanla aynı mı (aynıysa saklanmaz — varsayılan değişirse kullanıcı da izler). */
export function sameThresholds(a, b) {
  return (a?.warn ?? null) === (b?.warn ?? null) && (a?.crit ?? null) === (b?.crit ?? null)
}

/** Kutunun etkin özel eşiği: geçerli ve varsayılandan FARKLI ise; aksi null. */
export function customThresholds(type, raw) {
  const th = normalizeThresholds(type, raw)
  if (!th) return null
  return sameThresholds(th, thresholdDefaults(type)) ? null : th
}

/** Metin alanı → sayı (boş → null, yazılamayan → NaN). Türkçe virgül ondalık kabul edilir. */
export function parseThresholdInput(text) {
  const s = String(text ?? '').trim().replace(',', '.')
  if (!s) return null
  if (!/^\d{1,6}(\.\d+)?$/.test(s)) return NaN
  return Number(s)
}

/**
 * Penceredeki eşik alanlarının denetimi: `{warn, crit}` metinleri → `{thresholds, errors}`. `errors` alan → çeviri anahtarı
 * + parametreler (`[key, ...args]`); hata yoksa `thresholds` temiz eşik (null = varsayılan / boş).
 */
export function validateThresholdInputs(type, inputs) {
  const kind = thresholdKind(type)
  const errors = {}
  if (!kind) return { thresholds: null, errors }
  const warn = parseThresholdInput(inputs?.warn)
  const crit = parseThresholdInput(inputs?.crit)
  if (kind === 'count') {
    if (warn != null && !(Number.isInteger(warn) && warn >= 1 && warn <= TH_COUNT_MAX)) errors.warn = ['mydash.wset.err.whole', 1, TH_COUNT_MAX]
    if (crit != null && !(Number.isInteger(crit) && crit >= 1 && crit <= TH_COUNT_MAX)) errors.crit = ['mydash.wset.err.whole', 1, TH_COUNT_MAX]
    if (!errors.warn && !errors.crit && warn != null && crit != null && warn > crit) errors.warn = ['mydash.wset.err.order']
  } else if (kind === 'rate') {
    if (warn != null && percentIn(warn) === INVALID) errors.warn = ['mydash.wset.err.rate']
    if (crit != null && percentIn(crit) === INVALID) errors.crit = ['mydash.wset.err.rate']
    if (!errors.warn && !errors.crit && (warn == null) !== (crit == null)) errors[warn == null ? 'warn' : 'crit'] = ['mydash.wset.err.rateBoth']
    if (!errors.warn && !errors.crit && warn != null && crit != null && crit > warn) errors.crit = ['mydash.wset.err.rateOrder']
  } else if (kind === 'age') {
    if (crit != null && !(Number.isInteger(crit) && crit >= 1 && crit <= TH_AGE_MAX)) errors.crit = ['mydash.wset.err.whole', 1, TH_AGE_MAX]
  }
  if (Object.keys(errors).length) return { thresholds: null, errors }
  const raw = {}
  if (warn != null && kind !== 'age') raw.warn = warn
  if (crit != null) raw.crit = crit
  return { thresholds: customThresholds(type, raw), errors }
}

/** Adet aralığı metni: "3", "3–4" (dil bağımsız). */
const rangeText = (lo, hi) => (lo === hi ? String(lo) : `${lo}–${hi}`)

/**
 * Eşiklerle oluşan renk kuralı — `[anahtar, ...parametreler]` parçaları (sıra: yeşil → turuncu → kırmızı). Panelin
 * GERÇEKTEN uyguladığı kural (statModel.countToneBy, başarı oranı, en eski alarm) ile birebir; boş alan = o renk kullanılmaz.
 * `th` null → türün varsayılan eşikleri. Eşik almayan tür → [].
 */
export function thresholdRuleParts(type, th) {
  const kind = thresholdKind(type)
  if (!kind) return []
  const e = th || thresholdDefaults(type) || {}
  if (kind === 'count') {
    const { warn = null, crit = null } = e
    const lo = Math.min(...[warn, crit].filter((v) => v != null))
    if (!Number.isFinite(lo)) return []
    const parts = [['mydash.wset.rule.green', rangeText(0, lo - 1)]]
    if (warn != null && (crit == null || crit > warn)) {
      parts.push(['mydash.wset.rule.amber', crit == null ? `≥ ${warn}` : rangeText(warn, crit - 1)])
    }
    if (crit != null) parts.push(['mydash.wset.rule.red', `≥ ${crit}`])
    return parts
  }
  if (kind === 'rate') {
    if (e.warn == null || e.crit == null) return []
    const parts = [['mydash.wset.rule.rateGreen', e.warn]]
    if (e.crit < e.warn) parts.push(['mydash.wset.rule.rateAmber', e.crit])
    parts.push(['mydash.wset.rule.rateRed', e.crit])
    return parts
  }
  if (kind === 'age') {
    if (e.crit == null) return []
    return [['mydash.wset.rule.ageNone'], ['mydash.wset.rule.ageAmber', e.crit], ['mydash.wset.rule.ageRed', e.crit]]
  }
  return []
}

/**
 * Adet türü panelde SIFIRDAN BÜYÜK değerlerin yeşil göründüğü aralık ("1" / "1–2") ya da null. Varsayılan eşikler (en düşük
 * sınır 1) hiç yeşil sorun göstermez; özel eşik en düşük sınırı 1'in üstüne çekince pencere kaydı ENGELLEMEDEN uyarır.
 */
export function greenCountRange(type, th) {
  if (thresholdKind(type) !== 'count') return null
  const e = th || thresholdDefaults(type) || {}
  const lo = Math.min(...[e.warn, e.crit].filter((v) => v != null))
  if (!Number.isFinite(lo) || lo <= 1) return null
  return rangeText(1, lo - 1)
}

// ── Pano ayarları (aralık, yenileme, telefon düzeni) ─────────────────────────────────────────────────────────────

/** Telefon düzeni kimlikleri → temiz liste ya da null (alan yok / bozuk = telefon masaüstüyle aynı). */
export function normalizePhoneIds(raw, ids = null) {
  if (!Array.isArray(raw) || raw.length > PHONE_IDS_MAX) return null
  const out = []
  for (const v of raw) {
    if (typeof v !== 'string' || !ID_RE.test(v)) return null
    if (out.includes(v) || (ids && !ids.has(v))) continue
    out.push(v)
  }
  return out
}

/**
 * Belgedeki yenileme saniyesi: yalnız JSON SAYISI ve izinli değerlerden biri (sunucuyla birebir —
 * UserPreferencesService yalnız Number kabul eder; "120" metni düşer); aksi null.
 */
export function refreshSecOf(v) {
  return typeof v === 'number' && REFRESH_SECS.includes(v) ? v : null
}

/** Belge → pano ayarları `{range, refreshSec, phoneWidgets}` (range null = kutuya göre; phoneWidgets null = masaüstüyle aynı). */
export function dashSettings(doc) {
  const d = doc && typeof doc === 'object' ? doc : {}
  const ids = Array.isArray(d.widgets) ? new Set(d.widgets.map((w) => String(w?.id ?? ''))) : null
  return {
    range: DASH_RANGES.includes(d.range) ? d.range : null,
    refreshSec: refreshSecOf(d.refreshSec) ?? DEFAULT_REFRESH_SEC,
    phoneWidgets: normalizePhoneIds(d.phoneWidgets, ids),
  }
}

/** Belgeye yazılacak pano alanları (varsayılanlar yazılmaz); `listIds` = kalan kutu kimlikleri (kaldırılan telefondan da düşer). */
export function settingsFields(settings, listIds) {
  if (!settings) return {}
  const out = {}
  if (DASH_RANGES.includes(settings.range)) out.range = settings.range
  if (REFRESH_SECS.includes(settings.refreshSec) && settings.refreshSec !== DEFAULT_REFRESH_SEC) out.refreshSec = settings.refreshSec
  if (Array.isArray(settings.phoneWidgets)) {
    const ids = new Set(listIds)
    out.phoneWidgets = settings.phoneWidgets.filter((id, i, arr) => ids.has(id) && arr.indexOf(id) === i).slice(0, PHONE_IDS_MAX)
  }
  return out
}

/** Yenileme sıklığı → yoklama aralığı (ms). */
export function pollMsOf(refreshSec) {
  return (REFRESH_SECS.includes(refreshSec) ? refreshSec : DEFAULT_REFRESH_SEC) * 1000
}

/** Telefondaki sıra: telefon listesi varsa ondaki sırayla kutular, yoksa liste aynen. */
export function phoneOrder(list, phoneIds) {
  if (!Array.isArray(phoneIds)) return list || []
  const byId = new Map((list || []).map((w) => [w.id, w]))
  return phoneIds.map((id) => byId.get(id)).filter(Boolean)
}

/** Telefonda gizlenen kutular (listede olup telefon listesinde olmayanlar, masaüstü sırasıyla). */
export function phoneHidden(list, phoneIds) {
  if (!Array.isArray(phoneIds)) return []
  const ids = new Set(phoneIds)
  return (list || []).filter((w) => !ids.has(w.id))
}

/**
 * Kayıttan sonra sunucunun döndürdüğü belge gönderdiğimiz kişiselleştirme alanlarını DÜŞÜRDÜ mü (eski sürüm sunucu
 * bilmiyor)? Düşen alan çeşitleri: `title`, `thresholds`, `range`, `refresh`, `phone`. Hiçbiri düşmediyse boş dizi.
 */
export function settingsLost(sentDoc, savedDoc) {
  if (!sentDoc || !savedDoc || typeof savedDoc !== 'object' || !Array.isArray(savedDoc.widgets)) return []
  const lost = new Set()
  const savedById = new Map(savedDoc.widgets.map((w) => [String(w?.id ?? ''), w]))
  for (const w of sentDoc.widgets || []) {
    const s = savedById.get(w.id)
    if (!s) continue
    if (normalizeTitle(w.title) && !normalizeTitle(s.title)) lost.add('title')
    if (normalizeThresholds(w.type, w.thresholds) && !normalizeThresholds(s.type, s.thresholds)) lost.add('thresholds')
    // P-B: not / bağlantı listesi gönderildi ama dönmedi (eski sürüm sunucu bilinmeyen alanı atar)
    if (w.type === NOTE_TYPE && normalizeNote(w.note) && !normalizeNote(s.note)) lost.add('note')
    if (w.type === QUICK_LINKS_TYPE && normalizeLinks(w.links) && !normalizeLinks(s.links)) lost.add('links')
  }
  if (DASH_RANGES.includes(sentDoc.range) && !DASH_RANGES.includes(savedDoc.range)) lost.add('range')
  if (refreshSecOf(sentDoc.refreshSec) != null && refreshSecOf(savedDoc.refreshSec) == null) lost.add('refresh')
  if (Array.isArray(sentDoc.phoneWidgets) && !Array.isArray(savedDoc.phoneWidgets)) lost.add('phone')
  return ['title', 'thresholds', 'note', 'links', 'range', 'refresh', 'phone'].filter((k) => lost.has(k))
}

/** Pano aralığını izleyen ve panoda bulunan kutular (sıra = pano sırası, tür başına bir kez). */
export function rangeFollowers(widgets) {
  const out = []
  for (const w of widgets || []) {
    if (RANGE_TYPES.includes(w.type) && !out.includes(w.type)) out.push(w.type)
  }
  return out
}

/**
 * Belge kişiselleştirme alanı taşıyor mu (özel ad, eşik, pano dönemi, yenileme, telefon düzeni)? Yalnız taşıyorsa kayıt
 * sonrası "sunucu düşürdü mü" denetimi yapılır (eski sürüm sunucu bilinmeyen alanları atar — myDashModel.scopeLost kalıbı).
 */
export function docPersonalized(doc) {
  if (!doc || typeof doc !== 'object') return false
  if (DASH_RANGES.includes(doc.range) || doc.refreshSec != null || Array.isArray(doc.phoneWidgets)) return true
  return Array.isArray(doc.widgets) && doc.widgets.some((w) => w && (w.title != null || w.thresholds != null || w.note != null || w.links != null))
}
