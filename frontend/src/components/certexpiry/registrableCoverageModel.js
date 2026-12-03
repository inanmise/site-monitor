import { errorInfoOf } from '../../utils/errorMessages.js'

/**
 * Kayıt alanı (registrar) kapsaması — saf model (2026-12-03, S1 madde 3). Kaynak `GET /api/inventory/registrable-coverage`:
 * `{ summary: { total, monitored, monitored_other, paused, unmonitored, nearest_unmonitored_days, nearest_unmonitored,
 * unknown_expiry, unresolvable_hosts }, items: [{ registrable, state, expiry, days, registrar, expiry_checked_at,
 * host_count, hosts[{id, domain, team_id}], teams[{id, name, role}], create_team_ids, create_team_locked_ids, can_create,
 * default_group, monitor? }], truncated }`.
 *
 * <p>Durumlar: `none` (hiç izleme yok), `paused` (yalnız duraklatılmış), `monitored_other` (başka takımın izlemesi — ad
 * verilmez), `monitored`. Bilinmeyen (okunamayan, eski sunucu) asla "her şey izleniyor" sayılmaz.
 */

export const STATES = ['none', 'paused', 'monitored_other', 'monitored']
export const UNCOVERED = new Set(['none', 'paused'])

/** Yeni izlemenin varsayılan etiketi (oluşturma ucu en az bir etiket ister). */
export const DEFAULT_TAGS = 'kayit-alani'

/** Toplu oluşturmanın üst sınırı (bir istekte değil — tek tek mevcut uçla; tarayıcı sekmesi uzun süre meşgul olmasın). */
export const BULK_MAX = 50

export const isUncovered = (item) => UNCOVERED.has(item?.state)

/**
 * Yanıt → `{ status, data }`. status ∈ ok | failed | unsupported (eski sürüm: 404 / 405) | forbidden (403).
 * Bilinmeyen başarısızlık "failed"dır — "izlenmeyen yok" DEĞİL.
 */
export function coverageResult(res) {
  if (res?.success && res.data && Array.isArray(res.data.items)) return { status: 'ok', data: res.data }
  const info = errorInfoOf(res) || {}
  const status = res?.status ?? info.status
  if (status === 404 || status === 405) return { status: 'unsupported', data: null }
  if (status === 403) return { status: 'forbidden', data: null }
  return { status: 'failed', data: null }
}

/** Kart özetinin tonu: izlenmeyen yoksa ok (yalnız bilinen ve en az bir kayıt alanı varken), en yakın ≤ 30 gün kritik. */
export function summaryTone(summary) {
  if (!summary || !Number.isFinite(summary.total)) return 'unknown'
  if (summary.total === 0) return 'empty'
  if (!summary.unmonitored) return 'ok'
  const d = summary.nearest_unmonitored_days
  if (Number.isFinite(d) && d <= 30) return 'bad'
  return 'warn'
}

/** Görünen liste: varsayılan yalnız izlenmeyenler (sunucu zaten önde sıralar). */
export function visibleItems(items, showAll) {
  const list = Array.isArray(items) ? items : []
  return showAll ? list : list.filter(isUncovered)
}

/**
 * Satırda "İzleme oluştur" önerilir mi: yalnız HİÇ izlemesi olmayan (`none`) ve sunucunun oluşturma takımı verdiği satır.
 * Duraklatılmış izlemesi olan satır oluşturulmaz (aynı takımda "zaten izleniyor" 400 ile düşerdi) — izleme açtırılır;
 * eski sunucu `paused` satırda da `can_create` gönderebilir, istemci yine önermez (S1 inceleme L8).
 */
export const canCreateItem = (item) => item?.state === 'none' && item?.can_create === true

/**
 * Takım bu satırda YALNIZ erişim paylaşımıyla mı yazılıyor (`create_team_locked_ids`): 7/24 ve bildirim yönlendirmesi
 * paylaşılmaz — oluşturma penceresi 7/24 sorusunu sormaz, gövde 7/24 açmaz. Alan yoksa (eski sunucu) false.
 */
export const lockedTeam = (item, teamId) =>
  teamId != null && Array.isArray(item?.create_team_locked_ids) && item.create_team_locked_ids.includes(teamId)

/**
 * `inventory.list` görüntüleme izni KESİN olarak yok mu (S1 inceleme L7): snapshot yüklü VE kaynağı taşıyor VE `view`
 * kapalı. Yüklenmemiş / kaynaksız snapshot (sağlayıcısız çizim, eski sunucu) → false — kart bugünkü gibi sorar.
 */
export function inventoryListDenied(perm) {
  if (!perm?.loaded) return false
  const p = perm.perms
  if (!p || typeof p !== 'object' || !Object.prototype.hasOwnProperty.call(p, 'inventory.list')) return false
  return !perm.canView('inventory.list')
}

/** Satırın önerilen oluşturma takımı (sunucu SY sıklık sırasında verir). */
export const defaultTeamOf = (item) => (Array.isArray(item?.create_team_ids) && item.create_team_ids.length ? item.create_team_ids[0] : null)

/** Takım adı (satırın takım listesinden); bilinmiyorsa null. */
export function teamNameOf(item, teamId) {
  const t = (item?.teams || []).find((x) => x?.id === teamId)
  return t?.name || null
}

/**
 * Oluşturma gövdesi — mevcut `POST /api/monitoring/domain` sözleşmesi (alan adı ucu kayıtlı alana indirger; grup ve en az
 * bir etiket zorunlu). `defaults` = `/monitoring/defaults` alan adı bloğu (yoksa sunucu varsayılanları).
 */
export function createBody(item, { teamId, groupName, tags, nocNotify = false, defaults = null } = {}) {
  const body = {
    name: item.registrable,
    domain: item.registrable,
    teamId,
    groupName: String(groupName || '').trim(),
    tags: String(tags || '').trim(),
  }
  if (nocNotify) body.nocNotify = true
  if (defaults) {
    if (Number.isFinite(defaults.intervalSeconds)) body.intervalSeconds = defaults.intervalSeconds
    if (Number.isFinite(defaults.warningDays)) body.warningDays = defaults.warningDays
    if (Number.isFinite(defaults.criticalDays)) body.criticalDays = defaults.criticalDays
    if (typeof defaults.thresholds === 'string' && defaults.thresholds.trim()) body.thresholdsCsv = defaults.thresholds.trim()
  }
  return body
}

/** Sunucu hata gövdesinden kısa, okunur metin (ham istisna metni değil — sunucu zaten Msg.t ile gönderir). */
export function failureText(res, fallback) {
  const msg = res?.error || res?.message
  return typeof msg === 'string' && msg.trim() ? msg.trim() : fallback
}
