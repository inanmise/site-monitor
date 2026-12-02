/**
 * Bir bileşen örneğinin açılışta yaptığı okumayı, React'in geliştirmedeki StrictMode ikinci efekt koşusuyla paylaşır
 * (2026-11-26). StrictMode efekti "temizle → yeniden koş" diye hemen iki kez çalıştırır; her koşu ayrı istek atarsa
 * birincisi boşa gider (sunucuya iki çağrı, sahte yanıt sırası kayar). Kural:
 *
 * - `acquireRequest(ref, key, start)`: aynı anahtarlı ve temizliği HENÜZ sonuçlanmamış (bırakma zamanlayıcısı bekleyen)
 *   bir istek varsa onu döndürür; yoksa öncekini hemen iptal edip yenisini başlatır. Yalnız bu "hemen yeniden koşu"
 *   birleşir — sonradan aynı anahtarla gelen koşu (ör. başka türe geçip geri dönmek) YENİ istek atar.
 * - `releaseRequest(ref, entry)`: efekt temizliğinde çağrılır; istek bir sonraki görev diliminde iptal edilir, araya
 *   aynı anahtarlı bir koşu girerse iptal edilmez.
 *
 * Sonuç önbelleği değildir (biten isteğin yanıtı yalnız aynı anda bekleyen koşuya gider). `start(signal)` bir söz
 * döndürür; reddedilirse yakalanan hata değer olarak döner (çağıran `res?.success` ile ayırır).
 */
export function acquireRequest(ref, key, start) {
  const cur = ref.current
  if (cur && cur.key === key && cur.timer != null) {
    clearTimeout(cur.timer)
    cur.timer = null
    return cur
  }
  if (cur) {
    if (cur.timer != null) clearTimeout(cur.timer)
    cur.timer = null
    cur.ctrl.abort()
  }
  const ctrl = new AbortController()
  let promise
  try {
    promise = Promise.resolve(start(ctrl.signal)).catch((e) => e)
  } catch (e) {
    promise = Promise.resolve(e)
  }
  const entry = { key, ctrl, timer: null, promise }
  ref.current = entry
  return entry
}

export function releaseRequest(ref, entry) {
  if (!entry || entry.timer != null) return
  entry.timer = setTimeout(() => {
    entry.timer = null
    entry.ctrl.abort()
    if (ref.current === entry) ref.current = null
  }, 0)
}
