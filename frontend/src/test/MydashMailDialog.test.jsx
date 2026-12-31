import { describe, it, expect, vi, beforeEach } from 'vitest'
import { fireEvent, waitFor } from '@testing-library/react'
import { render } from './test-utils.jsx'
import MydashMailDialog from '../components/mydash/MydashMailDialog.jsx'

vi.mock('../api/client', () => ({
  api: { me: {
    getMydashMail: vi.fn(),
    saveMydashMail: vi.fn(),
  } },
  formatDate: (x) => x,
  formatDateSec: (x) => x,
}))
import { api } from '../api/client'

const slot = (name, root = document) => root.querySelector(`[data-slot="${name}"]`)
const slots = (name, root = document) => [...root.querySelectorAll(`[data-slot="${name}"]`)]

const DATA = {
  enabled: false, time: '08:00', weekdays_only: true, dashboard_id: 'main', saved_views: [], version: 0,
  updated_at: null, service_enabled: true, time_zone: 'Europe/Istanbul', has_email: true, last: null, next_send: null,
  prefs_unreadable: false,
  dashboards: [{ id: 'main', name: null }, { id: 'sabah', name: 'Sabah panosu — Dijital Kanallar Operasyon Müdürlüğü' }],
  views: [{ list: 'http', name: 'Kritik' }, { list: 'ping', name: 'Şube ağları' }],
  limits: { max_views: 5, send_window_hours: 3 },
}

function mount(props = {}) {
  const onClose = props.onClose || vi.fn()
  const r = render(<MydashMailDialog open onClose={onClose} />)
  return { ...r, onClose }
}

async function ready() {
  await waitFor(() => expect(slot('mydash-mail')?.getAttribute('data-state')).toBe('ok'))
}

beforeEach(() => {
  api.me.getMydashMail.mockReset()
  api.me.saveMydashMail.mockReset()
  api.me.getMydashMail.mockResolvedValue({ success: true, data: DATA })
  api.me.saveMydashMail.mockResolvedValue({ success: true, data: { ...DATA, enabled: true, version: 1 } })
})

describe('MydashMailDialog', () => {
  it('yükler; panolar ve görünümler listelenir, kapalıyken "sonraki: kapalı"', async () => {
    mount()
    await ready()
    expect(slot('mydash-mail-enabled').getAttribute('data-state')).toBe('unchecked')
    expect(slot('mydash-mail-time').value).toBe('08:00')
    const board = slot('mydash-mail-board')
    expect([...board.querySelectorAll('option')].map((o) => o.value)).toEqual(['main', 'sabah'])
    expect(slots('mydash-mail-view')).toHaveLength(2)
    expect(slot('mydash-mail-next').textContent).toMatch(/Off/)
    expect(slot('mydash-mail-last').textContent).toMatch(/None sent yet/)
  })

  it('okunamazsa "okunamadı + tekrar dene"; tekrar dene okur', async () => {
    api.me.getMydashMail.mockResolvedValueOnce({ success: false, status: 500, error: 'Sunucu şu an yanıt vermiyor, birazdan deneyin.' })
    mount()
    await waitFor(() => expect(slot('mydash-mail').getAttribute('data-state')).toBe('failed'))
    expect(slot('mydash-mail-failed').textContent).toMatch(/Sunucu şu an yanıt vermiyor/)
    expect(slot('mydash-mail-save').disabled).toBe(true)
    fireEvent.click(slot('mydash-mail-retry'))
    await ready()
    expect(api.me.getMydashMail).toHaveBeenCalledTimes(2)
  })

  it('eski pod (404 / 405) → "bu sürümde yok", kayıt kapalı', async () => {
    api.me.getMydashMail.mockResolvedValue({ success: false, status: 405 })
    mount()
    await waitFor(() => expect(slot('mydash-mail').getAttribute('data-state')).toBe('unsupported'))
    expect(slot('mydash-mail-unsupported')).toBeTruthy()
    expect(slot('mydash-mail-save').disabled).toBe(true)
  })

  it('yalnız değişen alanlar + sürüm gönderilir; başarıda kapanır', async () => {
    const { onClose } = mount()
    await ready()
    fireEvent.click(slot('mydash-mail-enabled'))
    fireEvent.change(slot('mydash-mail-time'), { target: { value: '07:30' } })
    fireEvent.click(slot('mydash-mail-save'))
    await waitFor(() => expect(api.me.saveMydashMail).toHaveBeenCalledTimes(1))
    expect(api.me.saveMydashMail.mock.calls[0][0]).toEqual({ enabled: true, time: '07:30', version: 0 })
    await waitFor(() => expect(onClose).toHaveBeenCalled())
  })

  it('görünüm seçimi gövdede liste olarak gider', async () => {
    mount()
    await ready()
    const box = slots('mydash-mail-view')[1].querySelector('button[role="checkbox"]')
    fireEvent.click(box)
    fireEvent.click(slot('mydash-mail-save'))
    await waitFor(() => expect(api.me.saveMydashMail).toHaveBeenCalled())
    expect(api.me.saveMydashMail.mock.calls[0][0]).toEqual({ saved_views: [{ list: 'ping', name: 'Şube ağları' }], version: 0 })
  })

  it('değişiklik yoksa istek gönderilmeden kapanır', async () => {
    const { onClose } = mount()
    await ready()
    fireEvent.click(slot('mydash-mail-save'))
    await waitFor(() => expect(onClose).toHaveBeenCalled())
    expect(api.me.saveMydashMail).not.toHaveBeenCalled()
  })

  it('geçersiz saat istemcide yakalanır, alanın altında görünür', async () => {
    mount()
    await ready()
    fireEvent.change(slot('mydash-mail-time'), { target: { value: '' } })
    fireEvent.click(slot('mydash-mail-save'))
    await waitFor(() => expect(document.querySelector('[data-field="time"]')?.textContent).toMatch(/HH:MM/))
    expect(api.me.saveMydashMail).not.toHaveBeenCalled()
  })

  it('409 → başka sekme bandı, kayıt kilitli; "son hâli yükle" yeniden okur', async () => {
    api.me.saveMydashMail.mockResolvedValue({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION',
      error: 'Bu ayarlar başka bir sekmede değiştirildi.' })
    mount()
    await ready()
    fireEvent.click(slot('mydash-mail-enabled'))
    fireEvent.click(slot('mydash-mail-save'))
    await waitFor(() => expect(slot('mydash-mail-conflict')).toBeTruthy())
    expect(slot('mydash-mail-save').disabled).toBe(true)
    api.me.getMydashMail.mockResolvedValue({ success: true, data: { ...DATA, enabled: true, version: 4 } })
    fireEvent.click(slot('mydash-mail-reload'))
    await waitFor(() => expect(slot('mydash-mail-conflict')).toBeFalsy())
    expect(slot('mydash-mail-enabled').getAttribute('data-state')).toBe('checked')
  })

  it('sunucu alan hatası (400) alanın altına yazılır', async () => {
    api.me.saveMydashMail.mockResolvedValue({ success: false, status: 400, code: 'VALIDATION_FAILED', field: 'dashboard_id',
      error: 'Seçilen pano artık yok; başka bir pano seçin.' })
    mount()
    await ready()
    fireEvent.change(slot('mydash-mail-board'), { target: { value: 'sabah' } })
    fireEvent.click(slot('mydash-mail-save'))
    await waitFor(() => expect(document.querySelector('[data-field="dashboard_id"]')?.textContent)
      .toMatch(/Seçilen pano artık yok/))
  })

  it('yanıt gelmezse (zaman aşımı) körlemesine yeniden göndermez; son hâli okur ve söyler', async () => {
    api.me.saveMydashMail.mockResolvedValue({ success: false, status: 0, code: 'REQUEST_TIMEOUT', error: 'zaman aşımı' })
    mount()
    await ready()
    fireEvent.click(slot('mydash-mail-enabled'))
    fireEvent.click(slot('mydash-mail-save'))
    await waitFor(() => expect(slot('mydash-mail-note')).toBeTruthy())
    expect(slot('mydash-mail-note').textContent).toMatch(/latest saved settings were loaded/)
    expect(api.me.saveMydashMail).toHaveBeenCalledTimes(1)
    expect(api.me.getMydashMail).toHaveBeenCalledTimes(2)
  })

  it('son gönderim durumu: başarısız kırmızı, bilinmeyen nötr (asla yeşil değil); e-postasız ve kapalı servis uyarısı', async () => {
    api.me.getMydashMail.mockResolvedValue({ success: true, data: { ...DATA, enabled: true, has_email: false, service_enabled: false,
      last: { day: '2026-12-24', status: 'UNKNOWN', reason: null, at: '2026-12-24T05:00:00Z' } } })
    mount()
    await ready()
    expect(slot('mydash-mail-last').getAttribute('data-tone')).toBe('neutral')
    expect(slot('mydash-mail-no-email')).toBeTruthy()
    expect(slot('mydash-mail-service-off')).toBeTruthy()
    expect(slot('mydash-mail-next').textContent).toMatch(/system setting is off/)
  })

  it('kayıtlı ama artık olmayan görünüm "bulunamadı" rozetiyle listelenir ve kaldırılabilir', async () => {
    api.me.getMydashMail.mockResolvedValue({ success: true, data: { ...DATA,
      saved_views: [{ list: 'dns', name: 'Silinmiş görünüm' }] } })
    mount()
    await ready()
    const missing = slots('mydash-mail-view').find((v) => v.getAttribute('data-missing') === 'true')
    expect(missing).toBeTruthy()
    expect(slot('mydash-mail-view-missing', missing)).toBeTruthy()
    fireEvent.click(missing.querySelector('button[role="checkbox"]'))
    fireEvent.click(slot('mydash-mail-save'))
    await waitFor(() => expect(api.me.saveMydashMail).toHaveBeenCalled())
    expect(api.me.saveMydashMail.mock.calls[0][0]).toEqual({ saved_views: [], version: 0 })
  })
})
