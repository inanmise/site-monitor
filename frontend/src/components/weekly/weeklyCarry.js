/**
 * "Geçen haftadan seçerek devral" (2026-11-26, P7) ve imlece Markdown ekleme (P7 not ekleme + P15 "Sistemden ekle").
 * Saf modül: içerik nesnesi değiştirilmez, yenisi döner.
 */
import { STATUS_COUNT_KEYS, STATUS_COUNT_MAX } from './editorModel.js'

const SEVERITY = ['urgent', 'high', 'medium', 'low']

/** Bölümün devralınabilir sayı alanları: [[yol…], …]. Bölüm 3 ve 4 sayı taşımaz. */
export const CARRY_FIELDS = {
  item1: [...SEVERITY.map((k) => ['item1', k]), ...STATUS_COUNT_KEYS.map(({ key }) => ['item1', 'status_counts', key])],
  item2: [['item2', 'open_incidents'], ['item2', 'problem_records'], ['item2', 'postmortems']],
}

const get = (obj, path) => path.reduce((o, k) => (o && typeof o === 'object' ? o[k] : undefined), obj)
/** Sayı: tam sayı ≥ 0, tavanla kırpılır; sayı değilse null. */
function count(v) {
  if (v === '' || v == null) return null
  const n = Number.parseInt(v, 10)
  if (!Number.isFinite(n) || n < 0) return null
  return Math.min(STATUS_COUNT_MAX, n)
}

/**
 * Geçen haftanın sayılarını bu haftaya getirir.
 * @param mode 'empty' — yalnız boş / 0 alanlar doldurulur (varsayılan); 'overwrite' — dolu alanların da üzerine yazılır.
 * @returns {{ next, changed: string[] }} `changed` = değişen alanların son anahtarı (sayım + test için); değişen yoksa
 *          `next === content` (aynı nesne). Önem toplamı (`item1.total`) dört önem alanından yeniden türetilir.
 */
export function carryNumbers(content, prev, section, mode = 'empty') {
  const fields = CARRY_FIELDS[section]
  if (!content || !prev || !fields) return { next: content, changed: [] }
  const next = structuredClone(content)
  const changed = []
  for (const path of fields) {
    const from = count(get(prev, path))
    if (from == null) continue
    // 'empty' kipinde geçen haftanın 0'ı getirilecek bir şey değildir (boş alana 0 yazmak değişiklik sayılmaz)
    if (mode !== 'overwrite' && from === 0) continue
    const cur = count(get(next, path))
    if (mode !== 'overwrite' && cur != null && cur !== 0) continue
    if (cur === from) continue
    let obj = next
    for (let i = 0; i < path.length - 1; i++) {
      if (!obj[path[i]] || typeof obj[path[i]] !== 'object') obj[path[i]] = {}
      obj = obj[path[i]]
    }
    obj[path[path.length - 1]] = from
    changed.push(path[path.length - 1])
  }
  if (!changed.length) return { next: content, changed }
  if (section === 'item1') {
    next.item1.total = SEVERITY.reduce((s, k) => s + (count(next.item1[k]) || 0), 0)
  }
  return { next, changed }
}

/** Geçen haftanın bu bölümünde getirilecek sayı var mı (en az bir alan sayı ve > 0)? */
export function hasCarryNumbers(prev, section) {
  const fields = CARRY_FIELDS[section]
  if (!prev || !fields) return false
  return fields.some((p) => (count(get(prev, p)) || 0) > 0)
}

/** Baştaki / sondaki satır sonlarını atar — doğrusal tarama (uzun metinde `\n+$` düzenli ifadesi geriye tarar). */
export function trimNewlines(s) {
  const str = String(s ?? '')
  let a = 0
  let b = str.length
  while (a < b && (str[a] === '\n' || str[a] === '\r')) a++
  while (b > a && (str[b - 1] === '\n' || str[b - 1] === '\r')) b--
  return str.slice(a, b)
}

/**
 * Markdown'ı metne ekler: geçerli bir imleç (`caret = { start, end }`) varsa oraya (seçim değiştirilir), yoksa sona.
 * Eklenen blok boş satırlarla çevrelenir — liste / tablo önceki satıra yapışmasın.
 * Çağıranlar (MdField) seçimi önce SONUNA daraltır — dışarıdan ekleme seçili metni silmez (inceleme M1).
 * @returns {{ value, caret, at }} yeni metin, eklenen bloğun SONU (sonraki ekleme oradan devam eder) ve nereye
 *          eklendiği: `'caret'` (geçerli imleç) | `'end'` (imleç yok / geçersiz → sona) | `null` (eklenecek blok yok).
 */
export function insertMarkdown(value, md, caret) {
  const v = String(value ?? '')
  const block = trimNewlines(md)
  if (!block) return { value: v, caret: caret ?? null, at: null }
  const valid = caret && Number.isInteger(caret.start) && caret.start >= 0 && caret.start <= v.length
  const start = valid ? caret.start : v.length
  const end = valid && Number.isInteger(caret.end) && caret.end >= start && caret.end <= v.length ? caret.end : start
  const before = v.slice(0, start)
  const after = v.slice(end)
  const lead = !before ? '' : before.endsWith('\n\n') ? '' : before.endsWith('\n') ? '\n' : '\n\n'
  const trail = !after ? '\n' : after.startsWith('\n\n') ? '' : after.startsWith('\n') ? '\n' : '\n\n'
  const inserted = lead + block + trail
  return {
    value: before + inserted + after,
    caret: { start: start + inserted.length, end: start + inserted.length },
    at: valid ? 'caret' : 'end',
  }
}

/** Rapor görseli yolu (MdField yüklemesinin eklediği biçim). */
export const IMAGE_PATH = '/api/weekly-reports/images/'
/** Bir görselin alt metni / adres bölümü bu kadar karakteri geçemez (tarama sınırlı kalsın). */
export const MAX_IMAGE_ALT = 500
export const MAX_IMAGE_URL = 2000
export const MAX_IMAGE_REFS = 10000

/**
 * Başka raporun görsel bağlantılarını metinden çıkarır (inceleme M2, 2026-11-26): geçen haftanın notu bu haftaya
 * eklenirken `![alt](/api/weekly-reports/images/<id>)` görseli YALNIZ o raporun görselidir — onay / müdür postası onu
 * gömemez (sunucu yalnız raporun kendi görsellerini ekler), dış okur kırık görsel görür; eski raporun görsel panelinde de
 * "kullanılmıyor" görünüp silinince bu rapor da kırılırdı. Bu raporun kendi görselleri (`ownIds` — `Set<number>`) kalır;
 * `ownIds` bilinmiyorsa (null) her rapor görseli başka raporundur. Görsel yerine `placeholder(alt)` metni yazılır (açıklama
 * metin olarak kalır). Doğrusal tarama (düzenli ifade yok); her aday alt metin / adres için sınırlı ileri okuma.
 * Arka ucun `WeeklyReportService.stripForeignImages` kuralıyla BİREBİR (rapor oluştururken `carry_notes`): aynı tavanlar,
 * aynı aday sınırları, alt metin Java `trim()` (`javaTrim`) ile kırpılır — yer tutucu iki tarafta aynı metni verir.
 * @returns {{ text: string, removed: number }}
 */
export function stripForeignImages(md, ownIds, placeholder) {
  const s = String(md ?? '')
  if (!s.includes(IMAGE_PATH)) return { text: s, removed: 0 }
  const mark = typeof placeholder === 'function' ? placeholder : () => ''
  let out = ''
  let copied = 0
  let from = 0
  let removed = 0
  for (let n = 0; n < MAX_IMAGE_REFS; n++) {
    const bang = s.indexOf('![', from)
    if (bang < 0) break
    let j = bang + 2
    const altEnd = Math.min(s.length, j + MAX_IMAGE_ALT)
    while (j < altEnd && s[j] !== ']' && s[j] !== '\n') j++
    if (j >= altEnd || s[j] !== ']' || s[j + 1] !== '(') { from = bang + 2; continue }
    let k = j + 2
    const urlEnd = Math.min(s.length, k + MAX_IMAGE_URL)
    while (k < urlEnd && s[k] !== ')' && s[k] !== '\n') k++
    if (k >= urlEnd || s[k] !== ')') { from = bang + 2; continue }
    const target = s.slice(j + 2, k)
    const p = target.indexOf(IMAGE_PATH)
    if (p < 0) { from = k + 1; continue }
    let q = p + IMAGE_PATH.length
    let digits = ''
    while (q < target.length && digits.length < 18 && target[q] >= '0' && target[q] <= '9') digits += target[q++]
    if (!digits || (ownIds && ownIds.has(Number(digits)))) { from = k + 1; continue }
    out += s.slice(copied, bang) + mark(javaTrim(s.slice(bang + 2, j)))
    removed++
    copied = k + 1
    from = k + 1
  }
  return { text: removed ? out + s.slice(copied) : s, removed }
}

/**
 * Java `String.trim()` (arka ucun `WeeklyReportService.stripForeignImages` / `imageNotCopiedText` kuralı, M2): baştaki ve
 * sondaki U+0020 ve altındaki (denetim) karakterleri atar — JS `trim()` NBSP / U+2003 gibi Unicode boşluklarını da atar,
 * iki tarafın yer tutucu metni ayrışmasın diye bu sürüm kullanılır.
 */
export function javaTrim(value) {
  const s = String(value ?? '')
  let a = 0
  let b = s.length
  while (a < b && s.charCodeAt(a) <= 0x20) a++
  while (b > a && s.charCodeAt(b - 1) <= 0x20) b--
  return s.slice(a, b)
}

/** Java `Character.isWhitespace` (NBSP U+00A0, U+2007, U+202F boşluk SAYILMAZ). */
function isJavaWhitespace(c) {
  return (c >= 0x09 && c <= 0x0d) || (c >= 0x1c && c <= 0x20) || c === 0x1680
    || (c >= 0x2000 && c <= 0x2006) || (c >= 0x2008 && c <= 0x200a)
    || c === 0x2028 || c === 0x2029 || c === 0x205f || c === 0x3000
}

/**
 * Kopyalanmayan görselin yer tutucusunda görünen ad (arka ucun `imageNotCopiedText` kuralı): Java `isBlank()` ise null
 * (çağıran "Adsız görsel" yazar), değilse Java `trim()` edilmiş alt metin.
 */
export function notCopiedImageName(alt) {
  const s = String(alt ?? '')
  for (let i = 0; i < s.length; i++) {
    if (!isJavaWhitespace(s.charCodeAt(i))) return javaTrim(s)
  }
  return null
}

/** Rapor detayındaki görsel listesi → kimlik kümesi; liste bilinmiyorsa null (her rapor görseli başka raporun sayılır). */
export function reportImageIds(images) {
  if (!Array.isArray(images)) return null
  const ids = new Set()
  for (const img of images) {
    const raw = img?.id
    if (raw == null || (typeof raw === 'string' && !raw.trim())) continue   // Number(null) / Number('') = 0 — kimlik değil
    const id = Number(raw)
    if (Number.isSafeInteger(id) && id > 0) ids.add(id)
  }
  return ids
}
