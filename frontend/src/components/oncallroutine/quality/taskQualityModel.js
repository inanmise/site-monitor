/**
 * Nöbet Rutinleri — görev KALİTE kuralları (paket A, 2026-12-11). Saf: React ve ağa bağlı değildir.
 *
 * <p>Şablonda bir görev isteğe bağlı olarak şunları taşıyabilir (hiçbiri yoksa görev eskisi gibi tek tıkla tiklenir ve
 * şablonun kanonik JSON'u BİREBİR aynı kalır):
 *  - `measure` {type number|percent|yesno|text, unit?, min?, max?, required?} — tik anında ölçülen değer; zorunluysa boş
 *    tik reddedilir, aralık dışı değer YALNIZ uyarıdır (sorun açılması önerilir);
 *  - `evidence` none|note|image|note_or_image — "yapıldı" kanıt ister (atlama değişmez);
 *  - `instructions` (≤ 4000, markdown) + `steps` [{id, text}] (≤ 20 × 200) — alt adımlar "yapıldı" için zorunlu DEĞİL;
 *  - `verify` {signal, op, value} — canlı sayaç koşulu tutunca "Sistem doğruladı — onayla" (insan tikler);
 *  - `four_eyes` — tikleyen DIŞINDA biri onaylar; onay beklerken gün tamamlanamaz.
 *
 * <p>Sabitler sunucunun `OnCallRoutineQuality` sınıfının aynasıdır (kapı: taskQuality.test.js Java kaynağını okur).
 * Alan hatası anahtarları sunucununkiyle aynı: `template.<bölüm>.<görev>.measure.type` vb.
 */

export const MEASURE_TYPES = Object.freeze(['number', 'percent', 'yesno', 'text'])
export const EVIDENCE = Object.freeze(['none', 'note', 'image', 'note_or_image'])
export const VERIFY_OPS = Object.freeze(['eq', 'lte', 'lt', 'gte', 'gt'])
export const MAX_INSTRUCTIONS = 4000
export const MAX_STEPS = 20
export const MAX_STEP = 200
export const MAX_UNIT = 20
export const MAX_MEASURE_TEXT = 500
export const MAX_VERIFY_VALUE = 1_000_000
export const MAX_ABS = 1e15
/** Görev başına en çok kanıt görseli (sunucu OnCallRoutineCodes.MAX_ITEM_IMAGES). */
export const MAX_ITEM_IMAGES = 4

/** Koşulun okunur işareti (ekran + şablon). */
export const OP_SYMBOL = Object.freeze({ eq: '=', lte: '≤', lt: '<', gte: '≥', gt: '>' })

const ID_RE = /^[a-z0-9][a-z0-9_-]{0,39}$/
const str = (v) => (typeof v === 'string' ? v : '')
const singleLine = (s) => str(s).replace(/[\r\n\t]+/g, ' ').split('\u0000').join('')
const lf = (s) => str(s).replace(/\r\n?/g, '\n').split('\u0000').join('')
const numText = (v) => (typeof v === 'number' && Number.isFinite(v) ? String(v) : str(v))

/** Ölçüm alt sınırı / üst sınırı / doğrulama değeri metnini sayıya çevirir (boş → null, geçersiz → NaN). */
export function limitNumber(raw) {
  const s = numText(raw).trim()
  if (!s) return null
  const n = parseMeasureNumber(s)
  return n == null ? Number.NaN : n
}

/**
 * Sunucunun `parseNumber` aynası: boşluklar atılır, en çok 40 karakter, tek ondalık ayırıcı (nokta ya da virgül), baştaki
 * işaret. Geçersiz → null.
 */
export function parseMeasureNumber(raw) {
  if (typeof raw === 'number') return Number.isFinite(raw) && Math.abs(raw) <= MAX_ABS ? raw : null
  if (typeof raw !== 'string') return null
  const t = raw.trim().replace(/[\s ]/g, '')
  if (!t || t.length > 40) return null
  let seps = 0
  let out = ''
  for (let i = 0; i < t.length; i++) {
    const c = t[i]
    if (c === ',' || c === '.') {
      seps += 1
      if (seps > 1) return null
      out += '.'
    } else if ((c === '-' || c === '+') && i === 0) {
      out += c
    } else if (c >= '0' && c <= '9') {
      out += c
    } else {
      return null
    }
  }
  if (!/\d/.test(out)) return null
  const n = Number(out)
  return Number.isFinite(n) && Math.abs(n) <= MAX_ABS ? n : null
}

// ── Şablon (düzenleyici) ───────────────────────────────────────────────────────────────────────────────────────────

/**
 * Görevin kalite alanlarını düzenleyici biçimine getirir — YALNIZ tanımlı olanlar (kalitesiz görevde boş nesne; böylece
 * `normalizeTask` çıktısı eski şablonlarda değişmez). Sayılar metin olarak tutulur (alan yazılırken bozulmasın).
 */
export function qualityDraftOf(t) {
  const out = {}
  const m = t?.measure
  if (m && typeof m === 'object' && MEASURE_TYPES.includes(m.type)) {
    out.measure = {
      type: m.type,
      unit: str(m.unit),
      min: numText(m.min),
      max: numText(m.max),
      required: m.required === true,
    }
  }
  if (EVIDENCE.includes(t?.evidence) && t.evidence !== 'none') out.evidence = t.evidence
  if (typeof t?.instructions === 'string' && t.instructions !== '') out.instructions = t.instructions
  if (Array.isArray(t?.steps) && t.steps.length) {
    out.steps = t.steps.filter((s) => s && typeof s === 'object').map((s) => ({ id: str(s.id), text: str(s.text) }))
  }
  const v = t?.verify
  if (v && typeof v === 'object' && typeof v.signal === 'string' && v.signal) {
    out.verify = { signal: v.signal, op: VERIFY_OPS.includes(v.op) ? v.op : 'eq', value: numText(v.value) }
  }
  if (t?.four_eyes === true) out.four_eyes = true
  return out
}

const numericType = (type) => type === 'number' || type === 'percent'

/** Sunucuya giden kalite anahtarları — yalnız tanımlı olanlar (kanonik karşılaştırmanın da temeli). */
export function qualityWire(t) {
  const out = {}
  const m = t?.measure
  if (m && MEASURE_TYPES.includes(m.type)) {
    const w = { type: m.type }
    if (numericType(m.type)) {
      const unit = singleLine(m.unit).trim()
      if (unit) w.unit = unit
      const min = limitNumber(m.min)
      const max = limitNumber(m.max)
      if (min != null) w.min = Number.isNaN(min) ? numText(m.min).trim() : min
      if (max != null) w.max = Number.isNaN(max) ? numText(m.max).trim() : max
    }
    if (m.required === true) w.required = true
    out.measure = w
  }
  if (EVIDENCE.includes(t?.evidence) && t.evidence !== 'none') out.evidence = t.evidence
  const ins = lf(t?.instructions).trim()
  if (ins) out.instructions = ins
  if (Array.isArray(t?.steps) && t.steps.length) {
    out.steps = t.steps.map((s) => ({ id: str(s?.id), text: singleLine(s?.text).trim() }))
  }
  const v = t?.verify
  if (v && typeof v.signal === 'string' && v.signal) {
    const n = limitNumber(v.value)
    out.verify = { signal: v.signal, op: VERIFY_OPS.includes(v.op) ? v.op : 'eq', value: n == null || Number.isNaN(n) ? numText(v.value).trim() : n }
  }
  if (t?.four_eyes === true) out.four_eyes = true
  return out
}

/** Kalite tanımlı mı (özet rozeti). */
export function hasQuality(t) {
  return Object.keys(qualityWire(t)).length > 0
}

/** Kısa özet sayıları (kapalı ayrıntı satırı). */
export function qualitySummary(t) {
  const w = qualityWire(t)
  return {
    measure: !!w.measure,
    evidence: w.evidence || null,
    instructions: !!w.instructions,
    steps: (w.steps || []).length,
    verify: !!w.verify,
    fourEyes: !!w.four_eyes,
  }
}

const err = (k, a = [], required = false) => ({ k, a, required })

/**
 * Şablon doğrulamasının kalite bölümü (sunucu kurallarının istemci aynası). `errors` yerinde doldurulur; `tp` = görev
 * önekidir (`template.<bölüm>.<görev>`). `signalKeys` verilirse bilinmeyen sayaç hatadır.
 */
export function validateQuality(errors, tp, t, signalKeys = null) {
  const m = t?.measure
  if (m) {
    if (!MEASURE_TYPES.includes(m.type)) errors[`${tp}.measure.type`] = err('or.q.v.measureType', [], true)
    else if (numericType(m.type)) {
      if (singleLine(m.unit).trim().length > MAX_UNIT) errors[`${tp}.measure.unit`] = err('or.tpl.v.tooLong', [MAX_UNIT])
      const min = limitNumber(m.min)
      const max = limitNumber(m.max)
      if (Number.isNaN(min)) errors[`${tp}.measure.min`] = err('or.q.v.limitNumber')
      if (Number.isNaN(max)) errors[`${tp}.measure.max`] = err('or.q.v.limitNumber')
      if (min != null && max != null && !Number.isNaN(min) && !Number.isNaN(max) && min > max) {
        errors[`${tp}.measure.max`] = err('or.q.v.limitOrder')
      }
    }
  }
  if (t?.evidence != null && !EVIDENCE.includes(t.evidence)) errors[`${tp}.evidence`] = err('or.q.v.evidence')
  if (lf(t?.instructions).trim().length > MAX_INSTRUCTIONS) errors[`${tp}.instructions`] = err('or.tpl.v.tooLong', [MAX_INSTRUCTIONS])
  const steps = Array.isArray(t?.steps) ? t.steps : []
  if (steps.length > MAX_STEPS) errors[`${tp}.steps`] = err('or.q.v.stepsMax', [MAX_STEPS])
  const seen = new Set()
  steps.forEach((s, i) => {
    const id = str(s?.id)
    if (!ID_RE.test(id) || seen.has(id)) errors[`${tp}.steps.${i}.text`] = err('or.q.v.stepId')
    seen.add(id)
    const text = singleLine(s?.text).trim()
    if (!text) errors[`${tp}.steps.${i}.text`] = err('or.q.v.stepEmpty', [], true)
    else if (text.length > MAX_STEP) errors[`${tp}.steps.${i}.text`] = err('or.tpl.v.tooLong', [MAX_STEP])
  })
  const v = t?.verify
  if (v) {
    const known = signalKeys ? new Set(signalKeys) : null
    if (!v.signal || (known && !known.has(v.signal))) errors[`${tp}.verify.signal`] = err('or.q.v.verifySignal', [], true)
    if (!VERIFY_OPS.includes(v.op)) errors[`${tp}.verify.op`] = err('or.q.v.verifyOp')
    const n = limitNumber(v.value)
    if (n == null) errors[`${tp}.verify.value`] = err('or.q.v.verifyValue', [MAX_VERIFY_VALUE], true)
    else if (Number.isNaN(n) || !Number.isInteger(n) || n < 0 || n > MAX_VERIFY_VALUE) {
      errors[`${tp}.verify.value`] = err('or.q.v.verifyValue', [MAX_VERIFY_VALUE])
    }
  }
  return errors
}

function rand4() {
  try {
    const a = new Uint32Array(1)
    globalThis.crypto.getRandomValues(a)
    return (a[0] % 1679616).toString(36).padStart(4, '0')
  } catch {
    return Math.floor(Math.random() * 1679616).toString(36).padStart(4, '0')
  }
}

/** Yeni adım kimliği (`p-<zaman36><rastgele4>`), görevin mevcut adımlarıyla çakışmaz. */
export function newStepId(steps = []) {
  const taken = new Set((steps || []).map((s) => s?.id))
  for (let i = 0; i < 50; i++) {
    const id = `p-${Date.now().toString(36)}${rand4()}`
    if (!taken.has(id)) return id
  }
  let n = taken.size + 1
  while (taken.has(`p-${n}`)) n += 1
  return `p-${n}`
}

// ── Gün sayfası ────────────────────────────────────────────────────────────────────────────────────────────────────

/** Maddenin kalite tanımı (yoksa null). */
export const qualityOfItem = (item) => (item?.quality && typeof item.quality === 'object' ? item.quality : null)

/**
 * Tik anında yazılan ölçüm değerinin istemci denetimi (sunucu `value(Measure, raw)` aynası). Dönüş:
 * `{ empty: true }` | `{ ok: true, value, alert }` | `{ problem: 'number'|'yesno'|'text' }`.
 */
export function checkMeasure(measure, raw) {
  if (!measure) return { empty: true }
  if (raw == null || (typeof raw === 'string' && raw.trim() === '')) return { empty: true }
  if (measure.type === 'yesno') {
    const s = String(raw).trim().toLowerCase()
    if (s === 'yes' || s === 'true' || s === 'evet') return { ok: true, value: 'yes', alert: false }
    if (s === 'no' || s === 'false' || s === 'hayır' || s === 'hayir') return { ok: true, value: 'no', alert: false }
    return { problem: 'yesno' }
  }
  if (measure.type === 'text') {
    const s = singleLine(String(raw)).trim()
    if (!s) return { empty: true }
    if (s.length > MAX_MEASURE_TEXT) return { problem: 'text' }
    return { ok: true, value: s, alert: false }
  }
  const n = parseMeasureNumber(String(raw))
  if (n == null) return { problem: 'number' }
  const min = typeof measure.min === 'number' ? measure.min : null
  const max = typeof measure.max === 'number' ? measure.max : null
  return { ok: true, value: String(n), alert: (min != null && n < min) || (max != null && n > max) }
}

/** Kanıt şartı sağlanıyor mu (not kabul ediliyorsa dolu not ya da görsel kabul ediliyorsa en az bir görsel). */
export function evidenceSatisfied(item) {
  const q = qualityOfItem(item)
  const ev = q?.evidence
  if (!ev || ev === 'none') return true
  const note = (ev === 'note' || ev === 'note_or_image') && !!str(item?.note).trim()
  const img = (ev === 'image' || ev === 'note_or_image') && Array.isArray(item?.evidence_images) && item.evidence_images.length > 0
  return note || img
}

/** Görsel kabul eden kanıt (yükleme alanı gösterilir). */
export const acceptsImage = (q) => q?.evidence === 'image' || q?.evidence === 'note_or_image'
export const acceptsNote = (q) => q?.evidence === 'note' || q?.evidence === 'note_or_image'

/**
 * Kutuya tek tık "yapıldı" yerine önce kalite panelinin açılması gerekiyor mu: ölçüm tanımlı ya da kanıt eksik.
 * (Yalnız doğrulama / adım / dört göz tanımlıysa tik eskisi gibi doğrudan gider.)
 */
export function doneNeedsPanel(item) {
  const q = qualityOfItem(item)
  if (!q) return false
  if (q.measure) return true
  return !evidenceSatisfied(item)
}

/** Alt adım ilerlemesi `{ done, total }` (adım yoksa total 0). */
export function stepsProgress(item) {
  const q = qualityOfItem(item)
  const steps = Array.isArray(q?.steps) ? q.steps : []
  const done = item?.steps_done && typeof item.steps_done === 'object' ? item.steps_done : {}
  let n = 0
  for (const s of steps) if (done[s.id]) n += 1
  return { done: n, total: steps.length }
}

/** Koşul sağlanıyor mu (`v` = tam sayı). */
export function testVerify(verify, v) {
  const x = Number(verify?.value)
  switch (verify?.op) {
    case 'eq': return v === x
    case 'lte': return v <= x
    case 'lt': return v < x
    case 'gte': return v >= x
    case 'gt': return v > x
    default: return false
  }
}

/**
 * Sistem doğrulamasının durumu: `met` (sayaç okunabildi ve koşul tutuyor), `notMet` (okunabildi, tutmuyor) ya da
 * `unknown` (gizli / okunamadı / kısmi / yükleniyor — hiçbir zaman yeşil değil, öneri gösterilmez).
 */
export function verifyState(verify, signals) {
  if (!verify?.signal) return 'unknown'
  const s = signals?.[verify.signal]
  if (!s || s.hidden || s.partial || s.error) return 'unknown'
  if (typeof s.value !== 'number' || !Number.isFinite(s.value)) return 'unknown'
  return testVerify(verify, Math.trunc(s.value)) ? 'met' : 'notMet'
}

/** Ölçüm değerinin okunur metni (birimle). `yesno` → çeviri anahtarı döner (`{ key }`). */
export function measureDisplay(item) {
  const q = qualityOfItem(item)
  const v = item?.measure_value
  if (v == null || v === '') return null
  if (q?.measure?.type === 'yesno') return { key: v === 'yes' ? 'or.q.yes' : 'or.q.no' }
  const unit = q?.measure?.unit ? ` ${q.measure.unit}` : q?.measure?.type === 'percent' ? ' %' : ''
  return { text: `${v}${unit}` }
}

/** Beklenen aralığın okunur metni (ör. "0–100 ms", "≤ 100", "≥ 5"); sınır yoksa boş. */
export function rangeText(measure) {
  if (!measure) return ''
  const unit = measure.unit ? ` ${measure.unit}` : measure.type === 'percent' ? ' %' : ''
  const min = typeof measure.min === 'number' ? measure.min : null
  const max = typeof measure.max === 'number' ? measure.max : null
  if (min != null && max != null) return `${min}–${max}${unit}`
  if (max != null) return `≤ ${max}${unit}`
  if (min != null) return `≥ ${min}${unit}`
  return ''
}

/**
 * Dört göz onayının istemci kuralı (sunucu yine karar verir): görev DONE, onay bekliyor, işaretleyen ben değilim.
 * `approved` ise geri alma yalnız onaylayana (sunucu ayrıca takım yöneticisine izin verir).
 */
export function approvalView(item) {
  const q = qualityOfItem(item)
  if (!q?.four_eyes) return { needed: false }
  const done = item?.state === 'DONE'
  const approved = !!item?.approved_at
  return {
    needed: true,
    done,
    approved,
    awaiting: done && !approved,
    canApprove: done && !approved && !item?.state_by_me,
    byMeTick: done && !!item?.state_by_me,
    canUnapprove: approved && !!item?.approved_by_me,
  }
}

/** Ölçüm aralık dışı olduğunda önerilen sorun notunun metni (çağıran çevirir). */
export function alertProblemNote(t, item) {
  const q = qualityOfItem(item)
  const shown = measureDisplay(item)
  const val = shown ? (shown.key ? t(shown.key) : shown.text) : ''
  const range = rangeText(q?.measure)
  return range ? t('or.q.alertNoteRange', item?.title || '', val, range) : t('or.q.alertNote', item?.title || '', val)
}

// ── Talimat (güvenli, doğrusal markdown alt kümesi) ───────────────────────────────────────────────────────────────

/**
 * Talimat metnini bloklara ayırır: başlık (`#`…), madde (`-` / `*` / `•`), numaralı (`1.` / `1)`), paragraf. Ham HTML
 * YORUMLANMAZ — her şey metin olarak çizilir. Satır başına doğrusal, en çok {@link MAX_INSTRUCTIONS} karakter.
 */
export function instructionBlocks(text) {
  const src = lf(text).slice(0, MAX_INSTRUCTIONS)
  const lines = src.split('\n')
  const blocks = []
  let para = []
  const flush = () => { if (para.length) { blocks.push({ kind: 'p', text: para.join(' ') }); para = [] } }
  for (const raw of lines) {
    const line = raw.trimEnd()
    const trimmed = line.trimStart()
    if (!trimmed) { flush(); continue }
    const h = /^(#{1,6})\s+(.*)$/.exec(trimmed)
    if (h) { flush(); blocks.push({ kind: 'h', text: h[2] }); continue }
    const b = /^[-*•]\s+(.*)$/.exec(trimmed)
    if (b) {
      flush()
      const last = blocks[blocks.length - 1]
      if (last?.kind === 'ul') last.items.push(b[1])
      else blocks.push({ kind: 'ul', items: [b[1]] })
      continue
    }
    const o = /^(\d{1,3})[.)]\s+(.*)$/.exec(trimmed)
    if (o) {
      flush()
      const last = blocks[blocks.length - 1]
      if (last?.kind === 'ol') last.items.push(o[2])
      else blocks.push({ kind: 'ol', start: Number(o[1]), items: [o[2]] })
      continue
    }
    para.push(trimmed)
  }
  flush()
  return blocks
}

/**
 * Satır içi parçalar: `**kalın**`, `` `kod` ``, `[metin](http(s)://…)`. Doğrusal tarama; eşi olmayan işaret düz metindir.
 * Dönüş: `[{ kind: 'text'|'bold'|'code'|'link', text, href? }]` — bağlantı adresini çizen taraf `safeHref` ile denetler.
 */
export function inlineParts(text) {
  const s = str(text)
  const out = []
  let buf = ''
  let i = 0
  const push = () => { if (buf) { out.push({ kind: 'text', text: buf }); buf = '' } }
  while (i < s.length) {
    const c = s[i]
    if (c === '*' && s[i + 1] === '*') {
      const end = s.indexOf('**', i + 2)
      if (end > i + 2) { push(); out.push({ kind: 'bold', text: s.slice(i + 2, end) }); i = end + 2; continue }
    }
    if (c === '`') {
      const end = s.indexOf('`', i + 1)
      if (end > i + 1) { push(); out.push({ kind: 'code', text: s.slice(i + 1, end) }); i = end + 1; continue }
    }
    if (c === '[') {
      const close = s.indexOf('](', i + 1)
      const nl = close > 0 ? s.indexOf(')', close + 2) : -1
      if (close > i && nl > close + 2) {
        const label = s.slice(i + 1, close)
        const href = s.slice(close + 2, nl)
        if (label && !label.includes('[') && /^https?:\/\//i.test(href) && !/\s/.test(href)) {
          push(); out.push({ kind: 'link', text: label, href }); i = nl + 1; continue
        }
      }
    }
    buf += c
    i += 1
  }
  push()
  return out
}

/**
 * "Yapıldı" isteğinin sunucu yanıtı panelde kalmalı mı (inceleme 2026-12-11 #8): alan doğrulaması ve kalite kuralı
 * reddinde panel açık kalır ve hata ilgili alanın altında / panelde gösterilir; başarı, belirsiz sonuç, kuyrukta düşen
 * niyet ve gün / dönem durumu hatalarında panel kapanır (satır ya da sayfa zaten durumu söyler).
 */
export const DONE_KEEP_OPEN_CODES = Object.freeze(['VALIDATION_FAILED', 'EVIDENCE_REQUIRED', 'VERIFY_NOT_MET', 'VERIFY_UNAVAILABLE'])

export function keepQualityPanelOpen(r) {
  if (!r || r.ok || r.stale || r.superseded || !r.res) return false
  const res = r.res
  const code = res.errorInfo?.code ?? res.code ?? res.error_code
  return DONE_KEEP_OPEN_CODES.includes(code)
}

/** Sunucu alan hatasının alanı (`measure_value` ya da null — kalite kuralı hatası panelin genel hatasıdır). */
export function doneErrorField(res) {
  const f = res?.field ?? res?.errorInfo?.field
  return typeof f === 'string' && f ? f : null
}
