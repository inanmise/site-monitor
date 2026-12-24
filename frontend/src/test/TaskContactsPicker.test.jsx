import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '', formatDateSec: (s) => s ?? '',
  api: withApiFallback({ oncallRoutines: { people: vi.fn(), shareSearch: vi.fn() } }),
}))
import { api } from '../api/client'
import TaskContactsPicker from '../components/oncallroutine/share/TaskContactsPicker.jsx'
import { TASK_CONTACTS_MAX } from '../components/oncallroutine/templateEditorModel.js'

/**
 * Nöbet rutini şablon görevinin "İlgili kişiler"i (Kişiye bildir Z2, 2026-12-02). Pinlenenler:
 *  - adlar bilinen kişi haritasından (`known`) gelir; silinmiş hesap "Deleted account", pasif kişi "Inactive" rozeti,
 *    haritada olmayan kimlik "Unknown person" (asla çıplak kimlik); adlar sarar, kesilmez;
 *  - en çok 10 kişi: dolunca "Kişi ekle" kapalı ve sınır metni; kilitliyse ekleme / çıkarma yok;
 *  - çıkarma yalnız o kişiyi düşürür; takım üyesi olmayan bilinen kişi takım listesi okununca "Outside team" rozeti alır;
 *  - takım dışı arama gecikmeli gider (2 harf altı istek yok), seçilen sonuç kimliğiyle eklenir, zaten seçili sonuç kapalı;
 *  - üye listesi okunamazsa uyarı (asla boş liste gibi davranmaz).
 */
const LONG = 'Mehmet Can Yıldırım (Veritabanı Yönetimi / Kıdemli Sistem Uzmanı — Kurumsal Altyapı Hizmetleri)'
const known = new Map([
  ['11', { user_id: '11', name: LONG, active: true }],
  ['12', { user_id: '12', name: 'Pasif Kişi', active: false }],
  ['13', { user_id: '13', name: 'Eski Kişi', deleted: true }],
  ['14', { user_id: '14', name: 'Ayşe Yılmaz', active: true }],
])
const slot = (s) => document.querySelector(`[data-slot="${s}"]`)
const chips = () => [...document.querySelectorAll('[data-slot="or-tpl-contact"]')]

beforeEach(() => {
  api.oncallRoutines.people.mockReset()
  api.oncallRoutines.shareSearch.mockReset()
})

describe('TaskContactsPicker — seçili kişiler', () => {
  it('boşken "kimse eklenmedi" ve 0 / 10', () => {
    render(<TaskContactsPicker teamId={41} value={[]} known={known} onChange={vi.fn()} />)
    expect(slot('or-tpl-contacts-none').textContent).toBe('No related people added.')
    expect(slot('or-tpl-contacts').textContent).toContain(`0 / ${TASK_CONTACTS_MAX}`)
    expect(slot('or-tpl-contacts-add').disabled).toBe(false)
  })

  it('adlar bilinen haritadan; silinmiş, pasif ve bilinmeyen kişi kendi metniyle; uzun ad sarar', () => {
    render(<TaskContactsPicker teamId={41} value={[11, '12', 13, 99]} known={known} onChange={vi.fn()} />)
    const list = chips()
    expect(list).toHaveLength(4)
    expect(list[0].textContent).toContain(LONG)
    expect(list[1].textContent).toContain('Pasif Kişi')
    expect(list[1].textContent).toContain('Inactive')
    expect(list[2].textContent).toContain('Deleted account')
    expect(list[2].textContent).not.toContain('Eski Kişi')
    expect(list[2].textContent).not.toContain('Inactive')
    expect(list[3].textContent).toContain('Unknown person')
    expect(list[3].textContent).not.toContain('99')
    const name = list[0].querySelector('span')
    expect(name.className).toContain('[overflow-wrap:anywhere]')
    expect(name.className).not.toMatch(/\btruncate\b|line-clamp/)
    // Takım listesi okunmadan "takım dışı" denmez.
    expect(slot('or-share-external')).toBeNull()
    expect(slot('or-tpl-contacts').textContent).toContain(`4 / ${TASK_CONTACTS_MAX}`)
  })

  it('çıkarma yalnız o kişiyi düşürür (kimlik türü ne olursa olsun)', () => {
    const onChange = vi.fn()
    render(<TaskContactsPicker teamId={41} value={[11, '13', 14]} known={known} onChange={onChange} />)
    fireEvent.click(screen.getByRole('button', { name: 'Remove: Deleted account' }))
    expect(onChange).toHaveBeenLastCalledWith([11, 14])
    fireEvent.click(screen.getByRole('button', { name: `Remove: ${LONG}` }))
    expect(onChange).toHaveBeenLastCalledWith(['13', 14])
  })

  it('kilitliyse ne çıkarma ne ekleme düğmesi var', () => {
    render(<TaskContactsPicker teamId={41} value={[11, 14]} known={known} locked onChange={vi.fn()} />)
    expect(chips()).toHaveLength(2)
    expect(screen.queryByRole('button', { name: /^Remove:/ })).toBeNull()
    expect(slot('or-tpl-contacts-add')).toBeNull()
  })

  it(`${TASK_CONTACTS_MAX} kişi dolunca "Kişi ekle" kapalı ve sınır metni görünür`, () => {
    const ten = Array.from({ length: TASK_CONTACTS_MAX }, (_, i) => 100 + i)
    render(<TaskContactsPicker teamId={41} value={ten} known={known} onChange={vi.fn()} />)
    expect(slot('or-tpl-contacts-add').disabled).toBe(true)
    expect(screen.getByText(`At most ${TASK_CONTACTS_MAX} people can be added.`)).toBeTruthy()
  })

  it('hata metni alanın altında', () => {
    render(<TaskContactsPicker teamId={41} value={[]} known={known} error="En çok 10 kişi eklenebilir." onChange={vi.fn()} />)
    expect(screen.getByRole('alert').textContent).toBe('En çok 10 kişi eklenebilir.')
  })
})

describe('TaskContactsPicker — ekleme', () => {
  it('takım üyesi olmayan bilinen kişi "Outside team" rozeti alır; üyenin rozeti yok', async () => {
    api.oncallRoutines.people.mockResolvedValue({ success: true, data: [{ user_id: '14', name: 'Ayşe Yılmaz', username: 'N60146' }] })
    render(<TaskContactsPicker teamId={41} value={[11, 14]} known={known} onChange={vi.fn()} />)
    fireEvent.click(slot('or-tpl-contacts-add'))
    await waitFor(() => expect(api.oncallRoutines.people).toHaveBeenCalledWith(41))
    await waitFor(() => expect(slot('or-share-external')).toBeTruthy())
    const [outsider, member] = chips()
    expect(outsider.querySelector('[data-slot="or-share-external"]')).toBeTruthy()
    expect(member.querySelector('[data-slot="or-share-external"]')).toBeNull()
  })

  it('üye listesi okunamazsa uyarı gösterilir', async () => {
    api.oncallRoutines.people.mockResolvedValue({ success: false, status: 500 })
    render(<TaskContactsPicker teamId={41} value={[]} known={known} onChange={vi.fn()} />)
    fireEvent.click(slot('or-tpl-contacts-add'))
    expect((await screen.findByRole('alert')).textContent.length).toBeGreaterThan(10)
    expect(slot('or-tpl-contacts-pick')).toBeNull()
  })

  it('takım dışı arama: 2 harf altı istek yok; sonuç kimliğiyle eklenir; seçili sonuç kapalı', async () => {
    api.oncallRoutines.people.mockResolvedValue({ success: true, data: [] })
    api.oncallRoutines.shareSearch.mockResolvedValue({ success: true, data: { items: [
      { user_id: '14', name: 'Ayşe Yılmaz', team_name: 'Kart Ödeme' },
      { user_id: '21', name: 'Ayten Kaya', team_name: LONG },
    ] } })
    const onChange = vi.fn()
    render(<TaskContactsPicker teamId={41} value={[14]} known={known} onChange={onChange} />)
    fireEvent.click(slot('or-tpl-contacts-add'))
    await waitFor(() => expect(slot('or-tpl-contacts-form')).toBeTruthy())

    fireEvent.change(slot('or-tpl-contacts-search'), { target: { value: 'a' } })
    await new Promise((r) => setTimeout(r, 400))
    expect(api.oncallRoutines.shareSearch).not.toHaveBeenCalled()

    fireEvent.change(slot('or-tpl-contacts-search'), { target: { value: 'ay' } })
    await waitFor(() => expect(api.oncallRoutines.shareSearch).toHaveBeenCalledTimes(1))
    expect(api.oncallRoutines.shareSearch.mock.calls[0][0]).toBe(41)
    expect(api.oncallRoutines.shareSearch.mock.calls[0][1]).toBe('ay')
    await waitFor(() => expect(document.querySelectorAll('[data-slot="or-tpl-contacts-hit"]')).toHaveLength(2))
    const [already, fresh] = document.querySelectorAll('[data-slot="or-tpl-contacts-hit"]')
    expect(already.disabled).toBe(true)
    expect(fresh.textContent).toContain(LONG)
    fireEvent.click(fresh)
    expect(onChange).toHaveBeenCalledWith([14, '21'])
  })

  it('dokuz kişi varken onuncu eklenir; sonuç listesindeki kişi sınırda kalmaz', async () => {
    const nine = Array.from({ length: TASK_CONTACTS_MAX - 1 }, (_, i) => 200 + i)
    api.oncallRoutines.people.mockResolvedValue({ success: true, data: [] })
    api.oncallRoutines.shareSearch.mockResolvedValue({ success: true, data: { items: [{ user_id: '31', name: 'Onuncu Kişi' }] } })
    const onChange = vi.fn()
    render(<TaskContactsPicker teamId={41} value={nine} known={known} onChange={onChange} />)
    fireEvent.click(slot('or-tpl-contacts-add'))
    await waitFor(() => expect(slot('or-tpl-contacts-form')).toBeTruthy())
    fireEvent.change(slot('or-tpl-contacts-search'), { target: { value: 'onuncu' } })
    await waitFor(() => expect(slot('or-tpl-contacts-hit')).toBeTruthy())
    fireEvent.click(slot('or-tpl-contacts-hit'))
    expect(onChange).toHaveBeenCalledWith([...nine, '31'])
    expect(onChange.mock.calls[0][0]).toHaveLength(TASK_CONTACTS_MAX)
  })
})
