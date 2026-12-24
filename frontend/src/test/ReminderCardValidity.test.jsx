import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'

/**
 * Hatırlatma "hâlâ geçerli mi?" sorusu (2026-12-11): yıllık / tarihsiz hatırlatmada 365 gün sonra kart sorar.
 *  - ReminderCard: blok yalnız `validity_due` ∧ tamamlanmamış ∧ düzenlenebilir iken; "Hâlâ geçerli" → onValidity(item,'keep'),
 *    "Kaldır" → onValidity(item,'remove'); işlem sürerken iki düğme de kapalı.
 *  - RemindersPage: "keep" onaysız gider ve kart yerinde kalır; "remove" ÖNCE onay ister — vazgeçilirse istek GİTMEZ, onaylanırsa
 *    `validity(id,'remove')` gider ve kart listeden düşer.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
const { confirmMock } = vi.hoisted(() => ({ confirmMock: vi.fn() }))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: withApiFallback({
    reminders: {
      list: vi.fn(), get: vi.fn(), create: vi.fn(), update: vi.fn(), remove: vi.fn(), complete: vi.fn(), reopen: vi.fn(),
      validity: vi.fn(), toggleSubtask: vi.fn(), teamMembers: vi.fn(), createList: vi.fn(), updateList: vi.fn(),
      deleteList: vi.fn(), uploadImage: vi.fn(), deleteImage: vi.fn(), imageUrl: (id) => `/api/reminders/images/${id}`,
    },
  }),
}))
vi.mock('../components/ui/Dialog.jsx', () => ({
  useDialog: () => ({ showConfirm: confirmMock }),
  DialogProvider: ({ children }) => children,
}))

import { api } from '../api/client'
import ReminderCard from '../components/reminders/ReminderCard.jsx'
import RemindersPage from '../components/reminders/RemindersPage.jsx'

const NOW = '2026-12-11T07:30:00Z'
const NOW_MS = Date.parse(NOW)
const row = (id, extra = {}) => ({
  id, owner_type: 'USER', team_id: null, team_name: null, list_id: null, title: `Hatırlatma ${id}`, notes: '', url: null,
  flagged: false, priority: 'NONE', tags: [], due_date: null, due_time: null, due_at: null, repeat_unit: 'NONE',
  repeat_every: null, lead_days: [], notify_mail: true, notify_push: true, responsible_user_id: null, responsible_name: null,
  responsible_state: null, status: 'ACTIVE', state: 'undated', done_at: null, done_by_name: null, done_note: null,
  validity_due: false, subtasks_total: 0, subtasks_done: 0, image_count: 0, created_at: '2025-12-01T08:00:00',
  created_by_name: 'Ayşe Yılmaz', updated_at: '2025-12-01T08:00:00', updated_by_name: 'Ayşe Yılmaz', version: 3,
  can_edit: true, ...extra,
})
const okList = (items) => ({
  success: true,
  data: {
    items, lists: [], teams: [], can_personal: true, server_now: NOW, truncated: false,
    settings: { enabled: true, send_time: '09:00' },
    limits: { max_title: 200, max_notes: 4000, max_url: 2000, max_tags: 20, max_tag_len: 50, max_subtasks: 50,
      max_subtask_title: 200, max_lead_values: 6, max_lead_days: 3650, max_images: 8, max_image_bytes: 5242880,
      max_lists: 50, max_list_name: 80, max_every_months: 120, max_every_years: 50,
      colors: ['blue', 'green', 'amber', 'red', 'violet', 'teal', 'pink', 'slate'] },
  },
})
const block = (root = document) => root.querySelector('[data-slot="rm-card-validity"]')
const keepBtn = (root = document) => root.querySelector('[data-slot="rm-card-validity-keep"]')
const removeBtn = (root = document) => root.querySelector('[data-slot="rm-card-validity-remove"]')
const cardOf = (id) => document.querySelector(`[data-slot="rm-card"][data-reminder-id="${id}"]`)

function renderCard(item, props = {}) {
  const handlers = { onOpen: vi.fn(), onComplete: vi.fn(), onReopen: vi.fn(), onValidity: vi.fn(), onDelete: vi.fn(), onIcs: vi.fn() }
  const view = render(<ReminderCard item={item} nowMs={NOW_MS} {...handlers} {...props} />)
  return { ...view, handlers }
}

describe('ReminderCard — geçerlilik sorusu', () => {
  it('validity_due iken soru ve iki düğme; her düğme kendi eylemiyle çağrılır', () => {
    const item = row(7, { validity_due: true, title: 'Yazılım lisansı (yıllık)' })
    const { handlers } = renderCard(item)
    expect(block()).toBeTruthy()
    expect(block().textContent).toContain('Is this reminder still valid?')
    expect(keepBtn().textContent).toContain('Still valid')
    expect(removeBtn().textContent).toContain('Remove')

    fireEvent.click(keepBtn())
    expect(handlers.onValidity).toHaveBeenLastCalledWith(item, 'keep')
    fireEvent.click(removeBtn())
    expect(handlers.onValidity).toHaveBeenLastCalledWith(item, 'remove')
    expect(handlers.onValidity).toHaveBeenCalledTimes(2)
    // Düğmeler kartı açan geniş düğmenin ÜSTÜNDE: kart açılmaz.
    expect(handlers.onOpen).not.toHaveBeenCalled()
  })

  it('işlem sürerken iki düğme de kapalı', () => {
    renderCard(row(7, { validity_due: true }), { busy: true })
    expect(keepBtn().disabled).toBe(true)
    expect(removeBtn().disabled).toBe(true)
  })

  it.each([
    ['soru zamanı gelmemiş', { validity_due: false }],
    ['tamamlanmış', { validity_due: true, status: 'DONE', state: 'done', done_at: '2026-12-02T09:00:00' }],
    ['düzenleme yetkisi yok', { validity_due: true, can_edit: false }],
  ])('%s → soru gösterilmez', (_label, extra) => {
    renderCard(row(8, extra))
    expect(block()).toBeNull()
  })
})

describe('RemindersPage — geçerlilik akışı', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    confirmMock.mockReset()
    window.history.replaceState(null, '', '/?tab=reminders')
    api.reminders.list.mockResolvedValue(okList([row(1, { validity_due: true, title: 'Alan adı sözleşmesi' }), row(2)]))
  })
  afterEach(() => { window.history.replaceState(null, '', '/') })

  it('"Hâlâ geçerli" onay sormadan gider, kart kalır', async () => {
    api.reminders.validity.mockResolvedValue({ success: true, data: { reminder: row(1, { validity_due: false, title: 'Alan adı sözleşmesi' }) } })
    render(<RemindersPage />)
    await waitFor(() => expect(cardOf(1)).toBeTruthy())
    // Sessiz yenileme asılı kalır: soru sunucu yanıtındaki satırla (upsert) kalkmalı, yeniden okumayla değil.
    api.reminders.list.mockReturnValue(new Promise(() => {}))
    fireEvent.click(keepBtn(cardOf(1)))
    await waitFor(() => expect(api.reminders.validity).toHaveBeenCalledWith(1, 'keep'))
    expect(confirmMock).not.toHaveBeenCalled()
    await waitFor(() => expect(block(cardOf(1))).toBeNull())
    expect(cardOf(1)).toBeTruthy()
    expect(await screen.findByText('Reminder kept as valid')).toBeTruthy()
  })

  it('"Kaldır" önce onay ister; vazgeçilirse istek gitmez', async () => {
    confirmMock.mockResolvedValue(false)
    render(<RemindersPage />)
    await waitFor(() => expect(cardOf(1)).toBeTruthy())
    fireEvent.click(removeBtn(cardOf(1)))
    await waitFor(() => expect(confirmMock).toHaveBeenCalledTimes(1))
    expect(confirmMock.mock.calls[0][0].message).toContain('Alan adı sözleşmesi')
    expect(confirmMock.mock.calls[0][0].variant).toBe('danger')
    expect(api.reminders.validity).not.toHaveBeenCalled()
    expect(cardOf(1)).toBeTruthy()
  })

  it('"Kaldır" onaylanırsa validity(id, remove) gider ve kart listeden düşer', async () => {
    confirmMock.mockResolvedValue(true)
    api.reminders.validity.mockResolvedValue({ success: true, data: { removed: true } })
    render(<RemindersPage />)
    await waitFor(() => expect(cardOf(1)).toBeTruthy())
    // Sessiz yenileme asılı kalır: kart, sayfanın kendi listesinden (dropRow) düşmeli.
    api.reminders.list.mockReturnValue(new Promise(() => {}))
    fireEvent.click(removeBtn(cardOf(1)))
    await waitFor(() => expect(api.reminders.validity).toHaveBeenCalledWith(1, 'remove'))
    await waitFor(() => expect(cardOf(1)).toBeNull())
    expect(cardOf(2)).toBeTruthy()
    expect(await screen.findByText('Reminder deleted')).toBeTruthy()
  })

  it('başarısız istek kartı ve soruyu yerinde bırakır', async () => {
    api.reminders.validity.mockResolvedValue({ success: false, status: 500, error: 'Sunucu hatası' })
    render(<RemindersPage />)
    await waitFor(() => expect(cardOf(1)).toBeTruthy())
    fireEvent.click(keepBtn(cardOf(1)))
    await waitFor(() => expect(api.reminders.validity).toHaveBeenCalledWith(1, 'keep'))
    await waitFor(() => expect(keepBtn(cardOf(1)).disabled).toBe(false))
    expect(block(cardOf(1))).toBeTruthy()
    expect(screen.queryByText('Reminder kept as valid')).toBeNull()
  })
})
