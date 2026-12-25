// Şablon düzenleyicinin taslak işlemleri (paket D, 2026-12-25): sürükleyerek / klavyeyle sıralama, bölüm / alan / görsel
// yuvası kopyalama ve başka kanaldan TEK bölüm alma. Saf işlevler — yalnız taslağı değiştirir, kaydetmez; sunucu kaydı yine
// doğrular. Kimlikler şablon genelinde tekildir ve ASLA yeniden kullanılmaz (`newId`): silinmiş bir alanın kimliği yeni bir
// alana verilirse eski raporların değerleri / görselleri ona bağlanırdı.
import {
  LIMITS, allFields, allSlots, calcInput, calcRatioRef, canonicalTemplate, effectiveBetter, effectiveTarget, newId, summaryRefs,
} from './techErrorModel.js'

/** Sunucunun şablon JSON sınırı (TechErrorTemplate.MAX_JSON_CHARS = 64 * 1024). */
export const TEMPLATE_MAX_CHARS = 64 * 1024

/** Hangi liste hangi bölüm türünde yaşar (bölümler arası taşıma yalnız aynı türe). */
export const ITEM_SECTION_KIND = Object.freeze({ fields: 'metrics', slots: 'images' })

/** Şablonun kanonik JSON uzunluğu (sunucu sınırına yakın bir ölçü). */
export function templateChars(tpl) {
  return JSON.stringify(canonicalTemplate(tpl) ?? null).length
}

/** Listede `from` sırasındaki öğeyi `to` sırasına taşı (sınır kırpılır; değişiklik yoksa aynı dizi döner). */
export function moveTo(list, from, to) {
  if (!Array.isArray(list) || from < 0 || from >= list.length) return list
  const target = Math.max(0, Math.min(list.length - 1, to))
  if (target === from) return list
  const out = list.slice()
  const [it] = out.splice(from, 1)
  out.splice(target, 0, it)
  return out
}

/** Sürükle-bırak: `from` öğesi `target` öğesinin önüne / arkasına bırakılınca yeni sırası. */
export function dropIndex(from, target, position) {
  const p = position === 'before' ? target : target + 1
  return from < p ? p - 1 : p
}

/** Bölümü yeni sıraya taşı; değişiklik yoksa aynı taslak döner. */
export function reorderSection(draft, sectionId, toIndex) {
  const sections = draft?.sections || []
  const from = sections.findIndex((s) => s.id === sectionId)
  if (from < 0) return draft
  const next = moveTo(sections, from, toIndex)
  return next === sections ? draft : { ...draft, sections: next }
}

/** Alan / yuvanın yeri: `{ sectionIndex, index }` ya da null. */
export function locateItem(draft, list, itemId) {
  const sections = draft?.sections || []
  for (let si = 0; si < sections.length; si++) {
    const items = sections[si][list]
    if (!Array.isArray(items)) continue
    const index = items.findIndex((x) => x.id === itemId)
    if (index >= 0) return { sectionIndex: si, index }
  }
  return null
}

/** Duyuru için yer bilgisi: bölüm, sıra (0'dan) ve listedeki öğe sayısı. */
export function itemPosition(draft, list, itemId) {
  const at = locateItem(draft, list, itemId)
  if (!at) return null
  const section = draft.sections[at.sectionIndex]
  return { section, sectionIndex: at.sectionIndex, index: at.index, count: section[list].length }
}

function withSection(draft, index, section) {
  const sections = draft.sections.slice()
  sections[index] = section
  return { ...draft, sections }
}

/**
 * Alanı / yuvayı aynı ya da AYNI TÜRDEN başka bir bölümün `targetIndex` sırasına taşı. Sonuç `{ draft }` ya da
 * `{ error }`: `missing`, `kind` (hedef başka türden), `last` (bölümün son öğesi bölümden çıkamaz — boş bölüm kaydedilmez),
 * `full` (hedefte alan sınırı).
 */
export function moveItem(draft, list, itemId, targetSectionId, targetIndex) {
  const at = locateItem(draft, list, itemId)
  if (!at) return { error: 'missing' }
  const sections = draft.sections
  const ti = sections.findIndex((s) => s.id === targetSectionId)
  if (ti < 0 || sections[ti].kind !== ITEM_SECTION_KIND[list]) return { error: 'kind' }
  if (ti === at.sectionIndex) {
    const items = sections[ti][list]
    const next = moveTo(items, at.index, targetIndex)
    return { draft: next === items ? draft : withSection(draft, ti, { ...sections[ti], [list]: next }) }
  }
  const src = sections[at.sectionIndex]
  if ((src[list] || []).length <= 1) return { error: 'last' }
  const dst = sections[ti]
  if (list === 'fields' && (dst.fields || []).length >= LIMITS.fieldsPerSection) return { error: 'full' }
  const item = src[list][at.index]
  const dstItems = (dst[list] || []).slice()
  dstItems.splice(Math.max(0, Math.min(dstItems.length, targetIndex)), 0, item)
  const out = sections.slice()
  out[at.sectionIndex] = { ...src, [list]: src[list].filter((_, i) => i !== at.index) }
  out[ti] = { ...dst, [list]: dstItems }
  return { draft: { ...draft, sections: out } }
}

/**
 * Klavyeyle bir adım (↑ −1 / ↓ +1): bölüm içinde komşu sıraya; bölümün başında / sonunda AYNI TÜRDEN önceki bölümün
 * sonuna / sonraki bölümün başına. Gidecek yer yoksa `{ error: 'edge' }`.
 */
export function stepItem(draft, list, itemId, delta) {
  const at = locateItem(draft, list, itemId)
  if (!at) return { error: 'missing' }
  const sections = draft.sections
  const items = sections[at.sectionIndex][list]
  const j = at.index + delta
  if (j >= 0 && j < items.length) return moveItem(draft, list, itemId, sections[at.sectionIndex].id, j)
  const dir = delta < 0 ? -1 : 1
  for (let k = at.sectionIndex + dir; k >= 0 && k < sections.length; k += dir) {
    if (sections[k].kind !== ITEM_SECTION_KIND[list]) continue
    return moveItem(draft, list, itemId, sections[k].id, dir < 0 ? (sections[k][list] || []).length : 0)
  }
  return { error: 'edge' }
}

// ── Kopyalama / başka kanaldan alma ───────────────────────────────────────────────────────────────────

/** Kopya adı eki — ŞABLON dilinde (raporun dili, arayüzün değil). */
export function copySuffix(lang) {
  return lang === 'en' ? ' (copy)' : ' (kopya)'
}

/** Metne kopya eki; toplam `max` karakteri aşmaz (taban kesilir, ek korunur; vekil çift bölünmez). */
export function withCopySuffix(text, lang, max) {
  const suffix = copySuffix(lang)
  const base = Array.from(String(text ?? '').trim())
  if (!base.length) return suffix.trim()
  const room = Math.max(0, max - suffix.length)
  return (base.length > room ? base.slice(0, room).join('').trimEnd() : base.join('')) + suffix
}

/** Aynı işlemde birden çok yeni kimlik: her biri hem şablonda hem bu işlemde üretilenlerde yoktur. */
export function idFactory(template, now = Date.now(), rand = Math.random) {
  const extra = []
  return (prefix) => {
    const shadow = { ...template, sections: [...(template?.sections || []), { id: '', fields: extra.map((id) => ({ id })) }] }
    const id = newId(prefix, shadow, now, rand)
    extra.push(id)
    return id
  }
}

const CALC_REF_KEYS = (calc) => (calc?.kind === 'ratio' ? ['num', 'minus', 'den'] : calc?.kind && calc.kind !== 'issue_sum' ? ['of'] : [])

/** Özet cümlesindeki başvuruları yeniden yaz; çözülemeyen bir başvuru varsa null (cümle düşer). */
export function rewriteLine(line, mapId) {
  const str = String(line ?? '')
  const refs = summaryRefs(str)
  let out = str
  for (let i = refs.length - 1; i >= 0; i--) {
    const r = refs[i]
    const next = mapId(r.id, 'line', { ref: r.kind, choice: r.yes != null })
    if (next == null) return null
    if (next === r.id) continue
    const prefix = `{${r.kind}:`
    const body = out.slice(r.start + prefix.length, r.end - 1)
    const q = r.kind === 'f' ? body.indexOf('?') : -1
    const idPart = q < 0 ? body : body.slice(0, q)
    const at = idPart.indexOf(r.id)
    const newIdPart = at < 0 ? next : idPart.slice(0, at) + next + idPart.slice(at + r.id.length)
    out = out.slice(0, r.start) + prefix + newIdPart + (q < 0 ? '' : body.slice(q)) + '}' + out.slice(r.end)
  }
  return out
}

/**
 * Bölümün başvurularını `mapId(id, kind, ctx)` ile yeniden yazar (`kind`: skip, calc, line, tile, series, ratio, host;
 * `ctx`: hesapta `{ calc: tür, key }`, cümlede `{ ref: f|d|t|dt, choice }`); null dönen başvuru düşer ve `dropped` listesine
 * yazılır (alan bağı / hesap kaldırılır, cümle düşer …).
 */
export function rewriteSectionRefs(section, mapId, dropped = []) {
  const out = { ...section }
  if (Array.isArray(section.fields)) {
    out.fields = section.fields.map((f) => {
      const o = { ...f }
      if (f.skip_if_no) {
        const n = mapId(f.skip_if_no, 'skip')
        if (n == null) {
          delete o.skip_if_no
          dropped.push({ kind: 'skip', owner: f.label || f.id, ref: f.skip_if_no })
        } else o.skip_if_no = n
      }
      const keys = CALC_REF_KEYS(f.calc)
      if (keys.length) {
        const c = { ...f.calc }
        let missing = null
        for (const k of keys) {
          if (typeof c[k] !== 'string' || c[k] === '') continue
          const n = mapId(c[k], 'calc', { calc: f.calc.kind, key: k })
          if (n == null) { missing = c[k]; break }
          c[k] = n
        }
        if (missing != null) {
          delete o.calc
          dropped.push({ kind: 'calc', owner: f.label || f.id, ref: missing })
        } else o.calc = c
      }
      return o
    })
  }
  if (Array.isArray(section.lines)) {
    out.lines = []
    for (const line of section.lines) {
      const r = rewriteLine(line, mapId)
      if (r == null) dropped.push({ kind: 'line', owner: section.title || section.id, text: String(line ?? '') })
      else out.lines.push(r)
    }
  }
  for (const [key, kind] of [['tiles', 'tile'], ['series', 'series']]) {
    if (!Array.isArray(section[key])) continue
    out[key] = []
    for (const id of section[key]) {
      const n = mapId(id, kind)
      if (n == null) dropped.push({ kind, owner: section.title || section.id, ref: id })
      else out[key].push(n)
    }
  }
  if (typeof section.ratio_of === 'string' && section.ratio_of.trim()) {
    const n = mapId(section.ratio_of.trim(), 'ratio')
    if (n == null) {
      delete out.ratio_of
      dropped.push({ kind: 'ratio', owner: section.title || section.id, ref: section.ratio_of.trim() })
    } else out.ratio_of = n
  }
  if (section.host) {
    const n = mapId(section.host, 'host')
    if (n == null) {
      delete out.host
      dropped.push({ kind: 'host', owner: section.title || section.id, ref: section.host })
    } else out.host = n
  }
  return out
}

/** Bölümün iç kimliklerine (alan / yuva / sütun / satır) yeni kimlik haritası. */
function freshItemIds(section, idf) {
  const map = new Map()
  for (const [list, prefix] of [['fields', 'f'], ['slots', 'g'], ['columns', 'c'], ['rows', 'r']]) {
    for (const x of section[list] || []) if (x?.id && !map.has(x.id)) map.set(x.id, idf(prefix))
  }
  return map
}

function withFreshIds(section, sectionId, map) {
  const out = { ...section, id: sectionId }
  for (const list of ['fields', 'slots', 'columns', 'rows']) {
    if (Array.isArray(out[list])) out[list] = out[list].map((x) => ({ ...x, id: map.get(x.id) ?? x.id }))
  }
  return out
}

/** Bölüm eklenebilir mi (bölüm / yuva sınırı)? Hata kodu ya da null. */
function addSectionError(draft, section) {
  if ((draft.sections || []).length >= LIMITS.sections) return 'sections'
  const slots = section.kind === 'images' ? (section.slots || []).length : 0
  if (slots && allSlots(draft).length + slots > LIMITS.slots) return 'slots'
  return null
}

function sizeChecked(result) {
  return templateChars(result.draft) > TEMPLATE_MAX_CHARS ? { error: 'size' } : result
}

/**
 * Bölümün kopyası hemen arkasına: bölüm ve içindeki her alan / yuva / sütun / satır YENİ kimlik alır; bölüm İÇİNE
 * başvuranlar (Hayır'da sorma, hesap, cümle, kutucuk, trend, pay, gömülme) kopyaya bağlanır, dışarıya başvuranlar aynen
 * kalır. Başlığa şablon dilinde kopya eki. `{ draft, id }` ya da `{ error }` (`missing`, `sections`, `slots`, `size`).
 */
export function duplicateSection(draft, sectionId, { now, rand } = {}) {
  const idx = (draft?.sections || []).findIndex((s) => s.id === sectionId)
  if (idx < 0) return { error: 'missing' }
  const sec = draft.sections[idx]
  const err = addSectionError(draft, sec)
  if (err) return { error: err }
  const idf = idFactory(draft, now, rand)
  const id = idf('s')
  const map = freshItemIds(sec, idf)
  const copy = withFreshIds(rewriteSectionRefs(sec, (ref) => map.get(ref) ?? ref), id, map)
  copy.title = withCopySuffix(sec.title, draft.lang, LIMITS.title)
  const sections = draft.sections.slice()
  sections.splice(idx + 1, 0, copy)
  return sizeChecked({ draft: { ...draft, sections }, id })
}

/**
 * Alan ya da görsel yuvasının kopyası hemen arkasına (yeni kimlik, etikete kopya eki). Hesap ve "Hayır'da sorma" bağları
 * aynen kalır. `list`: `fields` | `slots`. `{ draft, id }` ya da `{ error }` (`missing`, `fields`, `slots`, `size`).
 */
export function duplicateItem(draft, list, itemId, { now, rand } = {}) {
  const at = locateItem(draft, list, itemId)
  if (!at) return { error: 'missing' }
  const sec = draft.sections[at.sectionIndex]
  if (list === 'fields' && sec.fields.length >= LIMITS.fieldsPerSection) return { error: 'fields' }
  if (list === 'slots' && allSlots(draft).length >= LIMITS.slots) return { error: 'slots' }
  const item = sec[list][at.index]
  const id = idFactory(draft, now, rand)(list === 'fields' ? 'f' : 'g')
  const copy = { ...item, id, label: withCopySuffix(item.label, draft.lang, LIMITS.label) }
  const items = sec[list].slice()
  items.splice(at.index + 1, 0, copy)
  return sizeChecked({ draft: withSection(draft, at.sectionIndex, { ...sec, [list]: items }), id })
}

/** Hesap başvurusu sunucu kuralına uyuyor mu: oran → sayı (hesapsız ya da konulardan toplam), değişim / artış → hesapsız
 * sayı, karşılaştırma → şablonda hedefi ve yönü olan yüzde (TechErrorCalc.ratioRef / input / result). */
function calcRefFits(f, calcKind) {
  if (calcKind === 'compare') return f.type === 'percent' && effectiveTarget(f, null) != null && effectiveBetter(f) !== 'none'
  if (calcKind === 'ratio') return calcRatioRef(f)
  return calcInput(f)
}

/** Özet cümlesi başvurusu: seçim yalnız evet/hayırda, uzun açıklama özete girmez, fark sayı / yüzdede, hedef ve hedefe
 * uzaklık hedefli yüzdede (techErrorModel.summaryLineIssues ile aynı kural). */
function lineRefFits(f, ctx) {
  if (f.type === 'textarea') return false
  if (ctx?.choice && f.type !== 'yesno') return false
  if (ctx?.ref === 'd') return f.type === 'number' || f.type === 'percent'
  if (ctx?.ref === 't' || ctx?.ref === 'dt') return effectiveTarget(f, null) != null
  return true
}

/**
 * Başka kanalın şablonundaki TEK bölümü taslağın sonuna ekler. Bölüm ve her öğesi YENİ kimlik alır (kanallar varsayılan
 * şablondan geldiğinde kimlikler çakışır); bölüm içi başvurular yeni kimliklere bağlanır. Dışarıya başvuru yalnız bu
 * şablonda AYNI kimlikte, AYNI türde (Hayır'da sorma: evet/hayır, hesapsız; pay: sayı; gömülme: özet bölümü) bir hedef
 * varsa korunur (`relinked`), yoksa düşer (`dropped`). Etiketler yazıldığı gibi kalır; dil farkı `langDiffers`.
 * `{ draft, id, dropped, relinked, langDiffers }` ya da `{ error }` (`missing`, `sections`, `slots`, `size`).
 */
export function importSection(draft, srcTemplate, srcSectionId, { now, rand } = {}) {
  const src = (srcTemplate?.sections || []).find((s) => s.id === srcSectionId)
  if (!src) return { error: 'missing' }
  const err = addSectionError(draft, src)
  if (err) return { error: err }
  const idf = idFactory(draft, now, rand)
  const id = idf('s')
  const map = freshItemIds(src, idf)
  const targetFields = new Map(allFields(draft).map((f) => [f.id, f]))
  const srcFields = new Map(allFields(srcTemplate).map((f) => [f.id, f]))
  const relinked = []
  // Sunucunun kuralları (TechErrorTemplate.resolveSkipRefs / trendable, TechErrorCalc.input / ratioRef / compare,
  // TechErrorSummary): uymayan bağ kopyalanmaz, düşer. Kaynak şablonda OLMAYAN alana başvuru (kaynakta zaten kopuk)
  // taslaktaki aynı kimlikli bambaşka bir alana bağlanmaz.
  const relinkable = (ref, kind, ctx) => {
    if (kind === 'host') return (draft.sections || []).some((s) => s.id === ref && s.kind === 'summary')
    const tf = targetFields.get(ref)
    const sf = srcFields.get(ref)
    if (!tf || !sf || sf.type !== tf.type) return false
    if (kind === 'skip') return tf.type === 'yesno' && !tf.calc?.kind && !tf.skip_if_no
    if (kind === 'ratio') return tf.type === 'number'
    if (kind === 'calc') return calcRefFits(tf, ctx?.calc)
    if (kind === 'line') return lineRefFits(tf, ctx)
    if (kind === 'tile' || kind === 'series') return tf.type === 'number' || tf.type === 'percent'
    return true
  }
  const dropped = []
  const copy = withFreshIds(rewriteSectionRefs(src, (ref, kind, ctx) => {
    if (map.has(ref)) return map.get(ref)
    if (!relinkable(ref, kind, ctx)) return null
    if (!relinked.some((r) => r.ref === ref)) {
      const target = kind === 'host' ? draft.sections.find((s) => s.id === ref) : targetFields.get(ref)
      relinked.push({ kind, ref, label: (kind === 'host' ? target?.title : target?.label) || ref })
    }
    return ref
  }, dropped), id, map)
  const labelOf = (ref) => srcFields.get(ref)?.label || (srcTemplate.sections || []).find((s) => s.id === ref)?.title || ref
  const result = sizeChecked({
    draft: { ...draft, sections: [...draft.sections, copy] },
    id,
    dropped: dropped.map((d) => (d.ref ? { ...d, refLabel: labelOf(d.ref) } : d)),
    relinked,
    langDiffers: (srcTemplate?.lang === 'en' ? 'en' : 'tr') !== (draft?.lang === 'en' ? 'en' : 'tr'),
  })
  return result
}
