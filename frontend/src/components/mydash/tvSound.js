/**
 * TV modu alarm sesi (P-D, 2026-12-25): ses dosyası yok — Web Audio ile üretilen kısa iki tonlu bip. Tarayıcılar sesi
 * ancak bir kullanıcı hareketinden (tıklama / tuş) sonra açar: `unlockSound()` YALNIZ bir tıklama işleyicisinden çağrılır;
 * açılmadıysa çalma sessizce atlanır (`playAlarmTone` false döner). Ses bağlamı TV kapanınca kapatılır (`closeSound`).
 */

/** Ses bağlamının açılmasını bekleme sınırı (ms) — `resume()` takılırsa düğme beklemede kalmasın. */
export const SOUND_UNLOCK_TIMEOUT_MS = 2000

let ctx = null

function Ctor() {
  if (typeof window === 'undefined') return null
  return window.AudioContext || window.webkitAudioContext || null
}

/** Bu tarayıcıda Web Audio var mı? */
export function soundSupported() {
  return !!Ctor()
}

/** Ses açık ve çalmaya hazır mı? */
export function soundReady() {
  return !!ctx && ctx.state === 'running'
}

/**
 * Kullanıcı hareketiyle sesi aç. Desteklenmiyor / izin verilmedi / zaman aşımı → false.
 * @returns {Promise<boolean>}
 */
export async function unlockSound() {
  const C = Ctor()
  if (!C) return false
  try {
    if (!ctx || ctx.state === 'closed') ctx = new C()
    if (ctx.state !== 'running' && typeof ctx.resume === 'function') {
      let timer = null
      await Promise.race([
        Promise.resolve(ctx.resume()).catch(() => {}),
        new Promise((resolve) => { timer = setTimeout(resolve, SOUND_UNLOCK_TIMEOUT_MS) }),
      ])
      clearTimeout(timer)
    }
    return ctx.state === 'running'
  } catch {
    return false
  }
}

/** Kısa iki tonlu uyarı sesi (~0,5 sn). Hazır değilse çalmaz, false döner. */
export function playAlarmTone() {
  if (!soundReady()) return false
  try {
    const now = ctx.currentTime
    const tone = (freq, start, dur) => {
      const osc = ctx.createOscillator()
      const gain = ctx.createGain()
      osc.type = 'sine'
      osc.frequency.setValueAtTime(freq, now + start)
      gain.gain.setValueAtTime(0.0001, now + start)
      gain.gain.exponentialRampToValueAtTime(0.25, now + start + 0.02)
      gain.gain.exponentialRampToValueAtTime(0.0001, now + start + dur)
      osc.connect(gain)
      gain.connect(ctx.destination)
      osc.start(now + start)
      osc.stop(now + start + dur + 0.02)
    }
    tone(880, 0, 0.18)
    tone(660, 0.24, 0.26)
    return true
  } catch {
    return false
  }
}

/** Ses bağlamını kapat (TV kapanırken). */
export function closeSound() {
  const c = ctx
  ctx = null
  try { c?.close?.()?.catch?.(() => {}) } catch { /* yoksay */ }
}
