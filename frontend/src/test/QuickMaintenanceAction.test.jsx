import { describe, it, expect, vi, beforeEach } from 'vitest'
import { screen, waitFor, fireEvent, within } from '@testing-library/react'
import { render } from './test-utils.jsx'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'

// "Bakıma al" (İ1 madde 1, 2026-12-03): düğme yalnız sunucu kabul edecekse çizilir; önizleme can_start false ise başlat
// kilitli ve nedeni yazılı; başlatma MEVCUT /maintenance/quick ucuna not + tek hedefle gider; hedef bakımdaysa "bitir".

const { apiMock, perms } = vi.hoisted(() => ({
  apiMock: { monitoring: { maintenance: { quickPreview: vi.fn(), quick: vi.fn(), pause: vi.fn(), update: vi.fn() } } },
  perms: { canManage: true, scope: { global_admin: false, manage_team_ids: [5] } },
}))
vi.mock('../api/client', () => ({ api: apiMock }))
vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => ({ canEdit: (k) => k === 'maintenance.manage' && perms.canManage, scope: perms.scope }),
}))
import { api } from '../api/client'
import QuickMaintenanceAction from '../components/maintenance/QuickMaintenanceAction.jsx'

const TARGET = { type: 'http', target: 'https://a.example.com', name: 'Ana site (Dijital Kanallar / Müşteri Deneyimi Platformu)' }
const okPreview = (data = {}) => ({ success: true, data: {
  can_start: true, max_minutes: 10080, keys: ['https://a.example.com'], affected: [{ type: 'http', id: 11, name: 'Ana site' }],
  affected_total: 1, hidden_count: 0, affected_capped: false, active: [], ...data } })

const trigger = () => document.querySelector('[data-slot="quick-maintenance-trigger"]')
async function openMenu() {
  pressMenuTrigger(trigger())
  return screen.findByRole('menu')
}
async function pickPreset(minutes) {
  const menu = await openMenu()
  fireEvent.click(menu.querySelector(`[data-slot="quick-maintenance-preset"][data-minutes="${minutes}"]`))
  return screen.findByRole('dialog')
}

beforeEach(() => {
  vi.clearAllMocks()
  perms.canManage = true
  perms.scope = { global_admin: false, manage_team_ids: [5] }
  api.monitoring.maintenance.quickPreview.mockResolvedValue(okPreview())
  api.monitoring.maintenance.quick.mockResolvedValue({ success: true, data: { id: 3 } })
})

describe('QuickMaintenanceAction — görünürlük', () => {
  it('izin yoksa, kapsam dışı takımda, kapsam okunamadıysa ya da hedef yoksa hiç çizilmez (istek de yok)', () => {
    perms.canManage = false
    const { rerender } = render(<QuickMaintenanceAction target={TARGET} teamId={5} />)
    expect(trigger()).toBeNull()
    perms.canManage = true
    rerender(<QuickMaintenanceAction target={TARGET} teamId={9} />)
    expect(trigger()).toBeNull()
    perms.scope = null
    rerender(<QuickMaintenanceAction target={TARGET} teamId={5} />)
    expect(trigger()).toBeNull()
    perms.scope = { global_admin: false, manage_team_ids: [5] }
    rerender(<QuickMaintenanceAction target={null} teamId={5} />)
    expect(trigger()).toBeNull()
    expect(api.monitoring.maintenance.quickPreview).not.toHaveBeenCalled()
  })

  it('takımını yöneten görür; global yönetici takımsız hedefte de görür; adı erişilebilir adda', () => {
    const { rerender } = render(<QuickMaintenanceAction target={TARGET} teamId={5} />)
    expect(trigger()).not.toBeNull()
    expect(trigger().getAttribute('aria-label')).toContain(TARGET.name)
    perms.scope = { global_admin: true }
    rerender(<QuickMaintenanceAction target={TARGET} teamId={null} variant="button" />)
    expect(trigger().textContent).toMatch(/Bakıma al|Put in maintenance/)
  })
})

describe('QuickMaintenanceAction — akış', () => {
  it('menü açılınca önizleme okunur; hazır süre → pencere; not + başlat → /quick tek hedef ve not', async () => {
    const onChanged = vi.fn()
    render(<QuickMaintenanceAction target={TARGET} teamId={5} onChanged={onChanged} />)
    const dlg = await pickPreset(60)
    expect(api.monitoring.maintenance.quickPreview).toHaveBeenCalledWith(
      { targets: [{ type: 'http', target: 'https://a.example.com', name: TARGET.name }] }, expect.objectContaining({ signal: expect.anything() }))
    // Etkilenen izleme listesi + hedef adı (kesilmeden)
    await waitFor(() => expect(dlg.querySelector('[data-slot="quick-maintenance-affected-item"]')).not.toBeNull())
    expect(dlg.querySelector('[data-slot="quick-maintenance-target"]').textContent).toContain(TARGET.name)
    fireEvent.change(dlg.querySelector('[data-slot="quick-maintenance-note"]'), { target: { value: '  sürüm geçişi ' } })
    fireEvent.click(dlg.querySelector('[data-slot="quick-maintenance-start"]'))
    await waitFor(() => expect(api.monitoring.maintenance.quick).toHaveBeenCalledTimes(1))
    const body = api.monitoring.maintenance.quick.mock.calls[0][0]
    expect(body.minutes).toBe(60)
    expect(body.description).toBe('sürüm geçişi')
    expect(body.targets).toEqual([{ type: 'http', target: 'https://a.example.com', name: TARGET.name }])
    expect(body.name).toMatch(/^(Hızlı bakım|Quick maintenance): /)
    await waitFor(() => expect(onChanged).toHaveBeenCalledTimes(1))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
  })

  it('not boşsa description gönderilmez; süre tavanı aşarsa alanda hata, istek yok', async () => {
    render(<QuickMaintenanceAction target={TARGET} teamId={5} />)
    const dlg = await pickPreset(30)
    const minutes = within(dlg).getByLabelText(/Özel dakika|Custom minutes|dakika|minutes/i)
    fireEvent.change(minutes, { target: { value: String(10081) } })
    fireEvent.click(dlg.querySelector('[data-slot="quick-maintenance-start"]'))
    await waitFor(() => expect(dlg.textContent).toMatch(/en çok|at most/i))
    expect(api.monitoring.maintenance.quick).not.toHaveBeenCalled()
    fireEvent.change(minutes, { target: { value: '45' } })
    fireEvent.click(dlg.querySelector('[data-slot="quick-maintenance-start"]'))
    await waitFor(() => expect(api.monitoring.maintenance.quick).toHaveBeenCalledTimes(1))
    expect('description' in api.monitoring.maintenance.quick.mock.calls[0][0]).toBe(false)
  })

  it('başlata çift tıklama tek /quick isteği gönderir (iki pencere açılmaz)', async () => {
    let release
    api.monitoring.maintenance.quick.mockImplementation(() => new Promise((r) => { release = r }))
    render(<QuickMaintenanceAction target={TARGET} teamId={5} />)
    const dlg = await pickPreset(60)
    const start = dlg.querySelector('[data-slot="quick-maintenance-start"]')
    fireEvent.click(start)
    fireEvent.click(start)
    fireEvent.click(start)
    await waitFor(() => expect(api.monitoring.maintenance.quick).toHaveBeenCalledTimes(1))
    release({ success: true, data: { id: 9 } })
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(api.monitoring.maintenance.quick).toHaveBeenCalledTimes(1)
  })

  it('StrictMode (geliştirme sunucusu): başlatma yanıtı uygulanır — pencere kapanır, onChanged çağrılır', async () => {
    const onChanged = vi.fn()
    render(<QuickMaintenanceAction target={TARGET} teamId={5} onChanged={onChanged} />, { reactStrictMode: true })
    const dlg = await pickPreset(60)
    fireEvent.click(dlg.querySelector('[data-slot="quick-maintenance-start"]'))
    await waitFor(() => expect(onChanged).toHaveBeenCalledTimes(1))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(api.monitoring.maintenance.quick).toHaveBeenCalledTimes(1)
  })

  it('önizleme can_start false → başlat kilitli + sunucu metni; izin nedeni kendi metni', async () => {
    api.monitoring.maintenance.quickPreview.mockResolvedValue(okPreview({ can_start: false, reason: 'scope', message: 'Bu hedef başka takımın: https://a.example.com' }))
    render(<QuickMaintenanceAction target={TARGET} teamId={5} />)
    const dlg = await pickPreset(30)
    await waitFor(() => expect(dlg.querySelector('[data-slot="quick-maintenance-blocked"]')).not.toBeNull())
    expect(dlg.querySelector('[data-slot="quick-maintenance-blocked"]').textContent).toContain('başka takımın')
    expect(dlg.querySelector('[data-slot="quick-maintenance-start"]').disabled).toBe(true)
  })

  it('önizleme okunamadı → "okunamadı + yeniden dene" (asla "izleme yok"); başlat açık (sunucu karar verir)', async () => {
    api.monitoring.maintenance.quickPreview.mockResolvedValue({ success: false, status: 500 })
    render(<QuickMaintenanceAction target={TARGET} teamId={5} />)
    const dlg = await pickPreset(30)
    const sec = dlg.querySelector('[data-slot="quick-maintenance-affected"]')
    await waitFor(() => expect(sec.querySelector('[data-state="failed"]')).not.toBeNull())
    expect(sec.querySelector('[data-state="empty"]')).toBeNull()
    expect(dlg.querySelector('[data-slot="quick-maintenance-start"]').disabled).toBe(false)
    api.monitoring.maintenance.quickPreview.mockResolvedValue(okPreview())
    fireEvent.click(within(sec).getByRole('button', { name: /Yeniden dene|Try again/ }))
    await waitFor(() => expect(sec.querySelector('[data-state="ok"]')).not.toBeNull())
  })

  it('eski sunucu (404) → "desteklemiyor" notu; etkilenenler okunamadı → ayrı metin; gizli sayı', async () => {
    api.monitoring.maintenance.quickPreview.mockResolvedValue({ success: false, status: 404 })
    const { unmount } = render(<QuickMaintenanceAction target={TARGET} teamId={5} />)
    let dlg = await pickPreset(30)
    await waitFor(() => expect(dlg.querySelector('[data-state="unsupported"]')).not.toBeNull())
    unmount()
    api.monitoring.maintenance.quickPreview.mockResolvedValue(okPreview({ affected: null, affected_error: true }))
    const r2 = render(<QuickMaintenanceAction target={TARGET} teamId={5} />)
    dlg = await pickPreset(30)
    await waitFor(() => expect(dlg.querySelector('[data-state="unreadable"]')).not.toBeNull())
    r2.unmount()
    api.monitoring.maintenance.quickPreview.mockResolvedValue(okPreview({ affected: [], affected_total: 0, hidden_count: 2 }))
    render(<QuickMaintenanceAction target={TARGET} teamId={5} />)
    dlg = await pickPreset(30)
    await waitFor(() => expect(dlg.querySelector('[data-slot="quick-maintenance-hidden"]')).not.toBeNull())
    expect(dlg.querySelector('[data-state="empty"]')).toBeNull()
  })

  it('sunucu notu reddederse (field description) hata notun altında; başka hata üstte', async () => {
    api.monitoring.maintenance.quick.mockResolvedValue({ success: false, field: 'description', error: 'Not çok uzun' })
    render(<QuickMaintenanceAction target={TARGET} teamId={5} />)
    const dlg = await pickPreset(30)
    fireEvent.click(dlg.querySelector('[data-slot="quick-maintenance-start"]'))
    await waitFor(() => expect(dlg.textContent).toContain('Not çok uzun'))
    expect(dlg.querySelector('[role="alert"]')).toBeNull()
    api.monitoring.maintenance.quick.mockResolvedValue({ success: false, error: 'Sunucu hatası' })
    fireEvent.click(dlg.querySelector('[data-slot="quick-maintenance-start"]'))
    await waitFor(() => expect(dlg.querySelector('[role="alert"]')?.textContent).toContain('Sunucu hatası'))
  })

  it('hedef zaten bakımda: menüde "bitir" (can_end), tek seferlikte süre kısaltılır', async () => {
    api.monitoring.maintenance.quickPreview.mockResolvedValue(okPreview({ active: [
      { id: 4, name: 'Gece çalışması', recurrence: 'NONE', start_at: '2026-12-03T08:00:00', end_at: '2026-12-03T12:00:00', can_end: true },
      { id: 5, name: 'Başka takımın penceresi', recurrence: 'NONE', end_at: '2026-12-03T12:00:00', can_end: false },
    ] }))
    api.monitoring.maintenance.update.mockResolvedValue({ success: true })
    render(<QuickMaintenanceAction target={TARGET} teamId={5} />)
    const menu = await openMenu()
    await waitFor(() => expect(menu.querySelector('[data-slot="quick-maintenance-end"]')).not.toBeNull())
    expect(menu.querySelector('[data-slot="quick-maintenance-active"]')).not.toBeNull()
    fireEvent.click(menu.querySelector('[data-slot="quick-maintenance-end"]'))
    const confirm = await screen.findByRole('dialog')
    fireEvent.click(within(confirm).getAllByRole('button').find((b) => /bitir|End/i.test(b.textContent)))
    await waitFor(() => expect(api.monitoring.maintenance.update).toHaveBeenCalledWith(4, expect.objectContaining({ durationMinutes: expect.any(Number) })))
    expect(api.monitoring.maintenance.pause).not.toHaveBeenCalled()
  })

  it('hedef zaten bakımda: pencerede bilgi bandı (kanca saran öğede), yalnız can_end satırında "bitir"', async () => {
    api.monitoring.maintenance.quickPreview.mockResolvedValue(okPreview({ active: [
      { id: 4, name: 'Gece çalışması', recurrence: 'NONE', end_at: '2026-12-03T12:00:00', can_end: true },
      { id: 5, name: 'Başka takımın penceresi', recurrence: 'NONE', end_at: '2026-12-03T12:00:00', can_end: false },
    ] }))
    render(<QuickMaintenanceAction target={TARGET} teamId={5} />)
    const dlg = await pickPreset(30)
    await waitFor(() => expect(dlg.querySelector('[data-slot="quick-maintenance-already"]')).not.toBeNull())
    const band = dlg.querySelector('[data-slot="quick-maintenance-already"]')
    expect(band.textContent).toContain('Gece çalışması')
    expect(band.textContent).toContain('Başka takımın penceresi')
    expect(within(band).getAllByRole('button')).toHaveLength(1)
  })

  it('kart tıklaması: menü tetiği kartın onClick\'ine kabarcıklanmaz', async () => {
    const cardClick = vi.fn()
    render(<div onClick={cardClick}><QuickMaintenanceAction target={TARGET} teamId={5} /></div>)
    pressMenuTrigger(trigger())
    await screen.findByRole('menu')
    expect(cardClick).not.toHaveBeenCalled()
  })
})
