import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'

/**
 * Hatırlatma ekle / düzenle penceresi (ReminderDialog, 2026-12-11). Pinlenenler:
 *  - yeni kayıtta boş başlık istemcide reddedilir (alanın altında, istek yok); dolu başlık `create` ile gider;
 *  - düzenlemede yalnız DEĞİŞEN alanlar + `version` gider; değişiklik yoksa istek yok;
 *  - 409 çakışma bandı (kim değiştirdi) + "Kaydet" kilitlenir; sunucu alan hatası alanın altına yazılır;
 *  - `can_edit: false` salt okunur (kaydet / sil yok); 404 "kayıt yok" durumu.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: withApiFallback({
    reminders: {
      list: vi.fn(), get: vi.fn(), create: vi.fn(), update: vi.fn(), remove: vi.fn(), teamMembers: vi.fn(),
      uploadImage: vi.fn(), deleteImage: vi.fn(), imageUrl: (id) => `/api/reminders/images/${id}`,
    },
  }),
}))

import { api } from '../api/client'
import ReminderDialog from '../components/reminders/ReminderDialog.jsx'

const DATA = {
  items: [], lists: [], teams: [{ id: 41, name: 'Dijital Kanallar Uygulama Destek Ekibi', can_write: true }],
  can_personal: true, server_now: '2026-12-11T07:30:00Z', settings: { enabled: true, send_time: '09:00' }, limits: {},
}
const DETAIL = {
  id: 7, owner_type: 'TEAM', team_id: 41, team_name: 'Dijital Kanallar Uygulama Destek Ekibi', list_id: null,
  title: 'SSL sözleşmesi yenile', notes: 'Satın alma ile görüş', url: null, flagged: false, priority: 'NONE', tags: [],
  due_date: '2026-12-20', due_time: null, due_at: '2026-12-20T06:00:00', repeat_unit: 'NONE', repeat_every: null,
  lead_days: [30, 7], notify_mail: true, notify_push: true, responsible_user_id: null, responsible_name: null,
  responsible_state: null, status: 'ACTIVE', state: 'upcoming', validity_due: false, subtasks_total: 0, subtasks_done: 0,
  image_count: 0, subtasks: [], images: [], completions: [], created_at: '2026-12-01T08:00:00', created_by_name: 'Ayşe Yılmaz',
  updated_at: '2026-12-01T08:00:00', updated_by_name: 'Ayşe Yılmaz', version: 5, can_edit: true,
}
const title = () => document.querySelector('[data-slot="rm-f-title"]')
const save = () => document.querySelector('[data-slot="rm-dlg-save"]')
/** Onay penceresi (Dialog.jsx onayı role="dialog" verir — kabuk da dialog; içerik dilimiyle bulunur). */
const confirmBox = () => waitFor(() => {
  const el = document.querySelector('[data-slot="alert-dialog-content"]')
  expect(el).toBeTruthy()
  return el
})

function open(props = {}) {
  const handlers = { onClose: vi.fn(), onSaved: vi.fn(), onDeleted: vi.fn(), onChanged: vi.fn() }
  render(<ReminderDialog open data={DATA} {...handlers} {...props} />)
  return handlers
}

beforeEach(() => {
  vi.clearAllMocks()
  api.reminders.teamMembers.mockResolvedValue({ success: true, data: [] })
})

describe('ReminderDialog — yeni kayıt', () => {
  it('boş başlık istemcide reddedilir, istek gitmez', async () => {
    open({ initial: {} })
    await waitFor(() => expect(title()).toBeTruthy())
    fireEvent.click(save())
    await waitFor(() => expect(title().getAttribute('aria-invalid')).toBe('true'))
    expect(api.reminders.create).not.toHaveBeenCalled()
  })

  it('dolu başlık create ile gider', async () => {
    api.reminders.create.mockResolvedValue({ success: true, data: { ...DETAIL, id: 9, owner_type: 'USER' } })
    const h = open({ initial: {} })
    await waitFor(() => expect(title()).toBeTruthy())
    fireEvent.change(title(), { target: { value: '  Kira ödemesi  ' } })
    fireEvent.click(save())
    await waitFor(() => expect(api.reminders.create).toHaveBeenCalledTimes(1))
    const body = api.reminders.create.mock.calls[0][0]
    expect(body.title).toBe('Kira ödemesi')
    expect(body.owner_type).toBe('USER')
    await waitFor(() => expect(h.onClose).toHaveBeenCalled())
    expect(h.onSaved).toHaveBeenCalled()
  })
})

describe('ReminderDialog — düzenleme', () => {
  it('yalnız değişen alan + version gider', async () => {
    api.reminders.get.mockResolvedValue({ success: true, data: DETAIL })
    api.reminders.update.mockResolvedValue({ success: true, data: { ...DETAIL, title: 'SSL yenile', version: 6 } })
    const h = open({ reminderId: 7 })
    await waitFor(() => expect(title()?.value).toBe('SSL sözleşmesi yenile'))
    fireEvent.change(title(), { target: { value: 'SSL yenile' } })
    fireEvent.click(save())
    await waitFor(() => expect(api.reminders.update).toHaveBeenCalledWith(7, { title: 'SSL yenile', version: 5 }))
    await waitFor(() => expect(h.onClose).toHaveBeenCalled())
  })

  it('değişiklik yoksa istek gitmez', async () => {
    api.reminders.get.mockResolvedValue({ success: true, data: DETAIL })
    const h = open({ reminderId: 7 })
    await waitFor(() => expect(title()?.value).toBe('SSL sözleşmesi yenile'))
    fireEvent.click(save())
    await waitFor(() => expect(h.onClose).toHaveBeenCalled())
    expect(api.reminders.update).not.toHaveBeenCalled()
  })

  it('409 çakışma bandı kimin değiştirdiğini söyler, kaydet kilitlenir', async () => {
    api.reminders.get.mockResolvedValue({ success: true, data: DETAIL })
    api.reminders.update.mockResolvedValue({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION',
      updated_by_name: 'Mehmet Demir', current_version: 6 })
    const h = open({ reminderId: 7 })
    await waitFor(() => expect(title()?.value).toBe('SSL sözleşmesi yenile'))
    fireEvent.change(title(), { target: { value: 'SSL yenile' } })
    fireEvent.click(save())
    await waitFor(() => expect(document.querySelector('[data-slot="rm-dlg-conflict"]')).toBeTruthy())
    expect(document.querySelector('[data-slot="rm-dlg-conflict"]').textContent).toContain('Mehmet Demir')
    expect(save().disabled).toBe(true)
    expect(h.onClose).not.toHaveBeenCalled()
  })

  it('sunucu alan hatası alanın altına yazılır', async () => {
    api.reminders.get.mockResolvedValue({ success: true, data: DETAIL })
    api.reminders.update.mockResolvedValue({ success: false, status: 400, code: 'VALIDATION_FAILED', field: 'title',
      fields: { title: 'Başlık en çok 200 karakter olabilir — kısaltıp yeniden kaydedin.' },
      error: 'Başlık en çok 200 karakter olabilir — kısaltıp yeniden kaydedin.' })
    open({ reminderId: 7 })
    await waitFor(() => expect(title()?.value).toBe('SSL sözleşmesi yenile'))
    fireEvent.change(title(), { target: { value: 'Yeni başlık' } })
    fireEvent.click(save())
    await waitFor(() => expect(screen.getByText(/en çok 200 karakter/)).toBeTruthy())
    expect(title().getAttribute('aria-invalid')).toBe('true')
  })

  it('can_edit false → salt okunur, kaydet / sil yok', async () => {
    api.reminders.get.mockResolvedValue({ success: true, data: { ...DETAIL, can_edit: false } })
    open({ reminderId: 7 })
    await waitFor(() => expect(document.querySelector('[data-slot="rm-dlg-readonly"]')).toBeTruthy())
    expect(save()).toBeNull()
    expect(document.querySelector('[data-slot="rm-dlg-delete"]')).toBeNull()
  })

  it('okuma hatası yeniden dene sunar', async () => {
    api.reminders.get.mockResolvedValueOnce({ success: false, status: 500 }).mockResolvedValueOnce({ success: true, data: DETAIL })
    open({ reminderId: 7 })
    await waitFor(() => expect(document.querySelector('[data-slot="rm-dlg-retry"]')).toBeTruthy())
    fireEvent.click(document.querySelector('[data-slot="rm-dlg-retry"]'))
    await waitFor(() => expect(title()?.value).toBe('SSL sözleşmesi yenile'))
  })
})

describe('ReminderDialog — 2026-12-17 düzeltmeleri', () => {
  beforeEach(() => {
    for (const f of [api.reminders.get, api.reminders.update, api.reminders.create]) f.mockReset()
  })
  const repeatSel = () => document.querySelector('[data-slot="rm-f-repeat"]')
  const notes = () => document.querySelector('[data-slot="rm-f-notes"]')

  it('409 → "Son hâli yükle": yazılan başlık korunur, başkasının notu gelir, kayıt yeni sürümle gider', async () => {
    api.reminders.get.mockResolvedValueOnce({ success: true, data: DETAIL })
      .mockResolvedValueOnce({ success: true, data: { ...DETAIL, notes: 'Mehmet ekledi', version: 6, updated_by_name: 'Mehmet Demir' } })
    api.reminders.update
      .mockResolvedValueOnce({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION', updated_by_name: 'Mehmet Demir', current_version: 6 })
      .mockResolvedValueOnce({ success: true, data: { ...DETAIL, title: 'SSL yenile', notes: 'Mehmet ekledi', version: 7 } })
    const h = open({ reminderId: 7 })
    await waitFor(() => expect(title()?.value).toBe('SSL sözleşmesi yenile'))
    fireEvent.change(title(), { target: { value: 'SSL yenile' } })
    fireEvent.click(save())
    await waitFor(() => expect(document.querySelector('[data-slot="rm-dlg-conflict"]')).toBeTruthy())
    fireEvent.click(document.querySelector('[data-slot="rm-dlg-reload"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="rm-dlg-conflict"]')).toBeNull())
    expect(title().value).toBe('SSL yenile')
    expect(notes().value).toBe('Mehmet ekledi')
    expect(document.querySelector('[data-slot="rm-dlg-banner"]').textContent).toContain('changed fields: 1')
    expect(save().disabled).toBe(false)
    fireEvent.click(save())
    await waitFor(() => expect(api.reminders.update).toHaveBeenCalledTimes(2))
    expect(api.reminders.update.mock.calls[1]).toEqual([7, { title: 'SSL yenile', version: 6 }])
    await waitFor(() => expect(h.onClose).toHaveBeenCalled())
  })

  it('409 sonrası okuma başarısız → form olduğu gibi kalır, bant söyler', async () => {
    api.reminders.get.mockResolvedValueOnce({ success: true, data: DETAIL }).mockResolvedValueOnce({ success: false, status: 500 })
    api.reminders.update.mockResolvedValue({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION' })
    open({ reminderId: 7 })
    await waitFor(() => expect(title()?.value).toBe('SSL sözleşmesi yenile'))
    fireEvent.change(title(), { target: { value: 'SSL yenile' } })
    fireEvent.click(save())
    await waitFor(() => expect(document.querySelector('[data-slot="rm-dlg-conflict"]')).toBeTruthy())
    fireEvent.click(document.querySelector('[data-slot="rm-dlg-reload"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="rm-dlg-banner"]')?.textContent).toMatch(/couldn't be read/))
    expect(title().value).toBe('SSL yenile')
  })

  it('sonucu bilinmeyen yeni kayıt: pencere kapanır, liste yenilenir, "listeyi kontrol edin" uyarısı', async () => {
    api.reminders.create.mockResolvedValue({ success: false, status: 0, code: 'NETWORK_ERROR' })
    const h = open({ initial: {} })
    await waitFor(() => expect(title()).toBeTruthy())
    fireEvent.change(title(), { target: { value: 'Kira ödemesi' } })
    fireEvent.click(save())
    await waitFor(() => expect(h.onClose).toHaveBeenCalled())
    expect(h.onSaved).toHaveBeenCalledWith(null)
    expect(api.reminders.create).toHaveBeenCalledTimes(1)
    expect(await screen.findByText(/check the list before creating it again/)).toBeTruthy()
  })

  it('tekrarlayan hatırlatmanın tarihi temizlenince yineleme "yok" olur ve kayıt gider', async () => {
    api.reminders.get.mockResolvedValue({ success: true, data: { ...DETAIL, repeat_unit: 'YEAR', repeat_every: 1 } })
    api.reminders.update.mockResolvedValue({ success: true, data: { ...DETAIL, due_date: null, due_at: null, version: 6 } })
    const h = open({ reminderId: 7 })
    await waitFor(() => expect(repeatSel()?.value).toBe('YEAR'))
    fireEvent.click(document.querySelector('[data-slot="smart-datetime-clear"]'))
    await waitFor(() => expect(repeatSel().value).toBe('NONE'))
    fireEvent.click(save())
    await waitFor(() => expect(api.reminders.update).toHaveBeenCalledTimes(1))
    expect(api.reminders.update.mock.calls[0][1]).toMatchObject({ due_at: null, repeat_unit: 'NONE', version: 5 })
    await waitFor(() => expect(h.onClose).toHaveBeenCalled())
  })

  it('sonucu bilinmeyen DÜZENLEME: pencere açık kalır, yazılanlar korunur, "yeniden kaydetmek güvenli" bandı', async () => {
    api.reminders.get.mockResolvedValue({ success: true, data: DETAIL })
    api.reminders.update
      .mockResolvedValueOnce({ success: false, status: 504, code: 'GATEWAY_TIMEOUT' })
      .mockResolvedValueOnce({ success: true, data: { ...DETAIL, title: 'SSL yenile', version: 6 } })
    const h = open({ reminderId: 7 })
    await waitFor(() => expect(title()?.value).toBe('SSL sözleşmesi yenile'))
    fireEvent.change(title(), { target: { value: 'SSL yenile' } })
    fireEvent.click(save())
    await waitFor(() => expect(document.querySelector('[data-slot="rm-dlg-banner"]')?.textContent).toMatch(/saving again is safe/))
    expect(h.onClose).not.toHaveBeenCalled()
    expect(h.onSaved).toHaveBeenCalledWith(null)   // liste arkada yenilenir
    expect(title().value).toBe('SSL yenile')
    expect(save().disabled).toBe(false)
    fireEvent.click(save())
    await waitFor(() => expect(api.reminders.update).toHaveBeenCalledTimes(2))
    expect(api.reminders.update.mock.calls[1]).toEqual([7, { title: 'SSL yenile', version: 5 }])
    await waitFor(() => expect(h.onClose).toHaveBeenCalled())
  })

  it('503 LOCK_CONFLICT: pencere açık, yazılanlar korunur, "birkaç saniye sonra" bandı (düzenleme ve yeni kayıt)', async () => {
    api.reminders.get.mockResolvedValue({ success: true, data: DETAIL })
    api.reminders.update.mockResolvedValue({ success: false, status: 503, code: 'LOCK_CONFLICT', retryAfter: 2 })
    const h = open({ reminderId: 7 })
    await waitFor(() => expect(title()?.value).toBe('SSL sözleşmesi yenile'))
    fireEvent.change(title(), { target: { value: 'SSL yenile' } })
    fireEvent.click(save())
    await waitFor(() => expect(document.querySelector('[data-slot="rm-dlg-banner"]')?.textContent).toMatch(/in a few seconds/))
    expect(document.querySelector('[data-slot="rm-dlg-banner"] [data-slot="alert"]').getAttribute('data-tone')).toBe('warning')
    expect(h.onClose).not.toHaveBeenCalled()
    expect(title().value).toBe('SSL yenile')
  })

  it('409 → "Son hâli yükle": okuma sürerken yazılan da korunur (değişiklikler yanıt anında alınır)', async () => {
    let resolveGet
    api.reminders.get.mockResolvedValueOnce({ success: true, data: DETAIL })
      .mockImplementationOnce(() => new Promise((r) => { resolveGet = r }))
    api.reminders.update.mockResolvedValue({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION', updated_by_name: 'Mehmet Demir' })
    open({ reminderId: 7 })
    await waitFor(() => expect(title()?.value).toBe('SSL sözleşmesi yenile'))
    fireEvent.change(title(), { target: { value: 'SSL yenile' } })
    fireEvent.click(save())
    await waitFor(() => expect(document.querySelector('[data-slot="rm-dlg-conflict"]')).toBeTruthy())
    fireEvent.click(document.querySelector('[data-slot="rm-dlg-reload"]'))
    await waitFor(() => expect(resolveGet).toBeTypeOf('function'))
    // Okuma sürerken kullanıcı notu da değiştiriyor
    fireEvent.change(notes(), { target: { value: 'Okuma sürerken yazdım' } })
    resolveGet({ success: true, data: { ...DETAIL, notes: 'Mehmet ekledi', priority: 'HIGH', version: 6 } })
    await waitFor(() => expect(document.querySelector('[data-slot="rm-dlg-conflict"]')).toBeNull())
    expect(title().value).toBe('SSL yenile')
    expect(notes().value).toBe('Okuma sürerken yazdım')
    expect(document.querySelector('[data-slot="rm-dlg-banner"]').textContent).toContain('changed fields: 2')
  })

  it('tarih temizlenince yineleme tutulur, not söyler; tarih yeniden seçilince geri gelir', async () => {
    api.reminders.get.mockResolvedValue({ success: true, data: { ...DETAIL, repeat_unit: 'YEAR', repeat_every: 2 } })
    api.reminders.update.mockResolvedValue({ success: true, data: { ...DETAIL, version: 6 } })
    open({ reminderId: 7 })
    await waitFor(() => expect(repeatSel()?.value).toBe('YEAR'))
    fireEvent.click(document.querySelector('[data-slot="smart-datetime-clear"]'))
    await waitFor(() => expect(repeatSel().value).toBe('NONE'))
    expect(screen.getByText(/The repeat \(Yearly\) is kept and comes back when you choose a date/)).toBeTruthy()
    const input = document.querySelector('[data-sdt="input"]')
    fireEvent.focus(input)
    fireEvent.change(input, { target: { value: '25.12.2026 10:00' } })
    fireEvent.blur(input)
    await waitFor(() => expect(repeatSel().value).toBe('YEAR'))
    expect(document.querySelector('[data-slot="rm-f-every"]').value).toBe('2')
    expect(screen.queryByText(/is kept and comes back/)).toBeNull()
    fireEvent.click(save())
    await waitFor(() => expect(api.reminders.update).toHaveBeenCalledTimes(1))
    const body = api.reminders.update.mock.calls[0][1]
    expect(body.repeat_unit).toBeUndefined()   // yineleme tabanla aynı → gönderilmez
    expect(body.repeat_every).toBeUndefined()
    expect(body).toMatchObject({ due_date: '2026-12-25', version: 5 })   // saatsiz (tüm gün) hatırlatma
  })

  it('sonucu bilinmeyen silme: kayıt yeniden okunur — hâlâ varsa liste yenilenir ve bant söyler; yoksa silindi sayılır', async () => {
    api.reminders.get.mockResolvedValueOnce({ success: true, data: DETAIL }).mockResolvedValueOnce({ success: true, data: DETAIL })
    api.reminders.remove.mockResolvedValueOnce({ success: false, status: 0, code: 'NETWORK_ERROR' })
    const h = open({ reminderId: 7 })
    await waitFor(() => expect(title()?.value).toBe('SSL sözleşmesi yenile'))
    fireEvent.click(document.querySelector('[data-slot="rm-dlg-delete"]'))
    fireEvent.click(within(await confirmBox()).getByRole('button', { name: 'Delete for good' }))
    await waitFor(() => expect(document.querySelector('[data-slot="rm-dlg-banner"]')?.textContent).toMatch(/list was reloaded/))
    expect(api.reminders.get).toHaveBeenCalledTimes(2)
    expect(h.onSaved).toHaveBeenCalledWith(null)
    expect(h.onDeleted).not.toHaveBeenCalled()
    // İkinci deneme: yine yanıt yok, ama kayıt artık yok (404) → silinmiş sayılır
    api.reminders.get.mockResolvedValueOnce({ success: false, status: 404 })
    api.reminders.remove.mockResolvedValueOnce({ success: false, status: 504, code: 'GATEWAY_TIMEOUT' })
    fireEvent.click(document.querySelector('[data-slot="rm-dlg-delete"]'))
    fireEvent.click(within(await confirmBox()).getByRole('button', { name: 'Delete for good' }))
    await waitFor(() => expect(h.onDeleted).toHaveBeenCalledWith(7))
    expect(h.onClose).toHaveBeenCalled()
  })

  it('mevcut alt görevin done\'u yalnız tıklanınca gider; başlık değişikliği done taşımaz', async () => {
    const subs = [{ id: 11, title: 'Teklif al', done: false }, { id: 12, title: 'Onay', done: true }]
    api.reminders.get.mockResolvedValue({ success: true, data: { ...DETAIL, subtasks: subs, subtasks_total: 2, subtasks_done: 1 } })
    api.reminders.update.mockResolvedValue({ success: true, data: { ...DETAIL, version: 6 } })
    open({ reminderId: 7 })
    await waitFor(() => expect(document.querySelectorAll('[data-slot="rm-f-subtask"]')).toHaveLength(2))
    fireEvent.click(document.querySelectorAll('[data-slot="rm-f-subtask-check"]')[0])
    fireEvent.click(save())
    await waitFor(() => expect(api.reminders.update).toHaveBeenCalledTimes(1))
    expect(api.reminders.update.mock.calls[0][1]).toEqual({
      subtasks: [{ id: 11, title: 'Teklif al', done: true }, { id: 12, title: 'Onay' }], version: 5,
    })
  })
})

describe('ReminderDialog — "şimdi" İstanbul duvar saatidir (tarayıcının saat diliminden bağımsız)', () => {
  // 17.12.2026 22:30 UTC = İstanbul 18.12.2026 01:30 (New York 17.12 17:30, UTC 17.12 22:30, Tokyo 18.12 07:30)
  const NOW = new Date('2026-12-17T22:30:00Z')
  const ZONES = ['America/New_York', 'Asia/Tokyo', 'UTC', 'Europe/Istanbul']
  const input = () => document.querySelector('[data-sdt="input"]')

  async function inZone(tz, fn) {
    const prev = process.env.TZ
    process.env.TZ = tz
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(NOW)
    try { await fn() } finally {
      vi.useRealTimers()
      if (prev === undefined) delete process.env.TZ
      else process.env.TZ = prev
    }
  }

  it.each(ZONES)('"Yarın sabah" çipi İstanbul\'un yarını 09:00 olur (%s)', async (tz) => {
    await inZone(tz, async () => {
      api.reminders.create.mockResolvedValue({ success: true, data: { ...DETAIL, id: 9 } })
      open({ initial: {} })
      await waitFor(() => expect(title()).toBeTruthy())
      fireEvent.change(title(), { target: { value: 'Kira ödemesi' } })
      fireEvent.click(document.querySelector('[data-preset="tomorrowMorning"]'))
      await waitFor(() => expect(input().value).toBe('19.12.2026 09:00'))
      fireEvent.click(save())
      await waitFor(() => expect(api.reminders.create).toHaveBeenCalledTimes(1))
      expect(api.reminders.create.mock.calls[0][0]).toMatchObject({ due_at: '2026-12-19T06:00:00' })
    })
  })

  it.each(ZONES)('yazılan "today 14:30" İstanbul\'un bugünüdür (%s)', async (tz) => {
    await inZone(tz, async () => {
      api.reminders.create.mockResolvedValue({ success: true, data: { ...DETAIL, id: 9 } })
      open({ initial: {} })
      await waitFor(() => expect(title()).toBeTruthy())
      fireEvent.change(title(), { target: { value: 'Kira ödemesi' } })
      fireEvent.change(input(), { target: { value: 'today 14:30' } })
      fireEvent.blur(input())
      await waitFor(() => expect(input().value).toBe('18.12.2026 14:30'))
      fireEvent.click(save())
      await waitFor(() => expect(api.reminders.create).toHaveBeenCalledTimes(1))
      expect(api.reminders.create.mock.calls[0][0]).toMatchObject({ due_at: '2026-12-18T11:30:00' })
    })
  })
})
