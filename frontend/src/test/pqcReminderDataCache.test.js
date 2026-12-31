// Kuantum K-D inceleme (2026-12-31): "Hatırlatma oluştur" düğmelerinin paylaştığı /api/reminders kopyası.
// Kural: başarılı yanıt kişi başına 60 sn; aynı anda gelen tıklamalar tek isteği paylaşır; hata / zaman aşımı saklanmaz;
// kayıt değişince ve oturum sıfırlanınca silinir; iptali dinlemeyen okuyucu bile sınırsız bekletemez.
import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { REMINDER_DATA_TTL_MS, invalidateReminderData, readReminderData } from '../components/pqc/roadmap/reminderDataCache.js'
import { claimPersonalStorage, clearPersonalStorage } from '../utils/personalStorage.js'
import { emitSessionReset } from '../utils/sessionResetBus.js'

const ok = (n = 1) => ({ success: true, data: { teams: [{ id: n, can_write: true }], can_personal: true } })

describe('hatırlatma verisi paylaşılan kopyası', () => {
  beforeEach(() => {
    invalidateReminderData()
    clearPersonalStorage()
    claimPersonalStorage('kisi.a')
  })
  afterEach(() => {
    vi.useRealTimers()
    invalidateReminderData()
    clearPersonalStorage()
  })

  it('başarılı yanıt süre dolana dek yeniden okunmaz, sonra okunur', async () => {
    let now = 1_000_000
    const read = vi.fn(async () => ok())
    const first = await readReminderData(read, { timeoutMs: 5000, nowMs: () => now })
    expect(first.fromCache).toBe(false)
    expect(first.res.success).toBe(true)
    now += REMINDER_DATA_TTL_MS - 1
    const second = await readReminderData(read, { timeoutMs: 5000, nowMs: () => now })
    expect(second.fromCache).toBe(true)
    expect(second.res.data.teams[0].id).toBe(1)
    expect(read).toHaveBeenCalledTimes(1)
    now += 2
    const third = await readReminderData(read, { timeoutMs: 5000, nowMs: () => now })
    expect(third.fromCache).toBe(false)
    expect(read).toHaveBeenCalledTimes(2)
  })

  it('aynı anda gelen iki tıklama tek isteği paylaşır', async () => {
    let resolve
    const read = vi.fn(() => new Promise((r) => { resolve = r }))
    const p1 = readReminderData(read, { timeoutMs: 5000 })
    const p2 = readReminderData(read, { timeoutMs: 5000 })
    resolve(ok())
    const [a, b] = await Promise.all([p1, p2])
    expect(read).toHaveBeenCalledTimes(1)
    expect(a.res.success).toBe(true)
    expect(b.res.success).toBe(true)
  })

  it('hata saklanmaz: bir sonraki tıklama yeniden okur', async () => {
    const read = vi.fn()
      .mockResolvedValueOnce({ success: false, status: 500, error: 'x' })
      .mockResolvedValueOnce(ok())
    const a = await readReminderData(read, { timeoutMs: 5000 })
    expect(a.res.success).toBe(false)
    expect(a.timedOut).toBe(false)
    const b = await readReminderData(read, { timeoutMs: 5000 })
    expect(b.res.success).toBe(true)
    expect(read).toHaveBeenCalledTimes(2)
  })

  it('kayıt değişince (invalidate) kopya düşer ve süren okumanın sonucu saklanmaz', async () => {
    let resolve
    const read = vi.fn(() => new Promise((r) => { resolve = r }))
    const p = readReminderData(read, { timeoutMs: 5000 })
    invalidateReminderData()
    resolve(ok(1))
    expect((await p).res.success).toBe(true)
    const again = vi.fn(async () => ok(2))
    const next = await readReminderData(again, { timeoutMs: 5000 })
    expect(next.fromCache).toBe(false)
    expect(next.res.data.teams[0].id).toBe(2)
    expect(again).toHaveBeenCalledTimes(1)
  })

  it('başka kişi kopyayı göremez; oturum sıfırlanınca kopya silinir', async () => {
    const read = vi.fn(async () => ok(1))
    await readReminderData(read, { timeoutMs: 5000 })
    claimPersonalStorage('kisi.b')
    const other = vi.fn(async () => ok(7))
    const b = await readReminderData(other, { timeoutMs: 5000 })
    expect(b.fromCache).toBe(false)
    expect(b.res.data.teams[0].id).toBe(7)
    emitSessionReset()
    const after = vi.fn(async () => ok(8))
    const c = await readReminderData(after, { timeoutMs: 5000 })
    expect(c.fromCache).toBe(false)
    expect(after).toHaveBeenCalledTimes(1)
  })

  it('iptal sinyali verilir; iptali dinlemeyen okuyucu bile sınırdan sonra zaman aşımı sayılır ve saklanmaz', async () => {
    vi.useFakeTimers()
    let seenSignal = null
    const read = vi.fn((signal) => { seenSignal = signal; return new Promise(() => {}) })
    const p = readReminderData(read, { timeoutMs: 2000 })
    await vi.advanceTimersByTimeAsync(2000)
    expect(seenSignal.aborted).toBe(true)
    await vi.advanceTimersByTimeAsync(1000)
    const r = await p
    expect(r.timedOut).toBe(true)
    expect(r.res.success).toBe(false)
    vi.useRealTimers()
    const next = vi.fn(async () => ok())
    const n = await readReminderData(next, { timeoutMs: 5000 })
    expect(n.fromCache).toBe(false)
    expect(next).toHaveBeenCalledTimes(1)
  })
})
