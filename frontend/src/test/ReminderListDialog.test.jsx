import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'

/**
 * Liste düzenleme penceresi (ListDialog) — 2026-12-17: 409 `CONCURRENT_MODIFICATION` sonrası liste yeniden okunur ve yeni
 * sürüm taban olur (yazılan ad korunur); sonraki "Kaydet" eski sürümle yeniden 409 almaz. Liste silinmişse pencere kapanır.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: withApiFallback({
    reminders: { list: vi.fn(), createList: vi.fn(), updateList: vi.fn(), deleteList: vi.fn() },
  }),
}))

import { api } from '../api/client'
import ListDialog from '../components/reminders/ListDialog.jsx'

const LIST = { id: 7, owner_type: 'TEAM', team_id: 41, team_name: 'Dijital Kanallar', name: 'Sözleşmeler', color: 'blue', version: 2, can_edit: true }
const DATA = { lists: [LIST], teams: [{ id: 41, name: 'Dijital Kanallar', can_write: true }], can_personal: true, limits: {} }
const name = () => document.querySelector('[data-slot="rm-list-name"]')
const save = () => document.querySelector('[data-slot="rm-list-save"]')

function open() {
  const h = { onClose: vi.fn(), onSaved: vi.fn(), onDeleted: vi.fn() }
  render(<ListDialog open list={LIST} data={DATA} {...h} />)
  return h
}

beforeEach(() => {
  vi.clearAllMocks()
  for (const f of [api.reminders.list, api.reminders.updateList]) f.mockReset()
})

describe('ListDialog — 409 sonrası sürüm tazelenir', () => {
  it('yeniden okunan sürümle kaydedilir, yazılan ad korunur', async () => {
    api.reminders.updateList
      .mockResolvedValueOnce({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION' })
      .mockResolvedValueOnce({ success: true, data: { ...LIST, name: 'Lisanslar', color: 'teal', version: 4 } })
    api.reminders.list.mockResolvedValue({ success: true, data: { lists: [{ ...LIST, color: 'teal', version: 3 }], items: [] } })
    const h = open()
    await waitFor(() => expect(name()?.value).toBe('Sözleşmeler'))
    fireEvent.change(name(), { target: { value: 'Lisanslar' } })
    fireEvent.click(save())
    await waitFor(() => expect(document.querySelector('[data-slot="rm-list-banner"]')?.textContent).toMatch(/latest version was loaded/))
    expect(api.reminders.updateList.mock.calls[0]).toEqual([7, { version: 2, name: 'Lisanslar' }])
    expect(name().value).toBe('Lisanslar')
    expect(h.onSaved).toHaveBeenCalledWith(null)
    fireEvent.click(save())
    await waitFor(() => expect(api.reminders.updateList).toHaveBeenCalledTimes(2))
    // Yeni taban: sürüm 3 ve başkasının seçtiği renk (teal) — kullanıcı rengi değiştirmediği için teal'i aldı, gönderilmez
    expect(api.reminders.updateList.mock.calls[1]).toEqual([7, { version: 3, name: 'Lisanslar' }])
    await waitFor(() => expect(h.onClose).toHaveBeenCalled())
  })

  it('liste bu arada silinmişse pencere kapanır', async () => {
    api.reminders.updateList.mockResolvedValue({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION' })
    api.reminders.list.mockResolvedValue({ success: true, data: { lists: [], items: [] } })
    const h = open()
    await waitFor(() => expect(name()?.value).toBe('Sözleşmeler'))
    fireEvent.change(name(), { target: { value: 'Lisanslar' } })
    fireEvent.click(save())
    await waitFor(() => expect(h.onClose).toHaveBeenCalled())
    expect(await screen.findByText(/list was deleted meanwhile/)).toBeTruthy()
  })

  it('yeniden okuma başarısızsa eski çakışma metni kalır', async () => {
    api.reminders.updateList.mockResolvedValue({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION' })
    api.reminders.list.mockResolvedValue({ success: false, status: 500 })
    open()
    await waitFor(() => expect(name()?.value).toBe('Sözleşmeler'))
    fireEvent.change(name(), { target: { value: 'Lisanslar' } })
    fireEvent.click(save())
    await waitFor(() => expect(document.querySelector('[data-slot="rm-list-banner"]')).toBeTruthy())
    expect(name().value).toBe('Lisanslar')
  })
})

describe('ListDialog — sonucu bilinmeyen silme listeleri gerçekten yeniden okur', () => {
  beforeEach(() => { api.reminders.deleteList.mockReset() })
  /** Onay penceresi (Dialog.jsx onayı role="dialog" verir — kabuk da dialog; içerik dilimiyle bulunur). */
  const confirmBox = () => waitFor(() => {
    const el = document.querySelector('[data-slot="alert-dialog-content"]')
    expect(el).toBeTruthy()
    return el
  })
  const confirmDelete = async () => {
    fireEvent.click(document.querySelector('[data-slot="rm-list-delete"]'))
    fireEvent.click(within(await confirmBox()).getByRole('button', { name: 'Delete list' }))
  }

  it('liste hâlâ varsa: sayfa yenilenir, "liste yenilendi" bandı, pencere açık', async () => {
    api.reminders.deleteList.mockResolvedValue({ success: false, status: 0, code: 'NETWORK_ERROR' })
    api.reminders.list.mockResolvedValue({ success: true, data: { lists: [LIST], items: [] } })
    const h = open()
    await waitFor(() => expect(name()?.value).toBe('Sözleşmeler'))
    await confirmDelete()
    await waitFor(() => expect(document.querySelector('[data-slot="rm-list-banner"]')?.textContent).toMatch(/list was reloaded/))
    expect(api.reminders.list).toHaveBeenCalledTimes(1)
    expect(h.onSaved).toHaveBeenCalledWith(null)
    expect(h.onDeleted).not.toHaveBeenCalled()
    expect(h.onClose).not.toHaveBeenCalled()
  })

  it('liste artık yoksa silinmiş sayılır: pencere kapanır', async () => {
    api.reminders.deleteList.mockResolvedValue({ success: false, status: 504, code: 'GATEWAY_TIMEOUT' })
    api.reminders.list.mockResolvedValue({ success: true, data: { lists: [], items: [] } })
    const h = open()
    await waitFor(() => expect(name()?.value).toBe('Sözleşmeler'))
    await confirmDelete()
    await waitFor(() => expect(h.onDeleted).toHaveBeenCalledWith(7))
    expect(h.onClose).toHaveBeenCalled()
  })

  it('listeler de okunamazsa "yenilendi" denmez', async () => {
    api.reminders.deleteList.mockResolvedValue({ success: false, status: 0, code: 'NETWORK_ERROR' })
    api.reminders.list.mockResolvedValue({ success: false, status: 0, code: 'NETWORK_ERROR' })
    open()
    await waitFor(() => expect(name()?.value).toBe('Sözleşmeler'))
    await confirmDelete()
    await waitFor(() => expect(document.querySelector('[data-slot="rm-list-banner"]')?.textContent).toMatch(/could not be read again/))
    expect(document.querySelector('[data-slot="rm-list-banner"]').textContent).not.toMatch(/list was reloaded/)
  })
})
