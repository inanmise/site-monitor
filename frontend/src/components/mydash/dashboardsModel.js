/**
 * Kişisel Panom — birden çok pano (P-A, 2026-12-25). Saf model: pano listesi (ilki "Panom" = belgenin kendisi, ek panolar
 * belgenin İÇİNDE `dashboards` alanında), ad kuralı, ekleme / çoğaltma / silme / sıralama, dışa / içe aktarma, bağlantıyla
 * paylaşma, geri al / yinele yığını, etkin sekme ve TV'de panolar arası dönüş.
 *
 * <p>Sunucu (UserPreferencesService.normalizeDashboard) ile aynı kurallar: en çok {@link MAX_DASHBOARDS} pano (ilk + 7 ek),
 * ad 1–{@link NAME_MAX} kod noktası (denetim / yön karakteri yok), ek pano kimliği `[a-z0-9-]{1,40}` ama `main` değil ve
 * `team-` ile başlamaz. Bayat kayıt koruması: yama `known` listesi taşır (istemcinin değişikliği hesapladığı belgede gördüğü
 * kimlikler) — başka sekmenin eklediği pano eski kopyadan yapılan kayıtla silinmez.
 */

import { forbiddenCp } from './dashSettingsModel.js'
import { MAX_WIDGETS, SIZES, defaultLayout, normalizeLayout, normalizeScope, toDoc } from './myDashModel.js'
import { dashSettings } from './dashSettingsModel.js'

export const MAIN_ID = 'main'
export const MAX_DASHBOARDS = 8
export const NAME_MAX = 40
export const TEAM_PREFIX = 'team-'
/** Tercih belgesinin üst sınırı (sunucu UserPreferencesService.MAX_BYTES ile aynı, UTF-8 JSON). */
export const DOC_MAX_BYTES = 64 * 1024
/** Sunucunun 64 KB aşımı ret kodu (UserPreferencesService.PREFERENCES_TOO_LARGE ile aynı). */
export const PREFERENCES_TOO_LARGE = 'PREFERENCES_TOO_LARGE'
/** İçe aktarılan dosyanın üst sınırı. */
export const IMPORT_MAX_BYTES = 64 * 1024
/** Geri al yığını pano başına en çok bu kadar adım (yalnız bellekte). */
export const UNDO_MAX = 20
/** Bağlantıyla paylaşmada `md_import` değerinin en çok uzunluğu (base64url karakter); aşımda "dışa aktar" denir. */
export const SHARE_MAX_CHARS = 2048
/** `known` listesinde sunucunun okuduğu en çok kimlik. */
export const KNOWN_MAX = 64

/** Etkin sekmenin hatırlandığı tarayıcı anahtarı (kişisel depolama — çıkışta silinir). */
export const ACTIVE_KEY = 'sm.mydash.active'
/** TV'de panolar arası dönüş seçimi (kişisel depolama). */
export const TV_BOARDS_KEY = 'sm.mydash.tvBoards'

const ID_RE = /^[a-z0-9-]{1,40}$/
const TYPE_RE = /^[a-z_]{1,40}$/

function cps(s) {
  const out = []
  for (const ch of s) out.push(ch.codePointAt(0))
  return out
}

/** Ham pano adı → sorun kodu ya da null: `empty`, `tooLong` (40 kod noktası), `invalid` (yasak karakter). */
export function nameProblem(raw) {
  const v = raw == null ? '' : String(raw).trim()
  if (!v) return 'empty'
  const list = cps(v)
  if (list.length > NAME_MAX) return 'tooLong'
  if (list.some(forbiddenCp)) return 'invalid'
  return null
}

/** Ad → kırpılmış geçerli ad ya da null (sunucu normalizeDashboardName ile aynı). */
export function normalizeName(raw) {
  if (typeof raw !== 'string') return null
  return nameProblem(raw) ? null : raw.trim()
}

/** Adı `NAME_MAX` kod noktasına sığdırır (kod noktası bölünmez). */
function fitName(s) {
  const list = cps(String(s).trim())
  return list.length <= NAME_MAX ? String(s).trim() : String.fromCodePoint(...list.slice(0, NAME_MAX)).trim()
}

/** Kaynak belgeden (ilk pano ya da ek pano girdisi) pano gövdesi: `{v:1, widgets, range?, refreshSec?, phoneWidgets?}`. */
function bodyOf(src) {
  const out = { v: 1, widgets: src.widgets }
  if (src.range !== undefined) out.range = src.range
  if (src.refreshSec !== undefined) out.refreshSec = src.refreshSec
  if (src.phoneWidgets !== undefined) out.phoneWidgets = src.phoneWidgets
  return out
}

/**
 * Belge → parçalar `{main, mainName, active, extras, known}`. `main` = ilk panonun gövdesi (null = varsayılan düzen),
 * `extras` = `[{id, name, body}]` (biçimi bozuk girdi düşer), `known` = belgedeki bekleyen bilinen kimlikler (iyimser
 * kopyada; sunucu belgesinde yoktur).
 */
export function splitDoc(doc) {
  const d = doc && typeof doc === 'object' ? doc : null
  const main = d && Array.isArray(d.widgets) ? bodyOf(d) : null
  const mainName = d ? normalizeName(d.name) : null
  const active = d && typeof d.active === 'string' && ID_RE.test(d.active) ? d.active : null
  const extras = []
  const ids = new Set([MAIN_ID])
  if (d && Array.isArray(d.dashboards)) {
    for (const e of d.dashboards) {
      if (extras.length >= MAX_DASHBOARDS - 1) break
      if (!e || typeof e !== 'object') continue
      const id = typeof e.id === 'string' ? e.id : ''
      if (!ID_RE.test(id) || ids.has(id) || id.startsWith(TEAM_PREFIX)) continue
      const name = normalizeName(e.name)
      if (!name || !Array.isArray(e.widgets)) continue
      ids.add(id)
      extras.push({ id, name, body: bodyOf(e) })
    }
  }
  const known = d && Array.isArray(d.known) ? d.known.filter((k) => typeof k === 'string' && ID_RE.test(k)) : []
  return { main, mainName, active, extras, known }
}

/** Kişinin panoları sırayla: `[{id:'main', name (null = varsayılan ad), body}, ...ek panolar]`. */
export function boardsOf(doc) {
  const p = splitDoc(doc)
  return [{ id: MAIN_ID, name: p.mainName, body: p.main }, ...p.extras]
}

/** Belgedeki ek pano kimlikleri ve bekleyen `known` birleşimi — bir sonraki kaydın `known` alanı. */
export function knownIdsOf(doc) {
  const p = splitDoc(doc)
  const out = []
  for (const id of [...p.known, ...p.extras.map((e) => e.id)]) if (!out.includes(id)) out.push(id)
  return out.slice(0, KNOWN_MAX)
}

/** Gövdeden ad / etkin / ek pano / known alanlarını atar (yalnız pano içeriği kalır). */
function stripBody(body) {
  const out = { ...(body || { v: 1, widgets: [] }) }
  delete out.name
  delete out.active
  delete out.dashboards
  delete out.known
  delete out.id
  return out
}

/**
 * Parçalar → sunucuya gidecek belge. Ek pano yok, ilk panoya ad verilmemiş ve bilinen kimlik yoksa çıktı bugünkü TEK pano
 * belgesiyle birebir aynıdır (eski testler ve eski pod için). `main` null + başka bir şey yoksa null (varsayılan düzen).
 * Ek pano listesi gönderildiğinde `known` da gönderilir (bayat kayıt koruması).
 *
 * <p>İlk pano varsayılan düzende (`main` null) ama liste gönderiliyorsa ilk panonun gövdesi YAZILIR (`defaultMain` —
 * sayfa izleyicinin varsayılan düzenini verir; yoksa tüm varsayılan kutular): `widgets` her zaman bir dizidir. Önceki
 * sürümün podu `widgets` olmayan belgeyi kalıcı 400 ile reddeder; yeni pano sessizce kaybolurdu (inceleme 2026-12-25).
 */
export function composeDoc({ main = null, mainName = null, extras = [], active = null, known = [], defaultMain = null } = {}) {
  const name = normalizeName(mainName)
  const needsList = extras.length > 0 || known.length > 0 || !!name
  if (!main && !needsList) return null
  const base = main || (defaultMain && Array.isArray(defaultMain.widgets) ? defaultMain : toDoc(defaultLayout(() => true), null))
  const doc = stripBody(base)
  if (!Array.isArray(doc.widgets)) doc.widgets = []
  if (!needsList) return doc
  if (name) doc.name = name
  if (active && ID_RE.test(active)) doc.active = active
  doc.dashboards = extras.slice(0, MAX_DASHBOARDS - 1).map(({ id, name: n, body }) => ({ id, name: n, ...stripBody(body) }))
  const k = []
  for (const id of known) if (typeof id === 'string' && ID_RE.test(id) && !k.includes(id)) k.push(id)
  doc.known = k.slice(0, KNOWN_MAX)
  return doc
}

/** UTF-8 bayt uzunluğu. */
export function utf8Bytes(s) {
  try { return new TextEncoder().encode(String(s)).length } catch { return String(s).length * 3 }
}

/** Tercih belgesinin (dashboard yerine `doc` konmuş, `known` hariç) JSON bayt uzunluğu — sunucu 64 KB sınırıyla karşılaştırılır. */
export function docBytes(prefs, doc) {
  const next = { ...(prefs && typeof prefs === 'object' ? prefs : {}) }
  if (doc == null) delete next.dashboard
  else {
    const d = { ...doc }
    delete d.known
    next.dashboard = d
  }
  return utf8Bytes(JSON.stringify(next))
}

/**
 * Kayıttan dönen belge gönderdiğimiz ek panoları ya da ilk panonun adını DÜŞÜRDÜ mü (eski sürüm sunucu `dashboards` / `name`
 * alanını bilmez ve atar)? Sunucu belgeyi sıfırladıysa (null) bu "düştü" sayılmaz.
 */
export function boardsLost(sent, saved) {
  if (!sent || typeof sent !== 'object' || !saved || typeof saved !== 'object') return false
  const sentExtras = Array.isArray(sent.dashboards) ? sent.dashboards.length : 0
  if (sentExtras > 0 && !Array.isArray(saved.dashboards)) return true
  return !!normalizeName(sent.name) && !normalizeName(saved.name) && Array.isArray(saved.widgets)
}

/** Yeni ek pano kimliği: `d-<zaman><rastgele>`; mevcutlarla çakışmaz, `main` / takım önekiyle başlamaz. */
export function newBoardId(existing = [], now = Date.now(), rnd = Math.random) {
  const taken = new Set(existing)
  for (let i = 0; i < 20; i++) {
    const id = ('d-' + now.toString(36) + Math.floor(rnd() * 1e6).toString(36)).slice(0, 40)
    if (!taken.has(id) && ID_RE.test(id)) return id
    now += 1
  }
  let n = taken.size + 1
  while (taken.has('d-' + n)) n += 1
  return 'd-' + n
}

/**
 * Kopya adı: `<ad> <ek>` (ek örn. "(kopya)"), 40 kod noktasına sığdırılır; aynı ad varsa sona sayı eklenir.
 * `names` = mevcut adlar (büyük / küçük harf duyarsız karşılaştırılır).
 */
export function copyName(base, suffix, names = []) {
  const used = new Set(names.filter(Boolean).map((n) => String(n).toLocaleLowerCase('tr')))
  const root = String(base || '').trim()
  const tail = suffix ? ` ${suffix}` : ''
  for (let i = 1; i < 100; i++) {
    const extra = i === 1 ? tail : `${tail} ${i}`
    const room = NAME_MAX - cps(extra).length
    const head = String.fromCodePoint(...cps(root).slice(0, Math.max(1, room))).trim()
    const candidate = fitName(head + extra) || fitName(extra)
    if (!used.has(candidate.toLocaleLowerCase('tr'))) return candidate
  }
  return fitName(root + tail)
}

/** Ek pano listesinde kimliği verilen panoyu bir sola (`-1`) ya da sağa (`+1`) taşır; olmazsa aynı dizi. */
export function moveBoard(extras, id, dir) {
  const i = extras.findIndex((e) => e.id === id)
  const j = i + dir
  if (i < 0 || j < 0 || j >= extras.length) return extras
  const next = extras.slice()
  ;[next[i], next[j]] = [next[j], next[i]]
  return next
}

/**
 * Etkin sekme: sırayla istenen (URL / tıklama / tarayıcı) → belgedeki → ilk pano. `ids` = çizilebilen sekme kimlikleri.
 */
export function resolveActive(candidates, ids) {
  for (const id of candidates) if (id && ids.includes(id)) return id
  return MAIN_ID
}

export function readStoredActive() {
  try {
    const v = globalThis.localStorage?.getItem(ACTIVE_KEY)
    return v && ID_RE.test(v) ? v : null
  } catch { return null }
}

export function writeStoredActive(id) {
  try {
    if (!id || !ID_RE.test(id)) globalThis.localStorage?.removeItem(ACTIVE_KEY)
    else globalThis.localStorage?.setItem(ACTIVE_KEY, id)
  } catch { /* depolama kapalı */ }
}

// ── Dışa / içe aktarma ve paylaşım ─────────────────────────────────────────────────────────────────────────────────

/**
 * Pano → dışa aktarılan nesne `{v:1, name, widgets, range?, refreshSec?, phoneWidgets?}`. Kutu ayarları (ad, eşik, renkli
 * panel), not metni, hızlı bağlantılar ve kapsam takım kimlikleri taşınır; kişi verisi (kullanıcı kimliği, ad, e-posta)
 * belgede zaten yoktur.
 */
export function exportBoard(name, body) {
  const doc = toDoc(normalizeLayout(body) || [], dashSettings(body))
  delete doc.v
  return { v: 1, name: fitName(name || ''), ...doc }
}

export function exportFileName(name, now = new Date()) {
  const slug = String(name || 'pano').toLocaleLowerCase('tr').normalize('NFKD').replace(/[̀-ͯ]/g, '')
    .replace(/ı/g, 'i').replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '').slice(0, 40) || 'pano'
  const pad = (n) => String(n).padStart(2, '0')
  return `panom-${slug}-${now.getFullYear()}${pad(now.getMonth() + 1)}${pad(now.getDate())}.json`
}

/**
 * İçe aktarılan metin → `{ok:true, board:{name, body}, unknownTypes, teamIds}` ya da `{ok:false, code}`. Kurallar sunucu
 * ile aynı ve KATI: ≤ 64 KB, JSON nesne, `v` = 1, ad kuralı, kutu dizisi ≤ 24, her kutuda geçerli kimlik / tür / boyut,
 * kimlik tekil. Bilinmeyen kutu türü (yeni sürümde eklenmiş) saklanır ama çizilmez — sayısı `unknownTypes`. Kapsamdaki
 * takım kimlikleri `teamIds` (içe alan kişinin görmediği takımı arayüz "görünmüyor" diye söyler).
 */
export function parseImport(text, knownType = () => true) {
  const raw = text == null ? '' : String(text)
  if (!raw.trim()) return { ok: false, code: 'empty' }
  if (utf8Bytes(raw) > IMPORT_MAX_BYTES) return { ok: false, code: 'tooLarge' }
  let data
  try { data = JSON.parse(raw) } catch { return { ok: false, code: 'json' } }
  if (!data || typeof data !== 'object' || Array.isArray(data)) return { ok: false, code: 'shape' }
  if (data.v !== 1) return { ok: false, code: 'version' }
  if (nameProblem(data.name)) return { ok: false, code: 'name' }
  if (!Array.isArray(data.widgets)) return { ok: false, code: 'shape' }
  if (data.widgets.length > MAX_WIDGETS) return { ok: false, code: 'tooMany' }
  const ids = new Set()
  for (const w of data.widgets) {
    if (!w || typeof w !== 'object' || Array.isArray(w)) return { ok: false, code: 'widget' }
    const id = String(w.id ?? ''), type = String(w.type ?? ''), size = String(w.size ?? '')
    if (!ID_RE.test(id) || !TYPE_RE.test(type) || !SIZES.includes(size)) return { ok: false, code: 'widget' }
    if (ids.has(id)) return { ok: false, code: 'duplicate' }
    ids.add(id)
  }
  const list = normalizeLayout(data) || []
  const body = toDoc(list, dashSettings(data))
  const unknownTypes = list.filter((w) => !knownType(w.type)).length
  const teamIds = []
  for (const w of list) {
    const sc = normalizeScope(w.scope)
    for (const id of sc?.team_ids || []) if (!teamIds.includes(id)) teamIds.push(id)
  }
  return { ok: true, board: { name: data.name.trim(), body }, unknownTypes, teamIds }
}

function toBase64Url(str) {
  const bytes = new TextEncoder().encode(str)
  let bin = ''
  for (const b of bytes) bin += String.fromCharCode(b)
  return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
}

function fromBase64Url(s) {
  if (typeof s !== 'string' || !/^[A-Za-z0-9_-]+$/.test(s)) return null
  try {
    const b64 = s.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - (s.length % 4)) % 4)
    const bin = atob(b64)
    const bytes = new Uint8Array(bin.length)
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i)
    return new TextDecoder('utf-8', { fatal: true }).decode(bytes)
  } catch { return null }
}

/**
 * Paylaşım değeri: dışa aktarılan nesnenin base64url hâli; {@link SHARE_MAX_CHARS} karakteri aşarsa `{ok:false,
 * code:'tooLarge'}` (kullanıcıya "dosya olarak dışa aktar" denir).
 */
export function shareValue(exported) {
  const v = toBase64Url(JSON.stringify(exported))
  return v.length > SHARE_MAX_CHARS ? { ok: false, code: 'tooLarge', length: v.length } : { ok: true, value: v }
}

export function shareUrl(value, origin = globalThis.location?.origin || '') {
  return `${origin}/?tab=mydash&md_import=${value}`
}

/** URL'deki `md_import` değeri → içe aktarma sonucu ({@link parseImport} biçimi; çözülemezse code `link`). */
export function parseShareValue(value, knownType) {
  if (typeof value !== 'string' || !value || value.length > SHARE_MAX_CHARS * 2) return { ok: false, code: 'link' }
  const text = fromBase64Url(value)
  if (text == null) return { ok: false, code: 'link' }
  return parseImport(text, knownType)
}

// ── Geri al / yinele ───────────────────────────────────────────────────────────────────────────────────────────────

export const EMPTY_UNDO = Object.freeze({ past: Object.freeze({}), future: Object.freeze({}) })

/** Pano gövdesini (değişiklikten ÖNCEKİ) yığına iter; yinele yığını temizlenir. Pano başına en çok {@link UNDO_MAX}. */
export function undoPush(stacks, boardId, entry) {
  const past = (stacks.past[boardId] || []).concat([entry]).slice(-UNDO_MAX)
  return { past: { ...stacks.past, [boardId]: past }, future: { ...stacks.future, [boardId]: [] } }
}

/** Son adımı alır: `{stacks, entry}` ya da yığın boşsa null. `current` = şimdiki gövde (yinele yığınına gider). */
export function undoPop(stacks, boardId, current) {
  const past = stacks.past[boardId] || []
  if (!past.length) return null
  const entry = past[past.length - 1]
  const redo = { body: current, label: entry.label }
  return {
    entry,
    stacks: {
      past: { ...stacks.past, [boardId]: past.slice(0, -1) },
      future: { ...stacks.future, [boardId]: (stacks.future[boardId] || []).concat([redo]).slice(-UNDO_MAX) },
    },
  }
}

/** Yinele: geri alınan son adımı yeniden uygular. */
export function redoPop(stacks, boardId, current) {
  const future = stacks.future[boardId] || []
  if (!future.length) return null
  const entry = future[future.length - 1]
  return {
    entry,
    stacks: {
      past: { ...stacks.past, [boardId]: (stacks.past[boardId] || []).concat([{ body: current, label: entry.label }]).slice(-UNDO_MAX) },
      future: { ...stacks.future, [boardId]: future.slice(0, -1) },
    },
  }
}

export function lastUndo(stacks, boardId) {
  const past = stacks.past[boardId] || []
  return past.length ? past[past.length - 1] : null
}

export function lastRedo(stacks, boardId) {
  const future = stacks.future[boardId] || []
  return future.length ? future[future.length - 1] : null
}

// ── TV'de panolar arası dönüş ──────────────────────────────────────────────────────────────────────────────────────

/** Tarayıcıda saklı seçim `{mode:'current'|'rotate', ids:[...]}` (varsayılan: yalnız açık pano). */
export function readTvBoards() {
  try {
    const raw = JSON.parse(globalThis.localStorage?.getItem(TV_BOARDS_KEY) || 'null')
    if (!raw || typeof raw !== 'object') return { mode: 'current', ids: [] }
    const ids = Array.isArray(raw.ids) ? raw.ids.filter((x) => typeof x === 'string' && ID_RE.test(x)).slice(0, 32) : []
    return { mode: raw.mode === 'rotate' ? 'rotate' : 'current', ids }
  } catch { return { mode: 'current', ids: [] } }
}

export function writeTvBoards(sel) {
  try { globalThis.localStorage?.setItem(TV_BOARDS_KEY, JSON.stringify({ mode: sel.mode === 'rotate' ? 'rotate' : 'current', ids: sel.ids || [] })) } catch { /* yoksay */ }
}

/**
 * Dönülecek panolar (pano sırasıyla): dönüş açık ve en az iki seçili pano mevcutsa onlar; aksi yalnız `currentId`.
 * Seçim boşsa (ilk açılış) bütün panolar.
 */
export function tvBoardSequence(boards, sel, currentId) {
  const ids = (boards || []).map((b) => b.id)
  if (!sel || sel.mode !== 'rotate') return ids.includes(currentId) ? [currentId] : ids.slice(0, 1)
  const chosen = sel.ids && sel.ids.length ? ids.filter((id) => sel.ids.includes(id)) : ids
  if (chosen.length < 2) return ids.includes(currentId) ? [currentId] : ids.slice(0, 1)
  return chosen
}

/** Sıradaki pano kimliği (sona gelince başa döner); dizide yoksa ilki. */
export function nextBoardId(seq, id) {
  if (!seq.length) return id
  const i = seq.indexOf(id)
  return seq[(i + 1) % seq.length] || seq[0]
}

// ── Sunucudan yeniden okuma ────────────────────────────────────────────────────────────────────────────────────────

function canonical(v) {
  if (Array.isArray(v)) return v.map(canonical)
  if (v && typeof v === 'object') {
    const out = {}
    for (const k of Object.keys(v).sort()) out[k] = canonical(v[k])
    return out
  }
  return v
}

/**
 * İki pano belgesi aynı panoları mı anlatıyor? `known` (bekleyen kayıt bilgisi) ve `active` (son açılan sekme) yok sayılır;
 * alan sırası önemsizdir. Geri al yığını, sunucudan FARKLI bir belge geldiğinde (başka sekme / cihaz) bırakılır.
 */
export function sameBoardsDoc(a, b) {
  const strip = (d) => {
    if (!d || typeof d !== 'object') return null
    const out = { ...d }
    delete out.known
    delete out.active
    return out
  }
  return JSON.stringify(canonical(strip(a))) === JSON.stringify(canonical(strip(b)))
}
