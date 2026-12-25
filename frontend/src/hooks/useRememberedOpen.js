import { useCallback, useState } from 'react'

/**
 * Sayfa başına "istatistikler açık mı" tercihi (2026-12-25, kullanıcı: "istatistikler alanını daha görünür hâle
 * getirelim"). Kullanıcı şeridi açıp kapatınca seçimi bu tarayıcıda hatırlanır; seçim yoksa sayfanın varsayılanı geçer.
 *
 * <p>Anahtar `sm.stats.open.<sayfa>` — kişisel depolama (utils/personalStorage PERSONAL_PREFIXES): çıkışta ve başka
 * kullanıcı girişinde silinir; sunucuya AYNALANMAZ (yalnız bu tarayıcı). Depolama erişilemezse (gizli pencere,
 * engelli site verisi) okuma "seçim yok", yazma sessizce atlanır — sayfa yine çalışır.
 */
export const STATS_OPEN_PREFIX = 'sm.stats.open.'

/** Sayfa anahtarı yalnız güvenli karakterler (URL'den gelen sekme adı). */
const safePage = (page) => (typeof page === 'string' && /^[a-z0-9_-]{1,40}$/i.test(page) ? page : null)

/** Saklanan seçim: true | false | null (seçim yok / okunamadı). */
export function readRememberedOpen(page) {
  const p = safePage(page)
  if (!p) return null
  try {
    const v = localStorage.getItem(STATS_OPEN_PREFIX + p)
    return v === 'true' ? true : v === 'false' ? false : null
  } catch { return null }
}

/** Seçimi yazar (depolama yoksa sessizce atlar). */
export function writeRememberedOpen(page, open) {
  const p = safePage(page)
  if (!p) return
  try { localStorage.setItem(STATS_OPEN_PREFIX + p, open ? 'true' : 'false') } catch { /* depolama yok */ }
}

/**
 * @param {string} page sayfa anahtarı (ör. 'dashboard')
 * @param {boolean} defaultOpen seçim yokken açık mı
 * @returns {[boolean, (next:boolean) => void, () => void]} [açık, aç/kapa (seçimi yazar), depolamadan yeniden oku]
 */
export function useRememberedOpen(page, defaultOpen) {
  const [open, setOpenState] = useState(() => readRememberedOpen(page) ?? !!defaultOpen)
  const setOpen = useCallback((next) => {
    const v = !!next
    writeRememberedOpen(page, v)
    setOpenState(v)
  }, [page])
  // Giriş sonrası (claimPersonalStorage BAŞKA kullanıcının kaydını sildikten sonra) çağrılır: ilk boyamada okunan değer
  // önceki kişinin seçimi olabilir — yeni oturum kendi seçimini (yoksa varsayılanı) görür. Yazmaz.
  const resync = useCallback(() => setOpenState(readRememberedOpen(page) ?? !!defaultOpen), [page, defaultOpen])
  return [open, setOpen, resync]
}
