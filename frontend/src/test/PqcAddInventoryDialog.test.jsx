import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, waitFor, fireEvent, within } from './test-utils.jsx'
import PqcAddInventoryDialog, { mergeTeams, writableAdminTeams } from '../components/pqc/bulk/PqcAddInventoryDialog.jsx'

/**
 * Paket B inceleme (ORTA 2): envantere ekleme penceresi paylaşımla yazılan takımın `grant` işaretini korur, o takımda 7/24
 * sorusunu sormaz (kilitli) ve isteğe 7/24 koymaz; yönetici takım listesinden yalnız YAZILABİLİR takımlar eklenir.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({ admin: { addInventory: vi.fn(), getTeams: vi.fn() } }),
  formatDate: (s) => s || 'N/A',
}))
const askSpy = vi.fn()
vi.mock('../components/noc/forms/useNocSaveConfirm.jsx', () => ({
  useNocSaveConfirm: () => ({
    ask: async (args) => {
      askSpy(args)
      const nocNotify = args.locked ? false : true   // kilitsizde "Evet" dendi say
      return { nocNotify, apply: (f) => f, done: () => {} }
    },
    dialog: null,
  }),
}))
let scope = null
vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => ({ perms: {}, scope, canView: () => true, canEdit: () => true, canExecute: () => true, loaded: true, failed: false }),
}))
import { api } from '../api/client'

const rows = [{ i: 0, host: 'a.example.com', port: 443 }]

beforeEach(() => {
  askSpy.mockReset()
  api.admin.addInventory.mockReset()
  api.admin.addInventory.mockResolvedValue({ success: true, data: { id: 1 } })
  api.admin.getTeams.mockReset()
  api.admin.getTeams.mockResolvedValue({ success: true, data: [] })
  scope = null
})

describe('mergeTeams / writableAdminTeams', () => {
  it('grant işaretini korur; kendi kapsamı paylaşımdan önce gelirse işaretsiz kalır', () => {
    expect(mergeTeams([{ id: 1, name: 'B', grant: true }, { id: 2, name: 'A' }], [])).toEqual([{ id: 2, name: 'A' }, { id: 1, name: 'B', grant: true }])
    expect(mergeTeams([{ id: 1, name: 'B' }], [{ id: 1, name: 'B', grant: true }])).toEqual([{ id: 1, name: 'B' }])
  })
  it('genel yönetici hepsini, kapsamlı yönetici yalnız yönettiklerini, bilinmeyen kapsam hiçbirini alır', () => {
    const list = [{ id: 1, name: 'A' }, { id: 2, name: 'B' }]
    expect(writableAdminTeams(list, { global_admin: true })).toEqual(list)
    expect(writableAdminTeams(list, { global_admin: false, manage_team_ids: [2] })).toEqual([{ id: 2, name: 'B' }])
    expect(writableAdminTeams(list, null)).toEqual([])
    expect(writableAdminTeams(list, { global_admin: false })).toEqual([])
  })
})

describe('PqcAddInventoryDialog', () => {
  it('paylaşımla yazılan takımda 7/24 sorulmaz ve istek 7/24 göndermez', async () => {
    render(<PqcAddInventoryDialog rows={rows} writeTeams={[{ id: 7, name: 'Paylaşan', grant: true }]} onClose={() => {}} />)
    const dlg = await screen.findByRole('dialog')
    expect(within(dlg).getByRole('combobox')).toHaveValue('7')
    expect(document.querySelector('[data-slot="pqb-add-grant-note"]')).not.toBeNull()
    fireEvent.click(within(dlg).getByRole('button', { name: 'Add (1)' }))
    await waitFor(() => expect(api.admin.addInventory).toHaveBeenCalledTimes(1))
    expect(askSpy).toHaveBeenCalledWith(expect.objectContaining({ locked: true }))
    expect(api.admin.addInventory.mock.calls[0][0]).not.toHaveProperty('noc_notify')
  })

  it('kendi takımında 7/24 sorulur, "Evet" noc_notify gönderir', async () => {
    render(<PqcAddInventoryDialog rows={rows} writeTeams={[{ id: 3, name: 'Kendi' }]} onClose={() => {}} />)
    const dlg = await screen.findByRole('dialog')
    expect(document.querySelector('[data-slot="pqb-add-grant-note"]')).toBeNull()
    fireEvent.click(within(dlg).getByRole('button', { name: 'Add (1)' }))
    await waitFor(() => expect(api.admin.addInventory).toHaveBeenCalledTimes(1))
    expect(askSpy).toHaveBeenCalledWith(expect.objectContaining({ locked: false }))
    expect(api.admin.addInventory.mock.calls[0][0]).toHaveProperty('noc_notify', true)
  })

  it('yönetici listesinden yalnız yönetilen takımlar eklenir; paylaşım işareti korunur', async () => {
    scope = { global_admin: false, manage_team_ids: [5] }
    api.admin.getTeams.mockResolvedValue({ success: true, data: [{ id: 5, name: 'Yönetilen' }, { id: 6, name: 'Yalnız görülen' }, { id: 7, name: 'Paylaşan' }] })
    render(<PqcAddInventoryDialog rows={rows} writeTeams={[{ id: 7, name: 'Paylaşan', grant: true }]} onClose={() => {}} />)
    const dlg = await screen.findByRole('dialog')
    await waitFor(() => expect(within(dlg).getAllByRole('option').map((o) => o.textContent)).toContain('Yönetilen'))
    const names = within(dlg).getAllByRole('option').map((o) => o.textContent)
    expect(names).not.toContain('Yalnız görülen')
    fireEvent.change(within(dlg).getByRole('combobox'), { target: { value: '7' } })
    expect(document.querySelector('[data-slot="pqb-add-grant-note"]')).not.toBeNull()
  })
})
