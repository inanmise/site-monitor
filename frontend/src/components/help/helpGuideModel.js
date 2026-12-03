/**
 * Yardım sayfası kılavuz modeli (D3 paketi, 2026-12-03, öneri 15) — saf kurallar: okur görünümü (kullanıcı /
 * yönetim-operasyon) ve metin araması. React yok; HelpPage `useMemo` ile çağırır.
 *
 * <p><b>Görünüm.</b> Kılavuzun üst bölümleri (`## N. …`) iki okura ayrılır: kullanıcı (ürünü kullanan) ve yönetim /
 * operasyon (kuran, işleten). Numaralar TR ve EN kılavuzda aynıdır; HER numaralı bölüm iki kümeden TAM BİRİNDEDİR
 * (kapı testi iki kılavuzu da okur). "Tümü" kılavuzu olduğu gibi verir (varsayılan — hiçbir şey gizlenmez); süzülen
 * görünümde başlık önsözü kalır, numarasız bölümler (İçindekiler — gizli bölümlere bağlantı verir) düşer.
 *
 * <p><b>Arama.</b> Kılavuz `##` / `###` başlıklarından bölümlere bölünür (kod çitlerindeki `#` satırları başlık
 * sayılmaz — `mdToc.parseToc` ile aynı kural). Eşleşme Türkçe katlamayla (`foldSearchText`: İ/ı/i ve aksanlar) yapılır;
 * aranan metnin HER sözcüğü bölümün başlığında ya da gövdesinde geçmelidir. Sınırlar: sorgu ≤ {@link MAX_QUERY_CHARS},
 * ≤ {@link MAX_TOKENS} sözcük, bölüm gövdesi ≤ {@link MAX_SECTION_CHARS}, sonuç ≤ {@link MAX_RESULTS}; tarama doğrusal
 * (her bölüm bir kez katlanır, sorgu başına `includes` taraması), düzenli ifade yalnız satır başında.
 */
import { foldSearchText } from '../../utils/monitorFilters.js'
import { slugify } from '../../utils/mdToc.js'

export const GUIDE_AUDIENCES = Object.freeze(['all', 'user', 'ops'])

/** Kullanıcıya yönelik üst bölüm numaraları (ürün, alarmlar, bildirimler, izleme türleri, roller, ekranlar, sözlük). */
export const USER_SECTIONS = Object.freeze([1, 2, 3, 8, 9, 10, 11, 13, 14, 21])
/** Yönetim / operasyon bölümleri (mimari, topoloji, şema, akış, güvenlik, prosedür, dağıtım, HA, konfigürasyon, sürüm, kontrol listesi). */
export const OPS_SECTIONS = Object.freeze([4, 5, 6, 7, 12, 15, 16, 17, 18, 19, 20])

export const MIN_QUERY_CHARS = 2
export const MAX_QUERY_CHARS = 100
export const MAX_TOKENS = 6
export const MAX_SECTION_CHARS = 20_000
export const MAX_RESULTS = 30
export const SNIPPET_BEFORE = 60
export const SNIPPET_AFTER = 120

const FENCE_RE = /^\s*(```|~~~)/

/** Bilinen görünüm mü? Bilinmeyen değer "Tümü"dür (adres çubuğundan gelen bozuk değer bir şey gizlemesin). */
export function normalizeAudience(value) {
  return GUIDE_AUDIENCES.includes(value) ? value : 'all'
}

/** Satırları kod çiti bilgisiyle dolaşır: `fn(line, inFence)`. Çit açan / kapayan satır `inFence = true` sayılır. */
function eachLine(markdown, fn) {
  const lines = String(markdown ?? '').split('\n')
  let fence = null
  for (const line of lines) {
    const m = FENCE_RE.exec(line)
    if (m) {
      if (fence === null) fence = m[1]
      else if (fence === m[1]) fence = null
      fn(line, true)
      continue
    }
    fn(line, fence !== null)
  }
}

/** `## N. Başlık` satırının bölüm numarası; değilse null. */
function topSectionNumber(line) {
  const m = /^##\s+(\d{1,3})\.\s/.exec(line)
  return m ? Number(m[1]) : null
}

/** Kılavuzdaki numaralı üst bölümlerin numaraları (kapı testi için). */
export function guideSectionNumbers(markdown) {
  const out = []
  eachLine(markdown, (line, inFence) => {
    if (inFence || !/^##\s/.test(line)) return
    const n = topSectionNumber(line)
    if (n != null) out.push(n)
  })
  return out
}

/**
 * Görünüme göre süzülmüş kılavuz. `all` → aynen. Diğerleri: ilk `## ` satırından önceki önsöz kalır, ardından yalnız
 * kümesindeki numaralı bölümler. Kod çitinin içindeki `## ` satırı bölüm sınırı değildir.
 */
export function filterGuideByAudience(markdown, audience) {
  const a = normalizeAudience(audience)
  const text = String(markdown ?? '')
  if (a === 'all') return text
  const keep = new Set(a === 'user' ? USER_SECTIONS : OPS_SECTIONS)
  const out = []
  let state = 'preamble'   // preamble | keep | drop
  eachLine(text, (line, inFence) => {
    if (!inFence && /^##\s/.test(line)) {
      const n = topSectionNumber(line)
      state = n != null && keep.has(n) ? 'keep' : 'drop'
    }
    if (state !== 'drop') out.push(line)
  })
  return out.join('\n')
}

/** Başlık metninden markdown işaretleri (TOC ve başlık kimliğiyle aynı kural: `**` ve ters tırnak). */
function headingText(raw) {
  return raw.replace(/\*\*/g, '').replace(/`/g, '').trim()
}

/** Gövde satırını düz metne yaklaştırır (bağlantı → metni, vurgu / tablo işaretleri → boşluk). Doğrusal. */
function plainLine(line) {
  return line
    .replace(/!\[([^\]]{0,300})\]\([^)]{0,500}\)/g, '$1')
    .replace(/\[([^\]]{0,300})\]\([^)]{0,500}\)/g, '$1')
    .replace(/[*_`|>#]+/g, ' ')
}

/**
 * Arama dizini: `##` / `###` başlıklarıyla bölünmüş bölümler `{ id, title, level, plain, folded, foldedTitle }`.
 * Başlık kimliği HelpPage'in başlık `id`'si ile aynıdır (`slugify`); ilk başlıktan önceki metin dizine girmez.
 */
export function buildGuideIndex(markdown) {
  const sections = []
  let cur = null
  const flush = () => {
    if (!cur) return
    let plain = cur.parts.join(' ').replace(/\s+/g, ' ').trim()
    if (plain.length > MAX_SECTION_CHARS) plain = plain.slice(0, MAX_SECTION_CHARS)
    sections.push({
      id: cur.id, title: cur.title, level: cur.level, plain,
      folded: foldSearchText(plain), foldedTitle: foldSearchText(cur.title),
    })
  }
  eachLine(markdown, (line, inFence) => {
    const h = inFence ? null : /^(#{2,3})\s+(.+)/.exec(line)
    if (h) {
      flush()
      const title = headingText(h[2])
      cur = { id: slugify(title), title, level: h[1].length, parts: [], size: 0 }
      return
    }
    if (!cur || cur.size > MAX_SECTION_CHARS) return
    const p = inFence ? line : plainLine(line)
    cur.parts.push(p)
    cur.size += p.length + 1
  })
  flush()
  return sections
}

/** Sorgunun katlanmış sözcükleri; kısa / boş sorgu → []. */
export function queryTokens(query) {
  const q = foldSearchText(String(query ?? '').slice(0, MAX_QUERY_CHARS)).trim()
  if (q.length < MIN_QUERY_CHARS) return []
  return [...new Set(q.split(/\s+/).filter(Boolean))].slice(0, MAX_TOKENS)
}

/** Parçacık: ilk eşleşmenin çevresi, sözcük sınırına yuvarlanmış; eşleşen sözcükler `hit: true` parçalar. */
export function snippetParts(plain, folded, tokens) {
  const text = String(plain ?? '')
  if (!text) return []
  // Katlama uzunluğu korumazsa (nadir birleşik karakter) konum eşlenemez → baştan başla, vurgu yok
  const aligned = folded.length === text.length
  let at = -1
  if (aligned) {
    for (const tok of tokens) {
      const i = folded.indexOf(tok)
      if (i >= 0 && (at < 0 || i < at)) at = i
    }
  }
  let start = at < 0 ? 0 : Math.max(0, at - SNIPPET_BEFORE)
  let end = Math.min(text.length, (at < 0 ? 0 : at) + SNIPPET_AFTER)
  if (start > 0) { const sp = text.indexOf(' ', start); if (sp > 0 && sp < (at < 0 ? end : at)) start = sp + 1 }
  if (end < text.length) { const sp = text.lastIndexOf(' ', end); if (sp > start + 20) end = sp }
  const slice = text.slice(start, end)
  const parts = []
  const lead = start > 0 ? '…' : ''
  const tail = end < text.length ? '…' : ''
  if (!aligned) return [{ text: lead + slice + tail, hit: false }]
  const fslice = folded.slice(start, end)
  // Vurgu aralıkları (sözcük başına en çok 20 isabet; çakışanlar birleşir)
  const ranges = []
  for (const tok of tokens) {
    let from = 0
    for (let n = 0; n < 20; n++) {
      const i = fslice.indexOf(tok, from)
      if (i < 0) break
      ranges.push([i, i + tok.length])
      from = i + tok.length
    }
  }
  ranges.sort((a, b) => a[0] - b[0])
  const merged = []
  for (const r of ranges) {
    const last = merged[merged.length - 1]
    if (last && r[0] <= last[1]) last[1] = Math.max(last[1], r[1])
    else merged.push([r[0], r[1]])
  }
  let pos = 0
  if (lead) parts.push({ text: lead, hit: false })
  for (const [a, b] of merged) {
    if (a > pos) parts.push({ text: slice.slice(pos, a), hit: false })
    parts.push({ text: slice.slice(a, b), hit: true })
    pos = b
  }
  if (pos < slice.length) parts.push({ text: slice.slice(pos), hit: false })
  if (tail) parts.push({ text: tail, hit: false })
  return parts
}

/**
 * Kılavuz araması. Dönüş: `{ tokens, results: [{ id, title, level, inTitle, snippet }], total, truncated }`.
 * Sıra: başlığında her sözcük geçen bölümler önce, sonra kılavuz sırası. Kısa sorgu → boş sonuç (`tokens` boş).
 */
export function searchGuide(index, query, { limit = MAX_RESULTS } = {}) {
  const tokens = queryTokens(query)
  if (!tokens.length) return { tokens, results: [], total: 0, truncated: false }
  const hits = []
  for (let i = 0; i < (index || []).length; i++) {
    const s = index[i]
    let all = true
    let titleAll = true
    for (const tok of tokens) {
      const inTitle = s.foldedTitle.includes(tok)
      if (!inTitle) titleAll = false
      if (!inTitle && !s.folded.includes(tok)) { all = false; break }
    }
    if (all) hits.push({ s, i, titleAll })
  }
  hits.sort((a, b) => (Number(b.titleAll) - Number(a.titleAll)) || (a.i - b.i))
  const cap = Math.max(1, Math.min(limit, MAX_RESULTS))
  const results = hits.slice(0, cap).map(({ s, titleAll }) => ({
    id: s.id, title: s.title, level: s.level, inTitle: titleAll,
    snippet: snippetParts(s.plain, s.folded, tokens),
  }))
  return { tokens, results, total: hits.length, truncated: hits.length > cap }
}
