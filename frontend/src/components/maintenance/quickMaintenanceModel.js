import { parseIso } from './maintenanceSchedule.js'

/**
 * Tek tıkla bakımın SAF kuralları (İ1 madde 1, 2026-12-03) — `QuickMaintenanceAction` çizer, burada karar verilir.
 *
 * <p>Başlatma YENİ bir yol değildir: `POST /api/monitoring/maintenance/quick` (Bakım Pencereleri sayfasının "Hemen başlat"ı) —
 * yetki (`maintenance.manage/edit`), kapsam (hedefin sahibi takımları yöneten) ve rol süre tavanı (kapsamlı 7 gün, global
 * 30 gün) sunucuda. Önizleme ucu (`/quick/preview`) aynı kapıyı salt okunur sorar; istemci yalnız düğmeyi gösterip
 * göstermeyeceğine karar verir.
 */

/** Hazır süreler (dakika) — menünün sırası. */
export const QUICK_PRESETS = Object.freeze([30, 60, 120, 240])
/** Özel süre birimleri (dakika çarpanı). */
export const QUICK_UNITS = Object.freeze({ minutes: 1, hours: 60, days: 1440 })
/** Notun üst sınırı — sunucu `MaintenanceController.QUICK_DESCRIPTION_MAX` ile aynı. */
export const QUICK_DESCRIPTION_MAX = 500
/** Kapsamlı yöneticinin tavanı (sunucu önizlemesi gelmeden; yanıt gelince `max_minutes` kazanır). */
export const DEFAULT_MAX_MINUTES = 7 * 1440
/** Önizleme isteğinin zaman aşımı. */
export const PREVIEW_TIMEOUT_MS = 20_000

/**
 * Düğme çizilsin mi: `maintenance.manage/edit` izni VAR ve (global yönetici YA DA izlemenin takımı kişinin yönetim
 * kapsamında). Takım bilinmiyorsa yalnız global yönetici. Kapsam (`scope`) okunamadıysa çizilmez — basılıp 403 yiyen
 * düğme yok; asıl karar yine sunucunun (önizleme `can_start`).
 */
export function canOfferQuickMaintenance({ canManage, scope, teamId }) {
  if (!canManage || !scope || typeof scope !== 'object') return false
  if (scope.global_admin === true) return true
  const ids = Array.isArray(scope.manage_team_ids) ? scope.manage_team_ids : null
  if (!ids || teamId == null || teamId === '') return false
  return ids.some((x) => String(x) === String(teamId))
}

/** Dakika → kısa etiket anahtarı + değer ("30 dk", "2 sa", "1 g"). */
export function durationLabelParts(minutes) {
  const m = Number(minutes)
  if (!Number.isFinite(m) || m <= 0) return null
  if (m % 1440 === 0) return { unit: 'days', value: m / 1440 }
  if (m % 60 === 0) return { unit: 'hours', value: m / 60 }
  return { unit: 'minutes', value: m }
}

/**
 * Özel süre metni + birim → dakika ya da hata kodu. Kural: tam sayı, ≥ 1 dakika, ≤ tavan (sunucunun rol tavanı).
 * Hata: `empty` | `notWhole` | `tooSmall` | `tooLarge`.
 */
export function parseCustomMinutes(text, unit, maxMinutes = DEFAULT_MAX_MINUTES) {
  const s = String(text ?? '').trim()
  if (!s) return { error: 'empty' }
  if (!/^\d{1,6}$/.test(s)) return { error: 'notWhole' }
  const mult = QUICK_UNITS[unit] ?? 1
  const minutes = Number(s) * mult
  if (minutes < 1) return { error: 'tooSmall' }
  if (Number.isFinite(maxMinutes) && maxMinutes > 0 && minutes > maxMinutes) return { error: 'tooLarge', max: maxMinutes }
  return { minutes }
}

/** Not doğrulaması — boş serbest; tavanı aşarsa `tooLong`. */
export function noteError(note) {
  return String(note ?? '').trim().length > QUICK_DESCRIPTION_MAX ? 'tooLong' : null
}

/** Pencere adı: "Hızlı bakım: <izleme adı>" — sunucu adı kırpmaz; çok uzun adı 120 karakterde keseriz. */
export function quickWindowName(prefix, name) {
  const n = String(name ?? '').trim()
  const full = n ? `${prefix}: ${n}` : prefix
  if (full.length <= 120) return full
  // 119 UTF-16 birimi; son birim yarım vekil çiftiyse (emoji) o da atılır — bozuk karakter yazılmaz
  let cut = full.slice(0, 119)
  const last = cut.charCodeAt(cut.length - 1)
  if (last >= 0xD800 && last <= 0xDBFF) cut = cut.slice(0, -1)
  return `${cut}…`
}

/** `POST /quick` gövdesi — yalnız tek hedef; not boşsa anahtar hiç gönderilmez (eski sunucu aynı gövdeyi görür). */
export function quickBody({ target, minutes, note, name }) {
  const body = { name, targets: [{ type: target.type, target: target.target, name: target.name }], minutes }
  const d = String(note ?? '').trim()
  if (d) body.description = d
  return body
}

/**
 * Önizleme yanıtı → durum. `unknown` (okunamadı / eski sunucu) asla "başlatabilirsin" sayılmaz ama düğmeyi de kilitlemez:
 * sunucu başlatmada yine karar verir. `affected` null = etkilenenler okunamadı ("yok" denmez).
 */
export function previewState(res) {
  if (!res) return { kind: 'failed' }
  const status = res.status ?? res.httpStatus ?? null
  if (status === 404 || status === 405) return { kind: 'unsupported' }
  if (!res.success || !res.data || typeof res.data !== 'object') return { kind: 'failed' }
  const d = res.data
  const affected = Array.isArray(d.affected) ? d.affected : null
  return {
    kind: 'ok',
    canStart: d.can_start === true,
    reason: d.can_start === true ? null : (d.reason || 'scope'),
    message: typeof d.message === 'string' ? d.message : null,
    maxMinutes: Number.isFinite(Number(d.max_minutes)) && Number(d.max_minutes) > 0 ? Number(d.max_minutes) : DEFAULT_MAX_MINUTES,
    affected,
    affectedTotal: Number.isFinite(Number(d.affected_total)) ? Number(d.affected_total) : (affected ? affected.length : null),
    hiddenCount: Number(d.hidden_count) > 0 ? Number(d.hidden_count) : 0,
    affectedCapped: d.affected_capped === true,
    affectedError: d.affected_error === true || affected == null,
    active: Array.isArray(d.active) ? d.active : [],
  }
}

/**
 * "Bakımı şimdi bitir" planı — Bakım Pencereleri sayfasıyla AYNI kural (ayrı uç yok): tek seferlik pencerede süre = geçen
 * dakika (en az 1), tekrarlayanda seri DURAKLATILIR.
 */
export function endNowPlan(w, nowMs = Date.now()) {
  const recurring = !!w?.recurrence && w.recurrence !== 'NONE'
  if (recurring) return { kind: 'pause' }
  const start = parseIso(w?.start_at)
  const elapsed = start == null ? 1 : Math.max(1, Math.floor((nowMs - start) / 60_000))
  return { kind: 'shorten', durationMinutes: elapsed }
}
