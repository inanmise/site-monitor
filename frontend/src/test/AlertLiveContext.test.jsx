import { describe, it, expect, vi, beforeEach } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { fireEvent, waitFor, renderHook, act } from '@testing-library/react'
import { render } from './test-utils.jsx'

// Alarm penceresinin canlı bağlamı (İ1 madde 2, 2026-12-03): "Şu an" kartı, "Şimdi kontrol et" (elle kural — alarm açmaz),
// aynı hedefte açık alarmlar, alarm anındaki arıza sınıfı. Bilinmeyen / okunamayan ASLA yeşil değildir.

const { apiMock } = vi.hoisted(() => ({
  apiMock: { admin: { getAlertLiveContext: vi.fn() }, monitoring: { triggerHttpCheck: vi.fn(), triggerPingCheck: vi.fn(), triggerScriptedCheck: vi.fn() } },
}))
vi.mock('../api/client', () => ({ api: apiMock, formatDate: (s) => s ?? '' }))
import { api } from '../api/client'
import {
  LIVE_TRIGGER, LIVE_TONE, alertExtraFrom, useAlertExtra, AlertLiveCard, AlertFailureClass, AlertRelatedOpen,
} from '../components/admin/alerts/AlertLiveContext.jsx'

const ALERT = { id: 7, domain: 'https://a.example.com', alert_type: 'HTTP_DOWN', alert_level: 'CRITICAL', resolved: false }
const RES = {
  success: true, resolved: false,
  monitor_ref: { name: 'Ana site', type: 'http', tab: 'http', monitor_id: 42 },
  live: { status: 'down', last_check_at: '2026-12-03T08:15:00', failure_label: 'Bağlantı reddedildi', error_short: 'Connection refused' },
  can_check: true,
  related_open: [{ id: 9, alert_type: 'HTTP_SLOW', alert_level: 'WARNING', created_at: '2026-12-03T08:00:00', acknowledged: true }],
  failure_class: { code: 'CONNECT_REFUSED', label: 'Bağlantı reddedildi', phase: 'Bağlantı', first_step: 'Hizmetin çalıştığını kontrol edin.' },
  confirm_info: { confirm_attempts: 3, recovery_interval_ms: 30000 },
}

beforeEach(() => { vi.clearAllMocks() })

describe('alertExtraFrom — sözleşme', () => {
  it('başarısız / eski sunucu → null (kartlar çizilmez)', () => {
    expect(alertExtraFrom(null)).toBeNull()
    expect(alertExtraFrom({ success: false, status: 404 })).toBeNull()
  })
  it('alanlar; okunamayan liste null (asla "yok" değil); etiketsiz arıza sınıfı yok sayılır', () => {
    const e = alertExtraFrom(RES)
    expect(e).toMatchObject({ resolved: false, hasLive: true, liveError: false, canCheck: true })
    expect(e.monitorRef).toEqual({ name: 'Ana site', type: 'http', tab: 'http', monitorId: 42 })
    expect(e.related).toHaveLength(1)
    expect(e.failureClass.label).toBe('Bağlantı reddedildi')
    const bare = alertExtraFrom({ success: true, failure_class: { code: 'X' } })
    expect(bare.related).toBeNull()
    expect(bare.failureClass).toBeNull()
    expect(bare.hasLive).toBe(false)
    expect(alertExtraFrom({ success: true, live_error: true })).toMatchObject({ hasLive: true, liveError: true, live: null })
  })
  it('KAPI: "Şimdi kontrol et" aileleri sunucunun AlertLiveContextService.checkable listesiyle aynı', () => {
    const src = readFileSync(resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/service/AlertLiveContextService.java'), 'utf8')
    const m = src.match(/public static boolean checkable\(String family\)[\s\S]*?case ([^-]+) -> true/)
    const server = m[1].split(',').map((s) => s.trim().replace(/"/g, '')).sort()
    expect(Object.keys(LIVE_TRIGGER).sort()).toEqual(server)
  })
  it('yalnız "up" yeşil; bilinmeyen / kontrol yok / "kontrol çalıştı" gri', () => {
    expect(LIVE_TONE.up.className).toMatch(/success/)
    for (const k of ['down', 'warn', 'unknown', 'none', 'ran']) expect(LIVE_TONE[k].className).not.toMatch(/success/)
  })
  it('KAPI: "kontrol çalıştı" durumu sunucunun AlertLiveContextService.STATUS_RAN sabitiyle aynı', () => {
    const src = readFileSync(resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/service/AlertLiveContextService.java'), 'utf8')
    const ran = src.match(/STATUS_RAN = "([a-z_]+)"/)[1]
    const ms = src.match(/KEY_RESPONSE_MS = "([a-z_]+)"/)[1]
    const days = src.match(/KEY_DAYS_LEFT = "([a-z_]+)"/)[1]
    expect(ran).toBe('ran')
    expect(Object.keys(LIVE_TONE)).toContain(ran)
    expect([ms, days]).toEqual(['response_ms', 'days_left'])
  })
})

describe('AlertLiveCard', () => {
  const extra = (over = {}) => alertExtraFrom({ ...RES, ...over })

  it('canlı bilgi yoksa hiçbir şey çizmez', () => {
    render(<AlertLiveCard alert={ALERT} extra={alertExtraFrom({ success: true })} />)
    expect(document.querySelector('[data-slot="alert-live"]')).toBeNull()
  })

  it('son kontrol başarısız: durum, zaman, hata türü, kısa hata; kontrol düğmesi', () => {
    render(<AlertLiveCard alert={ALERT} extra={extra()} />)
    const card = document.querySelector('[data-slot="alert-live"]')
    expect(card.getAttribute('data-status')).toBe('down')
    expect(card.querySelector('[data-slot="alert-live-failure"]').textContent).toContain('Bağlantı reddedildi')
    expect(card.querySelector('[data-slot="alert-live-error"]').textContent).toContain('Connection refused')
    expect(card.querySelector('[data-slot="alert-live-check"]')).not.toBeNull()
  })

  it('okunamadı → "okunamadı", gri — asla sağlıklı değil; kontrol yok → "henüz kontrol yok"', () => {
    const { rerender } = render(<AlertLiveCard alert={ALERT} extra={alertExtraFrom({ ...RES, live: null, live_error: true })} />)
    let card = document.querySelector('[data-slot="alert-live"]')
    expect(card.getAttribute('data-status')).toBe('unknown')
    expect(card.querySelector('[data-slot="alert-live-status"]').className).not.toMatch(/success/)
    expect(card.textContent).toMatch(/okunamadı|could not be read/i)
    rerender(<AlertLiveCard alert={ALERT} extra={extra({ live: { status: 'none' } })} />)
    card = document.querySelector('[data-slot="alert-live"]')
    expect(card.getAttribute('data-status')).toBe('none')
    expect(card.querySelector('[data-slot="alert-live-status"]').className).not.toMatch(/success/)
  })

  it('kontrol düğmesi: can_check yok, izleme kimliği yok, desteklenmeyen tür ya da çözülmüş alarmda çizilmez', () => {
    const { rerender } = render(<AlertLiveCard alert={ALERT} extra={extra({ can_check: false })} />)
    expect(document.querySelector('[data-slot="alert-live-check"]')).toBeNull()
    rerender(<AlertLiveCard alert={ALERT} extra={extra({ monitor_ref: { name: 'Ana site', type: 'http', tab: 'http' } })} />)
    expect(document.querySelector('[data-slot="alert-live-check"]')).toBeNull()
    rerender(<AlertLiveCard alert={ALERT} extra={extra({ monitor_ref: { name: 'x.example.com', type: 'cert', tab: 'dashboard', monitor_id: 3 } })} />)
    expect(document.querySelector('[data-slot="alert-live-check"]')).toBeNull()
    rerender(<AlertLiveCard alert={{ ...ALERT, resolved: true }} extra={extra()} />)
    expect(document.querySelector('[data-slot="alert-live-check"]')).toBeNull()
    rerender(<AlertLiveCard alert={ALERT} extra={extra({ resolved: true })} />)
    expect(document.querySelector('[data-slot="alert-live-check"]')).toBeNull()
    expect(document.querySelector('[data-slot="alert-live-closed"]')).not.toBeNull()
  })

  it('Şimdi kontrol et: türün MEVCUT elle kontrol ucu; başarı → yeniden oku; hata → sunucu metni', async () => {
    const onChecked = vi.fn()
    api.monitoring.triggerHttpCheck.mockResolvedValueOnce({ success: true })
    render(<AlertLiveCard alert={ALERT} extra={extra()} onChecked={onChecked} />)
    fireEvent.click(document.querySelector('[data-slot="alert-live-check"]'))
    await waitFor(() => expect(onChecked).toHaveBeenCalledTimes(1))
    expect(api.monitoring.triggerHttpCheck).toHaveBeenCalledWith(42)
    expect(document.querySelector('[data-slot="alert-live-result"]').getAttribute('data-ok')).toBe('true')
    api.monitoring.triggerHttpCheck.mockResolvedValueOnce({ success: false, error: 'Bu izlemeyi çalıştırma izniniz yok' })
    fireEvent.click(document.querySelector('[data-slot="alert-live-check"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="alert-live-result"]').getAttribute('data-ok')).toBe('false'))
    expect(document.querySelector('[data-slot="alert-live-result"]').textContent).toContain('izniniz yok')
    expect(onChecked).toHaveBeenCalledTimes(1)
  })

  it('StrictMode (geliştirme sunucusu): bağla-çöz-bağla sonrası yanıt uygulanır, düğme "kontrol ediliyor"da kalmaz', async () => {
    const onChecked = vi.fn()
    api.monitoring.triggerHttpCheck.mockResolvedValueOnce({ success: true })
    render(<AlertLiveCard alert={ALERT} extra={extra()} onChecked={onChecked} />, { reactStrictMode: true })
    const btn = document.querySelector('[data-slot="alert-live-check"]')
    fireEvent.click(btn)
    await waitFor(() => expect(onChecked).toHaveBeenCalledTimes(1))
    expect(document.querySelector('[data-slot="alert-live-result"]').getAttribute('data-ok')).toBe('true')
    expect(document.querySelector('[data-slot="alert-live-check"]').disabled).toBe(false)
  })

  it('M1: kesinti olmayan tür → "kontrol çalıştı" (nötr, asla yeşil / sağlıklı değil) + türün değeri', () => {
    const slow = { ...ALERT, alert_type: 'HTTP_SLOW' }
    const { rerender } = render(<AlertLiveCard alert={slow} extra={extra({ live: { status: 'ran', last_check_at: '2026-12-03T08:15:00', response_ms: 1834.6 } })} />)
    let card = document.querySelector('[data-slot="alert-live"]')
    expect(card.getAttribute('data-status')).toBe('ran')
    const badge = card.querySelector('[data-slot="alert-live-status"]')
    expect(badge.className).not.toMatch(/success/)
    expect(badge.textContent).toMatch(/Kontrol çalıştı|Check ran/)
    expect(badge.textContent).not.toMatch(/sağlıklı|healthy/i)
    expect(card.querySelector('[data-slot="alert-live-ran-hint"]')).not.toBeNull()
    expect(card.querySelector('[data-slot="alert-live-response"]').textContent).toContain('1835 ms')
    expect(card.querySelector('[data-slot="alert-live-days"]')).toBeNull()
    // Süre dolumu: kalan gün; geçmişte → "N gün önce doldu" (eksi sayı basılmaz)
    rerender(<AlertLiveCard alert={{ ...ALERT, alert_type: 'DOMAIN_EXPIRY' }} extra={extra({ live: { status: 'ran', days_left: 12 } })} />)
    card = document.querySelector('[data-slot="alert-live"]')
    expect(card.querySelector('[data-slot="alert-live-days"]').textContent).toMatch(/12/)
    expect(card.querySelector('[data-slot="alert-live-response"]')).toBeNull()
    rerender(<AlertLiveCard alert={{ ...ALERT, alert_type: 'DOMAIN_EXPIRY' }} extra={extra({ live: { status: 'ran', days_left: -3 } })} />)
    expect(document.querySelector('[data-slot="alert-live-days"]').textContent).toMatch(/3/)
    expect(document.querySelector('[data-slot="alert-live-days"]').textContent).not.toMatch(/-3/)
    // Bilinmeyen bir durum kodu da yeşil değil, ham anahtar basılmaz
    rerender(<AlertLiveCard alert={ALERT} extra={extra({ live: { status: 'weird' } })} />)
    card = document.querySelector('[data-slot="alert-live"]')
    expect(card.querySelector('[data-slot="alert-live-status"]').className).not.toMatch(/success/)
    expect(card.textContent).not.toMatch(/alh\.live/)
  })

  it('L4: sentetik kontrol yalnız sıraya alındıysa "sıraya alındı" der, "tamamlandı" demez; atlandıysa sebebi (başarısız)', async () => {
    const onChecked = vi.fn()
    const k6 = extra({ monitor_ref: { name: 'Giriş akışı', type: 'scripted', tab: 'scripted', monitor_id: 8 } })
    api.monitoring.triggerScriptedCheck.mockResolvedValueOnce({ success: true, data: { queued: true } })
    render(<AlertLiveCard alert={{ ...ALERT, alert_type: 'SCRIPTED_FAIL' }} extra={k6} onChecked={onChecked} />)
    fireEvent.click(document.querySelector('[data-slot="alert-live-check"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="alert-live-result"]')).not.toBeNull())
    let res = document.querySelector('[data-slot="alert-live-result"]')
    expect(res.getAttribute('data-queued')).toBe('true')
    expect(res.textContent).toMatch(/sıraya alındı|queued/i)
    expect(res.textContent).not.toMatch(/tamamlandı|Check done/i)
    expect(onChecked).not.toHaveBeenCalled()
    api.monitoring.triggerScriptedCheck.mockResolvedValueOnce({ success: true, data: { skipped: true, skipped_reason: 'k6 havuzu dolu' } })
    fireEvent.click(document.querySelector('[data-slot="alert-live-check"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="alert-live-result"]').getAttribute('data-ok')).toBe('false'))
    res = document.querySelector('[data-slot="alert-live-result"]')
    expect(res.textContent).toContain('k6 havuzu dolu')
    expect(res.textContent).not.toMatch(/tamamlandı|Check done/i)
    expect(onChecked).not.toHaveBeenCalled()
  })

  it('çift tıklama tek istek', async () => {
    let done
    api.monitoring.triggerHttpCheck.mockReturnValueOnce(new Promise((r) => { done = r }))
    render(<AlertLiveCard alert={ALERT} extra={extra()} />)
    const btn = document.querySelector('[data-slot="alert-live-check"]')
    fireEvent.click(btn)
    fireEvent.click(btn)
    expect(api.monitoring.triggerHttpCheck).toHaveBeenCalledTimes(1)
    await act(async () => { done({ success: true }) })
  })
})

describe('arıza sınıfı ve aynı hedefte açık alarmlar', () => {
  it('arıza sınıfı: etiket + aşama + ilk adım; yoksa hiçbir şey', () => {
    const { rerender } = render(<AlertFailureClass extra={alertExtraFrom(RES)} />)
    const el = document.querySelector('[data-slot="alert-failure-class"]')
    expect(el.textContent).toContain('Bağlantı reddedildi (Bağlantı)')
    expect(el.textContent).toContain('Hizmetin çalıştığını kontrol edin.')
    rerender(<AlertFailureClass extra={alertExtraFrom({ success: true })} />)
    expect(document.querySelector('[data-slot="alert-failure-class"]')).toBeNull()
  })
  it('açık alarmlar listesi; boş ya da okunamadı → çizilmez', () => {
    const { rerender } = render(<AlertRelatedOpen extra={alertExtraFrom(RES)} domain={ALERT.domain} />)
    expect(document.querySelectorAll('[data-slot="alert-related-item"]')).toHaveLength(1)
    expect(document.querySelector('[data-slot="alert-related-item"] a').getAttribute('href')).toContain('9')
    rerender(<AlertRelatedOpen extra={alertExtraFrom({ ...RES, related_open: [] })} domain={ALERT.domain} />)
    expect(document.querySelector('[data-slot="alert-related-open"]')).toBeNull()
    rerender(<AlertRelatedOpen extra={alertExtraFrom({ success: true })} domain={ALERT.domain} />)
    expect(document.querySelector('[data-slot="alert-related-open"]')).toBeNull()
  })
})

describe('useAlertExtra — sıra güvenliği', () => {
  it('alarm değişince eski yanıt uygulanmaz; okunamazsa failed (kartsız); yenilemede hata eski veriyi korur', async () => {
    let first
    api.admin.getAlertLiveContext.mockReturnValueOnce(new Promise((r) => { first = r }))
    api.admin.getAlertLiveContext.mockResolvedValueOnce({ ...RES, live: { status: 'up' } })
    const { result, rerender } = renderHook(({ id }) => useAlertExtra(id), { initialProps: { id: 1 } })
    rerender({ id: 2 })
    await waitFor(() => expect(result.current.status).toBe('ok'))
    await act(async () => { first({ ...RES, live: { status: 'down' } }) })
    expect(result.current.id).toBe(2)
    expect(result.current.extra.live.status).toBe('up')
    api.admin.getAlertLiveContext.mockResolvedValueOnce({ success: false, status: 500 })
    act(() => result.current.reload())
    await waitFor(() => expect(result.current.refreshFailed).toBe(true))
    expect(result.current.extra.live.status).toBe('up')
    api.admin.getAlertLiveContext.mockResolvedValueOnce({ success: false, status: 404 })
    rerender({ id: 3 })
    await waitFor(() => expect(result.current.status).toBe('failed'))
    expect(result.current.extra).toBeNull()
  })
})
