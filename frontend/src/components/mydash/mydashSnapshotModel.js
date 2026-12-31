/**
 * Panom anlık görüntüsü (P-D, 2026-12-25) — saf model. Ekranda ÇİZİLMİŞ panodan (kutu çerçevelerinin `data-slot`
 * kancaları) her kutunun VERİSİNİ okur: başlık, durum, büyük sayı, kapsam çipleri ve liste satırları. PDF / PNG yazıcısı
 * (`mydashSnapshotExport.js`, tembel) yalnız bu veriyi çizer — ekranın birebir resmi DEĞİL (projede sayfa → resim
 * kütüphanesi yok; ağır bağımlılık eklenmez). Kurallar:
 *  - bilinmeyen asla yeşil değil: yeşil ton yalnız durumu `ok` olan ve tonu `success` olan kutuda (`snapshotTone`);
 *    yüklenemeyen / bayat / henüz yüklenmemiş kutu kendi durumuyla yazılır;
 *  - okuma sınırlı: kutu ≤ 24, kutu başına satır ≤ 40, satır ≤ 300 karakter, kutu başına gezilen düğüm ≤ 5000.
 */
import { exportFileName } from './dashboardsModel.js'

export const SNAP_MAX_WIDGETS = 24
export const SNAP_MAX_LINES = 40
export const SNAP_LINE_MAX = 300
export const SNAP_NODE_BUDGET = 5000
/** Kutu durumları (sıra sabit): veri tamam · bayat (son veri) · yüklenemedi · henüz yüklenmedi · gösterge yok. */
export const SNAP_STATES = Object.freeze(['ok', 'stale', 'failed', 'loading', 'nodata'])
export const SNAP_TONES = Object.freeze(['success', 'danger', 'warning', 'info', 'muted'])

const BLOCK_TAGS = new Set(['P', 'DIV', 'LI', 'TD', 'TH', 'DT', 'DD', 'H1', 'H2', 'H3', 'H4', 'H5', 'H6', 'TR', 'UL', 'OL', 'DL',
  'TABLE', 'THEAD', 'TBODY', 'SECTION', 'ARTICLE', 'HEADER', 'FOOTER', 'FIGURE', 'FIGCAPTION', 'BLOCKQUOTE', 'PRE', 'CAPTION'])
const SKIP_TAGS = new Set(['SCRIPT', 'STYLE', 'SVG', 'TEMPLATE', 'NOSCRIPT', 'CANVAS', 'IMG', 'INPUT', 'TEXTAREA', 'SELECT'])

const collapse = (s) => String(s || '').replace(/\s+/g, ' ').trim()
const clip = (s, max = SNAP_LINE_MAX) => (s.length > max ? `${s.slice(0, max - 1)}…` : s)
const hasClass = (el, name) => !!el.classList && el.classList.contains(name)
const isElement = (n) => n && n.nodeType === 1
const isSrOnly = (el) => hasClass(el, 'sr-only')
// SVG ad alanındaki öğelerin `tagName`'i küçük harflidir (`svg`) — karşılaştırma büyük harfle.
const tagOf = (el) => String(el.tagName || '').toUpperCase()
const isHidden = (el) => el.getAttribute?.('aria-hidden') === 'true' || el.hasAttribute?.('hidden') || SKIP_TAGS.has(tagOf(el))
const flowParent = (el) => !!el.classList && (el.classList.contains('flex') || el.classList.contains('grid') || el.classList.contains('inline-flex'))

/** Bir öğenin görünür metni: ekran okuyucu metni ve gizli parçalar atlanır, blok sınırları " · " ile ayrılır. */
export function rowText(el, budget = { left: SNAP_NODE_BUDGET }) {
  const parts = []
  let cur = ''
  const flush = () => { const c = collapse(cur); if (c) parts.push(c); cur = '' }
  const walk = (node, parentFlow) => {
    if (budget.left-- <= 0) return
    if (node.nodeType === 3) { cur += node.nodeValue; return }
    if (!isElement(node) || isHidden(node) || isSrOnly(node)) return
    const block = BLOCK_TAGS.has(node.tagName) || hasClass(node, 'block') || parentFlow
    if (node.tagName === 'BR') { flush(); return }
    if (block) flush()
    const flow = flowParent(node)
    for (const c of node.childNodes) walk(c, flow)
    if (block) flush()
  }
  for (const c of el.childNodes) walk(c, flowParent(el))
  flush()
  // Ardışık yinelenen parçalar (rozet + aynı metin) tek yazılır
  const out = parts.filter((p, i) => p !== parts[i - 1])
  return clip(out.join(' · '))
}

const ROW_TAGS = new Set(['LI', 'TR'])
const hasRowDescendant = (el) => !!el.querySelector?.('li,tr')
const hasBlockDescendant = (el) => !!el.querySelector?.('li,tr,p,div,h1,h2,h3,h4,h5,h6,dt,dd,table,ul,ol')

/**
 * Bir kutu gövdesinin satırları: liste (`li`) ve tablo (`tr`) satırları birer satır; blok çocuğu olmayan öğe tek satır.
 * Ekran okuyucuya ayrılmış (`sr-only`) blok yalnız içinde liste / tablo varsa (grafiğin veri karşılığı) okunur.
 */
export function bodyLines(root, { maxLines = SNAP_MAX_LINES, budget = { left: SNAP_NODE_BUDGET } } = {}) {
  const lines = []
  let more = 0
  const push = (s) => {
    const v = collapse(s)
    if (!v || v === lines[lines.length - 1]) return
    if (lines.length >= maxLines) { more += 1; return }
    lines.push(clip(v))
  }
  const walk = (el) => {
    for (const child of el.childNodes) {
      if (budget.left-- <= 0) return
      if (child.nodeType === 3) { push(child.nodeValue); continue }
      if (!isElement(child) || isHidden(child)) continue
      if (child.getAttribute('data-slot') === 'mydash-stat') continue
      if (isSrOnly(child) && !hasRowDescendant(child)) continue
      if (child.tagName === 'TR' && child.closest?.('thead')) { push(rowText(child, budget)); continue }
      if (ROW_TAGS.has(child.tagName)) push(rowText(child, budget))
      else if (hasBlockDescendant(child)) walk(child)
      else push(rowText(child, budget))
    }
  }
  if (root) walk(root)
  return { lines, more }
}

const textOf = (root, sel) => {
  const el = root?.querySelector?.(sel)
  return el ? rowText(el) : ''
}

/** Kutunun büyük sayısı (renkli panel / zeminsiz panel): değer + etiket / ayrıntı satırları. */
function readStat(card) {
  const el = card.querySelector('[data-slot="mydash-stat"]')
  if (!el) return null
  const value = textOf(el, '[data-slot="mydash-stat-value"]')
  const details = []
  for (const c of el.querySelectorAll(':scope > span')) {
    if (c.getAttribute('data-slot') === 'mydash-stat-value') continue
    const v = rowText(c)
    if (v) details.push(v)
  }
  return { value: value || '—', details: details.slice(0, 4) }
}

/** Kutu başlığı: özel ad varsa "özel ad (tür)" — ekran okuyucu ekini de taşır (kutunun ne olduğu PDF'te kaybolmasın). */
function readTitle(card) {
  const el = card.querySelector('[data-slot="mydash-widget-title"]')
  if (!el) return ''
  return clip(collapse(el.textContent))
}

/** Tek kutu çerçevesinden veri. */
export function readWidget(card) {
  const type = card.getAttribute('data-type') || ''
  const rawTone = card.getAttribute('data-tone') || 'muted'
  const failedEl = card.querySelector('[data-slot="mydash-widget-failed"]')
  const failed = card.getAttribute('data-failed') === 'true' || !!failedEl
  const stale = card.getAttribute('data-stale') === 'true'
  const body = card.querySelector('[data-slot="mydash-widget-body"]')
  const stat = readStat(card)
  const placeholder = body?.getAttribute('data-placeholder') === 'true'
  let state = 'ok'
  if (failed) state = 'failed'
  else if (stale) state = 'stale'
  else if (placeholder) state = 'nodata'
  else if (!body && !stat) state = 'loading'
  const toneLabel = failed || stale ? '' : textOf(card, '[data-slot="mydash-widget-tone"]')
  const scope = [...card.querySelectorAll('[data-slot="mydash-scope-chip"]')].map((c) => clip(collapse(c.textContent), 120)).filter(Boolean).slice(0, 12)
  const { lines, more } = failed ? { lines: [], more: 0 } : bodyLines(body)
  const error = failed && failedEl ? rowText(failedEl) : ''
  const foot = textOf(card, '[data-slot="mydash-widget-foot"]')
  return {
    type,
    title: readTitle(card) || type,
    tone: SNAP_TONES.includes(rawTone) ? rawTone : 'muted',
    toneLabel,
    state,
    error,
    stat: placeholder ? null : stat,
    scope,
    lines,
    linesMore: more,
    foot,
  }
}

/** Ekrandaki panodan tüm kutular (en çok 24; fazlası sayılır). */
export function readDashboard(root) {
  const cards = root ? [...root.querySelectorAll('[data-slot="mydash-widget"]')] : []
  const widgets = cards.slice(0, SNAP_MAX_WIDGETS).map(readWidget)
  return { widgets, widgetsMore: Math.max(0, cards.length - SNAP_MAX_WIDGETS) }
}

/** Çizilecek ton: yeşil YALNIZ veri tamam ve ton `success` iken; yüklenemedi / bayat uyarı, bilinmeyen gri. */
export function snapshotTone(w) {
  if (!w) return 'muted'
  if (w.state === 'failed' || w.state === 'stale') return 'warning'
  if (w.state !== 'ok') return 'muted'
  return SNAP_TONES.includes(w.tone) ? w.tone : 'muted'
}

/** Kutunun durum metni (PDF / PNG'de başlığın yanında). */
export function statusText(w, t) {
  if (w.state === 'failed') return t('mydash.snap.state.unloaded')
  if (w.state === 'stale') return t('mydash.snap.state.stale')
  if (w.state === 'loading') return t('mydash.snap.state.loading')
  if (w.state === 'nodata') return t('mydash.snap.state.nodata')
  return w.toneLabel || ''
}

/**
 * Anlık görüntünün tamamı: başlık bilgisi + kutular. `scopeLabel` sayfanın görüş kapsamı ("Tüm kurum" …, bilinmiyorsa
 * boş), `generatedAt` ISO zaman.
 */
export function buildSnapshot({ name, scopeLabel = '', boardNote = '', generatedAt, root }) {
  const { widgets, widgetsMore } = readDashboard(root)
  return { name: clip(collapse(name) || 'Panom', 120), scopeLabel: clip(collapse(scopeLabel), 200), boardNote: clip(collapse(boardNote), 300),
    generatedAt, widgets, widgetsMore }
}

/** Kaç kutu hangi durumda — özet satırı ve testler için. */
export function stateCounts(snapshot) {
  const out = Object.fromEntries(SNAP_STATES.map((s) => [s, 0]))
  for (const w of snapshot?.widgets || []) out[w.state] = (out[w.state] || 0) + 1
  return out
}

/** Dosya adı: `panom-<ad>-<yyyymmdd>-<SSdd>.<uzantı>` (yerel saat). */
export function snapshotFileName(name, ext, now = new Date()) {
  const pad = (n) => String(n).padStart(2, '0')
  return `${exportFileName(name, now).replace(/\.json$/, '')}-${pad(now.getHours())}${pad(now.getMinutes())}.${ext}`
}

/** Gömülü Roboto'da olmayan karakterler PDF'te kutu çizer: bilinen simgeler eşleniğine çevrilir, gerisi düşer / "?". */
const PDF_MAP = Object.freeze({ '→': '->', '←': '<-', '⇒': '=>', '✓': '+', '✔': '+', '✗': 'x', '✕': 'x', '▲': '↑', '▼': '↓',
  '●': '•', '○': '•', '■': '•', '□': '•', '◆': '•', 'ℹ': 'i', '­': '' })
const PDF_EXTRA = new Set([...'–—‘’“”•…‰€₺↑↓≥≤−№™‹›'])
export function pdfText(s) {
  let out = ''
  for (const ch of String(s ?? '')) {
    const cp = ch.codePointAt(0)
    if (Object.prototype.hasOwnProperty.call(PDF_MAP, ch)) out += PDF_MAP[ch]
    else if ((cp >= 0x20 && cp <= 0x7e) || (cp >= 0xa0 && cp <= 0x17f) || PDF_EXTRA.has(ch)) out += ch
    else if (cp === 0x09 || cp === 0x0a) out += ' '
    else if (/\p{L}|\p{N}/u.test(ch)) out += '?'
  }
  return out
}
