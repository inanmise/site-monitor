import { storageOwner } from '../../../utils/personalStorage.js'
import { onSessionReset } from '../../../utils/sessionResetBus.js'

/**
 * Kuantum "Hatırlatma oluştur" düğmeleri için `/api/reminders` yanıtının kısa ömürlü paylaşılan kopyası (inceleme
 * 2026-12-31). Eylem listesinde onlarca düğme var; her tıklama tam hatırlatma listesini yeniden okuyordu. Kural:
 * <ul>
 *   <li>başarılı yanıt kişi (`storageOwner`) başına {@link REMINDER_DATA_TTL_MS} tutulur; süre dolunca yeniden okunur;</li>
 *   <li>aynı anda gelen tıklamalar TEK isteği paylaşır (çoğaltılmaz);</li>
 *   <li>her okuma kendi zaman sınırıyla kesilir (asla sınırsız beklenmez); hata / zaman aşımı saklanmaz;</li>
 *   <li>hatırlatma kaydedilince / silinince / değişince ve oturum sıfırlanınca ({@code onSessionReset}) silinir;
 *       o arada süren okumanın sonucu saklanmaz (eski veri geri yazılmaz).</li>
 * </ul>
 */
export const REMINDER_DATA_TTL_MS = 60_000

let cached = null    // { owner, at, data }
let pending = null   // { owner, promise }

/** Saklanan kopyayı ve süren okumanın saklanma hakkını düşürür. */
export function invalidateReminderData() {
  cached = null
  pending = null
}

onSessionReset(invalidateReminderData)

/**
 * @param {(signal: AbortSignal) => Promise<object>} read hatırlatma listesini okur (`api.reminders.list`)
 * @param {{ timeoutMs: number, nowMs?: () => number }} opts
 * @returns {Promise<{ res: object, timedOut: boolean, fromCache: boolean }>}
 */
export function readReminderData(read, { timeoutMs, nowMs = Date.now }) {
  const owner = storageOwner()
  const now = nowMs()
  if (cached && cached.owner === owner && now - cached.at >= 0 && now - cached.at < REMINDER_DATA_TTL_MS) {
    return Promise.resolve({ res: { success: true, data: cached.data }, timedOut: false, fromCache: true })
  }
  if (pending && pending.owner === owner) return pending.promise
  const entry = { owner, promise: null }
  const ctl = new AbortController()
  const timer = setTimeout(() => ctl.abort(), timeoutMs)
  entry.promise = (async () => {
    let res
    let guard = null
    // İptali dinlemeyen bir okuyucu bile sonsuza dek bekletemez: sınırdan 1 sn sonra zaman aşımı sayılır
    const hard = new Promise((resolve) => {
      guard = setTimeout(() => resolve({ success: false, status: 0, code: 'REQUEST_TIMEOUT' }), timeoutMs + 1000)
    })
    try {
      res = await Promise.race([read(ctl.signal), hard])
    } catch { res = { success: false, status: 0 } }
    clearTimeout(timer)
    clearTimeout(guard)
    const timedOut = res?.success !== true && (ctl.signal.aborted || res?.code === 'REQUEST_TIMEOUT')
    if (pending === entry) {
      pending = null
      if (!timedOut && res?.success === true && res.data && typeof res.data === 'object') {
        cached = { owner, at: nowMs(), data: res.data }
      }
    }
    return { res, timedOut, fromCache: false }
  })()
  pending = entry
  return entry.promise
}
