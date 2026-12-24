import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '', formatDateSec: (s) => (s ? `exact:${s}` : ''), formatDateOnly: (s) => s ?? '',
  api: withApiFallback({ monitoring: { revokePreviousHeartbeatKey: vi.fn() } }),
}))
import { api } from '../api/client'
import HeartbeatConnectionTab from '../components/heartbeat/HeartbeatConnectionTab.jsx'

/**
 * Nabız izleme detayının "Bağlantı" sekmesi (12. tür, 2026-11-26). Pinlenenler:
 *  - sinyal adresi tam URL olarak gösterilir; sunucunun adresi göreliyse tarayıcının kökü eklenir ve bunu söyler;
 *  - anahtarın KENDİSİ sayfada asla yoktur: yalnız son dört karakter (ipucu) ve oluşturan / zaman;
 *  - anahtarsız izleme uyarı bandı + "Anahtar oluştur"; yenileme düğmesi YALNIZ `can_rotate_key` (kendi takım) ile,
 *    aksi halde paylaşım notu;
 *  - önceki anahtarın örtüşmesi sürüyorsa bitiş anı + "şimdi geçersiz kıl" (yalnız kendi takım); başarı satırı çağırana
 *    döner, hata kodu kendi metniyle, eski sunucu "bu sürümde yok" metniyle gösterilir; ikinci tık ikinci istek değildir;
 *  - izinli kaynaklar listelenir, yoksa "her adresten kabul edilir".
 */
const HOUR = 3_600_000
const iso = (ms) => new Date(ms).toISOString()
const monitor = (extra = {}) => ({
  id: 12, name: 'Gece ERP yedeği', ping_url: 'https://sm.example.com/api/public/heartbeat/hb_7Gk2PqRs9TuVwXyZ01AbCd',
  has_key: true, key_hint: '…AB12', key_created_at: '2026-11-26T08:00:00Z', key_created_by_name: 'Ayşe Yılmaz',
  can_rotate_key: true, allowed_sources: ['10.20.30.0/24', '192.168.1.15'], prev_key_expires_at: null, ...extra,
})
const slot = (s) => document.querySelector(`[data-slot="${s}"]`)

beforeEach(() => { api.monitoring.revokePreviousHeartbeatKey.mockReset() })

describe('HeartbeatConnectionTab — adres, anahtar, kaynaklar', () => {
  it('tam adres, anahtar ipucu ve oluşturan; anahtarın kendisi sayfada yok; yenileme düğmesi çağırana satırı verir', () => {
    const m = monitor()
    const onRotate = vi.fn()
    render(<HeartbeatConnectionTab monitor={m} onRotate={onRotate} onChanged={vi.fn()} />)
    expect(slot('hbm-conn-url').textContent).toContain('https://sm.example.com/api/public/heartbeat/hb_7Gk2PqRs9TuVwXyZ01AbCd')
    expect(screen.queryByText(/public address \(site\.monitor\.app\.base-url\)/)).toBeNull()

    const key = slot('hbm-conn-key')
    expect(key).toHaveAttribute('data-has-key', 'true')
    expect(key.textContent).toContain('Key ending in …AB12')
    expect(key.textContent).toContain('Created: exact:2026-11-26T08:00:00Z · Ayşe Yılmaz')
    // Örnekler ortam değişkenini kullanır; sayfada hiçbir yerde bir anahtar (hbk_…) yazmaz.
    expect(slot('hbm-conn').textContent).not.toMatch(/hbk_/)
    expect(slot('hbm-conn').textContent).toContain('X-Heartbeat-Key')

    expect(slot('hbm-conn-grant-note')).toBeNull()
    expect(slot('hbm-conn-rotate').textContent).toContain('Rotate key')
    fireEvent.click(slot('hbm-conn-rotate'))
    expect(onRotate).toHaveBeenCalledWith(m)

    const sources = slot('hbm-conn-sources')
    expect(sources.textContent).toContain('Only signals from these addresses are accepted:')
    expect(sources.querySelectorAll('li')).toHaveLength(2)
    expect(sources.textContent).toContain('10.20.30.0/24')
    expect(sources.textContent).toContain('192.168.1.15')
    expect(slot('hbm-conn-prev')).toBeNull()
  })

  it('göreli adres tarayıcının köküyle tamamlanır ve not düşülür', () => {
    render(<HeartbeatConnectionTab monitor={monitor({ ping_url: '/api/public/heartbeat/hb01abc' })} onRotate={vi.fn()} onChanged={vi.fn()} />)
    expect(slot('hbm-conn-url').textContent).toContain(`${window.location.origin}/api/public/heartbeat/hb01abc`)
    expect(screen.getByText(/public address \(site\.monitor\.app\.base-url\) is not set/)).toBeTruthy()
  })

  it('adres yoksa "gösterilemiyor"; kaynak yoksa "her adresten"', () => {
    render(<HeartbeatConnectionTab monitor={monitor({ ping_url: '  ', allowed_sources: [] })} onRotate={vi.fn()} onChanged={vi.fn()} />)
    expect(slot('hbm-conn-url')).toBeNull()
    expect(screen.getByText("The signal address can't be shown right now")).toBeTruthy()
    expect(slot('hbm-conn-sources').textContent).toContain('Signals are accepted from any address.')
    expect(slot('hbm-conn-sources').querySelectorAll('li')).toHaveLength(0)
  })

  it('anahtarsız izleme: uyarı bandı ve "Anahtar oluştur"', () => {
    const onRotate = vi.fn()
    const m = monitor({ has_key: false, key_hint: null, key_created_at: null })
    render(<HeartbeatConnectionTab monitor={m} onRotate={onRotate} onChanged={vi.fn()} />)
    expect(slot('hbm-conn-key')).toHaveAttribute('data-has-key', 'false')
    expect(slot('hbm-conn-key').textContent).toContain("This monitor has no key")
    expect(slot('hbm-conn-key').textContent).not.toContain('Key ending in')
    expect(slot('hbm-conn-rotate').textContent).toContain('Create key')
    fireEvent.click(slot('hbm-conn-rotate'))
    expect(onRotate).toHaveBeenCalledWith(m)
  })

  it('kendi takımı değilse yenileme ve geçersiz kılma düğmesi yok, paylaşım notu var', () => {
    render(<HeartbeatConnectionTab monitor={monitor({ can_rotate_key: false, prev_key_expires_at: iso(Date.now() + HOUR) })}
      onRotate={vi.fn()} onChanged={vi.fn()} />)
    expect(slot('hbm-conn-rotate')).toBeNull()
    expect(slot('hbm-conn-grant-note').textContent).toContain("Only the monitor's own team can create or rotate the key.")
    // Örtüşme bilgisi okunur ama geçersiz kılma düğmesi çizilmez.
    expect(slot('hbm-conn-prev')).toBeTruthy()
    expect(slot('hbm-conn-revoke')).toBeNull()
  })

  it('örtüşmesi bitmiş önceki anahtar gösterilmez', () => {
    render(<HeartbeatConnectionTab monitor={monitor({ prev_key_expires_at: iso(Date.now() - HOUR) })} onRotate={vi.fn()} onChanged={vi.fn()} />)
    expect(slot('hbm-conn-prev')).toBeNull()
  })
})

describe('HeartbeatConnectionTab — önceki anahtarı şimdi geçersiz kıl', () => {
  const expires = iso(Date.now() + 6 * HOUR)

  it('örtüşme sürüyorsa bitiş anı gösterilir; başarıda sunucunun satırı çağırana döner', async () => {
    const onChanged = vi.fn()
    const fresh = monitor({ prev_key_expires_at: null, key_hint: '…AB12' })
    api.monitoring.revokePreviousHeartbeatKey.mockResolvedValue({ success: true, data: fresh })
    render(<HeartbeatConnectionTab monitor={monitor({ prev_key_expires_at: expires })} onRotate={vi.fn()} onChanged={onChanged} />)
    expect(slot('hbm-conn-prev').textContent).toContain(`The previous key stays valid until exact:${expires}.`)
    fireEvent.click(slot('hbm-conn-revoke'))
    await waitFor(() => expect(onChanged).toHaveBeenCalledWith(fresh))
    expect(api.monitoring.revokePreviousHeartbeatKey).toHaveBeenCalledWith(12)
  })

  it('başarı yanıtında satır yoksa örtüşmesi temizlenmiş satır döner', async () => {
    const onChanged = vi.fn()
    const m = monitor({ prev_key_expires_at: expires })
    api.monitoring.revokePreviousHeartbeatKey.mockResolvedValue({ success: true, data: { revoked: true } })
    render(<HeartbeatConnectionTab monitor={m} onRotate={vi.fn()} onChanged={onChanged} />)
    fireEvent.click(slot('hbm-conn-revoke'))
    await waitFor(() => expect(onChanged).toHaveBeenCalledTimes(1))
    expect(onChanged.mock.calls[0][0]).toEqual({ ...m, prev_key_expires_at: null })
  })

  it('istek sürerken ikinci tık ikinci istek göndermez', async () => {
    let finish
    api.monitoring.revokePreviousHeartbeatKey.mockReturnValue(new Promise((r) => { finish = r }))
    render(<HeartbeatConnectionTab monitor={monitor({ prev_key_expires_at: expires })} onRotate={vi.fn()} onChanged={vi.fn()} />)
    fireEvent.click(slot('hbm-conn-revoke'))
    await waitFor(() => expect(slot('hbm-conn-revoke').disabled).toBe(true))
    fireEvent.click(slot('hbm-conn-revoke'))
    expect(api.monitoring.revokePreviousHeartbeatKey).toHaveBeenCalledTimes(1)
    finish({ success: true, data: null })
    await waitFor(() => expect(slot('hbm-conn-revoke').disabled).toBe(false))
  })

  it.each([
    ['bilinen hata kodu kendi metniyle', { success: false, status: 403, code: 'HEARTBEAT_KEY_OWN_TEAM', error: 'raw' },
      "Only the monitor's own team can create or rotate its key; a sharing grant is not enough."],
    ['eski sunucu (405) "bu sürümde yok"', { success: false, status: 405 },
      'This server version does not support key actions; try again once the deployment has finished.'],
    ['eski sunucu (404 NOT_FOUND) "bu sürümde yok"', { success: false, status: 404, code: 'NOT_FOUND' },
      'This server version does not support key actions; try again once the deployment has finished.'],
    ['bilinmeyen kod → sunucunun metni', { success: false, status: 500, code: 'SOMETHING', error: 'Veritabanına ulaşılamadı.' },
      'Veritabanına ulaşılamadı.'],
    ['metinsiz hata → genel metin', { success: false, status: 500 },
      'The previous key could not be revoked — reload the page and try again.'],
  ])('%s', async (_label, res, text) => {
    const onChanged = vi.fn()
    api.monitoring.revokePreviousHeartbeatKey.mockResolvedValue(res)
    render(<HeartbeatConnectionTab monitor={monitor({ prev_key_expires_at: expires })} onRotate={vi.fn()} onChanged={onChanged} />)
    fireEvent.click(slot('hbm-conn-revoke'))
    const alert = await screen.findByRole('alert')
    expect(alert.textContent).toContain(text)
    expect(onChanged).not.toHaveBeenCalled()
    // Hata sonrası düğme yeniden denenebilir.
    expect(slot('hbm-conn-revoke').disabled).toBe(false)
  })

  it('istek fırlatırsa çevrilmiş ileti gösterilir, düğme açılır', async () => {
    api.monitoring.revokePreviousHeartbeatKey.mockRejectedValue(new Error('Bağlantı kurulamadı — ağınızı denetleyin.'))
    render(<HeartbeatConnectionTab monitor={monitor({ prev_key_expires_at: expires })} onRotate={vi.fn()} onChanged={vi.fn()} />)
    fireEvent.click(slot('hbm-conn-revoke'))
    expect((await screen.findByRole('alert')).textContent).toContain('Bağlantı kurulamadı — ağınızı denetleyin.')
    expect(slot('hbm-conn-revoke').disabled).toBe(false)
  })
})
