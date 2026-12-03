import { useEffect, useRef, useSyncExternalStore } from 'react'
import { PAUSE_CHANGED_EVENT, ensurePausePlans, pausePlansOf, subscribePausePlans } from './pausePlanStore.js'

/**
 * Duraklatılmış izlemenin otomatik devam planı (İ2 §7). `enabled` false iken (etkin izleme) istek yok, durum `off`.
 * Dönen: { status: off | idle | loading | ok | failed | unsupported, plan: {resume_at, reason, paused_by, state, …} | null }.
 */
export function usePausePlan(type, id, enabled) {
  const snap = useSyncExternalStore(subscribePausePlans, () => pausePlansOf(type), () => pausePlansOf(type))
  useEffect(() => {
    if (enabled && type) ensurePausePlans(type)
  }, [enabled, type])
  if (!enabled || !type || id == null) return { status: 'off', plan: null }
  return { status: snap.status, plan: snap.plans.get(String(id)) || null }
}

/**
 * Sayfa kancası: bu türde bir izleme süreli duraklatıldı / planı değişti → `onChange(id, active)` (sayfa listesini ve açık
 * ayrıntının kopyasını tazeler). Geri çağrının son hâli kullanılır (her çizimde yeniden abone olunmaz).
 */
export function usePauseChanged(type, onChange) {
  const ref = useRef(onChange)
  useEffect(() => { ref.current = onChange })
  useEffect(() => {
    const h = (e) => {
      const d = e?.detail
      if (!d || d.type !== type) return
      ref.current?.(d.id, d.active)
    }
    window.addEventListener(PAUSE_CHANGED_EVENT, h)
    return () => window.removeEventListener(PAUSE_CHANGED_EVENT, h)
  }, [type])
}
