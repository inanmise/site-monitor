import { useCallback, useEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react'
import { api } from '../api/client'
import { useVisibleInterval } from './useVisibleInterval.js'
import { replaceEqualDeep } from '../utils/replaceEqualDeep.js'
import { onSessionReset } from '../utils/sessionResetBus.js'

/** Yoklama aralığı — sekme gizliyken durur (useVisibleInterval); alarm eylemleri `sm:alerts-changed` ile anında tazeler. */
export const OPEN_ALERTS_POLL_MS = 60_000
/** Alarm sahiplen/çöz/toplu işlem sonrası menü rozetleri hemen tazelensin diye yayılan olay. */
export const ALERTS_CHANGED_EVENT = 'sm:alerts-changed'

const EMPTY = Object.freeze({ tabs: {}, total: 0, sampled: false, visible: false })

/*
 * Ortak akış (P-D, 2026-12-25): yayıncı örnekler (normalde her zaman bağlı menü — Nav) son BAŞARILI özeti buraya yazar;
 * TV modunun "yeni kritik alarm" şeridi aynı veriyi okur — ikinci bir yoklama açılmaz. Yayıncı yokken (ör. menü olmayan
 * bir yüzey) okuyan kendi yoklamasını yapar (`publishers === 0`). Oturum sıfırlanınca akışın verisi boşalır (önceki
 * kişinin verisi sonraki oturuma taşınmaz).
 */
let feedSnap = Object.freeze({ data: null, at: 0, publishers: 0 })
const feedListeners = new Set()
function setFeed(patch) {
  feedSnap = Object.freeze({ ...feedSnap, ...patch })
  for (const fn of [...feedListeners]) {
    try { fn() } catch { /* dinleyici hatası diğerlerini durdurmaz */ }
  }
}
/** Akışa abone olur (useSyncExternalStore). */
export function subscribeOpenAlertsFeed(fn) {
  feedListeners.add(fn)
  return () => { feedListeners.delete(fn) }
}
/** Akışın anlık görüntüsü `{data, at, publishers}` — `data` null = henüz başarılı okuma yok. */
export function getOpenAlertsFeed() { return feedSnap }
/** Akışı okuyan kanca — veri her başarılı yoklamada (içerik değiştiyse yeni nesne) gelir. */
export function useOpenAlertsFeed() {
  return useSyncExternalStore(subscribeOpenAlertsFeed, getOpenAlertsFeed, getOpenAlertsFeed)
}
/** Yalnız testler: akışı sıfırla. */
export function resetOpenAlertsFeedForTests() { setFeed({ data: null, at: 0, publishers: 0 }) }
onSessionReset(() => setFeed({ data: null, at: 0 }))

/**
 * İzleme menüsü rozetleri (2026-09-30): görüş kapsamındaki AÇIK alarmların izleme türü başına özeti
 * (`GET /api/me/open-alerts`). Dakikada bir yoklar; ağ hatasında son bilinen veri korunur (rozet titremez).
 * Sunucu sonucu kapsam başına kısa süre paylaşır (2026-10-01): düz yoklama belleği kullanır, alarm eylemi sonrası
 * (`ALERTS_CHANGED_EVENT`) tazeleme `fresh=1` ile belleği atlar — kullanıcı kendi eyleminin etkisini hemen görür.
 *
 * @param publish  (P-D) başarılı okumayı ortak akışa yaz ve yayıncı say (varsayılan açık; TV'nin yedek yoklaması kapatır)
 * @returns {{ byTab: object, total: number, sampled: boolean, visible: boolean, loaded: boolean, refresh: Function, raw: object }}
 */
export function useOpenAlerts({ enabled = true, pollMs = OPEN_ALERTS_POLL_MS, publish = true } = {}) {
  const [data, setData] = useState(EMPTY)
  const [loaded, setLoaded] = useState(false)
  const alive = useRef(true)
  useEffect(() => { alive.current = true; return () => { alive.current = false } }, [])
  // Yayıncı sayısı: TV şeridi yayıncı varken kendi yoklamasını açmaz
  const publishing = enabled && publish
  useEffect(() => {
    if (!publishing) return undefined
    setFeed({ publishers: feedSnap.publishers + 1 })
    return () => { setFeed({ publishers: Math.max(0, feedSnap.publishers - 1) }) }
  }, [publishing])

  /** `fresh === true` → sunucu belleğini atla (yalnız gerçek `true`; olay nesnesi vb. düz yoklama sayılır). */
  const refresh = useCallback(async (fresh = false) => {
    if (!enabled) return
    try {
      const res = await api.me.openAlerts(fresh === true)
      if (!alive.current) return
      // Aynı içerik → aynı nesne (2026-11-06, performans): dakikalık yoklama değişmeyen özette menüyü yeniden çizdirmesin
      if (res?.success && res.data) {
        const next = { ...EMPTY, ...res.data, tabs: res.data.tabs || {} }
        setData((prev) => replaceEqualDeep(prev, next))
        if (publishing) setFeed({ data: replaceEqualDeep(feedSnap.data, next), at: Date.now() })
      }
    } catch { /* son bilinen veri kalır */ } finally {
      if (alive.current) setLoaded(true)
    }
  }, [enabled, publishing])

  useVisibleInterval(refresh, enabled ? pollMs : 0)
  useEffect(() => {
    if (!enabled) return undefined
    const onChanged = () => { refresh(true) }
    window.addEventListener(ALERTS_CHANGED_EVENT, onChanged)
    return () => window.removeEventListener(ALERTS_CHANGED_EVENT, onChanged)
  }, [enabled, refresh])

  return useMemo(
    () => ({ byTab: data.tabs || {}, total: Number(data.total || 0), sampled: !!data.sampled, visible: !!data.visible, loaded, refresh, raw: data }),
    [data, loaded, refresh])
}

/** Alarm durumu değişti — menü rozetlerini tazele (sahiplen / çöz / toplu işlem çağırır). */
export function announceAlertsChanged() {
  try { window.dispatchEvent(new CustomEvent(ALERTS_CHANGED_EVENT)) } catch { /* jsdom eksikliği — sessiz */ }
}
