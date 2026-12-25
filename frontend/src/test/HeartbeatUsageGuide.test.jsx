import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, act } from './test-utils.jsx'
import { restoreRealTimers } from './helpers/fakeTimers.js'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '', formatDateSec: (s) => (s ? `exact:${s}` : ''), formatDateOnly: (s) => s ?? '',
  api: withApiFallback({ monitoring: { revealHeartbeatKey: vi.fn(), revokePreviousHeartbeatKey: vi.fn() } }),
}))
// Telefon kipi (jsdom medya sorgusu görmez → kanca mock'lanır)
const mobile = vi.hoisted(() => ({ on: false }))
vi.mock('../hooks/use-mobile.js', () => ({ useIsMobile: () => mobile.on }))
import { api } from '../api/client'
import HeartbeatExamples from '../components/heartbeat/HeartbeatExamples.jsx'
import HeartbeatGuideButton from '../components/heartbeat/HeartbeatGuideButton.jsx'
import HeartbeatUsageGuide, { GUIDE_SECTIONS } from '../components/heartbeat/HeartbeatUsageGuide.jsx'
import HeartbeatConnectionTab from '../components/heartbeat/HeartbeatConnectionTab.jsx'
import { KEY_REVEAL_TTL_MS, revealKeyIdentity, revealOutcome } from '../components/heartbeat/HeartbeatKeyReveal.jsx'
import {
  EXAMPLE_GROUPS, EXAMPLE_IDS, EXAMPLE_PREF_BASE, GUIDE_RESPONSES, PLACEHOLDER_URL,
} from '../components/heartbeat/heartbeatExamplesModel.js'
import { personalKey } from '../utils/personalStorage.js'

/**
 * Nabız kullanım kılavuzu, gönderim örnekleri ve anahtarı yeniden gösterme (2026-12-25). Pinlenenler:
 *  - örnek seçici: geniş ekranda grup + örnek düğme dizisi, telefonda gruplu tek açılır liste; son seçim kişisel depoda;
 *  - anahtar örneklere YALNIZ istenince yazılır; zamanlayıcı / CI örnekleri anahtarı yine gizli bilgiden okur;
 *  - kılavuz tembel parça: düğmeye basılınca yüklenir; izlemeden açılınca gerçek adres, sayfadan açılınca yer tutucu;
 *  - yanıt tablosu sunucunun her (durum, kod) çiftini listeler;
 *  - anahtar gösterme: değer yalnız bileşen durumunda; 30 sn / odak kaybı / sekme gizlenince gizlenir; hata kodları kendi
 *    metniyle; eski sunucu "bu sürümde yok"; gizlendikten sonra gelen geç yanıt atılır.
 */
const KEY = 'hbk_9fK2pQ7wXyZ1aBcDeFgHiJkLmNoPqRsTuVwXyZ01234'
const monitor = (extra = {}) => ({
  id: 12, name: 'Gece ERP yedeği', ping_url: 'https://sm.example.com/api/public/heartbeat/hb_7Gk2PqRs9TuVwXyZ01AbCd',
  has_key: true, key_hint: '…1234', key_created_at: '2026-11-26T08:00:00Z', key_created_by_name: 'Ayşe Yılmaz',
  can_rotate_key: true, can_reveal_key: true, key_viewable: true, allowed_sources: [], prev_key_expires_at: null, ...extra,
})
const slot = (s, root = document) => root.querySelector(`[data-slot="${s}"]`)
const code = () => slot('hbm-example-code').querySelector('code').textContent

beforeEach(() => {
  mobile.on = false
  localStorage.clear()
  api.monitoring.revealHeartbeatKey.mockReset()
})
afterEach(() => { restoreRealTimers() })

describe('HeartbeatExamples — seçici ve hatırlanan seçim', () => {
  it('geniş ekranda grup + örnek dizisi; seçim kodu değiştirir ve tarayıcıda hatırlanır', () => {
    const { unmount } = render(<HeartbeatExamples pingUrl="https://sm.example.com/api/public/heartbeat/hb_x" />)
    const root = slot('hbm-examples')
    expect(root).toHaveAttribute('data-variant', 'bash')
    expect(root).toHaveAttribute('data-group', 'shell')
    expect(slot('hbm-ex-select')).toBeNull()
    const groups = slot('hbm-ex-groups')
    expect(groups.querySelectorAll('button')).toHaveLength(EXAMPLE_GROUPS.length)
    expect(code()).toContain('curl')
    expect(code()).toContain('X-Heartbeat-Key: ${SM_HEARTBEAT_KEY}')

    fireEvent.click(screen.getByRole('button', { name: 'Languages' }))
    expect(slot('hbm-examples')).toHaveAttribute('data-group', 'languages')
    expect(slot('hbm-examples')).toHaveAttribute('data-variant', 'python')
    fireEvent.click(screen.getByRole('button', { name: 'Go' }))
    expect(slot('hbm-examples')).toHaveAttribute('data-variant', 'go')
    expect(code()).toContain('Timeout: 10 * time.Second')
    expect(localStorage.getItem(personalKey(EXAMPLE_PREF_BASE))).toBe('go')
    unmount()

    // Yeniden açılınca son seçim
    render(<HeartbeatExamples pingUrl="https://sm.example.com/api/public/heartbeat/hb_x" />)
    expect(slot('hbm-examples')).toHaveAttribute('data-variant', 'go')
  })

  it('bozuk / bilinmeyen kayıtlı seçim varsayılana döner', () => {
    localStorage.setItem(personalKey(EXAMPLE_PREF_BASE), 'cobol')
    render(<HeartbeatExamples pingUrl={null} />)
    expect(slot('hbm-examples')).toHaveAttribute('data-variant', 'bash')
    expect(code()).toContain(PLACEHOLDER_URL)
  })

  it('telefonda gruplu açılır liste; her örnek listede', () => {
    mobile.on = true
    render(<HeartbeatExamples pingUrl="https://sm.example.com/api/public/heartbeat/hb_x" />)
    expect(slot('hbm-ex-groups')).toBeNull()
    const select = slot('hbm-ex-select')
    expect(select.tagName).toBe('SELECT')
    expect(select.querySelectorAll('optgroup')).toHaveLength(EXAMPLE_GROUPS.length)
    expect([...select.querySelectorAll('option')].map((o) => o.value)).toEqual([...EXAMPLE_IDS])
    fireEvent.change(select, { target: { value: 'kubernetes' } })
    expect(slot('hbm-examples')).toHaveAttribute('data-variant', 'kubernetes')
    expect(code()).toContain('secretKeyRef')
    expect(localStorage.getItem(personalKey(EXAMPLE_PREF_BASE))).toBe('kubernetes')
  })

  it('anahtar notu: varsayılan ortam değişkeni; anahtar verilince gömülür; zamanlayıcı örneğinde gömülmez', () => {
    const { rerender } = render(<HeartbeatExamples pingUrl="https://sm.example.com/api/public/heartbeat/hb_x" />)
    expect(slot('hbm-ex-key-note')).toHaveAttribute('data-kind', 'env')
    expect(code()).not.toContain('hbk_')
    rerender(<HeartbeatExamples pingUrl="https://sm.example.com/api/public/heartbeat/hb_x" keyValue={KEY} />)
    expect(slot('hbm-ex-key-note')).toHaveAttribute('data-kind', 'embedded')
    expect(code()).toContain(KEY)
    fireEvent.click(screen.getByRole('button', { name: 'Schedulers & CI' }))
    expect(slot('hbm-ex-key-note')).toHaveAttribute('data-kind', 'keyless')
    expect(code()).not.toContain(KEY)
  })

  it('kod kendi içinde kayar ve klavyeyle odaklanabilir; açıklama satırı var', () => {
    render(<HeartbeatExamples pingUrl="https://sm.example.com/api/public/heartbeat/hb_x" />)
    const pre = slot('hbm-example-code').querySelector('pre')
    expect(pre).toHaveAttribute('data-scroll', 'true')
    expect(pre).toHaveAttribute('tabindex', '0')
    expect(slot('hbm-ex-hint').textContent.length).toBeGreaterThan(10)
    expect(slot('hbm-example-code-copy')).toBeTruthy()
  })
})

describe('HeartbeatUsageGuide — kılavuz penceresi', () => {
  it('düğme tembel pencereyi açar; sayfa düzeyinde yer tutucu, anahtar yok; kapat kapatır', async () => {
    render(<HeartbeatGuideButton />)
    expect(slot('hbm-guide')).toBeNull()
    fireEvent.click(slot('hbm-guide-open'))
    const guide = await waitFor(() => { const g = slot('hbm-guide'); expect(g).not.toBeNull(); return g })
    expect(guide).toHaveAttribute('data-mode', 'page')
    expect(slot('hbm-guide-placeholder')).toBeTruthy()
    expect(slot('hbm-guide-url')).toBeNull()
    expect(document.body.textContent).not.toMatch(/hbk_/)
    expect([...document.querySelectorAll('[data-slot="hbm-guide-sec"]')].map((s) => s.getAttribute('data-section')))
      .toEqual([...GUIDE_SECTIONS])
    // Varsayılan açık bölümler: adımlar + gönderim yöntemleri
    expect(slot('hbm-methods')).toBeTruthy()
    expect(slot('hbm-methods-simplest').textContent).toContain(PLACEHOLDER_URL)
    fireEvent.click(slot('hbm-guide-close'))
    await waitFor(() => expect(slot('hbm-guide')).toBeNull())
  })

  it('izlemeden açılınca gerçek adres; yanıt bölümü sunucunun her yanıtını listeler', () => {
    const m = monitor()
    render(<HeartbeatUsageGuide monitor={m} onClose={vi.fn()} />)
    expect(slot('hbm-guide')).toHaveAttribute('data-mode', 'monitor')
    expect(slot('hbm-guide-url').textContent).toContain(m.ping_url)
    expect(slot('hbm-methods-simplest').textContent).toContain(m.ping_url)
    const responseSec = document.querySelector('[data-slot="hbm-guide-sec"][data-section="response"]')
    fireEvent.click(responseSec.querySelector('button'))
    const rows = [...document.querySelectorAll('[data-slot="hbm-guide-resp"]')]
    expect(rows.map((r) => `${r.getAttribute('data-status')} ${r.getAttribute('data-code')}`))
      .toEqual(GUIDE_RESPONSES.map((r) => `${r.status} ${r.code || 'OK'}`))
    for (const r of rows) expect(r.textContent).not.toMatch(/hbm\.guide\./)
    expect(responseSec.textContent).toContain('next_expected_at')
  })

  it('ilk sinyal denemesi ve örnekler bölümü izlemenin adresini kullanır', () => {
    const m = monitor()
    render(<HeartbeatUsageGuide monitor={m} onClose={vi.fn()} />)
    fireEvent.click(document.querySelector('[data-section="test"] button'))
    expect(slot('hbm-guide-test-code').textContent).toContain(`curl -i -m 10 -X POST`)
    expect(slot('hbm-guide-test-code').textContent).toContain(m.ping_url)
    fireEvent.click(document.querySelector('[data-section="examples"] button'))
    expect(code()).toContain(m.ping_url)
    expect(code()).not.toContain('hbk_')
  })
})

describe('revealOutcome — sunucu yanıtı → ekran durumu', () => {
  const t = (k, ...a) => (a.length ? `${k}:${a.join(',')}` : k)
  it.each([
    [{ success: true, data: { key: KEY, key_hint: '…1234' } }, { phase: 'shown', value: KEY, hint: '…1234' }],
    [{ success: true, data: {} }, { phase: 'error', message: 'hbm.key.revealFailed' }],
    [{ success: false, status: 405 }, { phase: 'error', code: 'unsupported', message: 'hbm.key.revealUnsupported' }],
    [{ success: false, status: 404, code: 'NOT_FOUND' }, { phase: 'error', code: 'unsupported', message: 'hbm.key.revealUnsupported' }],
    [{ success: false, status: 429, code: 'RATE_LIMITED', retry_after_seconds: 17 }, { phase: 'error', code: 'RATE_LIMITED', message: 'hbm.key.revealLimited:17' }],
    [{ success: false, status: 429, code: 'RATE_LIMITED' }, { phase: 'error', code: 'RATE_LIMITED', message: 'hbm.key.revealLimited:60' }],
    [{ success: false, status: 409, code: 'HEARTBEAT_KEY_NOT_STORED' }, { phase: 'error', code: 'HEARTBEAT_KEY_NOT_STORED', message: 'hbm.err.HEARTBEAT_KEY_NOT_STORED' }],
    [{ success: false, status: 409, code: 'HEARTBEAT_KEY_UNREADABLE' }, { phase: 'error', code: 'HEARTBEAT_KEY_UNREADABLE', message: 'hbm.err.HEARTBEAT_KEY_UNREADABLE' }],
    [{ success: false, status: 404, code: 'HEARTBEAT_NO_KEY' }, { phase: 'error', code: 'HEARTBEAT_NO_KEY', message: 'hbm.err.HEARTBEAT_NO_KEY' }],
    [{ success: false, status: 403, code: 'HEARTBEAT_KEY_OWN_TEAM' }, { phase: 'error', code: 'HEARTBEAT_KEY_OWN_TEAM', message: 'hbm.err.HEARTBEAT_KEY_OWN_TEAM' }],
    [{ success: false, status: 500, error: 'Sunucu metni' }, { phase: 'error', message: 'Sunucu metni' }],
  ])('%#', (res, want) => {
    expect(revealOutcome(res, t)).toEqual(want)
  })
})

describe('HeartbeatConnectionTab — anahtarı yeniden göster', () => {
  const render0 = (m = monitor()) => render(<HeartbeatConnectionTab monitor={m} onRotate={vi.fn()} onChanged={vi.fn()} />)

  it('göster → değer + kopyala + gizle; örneklere yazma seçimi; gizleyince örnekler ortam değişkenine döner', async () => {
    api.monitoring.revealHeartbeatKey.mockResolvedValue({ success: true, data: { key: KEY, key_hint: '…1234' } })
    render0()
    expect(slot('hbm-conn').textContent).not.toContain(KEY)
    expect(slot('hbm-conn-guide')).toBeTruthy()
    expect(slot('hbm-conn-methods')).toBeTruthy()
    fireEvent.click(slot('hbm-key-show'))
    await waitFor(() => expect(slot('hbm-key-value')?.textContent).toBe(KEY))
    expect(api.monitoring.revealHeartbeatKey).toHaveBeenCalledWith(12, expect.objectContaining({ signal: expect.anything() }))
    expect(slot('hbm-key-reveal')).toHaveAttribute('data-state', 'shown')
    expect(slot('hbm-key-copy')).toBeTruthy()
    // Değer depolamaya yazılmaz
    for (let i = 0; i < localStorage.length; i++) expect(localStorage.getItem(localStorage.key(i))).not.toContain(KEY)
    expect(code()).not.toContain(KEY)

    fireEvent.click(slot('hbm-key-in-examples'))
    await waitFor(() => expect(code()).toContain(KEY))
    expect(slot('hbm-ex-key-note')).toHaveAttribute('data-kind', 'embedded')

    fireEvent.click(slot('hbm-key-hide'))
    await waitFor(() => expect(slot('hbm-key-value')).toBeNull())
    expect(code()).not.toContain(KEY)
    expect(slot('hbm-ex-key-note')).toHaveAttribute('data-kind', 'env')
    expect(document.body.textContent).not.toContain(KEY)
  })

  it('30 sn sonra kendiliğinden gizlenir', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    api.monitoring.revealHeartbeatKey.mockResolvedValue({ success: true, data: { key: KEY } })
    render0()
    await act(async () => { fireEvent.click(slot('hbm-key-show')) })
    expect(slot('hbm-key-value')?.textContent).toBe(KEY)
    act(() => { vi.advanceTimersByTime(KEY_REVEAL_TTL_MS - 1000) })
    expect(slot('hbm-key-value')).not.toBeNull()
    act(() => { vi.advanceTimersByTime(1500) })
    expect(slot('hbm-key-value')).toBeNull()
    expect(document.body.textContent).not.toContain(KEY)
  })

  it.each([
    ['odak kaybı', () => window.dispatchEvent(new Event('blur'))],
    ['sayfadan çıkış', () => window.dispatchEvent(new Event('pagehide'))],
    ['sekme gizlenince', () => {
      Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => 'hidden' })
      document.dispatchEvent(new Event('visibilitychange'))
    }],
  ])('%s gizler', async (_label, fire) => {
    api.monitoring.revealHeartbeatKey.mockResolvedValue({ success: true, data: { key: KEY } })
    render0()
    fireEvent.click(slot('hbm-key-show'))
    await waitFor(() => expect(slot('hbm-key-value')).not.toBeNull())
    act(() => { fire() })
    await waitFor(() => expect(slot('hbm-key-value')).toBeNull())
    delete document.visibilityState
  })

  it('başka izlemeye geçince değer düşer', async () => {
    api.monitoring.revealHeartbeatKey.mockResolvedValue({ success: true, data: { key: KEY } })
    const { rerender } = render0()
    fireEvent.click(slot('hbm-key-show'))
    await waitFor(() => expect(slot('hbm-key-value')).not.toBeNull())
    rerender(<HeartbeatConnectionTab monitor={monitor({ id: 13, name: 'Başka' })} onRotate={vi.fn()} onChanged={vi.fn()} />)
    expect(slot('hbm-key-value')).toBeNull()
    expect(document.body.textContent).not.toContain(KEY)
  })

  it('anahtar yenilenince (yeni ipucu) gösterilen eski değer ve örneklerdeki kopyası düşer', async () => {
    api.monitoring.revealHeartbeatKey.mockResolvedValue({ success: true, data: { key: KEY, key_hint: '…1234' } })
    const { rerender } = render0()
    fireEvent.click(slot('hbm-key-show'))
    await waitFor(() => expect(slot('hbm-key-value')?.textContent).toBe(KEY))
    fireEvent.click(slot('hbm-key-in-examples'))
    await waitFor(() => expect(code()).toContain(KEY))
    // Aynı izleme, yeni anahtar (ipucu + oluşturulma zamanı değişti) — üst sayfa satırı yeniler
    rerender(<HeartbeatConnectionTab monitor={monitor({ key_hint: '…9z9z', key_created_at: '2026-12-25T09:00:00Z' })}
      onRotate={vi.fn()} onChanged={vi.fn()} />)
    expect(slot('hbm-key-value')).toBeNull()
    expect(slot('hbm-key-reveal')).toHaveAttribute('data-state', 'idle')
    expect(code()).not.toContain(KEY)
    expect(slot('hbm-ex-key-note')).toHaveAttribute('data-kind', 'env')
    expect(document.body.textContent).not.toContain(KEY)
  })

  it('aynı ipucu ama yeni oluşturulma zamanı da değeri düşürür; önceki anahtarı geçersiz kılmak düşürmez', async () => {
    api.monitoring.revealHeartbeatKey.mockResolvedValue({ success: true, data: { key: KEY } })
    const { rerender } = render0(monitor({ prev_key_expires_at: '2026-12-26T08:00:00Z' }))
    fireEvent.click(slot('hbm-key-show'))
    await waitFor(() => expect(slot('hbm-key-value')).not.toBeNull())
    // Önceki anahtar geçersiz kılındı: güncel anahtar aynı → değer kalır
    rerender(<HeartbeatConnectionTab monitor={monitor({ prev_key_expires_at: null })} onRotate={vi.fn()} onChanged={vi.fn()} />)
    expect(slot('hbm-key-value')?.textContent).toBe(KEY)
    rerender(<HeartbeatConnectionTab monitor={monitor({ key_created_at: '2026-12-25T09:00:00Z' })} onRotate={vi.fn()} onChanged={vi.fn()} />)
    expect(slot('hbm-key-value')).toBeNull()
  })

  it('"Anahtarı yenile" gösterilen değeri hemen gizler ve yenileme penceresini açar', async () => {
    const onRotate = vi.fn()
    api.monitoring.revealHeartbeatKey.mockResolvedValue({ success: true, data: { key: KEY } })
    render(<HeartbeatConnectionTab monitor={monitor()} onRotate={onRotate} onChanged={vi.fn()} />)
    fireEvent.click(slot('hbm-key-show'))
    await waitFor(() => expect(slot('hbm-key-value')).not.toBeNull())
    fireEvent.click(slot('hbm-conn-rotate'))
    expect(onRotate).toHaveBeenCalledTimes(1)
    expect(slot('hbm-key-value')).toBeNull()
    expect(document.body.textContent).not.toContain(KEY)
  })

  it('yenilemeden önce başlamış gösterme isteğinin geç yanıtı atılır', async () => {
    let finish
    api.monitoring.revealHeartbeatKey.mockReturnValue(new Promise((r) => { finish = r }))
    const { rerender } = render0()
    fireEvent.click(slot('hbm-key-show'))
    await waitFor(() => expect(slot('hbm-key-reveal')).toHaveAttribute('data-state', 'loading'))
    rerender(<HeartbeatConnectionTab monitor={monitor({ key_hint: '…9z9z', key_created_at: '2026-12-25T09:00:00Z' })}
      onRotate={vi.fn()} onChanged={vi.fn()} />)
    await waitFor(() => expect(slot('hbm-key-reveal')).toHaveAttribute('data-state', 'idle'))
    await act(async () => { finish({ success: true, data: { key: KEY } }) })
    expect(slot('hbm-key-value')).toBeNull()
    expect(document.body.textContent).not.toContain(KEY)
  })

  it('revealKeyIdentity: izleme, anahtar var mı, ipucu ve oluşturulma zamanı', () => {
    expect(revealKeyIdentity(null)).toBe('')
    expect(revealKeyIdentity({})).toBe('')
    const a = revealKeyIdentity(monitor())
    expect(revealKeyIdentity(monitor({ name: 'Yeni ad', prev_key_expires_at: null }))).toBe(a)
    expect(revealKeyIdentity(monitor({ key_hint: '…9z9z' }))).not.toBe(a)
    expect(revealKeyIdentity(monitor({ key_created_at: '2026-12-25T09:00:00Z' }))).not.toBe(a)
    expect(revealKeyIdentity(monitor({ has_key: false }))).not.toBe(a)
    expect(revealKeyIdentity(monitor({ id: 13 }))).not.toBe(a)
  })

  it('gizlendikten sonra gelen geç yanıt atılır', async () => {
    let finish
    api.monitoring.revealHeartbeatKey.mockReturnValue(new Promise((r) => { finish = r }))
    render0()
    fireEvent.click(slot('hbm-key-show'))
    await waitFor(() => expect(slot('hbm-key-reveal')).toHaveAttribute('data-state', 'loading'))
    act(() => { window.dispatchEvent(new Event('blur')) })
    await waitFor(() => expect(slot('hbm-key-reveal')).toHaveAttribute('data-state', 'idle'))
    await act(async () => { finish({ success: true, data: { key: KEY } }) })
    expect(slot('hbm-key-value')).toBeNull()
    expect(document.body.textContent).not.toContain(KEY)
  })

  it.each([
    ['eski sunucu', { success: false, status: 405 }, "This server version can't show the key again yet"],
    ['sınır', { success: false, status: 429, code: 'RATE_LIMITED', retry_after_seconds: 42 }, 'try again in 42 seconds'],
    ['saklanmamış anahtar', { success: false, status: 409, code: 'HEARTBEAT_KEY_NOT_STORED' }, "it can't be shown. Rotate it once."],
  ])('hata: %s', async (_label, res, text) => {
    api.monitoring.revealHeartbeatKey.mockResolvedValue(res)
    render0()
    fireEvent.click(slot('hbm-key-show'))
    expect((await screen.findByRole('alert')).textContent).toContain(text)
    expect(slot('hbm-key-value')).toBeNull()
    // Yeniden denenebilir
    expect(slot('hbm-key-show').disabled).toBe(false)
  })

  it('istek fırlatırsa çevrilmiş ileti', async () => {
    api.monitoring.revealHeartbeatKey.mockRejectedValue(new Error('Bağlantı kurulamadı — ağınızı denetleyin.'))
    render0()
    fireEvent.click(slot('hbm-key-show'))
    expect((await screen.findByRole('alert')).textContent).toContain('Bağlantı kurulamadı')
  })

  it('düğme yalnız can_reveal_key ile; eski anahtar notu; anahtarsız izlemede bölüm yok', () => {
    const { rerender } = render0(monitor({ can_reveal_key: false }))
    expect(slot('hbm-key-show')).toBeNull()
    expect(slot('hbm-key-not-viewable')).toBeNull()
    rerender(<HeartbeatConnectionTab monitor={monitor({ can_reveal_key: undefined })} onRotate={vi.fn()} onChanged={vi.fn()} />)
    expect(slot('hbm-key-show')).toBeNull()
    rerender(<HeartbeatConnectionTab monitor={monitor({ key_viewable: false })} onRotate={vi.fn()} onChanged={vi.fn()} />)
    expect(slot('hbm-key-show')).toBeNull()
    expect(slot('hbm-key-not-viewable').textContent).toContain('Rotate it once')
    rerender(<HeartbeatConnectionTab monitor={monitor({ has_key: false, key_hint: null })} onRotate={vi.fn()} onChanged={vi.fn()} />)
    expect(slot('hbm-key-reveal')).toBeNull()
    expect(slot('hbm-key-not-viewable')).toBeNull()
  })
})
