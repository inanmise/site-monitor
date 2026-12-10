/**
 * Süreli duraklatma (İ2 §7, 2026-12-03) — saf kurallar. Sunucu sözleşmesi: `MonitorPausePlanController`
 * (`/api/monitoring/pause-plans`): `minutes` ya da `resume_at` (UTC ISO, bölge eki yok) en az 60 sn sonra, en çok 90 gün;
 * `reason` ≤ 500; `indefinite: true` planı kaldırır (izleme duraklatılmış kalır). Buradaki sabitler sunucuyla AYNI
 * (`pausePlanModel.test.js` Java kaynağını okur).
 */

/** Süreli duraklatmayı destekleyen izleme türleri (sunucu `MonitorPausePlanService.TYPES`). */
export const PAUSE_PLAN_TYPES = Object.freeze([
  'http', 'keyword', 'page', 'pagespeed', 'ping', 'port', 'dns', 'domain', 'scripted', 'dbquery', 'heartbeat',
])
export const MIN_AHEAD_SECONDS = 60
export const MAX_AHEAD_DAYS = 90
export const REASON_MAX = 500

/** Hazır süreler (dakika). */
export const PAUSE_PRESETS = Object.freeze([
  { key: '1h', minutes: 60 },
  { key: '1d', minutes: 24 * 60 },
  { key: '1w', minutes: 7 * 24 * 60 },
])
/** Seçenek anahtarları — sıra ekrandaki sıradır. */
export const PAUSE_MODES = Object.freeze(['1h', '1d', '1w', 'date', 'indefinite'])

/** 7/24 / sayfa tür adı → süreli duraklatma türü; desteklenmeyen (sertifika / erişilebilirlik) → null. */
export function pausePlanTypeOf(type) {
  const t = String(type ?? '').trim().toLowerCase()
  return PAUSE_PLAN_TYPES.includes(t) ? t : null
}

/** Sunucunun zaman damgası (bölge ekli ya da eksiz UTC) → Date; okunamazsa null. */
export function parseInstant(v) {
  if (v == null || v === '') return null
  const s = String(v)
  const withZ = /[zZ]$|[+-]\d\d:?\d\d$/.test(s) ? s : s + 'Z'
  const d = new Date(withZ)
  return Number.isNaN(d.getTime()) ? null : d
}

/** Seçimin devam anı (Date) — süresiz / okunamayan tarih → null. */
export function resumeAtOf(choice, now = new Date()) {
  if (!choice) return null
  const preset = PAUSE_PRESETS.find((p) => p.key === choice.mode)
  if (preset) return new Date(now.getTime() + preset.minutes * 60_000)
  if (choice.mode === 'date') return parseInstant(choice.date)
  return null
}

/**
 * Seçimin istemci tarafı sorunu (sunucunun kuralıyla aynı) — yoksa null.
 * Kodlar: `date_required`, `date_past` (en az 60 sn sonrası), `date_too_far` (en çok 90 gün), `reason_long`.
 */
export function choiceProblem(choice, now = new Date()) {
  if (!choice || !PAUSE_MODES.includes(choice.mode)) return 'mode'
  if (String(choice.reason ?? '').trim().length > REASON_MAX) return 'reason_long'
  if (choice.mode !== 'date') return null
  const at = parseInstant(choice.date)
  if (!choice.date || !at) return 'date_required'
  if (at.getTime() < now.getTime() + MIN_AHEAD_SECONDS * 1000) return 'date_past'
  if (at.getTime() > now.getTime() + MAX_AHEAD_DAYS * 86_400_000) return 'date_too_far'
  return null
}

/** POST gövdesi. */
export function scheduleBody(choice) {
  const reason = String(choice?.reason ?? '').trim()
  const preset = PAUSE_PRESETS.find((p) => p.key === choice?.mode)
  const base = preset ? { minutes: preset.minutes }
    : choice?.mode === 'date' ? { resume_at: choice.date }
      : { indefinite: true }
  return reason && choice?.mode !== 'indefinite' ? { ...base, reason } : base
}

/**
 * Eylem çizilsin mi: tür destekli, satır kimlikli, satır yazılabilir (`can_edit` yoksa rol kuralı — sunucu yine karar verir)
 * ve kullanıcının izni var (sentetik izleme kendi iznini ister).
 */
export function canOfferPause({ type, monitor, canEdit }) {
  const t = pausePlanTypeOf(type)
  if (!t || !monitor || monitor.id == null) return false
  if (monitor.can_edit === false) return false
  if (typeof canEdit !== 'function') return false
  return !!canEdit(t === 'scripted' ? 'monitoring.scripted' : 'monitoring.crud')
}

/** Sunucu yanıtı → { kind: 'ok' | 'unsupported' | 'field' | 'error', field?, message? }. */
/**
 * Başarısız otomatik devamın neden kodları (sunucu `MonitorPausePlanService.ERROR_CODES`, kalıcı). Kart her kodu kendi
 * cümlesine çevirir (`pause.reasonCode.<KOD>`); tanınmayan kod genel cümleyi alır — ham teknik metin hiç gösterilmez.
 */
export const PAUSE_FAIL_CODES = Object.freeze(['PERMISSION', 'VALIDATION', 'CONFLICT', 'UNAVAILABLE', 'INTERNAL'])

/** Kayıtlı neden kodu → sözlük anahtarı (`pause.reasonCode.*`); boş → null; tanınmayan → `other`. */
export function failReasonKey(code) {
  if (code == null || String(code).trim() === '') return null
  return 'pause.reasonCode.' + (PAUSE_FAIL_CODES.includes(code) ? code : 'other')
}

export function scheduleOutcome(res) {
  if (res?.success) return { kind: 'ok' }
  // İzleme duraklatıldı ama otomatik devam planı kurulamadı (devam işi aynı anda eski planı işliyordu): kart duraklatılmış
  // gösterilmeli, kullanıcıya sunucunun açık cümlesi söylenir (planı yeniden kurabilir).
  if (res?.code === 'PAUSE_PLAN_NOT_SET') return { kind: 'pausedNoPlan', message: res?.error || '' }
  const status = res?.status
  // Eski sunucuda uç yok: genel 404 (`NOT_FOUND` ya da kodsuz) ve 405. İzleme yoksa sunucu `MONITOR_NOT_FOUND` der.
  if (status === 405 || (status === 404 && (!res?.code || res.code === 'NOT_FOUND'))) return { kind: 'unsupported' }
  const field = res?.field ?? (res?.fields ? Object.keys(res.fields)[0] : null)
  if (field) return { kind: 'field', field, message: res?.fields?.[field] || res?.error || '' }
  return { kind: 'error', message: res?.error || '' }
}
