/**
 * HTTP izlemesi — API doğrulama kuralları (İ3 §15, 2026-12-03) SAF modeli. Sunucudaki `HttpApiRules`'un aynası: türler,
 * işleçler, sınırlar ve kayıt anı doğrulaması (anında geri bildirim — GARANTİ sunucudadır; düzenli ifadenin karmaşıklığını
 * yalnız sunucu sınar, hatası `rules[N].value` alanının altına düşer).
 *
 * <p><b>Basit / kural kipi.</b> Eski tek JSON alanı (yol + beklenen değer) "basit" kiptir ve yükü 2026-10-01'den beri
 * değişmez. Kural listesi ancak kullanıcı "Kural listesine geç" deyince ya da kayıtlı liste tek JSON alanına SIĞMIYORSA
 * (birden çok kural, başlık / son adres / boyut, ≠ < > içerir düzenli ifade, VEYA) açılır. Sunucu tek JSON = / var kuralını
 * yine eski iki alana yazar ({@link isMirrorable}).
 */
import { isValidJsonPath } from './httpAdvancedModel.js'

export const RULE_KINDS = ['JSON', 'HEADER', 'FINAL_URL', 'SIZE']
export const JSON_OPS = ['EQ', 'NE', 'LT', 'GT', 'CONTAINS', 'EXISTS', 'REGEX']
export const HEADER_OPS = ['EXISTS', 'EQ', 'CONTAINS']
export const RULE_LOGICS = ['AND', 'OR']
export const MAX_RULES = 10
export const RULE_LIMITS = Object.freeze({ maxValue: 500, maxHeaderName: 100, maxSizeBytes: 2000000, maxPath: 300 })

const TOKEN = /^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$/
// eslint-disable-next-line no-control-regex
const CTL = /[\u0000-\u0008\u000a-\u001f\u007f]/
const NUMBER = /^[+-]?(\d+(\.\d*)?|\.\d+)([eE][+-]?\d+)?$/

let seq = 0
/** Ekran anahtarı (React key) — sunucuya gitmez. */
const uid = () => `r${Date.now().toString(36)}${(++seq).toString(36)}`

/** Yeni boş kural. */
export function emptyRule(kind = 'JSON') {
  return { uid: uid(), kind, path: '', name: '', op: kind === 'HEADER' ? 'EXISTS' : kind === 'JSON' ? 'EQ' : kind === 'FINAL_URL' ? 'PREFIX' : 'RANGE', value: '', min: '', max: '' }
}

/** Sunucu kuralı (API biçimi) → form kuralı. */
export function ruleFromApi(r) {
  const kind = RULE_KINDS.includes(String(r?.kind || '').toUpperCase()) ? String(r.kind).toUpperCase() : 'JSON'
  return {
    uid: uid(), kind,
    path: r?.path ?? '', name: r?.name ?? '',
    op: String(r?.op || emptyRule(kind).op).toUpperCase(),
    value: r?.value ?? '',
    min: r?.min ?? '', max: r?.max ?? '',
  }
}

/** Form kuralı → sunucuya giden biçim (yalnız türün alanları; boyut sayı). */
export function ruleToApi(r) {
  const out = { kind: r.kind }
  if (r.kind === 'JSON') {
    out.path = String(r.path ?? '').trim()
    out.op = r.op
    if (r.op !== 'EXISTS') out.value = r.op === 'LT' || r.op === 'GT' ? String(r.value ?? '').trim() : String(r.value ?? '')
  } else if (r.kind === 'HEADER') {
    out.name = String(r.name ?? '').trim()
    out.op = r.op
    if (r.op !== 'EXISTS') out.value = String(r.value ?? '')
  } else if (r.kind === 'FINAL_URL') {
    out.value = String(r.value ?? '').trim()
  } else {
    if (String(r.min ?? '').trim() !== '') out.min = Number(r.min)
    if (String(r.max ?? '').trim() !== '') out.max = Number(r.max)
  }
  return out
}

/** Kural listesi eski tek JSON alanına sığıyor mu (boş liste de sığar). */
export function isMirrorable(rules, logic) {
  if (!rules || rules.length === 0) return true
  if (rules.length !== 1 || logic === 'OR') return false
  const r = rules[0]
  return r.kind === 'JSON' && (r.op === 'EXISTS' || (r.op === 'EQ' && String(r.value ?? '') !== ''))
}

/** Basit kipteki JSON alanlarının kural karşılığı (boş yol → boş liste). */
export function simpleRules(form) {
  const path = String(form?.jsonPath ?? '').trim()
  if (!path) return []
  const expected = String(form?.jsonExpected ?? '').trim()
  return [{ ...emptyRule('JSON'), path, op: expected ? 'EQ' : 'EXISTS', value: expected }]
}

/** Satır → kural form alanları. Sunucu `rules` göndermezse (eski sunucu) eski JSON alanından türetilir. */
export function rulesFormFrom(m) {
  const logic = m?.rule_logic === 'OR' ? 'OR' : 'AND'
  const rules = Array.isArray(m?.rules)
    ? m.rules.map(ruleFromApi)
    : simpleRules({ jsonPath: m?.json_path, jsonExpected: m?.json_expected })
  // Okunamayan saklı kural sayısı (İ3 inceleme M1): listede görünmez ama denetim ihlal sayar — ilk kayıt listeyi yeniden yazar
  const rulesInvalid = Number(m?.rules_invalid) > 0 ? Number(m.rules_invalid) : 0
  return { rulesMode: !isMirrorable(rules, logic), rules, ruleLogic: logic, rulesInvalid }
}

/** Karşılaştırma anahtarı — iki liste aynı kayıt yükünü mü üretir. */
export function rulesKey(rules, logic) {
  return JSON.stringify({ r: (rules || []).map(ruleToApi), l: logic === 'OR' ? 'OR' : 'AND' })
}

/**
 * Kayıt yükündeki kural anahtarları (yalnız değişince). Kural kipinde `rules` + `ruleLogic`; basit kipe dönülmüş ve kayıtta
 * liste vardıysa basit alanın kural karşılığı (`rules` — sunucu eski alana yazar, kayıtlı listeyi siler).
 *
 * @returns {{ rules?: object[], ruleLogic?: string, dropLegacy: boolean }} — `dropLegacy` = yükten jsonPath/jsonExpected çıkarılsın
 */
export function rulesPayload(form, base) {
  const b = base || {}
  if (form?.rulesMode) {
    const changed = rulesKey(form.rules, form.ruleLogic) !== rulesKey(b.rules, b.ruleLogic) || !b.rulesMode || b.rulesInvalid > 0
    if (!changed) return { dropLegacy: true }
    return { rules: (form.rules || []).map(ruleToApi), ruleLogic: form.ruleLogic === 'OR' ? 'OR' : 'AND', dropLegacy: true }
  }
  // Saklı listede okunamayan kural varsa basit kipte de liste yeniden yazılır (sunucu tek kuralı eski alana yansıtır)
  if (b.rulesMode || b.rulesInvalid > 0) return { rules: simpleRules(form).map(ruleToApi), ruleLogic: 'AND', dropLegacy: true }
  return { dropLegacy: false }
}

/** "Test et" yükü — kural kipinde liste (boş değilse). */
export function rulesTestPayload(form) {
  if (!form?.rulesMode) return null
  return { rules: (form.rules || []).map(ruleToApi), ruleLogic: form.ruleLogic === 'OR' ? 'OR' : 'AND' }
}

/**
 * Kural doğrulaması — hata anahtarları sunucununkiyle aynı (`rules[N].<alan>`, `rules`), böylece sunucu 400'ü de aynı
 * alanın altına düşer.
 */
export function validateRules(rules, { method = 'GET', t } = {}) {
  const tr = (key, ...args) => (t ? t(key, ...args) : key)
  const errs = {}
  const list = rules || []
  if (list.length > MAX_RULES) errs.rules = tr('http.rules.errTooMany', MAX_RULES)
  let bodyRule = false
  list.forEach((r, i) => {
    const f = `rules[${i}]`
    if (r.kind === 'JSON' || r.kind === 'SIZE') bodyRule = true
    if (r.kind === 'JSON') {
      const path = String(r.path ?? '').trim()
      if (!path) errs[`${f}.path`] = tr('http.rules.errPathRequired')
      else if (!isValidJsonPathLocal(path)) errs[`${f}.path`] = tr('http.adv.errJsonPath')
      if (r.op !== 'EXISTS') valueError(r, f, errs, tr)
      if ((r.op === 'LT' || r.op === 'GT') && String(r.value ?? '').trim() && !NUMBER.test(String(r.value).trim())) {
        errs[`${f}.value`] = tr('http.rules.errNumber')
      }
    } else if (r.kind === 'HEADER') {
      const name = String(r.name ?? '').trim()
      if (!name || name.length > RULE_LIMITS.maxHeaderName || !TOKEN.test(name)) errs[`${f}.name`] = tr('http.rules.errHeaderName')
      if (r.op !== 'EXISTS') valueError(r, f, errs, tr)
    } else if (r.kind === 'FINAL_URL') {
      const v = String(r.value ?? '').trim()
      if (!v || !finalUrlOk(v)) errs[`${f}.value`] = tr('http.rules.errFinalUrl')
    } else if (r.kind === 'SIZE') {
      const min = sizeOf(r.min)
      const max = sizeOf(r.max)
      if (min === undefined) errs[`${f}.min`] = tr('http.rules.errSize', RULE_LIMITS.maxSizeBytes)
      if (max === undefined) errs[`${f}.max`] = tr('http.rules.errSize', RULE_LIMITS.maxSizeBytes)
      if (min === null && max === null) errs[`${f}.min`] = tr('http.rules.errSizeEmpty')
      if (min != null && max != null && min > max) errs[`${f}.max`] = tr('http.rules.errSizeOrder')
    }
  })
  if (!errs.rules && bodyRule && method === 'HEAD') errs.rules = tr('http.rules.errHead')
  return errs
}

function valueError(r, f, errs, tr) {
  const v = String(r.value ?? '')
  if (v === '') errs[`${f}.value`] = tr('http.rules.errValueRequired')
  else if (v.length > RULE_LIMITS.maxValue) errs[`${f}.value`] = tr('http.rules.errValueLong', RULE_LIMITS.maxValue)
  else if (CTL.test(v)) errs[`${f}.value`] = tr('http.rules.errValueCtl')
}

/** null = boş, undefined = geçersiz, sayı = geçerli. */
function sizeOf(raw) {
  const s = String(raw ?? '').trim()
  if (s === '') return null
  if (!/^\d{1,10}$/.test(s)) return undefined
  const n = Number(s)
  return n > RULE_LIMITS.maxSizeBytes ? undefined : n
}

/** Son adres: mutlak http(s) adresi ya da / ile başlayan yol (KeywordRequestRules.validateExpectedFinalUrl aynası). */
export function finalUrlOk(v) {
  if (v.length > 2000 || /[\s\u0000-\u001f\u007f]/.test(v)) return false
  if (v.startsWith('/')) return !v.startsWith('//')
  try {
    const u = new URL(v)
    return (u.protocol === 'http:' || u.protocol === 'https:') && !!u.hostname
  } catch {
    return false
  }
}

// JSON yolu dilbilgisi httpAdvancedModel ile ortak (döngüsel içe aktarma yalnız çağrı anında kullanılır — güvenli).
const isValidJsonPathLocal = (p) => isValidJsonPath(p)
