import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  SOUND_UNLOCK_TIMEOUT_MS, closeSound, playAlarmTone, soundReady, soundSupported, unlockSound,
} from '../components/mydash/tvSound.js'

/* TV modu alarm sesi (P-D): Web Audio ile üretilir, yalnız bir kullanıcı hareketinden sonra açılır. */

function fakeAudio({ resumeOk = true, hang = false } = {}) {
  const created = { osc: 0 }
  class FakeCtx {
    constructor() { this.state = 'suspended'; this.currentTime = 0; this.destination = {}; FakeCtx.count += 1 }
    resume() {
      if (hang) return new Promise(() => {})
      if (resumeOk) this.state = 'running'
      return Promise.resolve()
    }
    close() { this.state = 'closed'; return Promise.resolve() }
    createOscillator() {
      created.osc += 1
      return { type: '', frequency: { setValueAtTime() {} }, connect() {}, start() {}, stop() {} }
    }
    createGain() { return { gain: { setValueAtTime() {}, exponentialRampToValueAtTime() {} }, connect() {} } }
  }
  FakeCtx.count = 0
  return { FakeCtx, created }
}

afterEach(() => {
  closeSound()
  delete window.AudioContext
  delete window.webkitAudioContext
  vi.useRealTimers()
})

describe('tvSound', () => {
  it('Web Audio yoksa desteklenmez, açılmaz, çalmaz', async () => {
    delete window.AudioContext
    expect(soundSupported()).toBe(false)
    expect(await unlockSound()).toBe(false)
    expect(soundReady()).toBe(false)
    expect(playAlarmTone()).toBe(false)
  })

  it('açılmadan önce çalmaz; kullanıcı hareketiyle açılınca iki ton çalar', async () => {
    const { FakeCtx, created } = fakeAudio()
    window.AudioContext = FakeCtx
    expect(soundSupported()).toBe(true)
    expect(playAlarmTone()).toBe(false)
    expect(created.osc).toBe(0)
    expect(await unlockSound()).toBe(true)
    expect(soundReady()).toBe(true)
    expect(playAlarmTone()).toBe(true)
    expect(created.osc).toBe(2)
  })

  it('tarayıcı izin vermezse (askıda kalır) false; çalma sessizce atlanır', async () => {
    const { FakeCtx } = fakeAudio({ resumeOk: false })
    window.AudioContext = FakeCtx
    expect(await unlockSound()).toBe(false)
    expect(playAlarmTone()).toBe(false)
  })

  it('resume takılırsa zaman aşımında döner (sınırsız bekleme yok)', async () => {
    vi.useFakeTimers()
    const { FakeCtx } = fakeAudio({ hang: true })
    window.AudioContext = FakeCtx
    const p = unlockSound()
    await vi.advanceTimersByTimeAsync(SOUND_UNLOCK_TIMEOUT_MS + 10)
    expect(await p).toBe(false)
  })

  it('closeSound bağlamı kapatır; sonraki açma yeni bağlam kurar', async () => {
    const { FakeCtx } = fakeAudio()
    window.webkitAudioContext = FakeCtx
    expect(await unlockSound()).toBe(true)
    closeSound()
    expect(soundReady()).toBe(false)
    expect(await unlockSound()).toBe(true)
    expect(FakeCtx.count).toBe(2)
  })
})
