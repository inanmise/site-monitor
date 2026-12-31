import {
  fieldExempt, formatCount, formatValue, hostOf, issueDisplayTitle, issueHidden, issueLeadText, issueLegacy,
  issueOptions, issueShare, issueSlotId, ISSUE_IMAGES, summaryBlocks, summaryTiles,
} from '../techErrorModel.js'

/**
 * Canlı önizleme (B, 2026-12-25) — saf kurallar. Düzenleyicinin TASLAĞINDAN (hesaplar uygulanmış değerler) PDF'e benzer
 * hafif bir görünüm: özet kutucukları + cümleler, gösterge değerleri, konuların giriş metni, metin bölümleri, tablo doluluğu
 * ve görsel küçük resimleri. Sunucu PDF'i BİREBİR değildir (sayfa düzeni, kesme kuralları, "özette söylenen değer
 * tekrarlanmaz" çözülmesi yok) — ekran bunu "yaklaşık" diye söyler.
 */

/** Önizleme bölmesi bu kap genişliğinden itibaren sunulur (altında anahtar görünmez). */
export const PREVIEW_MIN_PX = 1180
/** Kişisel tercih (personalStorage önekiyle çıkışta silinir). */
export const PREVIEW_STORAGE_KEY = 'sm.te.preview'
/** Yazma bu kadar durunca önizleme yeniden kurulur (her tuşta değil). */
export const PREVIEW_SETTLE_MS = 300
/** Bir gösterge bölümünde en çok bu kadar satır (gerisi "+N"). */
export const PREVIEW_MAX_ROWS = 60
/** Bir konu bölümünde en çok bu kadar konu. */
export const PREVIEW_MAX_TOPICS = 30

const PREVIEW_TYPES = new Set(['number', 'percent', 'yesno', 'text', 'textarea'])

/** Kayıtlı tercih (okunamazsa kapalı). */
export function readPreviewPref() {
  try { return typeof localStorage !== 'undefined' && localStorage.getItem(PREVIEW_STORAGE_KEY) === '1' } catch { return false }
}

/** Tercihi yazar (yazılamazsa sessiz — bu sekmede yine çalışır). */
export function writePreviewPref(on) {
  try {
    if (typeof localStorage === 'undefined') return
    if (on) localStorage.setItem(PREVIEW_STORAGE_KEY, '1')
    else localStorage.removeItem(PREVIEW_STORAGE_KEY)
  } catch { /* yazılamadı */ }
}

/** Anahtar görünür mü (ölçüm yok = 0 = görünmez). */
export function previewAvailable(width) {
  return Number.isFinite(width) && width >= PREVIEW_MIN_PX
}

function blank(v) {
  return v == null || (typeof v === 'string' && !v.trim())
}

/** Evet / Hayır şablon dilinde (PDF gibi; arayüz dili değil). */
function yesNoOf(lang) {
  return (b) => (lang === 'en' ? (b ? 'Yes' : 'No') : (b ? 'Evet' : 'Hayır'))
}

/** "Etiket: değer" — etiket boşsa yalnız değer. */
function labelled(label, value) {
  return label && String(label).trim() ? `${String(label).trim()}: ${value}` : value
}

function metricRows(template, section, fields, units, lang, resolve) {
  const rows = []
  let more = 0
  for (const f of section.fields || []) {
    if (!f || !PREVIEW_TYPES.has(f.type)) continue
    if (fieldExempt(f, fields)) continue
    const v = fields?.[f.id]
    // Boş uzun not PDF'te basılmaz (kural sunucuyla aynı); kısa alanlar "—" ile görünür
    if (f.type === 'textarea' && blank(v)) continue
    if (rows.length >= PREVIEW_MAX_ROWS) { more += 1; continue }
    const label = resolve ? resolve(f.label || '') : (f.label || '')
    if (f.type === 'textarea') {
      rows.push({ id: f.id, label, rich: String(v), empty: false })
      continue
    }
    const empty = blank(v)
    const text = f.type === 'text'
      ? (empty ? '—' : String(v))
      : formatValue(f, v, lang, yesNoOf(lang), units?.[f.id] ?? null)
    rows.push({ id: f.id, label, value: text, empty })
  }
  return { rows, more }
}

function issueTopics(template, section, list, fields, units, lang, resolve) {
  const opts = issueOptions(section, lang)
  const legacy = issueLegacy(opts)
  const topics = []
  let hidden = 0
  let more = 0
  for (const iss of list || []) {
    if (!iss || typeof iss !== 'object') continue
    if (issueHidden(section, iss, lang)) { hidden += 1; continue }
    if (topics.length >= PREVIEW_MAX_TOPICS) { more += 1; continue }
    const title = issueDisplayTitle(iss, section.item_title)
    const errorsUnit = units?.[`issues.${section.id}.${iss.id}.errors`] ?? null
    const customersUnit = units?.[`issues.${section.id}.${iss.id}.customers`] ?? null
    let lead = ''
    if (legacy) {
      const res = (x) => (resolve ? resolve(x || '') : (x || ''))
      const parts = []
      if (iss.customers != null) parts.push(labelled(res(section.customers_label), formatCount(iss.customers, lang, customersUnit)))
      if (iss.errors != null) parts.push(labelled(res(section.errors_label), formatCount(iss.errors, lang, errorsUnit)))
      lead = parts.join(' · ')
    } else {
      const share = issueShare(section, iss, template, fields)
      lead = issueLeadText(section, iss, share?.status === 'OK' ? share.value : null, lang, resolve, errorsUnit, customersUnit) || ''
    }
    const images = opts.allowImages
      ? Array.from({ length: ISSUE_IMAGES }, (_, k) => issueSlotId(section.id, iss.id, k + 1))
      : []
    topics.push({ id: iss.id, title, lead, description: blank(iss.description) ? '' : String(iss.description), imageSlots: images })
  }
  return { topics, hidden, more }
}

function tableFill(section, tables) {
  const rows = section.rows || []
  const cols = section.columns || []
  const data = tables?.[section.id] || {}
  let filled = 0
  for (const r of rows) {
    if (r?.group) continue
    for (const c of cols) {
      const v = data?.[r.id]?.[c.id]
      if (!blank(v)) filled += 1
    }
  }
  const total = rows.filter((r) => !r?.group).length * cols.length
  return { filled, total }
}

/**
 * Önizleme modeli — bölümler şablon sırasıyla; gömülü (özet kartında çizilen) gösterge bölümleri atlanır (değerleri
 * özetin cümlelerinde / açıklamalarında). `images` raporun görsel listesi ({id, slot_id}); `previous` geçen ayın aynı tür
 * alanları (fark kutucukları için).
 */
export function buildPreview({ template, values, previous = null, images = [], channelName = '', year = null, month = null,
  resolve = null, resolveText = null }) {
  const out = { sections: [], imageCount: 0 }
  if (!template || !Array.isArray(template.sections)) return out
  const lang = template.lang === 'en' ? 'en' : 'tr'
  const fields = values?.fields || {}
  const texts = values?.texts || {}
  const units = values?.units || null
  const targets = values?.targets || null
  const prevFields = previous?.fields || null
  const bySlot = new Map((Array.isArray(images) ? images : []).filter((i) => i && i.slot_id).map((i) => [i.slot_id, i]))
  const res = (x) => (resolve ? resolve(x || '') : (x || ''))
  for (const s of template.sections) {
    if (!s || !s.id) continue
    const title = res(s.title)
    if (s.kind === 'summary') {
      const tiles = summaryTiles(template, s, fields, targets, prevFields, channelName, year, month, units)
      const override = texts[s.id]
      // Boş elle metin otomatik demektir (sunucu boş geçersiz kılmayı saklamaz ve okurken yok sayar — TechErrorValues)
      const manual = typeof override === 'string' && override.trim() !== ''
      const blocks = manual ? [] : summaryBlocks(template, s, fields, texts, channelName, year, month, prevFields, targets, units)
      out.sections.push({ id: s.id, kind: 'summary', title, tiles, manual, text: manual ? String(override) : '', blocks })
      continue
    }
    if (s.kind === 'metrics') {
      if (hostOf(template, s)) continue
      const { rows, more } = metricRows(template, s, fields, units, lang, resolve)
      if (!rows.length) continue
      out.sections.push({ id: s.id, kind: 'metrics', title, rows, more })
      continue
    }
    if (s.kind === 'issues') {
      const { topics, hidden, more } = issueTopics(template, s, values?.issues?.[s.id], fields, units, lang, resolve)
      for (const tp of topics) {
        tp.images = tp.imageSlots.map((sid) => bySlot.get(sid)).filter(Boolean)
        out.imageCount += tp.images.length
      }
      out.sections.push({ id: s.id, kind: 'issues', title, topics, hidden, more })
      continue
    }
    if (s.kind === 'text') {
      const stored = texts[s.id]
      const text = stored != null ? String(stored) : (resolveText || resolve || ((x) => x))(s.text || '')
      if (blank(text)) continue
      out.sections.push({ id: s.id, kind: 'text', title, text })
      continue
    }
    if (s.kind === 'table') {
      const { filled, total } = tableFill(s, values?.tables)
      out.sections.push({ id: s.id, kind: 'table', title, filled, total })
      continue
    }
    if (s.kind === 'images') {
      const slots = (s.slots || []).map((slot) => ({ id: slot.id, label: res(slot.label), image: bySlot.get(slot.id) || null }))
      const filled = slots.filter((x) => x.image)
      out.imageCount += filled.length
      out.sections.push({ id: s.id, kind: 'images', title, images: filled, total: slots.length })
      continue
    }
    if (s.kind === 'trend') {
      out.sections.push({ id: s.id, kind: 'trend', title })
    }
  }
  return out
}

/** Şablonda önizlenecek bölüm var mı. */
export function hasPreviewable(template) {
  return !!template && Array.isArray(template.sections) && template.sections.length > 0
}
