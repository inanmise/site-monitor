import { LIMITS, topicOpenId } from '../techErrorModel.js'
import { fold } from '../../../utils/keywordFold.js'
import { autoDurationMinutes } from '../../../utils/incidentMeta.js'

/**
 * OLAY KAYDINDAN ANOMALİ KONUSU — saf model (2026-11-20, kullanıcı kararı: "olay kaydı rapora alınabilsin ve CANLI bağlı
 * kalsın; kullanıcı her alanı değiştirebilsin, değiştirdiği alan olayı izlemeyi bıraksın").
 *
 * <p>Sunucu sözleşmesi `olay-ice-alma-api.md`: alan grupları (`topic`, `description`, `date`, `time`, `errors`, `outage`,
 * `impact`), açıklama parçaları (`rca`, `impact`, `resolution`, `technical`), not kodları ve bağ durumları KALICI adlardır —
 * ekran metni her zaman `t()` ile (ham kod gösterilmez; bilinmeyen kod genel metne düşer).
 *
 * <p>React'e ve `api/client.js`'e bağlı değildir (birim testi doğrudan çağırır).
 */

/** Konunun olaydan beslenen alan grupları — sunucunun kanonik sırası (iğneli grupların gösterim sırası da budur). */
export const INCIDENT_GROUPS = Object.freeze(['topic', 'description', 'date', 'time', 'errors', 'outage', 'impact'])
/** Metin bölümleri — olayın markdown alanları (her biri kendi kalın başlığıyla yazılır; sunucunun yazma sırası). */
export const TEXT_PARTS = Object.freeze(['rca', 'impact', 'resolution', 'technical'])
/**
 * Olay bilgileri (2026-12-24, kullanıcı isteği: "açıklamaya alınacak bölümler genişletilebilir, kullanıcı duruma göre
 * seçer") — seçilenler açıklamanın başında "Olay bilgileri" listesi olarak yazılır. Sunucu `TechErrorIncidentLinks.FACT_PARTS`
 * ile aynı sıra (adlar KALICI; kapı Java'yı okur).
 */
export const FACT_PARTS = Object.freeze(['errors', 'customers', 'timeline', 'outage', 'classification', 'services', 'codes', 'types', 'sla'])
/** Açıklamaya alınabilecek bütün parçalar — sunucunun `PARTS` sırası (metin bölümleri, sonra olay bilgileri). */
export const DESCRIPTION_PARTS = Object.freeze([...TEXT_PARTS, ...FACT_PARTS])
/** Varsayılan parçalar: kök neden, iş etkisi, çözüm (teknik açıklama ve olay bilgileri isteğe bağlı). */
export const DEFAULT_PARTS = Object.freeze(['rca', 'impact', 'resolution'])
/** Son parça seçimi — kişisel depoda (çıkışta silinir; `personalStorage.PERSONAL_PREFIXES`). */
export const PARTS_STORAGE_KEY = 'sm.te.incParts'
/** Sunucunun içe alma / eşitleme not kodları (UI `te.inc.note.<kod>`). */
export const NOTE_CODES = Object.freeze([
  'topic_clipped', 'description_clipped', 'started_before_month', 'date_outside_month', 'time_unknown', 'outage_id_missing',
  'will_be_hidden', 'value_refused', 'image_skipped',
])
/** Kopyalanmayan görselin nedeni (UI `te.inc.imgSkip.<neden>`). */
export const IMAGE_SKIP_REASONS = Object.freeze(['format', 'too_large', 'total', 'unreadable'])
/** Bağ durumları: eşit, olay değişti (eşitlenecek), olay değişti ama rapor dondurulmuş, olay silindi, olay okunamıyor. */
export const LINK_STATES = Object.freeze(['ok', 'stale', 'frozen_stale', 'deleted', 'hidden'])

/** Bir istekte en çok kaç olay alınır (sunucu kuralı 1–10). */
export const MAX_IMPORT = 10
/** Arama gecikmesi (yazarken her tuşta istek gitmesin). */
export const SEARCH_DEBOUNCE_MS = 300
/** Arama metninin üst sınırı (sunucu `q` ≤ 200). */
export const SEARCH_MAX = 200
/** Aday listesi bu KAP genişliğinden itibaren tablo, altında kart. */
export const CANDIDATE_TABLE_MIN_PX = 640
/** Kapanmış ay seçeneği sayısı (ters yöndeki giriş: olay kaydından rapora). */
export const CLOSED_MONTH_COUNT = 24

const GROUP_LABEL_KEY = Object.freeze({
  topic: 'te.inc.grp.topic',
  description: 'te.inc.grp.description',
  date: 'te.inc.grp.date',
  time: 'te.inc.grp.time',
  // Anahtar adında "error" yok: hata iletisi kapısı (errorMessageQuality) adı "error" geçen anahtarı hata metni sayar
  errors: 'te.inc.grp.count',
  outage: 'te.inc.grp.outage',
  impact: 'te.inc.grp.impact',
})

const PART_LABEL_KEY = Object.freeze({
  rca: 'te.inc.part.rca',
  impact: 'te.inc.part.impact',
  resolution: 'te.inc.part.resolution',
  technical: 'te.inc.part.technical',
  // Anahtar adında "error" yok (errorMessageQuality kapısı): `errors` parçası "count" anahtarıyla
  errors: 'te.inc.part.count',
  customers: 'te.inc.part.customers',
  timeline: 'te.inc.part.timeline',
  outage: 'te.inc.part.outage',
  classification: 'te.inc.part.classification',
  services: 'te.inc.part.services',
  codes: 'te.inc.part.codes',
  types: 'te.inc.part.types',
  sla: 'te.inc.part.sla',
})

const PART_HINT_KEY = Object.freeze({
  errors: 'te.inc.partHint.count',
  customers: 'te.inc.partHint.customers',
  timeline: 'te.inc.partHint.timeline',
  outage: 'te.inc.partHint.outage',
  classification: 'te.inc.partHint.classification',
  services: 'te.inc.partHint.services',
  codes: 'te.inc.partHint.codes',
  types: 'te.inc.partHint.types',
  sla: 'te.inc.partHint.sla',
})

/** Olay bilgisi parçasının kısa açıklamasının i18n anahtarı (metin bölümleri ve bilinmeyen parça → null). */
export function partHintKey(part) {
  return PART_HINT_KEY[part] ?? null
}

/**
 * Kayıtlı son parça seçimi (yoksa / okunamazsa / bozuksa varsayılan). Boş seçim de geçerli bir seçimdir ("[]" saklanır).
 * `storage` test için verilebilir; yoksa `localStorage` (erişim hatası yutulur).
 */
export function loadStoredParts(key, storage) {
  try {
    const st = storage ?? (typeof localStorage === 'undefined' ? null : localStorage)
    const raw = st?.getItem(key)
    if (raw == null || raw.length > 1000) return [...DEFAULT_PARTS]
    const arr = JSON.parse(raw)
    if (!Array.isArray(arr)) return [...DEFAULT_PARTS]
    return orderParts(arr.filter((p) => typeof p === 'string'))
  } catch {
    return [...DEFAULT_PARTS]
  }
}

/** Parça seçimini kişisel depoya yazar (kanonik sıra; hata yutulur — tercih kaybolursa varsayılan döner). */
export function storeParts(key, parts, storage) {
  try {
    const st = storage ?? (typeof localStorage === 'undefined' ? null : localStorage)
    st?.setItem(key, JSON.stringify(orderParts([...parts])))
  } catch {
    // depo dolu / kapalı: tercih bu oturumda tutulmaz, içe alma etkilenmez
  }
}

/** Not kodunun i18n anahtarı; bilinmeyen kod (daha yeni sunucu) genel metne düşer — ham kod yazılmaz. */
export function noteKey(code) {
  return NOTE_CODES.includes(code) ? `te.inc.note.${code}` : 'te.inc.note.other'
}

/** Görsel atlama nedeninin i18n anahtarı (bilinmeyen → genel). */
export function imageSkipKey(reason) {
  return IMAGE_SKIP_REASONS.includes(reason) ? `te.inc.imgSkip.${reason}` : 'te.inc.imgSkip.other'
}

/** Alan grubunun i18n anahtarı (bilinmeyen grup → null; çağıran çizmez). */
export function groupLabelKey(group) {
  return GROUP_LABEL_KEY[group] || null
}

/** Açıklama parçasının i18n anahtarı. */
export function partLabelKey(part) {
  return PART_LABEL_KEY[part] || null
}

/** Dizi ya da virgüllü metin → kırpılmış, boşsuz, tekrarsız metin listesi (bozuk değer → boş liste). */
export function parseList(v) {
  const raw = Array.isArray(v) ? v : typeof v === 'string' ? v.split(',') : []
  const out = []
  for (const x of raw) {
    if (typeof x !== 'string') continue
    const s = x.trim()
    if (s && !out.includes(s)) out.push(s)
  }
  return out
}

/** Grup listesini kanonik sıraya dizer; bilinmeyen grupları atar. */
export function orderGroups(list) {
  const set = new Set(parseList(list))
  return INCIDENT_GROUPS.filter((g) => set.has(g))
}

/** Pozitif tam sayı kimlik (sayı ya da sayı metni) → sayı; değilse null. */
export function positiveId(v) {
  if (v === null || v === undefined || v === '' || typeof v === 'boolean') return null
  const n = Number(v)
  return Number.isInteger(n) && n > 0 ? n : null
}

/** Bağ anahtarı (bölüm + konu) — konu kimliği `:` içermez (techErrorModel.topicOpenId ile aynı biçim). */
export function linkKey(sectionId, issueId) {
  return topicOpenId(sectionId, issueId)
}

/**
 * Sunucunun bir `incident_links` satırını normalleştirir. Bölüm ya da konu kimliği yoksa null (çizilmez). Bilinmeyen durum
 * 'unknown' (UI "durum bilinmiyor" — "eşit" sayılmaz). `hidden` durumunda başlık / durum / tarih sunucu gönderse de atılır.
 */
export function normalizeLink(raw) {
  if (!raw || typeof raw !== 'object') return null
  const sectionId = typeof raw.section_id === 'string' && raw.section_id ? raw.section_id : null
  const issueId = typeof raw.issue_id === 'string' && raw.issue_id ? raw.issue_id : null
  if (!sectionId || !issueId) return null
  const state = LINK_STATES.includes(raw.state) ? raw.state : 'unknown'
  const hidden = state === 'hidden'
  const text = (v) => (typeof v === 'string' && v.trim() ? v : null)
  return {
    sectionId,
    issueId,
    incidentId: positiveId(raw.incident_id),
    state,
    title: hidden ? null : text(raw.title),
    status: hidden ? null : text(raw.status),
    occurredAt: hidden ? null : text(raw.occurred_at),
    pinned: orderGroups(raw.pinned),
    notes: parseList(raw.notes),
    syncedAt: text(raw.synced_at),
    incidentUpdatedAt: text(raw.incident_updated_at),
  }
}

const EMPTY_INDEX = Object.freeze({ known: 'absent', list: Object.freeze([]), byTopic: new Map(), bySection: new Map(), incidentIds: new Set() })

/**
 * Rapor ayrıntısındaki bağların dizini. `known`:
 * - 'ok'     — sunucu listeyi gönderdi (boş liste = bağ YOK, kesin);
 * - 'error'  — sunucu listeyi okuyamadı (`incident_links_error: true` ya da `null`) → bağlı konular "bilinmiyor";
 * - 'absent' — alan hiç yok (eski pod) → hiçbir şey iddia edilmez, içe alma düğmesi de çizilmez.
 *
 * `bySection`: bölüm kimliği → (konu kimliği → bağ). `incidentIds`: bu raporda bağlı olay kimlikleri.
 */
export function linksIndex(data) {
  if (!data || typeof data !== 'object') return EMPTY_INDEX
  if (data.incident_links_error === true) return { ...EMPTY_INDEX, known: 'error' }
  if (!('incident_links' in data)) return EMPTY_INDEX
  if (!Array.isArray(data.incident_links)) return { ...EMPTY_INDEX, known: 'error' }
  const list = []
  const byTopic = new Map()
  const bySection = new Map()
  const incidentIds = new Set()
  for (const raw of data.incident_links) {
    const l = normalizeLink(raw)
    if (!l) continue
    list.push(l)
    byTopic.set(linkKey(l.sectionId, l.issueId), l)
    if (!bySection.has(l.sectionId)) bySection.set(l.sectionId, new Map())
    bySection.get(l.sectionId).set(l.issueId, l)
    if (l.incidentId != null) incidentIds.add(l.incidentId)
  }
  return { known: 'ok', list, byTopic, bySection, incidentIds }
}

/** Eşitlenmeyi bekleyen (dondurulmamış raporda olayı değişmiş) bağ var mı? */
export function hasStaleLink(index) {
  return !!index?.list?.some((l) => l.state === 'stale')
}

/**
 * Rapor dondurulmuş mu (kendiliğinden değişmez; elle güncellemede kullanıcıya sorulur): gönderildi / kuyrukta / gönderiliyor
 * ya da onay bekliyor / onaylandı (eskimemiş). Sunucu kuralının aynası — karar yine sunucunun; bu yalnız onay sorusu içindir.
 */
export function reportFrozen(report) {
  if (!report) return false
  if (['sent', 'queued', 'sending'].includes(report.status)) return true
  const st = report.approval?.state
  return st === 'pending' || st === 'approved'
}

/** Bağ durumunun rozeti: i18n anahtarı + ton (`syncing`: düzenleyici şu an eşitliyor). */
export function linkStateMeta(state, { syncing = false } = {}) {
  switch (state) {
    case 'ok': return { key: 'te.inc.state.ok', tone: 'ok' }
    case 'stale': return syncing ? { key: 'te.inc.state.staleSyncing', tone: 'info' } : { key: 'te.inc.state.stale', tone: 'warn' }
    case 'frozen_stale': return { key: 'te.inc.state.frozenStale', tone: 'warn' }
    case 'deleted': return { key: 'te.inc.state.deleted', tone: 'danger' }
    case 'hidden': return { key: 'te.inc.state.hidden', tone: 'muted' }
    default: return { key: 'te.inc.state.unknown', tone: 'muted' }
  }
}

/** "Güncelle" düğmesi gösterilir mi (olay değişmiş ve yazılabilir bir durum). */
export function canRefreshLink(state) {
  return state === 'stale' || state === 'frozen_stale'
}

/**
 * Bağı yenileyen eylemler ("Güncelle", "Olaydaki değere dön", "Tüm alanları olaydan yeniden al") çizilir mi: sunucunun
 * yenileme ucu olay kaydını OKUR (`incidents.view` gerekir); silinmiş / erişilemeyen olaydan değer alınamaz (sunucu 404).
 */
export function canWriteFromIncident(state, { readOnly = false, canViewIncidents = false } = {}) {
  return !readOnly && canViewIncidents && state !== 'deleted' && state !== 'hidden'
}

/** "Olay kaydını aç" gösterilir mi (silinmiş / erişilemeyen olay açılmaz). */
export function canOpenLinkedIncident(state, incidentId) {
  return incidentId != null && state !== 'deleted' && state !== 'hidden'
}

// ── Aday listesi ─────────────────────────────────────────────────────────────

const CANDIDATE_STATUSES = new Set(['OPEN', 'INVESTIGATING', 'MITIGATED', 'RESOLVED'])

/** Sunucunun aday satırı → görünüm satırı (kimliksiz satır null). */
export function candidateRow(raw) {
  if (!raw || typeof raw !== 'object') return null
  const id = positiveId(raw.id)
  if (id == null) return null
  const num = (v) => (v === null || v === undefined || v === '' || !Number.isFinite(Number(v)) ? null : Number(v))
  return {
    id,
    title: typeof raw.title === 'string' ? raw.title : '',
    occurredAt: typeof raw.occurred_at === 'string' ? raw.occurred_at : null,
    resolvedAt: typeof raw.resolved_at === 'string' ? raw.resolved_at : null,
    status: CANDIDATE_STATUSES.has(raw.status) ? raw.status : (typeof raw.status === 'string' ? raw.status : null),
    severity: typeof raw.severity === 'string' ? raw.severity : null,
    channel: typeof raw.channel === 'string' ? raw.channel : null,
    techErrorCount: num(raw.tech_error_count),
    outageRelated: raw.outage_related === true ? true : raw.outage_related === false ? false : null,
    affectedCustomers: num(raw.affected_customers),
    imported: raw.imported === true,
    // Kanal süzgeci + ayrıntı (2026-12-25): yalnız olan değer (boş metin → null; bilinmeyen ASLA 0)
    service: text(raw.service),
    affectedServices: text(raw.affected_services),
    affectedApp: text(raw.affected_app),
    affectedSystems: text(raw.affected_systems),
    category: text(raw.category),
    errorCode: text(raw.error_code),
    functionCode: text(raw.function_code),
    channelCode: text(raw.channel_code),
    problemTypes: text(raw.problem_types),
    // Kesinti ID yalnız "kesinti kaynaklı = Evet" iken anlamlı (sunucu kuralı; eski yanıt göndermiyorsa null)
    outageId: raw.outage_related === true ? text(raw.outage_id) : null,
    detectedAt: text(raw.detected_at),
    durationMinutes: wholeMinutes(raw.duration_minutes),
    descriptionExcerpt: text(raw.description_excerpt),
    rcaExcerpt: text(raw.rca_excerpt),
  }
}

/** Boş olmayan metin (kırpılmış) ya da null. */
function text(v) {
  if (typeof v !== 'string') return null
  const s = v.trim()
  return s ? s : null
}

/** Negatif olmayan tam dakika ya da null (bozuk / negatif değer bilinmiyor sayılır — 0 YAZILMAZ). */
function wholeMinutes(v) {
  if (v === null || v === undefined || v === '') return null
  const n = Number(v)
  return Number.isFinite(n) && n >= 0 ? Math.floor(n) : null
}

/**
 * Adayın süresi (dakika): kayıtlı süre, yoksa oluş → çözülme farkı (tam dakika, aşağı yuvarlama — sunucunun kuralı);
 * süren olay ya da okunamayan zaman → null ("bilinmiyor", 0 değil).
 */
export function candidateDuration(row) {
  if (!row) return null
  if (row.durationMinutes != null) return row.durationMinutes
  return autoDurationMinutes(row.occurredAt, row.resolvedAt)
}

/** Satırın "Ayrıntılar" bölümünde gösterilecek bir değeri var mı (yoksa düğme çizilmez). */
export function hasCandidateDetails(row) {
  if (!row) return false
  return [row.category, row.errorCode, row.functionCode, row.channelCode, row.problemTypes, row.detectedAt, row.affectedApp,
    row.affectedSystems, row.descriptionExcerpt, row.rcaExcerpt].some((v) => v != null)
}

// ── Kanal süzgeci (2026-12-25, kullanıcı kararı: "raporun kanalı ön seçili") ──────────────────────────────────

/** Kanal seçimi kişisel depoda, RAPOR KANALI başına (`sm.te.incChan.<kanal kimliği>`; çıkışta silinir). */
export const CHANNEL_STORAGE_PREFIX = 'sm.te.incChan.'
/** Kanal süzgecinin sunucu sınırı (`TechErrorIncidentImportService.MAX_CHANNEL_PARAM`). */
export const CHANNEL_MAX = 200

/** Rapor kanalının depo anahtarı (kimlik yoksa null — seçim hatırlanmaz). */
export function channelStorageKey(channelId) {
  const id = positiveId(channelId)
  return id == null ? null : `${CHANNEL_STORAGE_PREFIX}${id}`
}

/**
 * Hatırlanan kanal seçimi: null = hiç seçilmedi (ön seçim kuralı uygulanır), '' = "Tüm kanallar" seçildi, metin = kanal adı.
 * Bozuk / aşırı uzun değer hiç seçilmemiş sayılır.
 */
export function loadStoredChannel(key, storage) {
  if (!key) return null
  try {
    const st = storage ?? (typeof localStorage === 'undefined' ? null : localStorage)
    const raw = st?.getItem(key)
    if (raw == null || raw.length > 1000) return null
    const v = JSON.parse(raw)
    if (typeof v !== 'string') return null
    const s = v.trim()
    return s.length > CHANNEL_MAX ? null : s
  } catch {
    return null
  }
}

/** Kanal seçimini yazar ('' = tüm kanallar); hata yutulur (tercih kaybolursa ön seçim kuralı döner). */
export function storeChannel(key, value, storage) {
  if (!key) return
  try {
    const st = storage ?? (typeof localStorage === 'undefined' ? null : localStorage)
    st?.setItem(key, JSON.stringify(String(value ?? '').trim().slice(0, CHANNEL_MAX)))
  } catch {
    // depo dolu / kapalı: seçim bu oturumda hatırlanmaz
  }
}

/** Kanal adı karşılaştırma anahtarı — sunucunun kuralı (kırp + Türkçe harf katlama, büyük/küçük duyarsız). */
export function channelKey(name) {
  return typeof name === 'string' ? fold(name.trim()) : ''
}

/** Olay kanalları listesinde (`channels`) adı eşleşen kayıt ya da null. */
export function matchChannel(channels, name) {
  const k = channelKey(name)
  if (!k || !Array.isArray(channels)) return null
  return channels.find((c) => channelKey(c.name) === k) || null
}

/**
 * Seçicinin seçenekleri: sunucunun kanal listesi; seçili kanal listede yoksa (önceki aydan süren anahtarı değişti, başka
 * kişinin kaydı silindi) sayısı 0 olarak SONA eklenir — seçili değer görünmez olmasın.
 */
export function channelOptions(channels, selected) {
  const list = Array.isArray(channels) ? channels : []
  const s = typeof selected === 'string' ? selected.trim() : ''
  if (!s || matchChannel(list, s)) return list
  return [...list, { name: s, count: 0 }]
}

/**
 * Açılıştaki kanal: hatırlanan seçim (`''` dahil), yoksa raporun kanal adı (ön seçim), yoksa tümü.
 * `source`: 'stored' | 'auto' | 'none'.
 */
export function initialChannelChoice(stored, channelName) {
  if (typeof stored === 'string') return { channel: stored, source: 'stored' }
  const name = typeof channelName === 'string' ? channelName.trim().slice(0, CHANNEL_MAX) : ''
  return name ? { channel: name, source: 'auto' } : { channel: '', source: 'none' }
}

/**
 * İLK işlenen yanıttan sonra kanal kararı (yalnız bir kez). Seçili kanalın bu kapsamda olay kaydı var mı:
 * <ol>
 *   <li>kanal listesinde (`channels`, arama ve kanal süzgecinden bağımsız) varsa → seçim kalır;</li>
 *   <li>liste kesik değilse (`channelsTruncated` false) ve yoksa → olay YOK;</li>
 *   <li>liste kesikse: aramasız ilk yanıtın `total`ı (kanal süzgeci uygulanmış) karar verir; arama yazılmışsa
 *   bilinemez → seçim kalır (boş liste "bu kanalda eşleşen yok" der).</li>
 * </ol>
 * Olay yoksa: hatırlanan seçim için raporun kanal eşleşmesine (`report_channel_match`) geçilir; o da yoksa tümüne düşülür ve
 * `note` = "bu kanalın olayı yok" söylenir (ön seçim ya da hatırlanan seçim düştüğünde). Eski sunucu (`channels` null)
 * süzgeci bilmez: seçim tümüne döner, not yok (süzgeç çizilmez).
 */
export function resolveChannel({ channel, source, channels, channelsTruncated = false, reportMatch, total, query = '' }) {
  const cur = typeof channel === 'string' ? channel.trim() : ''
  if (!Array.isArray(channels)) return { channel: '', note: false, changed: cur !== '' }
  if (!cur) return { channel: cur, note: false, changed: false }
  if (matchChannel(channels, cur)) return { channel: cur, note: false, changed: false }
  if (channelsTruncated) {
    const n = Number(total)
    const searched = typeof query === 'string' && query.trim() !== ''
    if (searched || !Number.isFinite(n) || n > 0) return { channel: cur, note: false, changed: false }
  }
  const match = typeof reportMatch === 'string' ? reportMatch.trim() : ''
  if (source === 'stored' && match && channelKey(match) !== channelKey(cur)) {
    return { channel: match, note: false, changed: true }
  }
  return { channel: '', note: source !== 'none', changed: true }
}

/** Sunucunun aradığı en çok olay kaydı (ayın ilk 2000'i; fazlası `truncated` ile söylenir — sunucu MAX_CANDIDATE_ROWS). */
export const CANDIDATE_SCAN_MAX = 2000

/**
 * Aday yanıtını ayrıştırır: `{ items, total, period, truncated, channels, channelsTruncated, reportChannelMatch }` ya da null (bozuk yanıt — çağıran "okunamadı" der, ASLA
 * "olay yok"). `truncated`: sunucu ayın yalnız ilk 2000 olay kaydında aradı (sonuç eksik olabilir — ekranda not).
 */
export function candidatesFrom(res) {
  const d = res?.data
  if (!res?.success || !d || typeof d !== 'object' || !Array.isArray(d.items)) return null
  const items = d.items.map(candidateRow).filter(Boolean)
  const total = Number.isFinite(Number(d.total)) ? Number(d.total) : items.length
  const p = d.period
  const period = p && Number.isInteger(Number(p.year)) && Number(p.month) >= 1 && Number(p.month) <= 12
    ? { year: Number(p.year), month: Number(p.month) } : null
  // Kanal listesi (2026-12-25): yoksa (eski sunucu) null → süzgeç çizilmez; ad boş satır düşer, sayı bilinmiyorsa null
  const channels = Array.isArray(d.channels)
    ? d.channels.filter((c) => c && typeof c.name === 'string' && c.name.trim())
      .map((c) => ({ name: c.name.trim(), count: Number.isFinite(Number(c.count)) && Number(c.count) >= 0 ? Number(c.count) : null }))
    : null
  return {
    items, total, period, truncated: d.truncated === true,
    channels,
    channelsTruncated: d.channels_truncated === true,
    reportChannelMatch: text(d.report_channel_match),
  }
}

/** Bölümde kalan konu yeri (30 tavanı) ile bir istekteki üst sınırın küçüğü (≥ 0). */
export function importCapacity(sectionCount) {
  const used = Number.isFinite(Number(sectionCount)) ? Number(sectionCount) : 0
  return Math.max(0, Math.min(MAX_IMPORT, LIMITS.issues - used))
}

/**
 * Satır seçilebilir mi: zaten bu raporda → 'imported'; seçili satır her zaman bırakılabilir (null); seçim istek üst sınırına
 * ulaştı → 'max'; bölümde yer kalmadı → 'capacity'; aksi null.
 */
export function selectionBlock(row, selected, { max = MAX_IMPORT, capacity = null } = {}) {
  if (!row) return 'imported'
  if (row.imported) return 'imported'
  if (selected?.has?.(row.id)) return null
  const n = selected?.size || 0
  if (capacity != null && n >= capacity) return capacity < max ? 'capacity' : 'max'
  if (n >= max) return 'max'
  return null
}

/** Seçim kümesinde aç / kapat (yeni Set döner — React durumu). */
export function toggleId(selected, id) {
  const next = new Set(selected)
  if (next.has(id)) next.delete(id)
  else next.add(id)
  return next
}

/** Parça seçimi kanonik sırada (bilinmeyenler atılır). */
export function orderParts(parts) {
  const set = new Set(parseList(parts))
  return DESCRIPTION_PARTS.filter((p) => set.has(p))
}

// ── Yanıt sınıflandırma ───────────────────────────────────────────────────────

const NETWORK_CODES = new Set(['REQUEST_TIMEOUT', 'NETWORK_ERROR', 'OFFLINE', 'TIMEOUT', 'GATEWAY_TIMEOUT', 'NO_RESPONSE'])

/** Ağ / zaman aşımı / araya giren ağ geçidi (sonucu bilinmeyen) yanıtı mı? */
export function isNetworkish(res) {
  if (res == null || typeof res !== 'object') return true
  const st = Number(res.status ?? res.errorInfo?.status)
  if ([0, 502, 503, 504].includes(st)) return true
  return NETWORK_CODES.has(String(res.code ?? res.errorInfo?.code ?? ''))
}

/**
 * 404'ün sunucu KODLARI (sözleşme): olay ya da bağ GERÇEKTEN yok / görülemiyor — eski pod DEĞİL. Kodsuz 404 eski pod'dur;
 * genel `NOT_FOUND` ise iki şeyden biri olabilir (raporun kendisi yok ya da bu sürüm ucu tanımıyor — SPA 404'ü de bu kodu
 * verir), o yüzden ikisini birlikte söyler ('missing').
 */
const GONE_CODES = Object.freeze({ INCIDENT_NOT_FOUND: 'incident_gone', INCIDENT_LINK_NOT_FOUND: 'link_gone' })

const resStatus = (res) => Number(res?.status ?? res?.errorInfo?.status)
const resCode = (res) => {
  const c = res?.code ?? res?.errorInfo?.code
  return typeof c === 'string' && c ? c : null
}

/**
 * OKUMA hatasının türü (aday listesi, kullanım listesi, rapor / kanal okumaları):
 * - 'unsupported' — 405 / 501 ya da KODSUZ 404 (bu sürüm ucu tanımıyor);
 * - 'incident_gone' / 'link_gone' — 404 + `INCIDENT_NOT_FOUND` / `INCIDENT_LINK_NOT_FOUND` (kayıt yok ya da görülemiyor);
 * - 'missing' — 404 + başka kod (`NOT_FOUND`: rapor yok YA DA eski sürüm — ayrılamaz);
 * - 'forbidden' (403), 'invalid' (400 — sunucunun alan metni), 'network', 'error'.
 */
export function readFailureKind(res) {
  if (res == null || typeof res !== 'object') return 'network'
  const st = resStatus(res)
  const code = resCode(res)
  if (st === 405 || st === 501) return 'unsupported'
  if (st === 404) {
    if (code && GONE_CODES[code]) return GONE_CODES[code]
    return code ? 'missing' : 'unsupported'
  }
  if (st === 403) return 'forbidden'
  if (st === 400) return 'invalid'
  if (isNetworkish(res)) return 'network'
  return 'error'
}

/** Sunucu bekleme süresi söylemezse (429 IMPORT_BUSY) önerilen bekleme — sunucunun RETRY_AFTER_SECONDS'ı. */
const BUSY_RETRY_DEFAULT_S = 5

/** Sunucu kodu → hata türü (yazma ve önizleme yanıtları — önizleme de içe almanın doğrulamasını koşar). */
const CODE_KINDS = Object.freeze({
  CONCURRENT_MODIFICATION: 'conflict',
  INCIDENT_ALREADY_IMPORTED: 'already',
  SECTION_FULL: 'full',
  INCIDENT_NOT_FOUND: 'incident_gone',
  INCIDENT_OTHER_TEAM: 'other_team',
  REPORT_TOO_LARGE: 'too_large',
  INCIDENT_LINK_NOT_FOUND: 'link_gone',
  // 429: görselli içe alma kişi başına tek / pod başına sınırlı (TechErrorIncidentImportGate) — biraz sonra yeniden denenir
  IMPORT_BUSY: 'busy',
})

/** `VALIDATION_FAILED` alanı → hata türü (sözleşmenin alanları). */
const FIELD_KINDS = Object.freeze({
  section_id: 'section',
  incident_ids: 'selection',
  parts: 'parts',
  images: 'images_option',
  version: 'version',
  unpin: 'unpin',
  q: 'query',
  incident_id: 'incident_id',
})

/**
 * Her hata türünün kullanıcı cümlesi (TR + EN — ham kod ASLA gösterilmez). `unsure` / `error` için çağıranın kendi metni
 * kullanılır (işleme göre: içe alma / güncelleme / bağ koparma).
 */
export const FAILURE_KEYS = Object.freeze({
  conflict: 'te.inc.err.conflict',
  already: 'te.inc.err.already',
  full: 'te.inc.err.sectionFull',
  incident_gone: 'te.inc.err.incidentGone',
  other_team: 'te.inc.err.otherTeam',
  too_large: 'te.inc.err.tooLarge',
  link_gone: 'te.inc.err.linkGone',
  busy: 'te.inc.err.busy',
  section: 'te.inc.err.section',
  selection: 'te.inc.err.selection',
  parts: 'te.inc.err.parts',
  images_option: 'te.inc.err.imagesOption',
  version: 'te.inc.err.version',
  unpin: 'te.inc.err.unpin',
  query: 'te.inc.err.query',
  incident_id: 'te.inc.err.incidentId',
  forbidden: 'te.inc.err.forbidden',
  unsupported: 'te.inc.unsupported',
  missing: 'te.inc.err.missing',
})

/**
 * Yazma / önizleme hatasının türü. Sıra: sunucu kodu → `VALIDATION_FAILED` alanı → durum. Dönüş `{ kind, code, field,
 * incidentId, key }`; `key` = `FAILURE_KEYS[kind]` (yoksa null — çağıran kendi genel metnini yazar).
 * - 'already' → `incidentId` (sunucu gönderdiyse; eşzamanlı yarışta gelmez);
 * - 'unsure' → sonuç bilinmiyor (ağ / zaman aşımı / araya giren geçit) — çağıran raporu yeniden okur, körlemesine denemez.
 */
export function importFailure(res) {
  const code = resCode(res)
  const field = typeof res?.field === 'string' ? res.field : null
  const st = resStatus(res)
  let kind
  if (code && CODE_KINDS[code]) kind = CODE_KINDS[code]
  else if (code === 'VALIDATION_FAILED' && field && FIELD_KINDS[field]) kind = FIELD_KINDS[field]
  else if (st === 405 || st === 501 || (st === 404 && !code)) kind = 'unsupported'
  else if (st === 404) kind = 'missing'
  else if (st === 403) kind = 'forbidden'
  else if (isNetworkish(res)) kind = 'unsure'
  else kind = 'error'
  const out = { kind, code, field, key: FAILURE_KEYS[kind] || null }
  if (kind === 'already') out.incidentId = positiveId(res?.incident_id)
  if (kind === 'busy') {
    const wait = Number(res?.retry_after_seconds)
    out.retryAfter = Number.isFinite(wait) && wait > 0 ? Math.min(Math.ceil(wait), 600) : BUSY_RETRY_DEFAULT_S
  }
  return out
}

/**
 * Hatanın kullanıcı cümlesi `{ key, params }` ya da null (tür kendi cümlesini taşımıyor — çağıran sunucunun metnini ya da
 * işleme göre kendi genel metnini yazar). 'already': olay numarası biliniyorsa onu söyler, bilinmiyorsa (eşzamanlı yarış)
 * "seçilenlerden biri".
 */
export function failureMessage(f) {
  if (!f) return null
  if (f.kind === 'already') {
    return f.incidentId != null ? { key: 'te.inc.err.already', params: [f.incidentId] } : { key: 'te.inc.err.alreadyRace', params: [] }
  }
  if (f.kind === 'busy') return { key: 'te.inc.err.busy', params: [f.retryAfter ?? BUSY_RETRY_DEFAULT_S] }
  return f.key ? { key: f.key, params: [] } : null
}

/** Hata türü kullanıcıya YENİDEN DENE önerir mi (aynı istek yeniden denenince düzelebilir: ağ / beklenmedik sunucu hatası). */
export function failureRetryable(kind) {
  return kind === 'unsure' || kind === 'error' || kind === 'network' || kind === 'busy'
}

/** Hata türü "bu sürümde yok" mu (nötr ton, yeniden dene yok). */
export function failureUnsupported(kind) {
  return kind === 'unsupported'
}

// ── Önizleme ──────────────────────────────────────────────────────────────────

/**
 * Önizleme yanıtının görsel özeti → `{ copy, skipped: [reason], skippedIds: [image_id|null], allowed, remaining }`.
 * - `copy` — kopyalanacak görsel sayısı (sunucunun TAHMİNİ: tür + boyuttan; içe alma piksel sınırını da denetler);
 * - `allowed: false` — görsel istendi ama bölüm konu görseline izin vermiyor (sunucu yalnız o durumda gönderir);
 * - `remaining` — konunun iki görsel yeri dolduktan sonra alınmayan görsel sayısı (yoksa 0).
 */
export function proposalImages(raw) {
  const imgs = raw && typeof raw === 'object' ? raw : {}
  const copy = Number.isFinite(Number(imgs.copy)) ? Math.max(0, Math.trunc(Number(imgs.copy))) : 0
  const skipped = []
  const skippedIds = []
  for (const s of Array.isArray(imgs.skipped) ? imgs.skipped : []) {
    const reason = s && typeof s === 'object' ? s.reason : s
    if (typeof reason !== 'string' || !reason) continue
    skipped.push(reason)
    skippedIds.push(s && typeof s === 'object' ? positiveId(s.image_id) : null)
  }
  const rem = Number(imgs.remaining)
  return {
    copy,
    skipped,
    skippedIds,
    allowed: imgs.allowed !== false,
    remaining: Number.isFinite(rem) && rem > 0 ? Math.trunc(rem) : 0,
  }
}

/**
 * Önizleme yanıtı → `[{ incidentId, title, fields, description, notes, hidden, images }]` ya da null (bozuk yanıt).
 * `images` = {@link proposalImages}.
 */
export function proposalsFrom(res) {
  const list = res?.data?.proposals
  if (!res?.success || !Array.isArray(list)) return null
  return list.map((p) => {
    if (!p || typeof p !== 'object') return null
    const f = p.fields && typeof p.fields === 'object' ? p.fields : {}
    return {
      incidentId: positiveId(p.incident_id),
      title: typeof p.title === 'string' ? p.title : '',
      fields: f,
      description: typeof p.description_preview === 'string' ? p.description_preview : '',
      notes: parseList(p.notes),
      hidden: p.hidden === true,
      images: proposalImages(p.images),
    }
  }).filter((p) => p && p.incidentId != null)
}

const filled = (v) => v !== null && v !== undefined && !(typeof v === 'string' && v.trim() === '')

/**
 * Bir önerinin satırları: hangi grup DOLACAK, hangisi BOŞ kalacak. Her satır `{ group, filled, value }`; değeri metne
 * dönüştürmek bileşenin işi (dil). `time` yalnız iki saat varken dolu; `outage` / `impact` cevapsızsa (null) boş.
 */
export function proposalRows(p) {
  const f = p?.fields || {}
  return [
    { group: 'topic', filled: filled(f.topic), value: f.topic ?? null },
    { group: 'date', filled: filled(f.date), value: f.date ?? null },
    { group: 'time', filled: filled(f.start) && filled(f.end), value: { start: f.start ?? null, end: f.end ?? null, nextDay: f.end_next_day === true } },
    { group: 'errors', filled: filled(f.errors) && Number.isFinite(Number(f.errors)), value: filled(f.errors) ? Number(f.errors) : null },
    { group: 'outage', filled: f.outage === true || f.outage === false, value: { outage: f.outage === true ? true : f.outage === false ? false : null, id: filled(f.outage_id) ? String(f.outage_id) : null } },
    { group: 'impact', filled: f.impact === true || f.impact === false || filled(f.customers),
      value: { impact: f.impact === true ? true : f.impact === false ? false : null, customers: filled(f.customers) && Number.isFinite(Number(f.customers)) ? Number(f.customers) : null } },
    { group: 'description', filled: filled(p?.description), value: p?.description || null },
  ]
}

// ── Zaman (İstanbul, sabit UTC+3) ──────────────────────────────────────────────

const ISTANBUL_OFFSET_MS = 3 * 60 * 60 * 1000

/**
 * Olay zaman damgası (UTC, bölgesiz `yyyy-MM-ddTHH:mm:ss` metni; bölgeli de olabilir) → epoch ms ya da null. Bölgesiz metin
 * UTC sayılır (tarayıcının yerel saati DEĞİL).
 */
export function parseUtcText(text) {
  if (typeof text !== 'string' || !text.trim()) return null
  const s = text.trim()
  const zoned = /(?:Z|[+-]\d{2}:?\d{2})$/i.test(s)
  const ms = Date.parse(zoned ? s : `${s.slice(0, 19)}Z`)
  return Number.isFinite(ms) ? ms : null
}

/** Epoch ms → İstanbul `{ year, month }`. */
export function istanbulYearMonthOf(ms) {
  const d = new Date(ms + ISTANBUL_OFFSET_MS)
  return { year: d.getUTCFullYear(), month: d.getUTCMonth() + 1 }
}

/** Olay zaman damgasının İstanbul ayı (okunamazsa null). */
export function incidentYearMonth(text) {
  const ms = parseUtcText(text)
  return ms == null ? null : istanbulYearMonthOf(ms)
}

/** `{year, month}` → 'YYYY-MM' (seçici değeri). */
export function monthValue(p) {
  return p?.year && p?.month ? `${p.year}-${String(p.month).padStart(2, '0')}` : ''
}

/** 'YYYY-MM' → `{year, month}` (geçersiz → null). */
export function parseMonthValue(v) {
  const m = /^(\d{4})-(\d{2})$/.exec(String(v || ''))
  if (!m) return null
  const month = Number(m[2])
  return month >= 1 && month <= 12 ? { year: Number(m[1]), month } : null
}

/** Ay karşılaştırması (a < b → negatif). */
export function compareMonths(a, b) {
  return (a.year - b.year) * 12 + (a.month - b.month)
}

/** Şimdiden önceki KAPANMIŞ İstanbul ayları, yeniden eskiye (`count` adet; içinde bulunulan ay dahil değil). */
export function closedMonths(nowMs, count = CLOSED_MONTH_COUNT) {
  const cur = istanbulYearMonthOf(nowMs)
  const out = []
  let y = cur.year
  let m = cur.month
  for (let i = 0; i < count; i++) {
    m -= 1
    if (m === 0) { m = 12; y -= 1 }
    out.push({ year: y, month: m })
  }
  return out
}

/**
 * Ters girişte (olay kaydından rapora) varsayılan ay: olay BİTTİYSE (çözülme zamanı var) olayın BAŞLADIĞI ay — yalnız o ay
 * kapanmışsa (içinde bulunulan ayın raporu hazırlanmaz). Aksi null (kullanıcı seçer).
 */
export function incidentDefaultMonth(incident, nowMs) {
  if (!incident || !parseUtcText(incident.resolved_at)) return null
  const ym = incidentYearMonth(incident.occurred_at)
  if (!ym) return null
  return compareMonths(ym, istanbulYearMonthOf(nowMs)) < 0 ? ym : null
}

/** Olay zaman damgası → İstanbul "gg.aa.yyyy SS:dd" (okunamazsa null). */
export function incidentTimeLabel(text, lang) {
  const ms = parseUtcText(text)
  if (ms == null) return null
  try {
    return new Intl.DateTimeFormat(lang === 'en' ? 'en-GB' : 'tr-TR', {
      day: '2-digit', month: '2-digit', year: 'numeric', hour: '2-digit', minute: '2-digit', timeZone: 'Europe/Istanbul',
    }).format(new Date(ms))
  } catch {
    return null
  }
}

// ── Ters giriş: olay kaydından rapora ─────────────────────────────────────────

/** Rapor oluşturulabilen kanal mı (yazma izni + etkin). */
export function canReportOn(ch) {
  if (!ch || ch.active === false) return false
  return ch.can_report != null ? !!ch.can_report : !!ch.can_edit
}

/**
 * Olayın alınabileceği kanallar: rapor yazılabilen etkin kanallardan YALNIZ olayın takımınkiler (sunucu adayları kanalın
 * takımındaki olaylarla sınırlar). Takımı olmayan olay hiçbir kanala alınamaz (sunucu her zaman INCIDENT_OTHER_TEAM der —
 * inceleme 2026-11-20: eskiden her takımın kanalı listeleniyor, yeni rapor boşuna oluşturulup sonra reddediliyordu) → [].
 * Ad sırası Türkçe harmanlamayla.
 */
export function reportableChannels(channels, teamId) {
  const team = positiveId(teamId)
  if (team == null) return []
  const list = (Array.isArray(channels) ? channels : []).filter(canReportOn)
    .filter((ch) => positiveId(ch.team_id) === team)
  const coll = new Intl.Collator('tr', { sensitivity: 'base', numeric: true })
  return list.slice().sort((a, b) => coll.compare(String(a.name || ''), String(b.name || '')) || (a.id - b.id))
}

/** Rapor listesinde o ayın raporu (yoksa null). */
export function reportOfMonth(reports, ym) {
  if (!ym) return null
  return (Array.isArray(reports) ? reports : []).find((r) => Number(r?.year) === ym.year && Number(r?.month) === ym.month) || null
}

/** Şablonun anomali (issues) bölümleri `{ id, title }` (başlık ham — çağıran yer tutucuları çözer). */
export function issueSections(template) {
  return (template?.sections || []).filter((s) => s && s.kind === 'issues' && typeof s.id === 'string')
    .map((s) => ({ id: s.id, title: s.title || '' }))
}

/** Rapora gitmenin parametreleri (`?tab=channelreports&te_view=report&te_ch=…&te_rep=…`). */
export function reportParams(reportId, channelId) {
  const out = { te_view: 'report', te_rep: String(reportId) }
  if (channelId != null) out.te_ch = String(channelId)
  return out
}

/** Olay kaydına gitmenin parametreleri (`?tab=incident-history&incident=…`). */
export function incidentParams(incidentId) {
  return { incident: String(incidentId) }
}

const USAGE_STATES = new Set(LINK_STATES)

/** Kullanım yanıtı → satırlar ya da null (okunamadı — "kullanılmıyor" denmez). */
export function usageRows(res) {
  const items = res?.data?.items
  if (!res?.success || !Array.isArray(items)) return null
  return items.map((r) => {
    if (!r || typeof r !== 'object') return null
    const reportId = positiveId(r.report_id)
    if (reportId == null) return null
    return {
      reportId,
      channelId: positiveId(r.channel_id),
      channelName: typeof r.channel_name === 'string' ? r.channel_name : '',
      teamName: typeof r.team_name === 'string' ? r.team_name : '',
      year: Number(r.year) || null,
      month: Number(r.month) || null,
      status: typeof r.status === 'string' ? r.status : null,
      topic: typeof r.topic === 'string' ? r.topic : '',
      state: USAGE_STATES.has(r.state) ? r.state : 'unknown',
    }
  }).filter(Boolean)
}
