/**
 * Haftalık rapor YETKİ / GÖRÜNÜRLÜK kuralları (2026-11-26, paket 1: P1 onay yetkisi, P3 geri çekme, P4 iade sonrası
 * düzeltme süresi). Saf modül — React yok.
 *
 * İLKE: sunucu bir bayrak (`can_approve`, `can_edit`, `can_delete`, `can_withdraw`) gönderiyorsa O kazanır; alan yoksa
 * (eski pod) bugünkü istemci kuralı uygulanır. Bilinmeyen değer asla "izin var" anlamına gelmez — yalnız bugünkü kural.
 *
 * `ctx` = { isAdmin (GLOBAL yönetici), isAudit, isTeamAdmin, teamId (oturumun birincil takımı), rejectedEditDays }.
 * `rejectedEditDays`: iade anından sonra kaç gün düzenlenebileceği (sunucu ayarı
 * `site.monitor.weekly-report.rejected-edit-days`). İstemci bu sayıyı yalnız sunucudan öğrendiğinde (`rejected_edit_days`)
 * kullanır; bilinmiyorsa 0 = bugünkü kural (yalnız hafta penceresi) — eski pod uzatmayı uygulamaz, düğme boşa çıkmasın.
 *
 * Sunucu kuralı (haftalik-sapmalar.md, P4): takım düzenleme kuralı = hafta penceresi (içinde bulunulan + önceki ISO hafta)
 * VEYA `rejected_at` + N × 24 saat geçmemiş — ilk kayıt REJECTED'ı DRAFT'a çevirdiği için kural DURUMA değil `rejected_at`'e
 * bakar (durum şartı ayrı: DRAFT | REJECTED). Silme süreye girmez. Geri çekme (P3) aynı zaman kuralını kullanır.
 */
import { isEditableWeek } from '../../utils/isoWeek'

export const DAY_MS = 86400000
/** Sunucu ayarının üst sınırı (WeeklyReportService ile aynı: 0–60). */
export const REJECTED_EDIT_DAYS_MAX = 60

/** Satırdaki sunucu bayrağı: boolean ise o, değilse null (bilinmiyor). */
export function serverFlag(row, key) {
  const v = row?.[key]
  return typeof v === 'boolean' ? v : null
}

/** Sunucu zamanı (saat dilimi eksiz UTC ya da ISO) → ms; okunamazsa NaN. */
export function serverMs(iso) {
  if (!iso || typeof iso !== 'string' || iso.length > 40) return NaN
  const s = /(?:[zZ]|[+-]\d\d:\d\d)$/.test(iso) ? iso : iso + 'Z'
  return Date.parse(s)
}

/** Geçerli gün sayısı (0–60 tamsayı) ya da 0. */
export function normaliseEditDays(v) {
  const n = Number(v)
  if (!Number.isInteger(n) || n <= 0) return 0
  return Math.min(REJECTED_EDIT_DAYS_MAX, n)
}

/**
 * İade süresinin bittiği an (ms), DURUMA bakmadan: sunucu `edit_until` ALANINI gönderdiyse YALNIZ o (null = süre işlemiyor —
 * sunucu ayarı / saati kazanır; detay yanıtı, yeni pod), alan hiç yoksa (liste satırı, eski pod) `rejected_at` + gün.
 */
function rejectedUntilMs(row, days) {
  if (!row) return null
  if (Object.prototype.hasOwnProperty.call(row, 'edit_until')) {
    const server = serverMs(row.edit_until)
    return Number.isFinite(server) ? server : null
  }
  const d = normaliseEditDays(days)
  if (!d) return null
  const at = serverMs(row.rejected_at)
  if (!Number.isFinite(at)) return null
  return at + d * DAY_MS
}

/**
 * Düzenlenebilir rapor (DRAFT | REJECTED) için iade sonrası düzeltme süresinin bittiği an (ms) — rapor iade edilmemişse,
 * `rejected_at` okunamıyorsa ya da gün sayısı 0 / bilinmiyorsa null. Süre düz 24 saatler (İstanbul gün sınırı yok).
 */
export function rejectedEditUntil(row, days) {
  if (!row || (row.status !== 'DRAFT' && row.status !== 'REJECTED')) return null
  return rejectedUntilMs(row, days)
}

/** İade sonrası düzeltme süresi hâlâ açık mı? (DRAFT | REJECTED) */
export function withinRejectedEdit(row, days, now = Date.now()) {
  const until = rejectedEditUntil(row, days)
  return until != null && now <= until
}

/** Zaman kuralı (durumdan bağımsız): hafta penceresi ∨ iade süresi. */
function inTimeWindow(row, ctx, now) {
  if (isEditableWeek(row)) return true
  const until = rejectedUntilMs(row, ctx?.rejectedEditDays)
  return until != null && now <= until
}

/** Bugünkü (P4 öncesi) istemci kuralı: global yönetici her şey; diğerleri kendi takımının DRAFT/REJECTED'ı, pencere içinde. */
function legacyCanModify(row, ctx) {
  if (!row) return false
  if (ctx?.isAdmin) return true
  if (ctx?.isAudit) return false
  return row.team_id === ctx?.teamId
    && (row.status === 'DRAFT' || row.status === 'REJECTED')
    && isEditableWeek(row)
}

/**
 * Düzenleme yetkisi (kilit HARİÇ): sunucu `can_edit` gönderiyorsa o; yoksa bugünkü kural ∨ (DRAFT|REJECTED ∧ kendi takımı
 * ∧ iade süresi açık). AUDIT asla düzenlemez (sunucu da false gönderir).
 */
export function canModifyReport(row, ctx, now = Date.now()) {
  if (!row) return false
  if (ctx?.isAudit) return false
  const flag = serverFlag(row, 'can_edit')
  if (flag != null) return flag
  if (legacyCanModify(row, ctx)) return true
  return !ctx?.isAdmin && row.team_id === ctx?.teamId && withinRejectedEdit(row, ctx?.rejectedEditDays, now)
}

/**
 * Bu rapor YALNIZ iade süresi sayesinde mi düzenlenebilir? (hafta penceresi kapanmış, süre açık) — "düzeltme süresi"
 * bandı için. Global yönetici için hiç (onun her hafta açık).
 */
export function editableByRejectedWindow(row, ctx, now = Date.now()) {
  if (!row || ctx?.isAdmin || ctx?.isAudit || isEditableWeek(row)) return false
  if (!canModifyReport(row, ctx, now)) return false
  return withinRejectedEdit(row, ctx?.rejectedEditDays, now)
}

/**
 * Silme yetkisi: sunucu `can_delete` gönderiyorsa o; yoksa (global yönetici ∨ TEAM_ADMIN) ∧ BUGÜNKÜ düzenleme kuralı.
 * İade süresi uzatması silmeyi AÇMAZ (sunucu kuralı: silme yalnız hafta penceresi).
 */
export function canDeleteReport(row, ctx) {
  if (!row) return false
  const flag = serverFlag(row, 'can_delete')
  if (flag != null) return flag
  return !!(ctx?.isAdmin || ctx?.isTeamAdmin) && legacyCanModify(row, ctx)
}

/**
 * Onay / iade / tekrar gönder DÜĞMELERİ (P1): sunucu `can_approve` gönderiyorsa o; yoksa bugünkü kural (AUDIT değilse
 * görünür, sunucu doğrular). Durum koşulu çağıranda (PENDING için onay, APPROVED için tekrar gönder).
 */
export function canApproveReport(row, ctx) {
  if (!row || ctx?.isAudit) return false
  const flag = serverFlag(row, 'can_approve')
  if (flag != null) return flag
  return true
}

/**
 * "Onayımı bekleyenler" kuyruğu (P1): yalnız PENDING_APPROVAL; sunucu `can_approve` gönderiyorsa o, yoksa bugünkü kural
 * (global yönetici → hepsi; diğerleri kendi takımı).
 */
export function inApprovalQueue(row, ctx) {
  if (!row || ctx?.isAudit || row.status !== 'PENDING_APPROVAL') return false
  const flag = serverFlag(row, 'can_approve')
  if (flag != null) return flag
  return !!ctx?.isAdmin || row.team_id === ctx?.teamId
}

/**
 * "Onaydan geri çek" (P3): yalnız PENDING_APPROVAL. Sunucu `can_withdraw` gönderiyorsa o; yoksa global yönetici ya da
 * raporun takımının üyesi, zaman kuralı içinde (hafta penceresi ∨ iade süresi — sunucu kuralının aynası). AUDIT asla.
 */
export function canWithdrawReport(row, ctx, now = Date.now()) {
  if (!row || row.status !== 'PENDING_APPROVAL' || ctx?.isAudit) return false
  const flag = serverFlag(row, 'can_withdraw')
  if (flag != null) return flag
  if (ctx?.isAdmin) return true
  return row.team_id === ctx?.teamId && inTimeWindow(row, ctx, now)
}

/** Onaylayan türleri (sunucu `kind` değerleri; bilinmeyen tür etiketsiz gösterilir). */
export const APPROVER_KINDS = ['po', 'team_admin', 'role', 'po_contact']

/**
 * Onaylayanlar (P1): `{ state: 'ok', list: [{name, kind}], total, more }` | `{ state: 'unreadable' }` | null (sunucu
 * göndermedi — eski pod; bilinmiyor, "onaylayan yok" DEĞİL). Boş adlar atılır, ad + tür tekrarı teke iner, en çok 50.
 */
export function approversInfo(row) {
  if (row?.approvers_unreadable === true) return { state: 'unreadable' }
  const raw = row?.approvers
  if (!Array.isArray(raw)) return null
  const seen = new Set()
  const list = []
  for (const a of raw) {
    if (list.length >= 50) break
    const n = typeof a === 'string' ? a : a?.name
    const name = typeof n === 'string' ? n.trim() : ''
    if (!name) continue
    const kind = APPROVER_KINDS.includes(a?.kind) ? a.kind : null
    const k = `${name}|${kind || ''}`
    if (seen.has(k)) continue
    seen.add(k)
    list.push({ name, kind })
  }
  const total = Number.isInteger(row?.approvers_total) && row.approvers_total >= list.length ? row.approvers_total : list.length
  return { state: 'ok', list, total, more: Math.max(0, total - list.length) }
}

/** GET /{id} yanıtından rapor nesnesine katılacak sunucu alanları (yalnız gelenler — eski pod'da hiçbiri). */
export const DETAIL_FLAG_KEYS = [
  'can_approve', 'can_edit', 'can_delete', 'can_withdraw', 'approvers', 'approvers_total', 'approvers_unreadable',
  'rejected_edit_days', 'rejected_at', 'edit_until',
]

/** `res.data` (sarmalayıcı) ile `res.data.report` (varlık) birleştirilir: sarmalayıcıdaki alan varlıktakini ezer. */
export function mergeDetailFlags(report, data) {
  if (!report) return report
  const out = { ...report }
  for (const k of DETAIL_FLAG_KEYS) {
    if (data && data[k] !== undefined) out[k] = data[k]
  }
  return out
}
