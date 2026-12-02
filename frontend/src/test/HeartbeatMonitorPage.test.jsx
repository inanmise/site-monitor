import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'

const toastMock = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), info: vi.fn(), dismiss: vi.fn() }))
vi.mock('../components/ui/Toast.jsx', () => ({ useToast: () => toastMock, ToastProvider: ({ children }) => children }))
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '', formatDateSec: (s) => (s ? `exact:${s}` : ''), formatDateOnly: (s) => s ?? '',
  api: withApiFallback({
    monitoring: { getHeartbeatMonitors: vi.fn(), createHeartbeatMonitor: vi.fn(), updateHeartbeatMonitor: vi.fn() },
    admin: { getTeams: vi.fn(() => Promise.resolve({ success: true, data: [{ id: 5, name: 'Takım A' }] })) },
  }),
}))
import { api } from '../api/client'
import HeartbeatMonitorPage from '../components/HeartbeatMonitorPage.jsx'

/**
 * Nabız İzleme SAYFASI (12. tür, 2026-11-26).
 *  - `?hbs=<durum>` adresten okunur (bilinmeyen değer → tümü), süzgeç adrese yazılır;
 *  - sinyal alımı sessizse (`ingest_silent`) uyarı bandı;
 *  - yeni izleme kaydedilince anahtar BİR KEZ gösterilir: yalnız ref'te; satıra / depolamaya / bildirime girmez, kapanınca DOM'dan gider;
 *  - kaydedildi ama anahtar dönmediyse açık bilgi ("Anahtar oluştur" ile üret);
 *  - pasif tür: sayfada "Şimdi kontrol et" yok; başlıkta CSV menüsü var.
 */
const KEY = 'hbk_Zp4mQ9vT4rW8yZ7Kp2mQ9vT4rW8yZ7Kp2mQ'
const NOW = '2026-11-26T09:00:00'
const row = (id, over = {}) => ({
  id, name: `Gece işi ${id}`, purpose: 'Gece yedeği bitince sinyal gönderir', team_id: 5, team_name: 'Takım A',
  group_name: 'Altyapı', tags: 'prod', active: true, state: 'UP', problems: [], has_key: true, key_hint: 'k3Qa',
  last_signal: 'SUCCESS', last_ping_at: NOW, last_success_at: NOW, schedule_mode: 'INTERVAL', interval_seconds: 3600,
  grace_seconds: 300, allowed_sources: [], noc_notify: true, noc_group_ids: [], ping_url: `/api/public/heartbeat/hb${id}abc`,
  can_check: false, can_edit: true, can_delete: true, can_rotate_key: true, ...over,
})
const props = { systemRole: 'ADMIN', teamId: 5, teamName: 'Takım A', myTeams: [{ id: 5, name: 'Takım A' }], globalAdmin: false }
const cardTitles = () => [...document.querySelectorAll('[data-monitor-open]')].map((e) => e.textContent)
const param = (k) => new URLSearchParams(window.location.search).get(k)

describe('HeartbeatMonitorPage', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    localStorage.clear()
    sessionStorage.clear()
    window.history.replaceState(null, '', '/?tab=heartbeat')
  })
  afterEach(() => { window.history.replaceState(null, '', '/') })

  it('?hbs=LATE yalnız geciken izlemeyi listeler; bilinmeyen değer tümüne düşer', async () => {
    const rows = [row(1), row(2, { state: 'LATE', problems: ['LATE'] }), row(3, { state: 'FAILED', problems: ['FAILED'] })]
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: rows })
    window.history.replaceState(null, '', '/?tab=heartbeat&hbs=LATE')
    const a = render(<HeartbeatMonitorPage {...props} />)
    await waitFor(() => expect(cardTitles()).toEqual(['Gece işi 2']))
    expect(param('hbs')).toBe('LATE')
    a.unmount()
    window.history.replaceState(null, '', '/?tab=heartbeat&hbs=BOGUS')
    render(<HeartbeatMonitorPage {...props} />)
    await waitFor(() => expect(cardTitles()).toHaveLength(3))
  })

  it('sinyal alımı sessizse uyarı bandı (zamanıyla); değilse yok', async () => {
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: [row(1)], ingest_silent: true, ingest_silent_since: '2026-11-26T08:10:00' })
    const a = render(<HeartbeatMonitorPage {...props} />)
    const band = await waitFor(() => { const b = document.querySelector('[data-slot="hbm-ingest-silent"]'); expect(b).not.toBeNull(); return b })
    expect(band.textContent).toContain('Signal intake is silent')
    expect(band.textContent).toContain('exact:2026-11-26T08:10:00')
    a.unmount()
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: [row(1)] })
    render(<HeartbeatMonitorPage {...props} />)
    await waitFor(() => expect(cardTitles()).toHaveLength(1))
    expect(document.querySelector('[data-slot="hbm-ingest-silent"]')).toBeNull()
  })

  it('pasif tür: "Şimdi kontrol et" yok; başlıkta CSV menüsü var', async () => {
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: [row(1), row(2)] })
    render(<HeartbeatMonitorPage {...props} />)
    await waitFor(() => expect(cardTitles()).toHaveLength(2))
    expect(screen.queryByRole('button', { name: /Check now|Şimdi kontrol/i })).toBeNull()
    expect(document.querySelector('[data-slot="monitor-csv-menu"]')).not.toBeNull()
  })

  it('kopyadan yeni izleme: generate_key ile oluşturulur; anahtar BİR KEZ pencerede, satıra / depolamaya / bildirime girmez', async () => {
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: [row(1)] })
    const created = row(9, { name: 'Gece işi 1 (kopya)', key_hint: 'mQ9x', state: 'WAITING', last_ping_at: null, last_success_at: null })
    api.monitoring.createHeartbeatMonitor.mockResolvedValue({ success: true, key: KEY, data: { ...created, key: KEY } })
    render(<HeartbeatMonitorPage {...props} />)
    await waitFor(() => expect(cardTitles()).toHaveLength(1))
    const dup = await waitFor(() => {
      const b = screen.getAllByRole('button').find((x) => / — (Duplicate|Kopyala)$/i.test(x.getAttribute('aria-label') || ''))
      expect(b).toBeTruthy()
      return b
    })
    fireEvent.click(dup)
    const form = screen.getAllByRole('dialog').at(-1)
    expect(form.querySelector('[data-slot="hbm-form-key-note"]')).not.toBeNull()
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: [row(1), created] })
    fireEvent.click(within(form).getByRole('button', { name: /^(save|kaydet)$/i }))
    await waitFor(() => expect(api.monitoring.createHeartbeatMonitor).toHaveBeenCalled())
    expect(api.monitoring.createHeartbeatMonitor.mock.calls[0][0]).toMatchObject({ generate_key: true })
    const reveal = await waitFor(() => { const d = document.querySelector('[data-slot="hbm-reveal"]'); expect(d).not.toBeNull(); return d })
    expect(reveal.querySelector('[data-slot="hbm-reveal-key"]').textContent).toContain(KEY)
    // Kart listesinde, depolamada ya da bildirimde anahtar yok
    for (const c of document.querySelectorAll('[data-slot="monitor-card"], [data-monitor-open]')) expect(c.textContent).not.toContain(KEY)
    const stored = [...Object.keys(localStorage).map((k) => localStorage.getItem(k)), ...Object.keys(sessionStorage).map((k) => sessionStorage.getItem(k))].join('|')
    expect(stored).not.toContain(KEY)
    for (const fn of Object.values(toastMock)) for (const c of fn.mock.calls) expect(JSON.stringify(c)).not.toContain(KEY)
    expect(window.location.href).not.toContain(KEY)
    // Kapat: "kaydettim" işaretli → onaysız kapanır; anahtar DOM'dan gider
    fireEvent.click(screen.getByRole('checkbox', { name: /I copied the key/ }))
    fireEvent.click(document.querySelector('[data-slot="hbm-reveal-close"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="hbm-reveal"]')).toBeNull())
    expect(document.body.textContent).not.toContain(KEY)
  })

  it('kaydedildi ama anahtar dönmedi: açıklayıcı bilgi, açılış penceresi yok', async () => {
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: [row(1)] })
    api.monitoring.createHeartbeatMonitor.mockResolvedValue({ success: true, data: row(9, { has_key: false, key_hint: null, state: 'NO_KEY' }) })
    render(<HeartbeatMonitorPage {...props} />)
    await waitFor(() => expect(cardTitles()).toHaveLength(1))
    const dup = await waitFor(() => {
      const b = screen.getAllByRole('button').find((x) => / — (Duplicate|Kopyala)$/i.test(x.getAttribute('aria-label') || ''))
      expect(b).toBeTruthy()
      return b
    })
    fireEvent.click(dup)
    fireEvent.click(within(screen.getAllByRole('dialog').at(-1)).getByRole('button', { name: /^(save|kaydet)$/i }))
    await waitFor(() => expect(toastMock.info).toHaveBeenCalledWith(expect.stringContaining('no key was generated')))
    expect(document.querySelector('[data-slot="hbm-reveal"]')).toBeNull()
  })

  it('liste okunamazsa hata bandı + yeniden dene (boş liste "izleme yok" sanılmaz)', async () => {
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: false, status: 503, code: 'DB_UNAVAILABLE', error: 'Veritabanına şu an ulaşılamıyor — biraz sonra yeniden deneyin.' })
    render(<HeartbeatMonitorPage {...props} />)
    const alert = await screen.findByRole('alert')
    expect(alert.textContent).toContain('Veritabanına şu an ulaşılamıyor')
    expect(screen.queryByText(/No heartbeat monitors yet|Henüz nabız izlemesi yok/i)).toBeNull()
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: [row(1)] })
    fireEvent.click(within(alert).getByRole('button'))
    await waitFor(() => expect(cardTitles()).toHaveLength(1))
  })
})
