import { api } from '../../../api/client'
import { onSessionReset } from '../../../utils/sessionResetBus.js'

/**
 * Süreli duraklatma planları — tür başına PAYLAŞILAN okuma (İ2 §7). Duraklatılmış her kart "… devam edecek" notu için
 * planı ister; aynı türün kartları TEK isteği paylaşır, sonuç 60 sn tazedir. Bir duraklatma / plan değişikliği
 * `notifyPauseChanged` ile duyurulur: önbellek düşer, sayfa (usePauseChanged) listesini tazeler.
 *
 * Durumlar: idle | loading | ok | failed | unsupported (eski sunucu). Okunamayan plan "plan yok" sayılmaz — not çizilmez.
 * Oturum sıfırlanınca (çıkış / kullanıcı değişimi) bellek temizlenir: bir kullanıcının planı ötekine gösterilmez.
 */
const FRESH_MS = 60_000
/** Okunamayan planı bu süre içinde yeniden istemez (her yeni kart bir istek atmasın); zorunlu yenileme bunu aşar. */
const FAILED_RETRY_MS = 15_000
export const PAUSE_CHANGED_EVENT = 'sm:monitor-pause-changed'

const entries = new Map()   // type → { status, plans: Map<id, plan>, at }
const listeners = new Set()
const again = new Set()     // okuma sürerken istenen zorunlu yenileme — okuma bitince BİR kez daha
let generation = 0

const EMPTY = Object.freeze({ status: 'idle', plans: new Map(), at: 0 })

function emit() {
  for (const fn of [...listeners]) {
    try { fn() } catch { /* dinleyici hatası diğerlerini durdurmaz */ }
  }
}

export function subscribePausePlans(fn) {
  listeners.add(fn)
  return () => { listeners.delete(fn) }
}

/** Türün anlık durumu — değişmedikçe aynı nesne (useSyncExternalStore). */
export function pausePlansOf(type) {
  return entries.get(type) || EMPTY
}

/** Türün planlarını oku (gerekirse). `force` taze önbelleği de yeniler. Hata fırlatmaz. */
export async function ensurePausePlans(type, { force = false, now = Date.now() } = {}) {
  if (!type) return
  const cur = entries.get(type)
  if (cur?.status === 'loading') { if (force) again.add(type); return }
  if (!force && cur && (cur.status === 'ok' || cur.status === 'unsupported') && now - cur.at < FRESH_MS) return
  if (!force && cur?.status === 'failed' && now - cur.at < FAILED_RETRY_MS) return
  const gen = generation
  entries.set(type, { status: 'loading', plans: cur?.plans || new Map(), at: cur?.at || 0 })
  emit()
  let res = null
  try { res = await api.monitoring.pausePlans.list(type) } catch { res = null }
  if (gen !== generation) return   // oturum arada sıfırlandı: eski yanıt yazılmaz
  let next
  if (res?.success) {
    const plans = new Map()
    for (const p of res.data?.items || []) if (p?.monitor_id != null) plans.set(String(p.monitor_id), p)
    next = { status: 'ok', plans, at: Date.now() }
  } else if (res && (res.status === 405 || (res.status === 404 && (!res.code || res.code === 'NOT_FOUND')))) {
    next = { status: 'unsupported', plans: new Map(), at: Date.now() }
  } else {
    next = { status: 'failed', plans: new Map(), at: Date.now() }
  }
  entries.set(type, next)
  emit()
  if (again.delete(type)) ensurePausePlans(type, { force: true })
}

/** Duraklatma / plan değişti: önbellek yenilenir, sayfalar `PAUSE_CHANGED_EVENT` ile listesini tazeler. */
export function notifyPauseChanged(type, id, active) {
  const cur = entries.get(type)
  if (cur) entries.set(type, { ...cur, at: 0 })
  emit()
  if (typeof window !== 'undefined') {
    try { window.dispatchEvent(new CustomEvent(PAUSE_CHANGED_EVENT, { detail: { type, id, active } })) } catch { /* yok say */ }
  }
  ensurePausePlans(type, { force: true })
}

/** Oturum sıfırlanınca bellek boşalır (test kancası da). */
export function resetPausePlans() {
  generation++
  entries.clear()
  again.clear()
  emit()
}

onSessionReset(resetPausePlans)
