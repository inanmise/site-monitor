import { describe, it, expect, vi, beforeEach } from 'vitest'
import { act, screen, waitFor, fireEvent, within } from '@testing-library/react'
import { render } from './test-utils.jsx'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'

// Süreli duraklatma (İ2 §7, 2026-12-03): kart / pencere düğmesi. Etkin izlemede "N süre duraklat", duraklatılmışta
// "otomatik devam planla / kaldır". Yalnız yazabilene çizilir; eski sunucu "bu sürümde yok" der; yanıtsız işlem "sonuç
// bilinmiyor" der; başarı sayfaya olay olarak duyurulur.

const { apiMock, perms } = vi.hoisted(() => ({
  apiMock: { monitoring: { pausePlans: { list: vi.fn(), schedule: vi.fn(), cancel: vi.fn() } } },
  perms: { keys: new Set(['monitoring.crud']) },
}))
vi.mock('../api/client', () => ({ api: apiMock }))
vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => ({ canEdit: (k) => perms.keys.has(k) }),
}))
import { api } from '../api/client'
import TimedPauseAction, { PausePlanNote } from '../components/monitoring/pause/TimedPauseAction.jsx'
import { PAUSE_CHANGED_EVENT, resetPausePlans } from '../components/monitoring/pause/pausePlanStore.js'

const NAME = 'Ödeme API sağlık kontrolü (Dijital Kanallar / Müşteri Deneyimi Platformu — Üretim)'
const active = { id: 11, name: NAME, active: true }
const paused = { id: 11, name: NAME, active: false }
const trigger = () => document.querySelector('[data-slot="timed-pause-trigger"]')
async function openMenu() {
  pressMenuTrigger(trigger())
  return screen.findByRole('menu')
}
async function pick(mode) {
  const menu = await openMenu()
  fireEvent.click(menu.querySelector(`[data-slot="timed-pause-option"][data-mode="${mode}"]`))
  return screen.findByRole('dialog')
}
const submit = (dlg) => fireEvent.click(dlg.querySelector('[data-slot="timed-pause-submit"]'))

beforeEach(() => {
  vi.clearAllMocks()
  resetPausePlans()
  perms.keys = new Set(['monitoring.crud', 'monitoring.scripted'])
  api.monitoring.pausePlans.list.mockResolvedValue({ success: true, data: { items: [] } })
  api.monitoring.pausePlans.schedule.mockResolvedValue({ success: true, data: { active: false } })
  api.monitoring.pausePlans.cancel.mockResolvedValue({ success: true })
})

describe('TimedPauseAction — görünürlük', () => {
  it('izin yok, satır yazılamaz, sayfa satırı yazılamaz der ya da tür desteklenmez → çizilmez (istek de yok)', () => {
    perms.keys = new Set()
    const { rerender } = render(<TimedPauseAction type="HTTP" monitor={active} />)
    expect(trigger()).toBeNull()
    perms.keys = new Set(['monitoring.crud'])
    rerender(<TimedPauseAction type="HTTP" monitor={{ ...active, can_edit: false }} />)
    expect(trigger()).toBeNull()
    rerender(<TimedPauseAction type="HTTP" monitor={active} canEditRow={false} />)
    expect(trigger()).toBeNull()
    rerender(<TimedPauseAction type="SSL" monitor={active} />)
    expect(trigger()).toBeNull()
    rerender(<TimedPauseAction type="SCRIPTED" monitor={active} />)
    expect(trigger()).toBeNull()   // sentetik izleme kendi iznini ister
    rerender(<TimedPauseAction type="HTTP" monitor={active} />)
    expect(trigger()).not.toBeNull()
    expect(trigger().getAttribute('aria-label')).toContain(NAME)
    expect(api.monitoring.pausePlans.list).not.toHaveBeenCalled()   // etkin izlemede plan okunmaz
  })
})

describe('TimedPauseAction — etkin izleme', () => {
  it('menü beş seçenek sunar; 1 saat → onay penceresi → tek istek, toast ve sayfaya olay', async () => {
    const seen = []
    const h = (e) => seen.push(e.detail)
    window.addEventListener(PAUSE_CHANGED_EVENT, h)
    render(<TimedPauseAction type="HTTP" monitor={active} />)
    const menu = await openMenu()
    expect([...menu.querySelectorAll('[data-slot="timed-pause-option"]')].map((x) => x.dataset.mode))
      .toEqual(['1h', '1d', '1w', 'date', 'indefinite'])
    fireEvent.click(menu.querySelector('[data-mode="1h"]'))
    const dlg = await screen.findByRole('dialog')
    expect(dlg.querySelector('[data-slot="timed-pause-target"]').textContent).toContain(NAME)
    fireEvent.change(dlg.querySelector('[data-slot="timed-pause-reason"]'), { target: { value: '  sunucu taşınıyor ' } })
    submit(dlg)
    await waitFor(() => expect(api.monitoring.pausePlans.schedule).toHaveBeenCalledTimes(1))
    expect(api.monitoring.pausePlans.schedule).toHaveBeenCalledWith('http', 11, { minutes: 60, reason: 'sunucu taşınıyor' })
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(seen).toEqual([{ type: 'http', id: 11, active: false }])
    window.removeEventListener(PAUSE_CHANGED_EVENT, h)
  })

  it('süresiz: neden alanı yok, gövde indefinite', async () => {
    render(<TimedPauseAction type="PING" monitor={active} />)
    const dlg = await pick('indefinite')
    expect(dlg.querySelector('[data-slot="timed-pause-reason"]')).toBeNull()
    submit(dlg)
    await waitFor(() => expect(api.monitoring.pausePlans.schedule).toHaveBeenCalledWith('ping', 11, { indefinite: true }))
  })

  it('çift tıklama tek istek gönderir', async () => {
    let resolve
    api.monitoring.pausePlans.schedule.mockReturnValue(new Promise((r) => { resolve = r }))
    render(<TimedPauseAction type="HTTP" monitor={active} />)
    const dlg = await pick('1d')
    submit(dlg)
    submit(dlg)
    resolve({ success: true, data: { active: false } })
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(api.monitoring.pausePlans.schedule).toHaveBeenCalledTimes(1)
  })

  it('sunucu alan hatası alanın altında; pencere açık kalır', async () => {
    api.monitoring.pausePlans.schedule.mockResolvedValue({ success: false, status: 400, field: 'reason', error: 'Neden çok uzun (sunucu)' })
    render(<TimedPauseAction type="HTTP" monitor={active} />)
    const dlg = await pick('1h')
    submit(dlg)
    expect(await within(dlg).findByText('Neden çok uzun (sunucu)')).toBeInTheDocument()
    expect(screen.getByRole('dialog')).toBeInTheDocument()
  })

  it('duraklatıldı ama plan kurulamadı (409 PAUSE_PLAN_NOT_SET) → sunucunun cümlesi pencerede, kart duraklatılmış olayını alır', async () => {
    const seen = []
    const h = (e) => seen.push(e.detail)
    window.addEventListener(PAUSE_CHANGED_EVENT, h)
    api.monitoring.pausePlans.schedule.mockResolvedValue({ success: false, status: 409, code: 'PAUSE_PLAN_NOT_SET',
      error: 'İzleme duraklatıldı ama otomatik devam planı kurulamadı — elle devam ettirin ya da planı yeniden kurun.',
      paused_now: true, active: false })
    render(<TimedPauseAction type="HTTP" monitor={active} />)
    const dlg = await pick('1h')
    submit(dlg)
    expect(await within(dlg).findByText(/duraklatıldı ama otomatik devam planı kurulamadı/)).toBeInTheDocument()
    expect(screen.getByRole('dialog')).toBeInTheDocument()
    expect(seen).toEqual([{ type: 'http', id: 11, active: false }])
    window.removeEventListener(PAUSE_CHANGED_EVENT, h)
  })

  it('eski sunucu (405) → "bu sürümde yok" bandı ve gönder kilitli', async () => {
    api.monitoring.pausePlans.schedule.mockResolvedValue({ success: false, status: 405 })
    render(<TimedPauseAction type="HTTP" monitor={active} />)
    const dlg = await pick('1w')
    submit(dlg)
    await waitFor(() => expect(dlg.querySelector('[data-slot="timed-pause-unsupported"]')).not.toBeNull())
    expect(dlg.querySelector('[data-slot="timed-pause-submit"]')).toBeDisabled()
  })

  it('yanıt yok (ağ hatası) → "sonuç bilinmiyor" — yeniden deneme önerisi önce denetle der', async () => {
    api.monitoring.pausePlans.schedule.mockRejectedValue(new Error('Failed to fetch'))
    render(<TimedPauseAction type="HTTP" monitor={active} />)
    const dlg = await pick('1h')
    submit(dlg)
    await waitFor(() => expect(within(dlg).getByRole('alert').textContent).toMatch(/tamamlanmış olabilir|may have completed/))
    expect(within(dlg).getByRole('alert').textContent).not.toMatch(/Failed to fetch/)
  })
})

describe('TimedPauseAction — duraklatılmış izleme', () => {
  it('plan okunur; menü mevcut planı ve "kaldır"ı gösterir; süresiz seçeneği yok; kaldır onay ister', async () => {
    api.monitoring.pausePlans.list.mockResolvedValue({ success: true, data: { items: [
      { monitor_id: 11, resume_at: '2026-12-04T10:00:00', reason: 'taşıma', paused_by: 'Ayşe Yılmaz', state: 'PLANNED' },
    ] } })
    render(<TimedPauseAction type="HTTP" monitor={paused} />)
    await waitFor(() => expect(api.monitoring.pausePlans.list).toHaveBeenCalledWith('http'))
    expect(trigger().dataset.paused).toBe('true')
    const menu = await openMenu()
    expect([...menu.querySelectorAll('[data-slot="timed-pause-option"]')].map((x) => x.dataset.mode))
      .toEqual(['1h', '1d', '1w', 'date'])
    await waitFor(() => expect(menu.querySelector('[data-slot="timed-pause-current"]')).not.toBeNull())
    fireEvent.click(menu.querySelector('[data-slot="timed-pause-remove"]'))
    const confirm = await screen.findByRole('dialog')
    expect(confirm.textContent).toContain(NAME)
    const yes = within(confirm).getAllByRole('button').find((b) => /kaldır|Remove/i.test(b.textContent))
    fireEvent.click(yes)
    await waitFor(() => expect(api.monitoring.pausePlans.cancel).toHaveBeenCalledWith('http', 11))
  })

  it('tarih seçimi: tarih + neden alanı; varsayılan iki saat sonrası, gövde resume_at', async () => {
    render(<TimedPauseAction type="HTTP" monitor={paused} />)
    const dlg = await pick('date')
    expect(dlg.querySelector('[data-slot="timed-pause-date"]')).not.toBeNull()
    expect(dlg.querySelector('[data-slot="timed-pause-reason"]')).not.toBeNull()
    // Varsayılan tarih 2 saat sonrası — geçerli; gönderim resume_at taşır
    submit(dlg)
    await waitFor(() => expect(api.monitoring.pausePlans.schedule).toHaveBeenCalledTimes(1))
    const body = api.monitoring.pausePlans.schedule.mock.calls[0][2]
    expect(Object.keys(body)).toEqual(['resume_at'])
    expect(body.resume_at).toMatch(/^\d{4}-\d\d-\d\dT\d\d:\d\d:00$/)
  })
})

describe('PausePlanNote', () => {
  it('plan varsa devam zamanını yazar; başarısız devam uyarı tonunda; okunamayan plan hiçbir şey çizmez', async () => {
    api.monitoring.pausePlans.list.mockResolvedValueOnce({ success: true, data: { items: [
      { monitor_id: 11, resume_at: '2026-12-04T10:00:00', state: 'PLANNED' },
      { monitor_id: 12, resume_at: '2026-12-04T10:00:00', state: 'FAILED' },
    ] } })
    const { container, rerender } = render(<PausePlanNote type="HTTP" id={11} />)
    await waitFor(() => expect(container.querySelector('[data-slot="monitor-pause-plan"]')).not.toBeNull())
    expect(container.querySelector('[data-slot="monitor-pause-plan"]').dataset.state).toBe('planned')
    rerender(<PausePlanNote type="HTTP" id={12} />)
    expect(container.querySelector('[data-slot="monitor-pause-plan"]').dataset.state).toBe('failed')
    rerender(<PausePlanNote type="HTTP" id={13} />)
    expect(container.querySelector('[data-slot="monitor-pause-plan"]')).toBeNull()

    act(() => { resetPausePlans() })
    api.monitoring.pausePlans.list.mockResolvedValueOnce({ success: false, status: 500 })
    rerender(<PausePlanNote type="PING" id={11} />)
    await waitFor(() => expect(api.monitoring.pausePlans.list).toHaveBeenCalledWith('ping'))
    expect(container.querySelector('[data-slot="monitor-pause-plan"]')).toBeNull()
  })
})

describe('PausePlanNote — başarısız devamın nedeni (inceleme 2026-12-03, ŞÜPHELİ-4)', () => {
  it('FAILED planın neden KODU kartta kendi dilinde yazılır (ham kod / sınıf adı yok); nedensiz FAILED eski metni yazar; PLANNED neden göstermez', async () => {
    api.monitoring.pausePlans.list.mockResolvedValueOnce({ success: true, data: { items: [
      { monitor_id: 21, resume_at: '2026-12-04T10:00:00', state: 'FAILED', last_error: 'PERMISSION' },
      { monitor_id: 24, resume_at: '2026-12-04T10:00:00', state: 'FAILED', last_error: 'NullPointerException' },
      { monitor_id: 22, resume_at: '2026-12-04T10:00:00', state: 'FAILED' },
      { monitor_id: 23, resume_at: '2026-12-04T10:00:00', state: 'PLANNED', last_error: 'eski' },
    ] } })
    const { container, rerender } = render(<PausePlanNote type="HTTP" id={21} />)
    await waitFor(() => expect(container.querySelector('[data-slot="monitor-pause-plan"]')).not.toBeNull())
    const note = () => container.querySelector('[data-slot="monitor-pause-plan"]')
    expect(note().dataset.state).toBe('failed')
    expect(note().textContent).toMatch(/yetki reddedildi|permission refused/)
    expect(note().textContent).not.toContain('PERMISSION')
    rerender(<PausePlanNote type="HTTP" id={24} />)
    expect(note().textContent).toMatch(/neden bilinmiyor|reason unknown/)
    expect(note().textContent).not.toContain('NullPointerException')
    rerender(<PausePlanNote type="HTTP" id={22} />)
    expect(note().dataset.state).toBe('failed')
    expect(note().textContent).not.toMatch(/\(\)|undefined|null/)
    rerender(<PausePlanNote type="HTTP" id={23} />)
    expect(note().dataset.state).toBe('planned')
    expect(note().textContent).not.toContain('eski')
  })
})

