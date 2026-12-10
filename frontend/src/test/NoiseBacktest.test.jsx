import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'
import { readJavaMain } from './helpers/javaTable.js'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', async () => {
  const actual = await vi.importActual('../api/client')
  return { ...actual, api: withApiFallback({ admin: { getAlertNoise: vi.fn(), getAlertNoiseSlot: vi.fn(), noiseBacktest: vi.fn() } }) }
})
vi.mock('../hooks/use-mobile.js', () => ({ useIsMobile: () => false }))
import { api } from '../api/client'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import AlertNoisePanel from '../components/admin/AlertNoisePanel.jsx'
import NoiseBacktestDialog from '../components/admin/alerts/NoiseBacktestDialog.jsx'
import {
  BACKTEST_TYPES, LIMITS, NOT_FOUND_CODE, appliedView, canBacktest, candidateBody, deltaTone, durationParts, failureKind,
  monitoringReadDenied, signedPct,
} from '../components/admin/alerts/noiseBacktestModel.js'

/**
 * Gürültü önerisi geri-testi + "uygulandı" bilgisi (R3 Öneri 12 / 8, 2026-12-10).
 */
const SUG = { code: 'FLAPPING', severity: 'HIGH', title_key: 'noise.sug.FLAPPING', target: 'https://flap.example.com/çok/uzun/bir/yol/adı/olan/hedef',
  type: 'HTTP_DOWN', monitor_type: 'http', team_id: 1, team_name: 'Ödeme', count: 9, params: [9, 3.5],
  action: { kind: 'open_monitor', tab: 'http', params: { q: 'flap.example.com' } } }

const RESULT = {
  approximate: true, rows: 1200, days: 30, truncated: false,
  confirm: {
    episodes: 12,
    current: { attempts: 3, interval_seconds: 30, wait_seconds: 90, episodes: 12, alarms: 9, uncertain: 2 },
    candidate: { attempts: 6, interval_seconds: 60, wait_seconds: 360, episodes: 12, alarms: 3, uncertain: 0 },
    extra_delay_seconds: 270,
    missed_short: { count: 6, longest_seconds: 300, uncertain: 0 },
  },
  slow: { supported: true, current_threshold_ms: 1000, candidate_threshold_ms: 2000,
    current: { alarms: 4, uncertain: 0 }, candidate: { alarms: 1, uncertain: 1 } },
}

describe('noiseBacktestModel', () => {
  it('türler ve sınırlar Java ile aynı', () => {
    const src = readJavaMain('service/AlertNoiseBacktestService.java')
    const m = src.match(/TYPES = List\.of\(([^)]*)\)/)
    expect(m[1].split(',').map((x) => x.trim().replace(/"/g, ''))).toEqual(BACKTEST_TYPES)
    expect(src).toContain(`CANDIDATE_MAX_ATTEMPTS = ${LIMITS.maxAttempts};`)
    expect(src).toContain(`MIN_INTERVAL_S = ${LIMITS.minInterval}, MAX_INTERVAL_S = ${LIMITS.maxInterval};`)
    expect(src).toMatch(new RegExp(`MAX_SLOW_MS = ${String(LIMITS.maxSlow).replace(/(\d)(?=(\d{3})+$)/g, '$1_')};`))
    expect(readJavaMain('controller/AlertNoiseBacktestController.java')).toContain(`"${NOT_FOUND_CODE}"`)
  })

  it('canBacktest: kod + tür + hedef', () => {
    expect(canBacktest(SUG)).toBe(true)
    expect(canBacktest({ ...SUG, code: 'REPEAT_SAME_TARGET' })).toBe(false)
    expect(canBacktest({ ...SUG, monitor_type: 'dns' })).toBe(false)
    expect(canBacktest({ ...SUG, target: ' ' })).toBe(false)
    expect(canBacktest({ ...SUG, code: 'SLOW_THRESHOLD_TIGHT', monitor_type: 'pagespeed' })).toBe(true)
  })

  it('monitoringReadDenied: yalnız yüklü snapshot kaynağı taşıyıp view kapalıysa', () => {
    const p = (perms, loaded = true) => ({ loaded, perms, canView: (r) => Boolean(perms?.[r]?.view) })
    expect(monitoringReadDenied(p({ 'monitoring.read': { view: false } }))).toBe(true)
    expect(monitoringReadDenied(p({ 'monitoring.read': { view: true } }))).toBe(false)
    expect(monitoringReadDenied(p({}))).toBe(false)
    expect(monitoringReadDenied(p({ 'monitoring.read': { view: false } }, false))).toBe(false)
  })

  it('candidateBody: boş = şimdiki (gönderilmez), katı tam sayı ve sınırlar', () => {
    expect(candidateBody({})).toEqual({ errors: {}, body: {} })
    expect(candidateBody({ attempts: '5', interval: '60', slow: '2000' }).body).toEqual({ confirm_attempts: 5, confirm_interval_seconds: 60, slow_threshold_ms: 2000 })
    expect(Object.keys(candidateBody({ attempts: '11', interval: '4', slow: '0' }).errors)).toEqual(['confirm_attempts', 'confirm_interval_seconds', 'slow_threshold_ms'])
    expect(candidateBody({ attempts: '2.5' }).errors.confirm_attempts).toBeTruthy()
    expect(candidateBody({ slow: 'x' }, { slowSupported: false }).errors).toEqual({})
  })

  it('failureKind: izleme yok / eski sunucu / yoğun / alan / diğer', () => {
    expect(failureKind({ success: true })).toBeNull()
    expect(failureKind({ success: false, status: 404, code: NOT_FOUND_CODE })).toBe('not_found')
    expect(failureKind({ success: false, status: 404, code: 'NOT_FOUND' })).toBe('unsupported')
    expect(failureKind({ success: false, status: 405 })).toBe('unsupported')
    expect(failureKind({ success: false, status: 429, code: 'RATE_LIMITED' })).toBe('busy')
    expect(failureKind({ success: false, status: 400 })).toBe('invalid')
    expect(failureKind({ success: false, status: 503 })).toBe('failed')
    expect(failureKind({ success: false, status: 0 })).toBe('failed')
  })

  it('appliedView: yüzde yalnız sunucu verdiyse; erken / okunamaz', () => {
    expect(appliedView({})).toBeNull()
    expect(appliedView({ applied_unavailable: true })).toEqual({ state: 'unavailable' })
    const m = appliedView({ applied: { at: '2026-12-06T12:00:00', state: 'measured', change_pct: -60, before: 10, after: 4, window_hours: 84 } })
    expect(m).toMatchObject({ state: 'measured', pct: -60, tone: 'better', before: 10, after: 4, windowHours: 84 })
    const e = appliedView({ applied: { at: '2026-12-06T12:00:00', state: 'early', change_pct: null, before: 1, after: 0, window_hours: 10 } })
    expect(e).toMatchObject({ state: 'early', pct: null, tone: 'neutral' })
    // sunucu "measured" dese bile yüzde yoksa uydurma yok
    expect(appliedView({ applied: { at: 'x', state: 'measured', change_pct: null } }).state).toBe('early')
    expect(signedPct(-60, 'tr')).toBe('−%60')
    expect(signedPct(25, 'en')).toBe('+25%')
    expect(signedPct(null, 'tr')).toBeNull()
  })

  it('deltaTone ve durationParts', () => {
    expect(deltaTone(9, 3)).toBe('better')
    expect(deltaTone(3, 9)).toBe('worse')
    expect(deltaTone(3, 3)).toBe('same')
    expect(deltaTone(null, 3)).toBeNull()
    expect(durationParts(300)).toEqual({ key: 'noise.bt.unit.min', n: 5 })
    expect(durationParts(90)).toEqual({ key: 'noise.bt.unit.ms', n: 1, m: 30 })
    expect(durationParts(7200)).toEqual({ key: 'noise.bt.unit.h', n: 2 })
    expect(durationParts(45)).toEqual({ key: 'noise.bt.unit.s', n: 45 })
    expect(durationParts(null)).toBeNull()
  })
})

describe('NoiseBacktestDialog', () => {
  beforeEach(() => { vi.clearAllMocks(); api.admin.noiseBacktest.mockReset(); localStorage.clear(); sessionStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') })

  it('açılışta şimdiki ayarla koşar; sonuç kutucukları, yaklaşık rozeti ve yöntem notu', async () => {
    api.admin.noiseBacktest.mockResolvedValue({ success: true, data: RESULT })
    render(<NoiseBacktestDialog open onOpenChange={() => {}} suggestion={SUG} />)
    await waitFor(() => expect(api.admin.noiseBacktest).toHaveBeenCalledTimes(1))
    expect(api.admin.noiseBacktest.mock.calls[0][0]).toEqual({ monitor_type: 'http', target: SUG.target })
    await screen.findByText('1200 kontrol satırı okundu.', { exact: false })
    expect(screen.getByText('Yaklaşık')).toBeInTheDocument()
    expect(document.querySelector('[data-slot="noise-bt-method"]').textContent).toMatch(/yaklaşıktır/)
    const cur = document.querySelector('[data-slot="noise-bt-cur"]')
    expect(cur.textContent).toContain('9')
    expect(cur.textContent).toContain('ayrıca 2 belirsiz')
    expect(document.querySelector('[data-slot="noise-bt-cand"]').dataset.tone).toBe('better')
    expect(document.querySelector('[data-slot="noise-bt-delay"]').textContent).toContain('+4 dk 30 sn')
    expect(document.querySelector('[data-slot="noise-bt-missed"]').textContent).toMatch(/6.*en uzunu 5 dk/)
    expect(document.querySelector('[data-slot="noise-bt-slow-cand"]').textContent).toContain('2000 ms')
  })

  it('aday değerler gönderilir; geçersiz değer alan altında, istek gitmez', async () => {
    api.admin.noiseBacktest.mockResolvedValue({ success: true, data: RESULT })
    render(<NoiseBacktestDialog open onOpenChange={() => {}} suggestion={SUG} />)
    await waitFor(() => expect(api.admin.noiseBacktest).toHaveBeenCalledTimes(1))
    await screen.findByText('1200 kontrol satırı okundu.', { exact: false })
    fireEvent.change(screen.getByLabelText('Aday teyit sayısı'), { target: { value: '15' } })
    fireEvent.click(screen.getByRole('button', { name: 'Geri-test et' }))
    expect(await screen.findByText('Teyit sayısı 0 ile 10 arasında bir tam sayı olmalı.')).toBeInTheDocument()
    expect(api.admin.noiseBacktest).toHaveBeenCalledTimes(1)
    fireEvent.change(screen.getByLabelText('Aday teyit sayısı'), { target: { value: '6' } })
    fireEvent.change(screen.getByLabelText('Aday teyit aralığı (sn)'), { target: { value: '60' } })
    fireEvent.change(screen.getByLabelText('Aday yavaşlık eşiği (ms)'), { target: { value: '2000' } })
    fireEvent.click(screen.getByRole('button', { name: 'Geri-test et' }))
    await waitFor(() => expect(api.admin.noiseBacktest).toHaveBeenCalledTimes(2))
    expect(api.admin.noiseBacktest.mock.calls[1][0]).toEqual({ monitor_type: 'http', target: SUG.target,
      confirm_attempts: 6, confirm_interval_seconds: 60, slow_threshold_ms: 2000 })
  })

  it('ping: yavaşlık alanı yok, sonuçta desteklenmiyor notu', async () => {
    api.admin.noiseBacktest.mockResolvedValue({ success: true, data: { ...RESULT, slow: { supported: false } } })
    render(<NoiseBacktestDialog open onOpenChange={() => {}} suggestion={{ ...SUG, monitor_type: 'ping', type: 'PING_DOWN' }} />)
    await screen.findByText(/taban yüzdesiyle/)
    expect(screen.queryByLabelText('Aday yavaşlık eşiği (ms)')).toBeNull()
  })

  it('izleme bulunamadı (kendi kodu) ile eski sunucu (404 / 405) ayrı söylenir; okunamaz = yeniden dene, asla 0', async () => {
    api.admin.noiseBacktest.mockResolvedValueOnce({ success: false, status: 404, code: NOT_FOUND_CODE, error: 'x' })
    const { unmount } = render(<NoiseBacktestDialog open onOpenChange={() => {}} suggestion={SUG} />)
    await screen.findByText(/görebildiğiniz bir izleme bulunamadı/)
    unmount()
    api.admin.noiseBacktest.mockResolvedValueOnce({ success: false, status: 404, code: 'NOT_FOUND' })
    const r2 = render(<NoiseBacktestDialog open onOpenChange={() => {}} suggestion={SUG} />)
    await screen.findByText(/sürümü geri-testi henüz desteklemiyor/)
    r2.unmount()
    api.admin.noiseBacktest.mockResolvedValueOnce({ success: false, status: 503, code: 'DB_UNAVAILABLE' })
    render(<NoiseBacktestDialog open onOpenChange={() => {}} suggestion={SUG} />)
    await screen.findByText(/Geri-test yapılamadı/)
    expect(document.querySelector('[data-slot="noise-bt-results"]')).toBeNull()
    api.admin.noiseBacktest.mockResolvedValueOnce({ success: true, data: RESULT })
    fireEvent.click(screen.getByRole('button', { name: 'Yeniden dene' }))
    await screen.findByText('1200 kontrol satırı okundu.', { exact: false })
  })

  it('429 yoğun: bilgi tonu, önceki sonuç korunur; sunucu alan hatası alanın altında', async () => {
    api.admin.noiseBacktest.mockResolvedValueOnce({ success: true, data: RESULT })
    render(<NoiseBacktestDialog open onOpenChange={() => {}} suggestion={SUG} />)
    await screen.findByText('1200 kontrol satırı okundu.', { exact: false })
    api.admin.noiseBacktest.mockResolvedValueOnce({ success: false, status: 429, code: 'NOISE_BACKTEST_BUSY', error: 'Yoğun.' })
    fireEvent.click(screen.getByRole('button', { name: 'Geri-test et' }))
    await screen.findByText(/şu an yoğun/)
    expect(document.querySelector('[data-slot="noise-bt-results"]')).not.toBeNull()
    api.admin.noiseBacktest.mockResolvedValueOnce({ success: false, status: 400, code: 'VALIDATION_FAILED',
      fields: { confirm_interval_seconds: 'Sunucu: aralık hatalı.' } })
    fireEvent.click(screen.getByRole('button', { name: 'Geri-test et' }))
    expect(await screen.findByText('Sunucu: aralık hatalı.')).toBeInTheDocument()
  })

  it('kapatılınca geç gelen eski yanıt yeni açılışın üzerine yazmaz (sıra koruması + iptal)', async () => {
    let resolveFirst, firstSignal
    api.admin.noiseBacktest.mockImplementationOnce((_b, opts) => { firstSignal = opts?.signal; return new Promise((r) => { resolveFirst = r }) })
    api.admin.noiseBacktest.mockResolvedValueOnce({ success: true, data: { ...RESULT, rows: 77 } })
    const { rerender } = render(<NoiseBacktestDialog open onOpenChange={() => {}} suggestion={SUG} />)
    await waitFor(() => expect(api.admin.noiseBacktest).toHaveBeenCalledTimes(1))
    rerender(<NoiseBacktestDialog open={false} onOpenChange={() => {}} suggestion={SUG} />)
    expect(firstSignal?.aborted).toBe(true)
    rerender(<NoiseBacktestDialog open onOpenChange={() => {}} suggestion={SUG} />)
    await screen.findByText('77 kontrol satırı okundu.', { exact: false })
    resolveFirst({ success: true, data: RESULT })
    await new Promise((r) => setTimeout(r, 20))
    expect(screen.queryByText('1200 kontrol satırı okundu.', { exact: false })).toBeNull()
  })
})

describe('AlertNoisePanel — geri-test düğmesi ve uygulandı bilgisi', () => {
  beforeEach(() => { vi.clearAllMocks(); api.admin.noiseBacktest.mockReset(); localStorage.clear(); sessionStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') })
  const rows = Array.from({ length: 7 }, () => Array(24).fill(0))
  const base = { days: 7, total: 12, critical: 0, distinct_targets: 1, top: [], flapping: [], heat: { rows, peak: 0 }, hours: [], by_type: [], teams: [], team_options: [] }
  const openPanel = () => fireEvent.click(screen.getByRole('button', { name: /Gürültü analizi|Noise analysis/ }))

  it('uygun öneride "Geri-test" açılır; hedef sarılır (kesilmez); uygulandı · alarm −%60 ve "henüz erken"', async () => {
    api.admin.getAlertNoise.mockResolvedValue({ success: true, data: { ...base, suggestions: [
      { ...SUG, applied: { at: '2026-12-06T12:00:00', state: 'measured', change_pct: -60, before: 10, after: 4, window_hours: 84, monitor_id: 1, monitor_type: 'http' } },
      { ...SUG, code: 'SHORT_OUTAGES', target: 'b.example.com', title_key: 'noise.sug.SHORT_OUTAGES', params: [4, 2],
        applied: { at: '2026-12-09T12:00:00', state: 'early', change_pct: null, before: 1, after: 0, window_hours: 20 } },
      { ...SUG, code: 'REPEAT_SAME_TARGET', target: 'c.example.com', title_key: 'noise.sug.REPEAT_SAME_TARGET', params: [8, 7], applied_unavailable: true },
    ] } })
    api.admin.noiseBacktest.mockResolvedValue({ success: true, data: RESULT })
    render(<AlertNoisePanel onPickDomain={vi.fn()} />)
    openPanel()
    await waitFor(() => expect(document.querySelectorAll('[data-slot="noise-suggestion"]').length).toBe(3))
    const [first, second, third] = document.querySelectorAll('[data-slot="noise-suggestion"]')
    const target = first.querySelector('[data-slot="noise-suggestion-target"]')
    expect(target.className).not.toMatch(/truncate/)
    expect(within(first).getByText(/Uygulandı · alarm −%60/)).toBeInTheDocument()
    expect(first.querySelector('[data-slot="noise-applied-detail"]').textContent).toMatch(/84 saatte 10, sonraki 84 saatte 4 alarm/)
    expect(within(second).getByText('Uygulandı · henüz erken')).toBeInTheDocument()
    expect(second.textContent).not.toMatch(/%/)
    expect(third.querySelector('[data-slot="noise-applied"]').dataset.state).toBe('unavailable')
    expect(third.querySelector('[data-slot="noise-suggestion-backtest"]')).toBeNull()   // REPEAT_SAME_TARGET
    fireEvent.click(within(first).getByRole('button', { name: 'Geri-test' }))
    await screen.findByText('1200 kontrol satırı okundu.', { exact: false })
    expect(api.admin.noiseBacktest).toHaveBeenCalledWith({ monitor_type: 'http', target: SUG.target }, expect.anything())
  })
})
