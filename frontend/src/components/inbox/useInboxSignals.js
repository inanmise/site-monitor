import { useEffect, useId, useRef, useSyncExternalStore } from 'react'
import { useT } from '../../i18n/index.jsx'
import { navigateTo } from '../../utils/navigate.js'
import {
  getNotifyPrefs, subscribeNotifyPrefs, notificationSupport, pickNotifications, readShown, addShown, getQuietWindow,
  publishInboxUnread, markTabVisible, clearTabVisible, anyTabRecentlyVisible,
} from '../../utils/notifyPrefs.js'

const HIDDEN_POLL_MS = 60_000
/** Bir turda tek tek gösterilen en çok bildirim — fazlası tek özet bildirime toplanır. */
const MAX_INDIVIDUAL = 5
const VISIBLE_STAMP_MS = 30_000
// Bir sekmede birden çok bildirim kutusu kancası olabilir (yan menü + telefon üst çubuğu): gizli sekme yoklamasını ve
// masaüstü bildirimini YALNIZ ilk kayıtlı örnek yapar (çift istek / çift bildirim olmasın).
const owners = []
const LEVEL_KEYS = Object.freeze({ CRITICAL: 'dnotify.levelCritical', HIGH: 'dnotify.levelHigh', WARNING: 'dnotify.levelWarning' })

/**
 * Bildirim kutusu sinyalleri (D2, 2026-12-03 — öneri 5): okunmamış sayıyı sekme başlığına yayınlar (usePageMeta okur)
 * ve tercih açıksa YENİ alarm açılışları için masaüstü bildirimi gösterir. Tercihler kapalıyken (varsayılan) yalnız sayı
 * yayınlanır — bugünkü davranış (yoklama, okundu kümeleri) değişmez.
 *
 * Masaüstü bildirimi: izin verilmiş, sekme gizli ve başka sekme de son 45 sn'de görünür değilken; yoklama gizli sekmede
 * (useVisibleInterval durur) bu kanca tarafından 60 sn'de bir sürdürülür. İlk yükleme bir TABAN'dır (açıkken var olan
 * alarmlar bildirilmez). Öğe anahtarı başına bir kez (gösterilenler kümesi + okundu / temizlendi kümeleri); tıklama
 * pencereyi öne alır, alarmı açar ve öğeyi okundu sayar.
 */
export function useInboxSignals({ username, items, seen, dismissed, unreadCount, load, markRead }) {
  const t = useT()
  const id = useId()
  const prefs = useSyncExternalStore(subscribeNotifyPrefs, getNotifyPrefs, getNotifyPrefs)
  const permission = notificationSupport()
  const desktopActive = prefs.desktop.on && permission === 'granted' && !!username
  const baselineRef = useRef(null)
  const loadRef = useRef(load); loadRef.current = load
  const markReadRef = useRef(markRead); markReadRef.current = markRead

  useEffect(() => {
    owners.push(id)
    return () => { const i = owners.indexOf(id); if (i >= 0) owners.splice(i, 1) }
  }, [id])
  const isOwner = () => owners[0] === id

  // Okunmamış sayı → sekme başlığı (yalnız tercih açıkken gösterilir; karar usePageMeta'da)
  useEffect(() => {
    publishInboxUnread(id, items == null ? null : unreadCount)
  }, [id, items, unreadCount])
  useEffect(() => () => publishInboxUnread(id, null), [id])

  // Görünür sekme damgası (yalnız masaüstü bildirimi etkinken)
  useEffect(() => {
    if (!desktopActive) return undefined
    let own = null
    const stamp = () => {
      if (document.visibilityState === 'visible') own = markTabVisible()
      else { clearTabVisible(own); own = null }
    }
    stamp()
    const stampTimer = setInterval(stamp, VISIBLE_STAMP_MS)
    document.addEventListener('visibilitychange', stamp)
    return () => {
      clearInterval(stampTimer); document.removeEventListener('visibilitychange', stamp)
      clearTabVisible(own)
    }
  }, [desktopActive])   // eslint-disable-line react-hooks/exhaustive-deps

  // Gizli sekmede yoklama: masaüstü bildirimi ya da sekme başlığı sayısı açıkken — başlık sayısı en çok kullanıcı başka
  // sekmedeyken işe yarar, gizli sekmede donmasın. Tek istek bir anda (busy), yalnız sekmenin ilk kancası (isOwner).
  const pollHidden = desktopActive || (prefs.title && !!username)
  useEffect(() => {
    if (!pollHidden) return undefined
    let busy = false
    const pollTimer = setInterval(async () => {
      if (document.visibilityState !== 'hidden' || busy || !isOwner()) return
      busy = true
      try { await loadRef.current?.() } catch { /* sonraki tur */ } finally { busy = false }
    }, HIDDEN_POLL_MS)
    return () => clearInterval(pollTimer)
  }, [pollHidden])   // eslint-disable-line react-hooks/exhaustive-deps

  // Taban: kapalıyken / ilk listede var olan öğeler bildirilmez — tercih açıldığı andan sonraki YENİ açılışlar bildirilir.
  useEffect(() => {
    if (!desktopActive) { baselineRef.current = null; return }
    if (!Array.isArray(items)) return
    if (baselineRef.current == null) { baselineRef.current = new Set(items.map((i) => i?.key).filter(Boolean)); return }
    if (!isOwner() || document.visibilityState !== 'hidden' || anyTabRecentlyVisible()) {
      // Görünür bir sekme var: kişi listeyi görüyor — bu öğeler taban sayılır (sonradan bildirilmez)
      for (const it of items) if (it?.key) baselineRef.current.add(it.key)
      return
    }
    const { show, skipped } = pickNotifications(items, {
      minLevel: prefs.desktop.minLevel, baseline: baselineRef.current, seen, dismissed, shown: readShown(username),
      quiet: getQuietWindow(),
    })
    for (const it of [...show, ...skipped]) baselineRef.current.add(it.key)
    if (!show.length && !skipped.length) return
    addShown(username, [...show, ...skipped].map((it) => it.key))
    // Aynı turda çok sayıda yeni alarm: ilk MAX_INDIVIDUAL tek tek, kalanı TEK özet bildirimde (hiçbiri sessizce kaybolmaz)
    const individual = show.length > MAX_INDIVIDUAL ? show.slice(0, MAX_INDIVIDUAL - 1) : show
    const rest = show.length - individual.length
    if (rest > 0) {
      try {
        const n = new window.Notification(t('dnotify.desktopMoreTitle', rest), {
          body: t('dnotify.desktopMoreBody'), tag: 'sm-notify-more',
        })
        n.onclick = () => {
          try { window.focus() } catch { /* yoksay */ }
          navigateTo('alerthistory', { view: 'open' })
          try { n.close() } catch { /* yoksay */ }
        }
      } catch { /* tarayıcı reddetti */ }
    }
    for (const it of individual) {
      try {
        const n = new window.Notification(it.title || t('dnotify.desktopFallbackTitle'), {
          body: [LEVEL_KEYS[String(it.level || '').toUpperCase()] ? t(LEVEL_KEYS[String(it.level || '').toUpperCase()]) : null,
            it.monitor_name && it.monitor_name !== it.title ? it.monitor_name : null, it.team_name].filter(Boolean).join(' · '),
          tag: it.key,
        })
        n.onclick = () => {
          try { window.focus() } catch { /* yoksay */ }
          if (it.tab) navigateTo(it.tab, it.params || undefined)
          markReadRef.current?.([it.key])
          try { n.close() } catch { /* yoksay */ }
        }
      } catch { /* tarayıcı reddetti — bir sonraki öğe */ }
    }
  }, [items, desktopActive])   // eslint-disable-line react-hooks/exhaustive-deps
}

export default useInboxSignals
