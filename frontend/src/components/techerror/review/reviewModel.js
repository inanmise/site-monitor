/**
 * Karşılaştırma ve gözden geçirme (B, 2026-12-25) — saf kurallar: "son değiştiren" anahtarları ve PO bölüm notları.
 *
 * Sunucu (`GET /reports/{id}/field-authors`) değişiklik geçmişinden alan başına SON yazanı verir; anahtarlar
 * TechErrorHistoryService.authorKey ile aynı: gösterge alanı `f:<alan>`, metin bölümü `x:<bölüm>`, özet `s:<bölüm>`,
 * tablo `t:<bölüm>`, anomali konusu `i:<bölüm>:<konu>`, görsel yuvası `img:<yuva>`. Bilinmeyen anahtar = çizim yok.
 *
 * PO notları (`GET /reports/{id}/review-notes`): taslak (`draft`, yalnız onaylayıcı görür) → gönderilmiş açık not
 * (`submitted_at` dolu, `resolved_at` boş) → çözülmüş. Gömülü (özet kartında çizilen) gösterge bölümüne düşülen not
 * özetin kartında gösterilir; şablonda artık olmayan bölümün notu özet bandında listelenir (kaybolmaz).
 */
import { hostOf } from '../techErrorModel.js'

/** Şablonda bölümü bulunmayan notların toplandığı anahtar (özet bandında listelenir). */
export const ORPHAN_SECTION = '__orphan__'

/**
 * Bölüm → bölüm düzeyinde "son değiştiren" anahtarları. Gösterge ve anomali bölümleri alan / konu düzeyinde gösterir
 * (bölüm satırı yok); görsel bölümü yuvalarından en yenisini gösterir.
 */
export function sectionAuthorKeys(template) {
  const m = new Map()
  for (const s of template?.sections || []) {
    if (!s?.id) continue
    if (s.kind === 'summary') m.set(s.id, [`s:${s.id}`])
    else if (s.kind === 'text') m.set(s.id, [`x:${s.id}`])
    else if (s.kind === 'table') m.set(s.id, [`t:${s.id}`])
    else if (s.kind === 'images') m.set(s.id, (s.slots || []).filter((x) => x?.id).map((x) => `img:${x.id}`))
  }
  return m
}

function atMs(a) {
  if (!a?.at) return NaN
  const s = /[zZ]|[+-]\d\d:?\d\d$/.test(a.at) ? a.at : `${a.at}Z`
  return new Date(s).getTime()
}

/** Anahtarlar arasından EN YENİ yazar (zamanı okunamayan atlanır); hiçbiri yoksa null. */
export function newestAuthor(keys, list) {
  if (!keys || !list?.length) return null
  let best = null
  let bestMs = -Infinity
  for (const k of list) {
    const a = keys[k]
    const ms = atMs(a)
    if (!a || !Number.isFinite(ms)) continue
    if (ms > bestMs) { best = a; bestMs = ms }
  }
  return best
}

/** Notun gösterildiği bölüm: gömülü gösterge bölümünün notu özetin kartında; şablonda olmayan → ORPHAN_SECTION. */
export function noteTargetSection(template, sectionId) {
  const s = (template?.sections || []).find((x) => x.id === sectionId)
  if (!s) return ORPHAN_SECTION
  const host = hostOf(template, s)
  return host ? host.id : s.id
}

export function isOpen(n) {
  return !!n?.submitted_at && !n?.resolved_at
}

export function isDraft(n) {
  return !!n?.draft || (!n?.submitted_at && !n?.resolved_at)
}

/**
 * Bölüm → { open: [], drafts: [] } (gönderiliş / yazılış sırasıyla, en eski önce). Çözülmüş notlar bölümde çizilmez.
 * Aynı sonuç için AYNI harita döner değil — çağıran useMemo ile tutar.
 */
export function notesBySection(notes, template) {
  const m = new Map()
  const list = Array.isArray(notes) ? [...notes] : []
  list.sort((a, b) => (Number(a?.id) || 0) - (Number(b?.id) || 0))
  for (const n of list) {
    if (!n) continue
    const open = isOpen(n)
    const draft = !open && isDraft(n)
    if (!open && !draft) continue
    const sid = noteTargetSection(template, n.section_id)
    let e = m.get(sid)
    if (!e) { e = { open: [], drafts: [] }; m.set(sid, e) }
    ;(open ? e.open : e.drafts).push(n)
  }
  return m
}

/** Açık notları olan bölümler, şablon sırasıyla (yetim notlar sonda). */
export function openSectionIds(byNotes, template) {
  const order = (template?.sections || []).map((s) => s.id)
  const out = order.filter((id) => (byNotes.get(id)?.open || []).length > 0)
  if ((byNotes.get(ORPHAN_SECTION)?.open || []).length) out.push(ORPHAN_SECTION)
  return out
}

/** Taslak notların sayısı (yalnız onaylayıcının gördüğü). */
export function draftCount(notes) {
  return (Array.isArray(notes) ? notes : []).filter((n) => n && !isOpen(n) && isDraft(n)).length
}

/**
 * Eski sunucu: 404 / 405 → özellik çizilmez (hata gösterilmez); öteki hatalar okunamadı. 403 ayrı bir durumdur
 * (`reviewForbidden`). `res` = `withStatus` cevabı.
 */
export function reviewUnsupported(res) {
  const s = res?.status
  return s === 404 || s === 405
}

/**
 * Erişim yok (403): "yetkiniz yok" notu çizilir; okuma KAPANMAZ — rapor değişince, kayıttan ve onay süreci değişince
 * yeniden denenir (yetki sonradan verilebilir; inceleme 2026-12-25).
 */
export function reviewForbidden(res) {
  return res?.status === 403
}

/** Onay sürecinin parmak izi — değişince notlar yeniden okunur (istek / karar / bayatlama). */
export function approvalFingerprint(detail, approval) {
  const a = approval || detail || null
  if (!a) return ''
  return [a.state || '', a.requested_at || '', a.decided_at || '', a.rev ?? ''].join('|')
}

/** Notun alan adı (bölümünde alan varsa); yoksa null. */
export function noteFieldLabel(template, note, resolve = (x) => x) {
  if (!note?.field_id) return null
  for (const s of template?.sections || []) {
    if (s.id !== note.section_id) continue
    const f = (s.fields || []).find((x) => x.id === note.field_id)
      || (s.kind === 'images' ? (s.slots || []).find((x) => x.id === note.field_id) : null)
    if (f) return resolve(f.label || f.title || f.id)
  }
  return null
}

/** Bölümün görünen adı (yer tutucular çözülmüş); şablonda yoksa null. */
export function sectionTitleOf(template, sectionId, resolve = (x) => x) {
  const s = (template?.sections || []).find((x) => x.id === sectionId)
  return s ? resolve(s.title || '') || s.id : null
}

/**
 * Not eklenebilecek bölümler (PO): şablondaki tüm bölümler, gömülü olanlar dahil (özet kartında çizilirler ama ayrı
 * bölümdür); başlığı çözülmüş. Alanları olan bölümde isteğe bağlı alan seçilir.
 */
export function noteSectionOptions(template, resolve = (x) => x) {
  return (template?.sections || []).filter((s) => s?.id).map((s) => ({
    id: s.id,
    title: resolve(s.title || '') || s.id,
    fields: s.kind === 'metrics' ? (s.fields || []).filter((f) => f?.id).map((f) => ({ id: f.id, label: resolve(f.label || '') || f.id }))
      : s.kind === 'images' ? (s.slots || []).filter((x) => x?.id).map((x) => ({ id: x.id, label: resolve(x.label || x.title || '') || x.id }))
        : [],
  }))
}
