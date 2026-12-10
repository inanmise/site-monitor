import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { api } from '../../api/client'
import { useVisibleInterval } from '../../hooks/useVisibleInterval.js'
import { useServerPagination } from '../../hooks/useServerPagination.js'
import { STORE, STORE_DISMISSED, isTaskItem, readSet, writeSet } from './inboxModel.js'
import { replaceEqualDeep } from '../../utils/replaceEqualDeep.js'
import { useInboxSignals } from './useInboxSignals.js'

/**
 * Bildirim kutusu durumu (v3, 2026-09-26): güncel liste (60 sn'de bir, sekme görünürken), okundu / temizlendi
 * kümeleri (localStorage, kullanıcıya göre), geçmiş sekmesi (sunucu sayfalı, standart kanca + compact çubuk).
 *
 * - `items === null` → ilk yükleme sürüyor (iskelet); `error` yalnız hiç veri yokken yüzeye çıkar (zil süs,
 *   60 sn'lik yoklama geçici hatayı kendiliğinden kapatır).
 * - `tick`: panel açıkken dakikada bir yeniden çizim (canlı "3 sa 12 dk açık" / göreli zaman).
 */
export function useInbox(username, { open, view }) {
  const [items, setItems] = useState(null)
  const [error, setError] = useState(false)
  const [seen, setSeen] = useState(() => readSet(STORE(username)))
  const [dismissed, setDismissed] = useState(() => readSet(STORE_DISMISSED(username)))
  const [showDismissed, setShowDismissed] = useState(false)
  const [hist, setHist] = useState(null)               // { data, total, page, total_pages }
  const [histLoading, setHistLoading] = useState(false)
  const [histError, setHistError] = useState(false)
  const [histNonce, setHistNonce] = useState(0)        // "Yeniden dene" tetiği
  const [tick, setTick] = useState(0)
  const [tasksUnreadable, setTasksUnreadable] = useState([])
  const histPager = useServerPagination({ listKey: 'inbox-history', preset: 'modal', apiBase: 0 })
  const { apiPage: histApiPage, pageSize: histSize } = histPager

  // Söküldükten sonra gelen yanıt durum yazmaz (2026-12-10): test ortamı kapandıktan sonra setState
  // "window is not defined" ile işlenmemiş ret bırakıyordu; gerçek tarayıcıda da gereksiz uyarıdır.
  const aliveRef = useRef(true)
  useEffect(() => { aliveRef.current = true; return () => { aliveRef.current = false } }, [])

  const load = useCallback(async () => {
    try {
      const r = await api.me.inbox()
      if (!aliveRef.current) return
      // Aynı içerik → aynı dizi (2026-11-06, performans): dakikalık yoklama değişmeyen listede zili / menüyü yeniden çizdirmesin
      if (r?.success && Array.isArray(r.data)) {
        setItems((prev) => replaceEqualDeep(prev, r.data)); setError(false)
        // Okunamayan görev türleri (2026-12-10, D1): alan yoksa (eski sunucu / her şey okundu) boş — "iş yok" ancak o zaman
        const unread = r.tasks_partial === true && Array.isArray(r.tasks_unreadable) ? r.tasks_unreadable.filter((k) => typeof k === 'string') : []
        setTasksUnreadable((prev) => (prev.length === unread.length && prev.every((k, i) => k === unread[i]) ? prev : unread))
      }
      else setError(true)
    } catch { if (aliveRef.current) setError(true) }
  }, [])
  useVisibleInterval(load, 60_000, true)
  useVisibleInterval(() => setTick((x) => x + 1), open ? 60_000 : 0)

  // Geçmiş: açılınca / sayfa değişince / yeniden dene.
  useEffect(() => {
    if (!open || view !== 'history') return undefined
    let alive = true
    setHistLoading(true)
    setHistError(false)
    Promise.resolve(api.me.inboxHistory?.(histApiPage, histSize))
      .then((r) => {
        if (!alive) return
        if (r?.success) { setHist(r); histPager.bind(r) } else setHistError(true)
      })
      .catch(() => { if (alive) setHistError(true) })
      .finally(() => { if (alive) setHistLoading(false) })
    return () => { alive = false }
  }, [open, view, histApiPage, histSize, histNonce])   // eslint-disable-line react-hooks/exhaustive-deps

  const current = useMemo(() => items || [], [items])
  const active = useMemo(() => current.filter((i) => !dismissed.has(i.key)), [current, dismissed])
  const unreadItems = useMemo(() => active.filter((i) => !seen.has(i.key)), [active, seen])
  const allItems = showDismissed ? current : active
  // Görevlerim (2026-12-03, D1): kişiye düşen bekleyen işler — temizlenenler dışarıda (Tümü sekmesinin kuralı)
  const taskItems = useMemo(() => active.filter(isTaskItem), [active])
  const dismissedCount = current.length - active.length

  const persistSeen = (next) => { setSeen(next); writeSet(STORE(username), next) }
  const persistDismissed = (next) => { setDismissed(next); writeSet(STORE_DISMISSED(username), next) }

  const markRead = (keys) => { const next = new Set(seen); keys.forEach((k) => next.add(k)); persistSeen(next) }
  const markAll = () => markRead(current.map((i) => i.key))
  const dismiss = (keys) => {
    const next = new Set(dismissed); keys.forEach((k) => next.add(k)); persistDismissed(next)
    markRead(keys)
  }
  const clearAll = () => dismiss(active.map((i) => i.key))
  // Sekme başlığında okunmamış sayı + masaüstü bildirimi (D2 2026-12-03; tercihler kapalıyken davranış aynı)
  useInboxSignals({ username, items, seen, dismissed, unreadCount: unreadItems.length, load, markRead })

  return {
    items, loading: items === null && !error, error, retry: load,
    seen, dismissed, showDismissed, setShowDismissed,
    active, unreadItems, allItems, taskItems, tasksUnreadable, unreadCount: unreadItems.length, dismissedCount,
    markRead, markAll, dismiss, clearAll,
    hist, histItems: hist?.data || [], histLoading, histError, histPager, retryHistory: () => setHistNonce((n) => n + 1),
    tick,
  }
}

export default useInbox
