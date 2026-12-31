/**
 * Şablon düzenleyicinin FORM ÖNİZLEMESİ ve "Başka kanaldan bölüm al" penceresinin saf kuralları (2026-12-25, paket D).
 * React'e ve ağa bağlı değildir; testler doğrudan çağırır.
 */

/** Bölümün kısa içerik özeti: kaç öğe taşıdığı (seçim kartında "Öğe sayısı: N"). */
export function sectionItemCount(section) {
  if (!section || typeof section !== 'object') return 0
  switch (section.kind) {
    case 'metrics': return (section.fields || []).length
    case 'images': return (section.slots || []).length
    case 'summary': return (section.lines || []).length
    case 'table': return (section.rows || []).length * Math.max(1, (section.columns || []).length)
    case 'trend': return (section.series || []).length
    case 'text': return String(section.text || '').trim() ? 1 : 0
    case 'issues': return 1
    default: return 0
  }
}

/**
 * Bölümün ön izleme satırları (seçim penceresinde "Bölümün içeriği"): her öğe için `{ id, label, type }`. Etiketler
 * HAM (yer tutucular çözülmemiş) döner; pencere kaynak kanalın adıyla çözer.
 */
export function sectionPreviewItems(section) {
  if (!section || typeof section !== 'object') return []
  switch (section.kind) {
    case 'metrics': return (section.fields || []).map((f) => ({ id: f.id, label: f.label || '', type: f.type || null, calc: !!f.calc }))
    case 'images': return (section.slots || []).map((s) => ({ id: s.id, label: s.label || '', type: s.width === 'full' ? 'full' : 'half' }))
    case 'summary': return (section.lines || []).map((l, i) => ({ id: `l${i}`, label: String(l || ''), type: 'line' }))
    case 'table': return (section.rows || []).map((r) => ({ id: r.id, label: r.label || '', type: r.group ? 'group' : 'row' }))
    case 'trend': return (section.series || []).map((id) => ({ id, label: id, type: 'series' }))
    default: return []
  }
}

/** Örnek sayı: sabit ve okunabilir (önizleme her açılışta aynı görünür). */
const SAMPLE_BIG = 1250000
const SAMPLE_COUNT = 1200
const SAMPLE_STEP = 150
const SAMPLE_MINUS = 300
const SAMPLE_PERCENT = 1.5

/**
 * Önizlemenin örnek değerleri: özet cümleleri ve otomatik hesaplar boş kalmasın diye her girişe sabit bir değer.
 * Kurallar (rapor düzenleyicisinin hesabı anlamlı sonuç versin diye):
 * - Bir oranın yalnız PAYDASI olan sayı alanı büyük (1.250.000); pay / çıkarılan alanlar küçük (pay ≤ payda).
 * - Otomatik hesaplanan alan boş bırakılır — hesap onu doldurur.
 * - Evet / hayır alanı "Evet": hiçbir alan baştan muaf olmaz; kullanıcı "Hayır" seçerek muafiyeti görür.
 * - Yüzde alanı hedefi varsa hedef, yoksa %1,5. Metin alanları `textSample` (verilmezse boş).
 * Dönüş rapor düzenleyicinin değer biçimidir: `{ fields, units, targets, texts, tables, scale_ok }`.
 */
export function sampleValues(template, { textSample = null } = {}) {
  const out = { fields: {}, units: {}, targets: {}, texts: {}, tables: {}, scale_ok: {} }
  const sections = Array.isArray(template?.sections) ? template.sections : []
  const fields = []
  for (const s of sections) if (s?.kind === 'metrics') for (const f of (s.fields || [])) if (f?.id) fields.push(f)
  const dens = new Set()
  const small = new Set()
  const minus = new Set()
  for (const f of fields) {
    const c = f.calc
    if (!c || typeof c !== 'object') continue
    if (c.den) dens.add(c.den)
    if (c.num) small.add(c.num)
    if (c.minus) minus.add(c.minus)
    if (c.of) small.add(c.of)
  }
  let n = 0
  for (const f of fields) {
    if (f.calc) continue
    if (f.type === 'number') {
      if (minus.has(f.id)) out.fields[f.id] = SAMPLE_MINUS
      else if (dens.has(f.id) && !small.has(f.id)) out.fields[f.id] = SAMPLE_BIG
      else out.fields[f.id] = SAMPLE_COUNT + SAMPLE_STEP * n++
    } else if (f.type === 'percent') {
      out.fields[f.id] = Number.isFinite(f.target) ? f.target : SAMPLE_PERCENT
    } else if (f.type === 'yesno') {
      out.fields[f.id] = true
    } else if ((f.type === 'text' || f.type === 'textarea') && textSample) {
      out.fields[f.id] = textSample
    }
  }
  return out
}

/**
 * Önizlemede gösterilen bölüm sırası: üst düzeyde çizilenler (bir özet kartına gömülü gösterge bölümü kendi kartıyla
 * değil, özet kartının içinde çizilir — rapor düzenleyicisinin kuralı). `hostOf(template, section)` dışarıdan verilir.
 */
export function topLevelSections(template, hostOf) {
  const sections = Array.isArray(template?.sections) ? template.sections : []
  return sections.filter((s) => s && !(typeof hostOf === 'function' && hostOf(template, s)))
}
