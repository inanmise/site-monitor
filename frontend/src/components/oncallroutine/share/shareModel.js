/**
 * Nöbet Rutinleri — "Kişiye bildir" (2026-12-02) saf kuralları. Sınırlar / kodlar sunucunun TEK kaynağıyla
 * (`OnCallRoutineCodes`) eşittir — `routineShareContract.test.js` iki yönde karşılaştırır.
 *
 * Kaynak: sorun (PROBLEM), görev notu (ITEM_NOTE), günün notu (DAY_NOTE). Alıcılar takımın etkin üyeleri ve (yalnız elle
 * bildirimde) takım dışı etkin kullanıcılar; gönderen kendisi sunucuda düşer. Kimlikler OPAK — asla sayıya çevrilmez.
 */
import { sameUser } from '../../../utils/userRef.js'
import { codeOf, istanbulParts, shortDate } from '../routineModel.js'

/** Tek gönderimde en çok alıcı (sunucu: MAX_SHARE_RECIPIENTS). */
export const MAX_SHARE_RECIPIENTS = 20
/** İsteğe bağlı mesaj üst sınırı (SHARE_MESSAGE_MAX). */
export const SHARE_MESSAGE_MAX = 500
/** Kişi başına saatte en çok bildirim (SHARES_PER_HOUR; sunucu sayar, burada yalnız gösterilir). */
export const SHARES_PER_HOUR = 30
/** Aynı kaynak + aynı kişi bu süre içinde yeniden bildirilmez (SHARE_REPEAT, dakika). */
export const SHARE_REPEAT_MINUTES = 10
/** Yanıt üst sınırı (COMMENT_MAX) ve sorun başına en çok yanıt (MAX_COMMENTS). */
export const COMMENT_MAX = 2000
export const MAX_COMMENTS = 200
/** Şablon görevinde en çok "ilgili kişi" (MAX_TASK_CONTACTS). */
export const MAX_TASK_CONTACTS = 10
/** Takımın hazır mesaj kalıpları: en çok 10 kalıp, kalıp başına 120 karakter. */
export const MAX_MESSAGE_TEMPLATES = 10
export const MESSAGE_TEMPLATE_MAX = 120
/** Takım dışı kişi aramasında en çok sonuç (SHARE_SEARCH_MAX). */
export const SHARE_SEARCH_MAX = 20
/** Arama bu kadar karakterden önce gönderilmez; yazma bitince bu kadar beklenir. */
export const SEARCH_MIN_CHARS = 2
export const SEARCH_DEBOUNCE_MS = 300

/** Kaynak türleri ve gönderim türleri — sunucuyla aynı sıra (kalıcı). */
export const SHARE_SOURCES = Object.freeze(['PROBLEM', 'ITEM_NOTE', 'DAY_NOTE'])
export const SHARE_KINDS = Object.freeze(['SHARE', 'ASSIGN', 'RESOLVED', 'REPLY'])

/** Alıcı / kanal atlanma nedenleri (sunucu SHARE_SKIP_REASONS) — metni `or.share.reason.<KOD>`. */
export const SHARE_SKIP_REASONS = Object.freeze([
  'SELF', 'INACTIVE', 'NOT_FOUND', 'RECENTLY_NOTIFIED', 'DUPLICATE', 'NO_EMAIL', 'MAIL_UNAVAILABLE', 'PUSH_OFF',
  'OPTED_OUT', 'PREFERENCE', 'NO_USERNAME', 'MAINTENANCE', 'NOT_MEMBER', 'ROUTINE_DELETED', 'MODULE_HIDDEN',
  'ERROR',
])

/** Nedenin çeviri anahtarı (bilinmeyen kod → genel metin; ham kod basılmaz). */
export function reasonKey(code) {
  return SHARE_SKIP_REASONS.includes(code) ? `or.share.reason.${code}` : 'or.share.reason.unknown'
}

/** İstek gövdesi. `source` = `{ kind, problemId?, itemId?, day? }`; `ids` = opak kimlikler; boş mesaj gönderilmez. */
export function shareBody(source, ids, message) {
  const body = { source: source?.kind, user_ids: Array.isArray(ids) ? [...ids] : [] }
  if (source?.kind === 'PROBLEM') body.problem_id = source.problemId
  else if (source?.kind === 'ITEM_NOTE') body.item_id = source.itemId
  else if (source?.kind === 'DAY_NOTE') body.day = source.day
  const msg = typeof message === 'string' ? message.trim() : ''
  if (msg) body.message = msg
  return body
}

/** Kimlik listede mi (opak / sayısal fark yok sayılır). */
export function hasId(list, id) {
  return Array.isArray(list) && list.some((x) => sameUser(x, id))
}

/**
 * Seçimi değiştirir: seçiliyse çıkarır, değilse ekler. Sınır doluysa eklemez ve AYNI diziyi döndürür (çağıran "sınır
 * doldu" der). Kimliği olmayan (silinmiş) kişi seçilemez.
 */
export function toggleId(list, id, max = MAX_SHARE_RECIPIENTS) {
  const cur = Array.isArray(list) ? list : []
  if (id == null) return cur
  if (hasId(cur, id)) return cur.filter((x) => !sameUser(x, id))
  if (cur.length >= max) return cur
  return [...cur, id]
}

/** Birden çok kişiyi ekler (çiplerden): seçili olanlar atlanır, sınırı aşan eklenmez. `{ list, added, dropped }`. */
export function addIds(list, ids, max = MAX_SHARE_RECIPIENTS) {
  let out = Array.isArray(list) ? [...list] : []
  let added = 0
  let dropped = 0
  for (const id of ids || []) {
    if (id == null || hasId(out, id)) continue
    if (out.length >= max) { dropped += 1; continue }
    out = [...out, id]
    added += 1
  }
  return { list: out, added, dropped }
}

/** Seçim için kişi kimliği (silinmiş / pasif kişi seçilemez → null). */
export function pickableId(person) {
  if (!person || person.user_id == null) return null
  if (person.deleted === true || person.active === false) return null
  return person.user_id
}

/**
 * Sunucu yanıtı (`share`) → özet: `{ sent, skipped, rows }`. `rows` alıcı başına satır: ad, takım dışı mı, atlandıysa
 * neden, kanallar (`mail` / `push` = queued | skipped + neden). Okunamayan yanıt → null.
 */
export function shareSummary(data) {
  if (!data || typeof data !== 'object' || !Array.isArray(data.recipients)) return null
  const rows = data.recipients.map((r, i) => ({
    key: `${r?.user_id ?? 'x'}-${i}`,
    name: typeof r?.name === 'string' && r.name.trim() ? r.name : null,
    external: r?.external === true,
    skipped: typeof r?.skipped === 'string' && r.skipped ? r.skipped : null,
    mail: r?.mail === 'queued' ? 'queued' : 'skipped',
    mailReason: typeof r?.mail_reason === 'string' ? r.mail_reason : null,
    push: r?.push === 'queued' ? 'queued' : 'skipped',
    pushReason: typeof r?.push_reason === 'string' ? r.push_reason : null,
  }))
  const sent = Number.isFinite(Number(data.sent)) ? Number(data.sent) : rows.filter((r) => !r.skipped).length
  const skipped = Number.isFinite(Number(data.skipped)) ? Number(data.skipped) : rows.filter((r) => r.skipped).length
  return { sent, skipped, rows }
}

/** Eski sunucu (uç yok): 404 kodsuz / NOT_FOUND ya da 405. */
export function isOldServer(res) {
  if (!res || res.success) return false
  const status = res.status ?? res.errorInfo?.status
  if (status === 405) return true
  if (status !== 404) return false
  const code = codeOf(res)
  return code == null || code === 'NOT_FOUND'
}

/** Arama sorgusu gönderilmeli mi (en az 2 anlamlı karakter, en çok 100). */
export function searchable(q) {
  const s = typeof q === 'string' ? q.trim() : ''
  return s.length >= SEARCH_MIN_CHARS && s.length <= 100
}

/** Adresteki `or_share` (posta bağlantısının alıcı satırı kimliği) — yalnız rakam, 1–18 hane; yoksa null. */
export function shareFromUrl(search) {
  try {
    const raw = new URLSearchParams(search || '').get('or_share')
    return raw && /^\d{1,18}$/.test(raw) ? raw : null
  } catch {
    return null
  }
}

/**
 * Sorun kartının "Bildirilenler" satırları: `notified` listesinden (sunucu en eskiden yeniye, kişi başına en yeni satır).
 * Okunamayan / alan yok → null (satır çizilmez — eski sunucu).
 */
export function notifiedRows(problem) {
  const list = problem?.notified
  if (!Array.isArray(list)) return null
  return list.map((n, i) => ({
    key: `${n?.user_id ?? 'x'}-${i}`,
    name: typeof n?.name === 'string' && n.name.trim() ? n.name : null,
    external: n?.external === true,
    kind: n?.kind === 'ASSIGN' ? 'ASSIGN' : 'SHARE',
    seenAt: typeof n?.seen_at === 'string' && n.seen_at ? n.seen_at : null,
    at: typeof n?.at === 'string' ? n.at : null,
    isMe: n?.is_me === true,
  }))
}

/** Sorumlu nesnesi (yoksa null). Silinmiş kişi adıyla kalır ("silinmiş hesap"). */
export function assigneeOf(problem) {
  const a = problem?.assignee
  if (!a || typeof a !== 'object') return null
  return {
    userId: a.user_id ?? null,
    name: typeof a.name === 'string' && a.name.trim() ? a.name : null,
    active: a.active !== false,
    deleted: a.deleted === true,
    isMe: a.is_me === true,
  }
}

/**
 * Sorumlu atamasının 409 yanıtı (2026-12-03): sunucu, sorun güncellemesiyle AYNI sözleşmeyle TAM güncel sorunu (`current`)
 * döner — kart bütünüyle onunla değişir (yalnız sorumlu + sürüm alınsaydı kartın başka alanları eski kalıp sürüm ileri
 * taşınırdı). Yalnız aynı kimlikli, sürümü sayı olan tam sorun kabul edilir; yoksa (eski sunucu / bozuk gövde) `null` döner —
 * çağıran sürümü ileri TAŞIMAZ, sorunu yeniden okur.
 */
export function conflictProblem(problem, res) {
  if (!problem || !res || typeof res !== 'object') return null
  const cur = res.current
  if (!cur || typeof cur !== 'object' || Array.isArray(cur)) return null
  if (cur.id == null || String(cur.id) !== String(problem.id)) return null
  if (!Number.isInteger(cur.version)) return null
  return cur
}

/** "Bana atananlar" süzgeci: yalnız sorumlusu oturumdaki kişi olan sorunlar. */
export function assignedToMe(list) {
  return (Array.isArray(list) ? list : []).filter((p) => p?.assignee?.is_me === true)
}

/** Seçici çipleri: nöbetçi, yöneticiler, görevin ilgili kişileri — seçilebilir kimlikleriyle. Gönderenin kendisi çıkar. */
export function chipGroups(options) {
  if (!options || typeof options !== 'object') return []
  const out = []
  const oncall = options.oncall
  if (oncall && oncall.user_id != null && oncall.is_me !== true) {
    out.push({ key: 'oncall', ids: [oncall.user_id], people: [oncall] })
  }
  const managers = (Array.isArray(options.managers) ? options.managers : []).filter((m) => m?.user_id != null && m.is_me !== true)
  if (managers.length) out.push({ key: 'managers', ids: managers.map((m) => m.user_id), people: managers })
  const contacts = (Array.isArray(options.contacts) ? options.contacts : [])
    .filter((c) => pickableId(c) != null && c.is_me !== true)
  if (contacts.length) out.push({ key: 'contacts', ids: contacts.map((c) => c.user_id), people: contacts })
  return out
}

/** Seçili kimliklerin görünen bilgileri — bilinen kişiler havuzundan (üyeler + çipler + arama sonuçları). */
export function selectedPeople(ids, pool) {
  const byId = new Map()
  for (const p of pool || []) {
    if (p?.user_id == null) continue
    const k = String(p.user_id)
    if (!byId.has(k)) byId.set(k, p)
  }
  return (ids || []).map((id) => {
    const p = byId.get(String(id))
    return { id, name: p?.name || null, external: p?.external === true, teamName: p?.team_name || null }
  })
}

/** Sunucu UTC damgası → ms (bölgesiz damga UTC sayılır); okunamazsa null. */
function stampMs(iso) {
  if (typeof iso !== 'string' || !iso) return null
  const ms = Date.parse(/[zZ]$|[+-]\d\d:?\d\d$/.test(iso) ? iso : `${iso}Z`)
  return Number.isFinite(ms) ? ms : null
}

/** Sunucu UTC damgası → "24.11 09:42" (İstanbul; ProblemCard.stampOf ile aynı). Okunamazsa ''. */
export function stampText(iso) {
  const ms = stampMs(iso)
  if (ms == null) return ''
  const p = istanbulParts(ms)
  return `${shortDate(p.date)} ${p.hm}`
}

/** Yalnız saat ("10:42", İstanbul) — kart "gördü 10:42" satırı için. Okunamazsa ''. */
export function hourText(iso) {
  const ms = stampMs(iso)
  return ms == null ? '' : istanbulParts(ms).hm
}
