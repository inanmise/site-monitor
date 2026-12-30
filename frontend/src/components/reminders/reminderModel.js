/**
 * Hatırlatmalar (2026-12-11) — saf kurallar, React yok. Sunucu sözleşmesi: `/api/reminders` (scratchpad rem-api.md).
 *
 * - Akıllı kategoriler İSTEMCİDE hesaplanır (sunucu saatinin İstanbul günü — `server_now`; tarayıcı saati yalnız yedek):
 *   Bugün = etkin ∧ tarihli ∧ gün ≤ bugün (gecikenler dahil) · Zamanlanmış = etkin ∧ tarihli ∧ an > şimdi · Tümü = etkin ·
 *   Acil = etkin ∧ bayraklı · Tamamlanmış = DONE. Tarihsiz hatırlatma Zamanlanmış'ta görünmez.
 * - Europe/Istanbul sabit UTC+3 (yaz saati yok) — `istanbulParts`.
 * - Form → gövde: yeni kayıtta tam gövde, düzenlemede YALNIZ değişen alanlar + `version` (CLAUDE.md madde 9).
 */

export const CATEGORIES = Object.freeze(['today', 'scheduled', 'all', 'flagged', 'done'])
export const DEFAULT_CATEGORY = 'all'
export const PRIORITIES = Object.freeze(['NONE', 'LOW', 'MEDIUM', 'HIGH'])
export const PRIORITY_RANK = Object.freeze({ HIGH: 3, MEDIUM: 2, LOW: 1, NONE: 0 })
export const REPEAT_UNITS = Object.freeze(['NONE', 'MONTH', 'YEAR'])
export const SORTS = Object.freeze(['due', 'priority', 'created', 'title'])
export const DEFAULT_SORT = 'due'
export const OWNER_FILTERS = Object.freeze(['any', 'team', 'personal'])
export const VIEWS = Object.freeze(['cards', 'calendar'])
export const DEFAULT_LEADS = Object.freeze([90, 30, 7])
export const ISTANBUL_OFFSET_MS = 3 * 60 * 60 * 1000
const DAY_MS = 24 * 60 * 60 * 1000

/** Sunucunun `limits` alanı yoksa (eski / bozuk yanıt) kullanılan sınırlar — sunucunun sabitleriyle aynı. */
export const DEFAULT_LIMITS = Object.freeze({
  max_title: 200, max_notes: 4000, max_url: 2000, max_tags: 20, max_tag_len: 50, max_subtasks: 50, max_subtask_title: 200,
  max_lead_values: 6, max_lead_days: 3650, max_images: 8, max_image_bytes: 5 * 1024 * 1024, max_lists: 50,
  max_list_name: 80, max_per_team: 500, max_per_user: 200, max_every_months: 120, max_every_years: 50,
})

/**
 * Liste renkleri — sabit palet. `light` açık temada (beyaz / krem kart üstünde ≥ 4,5:1 metin), `dark` koyu temada (koyu kart
 * üstünde ≥ 4,5:1). Renk yalnız nokta / rozet / üst kenar tonu olarak kullanılır (sol şerit YOK); durum anlamı taşımaz.
 * Kapı: reminderModel.test.js kontrast oranlarını hesaplar.
 */
export const LIST_COLORS = Object.freeze([
  { key: 'blue', light: '#1d4ed8', dark: '#93c5fd' },
  { key: 'green', light: '#15803d', dark: '#86efac' },
  { key: 'amber', light: '#a16207', dark: '#fcd34d' },
  { key: 'red', light: '#b91c1c', dark: '#fca5a5' },
  { key: 'violet', light: '#6d28d9', dark: '#c4b5fd' },
  { key: 'teal', light: '#0f766e', dark: '#5eead4' },
  { key: 'pink', light: '#be185d', dark: '#f9a8d4' },
  { key: 'slate', light: '#475569', dark: '#cbd5e1' },
])
export const DEFAULT_COLOR = 'blue'
const COLOR_BY_KEY = Object.fromEntries(LIST_COLORS.map((c) => [c.key, c]))
export const colorOf = (key) => COLOR_BY_KEY[key] || null

/** CSS değişkenleri — bileşen `text-(--rm-c)` / `bg-[color-mix(...)]` ile kullanır; tema `[data-scheme]` ile değişir. */
export function colorVars(key) {
  const c = colorOf(key)
  if (!c) return undefined
  return { '--rm-cl': c.light, '--rm-cd': c.dark }
}

const pad = (n) => String(n).padStart(2, '0')

/** Ms → İstanbul yerel parçaları `{ date: yyyy-MM-dd, time: HH:mm, weekday 0–6 (0 = pazar) }`. */
export function istanbulParts(ms) {
  if (!Number.isFinite(ms)) return null
  const d = new Date(ms + ISTANBUL_OFFSET_MS)
  return {
    date: `${d.getUTCFullYear()}-${pad(d.getUTCMonth() + 1)}-${pad(d.getUTCDate())}`,
    time: `${pad(d.getUTCHours())}:${pad(d.getUTCMinutes())}`,
    weekday: d.getUTCDay(),
  }
}

/** Proje UTC ISO (bölge eki yok ya da Z) → ms; bozuk → NaN. */
export function isoMs(v) {
  if (!v || typeof v !== 'string') return NaN
  const s = /[zZ]$|[+-]\d\d:?\d\d$/.test(v) ? v : `${v}Z`
  const ms = Date.parse(s)
  return Number.isFinite(ms) ? ms : NaN
}

/** Sunucunun şimdisi (yanıtın `server_now`), yoksa tarayıcının. */
export function nowFrom(serverNow, fallback = Date.now()) {
  const ms = isoMs(serverNow)
  return Number.isFinite(ms) ? ms : fallback
}

/** yyyy-MM-dd (İstanbul) + HH:mm → ms. Saat yoksa `defaultTime` (gönderim saati, 09:00). */
export function localMs(date, time, defaultTime = '09:00') {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(String(date || ''))) return NaN
  const hm = /^(\d{2}):(\d{2})$/.exec(String(time || defaultTime || '09:00')) || ['', '09', '00']
  const ms = Date.parse(`${date}T${hm[1]}:${hm[2]}:00Z`)
  return Number.isFinite(ms) ? ms - ISTANBUL_OFFSET_MS : NaN
}

/** Hatırlatmanın gün anahtarı (İstanbul): `due_date`, yoksa `due_at`'ten. Tarihsiz → null. */
export function dueDateOf(item) {
  if (item?.due_date && /^\d{4}-\d{2}-\d{2}$/.test(item.due_date)) return item.due_date
  const ms = isoMs(item?.due_at)
  return Number.isFinite(ms) ? istanbulParts(ms).date : null
}

/** Hatırlatmanın anı (ms): `due_at`, yoksa `due_date` + `due_time` (yoksa gönderim saati). Tarihsiz → NaN. */
export function dueMsOf(item, sendTime = '09:00') {
  const ms = isoMs(item?.due_at)
  if (Number.isFinite(ms)) return ms
  return localMs(item?.due_date, item?.due_time, sendTime)
}

export const isActive = (it) => it?.status !== 'DONE'
export const isDated = (it) => dueDateOf(it) != null

/** Kategori yüklemleri — sayaç ve süzgeç AYNI kuralı kullanır. */
export function inCategory(cat, it, nowMs) {
  if (cat === 'done') return it?.status === 'DONE'
  if (!isActive(it)) return false
  if (cat === 'all') return true
  if (cat === 'flagged') return it.flagged === true
  const today = istanbulParts(nowMs).date
  const day = dueDateOf(it)
  if (cat === 'today') return day != null && day <= today
  if (cat === 'scheduled') return day != null && dueMsOf(it) > nowMs
  return false
}

export function categoryCounts(items, nowMs) {
  const out = Object.fromEntries(CATEGORIES.map((c) => [c, 0]))
  for (const it of Array.isArray(items) ? items : []) {
    for (const c of CATEGORIES) if (inCategory(c, it, nowMs)) out[c]++
  }
  return out
}

/**
 * Liste sayaçları (etkin hatırlatmalar): `{ [listId]: n, none: n }`. Görünen satırlardan hesaplanır — sunucunun
 * `active_count`'u başka kapsamı sayabilir; ekranda aynı küme sayılır.
 */
export function listCounts(items) {
  const out = { none: 0 }
  for (const it of Array.isArray(items) ? items : []) {
    if (!isActive(it)) continue
    const k = it.list_id == null ? 'none' : String(it.list_id)
    out[k] = (out[k] || 0) + 1
  }
  return out
}

/** Türkçe katlamalı arama (İ / I / ı / i) — başlık, notlar, etiketler, liste ve takım adı. */
export function fold(s) {
  return String(s ?? '').toLocaleLowerCase('tr-TR').replace(/ı/g, 'i').normalize('NFD').replace(/[̀-ͯ]/g, '')
}

export function matchesQuery(it, q, listName = '') {
  const needle = fold(q).trim()
  if (!needle) return true
  const hay = fold([it.title, it.notes, (it.tags || []).join(' '), listName, it.team_name, it.responsible_name].filter(Boolean).join(' '))
  return needle.split(/\s+/).slice(0, 8).every((w) => hay.includes(w))
}

/** Süzgeç: `{ cat, list ('none' | id | null), q, owner, team, prio, tag }`. */
export function filterItems(items, f, nowMs, listNameOf = () => '') {
  const out = []
  for (const it of Array.isArray(items) ? items : []) {
    if (f.cat && !inCategory(f.cat, it, nowMs)) continue
    if (f.list === 'none' && it.list_id != null) continue
    if (f.list && f.list !== 'none' && String(it.list_id) !== String(f.list)) continue
    if (f.owner === 'team' && it.owner_type !== 'TEAM') continue
    if (f.owner === 'personal' && it.owner_type !== 'USER') continue
    if (f.team && String(it.team_id) !== String(f.team)) continue
    if (f.prio && f.prio !== 'any' && it.priority !== f.prio) continue
    if (f.tag && !(it.tags || []).some((x) => fold(x) === fold(f.tag))) continue
    if (f.q && !matchesQuery(it, f.q, listNameOf(it.list_id))) continue
    out.push(it)
  }
  return out
}

/** Sıralama. Varsayılan (`due`): tarihliler en yakın önce, tarihsizler sonda (en yeni önce); eşitlikte id. */
export function sortItems(items, sort = DEFAULT_SORT) {
  const list = [...(Array.isArray(items) ? items : [])]
  const due = (it) => { const m = dueMsOf(it); return Number.isFinite(m) ? m : Infinity }
  const created = (it) => { const m = isoMs(it.created_at); return Number.isFinite(m) ? m : 0 }
  const byId = (a, b) => (Number(a.id) || 0) - (Number(b.id) || 0)
  const cmp = {
    due: (a, b) => (due(a) - due(b)) || (created(b) - created(a)) || byId(a, b),
    priority: (a, b) => ((PRIORITY_RANK[b.priority] || 0) - (PRIORITY_RANK[a.priority] || 0)) || (b.flagged === true) - (a.flagged === true)
      || (due(a) - due(b)) || byId(a, b),
    created: (a, b) => (created(b) - created(a)) || byId(b, a),
    title: (a, b) => String(a.title || '').localeCompare(String(b.title || ''), 'tr', { sensitivity: 'base', numeric: true }) || byId(a, b),
  }[SORTS.includes(sort) ? sort : DEFAULT_SORT]
  // Tamamlananlar her sıralamada sonda (Tamamlanmış kategorisinde hepsi DONE)
  return list.sort((a, b) => (isActive(b) - isActive(a)) || cmp(a, b))
}

const SERVER_STATES = new Set(['undated', 'upcoming', 'due_soon', 'due_today', 'overdue'])

/**
 * Gösterim durumu. İstemci her dakika yeniden hesaplar (sayfa açık kalınca "bugün" → "gecikti" geçer); saatsiz (yalnız
 * gün) hatırlatma gün bitene dek gecikmiş SAYILMAZ. Tarih bilgisi okunamayan satırda sunucunun `state`'i kullanılır.
 */
export function stateOf(it, nowMs) {
  if (it?.status === 'DONE') return 'done'
  const day = dueDateOf(it)
  if (!day) return it?.due_date || it?.due_at ? (SERVER_STATES.has(it.state) ? it.state : 'upcoming') : 'undated'
  const today = istanbulParts(nowMs).date
  const ms = dueMsOf(it)
  const timed = !!it.due_time || (!it.due_date && Number.isFinite(ms))
  // Sunucunun kuralı (`ReminderRules.state`): saatli hatırlatma an GELDİĞİNDE gecikmiştir (`!now.isBefore(an)`)
  if (day < today || (timed && Number.isFinite(ms) && ms <= nowMs)) return 'overdue'
  if (day === today) return 'due_today'
  const days = Math.round((localMs(day, '00:00') - localMs(today, '00:00')) / DAY_MS)
  return days <= 7 ? 'due_soon' : 'upcoming'
}

/** Durum → ton (ToneBadge). Bilinmeyen asla yeşil değil. */
export const STATE_TONE = Object.freeze({
  overdue: 'danger', due_today: 'warning', due_soon: 'info', upcoming: 'neutral', undated: 'muted', done: 'success',
})

/** İki İstanbul günü arası gün farkı (b − a). */
export function dayDiff(a, b) {
  const x = localMs(a, '00:00')
  const y = localMs(b, '00:00')
  return Number.isFinite(x) && Number.isFinite(y) ? Math.round((y - x) / DAY_MS) : NaN
}

/**
 * Bitiş metni: "Bugün 14:30", "Yarın 09:00", "Dün 17:00", "20 Ara 2026 14:30"; geciken için `overdueDays`. Tarihsiz → null.
 * `formatDay(date)` çağıran tarafından (dil) verilir.
 */
export function dueParts(it, nowMs) {
  const day = dueDateOf(it)
  if (!day) return null
  const ms = dueMsOf(it)
  // Saat yalnız girilmişse gösterilir (`due_date` varken `due_at`'in saati gönderim saatidir, kullanıcının saati değil)
  const time = it.due_time || (!it.due_date && Number.isFinite(ms) ? istanbulParts(ms).time : null)
  const today = istanbulParts(nowMs).date
  const diff = dayDiff(today, day)
  return { day, time, diff, overdueDays: diff < 0 ? -diff : 0 }
}

// ── Etiket / URL / öncü gün kuralları (sunucunun doğrulamasıyla aynı) ────────────────────────────────────────────────────

/** CSV ya da dizi → temiz etiket listesi (kırpılmış, boşlar yok, Türkçe katlamayla tekil). Sınırları uygulamaz. */
export function tagList(v) {
  const raw = Array.isArray(v) ? v : String(v ?? '').split(',')
  const out = []
  const seen = new Set()
  for (const x of raw) {
    const s = String(x ?? '').trim()
    if (!s) continue
    const k = fold(s)
    if (seen.has(k)) continue
    seen.add(k)
    out.push(s)
  }
  return out
}

/** Etiket sorunu: çok fazla / çok uzun / virgül. null = sorun yok. */
export function tagsProblem(tags, limits = DEFAULT_LIMITS) {
  const list = tagList(tags)
  if (list.length > limits.max_tags) return { key: 'rm.err.tagsTooMany', params: [limits.max_tags] }
  const long = list.find((x) => x.length > limits.max_tag_len)
  if (long) return { key: 'rm.err.tagTooLong', params: [limits.max_tag_len] }
  return null
}

/** URL kuralı (sunucuyla aynı): boş geçerli; http(s) + ana makine; boşluk / denetim karakteri yok; ≤ max_url. */
export function urlProblem(url, limits = DEFAULT_LIMITS) {
  const s = String(url ?? '').trim()
  if (!s) return null
  if (s.length > limits.max_url) return { key: 'rm.err.urlTooLong', params: [limits.max_url] }
  // eslint-disable-next-line no-control-regex
  if (/[\s\u0000-\u001f\u007f   ]/.test(s)) return { key: 'rm.err.urlSpaces' }
  let u
  try { u = new URL(s) } catch { return { key: 'rm.err.urlInvalid' } }
  if (u.protocol !== 'http:' && u.protocol !== 'https:') return { key: 'rm.err.urlScheme' }
  if (!u.hostname) return { key: 'rm.err.urlInvalid' }
  if (u.username || u.password) return { key: 'rm.err.urlUserinfo' }
  return null
}

/** Öncü günler: tam sayılar 0–max, en çok max_lead_values değer; boş liste = önden hatırlatma yok. */
export function leadList(v) {
  const raw = Array.isArray(v) ? v : String(v ?? '').split(/[,\s]+/)
  const out = []
  for (const x of raw) {
    const s = String(x ?? '').trim()
    if (s === '') continue
    if (!/^\d{1,4}$/.test(s)) return null
    const n = Number(s)
    if (n > 0 && !out.includes(n)) out.push(n)
  }
  return out.sort((a, b) => b - a)
}

export function leadsProblem(v, limits = DEFAULT_LIMITS) {
  const list = leadList(v)
  if (list == null) return { key: 'rm.err.leadsInvalid', params: [limits.max_lead_days] }
  if (list.some((n) => n > limits.max_lead_days)) return { key: 'rm.err.leadsInvalid', params: [limits.max_lead_days] }
  if (list.length > limits.max_lead_values) return { key: 'rm.err.leadsTooMany', params: [limits.max_lead_values] }
  return null
}

// ── Form ───────────────────────────────────────────────────────────────────────────────────────────────────────────────

let subKeySeq = 0
const newKey = () => `n${Date.now().toString(36)}${(subKeySeq++).toString(36)}`

/** Satır (ya da yeni) → form. */
export function toForm(item, defaults = {}) {
  const it = item || {}
  // Önceden doldurma (yeni kayıt, Kuantum paket K-D): yalnız başlık / not / bağlantı / gün; sahip ve takım `defaults`'ta
  const pre = !item && defaults.prefill && typeof defaults.prefill === 'object' ? defaults.prefill : null
  const src = pre ? { title: pre.title, notes: pre.notes, url: pre.url, due_date: pre.due_date } : it
  return {
    owner_type: it.owner_type || defaults.owner_type || 'USER',
    team_id: it.team_id != null ? String(it.team_id) : (defaults.team_id != null ? String(defaults.team_id) : ''),
    list_id: it.list_id != null ? String(it.list_id) : (defaults.list_id != null ? String(defaults.list_id) : ''),
    new_list_name: '',
    new_list_color: DEFAULT_COLOR,
    title: src.title || '',
    notes: src.notes || '',
    url: src.url || '',
    flagged: it.flagged === true || (!item && defaults.flagged === true),
    priority: PRIORITIES.includes(it.priority) ? it.priority : 'NONE',
    tags: tagList(it.tags || []).join(', '),
    due_at: dueAtOf(src, defaults.send_time),
    // Saatsiz kayıt (yalnız gün): bildirim genel gönderim saatinde gider; tarih düzenlense de saatsiz kalır
    all_day: (!!item && !!it.due_date && !it.due_time) || (!!pre && !!pre.due_date),
    repeat_unit: REPEAT_UNITS.includes(it.repeat_unit) ? it.repeat_unit : 'NONE',
    repeat_every: String(it.repeat_every || 1),
    lead_days: (Array.isArray(it.lead_days) ? it.lead_days : (item ? [] : DEFAULT_LEADS)).join(', '),
    notify_mail: it.notify_mail !== false,
    notify_push: it.notify_push !== false,
    responsible_user_id: it.responsible_user_id != null ? String(it.responsible_user_id) : '',
    // `done0`: okunan değer — mevcut alt görevin `done`'u yalnız kullanıcı bu pencerede değiştirdiyse gider (sözleşme 1)
    subtasks: (Array.isArray(it.subtasks) ? it.subtasks : []).map((s) => ({
      id: s.id, key: `s${s.id}`, title: s.title || '', done: s.done === true, done0: s.done === true,
    })),
  }
}

/**
 * Tarih alanının değeri (SmartDateTimeField): alan TARAYICININ yerel saatini gösterir / alır. Hatırlatmanın saati her yerde
 * İstanbul saatidir (kart, takvim, bildirim), bu yüzden alana İstanbul duvar saati "yerel saat gibi" verilir: İstanbul
 * 20.12 14:30 → yerel 20.12 14:30'un UTC ISO'su. UTC+3 tarayıcıda gerçek UTC anıyla aynıdır; başka bölgedeki tarayıcıda
 * gün / saat kaymaz (2026-12-17 düzeltmesi). Tarihsiz → ''.
 */
export function fieldIsoOf(ms) {
  if (!Number.isFinite(ms)) return ''
  const p = istanbulParts(ms)
  const [y, mo, d] = p.date.split('-').map(Number)
  const [h, mi] = p.time.split(':').map(Number)
  const local = new Date(y, mo - 1, d, h, mi, 0, 0)
  return Number.isFinite(local.getTime()) ? local.toISOString().slice(0, 19) : ''
}

/**
 * Alanın "şimdi"si: İstanbul duvar saatini taşıyan YEREL Date (saniye + milisaniye dahil). Alan değeri de İstanbul duvar saatini
 * tarayıcı yerel saati gibi taşıdığı için çipler, "Şimdi", yazılan "şimdi / bugün / yarın" ve bağlam satırı bununla tutarlıdır.
 * İstanbul'daki tarayıcıda `new Date(ms)` ile birebir aynı.
 */
export function istanbulWallNow(ms = Date.now()) {
  if (!Number.isFinite(ms)) return new Date(NaN)
  const d = new Date(ms + ISTANBUL_OFFSET_MS)
  return new Date(d.getUTCFullYear(), d.getUTCMonth(), d.getUTCDate(),
    d.getUTCHours(), d.getUTCMinutes(), d.getUTCSeconds(), d.getUTCMilliseconds())
}

/** Alan değeri → İstanbul `{ date, time }` (alanın yerel parçaları = İstanbul duvar saati). Okunamayan → null. */
export function fieldParts(iso) {
  const ms = isoMs(iso)
  if (!Number.isFinite(ms)) return null
  const d = new Date(ms)
  return {
    date: `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`,
    time: `${pad(d.getHours())}:${pad(d.getMinutes())}`,
  }
}

/** İstanbul günü + saati → alan değeri (testler ve önayarlar için). */
export function fieldIsoFor(date, time = '09:00') {
  return fieldIsoOf(localMs(date, time))
}

/** Satırın anı (yoksa gün + saatten, saat yoksa gönderim saati) → form değeri (`fieldIsoOf`). */
export function dueAtOf(it, sendTime = '09:00') {
  return fieldIsoOf(dueMsOf(it || {}, sendTime))
}

export function newSubtask(title = '') {
  return { key: newKey(), title, done: false }
}

/**
 * Alt görevler → gövde. Mevcut (`id`'li) alt görevde `done` YALNIZ kullanıcı bu pencerede değiştirdiyse gönderilir
 * (sözleşme 1: anahtar yoksa sunucu kayıtlı `done` / kim / ne zaman'ı korur — başkasının tıkı ezilmez). Yeni alt görev
 * `done` taşır.
 */
const normSubs = (subs) => (Array.isArray(subs) ? subs : [])
  .map((s) => {
    const title = String(s.title ?? '').trim()
    if (s.id == null) return { title, done: s.done === true }
    const toggled = s.done0 !== undefined && (s.done === true) !== (s.done0 === true)
    return { id: s.id, title, ...(toggled || s.done0 === undefined ? { done: s.done === true } : {}) }
  })
  .filter((s) => s.title)

/**
 * Tarih alanları: saatli → `due_at`; "saat yok" işaretliyse → `due_date` (İstanbul günü) + `due_time: null` (sunucu
 * bildirimi genel gönderim saatinde yapar); tarihsiz → `due_at: null`.
 */
export function dueFields(form) {
  if (!form.due_at) return { due_at: null }
  // Alanın değeri İstanbul duvar saatidir (`fieldIsoOf`) — gün / saat tarayıcının bölgesinden bağımsız
  const p = fieldParts(form.due_at)
  if (!p) return { due_at: form.due_at }
  if (form.all_day) return { due_date: p.date, due_time: null }
  const ms = localMs(p.date, p.time)
  return Number.isFinite(ms) ? { due_at: new Date(ms).toISOString().slice(0, 19) } : { due_at: form.due_at }
}

/** Form → tam gövde (yeni kayıt). */
export function formToBody(form) {
  const body = {
    owner_type: form.owner_type,
    title: form.title.trim(),
    notes: form.notes.trim(),
    url: form.url.trim(),
    flagged: !!form.flagged,
    priority: form.priority,
    tags: tagList(form.tags),
    ...dueFields(form),
    repeat_unit: form.due_at ? form.repeat_unit : 'NONE',
    repeat_every: form.due_at && form.repeat_unit !== 'NONE' ? Number(form.repeat_every) || 1 : 1,
    lead_days: leadList(form.lead_days) || [],
    notify_mail: !!form.notify_mail,
    notify_push: !!form.notify_push,
    subtasks: normSubs(form.subtasks),
  }
  if (form.owner_type === 'TEAM') {
    body.team_id = Number(form.team_id) || null
    body.responsible_user_id = form.responsible_user_id || null
  }
  if (form.list_id === 'new') body.new_list = { name: form.new_list_name.trim(), color: form.new_list_color }
  else body.list_id = form.list_id ? Number(form.list_id) : null
  return body
}

/** Düzenleme gövdesi: YALNIZ değişen alanlar (+ `version` çağıranca). Değişiklik yoksa `{}`. */
export function diffBody(form, baseline) {
  const now = formToBody(form)
  const was = formToBody(baseline)
  const out = {}
  const same = (a, b) => JSON.stringify(a) === JSON.stringify(b)
  for (const k of ['title', 'notes', 'url', 'flagged', 'priority', 'tags', 'repeat_unit', 'repeat_every',
    'lead_days', 'notify_mail', 'notify_push', 'subtasks']) {
    if (!same(now[k], was[k])) out[k] = now[k]
  }
  // Tarih: değiştiyse yeni biçimin alanlarının hepsi (saatli ↔ saatsiz geçişi dahil)
  const dueNow = dueFields(form)
  if (!same(dueNow, dueFields(baseline))) Object.assign(out, dueNow)
  if (form.owner_type === 'TEAM') {
    if (!same(now.team_id, was.team_id)) out.team_id = now.team_id
    if (!same(now.responsible_user_id, was.responsible_user_id)) out.responsible_user_id = now.responsible_user_id
  }
  if (now.new_list) out.new_list = now.new_list
  else if (!same(now.list_id, was.list_id)) out.list_id = now.list_id
  return out
}

const FORM_KEYS = Object.freeze(['owner_type', 'team_id', 'list_id', 'new_list_name', 'new_list_color', 'title', 'notes', 'url',
  'flagged', 'priority', 'tags', 'due_at', 'all_day', 'repeat_unit', 'repeat_every', 'lead_days', 'notify_mail', 'notify_push',
  'responsible_user_id'])

/**
 * 409 sonrası "son hâli yükle": kullanıcının bu pencerede yaptığı değişiklikler (`form` ↔ `baseline`) taze kaydın formunun
 * (`fresh`) üstüne yeniden uygulanır — yazılan metin asla sessizce kaybolmaz. Alt görevler birleştirilir: taze listeden
 * başlanır; kullanıcının sildiği mevcut alt görev çıkar, başlığını / tikini değiştirdiği güncellenir (tik taze değere göre
 * `done0` ile — gönderilir), yeni eklediği sona eklenir. Dönüş: `{ form, changed: [alan anahtarları] }`.
 *
 * `opts.savedNew` (yalnız sonucu bilinmeyen kaydetmeden sonra): kullanıcının yeni (kimliksiz) alt görevi tazede tabanda
 * olmayan aynı başlıklı bir satırla eşleşirse yeniden eklenmez (gönderilen kayıt aslında kaydolmuştu); kullanıcının tiki o
 * taze satıra taşınır. `true` = her yeni alt görev (`settleUnsureEdit`: gönderilen gövde tazede bulundu); başlık dizisi =
 * yalnız o başlıklar, her biri bir kez (sonucu çözülemeyen kaydetmenin gönderdikleri — ardından gelen 409 "Son hâli yükle").
 * Verilmezse (olağan 409: başkası kaydetti) eşleştirme YAPILMAZ: başkasının aynı başlıkla eklediği alt görev kullanıcınınkini
 * ve tikini yutmamalı (inceleme 2026-12-24).
 */
export function reapplyEdits(form, baseline, fresh, { savedNew = false } = {}) {
  const same = (a, b) => JSON.stringify(a) === JSON.stringify(b)
  const next = { ...fresh }
  const changed = []
  for (const k of FORM_KEYS) {
    if (!same(form[k], baseline[k])) { next[k] = form[k]; changed.push(k) }
  }
  const mine = Array.isArray(form.subtasks) ? form.subtasks : []
  const was = new Map((Array.isArray(baseline.subtasks) ? baseline.subtasks : []).filter((s) => s.id != null).map((s) => [String(s.id), s]))
  const mineById = new Map(mine.filter((s) => s.id != null).map((s) => [String(s.id), s]))
  let subsChanged = false
  const subs = []
  // savedNew: tabanda olmayan taze satırların `subs` içindeki yerleri, başlığa göre (tik taşımak için)
  const freshNewAt = new Map()
  // Başlık dizisi verildiyse yalnız o başlıklar (çoklu küme) eşleşebilir
  const allowed = Array.isArray(savedNew) ? new Map() : null
  if (allowed) for (const x of savedNew) { const t = String(x ?? '').trim(); if (t) allowed.set(t, (allowed.get(t) || 0) + 1) }
  for (const s of Array.isArray(fresh.subtasks) ? fresh.subtasks : []) {
    const k = String(s.id)
    const before = was.get(k)
    const now = mineById.get(k)
    if (before && !now) { subsChanged = true; continue }   // kullanıcı sildi
    let row = s
    if (before && now) {
      if (now.title !== before.title) { row = { ...row, title: now.title }; subsChanged = true }
      if (now.done !== before.done) { row = { ...row, done: now.done }; subsChanged = true }
    }
    if ((savedNew === true || allowed) && !before && s.id != null) {
      const t = String(s.title ?? '').trim()
      if (t) { const at = freshNewAt.get(t) || []; at.push(subs.length); freshNewAt.set(t, at) }
    }
    subs.push(row)
  }
  // Başkasının sildiği ama kullanıcının bu pencerede başlığını / tikini değiştirdiği alt görev sessizce düşmez: kimliksiz,
  // YENİ bir alt görev olarak geri eklenir (kaydedilince yeniden oluşur). Kullanıcının dokunmadığı silinmiş satır düşer.
  const freshIds = new Set((Array.isArray(fresh.subtasks) ? fresh.subtasks : []).map((s) => String(s.id)))
  // Kullanıcının YENİ (kimliksiz) alt görevi — yalnız `savedNew` (sonucu bilinmeyen kaydetme): taze kayıtta tabanda OLMAYAN
  // aynı başlıklı bir alt görev varsa kaydolmuştu, yeniden eklenmez; tiki taze satıra taşınır (taze `done0` kalır, fark
  // gönderilir). Her taze satır bir kez eşleşir (aynı başlıklı iki yeni alt görev iki taze satırla eşleşir).
  for (const s of mine) {
    if (s.id == null) {
      const k = String(s.title ?? '').trim()
      const at = k ? freshNewAt.get(k) : null
      if (at && at.length > 0 && (!allowed || (allowed.get(k) || 0) > 0)) {
        const i = at.shift()
        if (allowed) allowed.set(k, allowed.get(k) - 1)
        if ((subs[i].done === true) !== (s.done === true)) { subs[i] = { ...subs[i], done: s.done === true }; subsChanged = true }
        continue
      }
      subs.push(s); subsChanged = true; continue
    }
    const k = String(s.id)
    if (freshIds.has(k)) continue
    const before = was.get(k)
    if (before && (s.title !== before.title || s.done !== before.done)) {
      subs.push({ key: newKey(), title: s.title, done: !!s.done })
      subsChanged = true
    }
  }
  next.subtasks = subs
  if (subsChanged) changed.push('subtasks')
  return { form: next, changed }
}

/**
 * Sonucu bilinmeyen düzenlemeden (zaman aşımı / ağ / 502–504) sonra yeniden okunan kayıt, GÖNDERİLEN gövdeyi taşıyor mu?
 * `sent` = `diffBody` çıktısı (+ `version`), `freshForm` = `toForm(taze kayıt)`. Gövdedeki HER alan tazede aynıysa true
 * (kaydolmuş sayılır); tek bir fark false (başkası da yazmış olabilir → çakışma yolu). Alt görevler sırayla karşılaştırılır:
 * yeni (kimliksiz) alt görev tazede aynı başlık + tikle; mevcut olan aynı kimlik + başlık (tik yalnız gönderildiyse).
 * Ön uyarı günleri sıradan bağımsız karşılaştırılır (sunucu sıralar).
 *
 * `new_list` (inceleme 2026-12-24): yalnız "bir listeye bağlı" yetmez — kayıt zaten X'teyken "Yeni liste: Y" ile kaydedilip
 * yanıt kaybolduysa ve bu arada başkası başka bir alanı değiştirdiyse sürüm ilerler, Y hiç oluşmamış olabilir. Kaydolmuş
 * sayılması için taze kaydın listesi TABANDAKİNDEN (`ctx.baseline.list_id`) farklı, kaydetmeden önce bilinen listelerden
 * (`ctx.knownListIds`) biri değil ve adı (`ctx.listName`, sunucunun `list_name`'i) `new_list.name` ile Türkçe katlamalı,
 * büyük / küçük harf duyarsız aynı olmalı. Bilinmeyen (eski sunucu: `list_name` yok, taban yok) → false = çakışma yolu.
 */
export function savedBodyLanded(sent, freshForm, ctx = {}) {
  if (!sent || typeof sent !== 'object' || !freshForm) return false
  const now = formToBody(freshForm)
  const due = dueFields(freshForm)
  const same = (a, b) => JSON.stringify(a) === JSON.stringify(b)
  const sorted = (v) => (Array.isArray(v) ? [...v].map(Number).sort((a, b) => a - b) : v)
  for (const [k, v] of Object.entries(sent)) {
    if (k === 'version') continue
    if (k === 'due_at' || k === 'due_date' || k === 'due_time') {
      if (!same(v ?? null, due[k] ?? null)) return false
    } else if (k === 'new_list') {
      if (!newListLanded(v, now.list_id, ctx)) return false
    } else if (k === 'lead_days') {
      if (!same(sorted(v), sorted(now.lead_days))) return false
    } else if (k === 'responsible_user_id') {
      if (String(v ?? '') !== String(now.responsible_user_id ?? '')) return false
    } else if (k === 'subtasks') {
      const fresh = (Array.isArray(freshForm.subtasks) ? freshForm.subtasks : []).filter((s) => String(s.title ?? '').trim())
      const list = Array.isArray(v) ? v : []
      if (list.length !== fresh.length) return false
      const ok = list.every((s, i) => {
        const f = fresh[i]
        if (String(f.title ?? '').trim() !== String(s.title ?? '').trim()) return false
        if (s.id != null && String(s.id) !== String(f.id)) return false
        if (s.done !== undefined && (s.done === true) !== (f.done === true)) return false
        return true
      })
      if (!ok) return false
    } else if (!same(v, now[k])) {
      return false
    }
  }
  return true
}

/** Liste adı karşılaştırması: Türkçe katlama, büyük / küçük harf ve boşluk farkı yok (sunucu tek satıra indirip kırpar). */
const listNameKey = (s) => fold(s).replace(/\s+/g, ' ').trim()

/** `savedBodyLanded` → `new_list`: taze liste yeni mi, adı gönderilen ad mı (yukarıdaki kural). */
function newListLanded(sentList, freshListId, ctx) {
  if (freshListId == null || freshListId === '') return false
  const baseline = ctx?.baseline
  if (!baseline) return false
  const before = baseline.list_id === 'new' ? '' : String(baseline.list_id ?? '')
  const fresh = String(freshListId)
  if (fresh === before) return false
  if (Array.isArray(ctx.knownListIds) && ctx.knownListIds.some((id) => String(id) === fresh)) return false
  const want = listNameKey(sentList?.name)
  if (!want || typeof ctx.listName !== 'string') return false
  return listNameKey(ctx.listName) === want
}

/**
 * Adresteki takım / liste süzgeci yüklenen veride yoksa (silinmiş ya da görünmez) temizlenir — aksi hâlde her şey gizlenir
 * ve açıklanamaz. Dönüş: düzeltme yaması (`{}` = değişiklik yok).
 */
export function staleFilterPatch(filters, data) {
  const patch = {}
  const teams = Array.isArray(data?.teams) ? data.teams : []
  const lists = Array.isArray(data?.lists) ? data.lists : []
  const items = Array.isArray(data?.items) ? data.items : []
  if (filters.team && !teams.some((x) => String(x.id) === String(filters.team))
    && !items.some((x) => String(x.team_id) === String(filters.team))) patch.team = ''
  if (filters.list && filters.list !== 'none' && !lists.some((l) => String(l.id) === String(filters.list))) patch.list = ''
  return patch
}

/**
 * İstemci doğrulaması — `{ alan: { key, params } }`; sunucu son sözü söyler. `baseline` (yalnız DÜZENLEMEDE verilir): takım
 * DEĞİŞMEDİYSE yazma yetkisi denetlenmez — takım sonradan pasife alındıysa sunucunun takım listesinde (`teams`) yoktur ama
 * kayıt düzenlenebilir (takım gövdede gitmez; 2026-12-24).
 */
export function validateForm(form, limits = DEFAULT_LIMITS, { teams = [], baseline = null } = {}) {
  const e = {}
  const title = form.title.trim()
  if (!title) e.title = { key: 'rm.err.titleRequired' }
  else if (title.length > limits.max_title) e.title = { key: 'rm.err.titleTooLong', params: [limits.max_title] }
  if (form.notes.trim().length > limits.max_notes) e.notes = { key: 'rm.err.notesTooLong', params: [limits.max_notes] }
  const up = urlProblem(form.url, limits)
  if (up) e.url = up
  const tp = tagsProblem(form.tags, limits)
  if (tp) e.tags = tp
  if (form.due_at) {
    const lp = leadsProblem(form.lead_days, limits)
    if (lp) e.lead_days = lp
    if (form.repeat_unit !== 'NONE') {
      const n = Number(form.repeat_every)
      const max = form.repeat_unit === 'MONTH' ? limits.max_every_months : limits.max_every_years
      if (!Number.isInteger(n) || n < 1 || n > max) e.repeat_every = { key: 'rm.err.repeatEvery', params: [max] }
    }
  } else if (form.repeat_unit !== 'NONE') {
    e.due_at = { key: 'rm.err.repeatNeedsDate' }
  }
  if (form.owner_type === 'TEAM' && !form.team_id) e.team_id = { key: 'rm.err.teamRequired' }
  const teamUnchanged = baseline != null && baseline.owner_type === 'TEAM' && String(baseline.team_id ?? '') === String(form.team_id ?? '')
  if (form.owner_type === 'TEAM' && form.team_id && !teamUnchanged && teams.length
    && !teams.some((x) => String(x.id) === String(form.team_id) && x.can_write)) {
    e.team_id = { key: 'rm.err.teamNotWritable' }
  }
  if (form.list_id === 'new') {
    const n = form.new_list_name.trim()
    if (!n) e['new_list.name'] = { key: 'rm.err.listNameRequired' }
    else if (n.length > limits.max_list_name) e['new_list.name'] = { key: 'rm.err.listNameTooLong', params: [limits.max_list_name] }
  }
  const subs = Array.isArray(form.subtasks) ? form.subtasks : []
  if (subs.length > limits.max_subtasks) e.subtasks = { key: 'rm.err.subtasksTooMany', params: [limits.max_subtasks] }
  else if (subs.some((s) => String(s.title ?? '').trim().length > limits.max_subtask_title)) {
    e.subtasks = { key: 'rm.err.subtaskTooLong', params: [limits.max_subtask_title] }
  }
  return e
}

/** Alt görev ilerlemesi: `{ done, total }` (satırın sayaçları, yoksa listesi). Toplam 0 → null. */
export function subtaskProgress(it) {
  let total = Number(it?.subtasks_total)
  let done = Number(it?.subtasks_done)
  if (!Number.isFinite(total) && Array.isArray(it?.subtasks)) {
    total = it.subtasks.length
    done = it.subtasks.filter((s) => s.done).length
  }
  if (!Number.isFinite(total) || total <= 0) return null
  return { done: Number.isFinite(done) ? Math.min(done, total) : 0, total }
}

/** Görünen hatırlatmaların takvim olayları (MonthCalendar tonları ok | warn | bad | info): tarihli olanlar; tamamlanan yeşil. */
export function calendarEvents(items, nowMs, { onOpen = null, titleOf = (it) => it.title } = {}) {
  const out = []
  for (const it of Array.isArray(items) ? items : []) {
    const day = dueDateOf(it)
    if (!day) continue
    const st = stateOf(it, nowMs)
    out.push({
      date: day,
      label: titleOf(it),
      tone: st === 'done' ? 'ok' : st === 'overdue' ? 'bad' : st === 'due_today' || it.flagged ? 'warn' : 'info',
      title: titleOf(it),
      onClick: onOpen ? () => onOpen(it) : undefined,
    })
  }
  return out
}

// ── URL durumu (rm_ öneki) ─────────────────────────────────────────────────────────────────────────────────────────────

export const URL_KEYS = Object.freeze(['rm_cat', 'rm_list', 'rm_q', 'rm_view', 'rm_team', 'rm_owner', 'rm_prio', 'rm_tag', 'rm_sort'])

/** Adresten (geçersiz değer → varsayılan). */
export function parseUrlState(search) {
  let p
  try { p = new URLSearchParams(search ?? '') } catch { p = new URLSearchParams() }
  const get = (k) => (p.get(k) || '').trim()
  const cat = get('rm_cat')
  const list = get('rm_list')
  const view = get('rm_view')
  const owner = get('rm_owner')
  const prio = get('rm_prio')
  const sort = get('rm_sort')
  const team = get('rm_team')
  return {
    cat: CATEGORIES.includes(cat) ? cat : DEFAULT_CATEGORY,
    list: list === 'none' || /^\d{1,18}$/.test(list) ? list : '',
    q: get('rm_q').slice(0, 200),
    view: VIEWS.includes(view) ? view : 'cards',
    owner: OWNER_FILTERS.includes(owner) ? owner : 'any',
    prio: PRIORITIES.includes(prio) ? prio : 'any',
    tag: get('rm_tag').slice(0, 50),
    sort: SORTS.includes(sort) ? sort : DEFAULT_SORT,
    team: /^\d{1,18}$/.test(team) ? team : '',
    openId: /^\d{1,18}$/.test(get('rm_id')) ? get('rm_id') : '',
    act: get('rm_act') === 'complete' ? 'complete' : '',
  }
}

/** Duruma göre URL eşlemesi (varsayılanlar yazılmaz). */
export function urlMapping(s) {
  return {
    rm_cat: s.cat !== DEFAULT_CATEGORY ? s.cat : null,
    rm_list: s.list || null,
    rm_q: s.q?.trim() ? s.q.trim() : null,
    rm_view: s.view !== 'cards' ? s.view : null,
    rm_owner: s.owner !== 'any' ? s.owner : null,
    rm_prio: s.prio !== 'any' ? s.prio : null,
    rm_tag: s.tag || null,
    rm_sort: s.sort !== DEFAULT_SORT ? s.sort : null,
    rm_team: s.team || null,
  }
}

/** Sunucu kodu (yanıtın `code` ya da `errorInfo.code`). */
export function codeOf(res) {
  return res?.code || res?.errorInfo?.code || res?.error_code || null
}

/**
 * Tamamlama 409 aldıktan sonra taze kayda bakarak NE olduğunu söyler (2026-12-17 inceleme): eski satır `item` (pencerenin
 * tamamlamaya çalıştığı), taze satır `row` (detay okuması — `completions`, `done_at`, `updated_at` taşır).
 *   'done'      — kayıt bitti (status DONE);
 *   'completed' — bu dönem bu arada GERÇEKTEN tamamlandı: dönemin hedef günüyle (`target_date`) bir tamamlama, eski satırın son
 *                 değişikliğinden sonra yazılmış; ya da (tamamlama listesi yoksa) `done_at` ilerlemiş ve tarih kaymış;
 *   'edited'    — yalnız düzenlendi (tarih ya da başka alan) — "başkası tamamladı" DENMEZ, pencere yeni sürümle kalır;
 *   'unknown'   — satır tamamlama bilgisi taşımıyor (eski sunucu) — tarafsız "değişti" denir.
 */
export function completionSeen(item, row) {
  if (!row) return 'unknown'
  if (!isActive(row)) return 'done'
  const target = item?.due_date ?? null
  const since = Math.max(
    Number.isFinite(isoMs(item?.updated_at)) ? isoMs(item.updated_at) : -Infinity,
    Number.isFinite(isoMs(item?.done_at)) ? isoMs(item.done_at) : -Infinity,
  )
  const list = Array.isArray(row.completions) ? row.completions : null
  if (list) {
    const hit = list.some((c) => (c?.target_date ?? null) === target
      && (since === -Infinity || isoMs(c?.done_at) >= since))
    return hit ? 'completed' : 'edited'
  }
  if (Object.prototype.hasOwnProperty.call(row, 'done_at')) {
    const rowDone = isoMs(row.done_at)
    const itemDone = isoMs(item?.done_at)
    const advanced = Number.isFinite(rowDone) && (!Number.isFinite(itemDone) || rowDone > itemDone)
    if (advanced && (row.due_date ?? null) !== target) return 'completed'
    if (!advanced) return 'edited'
  }
  return 'unknown'
}

/** Liste ucu bu sürümde yok mu (eski pod): 404 ya da 405 — liste ucu başka nedenle 404 dönmez. */
export function isUnsupported(res) {
  const status = Number(res?.errorInfo?.status ?? res?.status)
  return status === 404 || status === 405
}
