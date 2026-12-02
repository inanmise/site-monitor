import { describe, it, expect, vi, afterEach } from 'vitest'
import { api } from '../api/client.js'

/**
 * Haftalık rapor karar / geri çekme gövdesi (inceleme LM1, 2026-11-26): açılan raporun sürümü `version` olarak gider —
 * rapor bu arada değiştiyse sunucu 409 WEEKLY_REPORT_STATE_CHANGED verir. Sürüm bilinmiyorsa (eski satır) ya da geçersizse
 * gövde gitmez (onay / geri çekme) ya da yalnız not gider (iade) — bugünkü istek baytları.
 */
const okFetch = () => vi.fn().mockResolvedValue({
  ok: true, status: 200, headers: { get: () => null }, json: async () => ({ success: true }),
})

describe('api.weeklyReports — sürüm gövdesi (LM1)', () => {
  const originalFetch = global.fetch
  afterEach(() => { global.fetch = originalFetch })

  it('onay ve geri çekme: tam sayı ≥ 0 sürüm gövdede; bilinmiyor / negatif / kesirli ise gövde yok', async () => {
    global.fetch = okFetch()
    await api.weeklyReports.approve(5, 3)
    await api.weeklyReports.withdraw(5, 0)
    await api.weeklyReports.approve(5, undefined)
    await api.weeklyReports.withdraw(5, -1)
    await api.weeklyReports.approve(5, 2.5)
    const calls = global.fetch.mock.calls
    expect(calls.map(([url]) => String(url).replace(/^.*\/api/, ''))).toEqual([
      '/weekly-reports/5/approve', '/weekly-reports/5/withdraw', '/weekly-reports/5/approve',
      '/weekly-reports/5/withdraw', '/weekly-reports/5/approve',
    ])
    expect(calls.map(([, o]) => o.method)).toEqual(['POST', 'POST', 'POST', 'POST', 'POST'])
    expect(calls.map(([, o]) => o.body)).toEqual(['{"version":3}', '{"version":0}', undefined, undefined, undefined])
  })

  it('iade: not her zaman; sürüm yalnız geçerliyse', async () => {
    global.fetch = okFetch()
    await api.weeklyReports.reject(5, 'Bölüm 2 eksik', 4)
    await api.weeklyReports.reject(5, 'Bölüm 2 eksik', undefined)
    expect(global.fetch.mock.calls.map(([, o]) => JSON.parse(o.body))).toEqual([
      { note: 'Bölüm 2 eksik', version: 4 }, { note: 'Bölüm 2 eksik' },
    ])
  })
})
