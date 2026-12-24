import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'

/**
 * Hatırlatmalar sayfası (RemindersPage, 2026-12-11). Pinlenenler:
 *  - okuma durumları: yükleniyor → kartlar; eski sunucu (404 kodsuz / 405) "bu sürümde yok"; 403 yetki yok; okuma hatası
 *    "okunamadı + yeniden dene" (asla "hatırlatma yok"); sessiz yenileme hatası eski kartları KORUR;
 *  - sayım kartları (Bugün / Zamanlanmış / Tümü / Acil / Tamamlanmış) istemcide sayılır, tıklama süzer, etkin karta tıklama
 *    "Tümü"ne döner;
 *  - adres derin bağlantısı `rm_id` + `rm_act=complete` tamamlama penceresini açar (onay kullanıcıda), onay `version` gönderir;
 *  - kart üzerinden tamamlama notlu gider; yinelenen kayıtta "ileri alındı" iletisi.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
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

import { api } from '../api/client'
import RemindersPage from '../components/reminders/RemindersPage.jsx'

const NOW = '2026-12-11T07:30:00Z'
const LONG_TEAM = 'Dijital Kanallar Uygulama Destek Ekibi (Bireysel İnternet Bankacılığı — Canlı Ortam)'
const row = (id, extra = {}) => ({
  id, owner_type: 'TEAM', team_id: 41, team_name: LONG_TEAM, list_id: null, title: `Hatırlatma ${id}`, notes: '', url: null,
  flagged: false, priority: 'NONE', tags: [], due_date: null, due_time: null, due_at: null, repeat_unit: 'NONE',
  repeat_every: null, lead_days: [], notify_mail: true, notify_push: true, responsible_user_id: null, responsible_name: null,
  responsible_state: null, status: 'ACTIVE', state: 'undated', done_at: null, done_by_name: null, done_note: null,
  validity_due: false, subtasks_total: 0, subtasks_done: 0, image_count: 0, created_at: '2026-12-01T08:00:00',
  created_by_name: 'Ayşe Yılmaz', updated_at: '2026-12-01T08:00:00', updated_by_name: 'Ayşe Yılmaz', version: 3,
  can_edit: true, ...extra,
})
const ITEMS = [
  row(1, { title: 'SSL sözleşmesi yenile', due_date: '2026-12-08', due_at: '2026-12-08T06:00:00', state: 'overdue', flagged: true }),
  row(2, { title: 'Lisans kontrolü', due_date: '2026-12-11', due_at: '2026-12-11T06:00:00', state: 'due_today' }),
  row(3, { title: 'Yıllık denetim', due_date: '2026-12-20', due_at: '2026-12-20T06:00:00', state: 'due_soon',
    repeat_unit: 'YEAR', repeat_every: 1 }),
  row(4, { title: 'Kişisel not', owner_type: 'USER', team_id: null, team_name: null }),
  row(5, { title: 'Bitmiş iş', status: 'DONE', state: 'done', due_date: '2026-12-01', done_at: '2026-12-02T09:00:00',
    done_by_name: 'Mehmet Demir' }),
]
const okList = (items = ITEMS) => ({
  success: true,
  data: {
    items, lists: [], teams: [{ id: 41, name: LONG_TEAM, can_write: true }], can_personal: true, server_now: NOW,
    truncated: false, settings: { enabled: true, send_time: '09:00' },
    limits: { max_title: 200, max_notes: 4000, max_url: 2000, max_tags: 20, max_tag_len: 50, max_subtasks: 50,
      max_subtask_title: 200, max_lead_values: 6, max_lead_days: 3650, max_images: 8, max_image_bytes: 5242880,
      max_lists: 50, max_list_name: 80, max_every_months: 120, max_every_years: 50,
      colors: ['blue', 'green', 'amber', 'red', 'violet', 'teal', 'pink', 'slate'] },
  },
})
const page = () => document.querySelector('[data-slot="rm-page"]')
const tile = (key) => document.querySelector(`[data-slot="stat-item"][data-key="${key}"]`)
const cards = () => [...document.querySelectorAll('[data-slot="rm-card"]')]
const tileValue = (key) => tile(key)?.textContent || ''

beforeEach(() => {
  vi.clearAllMocks()
  for (const f of [api.reminders.get, api.reminders.complete]) f.mockReset()
  window.history.replaceState(null, '', '/?tab=reminders')
})
afterEach(() => { window.history.replaceState(null, '', '/') })

describe('RemindersPage — okuma durumları', () => {
  it('kartlar ve sayımlar istemcide hesaplanır', async () => {
    api.reminders.list.mockResolvedValue(okList())
    render(<RemindersPage />)
    await waitFor(() => expect(page().dataset.state).toBe('ok'))
    expect(tile('today')).toBeTruthy()
    // Bugün = geciken + bugün (2), Tümü = etkin (4), Acil = bayraklı (1), Tamamlanmış = 1
    expect(tileValue('today')).toContain('2')
    expect(tileValue('all')).toContain('4')
    expect(tileValue('flagged')).toContain('1')
    expect(tileValue('done')).toContain('1')
  })

  it('eski sunucu "bu sürümde yok" der (405)', async () => {
    api.reminders.list.mockResolvedValue({ success: false, status: 405 })
    render(<RemindersPage />)
    await waitFor(() => expect(page().dataset.state).toBe('unsupported'))
    expect(cards()).toHaveLength(0)
  })

  it('403 yetki yok', async () => {
    api.reminders.list.mockResolvedValue({ success: false, status: 403, code: 'ACCESS_DENIED' })
    render(<RemindersPage />)
    await waitFor(() => expect(page().dataset.state).toBe('forbidden'))
  })

  it('okuma hatası "okunamadı + yeniden dene", asla boş liste değil', async () => {
    api.reminders.list.mockResolvedValueOnce({ success: false, status: 500 }).mockResolvedValueOnce(okList())
    render(<RemindersPage />)
    await waitFor(() => expect(page().dataset.state).toBe('failed'))
    expect(document.querySelector('[data-slot="rm-grid"]')).toBeNull()
    fireEvent.click(document.querySelector('[data-slot="rm-retry"]'))
    await waitFor(() => expect(page().dataset.state).toBe('ok'))
    expect(api.reminders.list).toHaveBeenCalledTimes(2)
  })

  it('sessiz yenileme hatası eski kartları korur', async () => {
    api.reminders.list.mockResolvedValueOnce(okList()).mockResolvedValueOnce({ success: false, status: 500 })
    render(<RemindersPage />)
    await waitFor(() => expect(page().dataset.state).toBe('ok'))
    const before = cards().length
    fireEvent.click(document.querySelector('[data-slot="rm-refresh"]'))
    await waitFor(() => expect(api.reminders.list).toHaveBeenCalledTimes(2))
    await waitFor(() => expect(page().dataset.state).toBe('ok'))
    expect(cards().length).toBe(before)
  })
})

describe('RemindersPage — sayım kartı süzgeci', () => {
  it('Tamamlanmış kartı yalnız bitenleri gösterir, tekrar tıklama Tümü\'ne döner', async () => {
    api.reminders.list.mockResolvedValue(okList())
    render(<RemindersPage />)
    await waitFor(() => expect(page().dataset.state).toBe('ok'))
    fireEvent.click(tile('done'))
    await waitFor(() => expect(cards().map((c) => c.dataset.state)).toEqual(['done']))
    fireEvent.click(tile('done'))
    await waitFor(() => expect(cards().length).toBe(4))
    expect(cards().every((c) => c.dataset.state !== 'done')).toBe(true)
  })

  it('takım adı kesilmez (truncate yok)', async () => {
    api.reminders.list.mockResolvedValue(okList())
    render(<RemindersPage />)
    await waitFor(() => expect(page().dataset.state).toBe('ok'))
    const owners = [...document.querySelectorAll('[data-slot="rm-card-owner"]')]
    expect(owners.length).toBeGreaterThan(0)
    for (const o of owners) expect(o.className).not.toMatch(/\btruncate\b|line-clamp/)
  })
})

describe('RemindersPage — tamamlama', () => {
  it('derin bağlantı tamamlama penceresini açar, onay version gönderir', async () => {
    window.history.replaceState(null, '', '/?tab=reminders&rm_id=2&rm_act=complete')
    api.reminders.list.mockResolvedValue(okList())
    api.reminders.complete.mockResolvedValue({ success: true, data: { reminder: { ...ITEMS[1], status: 'DONE', state: 'done' },
      advanced: false, next_due_date: null } })
    render(<RemindersPage />)
    await waitFor(() => expect(document.querySelector('[data-slot="rm-complete-dialog"]')).toBeTruthy())
    expect(api.reminders.complete).not.toHaveBeenCalled()
    fireEvent.change(document.querySelector('[data-slot="rm-complete-note"]'), { target: { value: 'Yenilendi' } })
    fireEvent.click(document.querySelector('[data-slot="rm-complete-confirm"]'))
    await waitFor(() => expect(api.reminders.complete).toHaveBeenCalledWith(2, { note: 'Yenilendi', version: 3 }))
    await waitFor(() => expect(document.querySelector('[data-slot="rm-complete-dialog"]')).toBeNull())
  })

  it('karttaki "Tamamla" yinelenen kaydı ileri alır', async () => {
    const advanced = { ...ITEMS[2], due_date: '2027-12-20', due_at: '2027-12-20T06:00:00', state: 'upcoming', version: 4 }
    api.reminders.list.mockResolvedValueOnce(okList()).mockResolvedValue(okList(ITEMS.map((x) => (x.id === 3 ? advanced : x))))
    api.reminders.complete.mockResolvedValue({ success: true, data: { reminder: advanced, advanced: true, next_due_date: '2027-12-20' } })
    render(<RemindersPage />)
    await waitFor(() => expect(page().dataset.state).toBe('ok'))
    const card = cards().find((c) => c.textContent.includes('Yıllık denetim'))
    fireEvent.click(card.querySelector('[data-slot="rm-card-complete"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="rm-complete-dialog"]')).toBeTruthy())
    fireEvent.click(document.querySelector('[data-slot="rm-complete-confirm"]'))
    await waitFor(() => expect(api.reminders.complete).toHaveBeenCalledWith(3, { version: 3 }))
    await waitFor(() => {
      const c = cards().find((x) => x.textContent.includes('Yıllık denetim'))
      expect(c.dataset.state).toBe('upcoming')
    })
  })

  it('çakışma (409), aynı dönem açık: pencere taze sürümle kalır, yeniden onay yeni sürümü gönderir', async () => {
    api.reminders.list.mockResolvedValue(okList())
    api.reminders.get.mockResolvedValue({ success: true, data: { ...ITEMS[1], notes: 'Mehmet ekledi', version: 4 } })
    api.reminders.complete.mockResolvedValueOnce({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION',
      error: 'Kayıt siz açtıktan sonra değişti — yeniden yükleyin.' })
      .mockResolvedValueOnce({ success: true, data: { reminder: { ...ITEMS[1], status: 'DONE', state: 'done', version: 5 },
        advanced: false, next_due_date: null } })
    render(<RemindersPage />)
    await waitFor(() => expect(page().dataset.state).toBe('ok'))
    const card = cards().find((c) => c.textContent.includes('Lisans kontrolü'))
    fireEvent.click(card.querySelector('[data-slot="rm-card-complete"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="rm-complete-dialog"]')).toBeTruthy())
    fireEvent.click(document.querySelector('[data-slot="rm-complete-confirm"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="rm-complete-error"]')?.textContent).toMatch(/same period is still open/))
    expect(screen.getByRole('dialog')).toBeTruthy()
    fireEvent.click(document.querySelector('[data-slot="rm-complete-confirm"]'))
    await waitFor(() => expect(api.reminders.complete).toHaveBeenCalledTimes(2))
    expect(api.reminders.complete.mock.calls[1]).toEqual([2, { version: 4 }])
  })

  it('çakışma (409), dönem bu arada tamamlanıp ilerlemiş: pencere kapanır, SONRAKİ dönem tamamlanamaz', async () => {
    api.reminders.list.mockResolvedValue(okList())
    // Tamamlama izi: dönemin hedef günüyle (2026-12-20) bir tamamlama, satırın son değişikliğinden sonra yazılmış
    api.reminders.get.mockResolvedValue({ success: true, data: { ...ITEMS[2], due_date: '2027-12-20', due_at: '2027-12-20T06:00:00',
      state: 'upcoming', version: 4, done_at: '2026-12-11T08:00:00', done_by_name: 'Mehmet Demir',
      completions: [{ target_date: '2026-12-20', done_at: '2026-12-11T08:00:00', done_by_name: 'Mehmet Demir', note: null }] } })
    api.reminders.complete.mockResolvedValue({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION' })
    render(<RemindersPage />)
    await waitFor(() => expect(page().dataset.state).toBe('ok'))
    const card = cards().find((c) => c.textContent.includes('Yıllık denetim'))
    fireEvent.click(card.querySelector('[data-slot="rm-card-complete"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="rm-complete-dialog"]')).toBeTruthy())
    fireEvent.click(document.querySelector('[data-slot="rm-complete-confirm"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="rm-complete-dialog"]')).toBeNull())
    expect(await screen.findByText(/the next date is/)).toBeTruthy()
    expect(api.reminders.complete).toHaveBeenCalledTimes(1)
  })

  it('çakışma (409), kayıt başkası tarafından bitirilmiş: pencere kapanır', async () => {
    api.reminders.list.mockResolvedValue(okList())
    api.reminders.get.mockResolvedValue({ success: true, data: { ...ITEMS[1], status: 'DONE', state: 'done', version: 4 } })
    api.reminders.complete.mockResolvedValue({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION' })
    render(<RemindersPage />)
    await waitFor(() => expect(page().dataset.state).toBe('ok'))
    const card = cards().find((c) => c.textContent.includes('Lisans kontrolü'))
    fireEvent.click(card.querySelector('[data-slot="rm-card-complete"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="rm-complete-dialog"]')).toBeTruthy())
    fireEvent.click(document.querySelector('[data-slot="rm-complete-confirm"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="rm-complete-dialog"]')).toBeNull())
    expect(api.reminders.complete).toHaveBeenCalledTimes(1)
  })
})

describe('RemindersPage — tamamlama 409: tamamlandı mı, düzenlendi mi (2026-12-17 inceleme)', () => {
  const openComplete = async (titleText) => {
    render(<RemindersPage />)
    await waitFor(() => expect(page().dataset.state).toBe('ok'))
    const card = cards().find((c) => c.textContent.includes(titleText))
    fireEvent.click(card.querySelector('[data-slot="rm-card-complete"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="rm-complete-dialog"]')).toBeTruthy())
    fireEvent.change(document.querySelector('[data-slot="rm-complete-note"]'), { target: { value: 'Teklif onaylandı' } })
    fireEvent.click(document.querySelector('[data-slot="rm-complete-confirm"]'))
  }

  it('yalnız tarih düzenlenmiş (tamamlama izi yok): pencere yeni tarihle kalır, "başkası tamamladı" denmez', async () => {
    api.reminders.list.mockResolvedValue(okList())
    api.reminders.get.mockResolvedValue({ success: true, data: { ...ITEMS[2], due_date: '2027-01-15', due_at: '2027-01-15T06:00:00',
      state: 'upcoming', version: 4, updated_at: '2026-12-11T08:00:00', completions: [] } })
    api.reminders.complete.mockResolvedValueOnce({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION' })
      .mockResolvedValueOnce({ success: true, data: { reminder: { ...ITEMS[2], due_date: '2028-01-15', version: 5 },
        advanced: true, next_due_date: '2028-01-15' } })
    await openComplete('Yıllık denetim')
    await waitFor(() => expect(document.querySelector('[data-slot="rm-complete-error"]')?.textContent).toMatch(/edited meanwhile; its date is now/))
    expect(document.querySelector('[data-slot="rm-complete-dialog"]')).toBeTruthy()
    expect(screen.queryByText(/completed this period/)).toBeNull()
    expect(document.querySelector('[data-slot="rm-complete-note"]').value).toBe('Teklif onaylandı')
    fireEvent.click(document.querySelector('[data-slot="rm-complete-confirm"]'))
    await waitFor(() => expect(api.reminders.complete).toHaveBeenCalledTimes(2))
    expect(api.reminders.complete.mock.calls[1]).toEqual([3, { note: 'Teklif onaylandı', version: 4 }])
  })

  it('satır tamamlama bilgisi taşımıyor (eski sunucu) ve tarih farklı: tarafsız "değişti" + şu anki tarih, pencere kalır', async () => {
    api.reminders.list.mockResolvedValue(okList())
    const fresh = { ...ITEMS[2], due_date: '2027-01-15', due_at: '2027-01-15T06:00:00', state: 'upcoming', version: 4 }
    delete fresh.done_at
    api.reminders.get.mockResolvedValue({ success: true, data: fresh })
    api.reminders.complete.mockResolvedValue({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION' })
    await openComplete('Yıllık denetim')
    await waitFor(() => expect(document.querySelector('[data-slot="rm-complete-error"]')?.textContent).toMatch(/changed meanwhile; its current date is/))
    expect(document.querySelector('[data-slot="rm-complete-dialog"]')).toBeTruthy()
    expect(screen.queryByText(/completed this period/)).toBeNull()
  })

  it('503 LOCK_CONFLICT: pencere ve not kalır, "birkaç saniye sonra" denir; liste kapatılmaz', async () => {
    api.reminders.list.mockResolvedValue(okList())
    api.reminders.complete.mockResolvedValue({ success: false, status: 503, code: 'LOCK_CONFLICT', retryAfter: 2 })
    await openComplete('Lisans kontrolü')
    await waitFor(() => expect(document.querySelector('[data-slot="rm-complete-error"]')?.textContent).toMatch(/in a few seconds/))
    expect(document.querySelector('[data-slot="rm-complete-note"]').value).toBe('Teklif onaylandı')
    expect(screen.queryByText(/unknown whether the action was done/)).toBeNull()
  })

  it('REMINDER_ALREADY_DONE: pencere kapanır, "zaten tamamlanmış" denir', async () => {
    api.reminders.list.mockResolvedValue(okList())
    api.reminders.complete.mockResolvedValue({ success: false, status: 409, code: 'REMINDER_ALREADY_DONE', error: 'Bu hatırlatma zaten tamamlanmış.' })
    await openComplete('Lisans kontrolü')
    await waitFor(() => expect(document.querySelector('[data-slot="rm-complete-dialog"]')).toBeNull())
    expect(await screen.findByText(/already completed/)).toBeTruthy()
  })
})

describe('RemindersPage — adresteki görünmeyen süzgeç', () => {
  it('silinmiş / görünmeyen takım (rm_team) süzgeci temizlenir, kartlar görünür, adres de temizlenir', async () => {
    window.history.replaceState(null, '', '/?tab=reminders&rm_team=99')
    api.reminders.list.mockResolvedValue(okList())
    render(<RemindersPage />)
    await waitFor(() => expect(page().dataset.state).toBe('ok'))
    await waitFor(() => expect(cards().length).toBe(4))
    expect(await screen.findByText(/the filter was cleared/)).toBeTruthy()
    await waitFor(() => expect(window.location.search).not.toContain('rm_team'), { timeout: 3000 })
  })

  it('görünmeyen liste (rm_list) süzgeci de temizlenir', async () => {
    window.history.replaceState(null, '', '/?tab=reminders&rm_list=88')
    api.reminders.list.mockResolvedValue(okList())
    render(<RemindersPage />)
    await waitFor(() => expect(page().dataset.state).toBe('ok'))
    await waitFor(() => expect(cards().length).toBe(4))
    await waitFor(() => expect(window.location.search).not.toContain('rm_list'), { timeout: 3000 })
  })
})

describe('RemindersPage — yeni hatırlatma varsayılanları (2026-12-24)', () => {
  const READ_ONLY_TEAM = 'Ağ Güvenliği Operasyon Ekibi (yalnız okuma)'
  const withReadOnlyTeam = () => {
    const res = okList([...ITEMS, row(6, { title: 'Okunan takım işi', team_id: 42, team_name: READ_ONLY_TEAM, can_edit: false })])
    res.data.teams = [...res.data.teams, { id: 42, name: READ_ONLY_TEAM, can_write: false }]
    return res
  }

  it('süzgeçteki takım yazılamıyorsa yeni hatırlatma ilk YAZILABİLİR takımla açılır', async () => {
    window.history.replaceState(null, '', '/?tab=reminders&rm_owner=team&rm_team=42')
    api.reminders.list.mockResolvedValue(withReadOnlyTeam())
    render(<RemindersPage />)
    await waitFor(() => expect(page().dataset.state).toBe('ok'))
    fireEvent.click(document.querySelector('[data-slot="rm-new"]'))
    const team = await waitFor(() => {
      const el = document.querySelector('[data-field="team_id"]')
      expect(el).toBeTruthy()
      return el
    })
    expect(team.textContent).toContain(LONG_TEAM)
    expect(team.textContent).not.toContain(READ_ONLY_TEAM)
  })

  it('süzgeçteki takım yazılabilirse o takım kullanılır', async () => {
    window.history.replaceState(null, '', '/?tab=reminders&rm_owner=team&rm_team=41')
    api.reminders.list.mockResolvedValue(withReadOnlyTeam())
    render(<RemindersPage />)
    await waitFor(() => expect(page().dataset.state).toBe('ok'))
    fireEvent.click(document.querySelector('[data-slot="rm-new"]'))
    await waitFor(() => expect(document.querySelector('[data-field="team_id"]')?.textContent).toContain(LONG_TEAM))
  })
})
