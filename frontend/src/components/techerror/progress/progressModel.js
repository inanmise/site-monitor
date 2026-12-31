/**
 * Kanal teknik hata raporunun DOLULUK ölçüsü ve düzenleyicide "sıradaki boş alan" / alan arama kuralları (2026-12-25,
 * UX paketi A — "Hızlı ilerleme"). Saf modül: React yok, ağ yok.
 *
 * Doluluk Java ikiziyle AYNI kuraldır (`service/techerror/TechErrorReadiness.java`) ve tek doğruluk tablosunu paylaşır
 * (`TechErrorReadinessTest.PROGRESS_TABLE` — `techErrorProgressModel.test.js` Java kaynağından okur):
 *   - `metrics` bölümlerinin number / percent / yesno alanları (gömülenler dahil); muaf alan sayılmaz; formülü kullanılabilen
 *     hesaplanan alan sayılmaz (MANUAL / BAD_REF elle girilir, sayılır); sonucu "düzeltilecek girdi" olan hesaplı alan
 *     (`readinessModel.fixableCalc` — hazırlık listesiyle aynı kural) BOŞ sayılır, asla dolu değil; dolu = boş olmayan değer;
 *   - `images` bölümlerinin yuvaları (konu görselleri isteğe bağlı, sayılmaz); dolu = yuvada görsel var;
 *   - konuların zorunlu cevapları: Kesinti Evet → Kesinti ID; geçerli bir saat girildiyse başlangıç + bitiş, ikisi varsa tarih.
 * Görseller bilinmiyorsa (`images` dizi değil) ölçü bilinmez → null: yüzde gösterilmez, asla "tamam" denmez.
 */
import { CALC_MANUAL, fieldExempt, issueOptions, issueTime, isRealDate } from '../techErrorModel.js'
import { foldSearchText } from '../../../utils/monitorFilters.js'
import { fixableCalc } from '../readinessModel.js'

/** Sayılan rakam alanı türleri (Java `TechErrorReadiness.FIGURE_TYPES`). */
export const PROGRESS_FIGURE_TYPES = ['number', 'percent', 'yesno']

const isBlank = (v) => v == null || (typeof v === 'string' && v.trim() === '')

/** Aşağı yuvarlanmış yüzde; toplam 0 / bilinmiyor → null (100 yalnız hepsi doluyken). */
export function progressPercent(p) {
  if (!p || !Number.isFinite(p.total) || p.total <= 0) return null
  return Math.floor((Math.max(0, p.filled) * 100) / p.total)
}

/**
 * @param {object} a
 * @param {object} a.template raporun kopyalanmış şablonu
 * @param {object} a.values   değerler (taslak ya da saklı)
 * @param {object} [a.calc]   `calcResults(...)` çıktısı (hesaplanan alanların durumu)
 * @param {Array}  a.images   raporun görselleri (`slot_id`); dizi değilse ölçü bilinmez
 * @returns {{filled:number,total:number,percent:number|null}|null}
 */
export function reportProgress({ template, values, calc, images }) {
  if (!template || !Array.isArray(template.sections) || !Array.isArray(images)) return null
  const v = values || {}
  const fields = v.fields || {}
  const slots = new Set(images.map((i) => i?.slot_id).filter(Boolean))
  let filled = 0
  let total = 0
  for (const s of template.sections) {
    if (!s) continue
    if (s.kind === 'metrics') {
      for (const f of s.fields || []) {
        if (!f || !PROGRESS_FIGURE_TYPES.includes(f.type)) continue
        if (fieldExempt(f, fields)) continue
        const res = f.calc ? calc?.[f.id] : null
        // Düzeltilebilir sonuçsuzluk (girdi yanlış): hazırlık listesindeki gibi boş sayılır
        if (res && fixableCalc(f, res, fields)) {
          total++
          continue
        }
        if (res && !CALC_MANUAL.has(res.status)) continue
        total++
        if (!isBlank(fields[f.id])) filled++
      }
    } else if (s.kind === 'images') {
      for (const sl of s.slots || []) {
        if (!sl) continue
        total++
        if (slots.has(sl.id)) filled++
      }
    } else if (s.kind === 'issues') {
      const list = v.issues?.[s.id]
      if (!Array.isArray(list)) continue
      const o = issueOptions(s)
      for (const i of list) {
        if (!i) continue
        if (o.askOutage && i.outage === true) {
          total++
          if (typeof i.outage_id === 'string' && i.outage_id.trim()) filled++
        }
        if (o.askTime) {
          const a = !!issueTime(i.start)
          const b = !!issueTime(i.end)
          if (a || b) {
            total += 2
            filled += (a ? 1 : 0) + (b ? 1 : 0)
          }
          if (a && b) {
            total++
            if (typeof i.date === 'string' && i.date && isRealDate(i.date)) filled++
          }
        }
      }
    }
  }
  return { filled, total, percent: progressPercent({ filled, total }) }
}

/**
 * Doluluk çubuğunun görünümü. `readiness` (`reportReadiness`) hazır bilgisini verir: yeşil YALNIZ rapor hazırken (her şey
 * biliniyor ve kalem yok).
 *   state: 'unknown' (ölçü bilinmez — görsel listesi okunamadı: yüzde yok), 'empty' (sayılacak şey yok), 'partial', 'full'
 *   (boş alan yok ama uyarı var ya da hazırlık bilinmiyor / tam değil), 'ready' (hazır).
 * Hazırlığın bilinmemesi yalnız ALICI bilgisinden geliyorsa (görseller biliniyorsa ölçü kesindir) sayılar gösterilir, yeşil
 * gösterilmez.
 */
export function progressView(progress, readiness) {
  if (!progress) return { state: 'unknown', percent: null, filled: null, total: null }
  const { filled, total } = progress
  if (!total) return { state: readiness?.ready ? 'ready' : 'empty', percent: null, filled, total }
  const percent = progressPercent(progress)
  if (filled < total) return { state: 'partial', percent, filled, total }
  return { state: readiness?.ready ? 'ready' : 'full', percent, filled, total }
}

/** Hazırlık maddesinin kararlı anahtarı (imleç). */
export function readyItemKey(it) {
  if (!it) return ''
  return [it.kind, it.sectionId || '', it.fieldId || it.slotId || '', it.issueId || '', it.part || '', it.index ?? ''].join('|')
}

/** "Sıradaki boş alan"ın gezebileceği maddeler: boş (uyarı değil) ve sayfada hedefi olan maddeler (alıcı maddeleri hariç). */
export function emptyNavItems(readiness) {
  return (readiness?.items || []).filter((it) => it.severity === 'empty' && it.kind !== 'teamEmail' && it.kind !== 'noApprover')
}

/**
 * Sıradaki boş madde. `cursor` = son gidilen `{ key, index }`. Aynı madde hâlâ listedeyse ondan sonrakine, değilse (doldurulmuş)
 * aynı sıradakine geçilir; sonda başa döner. Boş liste → null.
 */
export function nextEmptyItem(items, cursor) {
  if (!Array.isArray(items) || items.length === 0) return { item: null, index: -1 }
  if (!cursor || cursor.key == null) return { item: items[0], index: 0 }
  const at = items.findIndex((it) => readyItemKey(it) === cursor.key)
  let idx
  if (at >= 0) idx = (at + 1) % items.length
  else idx = Number.isInteger(cursor.index) && cursor.index >= 0 ? cursor.index % items.length : 0
  return { item: items[idx], index: idx }
}

/** "Sıradaki boş alana git" kısayolu: Alt+N (Mac Option ölü tuş → `e.code`), değiştiricisiz, IME dışında. */
export function isNextEmptyShortcut(e) {
  if (!e || !e.altKey || e.ctrlKey || e.metaKey || e.shiftKey) return false
  if (e.isComposing || e.keyCode === 229) return false
  return e.code === 'KeyN' || e.key === 'n' || e.key === 'N'
}

/** Arama sonuçlarının üst sınırı (listbox kısa kalır). */
export const FIELD_SEARCH_LIMIT = 12

/**
 * Düzenleyicide aranabilecek her şey: bölümler, alanlar, görsel yuvaları, konular. `label` çözülmüş ad (yer tutucular dolu),
 * `section` bölüm başlığı, `target` = `readinessTarget` biçimi ({ sectionId, topic: [bölüm, konu] | null, selector }).
 *   resolve(text) → çözülmüş metin; topicTitle(section, issue, index) → konunun görünen adı.
 */
export function searchEntries(template, values, { resolve = (s) => s || '', topicTitle } = {}) {
  const out = []
  if (!template || !Array.isArray(template.sections)) return out
  const css = (s) => String(s).replace(/["\\]/g, '\\$&')
  for (const s of template.sections) {
    if (!s || !s.id) continue
    const sTitle = resolve(s.title) || ''
    // Gömülü (özet kartında) bölüm kendi kartına sahip değildir: hedef ev sahibi kartıdır
    const cardId = s.kind === 'metrics' && s.host ? s.host : s.id
    out.push({ kind: 'section', key: `s:${s.id}`, label: sTitle, section: '',
      target: { sectionId: cardId, topic: null, selector: `[data-section="${css(cardId)}"] [data-slot="te-section-toggle"]` } })
    if (s.kind === 'metrics') {
      for (const f of s.fields || []) {
        // Muaf alan (bağlı soru "Hayır") formda çizilmez: sonuçta görünmez, gidilemezdi
        if (!f?.id || fieldExempt(f, values?.fields || {})) continue
        out.push({ kind: 'field', key: `f:${f.id}`, label: resolve(f.label) || f.id, section: sTitle,
          target: { sectionId: cardId, topic: null, selector: `[data-field="values.${css(f.id)}"]` } })
      }
    } else if (s.kind === 'images') {
      for (const sl of s.slots || []) {
        if (!sl?.id) continue
        out.push({ kind: 'slot', key: `i:${sl.id}`, label: resolve(sl.label) || sl.id, section: sTitle,
          target: { sectionId: s.id, topic: null, selector: `[data-slot="te-image-slot"][data-slot-id="${css(sl.id)}"]` } })
      }
    } else if (s.kind === 'issues') {
      const list = values?.issues?.[s.id]
      if (Array.isArray(list)) {
        list.forEach((i, n) => {
          if (!i?.id) return
          const label = (topicTitle ? topicTitle(s, i, n) : '') || i.topic || ''
          out.push({ kind: 'topic', key: `t:${s.id}:${i.id}`, label, section: sTitle,
            target: { sectionId: s.id, topic: [s.id, i.id], selector: `[id="te-iss-${css(s.id)}-${css(i.id)}-topic"]` } })
        })
      }
    }
  }
  return out
}

/**
 * Türkçe katlanmış arama: her kelime adda ya da bölüm başlığında geçmeli. Önce adı sorgu ile başlayanlar, sonra adda geçenler,
 * sonra yalnız bölüm başlığında geçenler; en çok `limit` sonuç (+ toplam).
 */
export function searchFields(entries, query, limit = FIELD_SEARCH_LIMIT) {
  const q = foldSearchText(String(query || '').trim())
  if (!q) return { items: [], total: 0 }
  const words = q.split(/\s+/).filter(Boolean).slice(0, 6)
  const ranked = []
  for (const e of entries || []) {
    const name = foldSearchText(e.label || '')
    const sec = foldSearchText(e.section || '')
    if (!words.every((w) => name.includes(w) || sec.includes(w))) continue
    const rank = name.startsWith(q) ? 0 : words.every((w) => name.includes(w)) ? 1 : 2
    ranked.push({ e, rank })
  }
  ranked.sort((a, b) => a.rank - b.rank)
  return { items: ranked.slice(0, Math.max(1, limit)).map((r) => r.e), total: ranked.length }
}

/**
 * Kanal listesindeki dönem raporunun doluluğu (sunucu `overview` → `period_report.readiness {filled, total}`, eklemeli).
 * Rapor yoksa, alan yoksa (eski sunucu) ya da değerler geçersizse null — hiçbir şey çizilmez, asla "tamam" denmez. Sayılacak
 * şey yoksa (toplam 0) yüzde yoktur → null.
 */
export function channelReadiness(pr) {
  if (!pr || pr.id == null) return null
  const r = pr.readiness
  if (!r || typeof r !== 'object') return null
  const filled = r.filled
  const total = r.total
  if (!Number.isInteger(filled) || !Number.isInteger(total) || total <= 0 || filled < 0) return null
  const f = Math.min(filled, total)
  return { filled: f, total, percent: progressPercent({ filled: f, total }) }
}
