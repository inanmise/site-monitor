import { describe, it, expect, vi, beforeEach } from 'vitest'
import { useRef } from 'react'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '', formatDateSec: (s) => (s ? `exact:${s}` : ''), formatDateOnly: (s) => s ?? '',
  api: withApiFallback({ monitoring: { rotateHeartbeatKey: vi.fn() } }),
}))
import { api } from '../api/client'
import HeartbeatKeyRevealDialog from '../components/heartbeat/HeartbeatKeyRevealDialog.jsx'
import HeartbeatRotateKeyDialog from '../components/heartbeat/HeartbeatRotateKeyDialog.jsx'

/**
 * Nabız izleme — anahtar pencereleri (12. tür, 2026-11-26).
 *
 * ANAHTAR KURALI: anahtar yalnız oluşturma / yenileme yanıtında BİR KEZ gelir; açılış penceresi onu çağıranın ref'inden
 * okur (bileşen durumunda tutmaz), kapanınca bir daha gösterilmez. Kapatma "kaydettim" işaretlenmediyse ONAY ister; Escape /
 * örtü kapatmaz. Anahtar yerel / oturum depolamasına hiç yazılmaz. Yenileme penceresi eski anahtarın ömrünü seçtirir ve
 * görülen ipucunu yollar (arada başkası yenilediyse 409 HEARTBEAT_KEY_CHANGED — hiçbir şey değişmez).
 */
const KEY = 'hbk_Q2xQ9vT4rW8yZ7Kp2mQ9vT4rW8yZ7Kp2mQ9'

function Reveal({ onClose, kind = 'created', prevExpiresAt = null, pingUrl = '/api/public/heartbeat/hb01abc' }) {
  const ref = useRef(KEY)
  return <HeartbeatKeyRevealDialog open keyRef={ref} name="Gece ERP yedeği" pingUrl={pingUrl} kind={kind}
    prevExpiresAt={prevExpiresAt} onClose={onClose} />
}
const slot = (s) => document.querySelector(`[data-slot="${s}"]`)

describe('HeartbeatKeyRevealDialog — anahtar bir kez', () => {
  beforeEach(() => { localStorage.clear(); sessionStorage.clear() })

  it('anahtar, tam sinyal adresi ve anahtar gömülü örnekler gösterilir; depolamaya hiçbir şey yazılmaz', () => {
    render(<Reveal onClose={vi.fn()} />)
    expect(slot('hbm-reveal')).toHaveAttribute('data-kind', 'created')
    expect(slot('hbm-reveal-key').textContent).toContain(KEY)
    expect(slot('hbm-reveal-url').textContent).toContain(`${window.location.origin}/api/public/heartbeat/hb01abc`)
    expect(screen.getByRole('dialog').textContent).toContain(`X-Heartbeat-Key: ${KEY}`)
    const stored = [...Object.keys(localStorage).map((k) => localStorage.getItem(k)), ...Object.keys(sessionStorage).map((k) => sessionStorage.getItem(k))]
    expect(stored.join('|')).not.toContain(KEY)
  })

  it('"kaydettim" işaretlenmeden Bitti → onay sorulur; "Pencereye dön" açık tutar, "Yine de kapat" kapatır', async () => {
    const onClose = vi.fn()
    render(<Reveal onClose={onClose} />)
    fireEvent.click(slot('hbm-reveal-close'))
    const confirm = await screen.findByRole('dialog', { name: /Did you save the key\?/ })
    fireEvent.click(within(confirm).getByRole('button', { name: 'Back to the window' }))
    await waitFor(() => expect(screen.queryByRole('dialog', { name: /Did you save the key\?/ })).toBeNull())
    expect(onClose).not.toHaveBeenCalled()
    expect(slot('hbm-reveal-key')).not.toBeNull()
    fireEvent.click(slot('hbm-reveal-close'))
    fireEvent.click(within(await screen.findByRole('dialog', { name: /Did you save the key\?/ })).getByRole('button', { name: 'Close anyway' }))
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1))
  })

  it('"kaydettim" işaretliyse Bitti onaysız kapatır', async () => {
    const onClose = vi.fn()
    render(<Reveal onClose={onClose} />)
    fireEvent.click(screen.getByRole('checkbox', { name: /I copied the key/ }))
    fireEvent.click(slot('hbm-reveal-close'))
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1))
    expect(screen.queryByRole('dialog', { name: /Did you save the key\?/ })).toBeNull()
  })

  it('Escape pencereyi kapatmaz (anahtar yanlışlıkla kaybolmasın)', () => {
    const onClose = vi.fn()
    render(<Reveal onClose={onClose} />)
    fireEvent.keyDown(screen.getByRole('dialog'), { key: 'Escape' })
    expect(onClose).not.toHaveBeenCalled()
    expect(slot('hbm-reveal')).not.toBeNull()
  })

  it('yenileme: eski anahtarın bitişi ya da hemen geçersiz kaldığı söylenir', () => {
    const a = render(<Reveal onClose={vi.fn()} kind="rotated" prevExpiresAt="2026-11-26T10:00:00" />)
    expect(slot('hbm-reveal')).toHaveAttribute('data-kind', 'rotated')
    expect(screen.getByRole('dialog').textContent).toContain('The previous key stays valid until exact:2026-11-26T10:00:00')
    a.unmount()
    render(<Reveal onClose={vi.fn()} kind="rotated" />)
    expect(screen.getByRole('dialog').textContent).toContain('The previous key no longer works.')
  })
})

describe('HeartbeatRotateKeyDialog — oluştur / yenile', () => {
  beforeEach(() => { vi.clearAllMocks() })
  const ROW = { id: 7, name: 'Gece ERP yedeği', has_key: true, key_hint: 'k3Qa' }

  it('anahtarsız izleme: "Anahtar oluştur", örtüşme seçimi YOK; gövde { overlap_minutes: 0 }; anahtar onDone ile çağırana', async () => {
    api.monitoring.rotateHeartbeatKey.mockResolvedValue({ success: true, key: KEY, data: { id: 7, has_key: true, key_hint: 'mQ9x' } })
    const onDone = vi.fn()
    render(<HeartbeatRotateKeyDialog monitor={{ id: 7, name: 'Gece ERP yedeği', has_key: false }} onClose={vi.fn()} onDone={onDone} />)
    expect(slot('hbm-rotate')).toHaveAttribute('data-mode', 'create')
    expect(slot('hbm-rotate-overlap')).toBeNull()
    fireEvent.click(slot('hbm-rotate-confirm'))
    await waitFor(() => expect(onDone).toHaveBeenCalled())
    expect(api.monitoring.rotateHeartbeatKey).toHaveBeenCalledWith(7, { overlap_minutes: 0 })
    expect(onDone.mock.calls[0][0]).toMatchObject({ key: KEY, row: { id: 7, has_key: true } })
    expect(onDone.mock.calls[0][0].row).not.toHaveProperty('key')
  })

  it('yenileme: "1 saat sonra" seçilir; gövde örtüşme + görülen ipucu (arada başkası yenilediyse sunucu reddeder)', async () => {
    api.monitoring.rotateHeartbeatKey.mockResolvedValue({ success: true, data: { key: KEY, key_hint: 'mQ9x', prev_key_expires_at: '2026-11-26T10:00:00', data: { id: 7 } } })
    const onDone = vi.fn()
    render(<HeartbeatRotateKeyDialog monitor={ROW} onClose={vi.fn()} onDone={onDone} />)
    expect(slot('hbm-rotate')).toHaveAttribute('data-mode', 'rotate')
    fireEvent.click(within(slot('hbm-rotate-overlap')).getByRole('button', { name: 'After 1 hour' }))
    fireEvent.click(slot('hbm-rotate-confirm'))
    await waitFor(() => expect(onDone).toHaveBeenCalled())
    expect(api.monitoring.rotateHeartbeatKey).toHaveBeenCalledWith(7, { overlap_minutes: 60, expected_hint: 'k3Qa' })
    expect(onDone.mock.calls[0][0]).toMatchObject({ key: KEY, prevExpiresAt: '2026-11-26T10:00:00' })
  })

  it('409 HEARTBEAT_KEY_CHANGED: açıklama + onConflict; anahtar gösterilmez', async () => {
    api.monitoring.rotateHeartbeatKey.mockResolvedValue({ success: false, status: 409, code: 'HEARTBEAT_KEY_CHANGED', error: 'x' })
    const onDone = vi.fn()
    const onConflict = vi.fn()
    render(<HeartbeatRotateKeyDialog monitor={ROW} onClose={vi.fn()} onDone={onDone} onConflict={onConflict} />)
    fireEvent.click(slot('hbm-rotate-confirm'))
    const err = await waitFor(() => { const e = slot('hbm-rotate-error'); expect(e).not.toBeNull(); return e })
    expect(err).toHaveAttribute('data-code', 'HEARTBEAT_KEY_CHANGED')
    expect(err.textContent).toContain('Someone else changed the key in the meantime')
    expect(onConflict).toHaveBeenCalledTimes(1)
    expect(onDone).not.toHaveBeenCalled()
  })

  it('403 HEARTBEAT_KEY_OWN_TEAM ve tanınmayan kod: kendi metni / sunucunun metni', async () => {
    api.monitoring.rotateHeartbeatKey.mockResolvedValueOnce({ success: false, status: 403, code: 'HEARTBEAT_KEY_OWN_TEAM', error: 'sunucu' })
    const view = render(<HeartbeatRotateKeyDialog monitor={ROW} onClose={vi.fn()} onDone={vi.fn()} />)
    fireEvent.click(slot('hbm-rotate-confirm'))
    await waitFor(() => expect(slot('hbm-rotate-error')?.textContent).toContain('Only the monitor’s own team'.replace('’', "'")))
    view.unmount()
    api.monitoring.rotateHeartbeatKey.mockResolvedValueOnce({ success: false, status: 500, code: 'INTERNAL_ERROR', error: 'Sunucu tarafında beklenmeyen bir hata oluştu — biraz sonra yeniden deneyin.' })
    render(<HeartbeatRotateKeyDialog monitor={ROW} onClose={vi.fn()} onDone={vi.fn()} />)
    fireEvent.click(slot('hbm-rotate-confirm'))
    await waitFor(() => expect(slot('hbm-rotate-error')?.textContent).toContain('beklenmeyen bir hata'))
  })

  it('eski sunucu (405) "bu sürümde yok"; başarı ama anahtar yok → açık uyarı; ağ hatası metni', async () => {
    api.monitoring.rotateHeartbeatKey.mockResolvedValueOnce({ success: false, status: 405 })
    const a = render(<HeartbeatRotateKeyDialog monitor={ROW} onClose={vi.fn()} onDone={vi.fn()} />)
    fireEvent.click(slot('hbm-rotate-confirm'))
    await waitFor(() => expect(slot('hbm-rotate-error')).toHaveAttribute('data-code', 'OLD_SERVER'))
    a.unmount()
    api.monitoring.rotateHeartbeatKey.mockResolvedValueOnce({ success: true, data: { id: 7 } })
    const onDone = vi.fn()
    const b = render(<HeartbeatRotateKeyDialog monitor={ROW} onClose={vi.fn()} onDone={onDone} />)
    fireEvent.click(slot('hbm-rotate-confirm'))
    await waitFor(() => expect(slot('hbm-rotate-error')).toHaveAttribute('data-code', 'NO_KEY'))
    expect(onDone).not.toHaveBeenCalled()
    b.unmount()
    api.monitoring.rotateHeartbeatKey.mockRejectedValueOnce(Object.assign(new Error('Sunucuya ulaşılamadı — bağlantınızı denetleyin.'), {}))
    render(<HeartbeatRotateKeyDialog monitor={ROW} onClose={vi.fn()} onDone={vi.fn()} />)
    fireEvent.click(slot('hbm-rotate-confirm'))
    await waitFor(() => expect(slot('hbm-rotate-error')).toHaveAttribute('data-code', 'NETWORK_ERROR'))
    // istek sürerken düğme yeniden basılmaz: tek çağrı
    expect(api.monitoring.rotateHeartbeatKey).toHaveBeenCalledTimes(3)
  })
})
